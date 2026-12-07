# Linked devices

The Teluma devices of a household (TVs, phones, tablets), joined in a **group**, know what each other plays. Code:
`app/src/main/java/com/thoxy/teluma/feature/link/`, interface in `ui/LinkUi.kt` (Settings > Linked devices).

## What it does

- **The provider's connection limit is shared, and never gone over**, at home or away (see "The limit" below). When
  an account has no stream left because other devices of the group hold them, a device offers:
  - **Watch through <device>**: that device plays the channel on the same network; it serves it again (below),
    no new connection to the provider.
  - **Take over from <device>**: that device stops ("<name> took over the stream") and this one asks for the place.
  Nothing plays "anyway". The limit is the Xtream account's `max_connections`, or the one set by hand in the
  playlist's settings ("Simultaneous connections", any kind of playlist); the devices tell each other the limits
  they know (one set by hand wins), so a device that has the same account as an M3U list is held to it too.
- **A live channel is served again on the local network** (only there): one connection to the provider, several
  screens. The device that plays it reads it once and hands it to the devices that ask, and to its own player through
  127.0.0.1.

## Group

- A code of 12 characters (`K7QM-2XVD-9RTA`, no 0/O/1/I/L). scrypt (N=2^14, r=8, p=1, salt `teluma-link-v1`) gives
  the AES-256-GCM key, the Nostr tag and the local network hint, through separately labelled SHA-256s.
- Joining: type the code, or, on the same network, "Join a device of this network": both devices make a P-256 key pair,
  both screens show the same 6 digits (ECDH), someone accepts on the member, which sends the code sealed with that key.
- Each device: a random id, a name (Settings), a Nostr key of its own.

## Messages

Small JSON, sealed with the group key, sent both ways at once and handled once (`from`, `s` session, `n` counter):

- **Nostr** (`Nostr.kt`): ephemeral events (NIP-01, kind 21000, tag `["d", group tag]`) through public relays
  (relay.primal.net, nos.lol, relay.nostr.net). The relays see the tag, sizes and times, never the content.
  Hand-written WebSocket client (`util/WebSocket.kt`): no library.
- **Local network** (`LinkLan.kt`): UDP broadcast on 47833 every 15 s (`{teluma, id, name, port, g}`, `g` the group
  hint), HTTP server on 47834 (or any free port): `POST /m` (a sealed message), `GET /r/<token>/…` (a relay),
  `POST /join`, `/join/wait`. It answers devices of the local network only. A device counts as on this network only
  when it was heard there (an address said through Nostr may be another home's 192.168.1.x).

Types: `st` (status: name, LAN address, `holds` = account hash + channel key + title + which stream + stamp +
pending, `lim` the limits it knows, `via`, `q` "everyone's status now"), `take` / `took`, `rq` / `rs` (relay a
channel: the path of the relay), `re` (a relay ended; `next`: what its device plays now, to follow), `bye`. A device
unheard for 70 s is away. Accounts are named by a hash of server and login (the same whatever the kind of playlist),
never the address itself. Every message carries its sender's clock (`at`): a status older than the last one heard
(the two ways do not keep the order) and an order far older than what its sender said last are dropped; the devices'
clocks are never compared with each other.

## The limit (`Slots.kt`, `Link.acquire`)

Every stream of a provider takes a place before it opens: the player's, each multiview screen's, each recording's
(`Link.acquire`; a change of channel keeps its place; a stream watched through a relay takes none, the relayed one
counts once). For an account with a limit, in a group:

1. The group must have been heard: when its ways come up (a relay connects, a device of the network is found) the
   device asks everyone's status (`q`) and waits 1.5 s for the answers. No way at all after 8 s: nothing opens
   ("The linked devices cannot be reached"), unless no other device was ever heard in this group.
2. All places taken: the choice above. Else the device says its claim (a pending hold with a stamp) and waits
   (1.2 s; 0.4 s when the others are all on this network; no time when nobody else is online).
3. The claim stands if no stream that plays and no earlier claim (stamp, then device id) takes the place first: the
   same order on every device, so two claims that cross never both stand. Then the stream opens.

What keeps it true afterwards:
- A device silent without a goodbye (crashed, unplugged) still counts for 100 s. A device that only lost the group
  (no relay took its status for 70 s, and the others are not all on its network) stops its streams of accounts with
  a limit by itself, before the others stop counting them.
- Two streams that opened without hearing each other (messages lost for longer than the claim): as soon as they
  hear each other the later one stops ("<name> took over the stream").
- A take-over that gets no answer opens nothing. A recording that needs the last place takes this device's own
  player's (as before), never another device's.
- On one device, a connection never opens beside one being closed to the same server (`player/ConnGate.kt`): change
  of channel or engine, the relay opening in place of the player's own connection and back, a multiview screen.

Not covered: a stream handed to an external player app (its place is let go at the hand-over), devices that are not
in the group, and an account whose limit no device of the group knows.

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
group (`LocalNet.ensure`); without it nothing of `LinkLan` starts (no discovery, no relay) and the group goes through
Nostr only. `CHANGE_WIFI_MULTICAST_STATE`: some devices drop UDP broadcasts without a multicast lock.

## Testing without a second device

`tools/link_peer.py GROUP_CODE [--hold TYPE URL USER CHANNEL_KEY TITLE]` is a device of the group over Nostr (pure
Python BIP-340 signatures): it prints the group's messages, says it holds a stream with `--hold`, and lets it go when
taken over. `LinkTest` covers the crypto (BIP-340 vector), codes, event ids and the TS / HLS relay; `SlotsTest` the
rules of the limit; `ConnGateTest` the connections that wait for each other; `FileRelayTest` the film relay.

## Watch party (`Party.kt`, `ui/PartyUi.kt`)

Friends, at home or away, watching the same thing in step: no group needed, a party has its own code (same format,
scrypt salt `teluma-party-v1`, its own Nostr tag) that the host gives to the others. Started from the player (menu bar
on TV, options on phones and tablets) or Settings > Linked devices; "Start" hosts what plays, "Join" takes a code.

- The host's item (`item`): a channel (`live`: guide id, name; plus the host's linked device, account and channel key),
  a catch-up (`cu`: channel and programme), a film (`mv`: name without its year, year) or an episode (`ep`: series,
  season, number). Each guest finds it in its own playlists: the channel by guide id then `NameClean.matchKey` of the
  name (or tvg-name), the film by its cleaned name and year, the episode in its series (Xtream / Stalker / Jellyfin
  seasons, or the M3U rows). A guest of the host's own group on the same network watches a channel through the host's
  relay instead: one stream for both.
- The host's state (`state`, on each change and every 5 s): playing, position, the host's clock. A guest further than
  2.5 s is sought back to the host (a catch-up is asked again from that moment); a channel only follows play / pause.
- A guest's own play, pause and seeks go to the host (`ctl`), which applies them: everyone follows.
- `hello` every 15 s; a member unheard for a minute has left; the host leaving ends the party. Relays are asked for
  nothing older than the join (what an earlier host said must not be followed).

`tools/party_peer.py CODE host movie "NAME" YEAR [POS_MS] [--ctl ...]` or `CODE guest [--ctl ...]` is a member over
Nostr for testing.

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
- Messages older than 30 s (by the sender's clock) are dropped: relays keep some "ephemeral" events and hand them again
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
