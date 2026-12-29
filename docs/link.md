# Linked devices

The Teluma devices of a household (TVs, phones, tablets), joined in a **group**, know what each other plays. Code:
`app/src/main/java/com/thoxy/teluma/feature/link/`, interface in `ui/LinkUi.kt` (Settings > Linked devices).

## What it does

- **The provider's connection limit is shared, and never gone over**, at home or away (see "The limit" below). When
  an account has no stream left because other devices of the group hold them, a device offers:
  - **Watch through <device>**: that device plays the channel; it serves it again (below), at home or straight over the Internet,
    no new connection to the provider.
  - **Take over from <device>**: that device stops ("<name> took over the stream") and this one asks for the place.
  Nothing plays "anyway". The limit is the Xtream account's `max_connections`, or the one set by hand in the
  playlist's settings ("Simultaneous connections", any kind of playlist); the devices tell each other the limits
  they know (one set by hand wins), so a device that has the same account as an M3U list is held to it too.
- **What a device plays is served again** to the others, on the local network or over a direct link between the two
  devices (below), never through a server: one connection to the provider, several screens. The device that plays it
  reads it once and hands it to the devices that ask, and to its own player through 127.0.0.1.

## Group

- A code of 12 characters (`K7QM-2XVD-9RTA`, no 0/O/1/I/L). scrypt (N=2^14, r=8, p=1, salt `teluma-link-v1`) gives
  the AES-256-GCM key, the tag on the server and the local network hint, through separately labelled SHA-256s (kept beside the
  code, derived again only when it changes).
- **Invite a device far away** (phones, tablets): sends `teluma://link/<code>?from=<name>[&m=<server>]` by the app of the user's
  choice; opened, or pasted where a code is typed, it joins the group and knows its server.
- Joining: type the code, or, on the same network, "Join a device of this network": both devices make a P-256 key pair,
  both screens show the same 6 digits (ECDH), someone accepts on the member, which sends the code sealed with that key.
- Each device: a random id, a name (Settings) and a signing key (Rights, below).

## Messages

Small JSON, sealed with the group key, sent every way at once (`LinkTransport`) and handled once (`from`, `s` session,
`n` counter; `ss` repeats the session when the body has an `s` of its own, as `text` does since 1.2):

- **The server** (`Mqtt.kt`, `util/MqttWire.kt`, docs/mqtt.md): one MQTT 5 connection (hand-written, over WebSocket or
  TLS). `teluma/<tag>/m` carries the messages, QoS 1: taken when the server says so within 8 s, else the connection is
  made again; a remote's keys are QoS 0. `teluma/<tag>/s/<hash of the device>` keeps its last status for 2 minutes, for
  who comes and cannot ask. The way is up when the server answers. It covers only the devices that said they use the
  same server (`mq`, `Servers`): one on another, or of a version from before (1.3.1 and its Nostr relays), cannot be
  heard away from home, and the group then counts as not reachable.
