# iroh in Teluma

iroh is n0's peer-to-peer QUIC stack: an endpoint is named by an Ed25519 public key, and a connection to it goes
through a relay first, then moves to a direct path when hole punching succeeds. Teluma ships it as its own Rust
library, `libteluma_iroh.so` (`native/iroh/`), called over plain JNI: no uniffi, no JNA, no kotlinx-coroutines,
and no Java library at all. This is "tier B" of the transport study: endpoint + Mainline DHT and mDNS lookup +
gossip + rooms found from a code, with no server of ours.

Status: wired into the device link as a third way (`feature/link/IrohTransport.kt`, see "The device link over iroh"),
beside the local network and Nostr; in debug builds by default, in release builds with `teluma.iroh=true`.

## Architecture

```
Kotlin (app)                                 Rust (native/iroh)
feature/link/iroh/Iroh.kt   ──JNI calls──▶   jni.rs      static natives of IrohJni; a handle is a Box<Handle> as a long
  Iroh.Event ◀── executor ◀── onNative ◀──   handle.rs   tokio runtime (2 "iroh-rt" workers) + one command task (in order)
                                                         + the "iroh-events" thread, attached to the JVM
                                             node.rs     endpoint, links, gossip topics, rooms (no JNI: tested on the host)
                                             log.rs      iroh's tracing → logcat, tag TelumaIroh
```

- **Calls never block**: each queues a command; one task runs them in order once the endpoint is bound. Sends to one
  peer go through that peer's queue, which dials if needed, so messages to a peer leave in order. Only `close`
  blocks (up to ~6 s: links closed with a goodbye, endpoint closed, runtime shut down, events thread joined), and
  `Iroh.close()` does it on a thread of its own. The tests check that no `iroh-*` thread survives a close.
- **Events** come out on our `iroh-events` thread (attached to the JVM once, detached when it ends), which calls
  `Iroh.onNative`; the wrapper hands them to the `Executor` given to `start` and drops anything after `close`.
- **Process-wide state**: `Iroh.init(context)` once (iroh reads the DNS servers through ConnectivityManager, so it
  needs the application context and the JavaVM, kept for the process). An `Iroh` belongs to whoever starts it, not to
  an Activity: recreating an Activity does not touch it (the bench keeps its endpoint in a process object).
- **Identity**: the endpoint id is the public key of a 32-byte secret the app stores. It is Ed25519, not the
  secp256k1 Nostr key: the plan is to carry it in the sealed status (`st`), so every transport learns device id →
  endpoint id from a message the group key authenticates. Kotlin never does Ed25519 arithmetic (`Iroh.start` returns
  the id; the id is opaque hex).

### Links (ALPN `teluma/link/1`)

- One QUIC connection per peer. The dialer opens one bidirectional stream and writes a version byte (`1`); both
  sides then use that stream for **reliable** messages: `u32` big-endian length + bytes, up to 1 MiB.
- **Best-effort** messages are single QUIC datagrams (lost if the path drops them; refused, as `SendFailed`, when
  larger than the path allows, about 1.1 kB).
