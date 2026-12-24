<img src="docs/icon.png" width="96" align="right" alt="Teluma icon">

# Teluma

**An IPTV player for Android TV, phones and tablets: live TV with a guide, replay, films and series.**

It reads your playlists and TV guides, plays them with the decoders of your device, and stays out of the
way. No account, no ads, no paid tier.

![The TV guide: a channel playing in the preview above the programme grid](docs/guide.png)

## What it does

| | |
|---|---|
| 📺 **Live TV** | A TV-guide grid with preview, groups, favourites, recents, search, reminders and several channels on one screen. Fast channel change: the old stream is cut at once, the next one starts with half a second loaded. |
| ⏪ **Replay** | Catch-up on the channels that have an archive, live TV rewound from the disk on the others, recordings to a folder or a network share (a channel being recorded can be watched from what is recorded). |
| 🎬 **Films and series** | Posters, details, resume where you stopped, next episode, subtitles. |
| 🔌 **Sources** | M3U / M3U8, Xtream Codes, Stalker portals, Jellyfin servers, and XMLTV guides (plain, gzip, xz, zstd, zip). |
| ▶️ **Player** | ExoPlayer by default, mpv when a stream needs it. HDR10, HLG, Dolby Vision, audio passthrough, frame-rate matching. |
| ⚽ **Sport** | The games found in the guide, by sport and by day, with the channels that show them; scores, a page per game, tables and goal alerts if you turn the online scores on. |
| 📱 **Phones and tablets** | A touch layout with haptic feedback, picture-in-picture, sound in the background. |
| 🔗 **Linked devices** | Your TVs, phones and tablets share the account's connection limit (never one stream too many), watch a channel or a film through the device that plays it, cast to a TV, share playlists, and hold watch parties with friends. |
| 🎮 **Phone as a remote** | What the TV plays with its programme, your favourite channels one tap away, arrows or a surface to slide on, keys that repeat while held, the phone's volume keys, a keyboard for the TV's search. |
| 🌍 **33 languages** | Right-to-left ones included. And a parental lock, backups, and updates from this repository's releases. |

![Films on a TV; live TV and the guide on a phone](docs/screens.png)

## Install

Download the APK from **[Releases](https://git.thoxy.xyz/thoxy/teluma/releases)** and open it.
Take `armv7` for a 32-bit TV box, `arm64` for a recent phone or box, `universal` if you are not sure.
Afterwards the app updates itself (Settings > About).

It runs on Android 8 and newer.

## Use

1. Open Teluma and add a playlist: an M3U address or file, an Xtream Codes or Stalker account, or a Jellyfin
   server.
2. Add a TV guide if the playlist does not name one (Settings > EPG).
3. On a TV: **OK** previews a channel, **OK** again goes full screen, **Left** opens the groups, then the menu.
   In the player, **OK** shows the info panel and a long **OK** the options.

## Build

Android Studio: open this folder and press Run. Or, with JDK 17 or newer and SDK 37:

```bash
./gradlew assembleRelease              # app/build/outputs/apk/release/, one APK per ABI
./gradlew testDebugUnitTest lintRelease
```

To release, raise `appVersion` in `app/build.gradle.kts`, commit, then push a tag:

```bash
git tag v2.3.0 && git push origin main v2.3.0
```

The Forgejo workflow (`.forgejo/workflows/build.yml`) builds and tests every push, and publishes a release
for a version tag. Releases are signed with a key kept outside the repository; `scripts/ci-secrets.sh` gives
it to the workflow. Keep a backup of that key: an APK signed with another one does not install over Teluma.

<details>
<summary>How the code is laid out</summary>

```
app/src/main/java/com/thoxy/teluma/
  data/     playlists and guides: M3U, Xtream, Stalker, Jellyfin, XMLTV, the SQLite database
  player/   the two engines (ExoPlayer, mpv), HDR, tracks, retries
  feature/  recordings, reminders, backups, updates, sport, background playback
  ui/       the screens, for a TV remote and for touch (plain Android views)
  util/     HTTP, image cache, SMB and SFTP clients, decompression
app/src/debug/  the debug bridge: drives and inspects a test build (docs/bridge.md), in no release
native/iroh/    linked devices over the Internet (Rust, docs/iroh.md)
i18n/       one JSON file per language
tools/      test servers (fake IPTV provider, Stalker, SMB, Jellyfin) and the translation tool
docs/       reference.md (the settings tree), mobile.md (the touch layout), link.md (linked devices), audit.md (what was
            found and fixed, what is left)
```

Only two libraries: Media3 ExoPlayer and libmpv, and iroh for linked devices. Everything else uses what Android ships.
</details>

<details>
<summary>Testing without a provider</summary>

`tools/make_media.sh` and `tools/mock_iptv.py` run a fake Xtream Codes server with M3U and XMLTV: 300 channels,
catch-up, films, series, a dead stream, missing logos.

`tools/smb_test_server.sh start` runs three Samba servers in podman for `SmbServerTest`; `SftpIntegrationTest`
runs against any OpenSSH server (the comments of both tests list the variables).
</details>

<details>
<summary>Translations</summary>

Every language is one file in `i18n/` (`en.json` is the reference), with the same sections and keys.
`tools/i18n.py` writes `res/values-*/strings.xml` from them: never edit those by hand.

```bash
# 1. add the string to its section of i18n/en.json, 2. translate it in each i18n/<lang>.json
python3 -I tools/i18n.py missing de     # what a language still lacks
python3 -I tools/i18n.py check          # same keys, placeholders, plural forms
python3 -I tools/i18n.py gen            # write the resources
```
</details>

## Credits

- Playback: [Media3 ExoPlayer](https://github.com/androidx/media) and [mpv](https://mpv.io) through
  [libmpv for Android](https://github.com/jarnedemeulemeester/libmpv-android).
- Brotli decoder and the Fira Sans font: their licences are in [`docs/licenses`](docs/licenses).
- Teluma plays the playlists you give it. It comes with no channel, film or guide.

## License

[MIT](LICENSE) © Thoxy
