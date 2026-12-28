# The bridge: drive and inspect Teluma on a device

A control and audit protocol inside **debug builds only**, made for agents (and people) verifying features on the
real TV and tablet in seconds: state as compact JSON, the screen as a semantic tree, actions that return what changed
once the UI settles, waits instead of sleeps, every option, playlists and guide, the wizard through the real UI,
logs and traces, audits, internals. Use it through the **`teluma` MCP tools** (`.mcp.json`), or `scripts/teluma`
(same code), or plain HTTP.

## For agents: paste into CLAUDE.md

```markdown
## Verifying on a device: the bridge (docs/bridge.md)
- Prefer the `teluma` MCP tools (devices, state, ui_tree, act, wait_for, play, form/wizard, options_*, playlists, epg,
  sync, logs, trace_*, audit, screenshot, inspect, query_db, perf, config_apply, call) over adb input/screencap/logcat.
- Debug build beside the release one: `./gradlew :app:assembleDebug -Pteluma.debugIdSuffix=.bridge`, install the ABI
  APK; never uninstall or clear com.thoxy.teluma. Devices: `device: "tv" | "tablet" | "tv,tablet"`.
- To time things on a device, add `-Pteluma.fast`: the same build, not debuggable, so as fast as a published one.
- Loop: state / ui_tree -> act (returns the diff) -> wait_for 'expr' -> state since=cursor. No sleeps.
- Test data: mock provider `python3 -I tools/teluma-mcp/mock_provider.py`, `adb reverse tcp:8099 tcp:8099`,
  then config_apply {fixture: "m3u-small" | "xtream-mock" | "limit-1" | ...}.
- Errors come back as {code, message, hint}: follow the hint.
```

## Setup

```sh
./gradlew :app:assembleDebug -Pteluma.debugIdSuffix=.bridge          # package com.thoxy.teluma.bridge
adb -s <tablet serial> install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb -s <tv address>:5555 install -r app/build/outputs/apk/debug/app-armeabi-v7a-debug.apk
cp tools/teluma-mcp/devices.example.json tools/teluma-mcp/devices.json   # aliases tv / tablet (gitignored)
scripts/teluma -d tv,tablet launch
```

The bridge starts with the app's process (no window needed). `scripts/teluma` sets up `adb forward` by itself and
keeps it; `-p PACKAGE` (or `package` in MCP calls, `TELUMA_PKG`) targets another suffixed build (`.lab`...).

## Security

| Path | Who can use it | Secrets |
|---|---|---|
| `adb forward tcp:N localabstract:teluma_bridge_<pkg>` (default) | only uid shell (adb), root and the app: the peer uid of the Unix socket is checked; no token | `reveal: true` shows them |
| `adb shell content call --uri content://<pkg>.bridge --method rpc --arg '<json>'` | adb / root / the app (calling uid checked) | `reveal` allowed |
| `adb shell am broadcast -a com.thoxy.teluma.BRIDGE -p <pkg> --es cmd '<json>'` | senders holding DUMP (shell, system); answer in the result data and logcat `TelumaBridge` | `reveal` allowed |
| network mode: TCP 8765 on every interface | opt-in over adb only (`bridge.network {on:true, minutes}`), a random 144-bit token per start (Bearer header or `?token=`), shown in a toast and in the answer; switches itself off after its minutes | always masked, in whole answers; `db.query`, `files`, `inspect`, `invoke` and the other pref stores are refused (`adb_only`) |

- **Release builds contain none of it**: the code is in `app/src/debug/`, its components in the debug manifest. After
  every `assembleRelease` (CI too) `checkReleaseHasNoBridge` scans the APKs' dex and manifest and fails on any trace.
  Measured: the release APKs and their `classes.dex` are byte-identical with and without `src/debug`.
- Passwords, tokens, PINs, the group code, Xtream logins in addresses (`/live/***/***/`, `password=***`) are masked as
  `***(length)` unless `reveal` is sent on an adb path.
- Destructive commands (`config.apply {reset}`, `pl.remove`, `backup.import`, `epg.clear`, leaving the link group)
  are refused on the released package `com.thoxy.teluma`, whatever the build.

## Protocol

`POST /rpc` with `{"cmd": NAME, "args": {...}}` (or the args inline), an array of them (a batch), or JSON-RPC 2.0
(`{"jsonrpc":"2.0","method":NAME,"params":{...},"id":1}`). Answer: `{"ok":true,"r":RESULT,"ms":N}` or
`{"ok":false,"error":{"code","message","hint"}}`. `GET /rpc/NAME?k=v` for quick calls, `GET /shot.jpg?w=480` for a
picture, `GET /health`. JSON is compact: nulls, empty objects and defaults are left out.

`help` lists every command with its args and every state field; `schema` gives commands, routes, fields and keys
machine-readable; `options.list` every option. The main commands:

