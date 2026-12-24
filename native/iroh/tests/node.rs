//! In-process tests: endpoints on 127.0.0.1 without relays or lookups (no network needed), except
//! `room_from_code_on_dht`, which uses the real Mainline DHT (run with `cargo test -- --ignored`).

use std::{
    sync::mpsc::Receiver,
    time::{Duration, Instant},
};

use teluma_iroh::{
    handle::Handle,
    node::{self, Event, Node, Options, Relays},
};

fn secret(n: u8) -> [u8; 32] {
    let mut s = [n; 32];
    s[0] = 0x42;
    s
}

fn local(n: u8) -> Options {
    Options { secret: secret(n), relays: Relays::Disabled, n0_dns: false, dht: false, dht_ip: false, mdns: false, localhost: true, queued: Default::default() }
}

/// An endpoint the app did not name may not send frames as large as the others, nor keep every link.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn strangers_are_bounded() {
    let (a, arx) = start(20).await;
    let (b, brx) = start(21).await;
    let bid: iroh::EndpointId = b.id().parse().unwrap();
    a.connect(node::parse_addr(&b.addr()).unwrap());
    wait(&arx, 10, |e| matches!(e, Event::PeerUp { .. }).then_some(())).await;
    // b was never told of a: its large frame closes the link
    a.send(bid, vec![1; node::STRANGER_FRAME + 1], true);
    wait(&brx, 10, |e| matches!(e, Event::PeerDown { .. }).then_some(())).await;
    // told of it (its bare id is enough), the same frame is taken
    b.add_addr(node::parse_addr(&a.id()).unwrap());
    wait(&arx, 10, |e| matches!(e, Event::PeerDown { .. }).then_some(())).await;
    a.send(bid, vec![2; node::STRANGER_FRAME + 1], true);
    wait(&brx, 15, |e| matches!(e, Event::Message { data, .. } if data.len() == node::STRANGER_FRAME + 1).then_some(())).await;
    a.close().await;
    b.close().await;
}

async fn start(n: u8) -> (Node, Receiver<Event>) {
    let (tx, rx) = std::sync::mpsc::channel();
    let node = Node::start(local(n), tx).await.expect("start");
    (node, rx)
}