- If both sides dial at once (two links within 3 s), both keep the connection dialed by the smaller id; the other
  closes after 3 s, so what was written on it still arrives. A peer that dials while an older link is up has lost that
  one (its process restarted, its network changed): its new connection is kept whatever the ids (else the other side
  would keep writing on a dead link until QUIC's idle timeout, ~30 s).
- `send(..., token)`: with a token, `Sent(peer, token, ok)` says what became of that message (written on a live link,
  or handed to the path for a datagram; or not: dial failed, link closed, datagram too large).
- `PeerUp` / `PeerDown` follow the link kept; `Path` reports each change of the selected path: direct (an IP path)
  or relay, with its round trip. `peerInfo(peer)` gives every open path, the packets sent and lost, as JSON.
- Anyone who learns an endpoint's id may link to it. Those the app did not name (`connect`, `addAddr`) are held to 32
  links together, 10 s to say the version byte, and frames of 256 KiB. Past 4 MiB of messages not yet read by the app,
  the streams are not read (QUIC slows the senders) and datagrams are dropped. Teluma opens the group's seal on the
  events thread: what does not open never reaches the main thread, and an endpoint that sends 8 of them is cut off.
- Gossip and room messages are **not authenticated by author** (`from` is the neighbour that passed it on): the app
  must seal or sign them, as Link already seals with the group key.

### Address lookup and relays (`Iroh.Options`)

| Option | What | Server |
|---|---|---|
| `relays` (+ `relayUrls`) | n0's public relays, or the URLs given, or none (direct only) | n0, or anyone's |
| `n0Dns` | pkarr publish + resolve through `dns.iroh.link` | n0 |
| `dht` | pkarr records on the Mainline DHT (`iroh-mainline-address-lookup`); only the home relay is published unless `dhtIp` | none |
| `mdns` | announce + find endpoints on the LAN (`iroh-mdns-address-lookup`, service `teluma`); needs a Wi-Fi `MulticastLock` | none |
| always | `addAddr` / `connect(addr)`: addresses learnt another way (LAN, QR, a message) | none |

### Rooms from a code

`joinRoom(secret)` derives `topic = SHA-256("teluma-iroh-room-topic-v1" ‖ secret)` and
`dhtSecret = SHA-256("teluma-iroh-room-dht-v1" ‖ secret)`, and hands them to `distributed-topic-tracker`: each member
writes a signed, encrypted record (its id and its neighbours) on the Mainline DHT under keys derived from the topic,
the secret and the current minute; the others read them and join the gossip topic through those ids. No server,
no address index. `Iroh.roomSecret(code)` is a SHA-256 of the code for trials; the real wiring should pass a key
labelled from the group's scrypt seed, so the records cannot be found from the code without that work.

Measured on the host, real DHT (`cargo test -- --ignored`): three nodes found each other in **28 s** from cold DHT
nodes. Each room runs its own DHT node (distributed-topic-tracker's design): one more UDP socket and its traffic.

### Crates (pinned exactly, Cargo.lock committed)

| Crate | Version | Features |
|---|---|---|
| iroh | 1.7.0 | `tls-ring`, `portmapper` (UPnP / PCP / NAT-PMP); no metrics, no platform verifier (webpki roots embedded) |
| iroh-gossip | 0.103.0 | `net` |
| iroh-mainline-address-lookup | 0.6.1 | |
| iroh-mdns-address-lookup | 0.6.1 | |
| distributed-topic-tracker | 0.3.8 | `iroh-gossip` |
| jni | 0.22.5 | |
| tokio 1.55.0, bytes 1.12.2, n0-future 0.3.2, sha2 0.11.3, tracing 0.1.45, tracing-subscriber 0.3.24 | | minimal |

Toolchain: Rust 1.101.0 (`native/iroh/rust-toolchain.toml`), cargo-ndk 4.1.2, NDK 30.0.16248370, minSdk 26.
Two DHT implementations are linked (n0's `n0_mainline` for address lookup, `mainline` 8 for rooms): a size cost
to remove later by writing the room records with one of them.

## Build

- Gradle property **`teluma.iroh`** (gradle.properties): `debug` (default: debug builds only), `true` (release too),
  `false` (never; no Rust needed). With it, `:app:buildIroh` runs `scripts/build-iroh.sh` before the JNI libraries
  are merged; the .so files land in `app/build/iroh-jniLibs/<abi>/`. Without the library, `Iroh.available` is false.
- By hand: `scripts/build-iroh.sh [abi...]` (needs rustup, `cargo install cargo-ndk --version 4.1.2 --locked`, and
  the NDK under `$ANDROID_HOME/ndk/` or `ANDROID_NDK_HOME`). Release profile: fat LTO, `opt-level = "z"`,
  one codegen unit, `panic = "unwind"` (a panic ends its task or its call, not the app), stripped.
- Host tests: `cd native/iroh && cargo test` (loopback, no network); `cargo test -- --ignored` adds the real-DHT room.
- CI: `.forgejo/workflows/iroh.yml` runs `cargo test` when `native/iroh` changes (rustup pinned and sha256-checked, cached with
  the crates and `target/`: `.forgejo/actions/rust`). The app is built with `-Pteluma.iroh=$TELUMA_IROH` (repository variable,
  default `debug`: release APKs without iroh, and then neither Rust nor the NDK is installed there; `true` brings both in).

Sizes on 2026-12-24 (stripped .so; APK stores native libraries compressed, so the APK grows by about the compressed size):

| ABI | .so | compressed (gzip -9) |
|---|---|---|
| arm64-v8a | 12.68 MB | 5.6 MB |
| armeabi-v7a | 7.87 MB | 4.2 MB |
| x86_64 | 14.80 MB | 5.6 MB |
| x86 | 15.30 MB | 6.0 MB |

Release APKs (R8, signed), without → with iroh (`-Pteluma.iroh=true`), 2026-12-08:

| APK | without | with | delta |
|---|---|---|---|
| arm64-v8a | 15.86 MB | 20.52 MB | +4.65 MB (+29%) |
| armeabi-v7a | 15.42 MB | 18.92 MB | +3.50 MB (+23%) |
| x86_64 | 16.89 MB | 21.67 MB | +4.79 MB (+28%) |
| x86 | 16.57 MB | 21.60 MB | +5.03 MB (+30%) |
| universal | 53.05 MB | 71.01 MB | +17.97 MB (+34%) |

Less than the published Kotlin artifact (+6 to +7 MB per ABI with JNA and coroutines), with DHT, mDNS and gossip in.

## The bench (debug builds)

`IrohLabActivity` (debug source set, exported): a screen with the id, its QR code and buttons, and the same commands
from adb. Every result is a logcat line of tag `TelumaIrohLab`; measurements start with `M `.

On devices that carry the released (release-signed) Teluma, build the bench beside it, as another package with its
own data: `./gradlew :app:assembleDebug -Pteluma.debugIdSuffix=.lab`, then `adb install -r` the APK of the device's ABI.
On Android 17, grant the local network permission to the bench (`adb shell pm grant com.thoxy.teluma.lab
android.permission.ACCESS_LOCAL_NETWORK`), else mDNS and LAN paths are refused.

```
P=com.thoxy.teluma.lab/com.thoxy.teluma.feature.link.iroh.IrohLabActivity
lab() { adb -s "$1" shell am start -n $P --es cmd "\"$2\""; }
lab TV 'start'                       # or: start norelay | nodht | nodns | nomdns | dhtip | fresh | log=iroh=debug
adb -s TV logcat -s TelumaIrohLab    # "M ready", "M relay connected=true", the address
lab PHONE 'start'
lab PHONE 'connect <TV id>'          # or the full address: '<id> relay:<url> <ip:port>'
lab PHONE 'ping <TV id> 200 50'      # 200 x (stream + datagram), one every 50 ms
lab PHONE 'stats'                    # paths, RTT, packets lost, RSS
lab TV 'room K7QM2XVD9RTA'; lab PHONE 'room K7QM2XVD9RTA'; lab PHONE 'say hello'
lab PHONE 'netchange'                # or switch Wi-Fi off: "M netchange" then the next "M path"
lab PHONE 'stop'
```

Lines to collect: `M ready ms`, `M relay connected … ms`, `M peerup … connect_ms`, `M path … direct rtt_ms
since_connect_ms`, `M direct … since_connect_ms`, `M ping … loss_pct rtt_med rtt_p90`, `M neighbor … since_room_ms`,
`M stats … rss`, `M peer {json}`, `M sendfailed`.

### Measurement checklist (from the study)

1. The library works at all: bind, connect, a stream round trip, on API 26 and a current device.
2. APK size per ABI after R8, against 15.4-16.6 MB today.
3. Memory: RSS idle and with three peers, on a 1-2 GB TV box next to libmpv (`stats`).
4. Idle cost: packets and wake-ups per minute with zero and two peers; battery over one hour, screen on.
5. Time to first message from a cold start: n0 DNS lookup, and Mainline lookup (`start nodns`), on Wi-Fi and 4G.
6. Direct-path share over 20+ network pairs (home fibre, 4G/5G of two carriers, guest Wi-Fi, CGNAT, IPv6-only
   mobile): how often, how fast, RTT in both states.
7. Relay-off test (`start norelay`) on the same pairs.
8. Network change (Wi-Fi ↔ 4G) with a link open: time to recover.
9. Relay limits: key bursts through the relay path (`ping <id> 1000 5` with a relayed path).
10. DHT bootstrap success and time on mobile networks (`room`), and two devices behind one public address.

## First results on devices (2026-12-08)

Tablet: arm64, Android 17 (API 37). TV box: armeabi-v7a (32-bit), Android 14, on the home LAN (fibre, NAT + IPv6).
Bench package `com.thoxy.teluma.lab`. Each ping run: 30-200 × (one stream message + one datagram).

| What | Result |
|---|---|
| Library loads and runs | yes on both, incl. the 32-bit armeabi-v7a box; bind 60-550 ms, home relay connected 0.4-1.3 s after start |
| Idle endpoint RSS | +8.5 MB (TV), +10.8 MB (tablet), against the bench process without an endpoint |
| Threads | `iroh-rt` workers + `iroh-events` while running; none left after `stop` (also 3 stop/start cycles); the link survives the activity being destroyed and reopened |
| Same LAN, all on | connect 29-64 ms, direct from the first path (LAN IPv6), RTT med 8.5 ms, 0 / 200 datagrams lost |
| Same LAN, relays + n0 DNS + DHT off (mDNS only), dial by bare id | connect 216 ms, direct, RTT med 8.4 ms, 0 % loss: mDNS lookup works on both |
| Android 17 without `ACCESS_LOCAL_NETWORK` | mDNS send fails (EPERM) and LAN addresses are unusable; the link still went direct through the router's public address (hairpin), RTT 9 ms. The app must hold that permission (it is a runtime permission on API 37) |
| WAN: TV (home) ↔ tablet (4G through a phone hotspot: double NAT, carrier IPv6), n0 DNS, dial by id | connect 309 ms on the relay (RTT 92-136 ms), **direct after 567 ms** over IPv4 (hole punch through the double NAT), RTT med 84 ms (min 52), 0 / 30 datagrams lost |
| WAN, Mainline DHT lookup only (`nodns`, 40 s after start) | connect 2.3 s (DHT lookup), direct after 2.6 s (IPv6 first, then IPv4; the selected path switches between them a few times), RTT med 128 ms, 0 % loss |
| WAN, relays off (`norelay`), dial with the TV's address text | connect 165 ms, direct over IPv6 (the home router lets it in), RTT med 114 ms, 0 % loss. Works here because the TV side is reachable (IPv6 / UPnP); two NATed IPv4-only sides would not connect |
| Room from a code (DHT), same LAN and WAN | both members see each other after **10.0-10.6 s**, messages pass both ways |

Not measured yet: see the checklist above (idle packets and battery, a pair without any IPv6, two carriers, CGNAT
on both sides, a TV box with 1-2 GB, network change Wi-Fi ↔ 4G with a link open, relay rate limits, Android 8).

## The device link over iroh (`IrohTransport`)

- **Identity**: a 32-byte secret kept as `link_iroh`; the endpoint id goes in the sealed status (`ik`, and `ia` its
  address as text, ≤600 chars). Peers learn `addrs["iroh"]` only from a fresh sealed status; the endpoints of the
  devices the group remembers are kept in `link_iroh_peers`. A device without iroh (1.2, a release built without it)
  says neither and keeps working over the local network and Nostr.
- **Startup** (`Link.start`, called from `App.onCreate`): on the `link-keys` thread the endpoint starts and dials every
  kept endpoint with its last address (n0 DNS, DHT and mDNS run too); its events wait in a buffer until the way exists
  on the main thread. The room is never on that path.
- **Sending**: `pick()` orders the ways for one device: this network, its iroh link, then the rooms (Nostr); with no
  room up, a way that knows the device tries it anyway (iroh dials). RELIABLE → the stream; QUICK (key presses) → a
  datagram when ≤1 kB. A send's `done` is its `Sent` event, and counts only while the link brought something in the
  last 25 s (QUIC would report writes on a dead link as fine for ~30 s).
- **Receiving**: the same sealed messages as the other ways, opened by `Link`. A message counts as straight from its
  device (fresh, like one of the local network) only when the link's endpoint is that device's (`IrohTransport.bound`).
- **Reachability**: way up = home relay connected or a link up. `reaches(peer)` = link up and heard within 25 s.
  The group is reachable when Nostr has a majority, or every other device is reached by a way of its own.
- **Recovery**: a link that said nothing for 25 s, or 4 s after a network change (the status asked for then got no
  answer), is closed and dialed again; a device not linked is dialed when a status is sent (backing off 15 s → 5 min).
  `networkChange()` from the default-network callback.
- **Room**: secret = labelled from the group key (scrypt seed). Joined in the background: always without Nostr (WAN
  pairing, a lost device); with Nostr only when its relays fail too and a device is missing; left 5 min after it is
  no longer wanted. A room member is greeted with a sealed status (`Link.greetIroh`); nothing of it is trusted before.
- **Switches**: `Link.setWays(nostr, iroh)` (prefs `link_nostr=off`, `link_iroh_way=off`), for trials of iroh + LAN only.
- **Bench**: debug builds take `link join|ways|name|state|claim|release|take|remote|keys` from adb, through
  `IrohLabActivity` or, without taking the screen and with the process kept unfrozen, `IrohLabService`
  (`am start-foreground-service -n <pkg>/com.thoxy.teluma.feature.link.iroh.IrohLabService --es cmd "'link state'"`).

### Measurements of the wired link (2026-12-08)

TV box (armv7, API 34, home fibre) and tablet (arm64, API 37, 4G through a phone hotspot: double NAT), test installs
`com.thoxy.teluma.lab`, a test account limited to 1 stream that exists nowhere (nothing was ever opened).
Times from the process start ("launch").

| What | Nostr + iroh | iroh + LAN only (Nostr off) |
|---|---|---|
| TV launch → iroh link up (dial by kept address) | 1.5-1.8 s (endpoint started at ~0.7 s, the box's app start) | 1.5-1.7 s |
| Tablet launch → iroh link up | 0.35-0.53 s | — |
| TV launch → first stream allowed (tablet holds nothing) | 2.0-2.8 s (claim issued at ~1.0-1.2 s; was 5.1 s before the startup fixes) | 1.96-2.58 s |
| TV launch → refused, tablet holds the slot (FULL) | 1.93-2.07 s | — |
| Take-over: tablet asks → TV stops | 58-151 ms one way (median ~76), `took` back in 108-267 ms | 109-292 ms, `took` 193-368 ms |
| Remote key, tablet (4G) → TV, one way | median 70 ms, p90 104 (datagram, direct) | median 80 ms, p90 155 |
| Same over Nostr only (iroh off) | median 186-191 ms, p90 227-277 | — |
| WAN pairing (code typed on both) | ~8 s with Nostr (6 s of it scrypt on the box) | 22.6 s through the room, direct at 25 s |
| Tablet offline 20 s, back | Nostr back in 0.6 s; iroh redialed after 4 s, direct at 4.2 s (before the recheck: stale until QUIC's ~30 s timeout) | |
| Tablet gone, TV claims (Nostr off) | | refused "unreachable" after 8.1 s (Play anyway offered) |
| Tablet gone, TV holds the slot (Nostr off) | | TV stops (fence) 56 s later, before the tablet stops counting it (100 s) |

Network switches of the tablet with the link open (times from the tap on the network; Wi-Fi joins in 0.5-1.9 s):

| Switch | Result |
|---|---|
| 4G → home LAN | link kept (no redial), LAN path (192.168.1.x, 3-8 ms) at +1.2-2.4 s; both devices see each other "at home" (relay offered) at +0.6-3.5 s |
| home LAN → 4G | tablet drops its LAN state at once; TV drops it at +1.2-5.6 s ("left this network", from the tablet's fresh status; before: up to 70 s); iroh redialed at +4.5 s, up at +4.7 s, direct by +6 s |
| Wi-Fi off 20 s, on (same 4G hotspot) | see above; no duplicate link, no slot left behind |

Three cycles of switches: threads of the link stable (5 Nostr sockets, one `iroh-events`), sockets and fds flat, no
holds left on either device.

Not measured: a LAN pair from cold, a real IP change on 4G (the hotspot gave the same address back), battery over an
hour, idle packets, a device of 1.2 in the same group, two carriers / CGNAT on both sides.