- **Moving to another server** (`Link.setServer`): every status says `sv {v, u}`, when and where the group was moved
  (`u` empty: Teluma's). The latest move counts. It is followed at once when it comes, signed, from a home device or an
  admin, or when this device has just joined; else it is offered in the settings. The device that moves leaves a note on
  the old server (`teluma/<tag>/v/…`, 7 days) for the ones that come later.
- **Local network** (`LinkLan.kt`): UDP broadcast on 47833 every 15 s (`{teluma, id, name, port, g}`, `g` the group
  hint), HTTP server on 47834 (or any free port): `POST /m` (a sealed message), `GET /r/<token>/…` (a relay),
  `GET /p/<token>` (playlists given, once),   `POST /join`, `/join/wait`. It answers devices of the local network only. A device counts as on this network only
  when it was heard there (an address said through the server may be another home's 192.168.1.x), by a message proven fresh:
  anyone on the network can post an old one again, so a status not proven yet is answered straight there, and the echo
  in the answer to that proves it (a device of 1.2, which echoes nothing, is taken at its word). On a network change this
  device forgets the addresses of the old network, announces itself at once (and after 1.5 s and 5 s) and asks
  everyone's status; a device whose fresh status, said another way, names another address has left this network.

- **Sizes**: every message is filled up to a multiple of 1024 bytes before it is signed and sealed (`LinkSig.filled`): the
  server cannot tell a key press from a status.
- **Order**: all ways stay open all the time. A status goes by all of them. A message for one device goes by the local network,
  else the direct link when there is one, else the server; not taken in 0.7 s, it goes by the next way too (the receiver
  follows it once).
- **Networks that drop broadcasts**: a device heard through the server with an address of this network is asked there, once
  a minute; its own answer makes it a device of this network.

### The direct link (`Direct.kt`, `UdpLink.kt`, `Upnp.kt`)

What is too big or too private for the server: a relay's video, the playlists. `dc {pub, ways}` → `dcr {ok, pub, ways}`
through the server introduces the two devices: a fresh P-256 key and up to 10 addresses each (their own, IPv6 too; the
one STUN sees; a port the router gives by UPnP). Only approved devices are answered.

- Both send probes to every address, and to where probes come from, for 12 s: that opens the two routers. The first that
  answers is the path. None: the user is told, nothing else is tried.
- Every datagram is AES-256-GCM (key from the ECDH and the group's key, one each way, the packet number as nonce).
- Streams over it in the manner of QUIC: acknowledged ranges, retransmission, CUBIC with pacing (loss without delay does
  not slow it down, up to one packet in ten), a window per stream. Measured in `UdpLinkTest`: 11.5 Mbit/s of a simulated
  12 Mbit/s line, 6 % more bytes than the video.
- The device that watches gets the other's server at a port of its own on 127.0.0.1, so the player and `Relay.kt` know
  nothing of it. The other side answers `/r/`, `/p/` and `/m` (orders: a remote's
  keys go there first; opening the remote of a TV that is away makes the link) and nothing else. Closed after a minute without use, or
  when the network changes: the player then waits to be back on the server (45 s at most) and asks the same device again,
  never the provider.

Types: `st` (status: name, LAN address, `holds` = account hash + channel key + title + which stream + stamp +
pending, `lim` the limits it knows, `via`, `q` "everyone's status now", `qn` / `echo` nonces that prove it fresh,
`ck` the claims heard, `mq` / `sv` its server, `dp` it can make direct links; `dk`, `md`, `rv`, `rg`, `pr`: see Rights and
Priorities), `take` / `took`, `rq` / `rs` (relay a
channel: the path of the relay), `dc` / `dcr` (a direct link), `re` (a relay ended; `next`: what its device plays now, to follow), `bye`. A device
unheard for 70 s is away. Accounts are named by a hash of server and login (the same whatever the kind of playlist),
never the address itself; a film or an episode whose key is an address goes without its server and sign-in
(`ShareKey.kt`). Every message carries its sender's clock (`at`): a status older than the last one heard
(the ways do not keep the order) and an order far older than what its sender said last are dropped; the devices'
clocks are never compared with each other.

## Rights (`LinkRights.kt`, `LinkSign.kt`, `ui/LinkRightsUi.kt`)

Each device decides for itself what the others may do with it: there is no admin of the group. The connection limit
is not a right: every device's statuses, holds and claims always count, whatever it is allowed (approved or not,
refused, even a status with a wrong signature, which can only add streams to the count: they keep a new stream from
opening, and never stop one that plays).

- **Device key** (LINK-09): each device has an ECDSA P-256 key of its own (`link_dk`, made once, kept across groups;
  `SHA256withECDSA` from Android's own providers: Ed25519 only exists there from API 33, no key type every device has is faster). Every message it sends is signed inside the sealed
  envelope: the frame's JSON text `T` goes out as `T` without its last `}` plus `,"sg":"<base64 DER>"}`, the
  signature over `teluma-link-sig1\n` + `T`. The receiver cuts that field back off, checks `T` and reads `T` alone. An
  older device reads it as one more field. It covers `from`, `s`, `n`, `at`: the group code no longer makes another
  device's message, nor a fresh counter of it. Same on every way (local network, server).
- **Pinning**: a device's key (`dk` in its status) is pinned when this device approves it (or, for a device approved
  before keys existed, from its first signed status). Then a message under its name must carry its signature
  (`LinkRights.authOf`: SIGNED / NEW_KEY / UNSIGNED / UNKNOWN / FORGED; no signature where a key is pinned is
  FORGED). A forged or unknown-key message is dropped before the inbox (it cannot use up the real device's counter),
  except a status: its holds are added to what is counted, nothing else of it is taken. Settings shows "messages with
  a wrong signature came under its name" on that device's page.
- **Devices**: PENDING (heard, nothing decided: every right Ask), APPROVED, REFUSED (every right Refuse, its requests
  refused without a prompt). Heard for the first time (a fresh status), a device is shown to approve: Home device,
  Guest, Custom, Refuse (a notification when the app is not on screen, shown again when it opens). Forget: heard
  again, it is new again.
- **Rights** (this device ← another), each Allow / Ask / Refuse:

  | right | `rg` letter | what it covers (message types) |
  |---|---|---|
  | Remote | 1st (`rm`) | `key`, `text`, `cast`, `be` |
  | Take over | 2nd (`tk`) | `take`, `mv`; the UI shows what the device plays (TV-now bar, the limit's choice) only with it |
  | Relay and playlists | 3rd (`rl`) | `rq`, `plq` |
  | Party | 4th (`pt`) | `pinv`, `rq` with `pt` |
  | Admin | 5th (`ad`) | `adm` |

  Always: `st`, `bye`, `re`, the answers to this device's own questions (`took rs mvok casted pls ra ado dcr`), `rr`,
  `nr`. Presets: Home device = all Allow but Admin (Ask); Guest = Party Allow, the rest Ask; Custom = all Ask, then
  chosen one by one. Playlists still leave only after a yes on the device that has them (the prompt of before), unless
  that yes was just given to the request ("Allow once"), and only over the home network or a direct link.
- **Enforcement** is on the receiving device (`Link.receive` → `mayOrder`): an order without its right is refused and
  the sender told (`nr {r, why: ask|refuse}`, at most every 3 s, plus the negative answer the order waits for, with
  `nr`). The sender's interface greys or hides what it may not do, from what each device's status says it may
  (`rg`), and asks first when it is Ask.
- **Decided at the device**: while a panel that decides rights is open (Linked devices and its pages, a request, a new
  device), a phone's remote may only go Back and change the volume: a device with Remote cannot answer its own request.
- **On demand**: `rr {to, rid, r}` → `ra {to, rid, ok}`. Allow: yes at once; Refuse: no, without a prompt; Ask: the
  user there gets "<device> asks for <right>" (Refuse, focused on a TV; Always refuse; Allow once; Always allow).
  The asking device shows a waiting state and takes no answer in 30 s as a no. Requests for one right of one device
  are merged; after Refuse the same request is refused for 60 s; at most 4 prompts per device in 10 min; a prompt
  lives 5 min. Allow once: one order within 10 min (a remote: until 5 min without a press), shown as `o` in `rg`.
- **Status fields**: `dk` (the device key, base64 of the P-256 point), `md` (model), `rv: 1` (it enforces rights),
  `rg {device: "aakkr"}` (for every device it decided about: one letter per right in the order above, `a` allow, `k`
  ask, `r` refuse, `o` allowed once now), `pr` (the priority list, below). A device whose status has no `rv` (1.2)
  enforces nothing: everything is allowed there.
- **Admin**: `adm {to, rid, op: set|approve|refuse|revoke|forget, id, set?}` → `ado {to, rid, ok}`: a device holding
  Admin on another changes there what a third device may do (Settings > the device > Devices of <device>).
- **Party invitation**: `pinv {to, code}`: the invited device's user is asked to join the party of that code.
- **Version mixing**: a device of 1.2 (no `dk`, unsigned) is counted like any (statuses, holds); its orders are
  followed only once the user approved it in the one-time prompt ("runs an older Teluma": a home device, unsigned
  orders taken until it shows a key, which is then pinned). Approving a device never heard without a key never lets
  unsigned orders in under its name.
- **Migration**: the first start of this version (no `link_rights` yet) makes every device of `link_known` an approved
  home device (its key pinned from its first signed status) and shows a one-time notice (`link_rights_note`).
- Leaving the group forgets every device's rights and the priorities.
- **Debug bridge** (debug builds only, `LinkBridge.kt`): `state link` shows `rights` (devices with state, key, rights
  here, `+once`, history; `pending` with `req`, `yield`; `approvals`), `peers[].mineThere` (what this device may do
  there) and `prio`. Commands: `link.approve {id, preset|rights}`, `link.refuse`, `link.rights {id, set}`,
  `link.revoke {id}`, `link.forget {id}`, `link.rename {id, name}`, `link.answer {req, answer: refuse|refuse_always|
  once|always}`, `link.ask {id, right}` (requester side), `link.priority {order}`, `link.take {id}`, `link.remote`,
  `link.invite`, `link.cross {id, streams?}` (who keeps its place when two claims cross, nothing sent). The ones that
  change decisions are refused on the release package (`BridgeMain.destructiveAllowed`).

## Priorities (`LinkPriority.kt`)

One order of the group's devices, the first above the others (Settings > Linked devices > Priorities; a TV moves rows
as in the other reorder lists, a touch screen drags them after a long press).

- A record `pr {v, by, o, sg}`: version, author device, order, the author's device signature over
  `teluma-prio1\nv\nby\no joined by commas`. Said in every status; a device takes one that is newer (higher version;
  the same version: the greater author id), signed by its author's key (pinned, else the one it said), and written by
  a device holding Admin on every device whose place it changes (its own excepted; one of the same version is checked
  against the record before it). A first list moves every device it names. Devices added at the end move nobody: a
  device approved goes there (when there is a list); but a device takes a list that names it for the first time only
  from an admin of it. Kept as `link_prio`, the record before it as `link_prio_base`.
- A device above another takes its stream over without asking and without the Take over right (`take` with `pr`,
  checked against the receiver's own list): the choice at the limit offers it first, and the device below stops with
  "<device> has priority". A device below may only ask or watch through the relay, whatever its Take over right: its
  `take` is followed only after a yes there for this once (`rr {r: tk}`; the device above prompts "Let <device> take
  over?", Refuse focused, Allow; any yes is for one take-over, nothing saved; Take over set to Refuse there: refused
  without a prompt). The asking device reads the list too (`Link.mayDo` gives Ask), so its choice offers "asks first".
- Not both in the list, or the same place: the rights decide, as above.
- The limit stays first: priority only says who gives way. A take-over still waits for `took` (sent after
  `ConnGate.quiet`) and then asks for the place. Each hold carries its device's place (`r` in `holds`, as that device
  has the list), and `Slots` sorts two holds of different devices by it first when both have one, then by stamp: two
  claims that crossed, or two streams that opened without hearing each other, leave the device below to give way
  (its own `review` stops it), every device comparing the same numbers even while their lists differ.

## The limit (`Slots.kt`, `Link.acquire`)

Every stream of a provider takes a place before it opens: the player's, each multiview screen's, each recording's
(`Link.acquire`; a change of channel keeps its place; a stream watched through a relay takes none, the relayed one
counts once). For an account with a limit, in a group:

1. The group must have been heard: when its ways come up (the server answers, a device of the network is found) the device asks everyone's status (`q`, answered at once) and waits for the answers: until every
   other device of the group has answered, 1.5 s at most. The group counts as reachable when every other device is on
   this network, or uses the same server and that server answers. Not reachable after
   8 s: nothing opens ("The linked devices cannot be reached", with Play anyway), unless no other device was ever
   heard in this group.
2. All places taken: the choice above. Else the device says its claim (a pending hold with a stamp) and waits for the
   devices that acknowledge claims (`ck`) to say they heard it, by whichever way answers first, 3 s at most (1.2 s, or
   0.4 s on this network, for devices of a version that does not acknowledge; no time when nobody else is online).
3. The claim stands if no stream that plays and no earlier claim (stamp, then device id) takes the place first: the
   same order on every device, so two claims that cross never both stand. Then the stream opens.

What keeps it true afterwards:
- After standby (the timers did not run for more than 10 s) the group is asked again before any place is given, as at
  a start; a claim made before is made again.
- A stream that ends stays in this device's statuses until its connection is really closed (`ConnGate.quiet`, 5 s at
  most); the answer to a take-over waits for the same.
- A device silent without a goodbye (crashed, unplugged) still counts for 100 s. A device that only lost the group
  (for 60 s the server took none of its messages, and some device took none on this network, or one says it has
  not heard this one) stops its streams of accounts with a limit by itself, before the others stop counting them.
- Two streams that opened without hearing each other (messages lost for longer than the claim): as soon as they
  hear each other the later one stops ("<name> took over the stream").
- A take-over that gets no answer opens nothing. A recording that needs the last place takes this device's own
  player's (as before), never another device's.
- On one device, a connection never opens beside one being closed to the same server (`player/ConnGate.kt`): change
  of channel or engine, the relay opening in place of the player's own connection and back, a multiview screen.

A stream handed to an external player app keeps its place until Teluma is on screen again; a small foreground service
(`LinkHoldService`) keeps the app saying so meanwhile.

Not covered: devices that are not in the group, and an account whose limit no device of the group knows (one stream is
assumed).

## Relay (`Relay.kt`)

- MPEG-TS: one reader fills a 12 MB ring; a viewer starts 3 MB back, on a packet boundary, and follows the writer.
- HLS: playlists fetched again at most once a second, every address (segments, keys, variants) rewritten to
  `/r/<token>/u/<n>.<ext>`; each segment fetched once, 48 MB kept.
- DRM, DASH and non-HTTP streams are not relayed. A relay nobody reads for 30 s is closed.
- The device that serves lets its own connection go before the relay opens, then plays through it: one connection
  at every moment. When it moves on (another channel, a film, an episode), the relay of what it left ends and the
  devices that watched through it follow: they are told what plays now (`re` with `next`), ask for it, and the new
  relay opens once for them and the player. What cannot be served (DRM, DASH, a catch-up), or the player stopping,
  ends it for them: "<name> stopped sharing its stream".

## Android 17

The local network needs ACCESS_LOCAL_NETWORK, asked when the group is created or joined and when the app starts in a
group (`LocalNet.ensure`, with the "Allow access to the local network" explanation); without it nothing of `LinkLan`
starts (no discovery), and the group goes over the Internet only.
`CHANGE_WIFI_MULTICAST_STATE`: some devices drop UDP broadcasts without a multicast lock (`LinkLan` holds one).

## Startup

The group starts with the process (`App.onCreate` → `Link.start`), not with a screen: on the `link-keys` thread the
keys are read (or derived once), and the server is reached at once.
A process Android has frozen (an app in the background without a foreground service) hears nothing: the link of a
device works while Teluma is on screen, plays, or records. On phones and tablets the ways close by themselves after a
minute with no screen, no stream, no relay and no party (`Link.park`: no socket, no multicast lock); they open again
with a screen or when a recording asks for its place. A TV never does.

## Testing

`LinkSimTest` runs several devices at once over a simulated network (standby, cuts, restarts, two servers, 1.2);
`MqttTest` the client against a small server; `UdpLinkTest` the direct link over lines that lose, delay and swap packets;
`ShareKeyTest` what a message may name; `LinkTest` the crypto, codes and the TS / HLS relay; `SlotsTest` the rules of the
limit; `ConnGateTest` the connections that wait for each other; `FileRelayTest` the film relay; `LinkRightsTest` the device
keys, rights, requests on demand, migration and priorities. On devices, the debug bridge (docs/bridge.md): `link.server`,
`link.direct` (a direct link to a device, even one on this network), `link.claim`. An emulator is behind a NAT of its own:
with a box, that is two devices in two homes.

## Watch party (`Party.kt`, `ui/PartyUi.kt`)

Friends, at home or away, watching the same thing in step: no group needed, a party has its own code (same format,
scrypt salt `teluma-party-v1`, its own tag on the server) that the host gives to the others. Started from the player (menu bar
on TV, options on phones and tablets) or Settings > Linked devices; "Start" hosts what plays, "Join" takes a code.

- The host's item (`item`): a channel (`live`: guide id, name; plus the host's linked device, account and channel key),
  a catch-up (`cu`: channel and programme), a film (`mv`: name without its year, year) or an episode (`ep`: series,
  season, number). Each guest finds it in its own playlists: the channel by guide id then `NameClean.matchKey` of the
  name (or tvg-name), the film by its cleaned name and year, the episode in its series (Xtream / Stalker / Jellyfin
  seasons, or the M3U rows). A guest of the host's own group watches a channel through the host's
  relay instead when it can: one stream for both.
- The host's state (`state`, on each change and every 5 s): playing, position, the host's clock. A guest further than
  2.5 s is sought back to the host (a catch-up is asked again from that moment); a channel only follows play / pause.
- A guest's own play, pause and seeks go to the host (`ctl`), which applies them: everyone follows.
- `hello` every 15 s; a member unheard for a minute has left; the host leaving ends the party. The server keeps
  nothing of a party (what an earlier host said must not be followed).

### Paths added after the review (same rule)

- Remote mode (a phone or tablet picks, a TV plays): the phone plays nothing; the TV takes its place like any player.
- A device watching through a relay that changes channel asks the relay's device to change (`cast` with `zap`): that
  device keeps its place and its viewers follow; refused there (Settings: "Let the devices watching through this one
  change its channel"), the channel is played here and asks for a place like any other.
- "Watch here" (remote) and "Watch another device": through the relay, counting no place.
- A relay's requests to the provider (HLS playlists, segments, the ones fetched ahead) go one at a time.
- A stream handed to an external player keeps its place ([Link.EXTERNAL]) until Teluma is on screen again; no take-over
  gives it, since Teluma cannot stop that other app.
- After a take-over the device waits 2.5 s before opening (the provider closes the other device's connection); an
  account of one or two streams whose panel does not answer is tried again at the busy pace (5, 10, 15, 20, 30 s), not by
  the engine every second.
- Messages older than 30 s (by the sender's clock) are dropped: a message held back on the way must not be followed
  (a device long stopped would seem to hold a stream, an old take-over would stop a new one).
- A relay that ends (its device stops, closes the app, goes away; or the relayed stream fails) asks the devices that
  watched it "Play <channel> here?": yes plays it from their own playlists, asking for a place like any stream.
- "Choose the relay device" (player menu, while relaying or watching through a relay): the device picked asks the
  current one to hand the stream over (`mv` → `mvok`, or `be` sent to it when picked from another device); the current
  one tells its viewers where the relay goes (`re` with `host`), lets its stream go and follows the new relay itself; the
  new one opens the stream 2.5 s later, and the others follow as soon as its status says it serves it (20 s at most, then
  the relay is taken as ended). One stream at every instant: the old one closes before the new one opens.
- A stream counts against the account it comes from, and only that one: a channel its playlist's; a film, an episode or
  a catch-up the playlist its address names (same server, same login: `Slots.streamOf`), none when no playlist clearly
  matches. Another list is never held to the limit of the one in use.
- Jellyfin: no limit (no place taken, no "Simultaneous connections" setting) and no relay (its server serves every
  device itself).