| Area | Commands |
|---|---|
| state | `state {fields, since}` (fields: app screen playing sync playlists lists epg prefs link gate party perf device bridge; dotted paths; `since` = cursor -> only changes), `wait {expr, timeout}` |
| see | `tree {full, rows, grep, window}`, `find {text}`, `shot {w, q, png, video}`, `form` |
| do | `act {go, params, click, longclick, focus, text, key, long, settle}` (returns `changed` + `focus` + timing), touch: `act {tap|press|swipe|fling|drag: point, to|dir+dist, ms, hold}` (a point: element, `x,y` px or `0.5,0.8` fractions), `routes` |
| playback | `play {ch|url|vod, engine, full}`, `stop`, `pause`, `seek {ms|by}`, `engine {name}`, `tracks`, `track {type, id}` |
| options | `options.list {section, q, scope, set}`, `options.get {keys}`, `options.set {values}`, `options.sections`, raw `pref.get` / `pref.set` |
| playlists | `pl.list`, `pl.add {type m3u|xtream|stalker|jellyfin, url|text, user, pass, epg, live, vod, limit, primary, sync, wait}`, `pl.edit`, `pl.remove`, `pl.select {primary, on, off, order}`, `pl.channels {q, group}`, `pl.groups`, `pl.vod`, `sync {id, epg, epgOnly, all, wait}` |
| guide | `epg.sources {add|text|remove|set}`, `epg.programs {ch, from, to}`, `epg.match {q, status}`, `epg.assign {ch, epg}`, `epg.clear` |
| content | `fav`, `flag {kind hide|lock, items c:key / g:group}`, `groups.order`, `parental {on, pin, guard, unlocked}` |
| forms | `form {set, press}`, `wizard {set, press}`, `wizard.run {steps}` |
| config | `config.export {reveal}`, `config.apply {config}`, `backup.export`, `backup.import` |
| logs | `logs {since, tags, level, grep, n, wait}`, `trace.start {tags}`, `trace.stop` (zaps laid out) |
| audit | `audit {checks: focus labels overflow jank gate threads memory, walk}`, `audit.focus_graph`, `perf {reset}`, `device {codecs}` |
| inspect | `inspect {path, depth}` (roots Repo Prefs Epg App Activity Top Engine Playback Watch Link Party RelayHub Gate), `invoke {name}`, `db.schema`, `db.query {sql, n}`, `files {path, read}`, `exo`, `mpv {get, set}`, `threads {stacks}`, `crashes` |
| network | `net_log {since, n, host, open, clear}`: each request (lists, guides, ExoPlayer and mpv streams, relays, recordings) with `dns connect tls ttfb total` ms, status, bytes, redirects, who asked (`exo g<gate generation>`, `mpv <load>`, thread); `open` = provider connections open now; `peakPerHost` = most open at once per server since `clear`. State field `net`. |
| diagnostics | `diag {clear, strict, stacks}`: StrictMode violations grouped by app frame, main-thread stalls > 2 s (ANR watchdog with the main stack), crashes kept across restarts, the system's exit reasons (ANR / crash / low memory) |
| link | `link.claim {id, pl, ch, vod}`, `link.anyway` ("Play anyway"), `link.release`, `link.ways {nostr, iroh}`, `link.relays {set}`, `link.group {create|join|leave, name}`, `party {start|join|leave}`; state `link` has the ways (up, room, reaches per device), iroh (id, links, room, known), inbox verdicts, per device acks and ages |
| bridge | `ping`, `bridge.network {on, minutes}`, `batch {cmds}` |

Playback state: `IDLE LOADING READY BUFFERING PAUSED ERROR`, with `ttff` (ms to the first READY), `rebuf`, `rebufMs`,
`stats` (buffer ms, kbps, dropped frames, size, codecs). Events in `logs`: `ev.play`, `ev.item`, `ev.screen`, `ev.sync`,
`ev.syncResult`, `ev.crash`, beside the app's own log tags (`TelumaZap`, `TelumaLink`, `Teluma`...).

Element ids: `w<window>.<child>...` (window 0 is the activity, dialogs come after), `#<row>` for a row of a list drawn
in one view (channel lists, settings panels: their rows carry `on` / `chk` / `v` from the menu). `act` and `form`
also take visible text (exact match first, then contains) or `@focus`.

## Recipes

Add a test playlist, sync, play channel 3, assert READY within 5 s, dump the zap trace:

```sh
python3 -I tools/teluma-mcp/mock_provider.py &            # :8099, 12 channels + guide, max 1 connection
adb -s <tablet serial> reverse tcp:8099 tcp:8099                  # the tablet reaches it over USB (no mobile data)
T="scripts/teluma -d tablet"
$T call pl.add type=m3u url=http://127.0.0.1:8099/playlist.m3u name=Mock   # waits for the sync: {"sync":{"ok":true,"ch":12,...}}
$T trace start
$T play 3
$T wait 'playing.state == READY' timeout=5000
$T trace stop            # {"zaps":[{"what":"Test 3","marks":{"http open 1 ms":72,...,"exo.FIRST_FRAME pos=0":410}}]}
```

