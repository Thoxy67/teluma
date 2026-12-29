# The server of the linked devices

Away from home, the linked devices (docs/link.md) find each other through one MQTT 5 server. Teluma has one
(`wss://teluma.thoxy.xyz/mqtt`); anyone can use their own instead: Settings > Linked devices > Internet server.

## What the server sees

It passes on short messages the devices sealed themselves (AES-256-GCM, a key made from the group's code, which is
never sent). Someone who takes the server over sees: the tag of each group (a hash), the IP addresses that connect, the times,
and sizes rounded up to 1 KB. Not the group's code, nor what is watched, nor a name.

**The video and the playlists never go there, not even sealed.** A channel watched through another device and the
playlists given to one go over the home network, or straight from one device to the other (`Direct.kt`). When the two
networks allow no direct path, the app says so and does nothing else. An address that holds a sign-in (an episode, a film
of an M3U list) is not even named in a message: the other devices get it without its server, login and password
(`ShareKey.kt`).

The server could be made to drop or hold back messages. The devices then count as not reachable, and nothing opens
without the user's word: it cannot make the group go over the provider's limit.

## Your own

`server/mqtt/` holds all it takes: Mosquitto's settings, the rules that keep the groups apart, a compose file, nginx.

```bash
cd server/mqtt && docker compose up -d      # or podman compose
```

It listens on 127.0.0.1:9883 (WebSocket, plain). Put an HTTPS reverse proxy in front (`nginx.conf`), then type
`wss://your.domain/mqtt` in the app, on **one** device: the home devices of the group follow it by themselves, the
others are offered it on the same page. A new device takes it when it joins on the home network; one that joins from
elsewhere takes it from an invitation (Invite a device far away), or has it typed there first. A watch party meets on
the host's server: friends must use the same one.

About 2 MB of memory with nobody connected, nothing on disk. Without a login the device gives its group's tag as the
user name, which the rule `pattern readwrite teluma/%u/#` ties to the topics of that group.

### A Mosquitto you already have

Also Home Assistant's: make a user for Teluma, give it `readwrite teluma/#`, and type the address with the login:

- `mqtts://user:password@host:8883` (TLS, a valid certificate);
- `wss://user:password@host/path` behind a proxy;
- `mqtt://host:1883` or `ws://…` without TLS: for a VPN or the home only (the login goes in clear).

It must speak MQTT 5 (Mosquitto 1.6 or later) and take messages of 64 KB. The address is kept encrypted on the
devices, said to the group sealed, and is in no backup.

## The direct link

Two devices find their path with UDP, no port to open by hand in most homes. Each learns the address it is seen at by
asking a STUN server: port 3478 of the group's own server, and `stun.cloudflare.com`, which sees an
IP address and nothing else (with a server of your own, only when yours does not answer). A router with UPnP is asked for a port for an hour. To do without Cloudflare,
run a STUN server beside Mosquitto (coturn with `stun-only`, UDP 3478).

It cannot work everywhere: two mobile networks, a hotel or a company that blocks UDP. A home with UPnP or IPv6 on one
side is usually enough.
