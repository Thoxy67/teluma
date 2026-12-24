//! A node on its own tokio runtime, driven by non-blocking calls from any thread.
//!
//! - Calls queue a command and return at once; one task runs the commands in order, after the endpoint is bound.
//! - Events go to one thread of ours ("iroh-events"), which hands them to the app (over JNI on Android).
//! - [`Handle::close`] blocks (a few seconds at most) until the endpoint, the runtime's threads and the events
//!   thread are gone: nothing outlives it.

use std::{
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        mpsc::{Receiver, RecvTimeoutError},
        Arc, Mutex,
    },
    thread::JoinHandle,
    time::Duration,
};

use iroh::{EndpointAddr, EndpointId};
use tokio::sync::mpsc;

use crate::node::{self, Event, Node, Options};

enum Cmd {
    Send(EndpointId, Vec<u8>, bool, u64),
    Connect(EndpointAddr),
    AddAddr(EndpointAddr),
    Disconnect(EndpointId),
    JoinTopic([u8; 32], Vec<EndpointId>),
    JoinRoom(Vec<u8>),
    Broadcast([u8; 32], Vec<u8>),
    Leave([u8; 32]),
    NetworkChange,
}

/// The events of a node, read on the events thread: [`EventStream::next`] waits for one, and gives `None`
/// once the node is closed (after what was still queued).
pub struct EventStream {
    rx: Receiver<Event>,
    stop: Arc<AtomicBool>,
    /// see [`Options::queued`]
    queued: Arc<AtomicUsize>,
}

impl EventStream {
    pub fn next(&self) -> Option<Event> {
        let e = self.wait()?;
        self.queued.fetch_sub(e.cost(), Ordering::AcqRel);
        Some(e)
    }

    fn wait(&self) -> Option<Event> {
        loop {
            match self.rx.recv_timeout(Duration::from_millis(250)) {
                Ok(e) => return Some(e),
                Err(RecvTimeoutError::Disconnected) => return None,
                Err(RecvTimeoutError::Timeout) => {
                    if self.stop.load(Ordering::Acquire) {
                        return self.rx.try_recv().ok();
                    }
                }
            }
        }
    }
}

pub struct Handle {
    stop: Arc<AtomicBool>,
    rt: Option<tokio::runtime::Runtime>,
    cmd: Option<mpsc::UnboundedSender<Cmd>>,
    node: Arc<Mutex<Option<Node>>>,
    id: String,
    events_thread: Option<JoinHandle<()>>,
}

impl Handle {
    /// Starts a node. `deliver` runs on the events thread and must read events until
    /// [`EventStream::next`] gives `None` (the node is closed).
    pub fn start<F>(opts: Options, deliver: F) -> Result<Handle, String>
    where
        F: FnOnce(EventStream) + Send + 'static,
    {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("iroh-rt")
            .enable_all()
            .build()
            .map_err(|e| format!("runtime: {e}"))?;
        let (ev_tx, ev_rx) = std::sync::mpsc::channel();
        let stop = Arc::new(AtomicBool::new(false));
        let stream = EventStream { rx: ev_rx, stop: stop.clone(), queued: opts.queued.clone() };
        let events_thread = std::thread::Builder::new()
            .name("iroh-events".into())
            .spawn(move || deliver(stream))
            .map_err(|e| format!("events thread: {e}"))?;
        let (cmd_tx, mut cmd_rx) = mpsc::unbounded_channel::<Cmd>();
        let slot: Arc<Mutex<Option<Node>>> = Arc::new(Mutex::new(None));
        let id = node::id_of(&opts.secret);
        let s = slot.clone();
        rt.spawn(async move {
            let node = match Node::start(opts, ev_tx.clone()).await {
                Ok(n) => n,
                Err(e) => {
                    let _ = ev_tx.send(Event::Error { what: format!("start: {e}") });
                    return;
                }
            };
            *s.lock().unwrap() = Some(node.clone());
            while let Some(c) = cmd_rx.recv().await {
                match c {
                    Cmd::Send(p, d, r, t) => node.send_tracked(p, d, r, t),
                    Cmd::Connect(a) => node.connect(a),
                    Cmd::AddAddr(a) => node.add_addr(a),
                    Cmd::Disconnect(p) => node.disconnect(p),
                    Cmd::JoinTopic(t, b) => {
                        if let Err(e) = node.join_topic(t, b).await {
                            let _ = ev_tx.send(Event::Error { what: format!("join topic: {e}") });
                        }
                    }
                    Cmd::JoinRoom(secret) => {
                        if let Err(e) = node.join_room(&secret).await {
                            let _ = ev_tx.send(Event::Error { what: format!("join room: {e}") });
                        }
                    }
                    Cmd::Broadcast(t, d) => {
                        if !node.broadcast(t, d) {
                            let _ = ev_tx.send(Event::Error { what: format!("broadcast: not in topic {}", node::hex(&t)) });
                        }
                    }
                    Cmd::Leave(t) => node.leave(t),
                    Cmd::NetworkChange => {
                        let n = node.clone();
                        tokio::spawn(async move { n.network_change().await });
                    }
                }
            }
        });
        Ok(Handle { stop, rt: Some(rt), cmd: Some(cmd_tx), node: slot, id, events_thread: Some(events_thread) })
    }

