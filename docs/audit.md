# Audit list

Everything found by the full audit started on 2026-12-24, kept up to date as things are fixed or built: **change the
status here in the same change as the code**, and add what is found on the way.

- Status: `[ ]` to do, `[~]` in progress, `[x]` done (with the test or check that proves it), `[-]` dropped (with the reason).
- Priority: **P0** crash, data loss, security or stream limit broken in normal use; **P1** real bug users will meet;
  **P2** edge case or notable slowness; **P3** improvement.
- Proof: *checked* = read again in the code by a second reader; *reported* = traced by one auditor only;
  *to test* = depends on something reading cannot settle (device, Android version, timing).
- Effort: S, M, L. Ids never change and are never reused.

## Progress of the audit

| Area | State |
|---|---|
| Data; features (recorder, backup, updater, phone setup); TV UI; mobile UI + translations; player; utilities, tests and tooling | reported |
| Device link | reported |
| Interactions: connections, data identity, feature and settings parity, lifecycle and threads | reported |
| Comparison with Tiviate (GPL-3.0): playback | reported |
| Comparison with Tiviate: parsing, sport (measured on a desktop JVM, not on a device) | reported |

## Bugs

### Recording

- [x] **REC-1** P0 with two playlists on, S, checked. `feature/Recorder.kt:71,85`: a channel of a secondary playlist is recorded under the primary
  playlist's id: the stream is counted on the wrong account (limit can be exceeded), a Stalker channel fails, the
  playlist's headers are lost. Fix: `Repo.playlistOf(c)`.
  **Done 2026-12-24**: the channel's own playlist is stored; the place is taken on its account.
- [x] **REC-2** P1 S, checked. `feature/Recorder.kt` `plain`: when the server ends the body cleanly, it reconnects at once,
  in a loop, with no delay (risk of a ban, file full of repeated clips). Fix: a clean end counts as a failed attempt.
  **Done 2026-12-24**: an ended stream waits longer and longer (`Recorder.endDelay`, RecorderRetryTest); an HLS list without its name goes to the HLS path.
- [ ] **REC-3** P1 M, code checked, crash to test. `RecordService` is `dataSync`: 6 h a day at most on Android 15+, no
  `onTimeout`, `startForeground` not caught, start refused from boot. Fix: `specialUse`, `onTimeout`, catch.
- [ ] **REC-4** P1 S, to test. No wake lock nor Wi-Fi lock while recording: a sleeping device may stall it.
- [ ] **REC-5** P2 M, checked. A recording is DONE as soon as one byte is written: disk full, lost NAS or missed HLS
  segments look like a success; failures are only a toast. Fix: partial state, notification, segment retry, space check.
- [ ] **REC-6** P1 M, checked. HLS recording ignores `EXT-X-KEY` (AES-128), `EXT-X-MAP` (fMP4) and separate audio (silent file),
  resolves segments against the address before the redirect (empty file), and starts with the whole window of the
  playlist (hours back). An HLS address without `.m3u8` is recorded as text, in a loop (REC-2).
- [ ] **REC-7** P2 S/M, reported. Exact alarms are asked for once; refused, recordings start late or not at all, silently.
- [ ] **REC-8** P3 S, reported. A recording whose time passed while the device was off stays "scheduled" for ever.
- [x] **REC-9** P1 M, checked. A recording started by its alarm (app closed), or of a secondary playlist, goes without the
  channel's headers nor its playlist's user agent, to the address stored when it was planned: providers that check them
  refuse it. Fix: read the channel again from the database (with REC-12).
  **Done 2026-12-24**: the channel is read from the database when the recording starts, with its playlist's user agent and its present address.
- [x] **REC-17** P2 S, checked. Stopping a recording while it waits for its place crashes the app (`InterruptedException` out of
  `Link.acquireBlocking`, no catch in `Recorder.run`).
  **Done 2026-12-24**: the wait is ended cleanly and the place let go.
- [ ] **REC-18** P2 M, to test. A write error (NAS gone) is taken for a network one: it goes on asking the provider, keeps the
  place and writes nothing; a full disk can crash the recording's thread.
