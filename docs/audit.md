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
- [x] **REC-3** P1 M, code checked, crash to test. `RecordService` is `dataSync`: 6 h a day at most on Android 15+, no
  `onTimeout`, `startForeground` not caught, start refused from boot. Fix: `specialUse`, `onTimeout`, catch.
  **Written 2026-12-24**: `specialUse` on Android 14+, a refused start and `onTimeout` handled.
- [x] **REC-4** P1 S, to test. No wake lock nor Wi-Fi lock while recording: a sleeping device may stall it.
  **Written 2026-12-24**: both locks for the length of the recording.
- [x] **REC-5** P2 M, checked. A recording is DONE as soon as one byte is written: disk full, lost NAS or missed HLS
  segments look like a success; failures are only a toast. Fix: partial state, notification, segment retry, space check.
  **Written 2026-12-24**: a state "incomplete" (over 30 s missing, refused, or a write error), and a notification.
- [x] **REC-6** P1 M, checked. HLS recording ignores `EXT-X-KEY` (AES-128), `EXT-X-MAP` (fMP4) and separate audio (silent file),
  resolves segments against the address before the redirect (empty file), and starts with the whole window of the
  playlist (hours back). An HLS address without `.m3u8` is recorded as text, in a loop (REC-2).
  **Written 2026-12-24**: `feature/RecordStream.kt`, `RecordMux.kt`: keys, fMP4, byte ranges, separate audio, addresses after the redirect. Left: packed AAC audio lists.
- [x] **REC-7** P2 S/M, reported. Exact alarms are asked for once; refused, recordings start late or not at all, silently.
  **Written 2026-12-24**: `USE_EXACT_ALARM` on 13+; without exact alarms it is woken early and waits.
- [x] **REC-8** P3 S, reported. A recording whose time passed while the device was off stays "scheduled" for ever.
  **Written 2026-12-24**: failed, or incomplete when something was recorded.
- [x] **REC-9** P1 M, checked. A recording started by its alarm (app closed), or of a secondary playlist, goes without the
  channel's headers nor its playlist's user agent, to the address stored when it was planned: providers that check them
  refuse it. Fix: read the channel again from the database (with REC-12).
  **Done 2026-12-24**: the channel is read from the database when the recording starts, with its playlist's user agent and its present address.
- [x] **REC-17** P2 S, checked. Stopping a recording while it waits for its place crashes the app (`InterruptedException` out of
  `Link.acquireBlocking`, no catch in `Recorder.run`).
  **Done 2026-12-24**: the wait is ended cleanly and the place let go.
- [x] **REC-18** P2 M, to test. A write error (NAS gone) is taken for a network one: it goes on asking the provider, keeps the
  place and writes nothing; a full disk can crash the recording's thread.
  **Written 2026-12-24**: a write error is told apart from a network one.
- [x] **REC-10** P3 M, reported. No warning when two scheduled recordings overlap on a one-connection account.
  **Written 2026-12-24**: a warning when planning beyond the account's limit.

- [x] **REC-11** P2 S, checked. `ui/GuideManage.kt:376`: a repeated recording adds 24 h a day: one hour off after a clock change.
  **Written 2026-12-24**: calendar days.
- [x] **REC-12** P2 S, reported. Recordings and multiview skip the playlist's user agent and the Stalker one: refused where
  normal playback works.
  **Partly done 2026-12-24**: recordings done (REC-9); multiview to do.
  **Written 2026-12-24**: multiview too.
- [x] **REC-13** P2 S, checked. HLS recording reads the provider's playlist with no size cap (`Http.readCapped` exists).
  **Written 2026-12-24**: capped, and joined near the live edge.
- [x] **REC-14** P1 S, checked. Recordings of a deleted playlist keep their alarm and run with no place in the account's streams
  (`Link.acquire(pl = null)` says yes): stream limit. Fix: delete them with the playlist, refuse a missing one.
  **Done 2026-12-24**: planned recordings go with their playlist; a recording whose playlist is missing is refused.
- [x] **REC-15** P2 S/M, reported. A planned recording that finds the account full or the linked devices unreachable at its first
  second is FAILED for good. Fix: ask again until the programme ends.
  **Written 2026-12-24**: asks again every 10 s until the programme ends.
- [x] **REC-16** P3 S, reported. A recording that loses its place only interrupts its thread: the socket can stay open 30 s.
  **Written 2026-12-24**: the connection is cut at once.
- [x] **REC-19** P1 M, reported. A recording on a FAT32 stick stops at 4 GB and is marked complete. Fix: parts played in order.
  **Written 2026-12-24**: `feature/RecordFile.kt`: a new part at the limit, or on the device when the NAS goes away; read as one.

### Playlists, guide, database

- [x] **DATA-1** P0 with two playlists on, S, checked by three readers. `data/Repo.kt:468`: a background update in a cold process calls `load(pl.id)`, which writes
  that playlist as the primary one; the former primary is no longer on. Also loads every channel with no UI.
  **Done 2026-12-24**: an update in the background loads no list, so it no longer writes the primary playlist.
- [x] **DATA-2** P1 M, checked. `data/StalkerSync.kt:29`: past the request budget the partial catalogue replaces the whole
  one, series are starved, and every update restarts at the first category. Fix: a cursor, keep the rows not reached.
  **Written 2026-12-24**: the Stalker video club goes on at the category where it stopped; those not read keep their rows.
- [x] **DATA-3** P1 M, checked for resume points. Resume points, My list, reminders and history are filed under the primary
  playlist, not the item's own, and `progress.k` has no playlist: two accounts sharing stream ids mix their positions;
  deleting the primary deletes the others' data; My list opens a series on the wrong account. Fix: `(playlist, key)`.
  **Written 2026-12-24**: by playlist and key; old rows filed again by their address (`data/Refile.kt`, database version 12).
- [x] **DATA-4** P2 S, code checked, duration not measured. The database is VACUUMed whole on most days (>16 MB free, which
  every guide update leaves). Fix: only when the waste outweighs the live data.
  **Written 2026-12-24**: only when half the file is free.
- [x] **DATA-5** P2 S, checked. `ui/Settings.kt:343,485,646`: settings read all the channels of a playlist, or count the
  whole guide, on the UI thread.
  **Written 2026-12-24**: read off the UI thread.
- [x] **DATA-6** P2 S, checked. Catch-up of an M3U list of an Xtream panel uses the device's time zone (`xt_tz` is only
  written for Xtream playlists).
  **Written 2026-12-24**: the panel's time zone is stored for such lists too.
- [x] **DATA-7** P2 S, checked. `feature/Cache.kt` `tempFiles`: film details and subtitles older than an hour are deleted at
  start, so they are asked again (subtitle quota).
  **Written 2026-12-24**: details kept 7 days, subtitles 30.
- [x] **DATA-8** P3 S, reported. The guide commit does not check that the playlist is still the same; name matches are
  written outside its transaction.
  **Written 2026-12-24**: identity checked, matches in the same transaction.
- [x] **DATA-9** P3 S, reported. An empty 200 answer from Jellyfin empties its catalogue.
  **Written 2026-12-24**: an empty answer empties nothing.
- [x] **DATA-10** P3 S/M, reported. `fmt_`, `cg_` and `cgto_` preferences are never cleaned; the whole file is rewritten at every zap.
  **Partly written 2026-12-24**: old keys and validators cleaned; the file is still rewritten at every zap.
  **Written 2026-12-24**: last channel, last group and history in a file of their own (`teluma_zap`), moved once, in the backup.
- [x] **DATA-11** P3 S, to test. A guide cut short may count as complete with Android's own XML parser.
  **Written 2026-12-24**: complete only when its end was read.
- [x] **DATA-12** P3 S, reported. Compiled SQL statements are never closed.
  **Written 2026-12-24**: closed.

- [x] **DATA-13** P1 S, checked. The learned connection limit (`max_conn_`), time zone and format survive a change of address
  or login: another provider inherits the old limit (stream limit). Fix: reset them when the account changes.
  **Written 2026-12-24**: forgotten when the server or the login changes; the limit set by hand when the login does.
- [x] **DATA-14** P1 M, checked. Turning an M3U playlist into Xtream (or back) changes every channel's key (`m:name` to
  `x:id`): favourites, hidden and locked channels, order, guide assignments and history are lost. Fix: map the keys.
  **Partly written 2026-12-24**: channels and resume points follow both ways; My list films from M3U to Xtream only.
  **Written 2026-12-24**: My list films, resume points and history follow to the M3U addresses. A series has no M3U equivalent: it waits for a return to Xtream.
- [x] **DATA-15** P2 M, reported. Last channel, reminders, history and links look a channel up without its playlist: with two
  Xtream lists they can land on another channel with the same number.
  **Written 2026-12-24**: with UI-18.
- [x] **DATA-16** P2 S, checked. Series progress reads only the 60 latest resume points: older series lose their bars and Resume.
  **Written 2026-12-24**: no limit.
- [x] **DATA-17** P2 M, reported. Stored addresses hold the login: after a password change, Continue watching, My list and
  planned recordings point at dead addresses, and episode marks are lost.
  **Written 2026-12-24**: stored addresses follow the new login.
- [x] **DATA-18** P2 M, checked. M3U channels and all groups are known by name: a provider renaming one loses its lock, hiding
  and settings.
  **Written 2026-12-24**: a renamed channel or group keeps its settings (same address, stream number or single match).
- [x] **DATA-19** P2 S, reported. After a restore the app is not restarted: alarms, link keys and unlock state stay the old ones.
  **Written 2026-12-24**: alarms, unlock state and links start again; recordings planned on another account are dropped.
- [x] **DATA-20** P2 S, to test. Favourite and lock writes run on a pool: two quick changes can be stored in the wrong order.
  **Written 2026-12-24**: one ordered queue of writes.
- [x] **DATA-21** P2 M, reported. Lock and hide flags are merged by name across playlists: a group locked in one is locked in
  the other and cannot be unlocked from there. Recent channels of several lists are not merged by time.
  **Written 2026-12-24**: each playlist its own flags; recent channels merged by time.