    fn post(&self, c: Cmd) -> bool {
        self.cmd.as_ref().is_some_and(|t| t.send(c).is_ok())
    }

    pub fn id(&self) -> &str {
        &self.id
    }

    /// The address now, once bound.
    pub fn addr(&self) -> Option<String> {
        self.node.lock().unwrap().as_ref().map(|n| n.addr())
    }

    pub fn send(&self, peer: &str, data: Vec<u8>, reliable: bool) -> bool {
        self.send_tracked(peer, data, reliable, 0)
    }

    /// See [`Node::send_tracked`].
    pub fn send_tracked(&self, peer: &str, data: Vec<u8>, reliable: bool, token: u64) -> bool {
        match peer.parse() {
            Ok(p) => self.post(Cmd::Send(p, data, reliable, token)),
            Err(_) => false,
        }
    }

    pub fn connect(&self, addr: &str) -> bool {
        match node::parse_addr(addr) {
            Some(a) => self.post(Cmd::Connect(a)),
            None => false,
        }
    }

    /// Remembers a peer's addresses (`<id> relay:<url> <ip:port>...`) without dialing.
    pub fn add_addr(&self, addr: &str) -> bool {
        match node::parse_addr(addr) {
            Some(a) => self.post(Cmd::AddAddr(a)),
            None => false,
        }
    }

    pub fn disconnect(&self, peer: &str) -> bool {
        match peer.parse() {
            Ok(p) => self.post(Cmd::Disconnect(p)),
            Err(_) => false,
        }
    }

    pub fn peer_info(&self, peer: &str) -> Option<String> {
        let p = peer.parse().ok()?;
        self.node.lock().unwrap().as_ref()?.peer_info(p)
    }

    pub fn peers(&self) -> Vec<String> {
        self.node.lock().unwrap().as_ref().map(|n| n.peers()).unwrap_or_default()
    }

    pub fn join_topic(&self, topic: [u8; 32], bootstrap: &[String]) -> bool {
        let b: Vec<EndpointId> = bootstrap.iter().filter_map(|s| s.parse().ok()).collect();
        self.post(Cmd::JoinTopic(topic, b))
    }

    /// Joins the room of a secret; returns its topic (what [`Event::Topic`] and [`Self::broadcast`] name it by).
    pub fn join_room(&self, secret: &[u8]) -> Option<[u8; 32]> {
        let (topic, _) = node::room_keys(secret);
        self.post(Cmd::JoinRoom(secret.to_vec())).then_some(topic)
    }

    pub fn broadcast(&self, topic: [u8; 32], data: Vec<u8>) -> bool {
        self.post(Cmd::Broadcast(topic, data))
    }

    pub fn leave(&self, topic: [u8; 32]) -> bool {
        self.post(Cmd::Leave(topic))
    }

    pub fn network_change(&self) -> bool {
        self.post(Cmd::NetworkChange)
    }

    /// Closes the links (peers are told), the endpoint and the runtime, then waits for the events thread.
    /// Blocks up to about 6 s; call it off the main thread, and never from the events thread itself
    /// (it then returns without waiting for that thread).
    pub fn close(mut self) {
        self.shutdown();
    }

    fn shutdown(&mut self) {
        self.cmd = None;
        let node = self.node.lock().unwrap().take();
        if let Some(rt) = self.rt.take() {
            if let Some(n) = node {
                rt.block_on(async {
                    let _ = tokio::time::timeout(Duration::from_secs(4), n.close()).await;
                });
            }
            rt.shutdown_timeout(Duration::from_secs(2));
        }
        self.stop.store(true, Ordering::Release);
        if let Some(t) = self.events_thread.take() {
            if t.thread().id() != std::thread::current().id() {
                let _ = t.join();
            }
        }
    }
}

impl Drop for Handle {
    fn drop(&mut self) {
        self.shutdown();
    }
}