- [ ] **REC-10** P3 M, reported. No warning when two scheduled recordings overlap on a one-connection account.

- [ ] **REC-11** P2 S, checked. `ui/GuideManage.kt:376`: a repeated recording adds 24 h a day: one hour off after a clock change.
- [~] **REC-12** P2 S, reported. Recordings and multiview skip the playlist's user agent and the Stalker one: refused where
  normal playback works.
  **Partly done 2026-12-24**: recordings done (REC-9); multiview to do.
- [ ] **REC-13** P2 S, checked. HLS recording reads the provider's playlist with no size cap (`Http.readCapped` exists).
- [x] **REC-14** P1 S, checked. Recordings of a deleted playlist keep their alarm and run with no place in the account's streams
  (`Link.acquire(pl = null)` says yes): stream limit. Fix: delete them with the playlist, refuse a missing one.
  **Done 2026-12-24**: planned recordings go with their playlist; a recording whose playlist is missing is refused.
- [ ] **REC-15** P2 S/M, reported. A planned recording that finds the account full or the linked devices unreachable at its first
  second is FAILED for good. Fix: ask again until the programme ends.
- [ ] **REC-16** P3 S, reported. A recording that loses its place only interrupts its thread: the socket can stay open 30 s.
- [ ] **REC-19** P1 M, reported. A recording on a FAT32 stick stops at 4 GB and is marked complete. Fix: parts played in order.

### Playlists, guide, database

- [x] **DATA-1** P0 with two playlists on, S, checked by three readers. `data/Repo.kt:468`: a background update in a cold process calls `load(pl.id)`, which writes
  that playlist as the primary one; the former primary is no longer on. Also loads every channel with no UI.
  **Done 2026-12-24**: an update in the background loads no list, so it no longer writes the primary playlist.
- [ ] **DATA-2** P1 M, checked. `data/StalkerSync.kt:29`: past the request budget the partial catalogue replaces the whole
  one, series are starved, and every update restarts at the first category. Fix: a cursor, keep the rows not reached.
- [ ] **DATA-3** P1 M, checked for resume points. Resume points, My list, reminders and history are filed under the primary
  playlist, not the item's own, and `progress.k` has no playlist: two accounts sharing stream ids mix their positions;
  deleting the primary deletes the others' data; My list opens a series on the wrong account. Fix: `(playlist, key)`.
- [ ] **DATA-4** P2 S, code checked, duration not measured. The database is VACUUMed whole on most days (>16 MB free, which
  every guide update leaves). Fix: only when the waste outweighs the live data.
- [ ] **DATA-5** P2 S, checked. `ui/Settings.kt:343,485,646`: settings read all the channels of a playlist, or count the
  whole guide, on the UI thread.
- [ ] **DATA-6** P2 S, checked. Catch-up of an M3U list of an Xtream panel uses the device's time zone (`xt_tz` is only
  written for Xtream playlists).
- [ ] **DATA-7** P2 S, checked. `feature/Cache.kt` `tempFiles`: film details and subtitles older than an hour are deleted at
  start, so they are asked again (subtitle quota).
- [ ] **DATA-8** P3 S, reported. The guide commit does not check that the playlist is still the same; name matches are
  written outside its transaction.
- [ ] **DATA-9** P3 S, reported. An empty 200 answer from Jellyfin empties its catalogue.
- [ ] **DATA-10** P3 S/M, reported. `fmt_`, `cg_` and `cgto_` preferences are never cleaned; the whole file is rewritten at every zap.
- [ ] **DATA-11** P3 S, to test. A guide cut short may count as complete with Android's own XML parser.
- [ ] **DATA-12** P3 S, reported. Compiled SQL statements are never closed.

- [ ] **DATA-13** P1 S, checked. The learned connection limit (`max_conn_`), time zone and format survive a change of address
  or login: another provider inherits the old limit (stream limit). Fix: reset them when the account changes.
- [ ] **DATA-14** P1 M, checked. Turning an M3U playlist into Xtream (or back) changes every channel's key (`m:name` to
  `x:id`): favourites, hidden and locked channels, order, guide assignments and history are lost. Fix: map the keys.