- [x] **DATA-22** P2 S, reported. The background update uses the global interval, not each playlist's; an app left open never updates.
  **Written 2026-12-24**: the shortest interval of the playlists on; also with the app open.
- [x] **DATA-23** P3 S, reported. A wrong clock (box before network time) trims the whole guide or updates everything twice.
  **Written 2026-12-24**: nothing trimmed nor updated while the clock is implausible in the past.

From the comparison with Tiviate (Teluma reads an M3U list twice as fast and with half the memory; these are the gaps):

- [x] **DATA-24** P1 M, checked. `data/Db.kt` `EpgWriter.commit`: a guide update drops the programmes already aired when the new
  file starts now or today: nothing left to replay on a catch-up channel. Fix: carry the past over before the swap.
  **Written 2026-12-24**: carried over inside the swap.
- [x] **DATA-25** P1 S, checked. `data/Xmltv.kt` `norm`: "UK - BBC One", "|UK| BBC One", "[UK] BBC One", "BBC One ᴴᴰ", "Full HD",
  8K, H264, HDR... find no guide by name. Fix: a second try with `NameClean`, a longer list of qualities.
  **Written 2026-12-24**: a second try on the cleaned name; every match is worked out again once.
- [x] **DATA-26** P2 S, reported. iptv-org ids with a feed (`ARTE.de@SD`) do not match the guide's `ARTE.de`; "[Geo-blocked]" and
  "[Not 24/7]" stay in the names compared.
  **Written 2026-12-24**: both ways.
- [x] **DATA-27** P2 S, checked. `data/M3u.kt`: a video stream given as a playlist is read without end and blocks every other update.
  **Written 2026-12-24**: refused at once.
- [x] **DATA-28** P2 S, checked. `data/Xtream.kt` `expectArray`, `login`: a PHP notice before the JSON fails the call.
  **Written 2026-12-24**: skipped.
- [x] **DATA-29** P2 M, reported. Xtream categories: only the first of `category_ids` counts; "07" and 7 are not the same id;
  a list sent as text is ignored.
  **Partly written 2026-12-24**: ids normalised, lists as text read; a channel is still in one category.
  **Written 2026-12-24**: every category kept (columns `also`, table `vodalso`, step 12); once in All; locked if one of its groups is, hidden if all are.
- [x] **DATA-30** P2 S, to test. Updates run at the interface's priority: a slow box may stop answering the remote meanwhile.
  **Written 2026-12-24**: background priority. Duration to measure on a slow box.
- [x] **DATA-31** P2 S/M, reported. Archive addresses: one form only for Xtream accounts, "auto" takes any three-part address for an
  Xtream one, EDEM links are asked in the Flussonic form (answered with live TV).
  **Written 2026-12-24**: a second form for Xtream, "auto" needs a stream number, EDEM by utc.
- [x] **DATA-32** P3 S, reported. A display name shared by several countries goes to any of them; every `episode-num` system is read as an
  episode number (`crid://…/e12345`).
  **Written 2026-12-24**: the channel's own country first; only episode numbers are read as such.
- [x] **DATA-33** P3 S, reported. A Stalker archive given in days is read as hours; 60 s without an answer is short for big panels; an M3U
  address that stops working has no fallback to the panel's API.
  **Partly written 2026-12-24**: days read, 120 s for the big lists. An M3U address that died has no fallback: it would change the playlist's type.
  **Written 2026-12-24**: after two failures of get.php the update is built from player_api with the same keys and addresses.

### Sport

- [x] **SPORT-1** P2 S, checked. Replay words missing (différé, Repetição, Reposição, Delayed, إعادة, ملخص...): replays shown as live.
  **Written 2026-12-24, tests to run**: replay words in nine more languages (`NOT_LIVE`, `GameMatch.REPLAY`).
  **Written 2026-12-24**: game page on TV and touch: channels and why, moments, line-ups, statistics, table, venue. Tennis and fight cards: basic facts only.