/// Waits for the first event `f` accepts (others are dropped).
async fn wait<T>(rx: &Receiver<Event>, secs: u64, mut f: impl FnMut(&Event) -> Option<T>) -> T {
    let end = Instant::now() + Duration::from_secs(secs);
    loop {
        while let Ok(e) = rx.try_recv() {
            if let Some(t) = f(&e) {
                return t;
            }
        }
        assert!(Instant::now() < end, "timed out waiting for an event");
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
}

#[test]
fn addr_text_round_trip() {
    let id = node::id_of(&secret(1));
    assert_eq!(id.len(), 64);
    let text = format!("{id} relay:https://relay.example.org./ 192.168.1.2:4433 [fe80::1]:5");
    let a = node::parse_addr(&text).unwrap();
    assert_eq!(a.id.to_string(), id);
    assert_eq!(a.addrs.len(), 3);
    assert_eq!(node::parse_addr(&node::format_addr(&a)).unwrap(), a);
    assert!(node::parse_addr("nope").is_none());
    let (t1, d1) = node::room_keys(b"K7QM2XVD9RTA");
    let (t2, _) = node::room_keys(b"K7QM2XVD9RTB");
    assert_ne!(t1, t2);
    assert_ne!(t1, d1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn two_endpoints_frames_and_datagrams() {
    let (a, arx) = start(1).await;
    let (b, brx) = start(2).await;
    let bid: iroh::EndpointId = b.id().parse().unwrap();
    let aid = a.id();

    let t0 = Instant::now();
    a.connect(node::parse_addr(&b.addr()).unwrap());
    wait(&arx, 10, |e| matches!(e, Event::PeerUp { outgoing: true, .. }).then_some(())).await;
    println!("connect: {:?}", t0.elapsed());
    let path = wait(&arx, 10, |e| match e {
        Event::Path { direct, rtt_ms, .. } => Some((*direct, *rtt_ms)),
        _ => None,
    })
    .await;
    assert!(path.0, "a localhost path is direct");

    // reliable: in order, sizes from 0 to 200 kB
    let sizes = [0usize, 1, 5, 1500, 64 * 1024, 200 * 1024, 3];
    for (i, n) in sizes.iter().enumerate() {
        a.send(bid, vec![i as u8; *n], true);
    }
    let mut got = Vec::new();
    while got.len() < sizes.len() {
        let (data, peer) = wait(&brx, 10, |e| match e {
            Event::Message { peer, data, reliable: true } => Some((data.clone(), peer.clone())),
            _ => None,
        })
        .await;
        assert_eq!(peer, aid);
        got.push(data);
    }
    for (i, n) in sizes.iter().enumerate() {
        assert_eq!(got[i].len(), *n);
        assert!(got[i].iter().all(|x| *x == i as u8));
    }

    // best-effort: datagrams (on loopback nothing is lost)
    for i in 0..50u8 {
        a.send(bid, vec![i; 100], false);
    }
    let mut n = 0;
    while n < 50 {
        wait(&brx, 10, |e| matches!(e, Event::Message { reliable: false, .. }).then_some(())).await;
        n += 1;
    }
    // a datagram over the path's size is refused, not split
    a.send(bid, vec![0; 64 * 1024], false);
    wait(&arx, 10, |e| matches!(e, Event::SendFailed { .. }).then_some(())).await;

    // tracked sends: each says what became of it, by its token
    a.send_tracked(bid, vec![7; 10], true, 41);
    a.send_tracked(bid, vec![0; 64 * 1024], false, 42);
    let t41 = wait(&arx, 10, |e| match e { Event::Sent { token: 41, ok, .. } => Some(*ok), _ => None }).await;
    let t42 = wait(&arx, 10, |e| match e { Event::Sent { token: 42, ok, .. } => Some(*ok), _ => None }).await;
    assert!(t41 && !t42);

    // the other way, on the same link
    let aid_parsed: iroh::EndpointId = aid.parse().unwrap();
    b.send(aid_parsed, b"pong".to_vec(), true);
    let d = wait(&arx, 10, |e| match e {
        Event::Message { data, reliable: true, .. } => Some(data.clone()),
        _ => None,
    })
    .await;
    assert_eq!(d, b"pong");
    let info = a.peer_info(bid).unwrap();
    assert!(info.contains("\"selected\":true"), "{info}");

    a.close().await;
    let reason = wait(&brx, 10, |e| match e {
        Event::PeerDown { reason, .. } => Some(reason.clone()),
        _ => None,
    })
    .await;
    println!("down: {reason}");
    b.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn both_dial_at_once_one_link_survives() {
    let (a, arx) = start(3).await;
    let (b, brx) = start(4).await;
    let aid: iroh::EndpointId = a.id().parse().unwrap();
    let bid: iroh::EndpointId = b.id().parse().unwrap();
    a.add_addr(node::parse_addr(&b.addr()).unwrap());
    b.add_addr(node::parse_addr(&a.addr()).unwrap());
    for i in 0..20u8 {
        a.send(bid, vec![i], true);
        b.send(aid, vec![i], true);
    }
    for rx in [&arx, &brx] {
        let mut seen = Vec::new();
        while seen.len() < 20 {
            let d = wait(rx, 15, |e| match e {
                Event::Message { data, reliable: true, .. } => Some(data[0]),
                _ => None,
            })
            .await;
            seen.push(d);
        }
        seen.sort();
        assert_eq!(seen, (0..20).collect::<Vec<u8>>());
    }
    // after the duplicate is closed, each side still has one link and it works
    tokio::time::sleep(Duration::from_secs(4)).await;
    assert_eq!(a.peers().len(), 1);
    assert_eq!(b.peers().len(), 1);
    a.send(bid, b"after".to_vec(), true);
    wait(&brx, 10, |e| matches!(e, Event::Message { data, .. } if data == b"after").then_some(())).await;
    a.close().await;
    b.close().await;
}

/// A peer that comes back (a new process: same key, the old link never closed) is linked again at
/// once, whatever the ids: the side that still has the old link does not keep writing on it.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_peer_that_comes_back_is_linked_again() {
    // `old` dials first; the duplicate rule alone would keep its link when its id is the smaller
    let (mut x, mut xrx) = start(8).await;
    let (mut y, mut yrx) = start(9).await;
    if x.id() > y.id() {
        std::mem::swap(&mut x, &mut y);
        std::mem::swap(&mut xrx, &mut yrx);
    }
    let xid: iroh::EndpointId = x.id().parse().unwrap();
    x.connect(node::parse_addr(&y.addr()).unwrap());
    wait(&xrx, 10, |e| matches!(e, Event::PeerUp { .. }).then_some(())).await;
    tokio::time::sleep(Duration::from_millis(3500)).await;
    // y "restarts": a second endpoint with its key (the first one is left as it is, its link open)
    let seed = if y.id() == node::id_of(&secret(9)) { 9 } else { 8 };
    let (y2, y2rx) = start(seed).await;
    y2.add_addr(node::parse_addr(&x.addr()).unwrap());
    y2.send(xid, b"back".to_vec(), true);
    wait(&xrx, 10, |e| matches!(e, Event::Message { data, .. } if data == b"back").then_some(())).await;
    // what x says now goes to the new one
    let yid: iroh::EndpointId = y2.id().parse().unwrap();
    x.send(yid, b"to the new one".to_vec(), true);
    wait(&y2rx, 10, |e| matches!(e, Event::Message { data, .. } if data == b"to the new one").then_some(())).await;
    drop(yrx);
    x.close().await;
    y.close().await;
    y2.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn gossip_between_three() {
    let (a, arx) = start(5).await;
    let (b, brx) = start(6).await;
    let (c, crx) = start(7).await;
    let aid: iroh::EndpointId = a.id().parse().unwrap();
    let a_addr = node::parse_addr(&a.addr()).unwrap();
    b.add_addr(a_addr.clone());
    c.add_addr(a_addr);
    let topic = [7u8; 32];
    a.join_topic(topic, vec![]).await.unwrap();
    b.join_topic(topic, vec![aid]).await.unwrap();
    c.join_topic(topic, vec![aid]).await.unwrap();
    for rx in [&brx, &crx] {
        wait(rx, 15, |e| matches!(e, Event::Neighbor { up: true, .. }).then_some(())).await;
    }
    // c may not yet know b directly: messages go through a either way
    tokio::time::sleep(Duration::from_millis(500)).await;
    assert!(c.broadcast(topic, b"from c".to_vec()));
    for rx in [&arx, &brx] {
        wait(rx, 15, |e| matches!(e, Event::Topic { data, .. } if data == b"from c").then_some(())).await;
    }
    assert!(a.broadcast(topic, b"from a".to_vec()));
    for rx in [&brx, &crx] {
        wait(rx, 15, |e| matches!(e, Event::Topic { data, .. } if data == b"from a").then_some(())).await;
    }
    assert!(!a.broadcast([8u8; 32], b"x".to_vec()), "not joined");
    for n in [a, b, c] {
        n.close().await;
    }
}

/// The handle: calls from a plain thread, events on our thread, close leaves no thread behind.
#[test]
fn handle_lifecycle() {
    // threads of ours (iroh-rt workers, iroh-events): other tests run beside this one in the process
    let threads = || {
        std::fs::read_dir("/proc/self/task")
            .map(|d| {
                d.filter_map(|t| std::fs::read_to_string(t.ok()?.path().join("comm")).ok())
                    .filter(|c| c.starts_with("iroh-"))
                    .count()
            })
            .unwrap_or(0)
    };
    let before = threads();
    for round in 0..3 {
        let (tx, rx) = std::sync::mpsc::channel();
        let tx2 = tx.clone();
        let a = Handle::start(local(8), move |ev| {
            while let Some(e) = ev.next() {
                let _ = tx.send(("a", e));
            }
        })
        .unwrap();
        let b = Handle::start(local(9), move |ev| {
            while let Some(e) = ev.next() {
                let _ = tx2.send(("b", e));
            }
        })
        .unwrap();
        let next = |who: &str, f: &dyn Fn(&Event) -> bool| loop {
            let (w, e) = rx.recv_timeout(Duration::from_secs(10)).expect("event");
            if w == who && f(&e) {
                return e;
            }
        };
        let Event::Ready { addr: b_addr, .. } = next("b", &|e| matches!(e, Event::Ready { .. })) else { unreachable!() };
        assert!(a.connect(&b_addr));
        assert!(a.send(b.id(), b"hi".to_vec(), true));
        next("b", &|e| matches!(e, Event::Message { data, .. } if data == b"hi"));
        assert!(!a.send("not an id", vec![], true));
        a.close();
        b.close();
        println!("round {round}: threads {before} -> {}", threads());
    }
    // runtime workers, blocking pool and events threads are all gone
    assert_eq!(threads(), before, "threads leaked");
}

/// Room from a code over the real Mainline DHT: three nodes with the same secret find each other.
/// Needs Internet (UDP to DHT nodes); takes up to a few minutes.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore]
async fn room_from_code_on_dht() {
    let mut nodes = Vec::new();
    for n in 10..13u8 {
        // localhost endpoints: they reach each other once the DHT told them who is in the room
        let (node, rx) = start(n).await;
        nodes.push((node, rx));
    }
    // the endpoints must learn each other's addresses: in the app the DHT / n0 lookups do it; here they share
    // the loopback addresses so that only the room bootstrap is tested
    let addrs: Vec<_> = nodes.iter().map(|(n, _)| node::parse_addr(&n.addr()).unwrap()).collect();
    for (n, _) in &nodes {
        for a in &addrs {
            n.add_addr(a.clone());
        }
    }
    let secret = format!("teluma-test-room-{}", std::process::id());
    let t0 = Instant::now();
    let mut topic = [0u8; 32];
    for (n, _) in &nodes {
        topic = n.join_room(secret.as_bytes()).await.unwrap();
    }
    for (_, rx) in &nodes {
        wait(rx, 240, |e| matches!(e, Event::Neighbor { up: true, .. }).then_some(())).await;
    }
    println!("room joined by all three in {:?}", t0.elapsed());
    assert!(nodes[0].0.broadcast(topic, b"hello room".to_vec()));
    for (_, rx) in &nodes[1..] {
        wait(rx, 60, |e| matches!(e, Event::Topic { data, .. } if data == b"hello room").then_some(())).await;
    }
    for (n, _) in nodes {
        n.close().await;
    }
}