- [ ] **DATA-15** P2 M, reported. Last channel, reminders, history and links look a channel up without its playlist: with two
  Xtream lists they can land on another channel with the same number.
- [ ] **DATA-16** P2 S, checked. Series progress reads only the 60 latest resume points: older series lose their bars and Resume.
- [ ] **DATA-17** P2 M, reported. Stored addresses hold the login: after a password change, Continue watching, My list and
  planned recordings point at dead addresses, and episode marks are lost.
- [ ] **DATA-18** P2 M, checked. M3U channels and all groups are known by name: a provider renaming one loses its lock, hiding
  and settings.
- [ ] **DATA-19** P2 S, reported. After a restore the app is not restarted: alarms, link keys and unlock state stay the old ones.
- [ ] **DATA-20** P2 S, to test. Favourite and lock writes run on a pool: two quick changes can be stored in the wrong order.
- [ ] **DATA-21** P2 M, reported. Lock and hide flags are merged by name across playlists: a group locked in one is locked in
  the other and cannot be unlocked from there. Recent channels of several lists are not merged by time.
- [ ] **DATA-22** P2 S, reported. The background update uses the global interval, not each playlist's; an app left open never updates.
- [ ] **DATA-23** P3 S, reported. A wrong clock (box before network time) trims the whole guide or updates everything twice.

From the comparison with Tiviate (Teluma reads an M3U list twice as fast and with half the memory; these are the gaps):

- [ ] **DATA-24** P1 M, checked. `data/Db.kt` `EpgWriter.commit`: a guide update drops the programmes already aired when the new
  file starts now or today: nothing left to replay on a catch-up channel. Fix: carry the past over before the swap.
- [ ] **DATA-25** P1 S, checked. `data/Xmltv.kt` `norm`: "UK - BBC One", "|UK| BBC One", "[UK] BBC One", "BBC One ᴴᴰ", "Full HD",
  8K, H264, HDR... find no guide by name. Fix: a second try with `NameClean`, a longer list of qualities.
- [ ] **DATA-26** P2 S, reported. iptv-org ids with a feed (`ARTE.de@SD`) do not match the guide's `ARTE.de`; "[Geo-blocked]" and
  "[Not 24/7]" stay in the names compared.
- [ ] **DATA-27** P2 S, checked. `data/M3u.kt`: a video stream given as a playlist is read without end and blocks every other update.
- [ ] **DATA-28** P2 S, checked. `data/Xtream.kt` `expectArray`, `login`: a PHP notice before the JSON fails the call.
- [ ] **DATA-29** P2 M, reported. Xtream categories: only the first of `category_ids` counts; "07" and 7 are not the same id;
  a list sent as text is ignored.
- [ ] **DATA-30** P2 S, to test. Updates run at the interface's priority: a slow box may stop answering the remote meanwhile.
- [ ] **DATA-31** P2 S/M, reported. Archive addresses: one form only for Xtream accounts, "auto" takes any three-part address for an
  Xtream one, EDEM links are asked in the Flussonic form (answered with live TV).
- [ ] **DATA-32** P3 S, reported. A display name shared by several countries goes to any of them; every `episode-num` system is read as an
  episode number (`crid://…/e12345`).
- [ ] **DATA-33** P3 S, reported. A Stalker archive given in days is read as hours; 60 s without an answer is short for big panels; an M3U
  address that stops working has no fallback to the panel's API.

### Sport

- [ ] **SPORT-1** P2 S, checked. Replay words missing (différé, Repetição, Reposição, Delayed, إعادة, ملخص...): replays shown as live.
- [ ] **SPORT-2** P2 S, checked. `NOT_LIVE` hides real events: "Show Jumping", "Special Stage", "Extra Time", "Ardennes Classics"...
- [ ] **SPORT-3** P2 S, reported. Followed teams are matched by ESPN's full name only: "PSG", "Man Utd" never count as My teams.
- [ ] **SPORT-4** P2 S, checked. `data/Leagues.kt:60`: "calcio" alone means Serie A.
- [ ] **SPORT-5** P2 S, checked. A "Football" category puts the NFL and college football under soccer.
- [ ] **SPORT-6** P2 S, checked. Sports channels not known as such: deportes, esportes, desporto, الرياضية, MagentaSport, SkySport1...
- [ ] **SPORT-7** P2 S, reported. ESPN out of reach: every request of the round is tried (about 48 s) instead of stopping at the first failure.
- [ ] **SPORT-8** P2 M, reported. One followed football club asks every football league (about 50 requests).
- [ ] **SPORT-9** P3 S, reported. "Lakers @ Celtics" and "Lakers at Celtics" are two cards; women's and U21 games merge with the men's; women's
  leagues count as showing the men's game; "×", "—" are not matchups; "Channel Islands Derby" is taken for a filler;
  a "Sports talk" category counts as sport.