- [x] **SPORT-2** P2 S, checked. `NOT_LIVE` hides real events: "Show Jumping", "Special Stage", "Extra Time", "Ardennes Classics"...
  **Written 2026-12-24, tests to run**: the names of real events are put aside first (`EVENT_NAMES`).
  **Written 2026-12-24**: a Tables category, and on the game and team pages; a table older than last season is not shown (ESPN's Top 14).
- [x] **SPORT-3** P2 S, reported. Followed teams are matched by ESPN's full name only: "PSG", "Man Utd" never count as My teams.
  **Written 2026-12-24, tests to run**: a followed team is found by the names guides give it, in games of its sport (`Team.namedIn`).
  **Written 2026-12-24**: about thirty competitions more.
- [x] **SPORT-4** P2 S, checked. `data/Leagues.kt:60`: "calcio" alone means Serie A.
  **Written 2026-12-24, tests to run**: "calcio" no longer names Serie A.
  **Written 2026-12-24**: badges, a disc and an initial without picture.
- [x] **SPORT-5** P2 S, checked. A "Football" category puts the NFL and college football under soccer.
  **Written 2026-12-24, tests to run**: the title decides between the two footballs.
  **Written 2026-12-24**: a setting, "Show the score" per game; the guide and the alerts follow it.
- [x] **SPORT-6** P2 S, checked. Sports channels not known as such: deportes, esportes, desporto, الرياضية, MagentaSport, SkySport1...
  **Written 2026-12-24, tests to run**: more words, and names ending in "sport" in one piece.
  **Written 2026-12-24**: team page, reminder and goal alerts (off by default, asked only while the app is in front).
- [x] **SPORT-7** P2 S, reported. ESPN out of reach: every request of the round is tried (about 48 s) instead of stopping at the first failure.
  **Written 2026-12-24, tests to run**: the round stops after two requests without an answer.
  **Written 2026-12-24**: reasons shown, the channel of a competition remembered, a title with another opponent refused.
- [x] **SPORT-8** P2 M, reported. One followed football club asks every football league (about 50 requests).
  **Written 2026-12-24, tests to run**: a club's own country and Europe (`Leagues.of`); teams followed before keep asking all until followed again.
  **Written 2026-12-24**: yesterday to seven days ahead, live first.
- [x] **SPORT-9** P3 S, reported. "Lakers @ Celtics" and "Lakers at Celtics" are two cards; women's and U21 games merge with the men's; women's
  leagues count as showing the men's game; "×", "—" are not matchups; "Channel Islands Derby" is taken for a filler;
  a "Sports talk" category counts as sport.
  **Written 2026-12-24, tests to run**: done, but for names stuck together ("PSG-OM").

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
- [x] **SEC-4** P2 S, reported. The PIN is stored and exported in clear; backup and restore are not behind it.
  **Written 2026-12-24**: a salted hash (`data/Pin.kt`), the clear one migrated; backup and restore behind the PIN.
- [x] **SEC-7** P1 M, checked. Parental lock: only `Playback.playChannel` asks the PIN. Catch-up, multiview, the external
  player key, recordings, and channels sent by a linked device or a party play locked channels without it; their titles
  show in search, history and sport. Fix: one gate in `Playback.play`, plus multiview and the recorder.
  **Written 2026-12-24**: one PIN gate in `Playback.play`; `watchGate` for recordings, multiview and the external player.
- [x] **SEC-15** P1 S, checked. Phones and tablets: "PIN required for: Settings" does nothing, `ui/MobileSections.kt:178` shows
  the settings without asking.
  **Done 2026-12-24**: asked when the section opens.
- [x] **SEC-8** P2 S, checked. `util/smb/SmbClient.kt:127`: an SMB answer without its signature (or in clear on an encrypted
  session) is accepted, so signing protects nothing on a hostile network; a guest session is accepted silently.
  **Written 2026-12-24**: refused; a guest session is refused when a name and a password were given.
- [x] **SEC-9** P2 S, checked. `player/MpvEngine.kt:72`: mpv accepts any TLS certificate (`tls-verify=no`), ExoPlayer checks
  them. A deliberate choice for broken providers? To decide by the owner.
  **Written 2026-12-28**: mpv checks against the authorities of the device (`CaBundle`, those the user added too); a refusal is said, and Settings > Player
  has "Accept invalid certificates", off. `CaBundleTest`.
  **Seen on the TV box 2026-12-28**: a refused certificate gives a clear message in both engines, and plays in mpv once "accept any certificate" is on, whatever the engine fallback setting is.
- [x] **SEC-10** P2 S/M, to check on the Forgejo instance. CI caches holding executables are shared between pull requests and
  the tag build that signs releases; tests run in the same step as signing.
  **Written 2026-12-24**: pull requests have caches of their own; the tests run before the signing key is unpacked. To see on the runner.
- [x] **SEC-11** P2 S, to test. XZ windows up to 1 GiB, Zstd's running out of memory not caught: a guide can crash a small box.
  **Written 2026-12-24**: window capped by the memory; running out of it is an ordinary error.
- [x] **SEC-12** P3 S, checked. Debug builds only: the iroh lab service and activity are exported without a permission;
  with the bridge's network mode on, a token holder can read NAS passwords and playlist logins.
  **Partly written 2026-12-24**: the iroh lab needs the DUMP permission; the bridge's network mode still shows secrets to its token's holder (debug builds).
  **Written 2026-12-24**: the bridge over the network masks every answer and refuses raw reads; screenshots are not masked.
- [x] **SEC-13** P3 S, reported. A hostile SFTP or SMB server can cause out of memory, an endless loop or an uncaught exception.
  **Written 2026-12-24**: bounds, limits and deadlines.
- [x] **SEC-14** P3 S, checked. `util/Http.kt`: a redirect to a non-http address throws `ClassCastException`; headers follow a
  redirect to another port of the same host.
  **Written 2026-12-24**: http(s) only; secret headers stay on their port.
- [x] **SEC-5** P3 S, reported. Parental lock: the wrong-code counter resets with the app; a channel sent by a linked device
  plays without the PIN; Sport opens the player before the PIN is answered.
  **Written 2026-12-24**: the count and the block survive a restart; cancelling closes the empty player.
- [x] **SEC-6** P3 S, reported. The phone setup server has no total deadline per request: one client can hold its four slots.
  **Written 2026-12-24**: 20 s to receive a request, 60 s to answer.

### Other features

- [x] **FEAT-1** P1 S, to test on Android 9. `feature/Updater.kt:168`: the signature check of a downloaded APK may always
  fail on API 28, so no update would install.
  **Written 2026-12-24**: the older signatures field is read on Android 9. To try there.
- [x] **FEAT-2** P2 S, to test. Sport scores wait on the network on the 3-thread pool that also serves the UI's reads.
  **Written 2026-12-24**: a thread of its own.
- [x] **FEAT-3** P2 M, reported. Phone setup's trial playlists stay for good if the app dies during a check; a changed
  account is downloaded twice.
  **Partly written 2026-12-24**: trial playlists left by a crash go at the next start; a changed account is still downloaded twice.
  **Written 2026-12-24**: a changed account takes the lists its trial downloaded; Jellyfin only signs in.

### Playback and screens

- [x] **PLAY-1** P1 S, checked. Touch: the speed chosen for a film stays on the engine: a live channel then plays at ×1.5.
  **Done 2026-12-24**: a live stream always starts at normal speed.
- [x] **PLAY-2** P1 S, checked. Multiview does not follow the activity: after Home, up to nine streams go on with their sound
  and their connections. A reminder's Watch also opens the player over the tiles still playing.
  **Written 2026-12-24**: multiview lets its streams go when the app stops and asks for its places again on coming back.
- [x] **PLAY-3** P1 S, checked. Auto frame rate is applied only if the stream becomes ready in the full-screen player: preview
  then full screen, the usual way on TV, never switches it; the delayed switch can fire after leaving.
  **Written 2026-12-24**: one task, also run when the player opens on a stream already playing, cancelled on leaving.
- [x] **PLAY-4** P2 S, checked. `ui/GuideScreen.kt:235`: closing any panel starts the last channel again when nothing plays: it
  undoes a Stop, and with an external player for live TV it opens that app again. (An auditor also reported a loop on
  coming back to Teluma: not so, `startActivity` goes through the overridden `startActivityForResult`.)
  **Written 2026-12-24**: the last channel starts only when the guide opens or comes back from another screen.
- [x] **PLAY-5** P2 S, checked. Per-channel decoders are read under the primary playlist: ignored for a second list.
  **Written 2026-12-24**: read under the channel's own playlist.
- [x] **PLAY-6** P2 S, reported. Party with a playback speed other than ×1: everyone is sought every few seconds.
  **Written 2026-12-24**: normal speed during a party, the user's own after.
- [x] **PLAY-7** P2 M, to test. "Play here" after a relay looks a film up by title only; no resume point through a relay.
  **Partly written 2026-12-24**: by its key on the same account, with a resume point; still by title on another account.
  **Written 2026-12-24**: by title and year, then length; the viewer chooses when several remain (`FilmMatch.kt`).
- [x] **PLAY-8** P3 S, reported. The audio offset is not applied to the guide preview and the mini player.
  **Written 2026-12-24**: applied in `Playback`.
- [x] **PLAY-9** P1 S, checked. The resume point is saved only on stop, change or leaving: a power cut or a crash loses it.
  Fix: every 30-60 s, and on pause.
  **Done 2026-12-24**: stored every minute while the film plays.
- [x] **PLAY-23** P1 S, checked. `ui/MainActivity.kt:121`: Home or Back while the playlists load: the start goes on behind the
  launcher, the last channel plays with nothing on screen, and nothing stops it once the activity is closed (stream limit).
  **Done 2026-12-24**: the start waits for the app to be on screen, and is dropped once it is closed.
- [x] **PLAY-24** P2 S, checked. Film details, one network request per poster, share the 3-thread `App.io` pool with the relay's opening,
  the answer to a take over (5 s of wait, for 6 s allowed), database reads and Record now.
  **Written 2026-12-24**: a pool of its own (`App.net`).
- [x] **PLAY-25** P2 S, to test. A home-screen link or reminder already used can play again when the app is reopened after its
  process was killed; one received during the first load is lost.
  **Written 2026-12-24**: used ones are not played again; one received while the lists load is kept.
- [x] **PLAY-10** P1 M, checked. A multiview tile whose stream fails stays black for good, its place still held (no listener).
  **Written 2026-12-24**: a tile tries again at the player's pace, then frees its place and shows the error.
- [x] **PLAY-11** P2 S, checked. On an account with few connections, ExoPlayer's own retries ignore `scarce` after a timeout
  (about 30 connections instead of 5), and mpv never knows it. Multiview neither.
  **Written 2026-12-24**: no retries of the engines' own on accounts of one or two streams.
- [x] **PLAY-12** P2 S, checked. mpv says position 0 until the first picture: Reload or Home before it restarts the film at 0:00.
  **Done 2026-12-24**: mpv gives the place it was asked to start at until it knows its own.
- [x] **PLAY-13** P2 S, checked. Error count reset only by a picture: a radio, or sound in the background, stops for good after
  five drops in an evening.
  **Written 2026-12-24**: reset after 20 s of steady play.
- [x] **PLAY-14** P2 S, checked. A live stream that ends is opened again every 1.5 s without limit, and an address that cannot be
  resolved is asked again every 3 s for ever.
  **Written 2026-12-24**: waits from 1.5 to 15 s, given up after 8 ends in a row; an address not resolved counts.
- [x] **PLAY-15** P2 S, checked. Continue watching (touch) and Play next (TV home) start a film without its playlist: on Stalker and
  plain M3U it is not counted among the account's streams.
  **Written 2026-12-24**: the playlist goes with the film.
- [x] **PLAY-16** P2 S, checked. `ui/MobilePlayerScreen.kt:525`: every options sheet adds a guide listener again: leak.
  **Done 2026-12-24**: added once.
- [x] **PLAY-17** P2 S, reported. Auto frame rate is reset when a screen opens over the player and not applied again after.
  **Written 2026-12-24**: with PLAY-3.
- [x] **PLAY-18** P2 S, reported. `MainActivity.onDestroy` keeps the player's place: other devices see it watching.
  **Written 2026-12-24**: the place is freed.
- [x] **PLAY-19** P2 S, to test. Background audio holds no wake or Wi-Fi lock: silence after a cut with the screen off.
  **Written 2026-12-24**: both locks, only while sound plays in the background.
- [x] **PLAY-20** P2 S, to test. A film whose stream is cut short is marked watched and the next episode starts.
  **Partly written 2026-12-24**: a film cut short is resumed; ExoPlayer may hide the cut by giving the full length at the end.
  **Written 2026-12-24**: the first length known is kept, bytes received compared on ExoPlayer; reopened where it was cut, once.
- [x] **PLAY-21** P2 S, to test. `ConnGate`: a live retry may overlap a hung connection; a double close may leave the count at -1.
  **Written 2026-12-24**: the count never goes below 0; a connection given up while opening is closed.
- [x] **PLAY-22** P3 S/M, reported. No audio focus nor media session on TV; screen kept on with nothing playing (phones); engine
  retries undo a pause; raw English engine errors; "Still watching?" not asked in the background; up to nine players
  released on the UI thread.
  **Partly written 2026-12-24**: left: audio focus and media session on TV, "Still watching?" in the background, raw English errors.
  **Written 2026-12-24**: session and focus on TV, "Still watching?" outside the app, errors in the user's language.
- [x] **PLAY-26** P1 S, to test. Live TS announced with a made-up length may loop without a picture (Tiviate 0.9.4).
  **Written 2026-12-24**: the length is ignored for live TS. To try on a device.
- [x] **PLAY-27** P1 S, to test. HLS whose `CODECS` names only the video may play silent (Tiviate 0.8.8). Fix: a second try that
  ignores the playlist's codecs.
  **Written 2026-12-24**: such a list is read again to find its sound. To try on a device.
- [x] **PLAY-28** P2 M, to test. Frozen picture with the sound going on, or loading with a full buffer: not seen by `StallWatch`, never
  moves to mpv (Tiviate 0.9.6, 0.9.12).
  **Partly written 2026-12-24**: done for ExoPlayer; mpv has no detection of a frozen picture.
  **Written 2026-12-24**: mpv's dropped frames against the stream's rate; a stream that states no rate cannot be judged.
- [x] **PLAY-29** P2 S, to test. Broken FLV streams stay on ExoPlayer; mpv is not tried.
  **Written 2026-12-24**: a crash of the reader counts as a format problem: mpv is tried.
- [x] **PLAY-30** P2 S, checked. No byte cap on the video buffer, for each multiview tile too: out of memory on small boxes.
  **Partly written 2026-12-24**: a third of the memory at most as a target; a hard cap for the tiles only.
  **Written 2026-12-24**: nothing more loaded past half the heap, one second always kept.
- [x] **PLAY-31** P2 S/M, reported. Cookies set by a stream's server are not sent with its segments; `user:pass@host` addresses send
  no Authorization.
  **Written 2026-12-24**: for ExoPlayer: cookies per stream, Basic login from the address.
- [x] **PLAY-32** P2 S, checked. Catch-up `append` addresses are glued on with no care for `?` and `&`.
  **Written 2026-12-24**: joined properly.
- [x] **PLAY-33** P2 S, to test. ExoPlayer settings: frame rate hints (double Teluma's own), wake mode, surface timeout, live speed.
  **Partly written 2026-12-24**: one frame rate hint only; surface timeout and live speed need a device.
  **Written 2026-12-24**: surface timeout 3 s and a restart; live speed 1.0, explained.
- [x] **PLAY-34** P3 S, to test. System bars may stay over a film on phones; a live stream listing its tracks again loses the choice made.
  **Written 2026-12-24**: full screen applied again on focus; the choice of tracks too.
- [x] **LINK-1** P3 S, reported. A lost place is said free before its connection is closed; take over is offered on a device that only
  records; an overlap place is taken for streams that open no provider connection; long waits run on the UI's 3-thread
  pool; a limit changed by an update is not announced at once.
  **Written 2026-12-24**: a place is free once its connection is closed; take over only where a stream can be let go.
- [x] **LINK-2** P3 S, to test. The local network listener is not restarted when it stops on an error.
  **Written 2026-12-24**: started again 3 s after an error.
- [x] **LINK-3** P1 S, checked. The first priority list needs no Admin right (`feature/link/LinkPriority.kt:53`): a guest, or a device still
  waiting for approval, can put itself first and then stop the others' streams.
  **Written 2026-12-24**: with no list before, everyone moved needs Admin; the list replaced is kept (`link_prio_base`).
- [x] **LINK-4** P1 S, checked in the code, to test on a device. After standby, a stream is granted on what was known before it: the
  limit is exceeded until the next status (15 s). Fix: ask the group again on waking before granting.
  **Written 2026-12-24**: a gap of 10 s counts as standby: the group is asked again before anything is granted.
- [x] **LINK-5** P2 M, reported. On the local network, a recorded message sent again by an unknown device is taken as fresh (stops a stream,
  frees a place). Fix: freshness proven by the answer to a number, whatever the way.
  **Written 2026-12-24**: the way a message came by proves nothing; the answer to a number does.
- [x] **LINK-6** P2 S/M, reported. The Remote right contains all the others: its keys can answer the approval panels and open the
  link's settings. Fix: ignore remote keys there.
  **Written 2026-12-24**: while a panel of rights is open, a phone's remote only goes back or changes the volume.
- [x] **LINK-7** P2 M, reported. Places announced with a wrong signature can stop a real stream; they should only count, never evict.
  **Written 2026-12-24**: unproven places count against new streams, never stop one.
- [x] **LINK-8** P2 M, reported. iroh: any endpoint can connect; no cap on peers, 1 MiB frames opened on the UI thread, unbounded queue.
  **Written 2026-12-24**: bounded links, frames, queue and peers; opened off the UI thread.
- [x] **LINK-9** P2 S, reported. Local network: every announce wakes the UI thread and its lists are never pruned; old-style join
  requests pile up dialogs.
  **Written 2026-12-24**: lists bounded, repeated announces ignored.
- [x] **LINK-10** P2 M, to test. While an external player is in front, the place is lost once Android freezes Teluma.
  **Written 2026-12-24**: a foreground service holds the place (`LinkHoldService`).
- [x] **LINK-11** P2 S, to test. A Nostr relay that refuses only the kept status is taken as down: the stream can be cut for nothing.
  **Written 2026-12-24**: such a relay stays in use.
- [x] **LINK-12** P2 S, to test. A device whose old address went to another one can be declared gone while it plays.
  **Written 2026-12-24**: only if it was last heard at that address.
- [x] **LINK-13** P3 S/M, reported. Smaller ones: a Rust panic closes the app; leaving then joining again at once starts the links twice; an HLS relay's
  cache is never pruned; Watch here does not ask for the Relay right; iroh restarted on the UI thread.
  **Written 2026-12-24**: as listed.
- [x] **UI-1** P2 M, reported. Search: programmes and films of the primary playlist only, films of hidden categories shown,
  TV and touch match differently.
  **Written 2026-12-24**: every playlist on, one matching for TV and touch (`ui/SearchQuery.kt`).
- [x] **UI-2** P2 S, checked. `ui/SearchScreen.kt:165`: a listener never removed keeps every search screen in memory.
  **Done 2026-12-24**: the listener leaves with the screen.
- [x] **UI-3** P2 S, reported. Logos and posters are downloaded with no size limit.
  **Written 2026-12-24**: 20 MB at most.
- [x] **UI-4** P2 M, reported. TalkBack: the guide, menus, settings and poster walls say nothing.
  **Written 2026-12-24**: the shared helper carries states, adjustable ranges, custom actions and announcements; player, seek bars, history, sport, search, guide header, PIN and time wheels, multiview, remote and panels covered. To check with TalkBack on both devices. Left: no "paused" said for a multiview tile.
- [x] **UI-5** P2 S, to test. Moving or copying a big group writes one preference per channel on the UI thread.
  **Written 2026-12-24**: one write.
- [x] **UI-6** P2 M, reported. The app killed while a system picker is open loses the choice.
  **Written 2026-12-24**: what the picker was for survives.
- [x] **UI-7** P2 M, to test. "All movies" builds a card per title: heavy with 50 000 films.
  **Written 2026-12-24**: cards made when first shown (`LazyCards`).
- [x] **UI-8** P2 S, reported. Phones show TV-only settings that do nothing there; ExoPlayer-only settings are not marked.
  **Written 2026-12-24**: hidden on touch.
- [x] **UI-9** P2 S, reported. A reminder that wakes the device opens the app without the reminder.
  **Written 2026-12-24**: the reminder shows once the app is in front.
- [x] **UI-10** P2 L, asked by the owner, checked. Arabic and Hebrew ship, but `supportsRtl` is false: left-to-right layout.
  To do whole: the layouts, the drawn views, the keys left / right and the gestures, for the languages that need it.
  **Written 2026-12-24**: Arabic and Hebrew mirrored whole (`util/Rtl.kt`: drawn views flipped by the GPU, words and pictures upright, keys swapped in one place); video, transport, clock and remote never. To see on both devices.
- [x] **UI-11** P3 S, reported. Smaller ones: storage permission on Android 8-10 needs a second press; shared icon tint;
  fast-forward past the end of the guide; file picker reads folders on the UI thread; an update stops a recording unasked.
  **Written 2026-12-24**: as listed; an update asks first while recording.

- [x] **UI-12** P1 S/M, checked. Wizard: going back during a slow load and trying again shows "Error" for a correct playlist:
  the answer of the abandoned update is taken for the new one's (`ui/WizardScreen.kt:641`).
  **Written 2026-12-24**: each download has a number: the answer of one given up is ignored.
- [x] **UI-13** P2 M, checked. Wizard: the playlist is stored before it is accepted: an app killed meanwhile leaves a ghost playlist.
  **Written 2026-12-24**: marked until accepted, removed at the next start otherwise.
- [x] **UI-14** P2 S, checked. Wizard: the real cause of a failure (wrong password, expired account) is hidden behind a general message.
  **Written 2026-12-24**: the real cause shows.
- [x] **UI-15** P2 S, checked. `ui/MobileSearchScreen.kt:92`: the guide cache, made for the UI thread, is used from another one:
  can corrupt it or crash.
  **Written 2026-12-24**: the search never touches the guide cache of the UI thread.
- [x] **UI-16** P2 S/M, checked. Phone or tablet layout is chosen at start only: folding, split screen or a resized window keep the
  wrong one.
  **Written 2026-12-24**: chosen again on a fold or a resize.
- [x] **UI-17** P2 S, to test on Android 8-10. The keyboard covers the lower fields and the button of forms.
  **Written 2026-12-24**: the window resizes below API 30.
- [x] **UI-18** P2 M, reported. Two playlists with a channel of the same name: tapping one can open, lock or favourite the other.
  **Written 2026-12-24**: by playlist and key everywhere.
- [x] **UI-19** P2 S, checked. Hiding or sorting the groups of a secondary playlist is not applied until the app restarts.
  **Written 2026-12-24**: for every active playlist.
- [x] **UI-20** P3 S, reported. Each colour or text size change runs the start-up update again; "Update all" says done even when it failed.
  **Written 2026-12-24**: failures named by playlist; a change of look updates nothing.
- [x] **UI-21** P3 M, reported. The system's font size is ignored on phones; some touch targets are under 48 dp.
  **Written 2026-12-24**: system size followed (0.8 to 1.3), read at start.
- [x] **UI-22** P3 S, reported. Smaller ones: a few texts not translated, passwords shown in settings rows, Back during the wizard's last step,
  a card shown on a closed activity (`feature/PrivateDns.kt`), history deleted with no confirmation on touch.
  **Written 2026-12-24**: as listed.

### Tests and docs

- [x] **TEST-1** P2 M, checked by the count of skipped tests. The SSH and SMB protocol tests never run in CI. Fix: scripted
  servers in the tests, with wrong signatures and host keys.
  **Written 2026-12-24**: scripted SSH and SMB servers in the JVM tests.
- [x] **DOC-1** P3 S, reported. docs/mobile.md (double tap 10 s, a file that does not exist) and docs/reference.md (TODO markers).
  **Written 2026-12-24**: corrected.

## Improvements

- [x] **IMP-1** M. `Repo.load` reads and rebuilds everything for a hidden group or a sort change: keep the rows in memory.
  **Written 2026-12-24**: rows kept in memory (soft references) until channels or programmes change.
- [x] **IMP-2** S/M. Xtream guides never use conditional download: the whole XMLTV and up to 150 requests at each update.
  **Written 2026-12-24**: except when the panel's own guide filled channels.
- [x] **IMP-3** S/M. `onDowngrade`, and a migration test from every old schema.
  **Written 2026-12-24**: `data/Schema.kt`, SchemaTest from every old version.
- [x] **IMP-4** M. Full-text index for programme search, index on `vod(pl, sid)`.
  **Written 2026-12-24**: covering index `prog_guide`, measured on 1,000,000 programmes: search twice as fast, four times fewer pages, imports as fast. FTS4 rejected (start of words only), a table of titles too (imports three times longer).
- [x] **IMP-5** M. Background update: ask Android to run it again when it is cut, and resume.
  **Written 2026-12-24**: a background update cut by the system is planned again and goes on where it was.
- [x] **IMP-6** S. A tested allow-list of what a backup holds, shared with Android's extraction rules (with SEC-1, SEC-2).
  **Written 2026-12-24**: `Backup.deviceBound`, BackupTest; Android's own backup is off.
- [x] **IMP-7** M. Tests of the recorder's loops against a local server.
  **Partly written 2026-12-24**: RecordStreamTest, against a local server; cutting a blocked read is not tested.
  **Written 2026-12-24**: a blocked read and a wait can be cut, tested.
- [-] **IMP-8** M. A signature on the release's SHA256SUMS.
  **Dropped 2026-12-24**: each APK is signed and the updater checks it is signed as the app installed: a signature on the sums adds nothing.

- [x] **IMP-9** M. One reference `(playlist, key)` for everything stored: DATA-3, 15, 17, 21, PLAY-5 and REC-1 have this one cause.
  **Written 2026-12-24**: with DATA-3, 15, 17, 21 and PLAY-5.
- [x] **IMP-10** M. One gate for every way a stream starts (PIN, connection, redirect), automatic starts told apart: SEC-7, PLAY-4.
  **Written 2026-12-24**: with SEC-7 and PLAY-4.
- [x] **IMP-11** M. Speed, audio offset and decoders applied where a stream starts, not by each screen: PLAY-1, 5, 8.
  **Written 2026-12-24**: with PLAY-1, 5 and 8.
- [x] **IMP-12** M. Device secrets in a file of their own, encrypted by the Android Keystore, outside every backup.
  **Written 2026-12-24**: `Secrets.kt`: Keystore, moved once; the group survives a Keystore failure.
- [x] **IMP-13** L. Parity: online subtitles, intro marking and multiview on touch; playback speed on TV.
  **Written 2026-12-24**: online subtitles, intro marks and multiview on touch; speed on TV.

- [x] **IMP-14** M. Watch the channel being recorded from its file, instead of "limit reached" on a one-connection account.
  **Written 2026-12-24**: a channel being recorded here plays from its file (`RecordWatch.kt`), no place taken; TS and HLS.
- [x] **IMP-15** M. The player's error and retry logic apart from the engines, tested with a fake engine and clock.
  **Written 2026-12-24**: `player/Recovery.kt`, tested with a fake engine and clock.
- [x] **IMP-16** M. `Screen.onStop` / `onStart`, so every screen with engines follows the activity: PLAY-2.
  **Written 2026-12-24**: with PLAY-2.

- [x] **IMP-17** M. Playback owned by the process, with an activity attached or not: PLAY-18, PLAY-23.
  **Written 2026-12-24**: not a player owned by the process: the service already keeps it alive, and an activity made again takes the item over with a short reload.
- [x] **IMP-18** S. Long-lived threads (recording, relay, link) catch and log what escapes, instead of closing the app.
  **Partly written 2026-12-24**: the recorder's thread.
  **Written 2026-12-24**: recorder, relay and link threads; Rust unwinds instead of closing the app.
- [x] **IMP-19** S/M. Stop the link's sockets and multicast locks when nothing needs them (battery of phones).
  **Written 2026-12-24**: a phone with nothing to do closes its ways after 60 s.

- [x] **IMP-20** M/L. Rewind live TV from a window on disk, on top of the relay's single connection.
  **Written 2026-12-24**: setting off by default, 1 to 8 GB, fed by the relay's one connection; MPEG-TS only, not HLS.
- [x] **IMP-21** M. An event log and a report the user can send: what made Tiviate's bugs findable.
  **Written 2026-12-24**: `Journal.kt`, `LogMask.kt`: Settings > About > Report a problem.
- [x] **IMP-22** M. Record a series: its coming airings by title.
  **Written 2026-12-24**: `SeriesRules.kt`: coming airings planned after each update, no duplicates, listed and removable.
- [x] **IMP-23** S/M. Louder sound and night mode (Android's own effects); screen off with the sound on; the same channel's other
  sources picked by hand; save a recording to Downloads.
  **Written 2026-12-24**: louder sound, night mode (ExoPlayer, Android 9+), screen off, other sources, save to Downloads.

- [x] **IMP-24** L. The link's decisions (claims, places, fence) apart from the singleton, tested with several simulated devices:
  standby, cuts, replays, crossed claims.
  **Written 2026-12-24**: `LinkCore.kt` without Android, simulated devices; found a take-over refused from a 1.2 device, fixed.
- [x] **IMP-25** S. Orders (take over and its answer) sent by every way at once, as statuses are.
  **Written 2026-12-24**: both go by every way.

- [-] **IMP-26** M. Skip the guide's unwanted programmes before the XML parser (up to 5 times faster when few channels are wanted).
  **Dropped 2026-12-24**: a parser before the parser: too much risk for what it brings.
- [x] **IMP-28** M, asked by the owner. Better haptic feedback on phones and tablets: one place for it, a different feel for a press, a
  switch, a step of a slider, a long press, an edge and a refusal.
  **Written 2026-12-24, to feel on a phone**: `ui/Haptics.kt`; long presses no longer vibrate twice.
- [x] **IMP-27** S/M. Sport: a row of the provider's event channels with no guide; `EPISODE` only when the title has a digit; tests of the scores.
  **Written 2026-12-24**: `EventChannels.kt`: games read in channel names, a row on TV and touch; score reader tested against a local server.

## Licence

- [-] **LIC-1** To decide by the owner. An auditor finds that the sport code (`SportDetect`, `GameMatch`, `Leagues`, `Espn`, `Sports`) shares
  expressions, structure and comments with Tiviate's, which is GPL-3.0, while Teluma is MIT. Git does not say which came first.
  **Closed 2026-12-24**: the owner states that this code does not come from Tiviate. Nothing to change.

## Dependencies

- [x] **DEP-1** Updated on 2026-12-24: Media3 1.11.2, Android Gradle Plugin 9.5.3, Gradle 9.9.4, Rust 1.100.1, iroh 1.7.0,
  jni 0.22.5, tokio 1.55.0, tracing 0.1.45, tracing-subscriber 0.3.24, the rest of Cargo.lock, and in CI rustup 1.29.4 and
  the SDK command-line tools. Checked: 545 unit tests (19 skipped, as before), 6 Rust tests, lint with no issue, release
  APKs built and free of the bridge. libmpv 1.1.0 and JUnit 4.13.2 are the latest. Not run on a device yet.
- [x] **DEP-2** S. CI actions `checkout` v4 and `cache` v4. Now v7 and v6, on Node 24: a whole run passed on the Forgejo runner (run 78).

## Asked by the owner, 2026-12-24: sport and the TV guide

Compared with recent open projects (IMD-TV, OwnTV, VesperTV, IPTVnator, Teamarr, DVarr, OpenTV): ideas only, no code or text
copied (most are GPL or AGPL). What ESPN's feed serves was checked on real games of 20 September to 20 December 2026.

- [x] **SPORT-10** P1 L. A page for each game: score, scorers and cards, line-ups, statistics, venue, table, and every channel that shows it.
  **Written 2026-12-24** (SportPagesTest, on ESPN answers kept as test files).
- [x] **SPORT-11** P1 M. League tables (football, rugby, NBA, NHL, NFL, MLB, F1 drivers and teams).
  **Written 2026-12-24** (SportPagesTest, on ESPN answers kept as test files).
- [x] **SPORT-12** P1 M. More competitions with scores: women's Première Ligue, Nations League, friendlies, qualifiers, Champions Cup,
  Challenge Cup, second divisions, national cups, Belgium, Turkey, Saudi Arabia, Scotland, Greece, Brazil, Argentina, CAF...
  **Written 2026-12-24** (SportPagesTest, on ESPN answers kept as test files).
- [x] **SPORT-13** P2 M. Team badges on the cards and pages, in place of names alone.
  **Written 2026-12-24** (SportPagesTest, on ESPN answers kept as test files).
- [x] **SPORT-14** P2 S. Spoiler-free mode: scores and results hidden until asked for.
  **Written 2026-12-24** (SportPagesTest, on ESPN answers kept as test files).
- [x] **SPORT-15** P2 M. Followed teams: a page (next games, results, place in the table), a reminder before the game, goal alerts while watching something else.
  **Written 2026-12-24** (SportPagesTest, on ESPN answers kept as test files).
- [x] **SPORT-16** P2 M. Finding the channel: why it was chosen (guide, channel name, likely broadcaster), a choice remembered for a competition,
  and no match between teams that cannot meet.
  **Written 2026-12-24** (SportPagesTest, on ESPN answers kept as test files).
- [x] **SPORT-17** P2 S. Days: the coming week and yesterday, live games always first.
  **Written 2026-12-24** (SportPagesTest, on ESPN answers kept as test files).
- [x] **GUIDE-1** P2 M. TV guide: a little more that is useful at a glance, without crowding it (time left, what comes next, category, episode, live
  score on a game, marks for catch-up, reminder and recording, picture quality).

  **Written 2026-12-24**: beside the times: the score of a game on, the sport, the quality the channel announces, the length of a programme not on now; the score in the cells of the grid; two next programmes when there is room. Nothing asked from ESPN with scores off or spoiler-free on.

## Tests on devices, 2026-12-24

Debug build on a TV box (Android 14, 32 bits, updated over a version 11 database: playlists, channels and guide kept)
and a tablet (Android 17), against a mock provider of one connection. Unit tests: 770, none failed, 19 skipped (real servers).

Tried and working: zapping, engine changes, archive, a cut stream, recording, multiview and restart (one connection at most in
every step on both); watching the channel being recorded, on ExoPlayer and mpv; rewind of a live channel (TV); sound
after Home (tablet); PIN on a locked channel (TV); sport: scores, days, a game's page, the list of tables; Arabic on both;
linked devices by the local network and the Internet: account full, taking over, standby and waking.

Not tried on a device: TalkBack, how the haptics feel, watching through the other device's relay, spoiler-free mode, goal
alerts, event channels, series rules, films and series (the mock has none), SMB and SFTP on real servers, Android 8 to 13.

- [x] **TEST-2** P0. Android's patterns read `[:` as the start of a class: `LogMask` stopped the app at every start, and four other
  patterns held the same. Unit tests run on the computer's own patterns and cannot see it. Fixed; JournalTest refuses any `[:`.
- [x] **DATA-34** P1. A setting stored with another type (a damaged backup) stopped the app at every start. Fixed: `SafePrefs`
  reads it as the default (SafePrefsTest; seen on both devices).
- [x] **SPORT-18** P2. A game's page on TV: score cut ("102 – 1…"), and the two sides in the other order below for American sports. Fixed.
- [x] **UI-23** P3. Touch player: the error was drawn under the play button; the notes of a menu were cut after 6 lines (what
  is sent to ESPN could not be read whole); a recording's size was split in two in Arabic. Fixed.
- [x] **PLAY-35** P2, not a defect of the app. Three requests refused by the mock provider while zapping: the tablet still held a
  stream of the same mock account. Zapping with the TV alone: none refused in five runs; with the tablet's connection
  open: seven, all beside that connection.
- [~] **LINK-14** P3. A playlist given as a plain M3U file, without the login in its address, is not known as the same account as
  the Xtream one of another device: the provider's refusal is then the only limit.
  **Written 2026-12-28**: the account is found in the stream addresses of the list (`StreamLogin`), and its panel asked for the limit. `ServersTest`. Not tried with two devices.

## Asked by the owner, 2026-12-24: zapping and the phone's remote

- [x] **ZAP-1** The next channel waited 180 to 250 ms for the old connection, blocked in a read until the 300 ms grace ended. A
  live connection is now cut after 20 ms, and a reader with bytes stops by itself; still closed before the next one opens.
  First picture on the TV (ExoPlayer, mock provider): 170 to 225 ms, 186 to 448 before.
- [x] **ZAP-2** A channel starts with 0.5 s loaded instead of the preload of the settings (`QuickStart`, on by default); a provider that
  stalls within 20 s gets the whole preload back.
- [x] **ZAP-3** Presses in a row opened every channel passed: the panel follows them, only the one where they stop is opened.
- [x] **ZAP-4** Digits: the channel opens at once when no other number starts like that, after 1.8 s otherwise (2.5 before).
- [x] **REM-1** Remote: what the TV plays (logo, programme, progress, next), favourite and last channels, a surface to slide on, keys
  sent as the finger lands and repeated while held, the phone's volume keys. CH+ / CH- change the channel without OK.

## Ideas for films and series, 2026-12-24

What other players have, or would be a real plus, and Teluma lacks. Nothing started.

- [x] **VOD-1** Download films and episodes to watch offline (seen in IPTV One, AnyTV, KIPTV).
  **Written 2026-12-28**: `Downloads`, `DownloadStream`: resumed after a cut, one at a time per account, giving its place to any other stream. `DownloadStreamTest`, `LinkSimTest`.
  **Seen on the TV box 2026-12-28**: a download cut by a forced stop and by a wait goes on where it was (same MD5 as the original), and plays with the server unreachable.
- [~] **VOD-2** Richer pages: similar titles, sagas, an actor's page (similar titles seen in Nuvio).
  **Written 2026-12-28**: the saga of a film and the other titles of its cast, of what the viewer's lists have (`Credits`). Needs the viewer's TMDB key.
- [x] **VOD-3** Filters by genre, year and rating, and sorting by date added (own idea).
  **Written 2026-12-28**: `VodFilter`, on the walls of Movies and Series.
  **Seen on the TV box 2026-12-28**: rating 8+ leaves the right four films, the icon is coloured, "Clear the filters" works. Years and genres: see LIST-4 and LIST-5.
- [x] **VOD-4** The versions of a film (4K, HD, dubbed, subtitled) grouped in one page (own idea).
  **Written 2026-12-28**: one card, the version chosen on the page (`Versions`, `FilmName`); can be turned off.
  **Seen on the TV box 2026-12-28**: one card for 4K and FHD, the "Version" button and its panel, the choice remembered.
- [~] **VOD-5** Trakt sync: watched, resume, watchlist (seen in Snappier, PlayOnTV, Nuvio).
  **Written 2026-12-28**: one way: what is watched, marked seen and put in My list is sent (`Trakt`), with the viewer's own application keys. Never run against the real service; what is watched elsewhere is not read back.
  The import never ran against the real service: it needs the keys of an account.
- [x] **VOD-6** Profiles, each with its history and list (seen in Snappier, VixioTV, AnyTV).
  **Done 2026-12-28**: `Profiles`: history, resume points, favourites and My list of each; asked at start if wanted, with the PIN if wanted. Added, used, left and
  asked at start on the TV box. Playlists, recordings and settings are shared; Trakt follows the first profile only.
- [~] **VOD-7** Subtitle delay (the sound has one already) (own idea).
  **Written 2026-12-28**: subtitle menu, both engines. Not tried on a device.
- [x] **VOD-8** Thumbnails while seeking in a film (own idea).
  **Written 2026-12-27** for Jellyfin 10.9 and later (its "trickplay" pictures); other sources give none. Seen on the TV box.

## Jellyfin, 2026-12-27

Checked against a real server (12.4, `tools/jellyfin_test_server.sh`) by `JellyfinTest.live`;
the screens (quick connect, rows, series, preview pictures, seen marks) on the TV box.

- [x] **JF-1** P1. Servers of 12 refuse the "api_key" parameter: the token is now named "ApiKey"; an external subtitle no longer gets it twice.
- [x] **JF-2** "Continue watching" (with the next episode of the series followed) and "Recently added" of the server, asked again at most
  every minute and after each film; what was begun or finished elsewhere moves here too, episodes included.
- [x] **JF-3** Genres as categories (a setting of the account); libraries of mixed content.
- [x] **JF-4** A film neither engine plays is asked converted by the server, from where it was.
- [x] **JF-5** A resume point or a "seen" the server missed (out of reach) is told later, unless it was played elsewhere since.
- [x] **JF-8** Intro Skipper: checked with the plugin itself (12.0.8), for an ordinary user too. Skipping an ending no longer jumps over the
  scene after it; a setting skips the endings by themselves.
- [~] **JF-6** The versions of a film, the collections, and the live TV of the server.
  **Written 2026-12-28**: versions, collections as categories, live TV with its guide.
- [~] **JF-7** "Not seen" set on another device does not take the mark off here (the server then gives no date to compare).
  **Written 2026-12-28**: the "seen" the server gave is remembered (`progress.said`) and taken off when the server takes it off. Not tried on a real server.

## Following the reference's 6.0 interface, 2026-12-26

- [x] **UI6-1** Settings and option panels, the guide's menu, the main menu, the player's menus and the dialogs drawn as floating
  cards with grouped rows (measures in `docs/reference.md`). Checked on the TV box, Arabic and the largest text included; the
  touch layout only seen forced on the box (settings page), not on a phone or a tablet.
- [x] **UI6-2** The groups push the guide aside instead of covering it.
- [x] **UI6-3** French: `L\'EPG` shown with its backslash in the last update status.
- [x] **UI6-4** Appearance > screen margins, 0 to 10 % (TVs that cut the edges off): the screens and panels are drawn smaller, the
  full-screen picture is not. Checked at 5 % on the box, the guide's preview in its hole and the long-OK menu.
- [x] **UI6-5** Left / Right held in the guide: programme after programme, then after 1.2 s a day every half second (`EpgGrid.holdDay`).
- [x] **UI6-6** Automatic backup.
  **Done 2026-12-28**: `AutoBackup`, every 1 to 7 days to a folder or a network storage; a file written on the TV box.

### Films, series and sections, 2026-12-27

Second look at the reference 6.0 on the box, and what looked wrong in Teluma next to it.

- [x] **UI6-7** Pages of a title: what plays keeps its label, the other buttons are round and named under them; seasons as chips over
  the episodes of one season, the name, length, place and story of the focused episode; the page opens on the episode to go on with.
- [x] **UI6-8** "Similar titles" under films and series (part of VOD-2): the same categories of the same playlist, the best rated first
  (`feature/Similar.kt`, SimilarTest); at most 600 titles read around this one, never the whole category.
- [x] **UI6-9** Posters: the rating covered the title at the bottom left, now a dark chip at the top right; no year at the end of the
  names, which cut them; films seen have a tick and those begun their progress, episodes too.
- [x] **UI6-10** Categories of films and series with their number of titles; search and sorting on one bar.
- [x] **UI6-11** Recordings and My list: their title and buttons were cut at the right edge while the categories showed; rows on cards,
  a "TV" tile for a channel without logo; empty sections have a large icon.
- [x] **UI6-12** Sport: the name of the sport was written over the channel's logo; Right pressed before the cards were loaded left the
  focus on the wheel.
- [x] **UI6-13** Search: rounded field in the colours of the other screens.
- [x] **UI6-14** "Mark as seen" on the page of a film or a series, as the reference 6.0 has.
  **Written 2026-12-27**: films, episodes and whole seasons, both ways (`feature/Seen.kt`, SeenTest); a Jellyfin server is told. Seen on the TV box, the server's answer too.

### Player on TV, 2026-12-27

- [x] **UI6-15** Panels of a channel: darker under the text (unreadable on a bright picture), the knob of the seek bar only with the
  focus, and the moment aimed at in a bubble over it.
- [x] **UI6-16** Playback buttons on discs, a ring for those that cannot be used, play / pause larger, the right ones on one bar, LIVE
  lit at the live edge.
- [x] **UI6-17** Menu bar: up to 22 buttons in a row that scrolled, now those that fit, in the order of the settings, the others under
  "More" with their names; the focused one says what its value is about ("Off" of what?). No picture-in-picture where there is none.
- [x] **UI6-18** Episodes: the season under the controls (Down), the series and the number at the top; a film says when it ends; the
  last 20 s offer the next episode with a countdown when no source knows the credits, and no longer on the last episode.
- [x] **UI6-19** Channel list: one shade that fades into the picture instead of flat blocks, rounded rows, the time at the top right.
- [x] **UI6-20** A film whose server gives neither its length nor a part of it started again from 0 when sought in (ExoPlayer). Both
  engines now refuse (`Engine.canSeek`), the player says so and greys its buttons; "from the start" still works. mpv's length of such
  a stream, only what it has read, is left out. Checked on the box with both engines, and that an mp4 and a .ts with a length still seek.

### Touch interface, libraries and warnings, 2026-12-27

- [x] **UI6-21** Touch interface after Material 3 (colours of the system, bottom bar, rail, sheets, grouped rows, mini player): seen on a
  phone and a tablet (emulator). In the player, a film that cannot be sought in greys its two buttons and says why.
- [x] **UI6-22** Terms of use and privacy policy: one card per subject instead of one long text, buttons always in sight. TV and phone.
- [x] **DEP-2** mpv 0.42.0 and FFmpeg 9.1 (the AAR of libmpv-android's own CI, `app/libs/README.md`: no published version has them), Rust
  1.101.0. Everything else was at its latest stable version. mpv played and sought on the TV box.
- [x] **DEP-3** No compiler warning left. Calls replaced since Android 8 are in `util/Compat.kt`, with the present one wherever there is one;
  wireless debugging finds its port the Android 14 way (not tried on a device).
- [x] **DEP-4** Go back to a published libmpv-android once one holds mpv 0.42.
  **Written 2026-12-28**: `dev.jdtech.mpv:libmpv` 1.1.0 (mpv 0.42.0, FFmpeg 9.0.2 instead of 9.1); `app/libs` is gone.
  **Seen on the TV box 2026-12-28**: live plays in mpv with hardware decoding.
- [~] **CI-1** One workflow did everything on every push, and unpacked 2.9 GB of caches for it. Now `checks.yml`, `iroh.yml` and `release.yml`
  with a shared setup: no NDK or Rust unless the APKs carry iroh, caches packed with zstd, what is compiled kept from one commit to the
  next. To see on the runner, and why `compileReleaseJavaWithJavac` waits two minutes there (under a second here): the log of `checks.yml`
  ends with its slowest steps.

## What the reference 6.0.0 has and Teluma lacks, 2026-12-28

From the developer's notes of 5.3.3, 6.0 beta 2 and 6.0.0, and the strings of the 6.0.0 APK taken from the TV box, each looked up in
Teluma's code. Not tried on screen in the reference (box asleep, some of it paid): exact behaviour to look at when building.
Already listed elsewhere: automatic backup (**UI6-6**), Trakt (**VOD-5**), subtitle delay (**VOD-7**).

- [x] **REF-1** P2 M. Record a past programme from the catch-up (`PlayerList.kt` offers "Record" only when the programme is not past).
  **Done 2026-12-28**: `Recorder.recordPast` / `archive`, how much came read from the stream's clock (`TsClock`). Started, listed and stopped on the TV box; the end, a cut and a server without an end in `RecordStreamTest`.
- [~] **REF-2** P2 S/M. Recordings: sorting, deletion of several at once or of a whole title, automatic deletion of the old ones.
  **Written 2026-12-28**: Settings > Other > Recording (grouping, automatic deletion, watched, failed) and "Delete all of this title" in the row's menu. Page seen on the TV box, deletions not run there.
- [~] **REF-3** P2 S. The reason of a failed recording kept in its list: today only a message when it fails (`Recorder.tell`).
  **Written 2026-12-28**: `recording.why` (schema 13), shown after the state in the three lists. No failure provoked on a device.
- [~] **REF-4** P2 S. Sleep timer: end of the programme, film, episode or recording (minutes only today).
  **Written 2026-12-28**: `SleepTimer`, both players; rule in `ReferenceSixTest`.
- [~] **REF-5** P2 S. Stop the playback when no key was pressed for a chosen time, asked a minute before ("Still watching?" covers episodes only).
  **Written 2026-12-28**: `IdleStop`; rule in `ReferenceSixTest`, the question not waited for on a device.
- [~] **REF-6** P2 S. Audio language and subtitle language as settings (the device's languages today).
  **Written 2026-12-28**: Settings > Playback, `TrackRules.wantedAudio` / `wantedText`, and subtitles when the sound is in another language. Not tried with a multi-language stream.
- [~] **REF-7** P2 S. Volume offset per channel, dB (the "louder sound" there is applies to every stream).
  **Written 2026-12-28**: sound menu, `vo_<channel>`; under 0 dB by the volume, over by the loudness effect. Not listened to.
- [x] **REF-8** P2 S. Statistics over the picture, and the bitrate in the info panel.
  **Done 2026-12-28**: `StatsView`, `RateMeter`, bitrate badge; statistics seen on the TV box.
- [~] **REF-9** P2 L. Teletext subtitles: neither engine decodes them here (`MpvEngine.kt:302`).
  **Written 2026-12-28**: a decoder of our own for ExoPlayer (`Teletext`), checked on real recordings of seven channels; mpv still has none. Not tried on a device.
- [x] **REF-10** P3 S. A subtitle file of the device loaded by hand (`Engine.addSubtitle` exists, OpenSubtitles uses it).
  **Written 2026-12-28**: subtitle menu > open a file. Not tried on a device.
  **Seen on the TV box 2026-12-28**: an .srt file of the device is shown over a film.
- [x] **REF-11** P2 M. Multiview: a screen in a corner, the sound kept on one screen, the last screens restored, "Add to Multiview" in the guide's menu.
  **Done 2026-12-28**: corner layout seen on the TV box; sound kept, last screens and "Add to multiview" written, not tried.
- [x] **REF-12** P2 S. At start: a choice of what opens, applied after 5 minutes away too; an unfinished film goes on; one fixed channel at start.
  **Done 2026-12-28**: `StartMode`; opening on Movies seen on the TV box. The 5 minutes away and the unfinished film not tried.
- [x] **REF-13** P2 S. PIN asked when the app starts.
  **Done 2026-12-28**: asked and accepted on the TV box.
- [~] **REF-14** P2 S. Incognito mode: nothing added to the history or the recent channels, for a time or for good.
  **Written 2026-12-28**: `Incognito`; rule in `ReferenceSixTest`.
- [~] **REF-15** P2 S. Hide the adult groups; hide the prefixes of group names (channel names only today).
  **Written 2026-12-28**: `Adult`, `NameClean.group`; both in `ReferenceSixTest`.
  **Seen on the TV box 2026-12-28**: the channels of an adult group are out of the guide.
- [~] **REF-16** P2 S. A logo chosen for one channel (a folder of logos only today).
  **Written 2026-12-28**: channel options > Channel logo (address or file). Not tried on a device.
- [~] **REF-17** P3 S. Guide: visible time span, in hours (`EpgGrid.spanMinutes` exists, used on phones only).
  **Written 2026-12-28**: Appearance > TV guide. Not tried on a device.
- [x] **REF-18** P3 M. Search: programmes split into On now, Catch-up and Upcoming.
  **Done 2026-12-28**: the programmes of a channel in that order with their section named (TV, seen on the box); under three headings on phones (not seen).
- [x] **REF-19** P3 S/M. Remote: unknown keys added by pressing them, actions for the number keys, Subtitles / Last channel / Bookmark keys; new
  actions: next / previous group, next / previous day, timeshift.
  **Done 2026-12-28**: `Keymap.added`; a key added on the TV box, the new actions not each tried.
- [x] **REF-20** P3 S. Films and series: hide the pictures of episodes not seen, mark the previous episodes or the whole series as seen, sort by date added.
  **Done 2026-12-28**: the menu of an episode seen and used on the TV box; "Last added" reads the provider's dates from the next update on.
- [~] **REF-21** P3 M. Google Drive for recordings and backups: needs a Google project and its keys; SMB and SFTP do much of it already.
  **Written 2026-12-28**: with the viewer's own Google project (`docs/google-drive.md`). `DriveTest` against a server of ours; never run against Google.
- [~] **REF-22** P3 S. Small ones: channels sorted by watch time, info panel when a new programme starts, clock at the top or bottom centre,
  folder of the timeshift buffer.
  **Written 2026-12-28**: `WatchTime`, `ip_new_prog`, clock positions, `TimeShift.place` (a USB disk or a card). Not tried on a device.

### Trailers and ideas of other players, 2026-12-28

- [x] **TRL-1** The trailer button did nothing when the provider names none. **Done 2026-12-28**: `Trailer`, the provider's trailer, else (or on a
  long press) a YouTube search of the title and year; SmartTube, TizenTube Cobalt, then YouTube, or the one chosen in Settings > Other > VOD. The
  search was seen in SmartTube beta and TizenTube Cobalt on the TV box, and from the page of a series.

Taken from the release notes of other players (none of them tried):

- [x] **IDEA-1** A failing channel goes on with another copy in its own playlist ([Tiviate](https://github.com/Amitk2108/tiviate),
  [VesperTV](https://github.com/NoXqc/VesperTV/releases)). **Written 2026-12-28**: `Playback.otherSource`, three copies at most. Not provoked on a device.
  **Seen on the TV box 2026-12-28**: a dead channel goes on with its other copy in 10 to 25 s.
- [x] **IDEA-2** The quality a channel really came in, in the guide ([Ultra TV](https://github.com/vantaflow/ultra-tv/releases/tag/v1.3.83)).
  **Done 2026-12-28**: `Measured`, seen on the TV box.
- [~] **IDEA-3** Sound descriptions left out of the subtitles ([Nuvio](https://github.com/NuvioMedia/NuvioTV/releases)). **Written 2026-12-28**: `SdhFilter`,
  rules in `ReferenceSixTest`.
- [~] **IDEA-4** Series shuffled ([IPTVnator](https://github.com/4gray/iptvnator/releases)). **Written 2026-12-28**: button seen on the TV box, not pressed.
- [~] **IDEA-5** Interface darker over an HDR picture ([OTT Navigator](https://t.me/s/ottnav), Nuvio). **Written 2026-12-28**: `MainActivity.dimOverHdr`,
  ExoPlayer only. Not seen with an HDR stream.
- [x] **IDEA-6** P2 M. Backup server addresses per playlist ([ARVIO](https://github.com/ProdigyV21/ARVIO/releases/tag/v2.5)): touches the connection count
  and the linked devices.
  **Done 2026-12-28**: `Servers`. On the TV box, the main address dead: the update moved to the backup in 5.6 s and the channel played from it.
- [x] **IDEA-7** P3 M. "Check channels": which ones answer ([StreamVault](https://github.com/Davidona/StreamVault-IPTV/releases/tag/v1.3.0)).
  **Done 2026-12-28**: `ChannelCheck`, in the options of a group: one stream at a time, in the account's place; the ones without an answer hidden in one go. Used on the TV box.
- [~] **IDEA-8** P2 M. Notification of new episodes, recording of the games of my teams (Tiviate).
  **Written 2026-12-28**: `EpisodeCheck` (Settings > Other > VOD) and `TeamGames` (Settings > Sport); rules in `LittleHelpsTest`.
- [x] **IDEA-9** P3 S. Catch-up without a guide, "Go back to..." ([OwnTV](https://github.com/ahXN00/OwnTV/releases/tag/v4.2.2)).
  **Done 2026-12-28**: `GoBack`, in the guide's menu and both players. Two hours back on the TV box, with a guide; without one, `LittleHelpsTest` only.
- [~] **IDEA-10** P3 S. Search in the settings (Tiviate); chapters of a film (Nuvio).
  **Written 2026-12-28**: the search in Settings was used on the TV box. Chapters (`Chapters`: both engines, or Jellyfin) not tried on a device.
  **Seen on the TV box 2026-12-28**: chapter marks, their list, a jump to exactly 1:00. The search in the settings was not tried there.
- [x] **IDEA-11** P3 L. Subtitles set in time with the sound by themselves (Nuvio).
  **Written 2026-12-28**: on demand, for an added file with ExoPlayer (`SubSync`): 75 s to 3 minutes of film. Right within 0.5 s in 21 tries of 30 on recordings, "not sure" in the 9 others.
  **Seen on the TV box 2026-12-28**: finds -3250 ms for a real shift of 3200 ms (ExoPlayer only).

### Small helps in the interface, 2026-12-28

Asked by the owner: anything small that surely makes life easier, on any screen.

- [x] **QOL-1** "Search in settings" at the top of the list, TV and touch. Written for **IDEA-10**, used on the TV box.
- [x] **QOL-2** The sleep timer closed the app without a word: a minute before, it says so and offers 30 minutes more.
  **Seen on the TV box 2026-12-28**: the warning shows a minute before the end.
- [~] **QOL-3** Touch search: the past searches show while the field is empty (a tap makes one again, a long press forgets it).
- [~] **QOL-4** A film begun says how many minutes are left, on its poster (TV) and under "Continue watching" (touch).

## Two real Xtream lists, 2026-12-28

`tools/test_real_lists.sh` downloads a list once (credentials, hosts and addresses scrubbed, kept outside the repository) and
runs `RealListTest` and `SportRealListTest` on the files. Two lists: 11,185 channels / 102,213 films / 31,278 series and
5,771 / 13,202 / 4,314. Every rule holds. The same files played back by a local server into a test build on the TV box.
Times on the box are those of a build that is not debuggable (`-Pteluma.fast`).

- [x] **LIST-1** Panels give one guide id to unrelated channels, or that of another number: a failing channel could go on with
  another one. **Done 2026-12-28**: `LiveFallback.sameId`: such an id counts only with the same name, and another number is another channel.
- [x] **LIST-2** A guide found by name could be that of another country's channel of the same name. **Done 2026-12-28**: `Xmltv.near`:
  only countries that share their channels.
- [x] **LIST-3** A 4K or "low" feed has no guide though its HD twin has. **Done 2026-12-28**: `Xmltv.twins`, and names compared without
  "(DOUBLE AUDIO)", "(Exclus)", "LOW", "BKP", "FHD+" (`NameClean.NOTES`). TF1 4K and M6 4K have theirs on the box. More than half of the
  channels still have none: the providers send no programme for them.
- [x] **LIST-4** Year filter: did not see "Title (FR) FHD 2021", and was offered where 3 % of the films have a year. **Done 2026-12-28**:
  `VodFilter.yearIn`, kept with the title by the update; offered from one title in five.
- [x] **LIST-5** Genres in ten languages in one list ("Drame", "Dramma", "دراما"). **Done 2026-12-28**: `VodFilter.genreKey` makes them one.
- [x] **LIST-6** Remakes of one name on one card when the list gives no year. **Done 2026-12-28**: the TMDB number most panels give is
  stored (`vod.tmdb`), tells them apart, and finds a title exactly for Trakt, sagas and actors.
- [x] **LIST-7** "USA | OTT", "SPAIN | OTT" all became "OTT" with clean group names. **Done 2026-12-28**: `NameClean.group`.
- [x] **LIST-8** 700 lines that are only titles ("#### SPORT ####") among the channels. **Done 2026-12-28**: Settings > Appearance > Groups >
  Hide title lines (off by default).
- [x] **LIST-9** Update of the big list: 44 s on the box, 25 of them holding the database. **Done 2026-12-28**: 31 s and 9 s
  (`Db.swapBig`, larger cache in `Db.roomy`, fields not used passed over in `Xtream.each`). Its guide (95 MB): 27 s.
- [ ] **LIST-10** P3. Sport: a team game without a sport's word ("Pistons x Bulls") is filed under "Other", and a few magazines with
  " - " on sports channels are taken for games.


## Review of all of the above by a second reader, 2026-12-28

Read before the commit. Thirteen points, checked again in the code; what was done:

- [x] **REV-1** P1. "Delete recordings after" counted from the broadcast: a programme taken from the archive days later went at the next start.
  **Fixed 2026-12-28**: `recording.made` (database step 14); one from before that is kept.
- [x] **REV-2** P2. A download could be replaced by the clip a panel sends at its limit, and said done. **Fixed 2026-12-28**: a file under half
  the known size never replaces what is there, and one under 64 kbit/s for the film's length is not taken (`Resume.least`).
- [x] **REV-3** P2. "Dracula 2000" was a version of "Dracula" on lists without years. **Fixed 2026-12-28**: a bare number at the end counts as the
  year only when another title of that name says it for sure (`Versions.sure`). Price: "Film 2010" and "Film" may be two cards.
- [x] **REV-4** P2. Automatic backups hold logins and API keys in clear, and nothing said so. **Fixed 2026-12-28**: a note on that page. The file
  itself is still not encrypted.
- [~] **REV-5** P3. Without the file of authorities (disk full), mpv played nothing over https. **Written 2026-12-28**: that stream plays unchecked,
  with a line in the journal; and authorities added by the user are known without mpv (`CaBundle.look`). Not provoked on a device.
- [x] **REV-6** P2. Profiles not in use lost favourites, resume points and history when a list changed its keys. **Fixed 2026-12-28**
  (`Db.parkedRows`). **Seen on the TV box**: another password, then renamed channels. The change between M3U and Xtream was not tried.
- [~] **REV-7** P3. A download asked for again while it was being paused could stay paused. **Written 2026-12-28**: `Downloads.add` waits for it.
- [x] **REV-8** P3. Any list of addresses like host/a/b/12 passed for an Xtream account. **Fixed 2026-12-28**: a guess counts once its panel
  accepted the login.
- [x] **REV-9** P3. Names full of open brackets were slow to read. **Fixed 2026-12-28**: `NameClean.NOTES` is bounded.
- [x] **REV-10** P3. "Young Adult" was hidden as an adult group. **Fixed 2026-12-28**. "New Adult" still is: it names adult groups too.
- [x] **REV-11** P3. libmpv was no longer checked. **Fixed 2026-12-28**: `gradle/verification-metadata.xml`; a new version needs its hashes there.
- [x] **REV-12** The debug bridge's provider has no permission: nothing to fix, it answers only adb, root and the app (`BridgeEntry.call`).
- [~] **REV-13** P3. "Still watching?": Back closed the app. **Written 2026-12-28**: Back means that somebody is there.


## Linked devices without Nostr and iroh, 2026-12-29

- [x] **SRV-1** P1. The address of an episode, or of a film of an M3U list, holds the login and password, and went as such (sealed) in the
  statuses and to the guests of a watch party. In 1.3.1 too. **Fixed 2026-12-29**: `ShareKey`.
- [x] **SRV-2** P1. After a long standby, a device that got a message before its timers ran could still announce its stream of before, and
  stop the one that had taken its place. **Fixed 2026-12-29**: `LinkCore.receive` wakes first (`LinkSimTest`).
- [x] **SRV-3** The server learns nothing: **checked 2026-12-29** on the real one, listening to a group's topics as someone who took it over
  would, while a video, playlists and remote keys went between a TV box and an emulator: 8 messages of 1156 bytes each, nothing readable. A
  device of another group gets nothing, and cannot send.
- [x] **SRV-4** Direct link: **seen 2026-12-29** between the TV box and an emulator behind its own NAT, on one home line: 2.2 s to start, a
  6 Mbit/s channel without a gap.
- [x] **SRV-5** From a mobile network: **seen 2026-12-29**, a tablet on 4G (a phone's hotspot) and the TV box at home: link in 2.3 s, picture in
  2.0 s, 7 Mbit/s without a gap, playlists and remote too. Other mobile networks may not allow it: no video then, by choice.
- [ ] **SRV-6** Devices on 1.3.1 are not heard away from home by this version (they speak Nostr): the group counts as not reachable until they
  are updated. On the same network they still work together.
- [x] **SRV-7** The provider's limit, counted on the devices themselves every 20 to 50 ms, **2026-12-29**: never two connections at a zap, when
  another device starts to watch, when its network goes and comes back, or at a take-over (3 s between the two streams). Two devices asking at
  the same moment, ten times: one place given each time. (The second that a test provider sees through `adb reverse` is adb's own delay.)
- [x] **SRV-8** P2. A device that changed network while it watched through a direct link gave up after 20 s ("Play here?"). **Fixed 2026-12-29**: it
  waits to be back on the server, then asks the same device again, never the provider (`Playback.onError`). Seen on 4G: 4 s after the network.
- [x] **SRV-9** P3. The panel of a new device stayed after an admin had decided from elsewhere. **Fixed 2026-12-29** (not provoked on a device).
- [x] **SRV-10** P2. With a server on the same network as the devices, its copy of a status could come before the one of the local network, dropped
  then as a double: after 70 s the device no longer counted as at home, and was watched through a direct link. **Fixed 2026-12-29**
  (`LinkCore.alsoHere`, only from the address the status itself says; `LinkSimTest.aServerFasterThanTheLocalNetworkHidesNobody`). Seen for 85 s.
