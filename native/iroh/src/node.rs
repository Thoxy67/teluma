//! The iroh node, free of JNI: an endpoint, direct links to peers (one QUIC connection each, a reliable
//! length-framed stream plus best-effort datagrams), gossip topics and rooms found from a secret code.
//!
//! Everything the app hears comes out as [`Event`]s on one channel; every call that sends is
//! non-blocking (it queues), so the JNI layer never waits on the network.

use std::{
    collections::{HashMap, HashSet},
    fmt::Write as _,
    sync::{
        atomic::{AtomicU64, AtomicUsize, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};

use bytes::Bytes;
use distributed_topic_tracker::{AutoDiscoveryGossip, RecordPublisher};
use iroh::{
    address_lookup::{memory::MemoryLookup, DnsAddressLookup, PkarrPublisher, PkarrResolver},
    endpoint::{presets, Connection, PathEvent, RecvStream, SendStream},
    protocol::{AcceptError, ProtocolHandler, Router},
    Endpoint, EndpointAddr, EndpointId, RelayMode, RelayUrl, SecretKey, TransportAddr, Watcher,
};
use iroh_gossip::{Gossip, TopicId};
use n0_future::StreamExt;
use sha2::{Digest, Sha256};
use tokio::sync::mpsc;

/// The ALPN of Teluma's direct links.
pub const ALPN: &[u8] = b"teluma/link/1";
/// First byte of the link stream (its version): QUIC shows a stream to the other side only once
/// something is written on it.
const STREAM_HELLO: u8 = 1;
/// Largest reliable frame.
pub const MAX_FRAME: usize = 1 << 20;
/// How long a dial may take before the messages queued for that peer are given up.
const DIAL_TIMEOUT: Duration = Duration::from_secs(30);
/// A duplicate connection (both sides dialed at once) is closed this long after the other one won,
/// so that what was already written on it still arrives.
const DUP_GRACE: Duration = Duration::from_secs(3);
/// Two links to one peer made within this time are a simultaneous dial (one is kept by the ids); a
/// peer that dials while an older link is up has lost that one (it restarted, changed network...):
/// its new connection is kept, whatever the ids, else we would keep writing on a dead link.
const SIMULTANEOUS: Duration = Duration::from_secs(3);
/// Anyone who learns this endpoint's id may open a link: what those the app did not name
/// ([`Node::connect`], [`Node::add_addr`]) may use is bounded. Links at once, theirs together:
pub const MAX_STRANGERS: usize = 32;
/// the largest frame of theirs (a status, a playlist's part: far under it),
pub const STRANGER_FRAME: usize = 256 * 1024;
/// and the time a new link has to say its first byte.
const HELLO_TIMEOUT: Duration = Duration::from_secs(10);
/// Messages waiting for the app, in bytes: past it the links are not read (each sender is slowed by
/// QUIC's own flow control) and datagrams are dropped.
const MAX_QUEUED: usize = 4 << 20;
/// Close codes.
const CLOSE_BYE: u32 = 0;
const CLOSE_DUP: u32 = 2;
const CLOSE_PROTO: u32 = 3;
const CLOSE_BUSY: u32 = 4;

/// Which relays the endpoint uses.
#[derive(Clone, Debug)]
pub enum Relays {
    /// n0's public relays.
    Default,
    /// None: only direct paths (relay-off measurement).
    Disabled,
    /// Relay URLs given by the app.
    Custom(Vec<String>),
}

/// How the node is set up.
#[derive(Clone, Debug)]
pub struct Options {
    /// 32-byte Ed25519 secret: the endpoint id is its public key.
    pub secret: [u8; 32],
    pub relays: Relays,
    /// Publish and resolve addresses through n0's DNS / pkarr relay (dns.iroh.link).
    pub n0_dns: bool,
    /// Publish and resolve addresses on the Mainline DHT (pkarr records, no server).
    pub dht: bool,
    /// Also publish IP addresses on the DHT (by default only the home relay is, to keep IPs private).
    pub dht_ip: bool,
    /// Find and announce endpoints on the local network (mDNS).
    pub mdns: bool,
    /// Bind on 127.0.0.1 only (tests).
    pub localhost: bool,
    /// Bytes of the messages told and not read yet ([`Event::cost`]): whoever reads the events takes
    /// them off (`EventStream` does).
    pub queued: Arc<AtomicUsize>,
}

impl Options {
    pub fn new(secret: [u8; 32]) -> Self {
        Self { secret, relays: Relays::Default, n0_dns: true, dht: true, dht_ip: false, mdns: true, localhost: false, queued: Arc::default() }
    }

    /// Bit flags from the JNI side; see `Iroh.kt` (`F_*`).
    pub fn from_flags(secret: [u8; 32], flags: i32, relay_urls: Vec<String>) -> Self {
        let relays = if flags & F_RELAY == 0 {
            Relays::Disabled
        } else if relay_urls.is_empty() {
            Relays::Default
        } else {
            Relays::Custom(relay_urls)
        };
        Self {
            secret,
            relays,
            n0_dns: flags & F_N0_DNS != 0,
            dht: flags & F_DHT != 0,
            dht_ip: flags & F_DHT_IP != 0,
            mdns: flags & F_MDNS != 0,
            localhost: flags & F_LOCALHOST != 0,
            queued: Arc::default(),
        }
    }
}

pub const F_RELAY: i32 = 1;
pub const F_N0_DNS: i32 = 2;
pub const F_DHT: i32 = 4;
pub const F_MDNS: i32 = 8;
pub const F_DHT_IP: i32 = 16;
pub const F_LOCALHOST: i32 = 32;

/// What the node tells the app. Peers and topics are given as lowercase hex.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Event {
    /// The endpoint is bound; `addr` is its address in the text form [`parse_addr`] reads.
    Ready { id: String, addr: String },
    /// A message from a direct link.
    Message { peer: String, data: Vec<u8>, reliable: bool },
    /// A link to this peer is up (dialed or accepted).
    PeerUp { peer: String, outgoing: bool },
    /// The last link to this peer closed.
    PeerDown { peer: String, reason: String },
    /// The path a link uses changed: direct (an IP path) or through a relay, with its round trip.
    Path { peer: String, direct: bool, rtt_ms: u64, addr: String },
    /// The home relay connection changed.
    Relay { connected: bool, url: String },
    /// A message could not be sent (dial failed, link closed, datagram too large...).
    SendFailed { peer: String, reason: String },
    /// What became of a message sent with a token ([`Node::send_tracked`]): written on a live link
    /// (stream) or handed to the path (datagram), or not.
    Sent { peer: String, token: u64, ok: bool },
    /// A gossip message on a topic (`from` is the neighbour that delivered it, not its author).
    Topic { topic: String, from: String, data: Vec<u8> },
    /// A gossip neighbour came or went.
    Neighbor { topic: String, peer: String, up: bool },
    /// The endpoint's own address changed (new relay, new IPs).
    Addr { addr: String },
    /// Something failed that is not tied to one send.
    Error { what: String },
}

impl Event {
    /// What it counts for in [`Options::queued`]: a message's bytes, and a little for itself (empty
    /// ones pile up too); nothing for the others.
    pub fn cost(&self) -> usize {
        match self {
            Event::Message { data, .. } => data.len() + 64,
            _ => 0,
        }
    }
}

/// Where events go: a std channel, so the events thread can wait with a timeout and stop on its own.
pub type Events = std::sync::mpsc::Sender<Event>;

/// One reliable or best-effort message to send, or a dial.
enum Out {
    /// bytes, reliable, token (0: nothing told)
    Data(Bytes, bool, u64),
    Dial(EndpointAddr),
}

#[derive(Clone)]
struct Link {
    conn: Connection,
    send: Arc<tokio::sync::Mutex<SendStream>>,
    outgoing: bool,
    gen: u64,
    at: std::time::Instant,
}

struct Shared {
    ep: Endpoint,
    me: EndpointId,
    events: Events,
    links: Mutex<HashMap<EndpointId, Link>>,
    queues: Mutex<HashMap<EndpointId, mpsc::UnboundedSender<Out>>>,
    gen: AtomicU64,
    /// addresses the app learnt another way (LAN, a QR code, a message): used by every dial, gossip's too
    memory: MemoryLookup,
    /// the endpoints the app named: not held to what strangers may use
    known: Mutex<HashSet<EndpointId>>,
    /// strangers' connections that have not said their first byte yet
    waiting: AtomicUsize,
    queued: Arc<AtomicUsize>,
}

/// One of [`Shared::waiting`], until it is dropped.
struct Waiting(Arc<Shared>);

impl Drop for Waiting {
    fn drop(&mut self) {
        self.0.waiting.fetch_sub(1, Ordering::AcqRel);
    }
}

enum TopicHandle {
    Plain(iroh_gossip::GossipSender),
    Room(distributed_topic_tracker::GossipSender, #[allow(dead_code)] distributed_topic_tracker::Topic),
}

struct TopicEntry {
    out: mpsc::UnboundedSender<Bytes>,
    reader: tokio::task::AbortHandle,
}

/// A running node. Cheap to clone; [`Node::close`] ends it.
#[derive(Clone)]
pub struct Node {
    shared: Arc<Shared>,
    router: Router,
    gossip: Gossip,
    topics: Arc<Mutex<HashMap<[u8; 32], TopicEntry>>>,
}

#[derive(Clone)]
struct Handler(Arc<Shared>);

impl std::fmt::Debug for Handler {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("TelumaLink")
    }
}

impl ProtocolHandler for Handler {
    async fn accept(&self, conn: Connection) -> Result<(), AcceptError> {
        let s = &self.0;
        let peer = conn.remote_id();
        // counted until it is registered (then its link is)
        let _waiting = if s.is_known(&peer) {
            None
        } else {
            let here = s.waiting.fetch_add(1, Ordering::AcqRel) + 1;
            let w = Waiting(s.clone());
            if here + s.strangers(&peer) > MAX_STRANGERS {
                conn.close(CLOSE_BUSY.into(), b"busy");
                return Ok(());
            }
            Some(w)
        };
        let hello = tokio::time::timeout(HELLO_TIMEOUT, async {
            let (send, mut recv) = conn.accept_bi().await?;
            let mut hello = [0u8; 1];
            let ok = recv.read_exact(&mut hello).await.is_ok() && hello[0] == STREAM_HELLO;
            Ok::<_, AcceptError>(ok.then_some((send, recv)))
        })
        .await;
        let streams = match hello {
            Ok(r) => r?,
            Err(_) => None,
        };
        let Some((send, recv)) = streams else {
            conn.close(CLOSE_PROTO.into(), b"protocol");
            return Ok(());
        };
        s.register(conn, send, recv, false);
        Ok(())
    }
}

pub fn hex(b: &[u8]) -> String {
    let mut s = String::with_capacity(b.len() * 2);
    for x in b {
        let _ = write!(s, "{x:02x}");
    }
    s
}

pub fn unhex32(s: &str) -> Option<[u8; 32]> {
    let s = s.trim();
    if s.len() != 64 {
        return None;
    }
    let mut out = [0u8; 32];
    for (i, o) in out.iter_mut().enumerate() {
        *o = u8::from_str_radix(s.get(i * 2..i * 2 + 2)?, 16).ok()?;
    }
    Some(out)
}

/// The id of the endpoint a secret gives (no network needed).
pub fn id_of(secret: &[u8; 32]) -> String {
    SecretKey::from_bytes(secret).public().to_string()
}

/// An endpoint address as one line of text: `<id> [relay:<url>] [<ip:port>]...`. Short enough for a
/// QR code; a bare id is valid too (then the address lookups find the rest).
pub fn format_addr(addr: &EndpointAddr) -> String {
    let mut s = addr.id.to_string();
    for a in &addr.addrs {
        match a {
            TransportAddr::Relay(u) => {
                let _ = write!(s, " relay:{u}");
            }
            TransportAddr::Ip(ip) => {
                let _ = write!(s, " {ip}");
            }
            _ => {}
        }
    }
    s
}

pub fn parse_addr(text: &str) -> Option<EndpointAddr> {
    let mut parts = text.split_whitespace();
    let id: EndpointId = parts.next()?.parse().ok()?;
    let mut addr = EndpointAddr::new(id);
    for p in parts {
        if let Some(u) = p.strip_prefix("relay:") {
            addr = addr.with_relay_url(u.parse::<RelayUrl>().ok()?);
        } else {
            addr = addr.with_ip_addr(p.parse().ok()?);
        }
    }
    Some(addr)
}

/// The gossip topic and DHT secret of a room, from the room's secret (32 bytes or more, derived by
/// the app from the group code): neither reveals the secret.
pub fn room_keys(secret: &[u8]) -> ([u8; 32], [u8; 32]) {
    let topic = Sha256::new().chain_update(b"teluma-iroh-room-topic-v1").chain_update(secret).finalize();
    let dht = Sha256::new().chain_update(b"teluma-iroh-room-dht-v1").chain_update(secret).finalize();
    (topic.into(), dht.into())
}

impl Node {
    /// Binds the endpoint and starts accepting. Must run inside a tokio runtime.
    pub async fn start(opts: Options, events: Events) -> Result<Node, String> {
        let secret = SecretKey::from_bytes(&opts.secret);
        let memory = MemoryLookup::new();
        let mut b = Endpoint::builder(presets::Minimal).secret_key(secret).address_lookup(memory.clone());
        b = match &opts.relays {
            Relays::Default => b.relay_mode(RelayMode::Default),
            Relays::Disabled => b.relay_mode(RelayMode::Disabled),
            Relays::Custom(urls) => {
                let mut list = Vec::new();
                for u in urls {
                    list.push(u.parse::<RelayUrl>().map_err(|e| format!("relay {u}: {e}"))?);
                }
                b.relay_mode(RelayMode::custom(list))
            }
        };
        if opts.n0_dns {
            b = b
                .address_lookup(PkarrPublisher::n0_dns())
                .address_lookup(PkarrResolver::n0_dns())
                .address_lookup(DnsAddressLookup::n0_dns());
        }
        if opts.dht {
            let mut d = iroh_mainline_address_lookup::DhtAddressLookup::builder();
            if opts.dht_ip {
                d = d.addr_filter(iroh::address_lookup::AddrFilter::unfiltered());
            }
            b = b.address_lookup(d);
        }
        if opts.mdns {
            b = b.address_lookup(iroh_mdns_address_lookup::MdnsAddressLookup::builder().service_name("teluma"));
        }
        if opts.localhost {
            b = b
                .clear_ip_transports()
                .bind_addr("127.0.0.1:0")
                .map_err(|e| format!("bind addr: {e}"))?;
        }
        let ep = b.bind().await.map_err(|e| format!("bind: {e}"))?;
        let me = ep.id();
        let shared = Arc::new(Shared {
            ep: ep.clone(),
            me,
            events: events.clone(),
            links: Mutex::new(HashMap::new()),
            queues: Mutex::new(HashMap::new()),
            gen: AtomicU64::new(1),
            memory,
            known: Mutex::new(HashSet::new()),
            waiting: AtomicUsize::new(0),
            queued: opts.queued.clone(),
        });
        let gossip = Gossip::builder().spawn(ep.clone());
        let router = Router::builder(ep.clone())
            .accept(ALPN, Handler(shared.clone()))
            .accept(iroh_gossip::ALPN, gossip.clone())
            .spawn();

        // home relay and own address: told when they change
        let ev = events.clone();
        let mut relay = ep.home_relay_status();
        tokio::spawn(async move {
            let mut last: Option<(bool, String)> = None;
            loop {
                let v = relay.get();
                let now = (
                    v.iter().any(|s| s.is_connected()),
                    v.iter().find(|s| s.is_connected()).or(v.first()).map(|s| s.url().to_string()).unwrap_or_default(),
                );
                if last.as_ref() != Some(&now) {
                    if ev.send(Event::Relay { connected: now.0, url: now.1.clone() }).is_err() {
                        break;
                    }
                    last = Some(now);
                }
                if relay.updated().await.is_err() {
                    break;
                }
            }
        });
        let ev = events.clone();
        let mut addrs = ep.watch_addr();
        tokio::spawn(async move {
            let mut last = String::new();
            loop {
                let a = format_addr(&addrs.get());
                if a != last {
                    if ev.send(Event::Addr { addr: a.clone() }).is_err() {
                        break;
                    }
                    last = a;
                }
                if addrs.updated().await.is_err() {
                    break;
                }
            }
        });

        let _ = events.send(Event::Ready { id: me.to_string(), addr: format_addr(&ep.addr()) });
        Ok(Node { shared, router, gossip, topics: Arc::new(Mutex::new(HashMap::new())) })
    }

    pub fn id(&self) -> String {
        self.shared.me.to_string()
    }

    /// This endpoint's address now (see [`format_addr`]).
    pub fn addr(&self) -> String {
        format_addr(&self.shared.ep.addr())
    }

    /// Sends to a peer, dialing it first if no link is up. Messages to one peer go out in order.
    /// `reliable`: on the link's stream; otherwise one QUIC datagram (lost if the path drops it, and
    /// refused if larger than the path allows).
    pub fn send(&self, peer: EndpointId, data: Vec<u8>, reliable: bool) {
        self.send_tracked(peer, data, reliable, 0);
    }

    /// The same, and [`Event::Sent`] tells what became of it (`token` not 0).
    pub fn send_tracked(&self, peer: EndpointId, data: Vec<u8>, reliable: bool, token: u64) {
        self.shared.queue(peer, Out::Data(Bytes::from(data), reliable, token));
    }

    /// Opens a link to a peer now (by id, or with addresses learnt elsewhere: see [`parse_addr`]).
    pub fn connect(&self, addr: EndpointAddr) {
        self.add_addr(addr.clone());
        self.shared.queue(addr.id, Out::Dial(addr));
    }

    /// Remembers addresses of a peer learnt another way (or its bare id: one the app knows), without
    /// dialing it.
    pub fn add_addr(&self, addr: EndpointAddr) {
        self.shared.known.lock().unwrap().insert(addr.id);
        if !addr.is_empty() {
            self.shared.memory.add_endpoint_info(addr);
        }
    }

    /// Closes the link to a peer (its queue too).
    pub fn disconnect(&self, peer: EndpointId) {
        self.shared.queues.lock().unwrap().remove(&peer);
        if let Some(l) = self.shared.links.lock().unwrap().get(&peer) {
            l.conn.close(CLOSE_BYE.into(), b"bye");
        }
    }

    /// Peers with a link up.
    pub fn peers(&self) -> Vec<String> {
        self.shared.links.lock().unwrap().keys().map(|k| k.to_string()).collect()
    }

    /// The paths of the link to a peer, as JSON:
    /// `{"peer":..,"paths":[{"addr":..,"relay":bool,"selected":bool,"rtt":ms}],"lost":n,"sent":n}`.
    pub fn peer_info(&self, peer: EndpointId) -> Option<String> {
        let link = self.shared.links.lock().unwrap().get(&peer).cloned()?;
        let mut s = format!("{{\"peer\":\"{peer}\",\"outgoing\":{},\"paths\":[", link.outgoing);
        for (i, p) in link.conn.paths().iter().enumerate() {
            if i > 0 {
                s.push(',');
            }
            let _ = write!(
                s,
                "{{\"addr\":\"{}\",\"relay\":{},\"selected\":{},\"rtt\":{}}}",
                p.remote_addr().to_string().replace('"', ""),
                p.is_relay(),
                p.is_selected(),
                p.rtt().as_millis()
            );
        }
        let st = link.conn.stats();
        let _ = write!(s, "],\"lost\":{},\"sent\":{}}}", st.lost_packets, st.sent_packets);
        Some(s)
    }

    /// The network changed (Wi-Fi to mobile...): re-probes the paths at once instead of waiting.
    pub async fn network_change(&self) {
        self.shared.ep.network_change().await;
    }

    /// Joins a gossip topic, with the peers to start from (none: wait to be joined).
    pub async fn join_topic(&self, topic: [u8; 32], bootstrap: Vec<EndpointId>) -> Result<(), String> {
        let sub = self.gossip.subscribe(TopicId::from_bytes(topic), bootstrap).await.map_err(|e| e.to_string())?;
        let (sender, mut receiver) = sub.split();
        let ev = self.shared.events.clone();
        let t = hex(&topic);
        let reader = tokio::spawn(async move {
            while let Some(e) = receiver.next().await {
                match e {
                    Ok(e) => {
                        if !forward(&ev, &t, e) {
                            break;
                        }
                    }
                    Err(e) => {
                        let _ = ev.send(Event::Error { what: format!("topic {t}: {e}") });
                        break;
                    }
                }
            }
        });
        self.add_topic(topic, TopicHandle::Plain(sender), reader.abort_handle());
        Ok(())
    }

    /// Joins the room of a secret: a gossip topic whose members find each other on the Mainline DHT
    /// (distributed-topic-tracker: encrypted records under keys derived from the secret and the
    /// minute), with no server. Returns the topic, at once; members come as [`Event::Neighbor`].
    pub async fn join_room(&self, secret: &[u8]) -> Result<[u8; 32], String> {
        let (topic, dht_secret) = room_keys(secret);
        let signing = SecretKey::from_bytes(&self.shared.ep.secret_key().to_bytes()).as_signing_key().clone();
        let publisher = RecordPublisher::new(
            distributed_topic_tracker::TopicId::from_hash(&topic),
            signing,
            None,
            dht_secret.to_vec(),
            distributed_topic_tracker::Config::default(),
        );
        let room = self.gossip.subscribe_and_join_with_auto_discovery_no_wait(publisher).await.map_err(|e| e.to_string())?;
        let (sender, mut receiver) = room.split().await.map_err(|e| e.to_string())?;
        let ev = self.shared.events.clone();
        let t = hex(&topic);
        let reader = tokio::spawn(async move {
            loop {
                match receiver.next().await {
                    Ok(e) => {
                        if !forward(&ev, &t, e) {
                            break;
                        }
                    }
                    // the receiver fell behind: what was skipped is lost, the topic goes on
                    Err(e) if format!("{e:?}").starts_with("Lagged") => continue,
                    Err(e) => {
                        let _ = ev.send(Event::Error { what: format!("room {t}: {e}") });
                        break;
                    }
                }
            }
        });
        self.add_topic(topic, TopicHandle::Room(sender, room), reader.abort_handle());
        Ok(topic)
    }

    fn add_topic(&self, topic: [u8; 32], handle: TopicHandle, reader: tokio::task::AbortHandle) {
        let (tx, mut rx) = mpsc::unbounded_channel::<Bytes>();
        let ev = self.shared.events.clone();
        let t = hex(&topic);
        tokio::spawn(async move {
            while let Some(data) = rx.recv().await {
                let r = match &handle {
                    TopicHandle::Plain(s) => s.broadcast(data).await.map_err(|e| e.to_string()),
                    TopicHandle::Room(s, _) => s.broadcast(data.to_vec()).await.map_err(|e| e.to_string()),
                };
                if let Err(e) = r {
                    let _ = ev.send(Event::Error { what: format!("broadcast {t}: {e}") });
                }
            }
        });
        if let Some(old) = self.topics.lock().unwrap().insert(topic, TopicEntry { out: tx, reader }) {
            old.reader.abort();
        }
    }

    /// Broadcasts on a joined topic or room (in order). False when not joined.
    pub fn broadcast(&self, topic: [u8; 32], data: Vec<u8>) -> bool {
        match self.topics.lock().unwrap().get(&topic) {
            Some(t) => t.out.send(Bytes::from(data)).is_ok(),
            None => false,
        }
    }

    pub fn leave(&self, topic: [u8; 32]) {
        if let Some(t) = self.topics.lock().unwrap().remove(&topic) {
            t.reader.abort();
        }
    }

    /// Closes every link, leaves the topics and closes the endpoint.
    pub async fn close(&self) {
        for (_, t) in self.topics.lock().unwrap().drain() {
            t.reader.abort();
        }
        self.shared.queues.lock().unwrap().clear();
        let links: Vec<Link> = self.shared.links.lock().unwrap().drain().map(|(_, l)| l).collect();
        for l in links {
            l.conn.close(CLOSE_BYE.into(), b"bye");
        }
        let _ = self.router.shutdown().await;
        self.shared.ep.close().await;
    }
}

fn forward(ev: &Events, topic: &str, e: iroh_gossip::Event) -> bool {
    let out = match e {
        iroh_gossip::Event::Received(m) => {
            Event::Topic { topic: topic.to_string(), from: m.delivered_from.to_string(), data: m.content.to_vec() }
        }
        iroh_gossip::Event::NeighborUp(p) => Event::Neighbor { topic: topic.to_string(), peer: p.to_string(), up: true },
        iroh_gossip::Event::NeighborDown(p) => Event::Neighbor { topic: topic.to_string(), peer: p.to_string(), up: false },
        _ => return true,
    };
    ev.send(out).is_ok()
}

impl Shared {
    fn emit(&self, e: Event) {
        self.queued.fetch_add(e.cost(), Ordering::AcqRel);
        let _ = self.events.send(e);
    }

    /// Too much waits for the app: nothing more is taken from the links.
    fn full(&self) -> bool {
        self.queued.load(Ordering::Acquire) > MAX_QUEUED
    }

    fn is_known(&self, peer: &EndpointId) -> bool {
        self.known.lock().unwrap().contains(peer)
    }

    /// Links up to endpoints the app did not name, `except` left out (a new link takes its old one's place).
    fn strangers(&self, except: &EndpointId) -> usize {
        let known = self.known.lock().unwrap();
        self.links.lock().unwrap().keys().filter(|p| *p != except && !known.contains(*p)).count()
    }

    fn queue(self: &Arc<Self>, peer: EndpointId, out: Out) {
        let mut q = self.queues.lock().unwrap();
        let tx = q.entry(peer).or_insert_with(|| {
            let (tx, rx) = mpsc::unbounded_channel();
            tokio::spawn(sender(self.clone(), peer, rx));
            tx
        });
        if let Err(mpsc::error::SendError(out)) = tx.send(out) {
            // the sender ended: start a new one
            let (tx, rx) = mpsc::unbounded_channel();
            let _ = tx.send(out);
            tokio::spawn(sender(self.clone(), peer, rx));
            q.insert(peer, tx);
        }
    }

    fn link(&self, peer: &EndpointId) -> Option<Link> {
        let l = self.links.lock().unwrap().get(peer).cloned()?;
        if l.conn.close_reason().is_some() {
            None
        } else {
            Some(l)
        }
    }

    async fn dial(self: &Arc<Self>, addr: EndpointAddr) -> Result<Link, String> {
        let peer = addr.id;
        let work = async {
            let conn = self.ep.connect(addr, ALPN).await.map_err(|e| e.to_string())?;
            let (mut send, recv) = conn.open_bi().await.map_err(|e| e.to_string())?;
            send.write_all(&[STREAM_HELLO]).await.map_err(|e| e.to_string())?;
            Ok::<_, String>(self.register(conn, send, recv, true))
        };
        match tokio::time::timeout(DIAL_TIMEOUT, work).await {
            Ok(r) => r,
            Err(_) => Err(format!("dial {peer}: timed out")),
        }
    }

    /// A link is up: keeps it (or the one already there: when both sides dialed at once, both keep
    /// the connection dialed by the smaller id), and starts reading it. Returns the link kept.
    fn register(self: &Arc<Self>, conn: Connection, send: SendStream, recv: RecvStream, outgoing: bool) -> Link {
        let peer = conn.remote_id();
        let gen = self.gen.fetch_add(1, Ordering::Relaxed);
        let new = Link { conn: conn.clone(), send: Arc::new(tokio::sync::Mutex::new(send)), outgoing, gen, at: std::time::Instant::now() };
        let dialer_is_small = |l: &Link| {
            let dialer = if l.outgoing { self.me } else { peer };
            let other = if l.outgoing { peer } else { self.me };
            dialer.as_bytes() < other.as_bytes()
        };
        let (kept, loser, up) = {
            let mut links = self.links.lock().unwrap();
            match links.get(&peer).cloned() {
                Some(old) if old.conn.close_reason().is_none() => {
                    let redialed = !outgoing && old.at.elapsed() > SIMULTANEOUS;
                    if redialed || dialer_is_small(&new) || !dialer_is_small(&old) {
                        links.insert(peer, new.clone());
                        (new.clone(), Some(old), false)
                    } else {
                        (old, Some(new.clone()), false)
                    }
                }
                _ => {
                    links.insert(peer, new.clone());
                    (new.clone(), None, true)
                }
            }
        };
        if up {
            self.emit(Event::PeerUp { peer: peer.to_string(), outgoing });
        }
        if let Some(l) = loser {
            tokio::spawn(async move {
                tokio::time::sleep(DUP_GRACE).await;
                l.conn.close(CLOSE_DUP.into(), b"dup");
            });
        }
        self.spawn_readers(new, recv);
        kept
    }

    fn spawn_readers(self: &Arc<Self>, link: Link, mut recv: RecvStream) {
        let peer = link.conn.remote_id();
        let p = peer.to_string();
        // reliable frames: u32 big-endian length, then the bytes
        let s = self.clone();
        let conn = link.conn.clone();
        let pp = p.clone();
        tokio::spawn(async move {
            loop {
                let mut len = [0u8; 4];
                if recv.read_exact(&mut len).await.is_err() {
                    break;
                }
                while s.full() {
                    tokio::time::sleep(Duration::from_millis(50)).await;
                }
                let n = u32::from_be_bytes(len) as usize;
                let most = if s.is_known(&peer) { MAX_FRAME } else { STRANGER_FRAME };
                if n > most {
                    conn.close(CLOSE_PROTO.into(), b"frame too large");
                    break;
                }
                let mut buf = vec![0u8; n];
                if recv.read_exact(&mut buf).await.is_err() {
                    break;
                }
                s.emit(Event::Message { peer: pp.clone(), data: buf, reliable: true });
            }
        });
        // datagrams
        let s = self.clone();
        let conn = link.conn.clone();
        let pp = p.clone();
        tokio::spawn(async move {
            while let Ok(d) = conn.read_datagram().await {
                if s.full() {
                    continue;
                }
                s.emit(Event::Message { peer: pp.clone(), data: d.to_vec(), reliable: false });
            }
        });
        // path changes
        let s = self.clone();
        let conn = link.conn.clone();
        let gen = link.gen;
        tokio::spawn(async move {
            let mut events = conn.path_events();
            // told once per change of the selected path (paths open and close around it often)
            let mut last = String::new();
            let current = |s: &Shared| s.links.lock().unwrap().get(&peer).map(|l| l.gen) == Some(gen);
            if current(&s) {
                emit_path(&s, &conn, &mut last);
            }
            while let Some(e) = events.next().await {
                if matches!(e, PathEvent::Selected { .. } | PathEvent::Lagged { .. } | PathEvent::Closed { .. }) && current(&s) {
                    emit_path(&s, &conn, &mut last);
                }
            }
        });
        // the end of the link
        let s = self.clone();
        let conn = link.conn;
        tokio::spawn(async move {
            let why = conn.closed().await;
            let mine = {
                let mut links = s.links.lock().unwrap();
                if links.get(&peer).map(|l| l.gen) == Some(gen) {
                    links.remove(&peer);
                    true
                } else {
                    false
                }
            };
            if mine {
                s.emit(Event::PeerDown { peer: p, reason: why.to_string() });
            }
        });
    }
}

fn emit_path(s: &Shared, conn: &Connection, last: &mut String) {
    let paths = conn.paths();
    if let Some(p) = paths.iter().find(|p| p.is_selected()) {
        let addr = p.remote_addr().to_string();
        if *last == addr {
            return;
        }
        *last = addr;
        s.emit(Event::Path {
            peer: conn.remote_id().to_string(),
            direct: p.is_ip(),
            rtt_ms: p.rtt().as_millis() as u64,
            addr: p.remote_addr().to_string(),
        });
    }
}

/// The queue of one peer: dials when needed, then writes in order.
async fn sender(s: Arc<Shared>, peer: EndpointId, mut rx: mpsc::UnboundedReceiver<Out>) {
    while let Some(out) = rx.recv().await {
        let link = match (&out, s.link(&peer)) {
            (Out::Dial(_), Some(_)) => continue,
            (_, Some(l)) => l,
            (o, None) => {
                let addr = match o {
                    Out::Dial(a) => a.clone(),
                    Out::Data(..) => EndpointAddr::new(peer),
                };
                match s.dial(addr).await {
                    Ok(l) => l,
                    Err(e) => {
                        // what waited for this dial is given up with it
                        let mut lost = Vec::new();
                        if let Out::Data(_, _, t) = o {
                            lost.push(*t);
                        }
                        while let Ok(o) = rx.try_recv() {
                            if let Out::Data(_, _, t) = o {
                                lost.push(t);
                            }
                        }
                        s.emit(Event::SendFailed { peer: peer.to_string(), reason: format!("{e} ({} messages dropped)", lost.len()) });
                        for t in lost.into_iter().filter(|t| *t != 0) {
                            s.emit(Event::Sent { peer: peer.to_string(), token: t, ok: false });
                        }
                        continue;
                    }
                }
            }
        };
        let Out::Data(data, reliable, token) = out else { continue };
        let r = if reliable {
            if data.len() > MAX_FRAME {
                Err(format!("frame of {} bytes, over {MAX_FRAME}", data.len()))
            } else {
                let mut w = link.send.lock().await;
                let len = (data.len() as u32).to_be_bytes();
                match w.write_all(&len).await {
                    Ok(()) => w.write_all(&data).await.map_err(|e| e.to_string()),
                    Err(e) => Err(e.to_string()),
                }
            }
        } else {
            link.conn.send_datagram(data).map_err(|e| e.to_string())
        };
        let ok = r.is_ok();
        if let Err(e) = r {
            s.emit(Event::SendFailed { peer: peer.to_string(), reason: e });
        }
        if token != 0 {
            s.emit(Event::Sent { peer: peer.to_string(), token, ok });
        }
    }
}