### Security and privacy

- [x] **SEC-1** P0 S, checked. `feature/Backup.kt`: the backup holds the device's link identity and keys; restored on a
  second device, both ignore each other's streams (`Link.kt:750`) and the limit is no longer shared. It also holds
  `adb_key`, which opens a shell on the TV, and the PIN, in clear.
  **Done 2026-12-24**: what makes the device itself (link identity and keys, adb key) is neither saved nor restored (`Backup.deviceBound`, BackupTest). The PIN is SEC-4.
- [x] **SEC-2** P1 S, checked. `AndroidManifest.xml:43`: `allowBackup` with no rules: credentials, PIN, NAS and link keys
  go to Android's backup and device transfer (and clone the identity, as SEC-1).
  **Done 2026-12-24**: Android's backup and device transfer are off: Teluma has its own backup.
- [x] **SEC-3** P2 S, checked. `feature/PhoneSetup.kt:318,328`: the stored password is kept, and sent, when the server's
  address is changed from the phone page (Xtream, Stalker; Jellyfin already guards it).
  **Done 2026-12-24**: the kept password is dropped when the server changes (PhoneSetupTest).
- [ ] **SEC-4** P2 S, reported. The PIN is stored and exported in clear; backup and restore are not behind it.
- [ ] **SEC-7** P1 M, checked. Parental lock: only `Playback.playChannel` asks the PIN. Catch-up, multiview, the external
  player key, recordings, and channels sent by a linked device or a party play locked channels without it; their titles
  show in search, history and sport. Fix: one gate in `Playback.play`, plus multiview and the recorder.
- [x] **SEC-15** P1 S, checked. Phones and tablets: "PIN required for: Settings" does nothing, `ui/MobileSections.kt:178` shows
  the settings without asking.
  **Done 2026-12-24**: asked when the section opens.
- [ ] **SEC-8** P2 S, checked. `util/smb/SmbClient.kt:127`: an SMB answer without its signature (or in clear on an encrypted
  session) is accepted, so signing protects nothing on a hostile network; a guest session is accepted silently.
- [ ] **SEC-9** P2 S, checked. `player/MpvEngine.kt:72`: mpv accepts any TLS certificate (`tls-verify=no`), ExoPlayer checks
  them. A deliberate choice for broken providers? To decide by the owner.
- [ ] **SEC-10** P2 S/M, to check on the Forgejo instance. CI caches holding executables are shared between pull requests and
  the tag build that signs releases; tests run in the same step as signing.
- [ ] **SEC-11** P2 S, to test. XZ windows up to 1 GiB, Zstd's running out of memory not caught: a guide can crash a small box.
- [ ] **SEC-12** P3 S, checked. Debug builds only: the iroh lab service and activity are exported without a permission;
  with the bridge's network mode on, a token holder can read NAS passwords and playlist logins.
- [ ] **SEC-13** P3 S, reported. A hostile SFTP or SMB server can cause out of memory, an endless loop or an uncaught exception.
- [ ] **SEC-14** P3 S, checked. `util/Http.kt`: a redirect to a non-http address throws `ClassCastException`; headers follow a
  redirect to another port of the same host.
- [ ] **SEC-5** P3 S, reported. Parental lock: the wrong-code counter resets with the app; a channel sent by a linked device
  plays without the PIN; Sport opens the player before the PIN is answered.
- [ ] **SEC-6** P3 S, reported. The phone setup server has no total deadline per request: one client can hold its four slots.

