<img src="docs/icon.png" width="96" align="right" alt="Teluma icon">

# Teluma

**An IPTV player for Android TV, phones and tablets: live TV with a guide, replay, films and series.**

It reads your playlists and TV guides, plays them with the decoders of your device, and stays out of the
way. No account, no ads, no paid tier.

[Download](https://git.thoxy.xyz/thoxy/teluma/releases) · [What it does](#what-it-does) · [Install](#install) ·
[First steps](#first-steps) · [Build](#build)

![The TV guide: the channel playing in the preview, above the programmes of every channel](docs/screens/guide.webp)

## A look around

| | |
|:---:|:---:|
| ![Programme and channel over the picture](docs/screens/player.webp) | ![Channels of the group with the day's programmes](docs/screens/channels.webp) |
| **What is on**, and what comes next | **The channel list** over the picture, with the day's programmes |
| ![A row of round buttons at the bottom of the picture](docs/screens/player-menu.webp) | ![A card of actions beside the guide](docs/screens/menu.webp) |
| **The player's menu**: tracks, sound delay, format, sleep timer | **The guide's menu**: record, replay, favourites |
| ![A wall of film posters](docs/screens/films.webp) | ![A series with its seasons and episodes](docs/screens/series.webp) |
| **Films**, with their rating and story | **Series**, season by season |

<p align="center"><img src="docs/screens/phone.webp" width="900" alt="On a phone: the channels, the guide, the films and a series"></p>
<p align="center"><b>On a phone</b>: channels, guide, films and series</p>

<sub>The channels, films and series in these pictures are made up, drawn by <code>tools/demo_provider.py</code>.</sub>

## What it does

### Watch

- 📺 **Live TV**: a guide with preview, groups, favourites, recents, search and reminders, and several channels on one
  screen. Changing channel is fast: the old stream is cut at once, the next one starts with half a second loaded.
- ⏪ **Replay**: catch-up on the channels that have an archive; on the others, live TV is rewound from the disk.
- ⏺️ **Recordings**: to a folder, a network share or your own [Google Drive](docs/google-drive.md). A channel being recorded can be watched from what is recorded. A programme already broadcast is recorded from the replay.
- 🎬 **Films and series**: posters, stories, similar titles, subtitles; resume where you stopped, and the next episode follows. Filters, the
  versions of a film on one card, and downloads to watch offline.
- 👥 **Profiles**: each with its history, favourites and list.
- ⚽ **Sport**: the games found in the guide, by sport and by day, with the channels that show them. Scores, tables and
  goal alerts if you turn the online scores on.

### Sources and playback

- 🔌 **Sources**: M3U / M3U8, Xtream Codes, Stalker portals, Jellyfin servers, and XMLTV guides (plain, gzip, xz,
  zstd, zip).
- ▶️ **Two engines**: ExoPlayer by default, mpv when a stream needs it. HDR10, HLG, Dolby Vision, audio passthrough,
  frame-rate matching.

### Across your devices

- 📱 **Phones and tablets**: a layout made for touch, picture-in-picture, sound in the background.
- 🔗 **Linked devices**: your devices share the account's connection limit, so there is never one stream too many. Watch a
  channel through the device that plays it, cast to a TV, share playlists, and hold watch parties with friends.
- 🎮 **Phone as a remote**: what the TV plays, your favourite channels one tap away, arrows or a surface to slide
  on, and a keyboard for the TV's search.

And **33 languages**, right-to-left ones included, a parental lock, backups, and updates from this repository's releases.

## Install

Download the APK from **[Releases](https://git.thoxy.xyz/thoxy/teluma/releases)** and open it.

| File | For |
|---|---|
| `arm64` | a recent phone, tablet or box |
| `armv7` | a 32-bit TV box or stick |
| `universal` | everything, if you are not sure |

It runs on Android 8 and newer. Afterwards the app updates itself (Settings > About).

## First steps

1. Open Teluma and add a playlist: an M3U address or file, an Xtream Codes or Stalker account, or a Jellyfin
   server.
2. Add a TV guide if the playlist does not name one (Settings > EPG).

Then, with a TV remote:

| Key | In the guide | In the player |
|---|---|---|
| **OK** | preview the channel, then full screen | what is on, and the controls |
| **Long OK** | menu of the programme and the channel | the player's menu |
| **Left** | groups, then the main menu | channel list |
| **Right** | next programmes | back to the channel before |
| **Up / Down** | previous / next channel in the list | change channel |

Most keys can be given another action in Settings.

## Build

Android Studio: open this folder and press Run. Or, with JDK 17 or newer and SDK 37:

```bash
./gradlew assembleRelease              # app/build/outputs/apk/release/, one APK per ABI
./gradlew testDebugUnitTest lintRelease
```

To release, raise `appVersion` in `app/build.gradle.kts`, commit, then push a tag:

```bash
git tag v1.3.1 && git push origin main v1.3.1
```

Three Forgejo workflows (`.forgejo/workflows/`) run only what a change needs: `checks.yml` tests and builds the app on each
push that touches it (by hand: everything, or just the tests, lint or the APKs), `iroh.yml` tests the Rust layer when it
changes, `release.yml` publishes a version tag. Releases are signed with a key kept outside the repository;
`scripts/ci-secrets.sh` gives it to the workflow. Keep a backup of that key: an APK signed with another one does not install over Teluma.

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

Three libraries: Media3 ExoPlayer, libmpv, and iroh for linked devices over the Internet (in test builds only unless
`teluma.iroh=true`). Everything else uses what Android ships.
</details>

<details>
<summary>Testing without a provider</summary>

`tools/make_media.sh` and `tools/mock_iptv.py` run a fake Xtream Codes server with M3U and XMLTV: 300 channels,
catch-up, films, series, a dead stream, missing logos.

`tools/demo_provider.py` is the made-up provider of the pictures above: 16 channels with a guide, films and series.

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