An inline playlist from the computer: `$T call pl.add text=@my.m3u name=Mine` (`@file` reads a file).

Two devices: claim a place on the TV, check the tablet sees it and is refused:

```sh
scripts/teluma -d tv,tablet call config.apply 'config={"reset":true,"playlists":[{"type":"xtream","url":"http://127.0.0.1:8099","user":"user","pass":"pass","limit":1}]}'
scripts/teluma -d tv call link.group create=true reveal=true        # {"code":"FZCZ..."}
scripts/teluma -d tablet call link.group join=FZCZYUQZV55F
scripts/teluma -d tv call link.claim ch=x:1                         # {"grant":"OK",...}
scripts/teluma -d tablet state fields=link.peers.0.holds,link.accounts   # the TV's hold, used 1/1
scripts/teluma -d tablet call link.claim ch=x:2                     # {"grant":"FULL"}
scripts/teluma -d tv,tablet audit checks=gate                       # the invariant, per device
curl -s 127.0.0.1:8099/stats                                        # what the provider saw: active, peak, refused
```

The wizard through the real UI (TV):

```sh
scripts/teluma -d tv go wizard
scripts/teluma -d tv form press="Xtream Codes"
scripts/teluma -d tv form 'set={"f0":"http://127.0.0.1:8099","f1":"user","f2":"pass"}' press=Suivant
scripts/teluma -d tv form                      # step, fields, errors; then set the name, press Appliquer
```

Settings: `act {go:'settings', params:{page:'playback'}}` then `form` lists the rows; `form {set:{'Lecteur':...}}`
goes through the panel; `options_set {values:{engine:1}}` does it without the UI. `config_export` /
`config_apply {fixture}` save and restore a whole state (`tools/teluma-mcp/fixtures/`: empty, m3u-small,
m3u-inline, xtream-mock, limit-1, epg-tz-dst, huge-list, two-devices-linked; `${MOCK}` is `TELUMA_MOCK` or
`http://127.0.0.1:8099`).

Audits: `audit {checks:'focus', walk:40}` walks the screen with real arrow keys; `audit {checks:'labels,overflow'}`
lists unlabelled controls and cut texts; `perf {reset:true}`, use the screen, then `audit {checks:'jank'}`.

## The mock provider

`tools/teluma-mcp/mock_provider.py` (stdlib; ffmpeg once for its 64 kbps test clip): M3U (`/playlist.m3u`,
`/get.php`), XMLTV (`/epg.xml`, `/xmltv.php`), Xtream `player_api.php`, endless real-time TS `/live/user/pass/<id>.ts`
and HLS, `--max-conn N` with `--over 403|close|hang`, `--epg tz-dst`, `--channels 50000`; `/stats` counts active
connections, peak and refusals; `/control?max=2` changes the limit live. Reach it with `adb reverse tcp:8099 tcp:8099`
(works over network adb too).

## Extending

- A state field: `Bridge.provide("name", "help") { r -> mapOf(...) }` (main thread by default).
- A command: `Bridge.command("area.verb", "help", Bridge.arg("x", "type", "help", required = true)) { r -> ... }`.
- An inspect root or a debug call: `Inspect.root("Name") { obj }`, `Inspect.call("name", "help") { r -> ... }`.
- An audit: `Audit.check("name", "help") { r -> listOf(Audit.Finding(...)) }`.
- All in `app/src/debug/java/com/thoxy/teluma/bridge/` (register in `BridgeMain.start`). The linked devices' part is
  `LinkBridge.kt`.
- What needs a hook in the app's own code goes through a small interface in `src/main` whose release implementation
  (in `src/release`) does nothing, the debug one living in `src/debug`: R8 removes the calls from a release build.
  The request log is that: `util/NetLog.kt` (called from `Http`, `GatedDataSource`, `MpvEngine`), `util/NetLogImpl.kt`
  in `src/release` (nothing) and `src/debug` (`bridge/NetRecorder`).
- New pref keys: run `tools/teluma-mcp/gen_options.py` (OptionsDriftTest fails otherwise); new screens or dialog helpers:
  `tools/teluma-mcp/gen_coverage.py` (BridgeCoverageTest). See docs/bridge-coverage.md for what is not covered yet.

## Tests

- `./gradlew :app:testDebugUnitTest` runs BridgeTest (dispatch, registry, batch, errors, state diff, expressions,
  wait), GuardTest (JSON, masking, token, HTTP reading, log lines, zap parsing, event ring), OptionsDriftTest,
  BridgeCoverageTest.
- `python3 -I tools/teluma-mcp/test_server.py`: the MCP server over a scripted stdio session against a fake bridge.
- `python3 -I tools/teluma-mcp/smoke.py -d tv,tablet [--mock]`: every main command on the devices, with latencies
  against plain adb.