### Other features

- [ ] **FEAT-1** P1 S, to test on Android 9. `feature/Updater.kt:168`: the signature check of a downloaded APK may always
  fail on API 28, so no update would install.
- [ ] **FEAT-2** P2 S, to test. Sport scores wait on the network on the 3-thread pool that also serves the UI's reads.
- [ ] **FEAT-3** P2 M, reported. Phone setup's trial playlists stay for good if the app dies during a check; a changed
  account is downloaded twice.

### Playback and screens

- [x] **PLAY-1** P1 S, checked. Touch: the speed chosen for a film stays on the engine: a live channel then plays at ×1.5.
  **Done 2026-12-24**: a live stream always starts at normal speed.
- [ ] **PLAY-2** P1 S, checked. Multiview does not follow the activity: after Home, up to nine streams go on with their sound
  and their connections. A reminder's Watch also opens the player over the tiles still playing.
- [ ] **PLAY-3** P1 S, checked. Auto frame rate is applied only if the stream becomes ready in the full-screen player: preview
  then full screen, the usual way on TV, never switches it; the delayed switch can fire after leaving.
- [ ] **PLAY-4** P2 S, checked. `ui/GuideScreen.kt:235`: closing any panel starts the last channel again when nothing plays: it
  undoes a Stop, and with an external player for live TV it opens that app again. (An auditor also reported a loop on
  coming back to Teluma: not so, `startActivity` goes through the overridden `startActivityForResult`.)
- [ ] **PLAY-5** P2 S, checked. Per-channel decoders are read under the primary playlist: ignored for a second list.
- [ ] **PLAY-6** P2 S, reported. Party with a playback speed other than ×1: everyone is sought every few seconds.
- [ ] **PLAY-7** P2 M, to test. "Play here" after a relay looks a film up by title only; no resume point through a relay.
- [ ] **PLAY-8** P3 S, reported. The audio offset is not applied to the guide preview and the mini player.
- [x] **PLAY-9** P1 S, checked. The resume point is saved only on stop, change or leaving: a power cut or a crash loses it.
  Fix: every 30-60 s, and on pause.
  **Done 2026-12-24**: stored every minute while the film plays.
- [x] **PLAY-23** P1 S, checked. `ui/MainActivity.kt:121`: Home or Back while the playlists load: the start goes on behind the
  launcher, the last channel plays with nothing on screen, and nothing stops it once the activity is closed (stream limit).
  **Done 2026-12-24**: the start waits for the app to be on screen, and is dropped once it is closed.
- [ ] **PLAY-24** P2 S, checked. Film details, one network request per poster, share the 3-thread `App.io` pool with the relay's opening,
  the answer to a take over (5 s of wait, for 6 s allowed), database reads and Record now.
- [ ] **PLAY-25** P2 S, to test. A home-screen link or reminder already used can play again when the app is reopened after its
  process was killed; one received during the first load is lost.
- [ ] **PLAY-10** P1 M, checked. A multiview tile whose stream fails stays black for good, its place still held (no listener).
- [ ] **PLAY-11** P2 S, checked. On an account with few connections, ExoPlayer's own retries ignore `scarce` after a timeout
  (about 30 connections instead of 5), and mpv never knows it. Multiview neither.
- [x] **PLAY-12** P2 S, checked. mpv says position 0 until the first picture: Reload or Home before it restarts the film at 0:00.
  **Done 2026-12-24**: mpv gives the place it was asked to start at until it knows its own.
- [ ] **PLAY-13** P2 S, checked. Error count reset only by a picture: a radio, or sound in the background, stops for good after
  five drops in an evening.
- [ ] **PLAY-14** P2 S, checked. A live stream that ends is opened again every 1.5 s without limit, and an address that cannot be
  resolved is asked again every 3 s for ever.
- [ ] **PLAY-15** P2 S, checked. Continue watching (touch) and Play next (TV home) start a film without its playlist: on Stalker and
  plain M3U it is not counted among the account's streams.
- [x] **PLAY-16** P2 S, checked. `ui/MobilePlayerScreen.kt:525`: every options sheet adds a guide listener again: leak.
  **Done 2026-12-24**: added once.
- [ ] **PLAY-17** P2 S, reported. Auto frame rate is reset when a screen opens over the player and not applied again after.
- [ ] **PLAY-18** P2 S, reported. `MainActivity.onDestroy` keeps the player's place: other devices see it watching.
- [ ] **PLAY-19** P2 S, to test. Background audio holds no wake or Wi-Fi lock: silence after a cut with the screen off.
- [ ] **PLAY-20** P2 S, to test. A film whose stream is cut short is marked watched and the next episode starts.
- [ ] **PLAY-21** P2 S, to test. `ConnGate`: a live retry may overlap a hung connection; a double close may leave the count at -1.
- [ ] **PLAY-22** P3 S/M, reported. No audio focus nor media session on TV; screen kept on with nothing playing (phones); engine
  retries undo a pause; raw English engine errors; "Still watching?" not asked in the background; up to nine players
  released on the UI thread.
- [ ] **PLAY-26** P1 S, to test. Live TS announced with a made-up length may loop without a picture (Tiviate 0.9.4).
- [ ] **PLAY-27** P1 S, to test. HLS whose `CODECS` names only the video may play silent (Tiviate 0.8.8). Fix: a second try that
  ignores the playlist's codecs.
- [ ] **PLAY-28** P2 M, to test. Frozen picture with the sound going on, or loading with a full buffer: not seen by `StallWatch`, never
  moves to mpv (Tiviate 0.9.6, 0.9.12).
- [ ] **PLAY-29** P2 S, to test. Broken FLV streams stay on ExoPlayer; mpv is not tried.
- [ ] **PLAY-30** P2 S, checked. No byte cap on the video buffer, for each multiview tile too: out of memory on small boxes.
- [ ] **PLAY-31** P2 S/M, reported. Cookies set by a stream's server are not sent with its segments; `user:pass@host` addresses send
  no Authorization.
- [ ] **PLAY-32** P2 S, checked. Catch-up `append` addresses are glued on with no care for `?` and `&`.
- [ ] **PLAY-33** P2 S, to test. ExoPlayer settings: frame rate hints (double Teluma's own), wake mode, surface timeout, live speed.
- [ ] **PLAY-34** P3 S, to test. System bars may stay over a film on phones; a live stream listing its tracks again loses the choice made.
- [ ] **LINK-1** P3 S, reported. A lost place is said free before its connection is closed; take over is offered on a device that only
  records; an overlap place is taken for streams that open no provider connection; long waits run on the UI's 3-thread
  pool; a limit changed by an update is not announced at once.
- [ ] **LINK-2** P3 S, to test. The local network listener is not restarted when it stops on an error.
- [ ] **LINK-3** P1 S, checked. The first priority list needs no Admin right (`feature/link/LinkPriority.kt:53`): a guest, or a device still
  waiting for approval, can put itself first and then stop the others' streams.
- [ ] **LINK-4** P1 S, checked in the code, to test on a device. After standby, a stream is granted on what was known before it: the
  limit is exceeded until the next status (15 s). Fix: ask the group again on waking before granting.
- [ ] **LINK-5** P2 M, reported. On the local network, a recorded message sent again by an unknown device is taken as fresh (stops a stream,
  frees a place). Fix: freshness proven by the answer to a number, whatever the way.
- [ ] **LINK-6** P2 S/M, reported. The Remote right contains all the others: its keys can answer the approval panels and open the
  link's settings. Fix: ignore remote keys there.
- [ ] **LINK-7** P2 M, reported. Places announced with a wrong signature can stop a real stream; they should only count, never evict.
- [ ] **LINK-8** P2 M, reported. iroh: any endpoint can connect; no cap on peers, 1 MiB frames opened on the UI thread, unbounded queue.
- [ ] **LINK-9** P2 S, reported. Local network: every announce wakes the UI thread and its lists are never pruned; old-style join
  requests pile up dialogs.
- [ ] **LINK-10** P2 M, to test. While an external player is in front, the place is lost once Android freezes Teluma.
- [ ] **LINK-11** P2 S, to test. A Nostr relay that refuses only the kept status is taken as down: the stream can be cut for nothing.
- [ ] **LINK-12** P2 S, to test. A device whose old address went to another one can be declared gone while it plays.
- [ ] **LINK-13** P3 S/M, reported. Smaller ones: a Rust panic closes the app; leaving then joining again at once starts the links twice; an HLS relay's
  cache is never pruned; Watch here does not ask for the Relay right; iroh restarted on the UI thread.
- [ ] **UI-1** P2 M, reported. Search: programmes and films of the primary playlist only, films of hidden categories shown,
  TV and touch match differently.
- [x] **UI-2** P2 S, checked. `ui/SearchScreen.kt:165`: a listener never removed keeps every search screen in memory.
  **Done 2026-12-24**: the listener leaves with the screen.
- [ ] **UI-3** P2 S, reported. Logos and posters are downloaded with no size limit.
- [ ] **UI-4** P2 M, reported. TalkBack: the guide, menus, settings and poster walls say nothing.
- [ ] **UI-5** P2 S, to test. Moving or copying a big group writes one preference per channel on the UI thread.
- [ ] **UI-6** P2 M, reported. The app killed while a system picker is open loses the choice.
- [ ] **UI-7** P2 M, to test. "All movies" builds a card per title: heavy with 50 000 films.
- [ ] **UI-8** P2 S, reported. Phones show TV-only settings that do nothing there; ExoPlayer-only settings are not marked.
- [ ] **UI-9** P2 S, reported. A reminder that wakes the device opens the app without the reminder.
- [ ] **UI-10** P3 M, checked. Arabic and Hebrew ship, but `supportsRtl` is false: left-to-right layout.
- [ ] **UI-11** P3 S, reported. Smaller ones: storage permission on Android 8-10 needs a second press; shared icon tint;
  fast-forward past the end of the guide; file picker reads folders on the UI thread; an update stops a recording unasked.

- [ ] **UI-12** P1 S/M, checked. Wizard: going back during a slow load and trying again shows "Error" for a correct playlist:
  the answer of the abandoned update is taken for the new one's (`ui/WizardScreen.kt:641`).
- [ ] **UI-13** P2 M, checked. Wizard: the playlist is stored before it is accepted: an app killed meanwhile leaves a ghost playlist.
- [ ] **UI-14** P2 S, checked. Wizard: the real cause of a failure (wrong password, expired account) is hidden behind a general message.
- [ ] **UI-15** P2 S, checked. `ui/MobileSearchScreen.kt:92`: the guide cache, made for the UI thread, is used from another one:
  can corrupt it or crash.
- [ ] **UI-16** P2 S/M, checked. Phone or tablet layout is chosen at start only: folding, split screen or a resized window keep the
  wrong one.
- [ ] **UI-17** P2 S, to test on Android 8-10. The keyboard covers the lower fields and the button of forms.
- [ ] **UI-18** P2 M, reported. Two playlists with a channel of the same name: tapping one can open, lock or favourite the other.
- [ ] **UI-19** P2 S, checked. Hiding or sorting the groups of a secondary playlist is not applied until the app restarts.
- [ ] **UI-20** P3 S, reported. Each colour or text size change runs the start-up update again; "Update all" says done even when it failed.
- [ ] **UI-21** P3 M, reported. The system's font size is ignored on phones; some touch targets are under 48 dp.
- [ ] **UI-22** P3 S, reported. Smaller ones: a few texts not translated, passwords shown in settings rows, Back during the wizard's last step,
  a card shown on a closed activity (`feature/PrivateDns.kt`), history deleted with no confirmation on touch.

### Tests and docs

- [ ] **TEST-1** P2 M, checked by the count of skipped tests. The SSH and SMB protocol tests never run in CI. Fix: scripted
  servers in the tests, with wrong signatures and host keys.
- [ ] **DOC-1** P3 S, reported. docs/mobile.md (double tap 10 s, a file that does not exist) and docs/reference.md (TODO markers).

## Improvements

- [ ] **IMP-1** M. `Repo.load` reads and rebuilds everything for a hidden group or a sort change: keep the rows in memory.
- [ ] **IMP-2** S/M. Xtream guides never use conditional download: the whole XMLTV and up to 150 requests at each update.
- [ ] **IMP-3** S/M. `onDowngrade`, and a migration test from every old schema.
- [ ] **IMP-4** M. Full-text index for programme search, index on `vod(pl, sid)`.
- [ ] **IMP-5** M. Background update: ask Android to run it again when it is cut, and resume.
- [ ] **IMP-6** S. A tested allow-list of what a backup holds, shared with Android's extraction rules (with SEC-1, SEC-2).
- [ ] **IMP-7** M. Tests of the recorder's loops against a local server.
- [ ] **IMP-8** M. A signature on the release's SHA256SUMS.

- [ ] **IMP-9** M. One reference `(playlist, key)` for everything stored: DATA-3, 15, 17, 21, PLAY-5 and REC-1 have this one cause.
- [ ] **IMP-10** M. One gate for every way a stream starts (PIN, connection, redirect), automatic starts told apart: SEC-7, PLAY-4.
- [ ] **IMP-11** M. Speed, audio offset and decoders applied where a stream starts, not by each screen: PLAY-1, 5, 8.
- [ ] **IMP-12** M. Device secrets in a file of their own, encrypted by the Android Keystore, outside every backup.
- [ ] **IMP-13** L. Parity: online subtitles, intro marking and multiview on touch; playback speed on TV.

- [ ] **IMP-14** M. Watch the channel being recorded from its file, instead of "limit reached" on a one-connection account.
- [ ] **IMP-15** M. The player's error and retry logic apart from the engines, tested with a fake engine and clock.
- [ ] **IMP-16** M. `Screen.onStop` / `onStart`, so every screen with engines follows the activity: PLAY-2.

- [ ] **IMP-17** M. Playback owned by the process, with an activity attached or not: PLAY-18, PLAY-23.
- [ ] **IMP-18** S. Long-lived threads (recording, relay, link) catch and log what escapes, instead of closing the app.
- [ ] **IMP-19** S/M. Stop the link's sockets and multicast locks when nothing needs them (battery of phones).

- [ ] **IMP-20** M/L. Rewind live TV from a window on disk, on top of the relay's single connection.
- [ ] **IMP-21** M. An event log and a report the user can send: what made Tiviate's bugs findable.
- [ ] **IMP-22** M. Record a series: its coming airings by title.
- [ ] **IMP-23** S/M. Louder sound and night mode (Android's own effects); screen off with the sound on; the same channel's other
  sources picked by hand; save a recording to Downloads.

- [ ] **IMP-24** L. The link's decisions (claims, places, fence) apart from the singleton, tested with several simulated devices:
  standby, cuts, replays, crossed claims.
- [ ] **IMP-25** S. Orders (take over and its answer) sent by every way at once, as statuses are.

- [ ] **IMP-26** M. Skip the guide's unwanted programmes before the XML parser (up to 5 times faster when few channels are wanted).
- [ ] **IMP-27** S/M. Sport: a row of the provider's event channels with no guide; `EPISODE` only when the title has a digit; tests of the scores.

## Licence

- [ ] **LIC-1** To decide by the owner. An auditor finds that the sport code (`SportDetect`, `GameMatch`, `Leagues`, `Espn`, `Sports`) shares
  expressions, structure and comments with Tiviate's, which is GPL-3.0, while Teluma is MIT. Git does not say which came first.

## Dependencies

- [x] **DEP-1** Updated on 2026-12-24: Media3 1.11.2, Android Gradle Plugin 9.5.3, Gradle 9.9.4, Rust 1.100.1, iroh 1.7.0,
  jni 0.22.5, tokio 1.55.0, tracing 0.1.45, tracing-subscriber 0.3.24, the rest of Cargo.lock, and in CI rustup 1.29.4 and
  the SDK command-line tools. Checked: 545 unit tests (19 skipped, as before), 6 Rust tests, lint with no issue, release
  APKs built and free of the bridge. libmpv 1.1.0 and JUnit 4.13.2 are the latest. Not run on a device yet.
- [ ] **DEP-2** S. CI actions `checkout` v4 (latest v7) and `cache` v4 (latest v6): try them on the Forgejo runner.
