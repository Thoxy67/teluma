# Reference: settings tree of the TV-guide app we align with (5.4.0 beta, scanned 2026-12-01)

Scanned in the free version: items marked (premium) could not be opened then; they are scanned again with
premium unlocked. Teluma has no paid tier: everything is available. What is known to be missing or wrong is
listed in `docs/audit.md`.

- Général: auto start at boot · auto start on wake (may not work everywhere) · last channel at start ·
  confirm exit with second Back · User-Agent · UDP proxy (address:port) · backup data · restore data
- Listes de lecture: each playlist (subtitle "Chaînes: n, films: n, séries: n", check = active)
  - enable playlist · name · EPG sources (n) · User-Agent · Xtream Codes settings (premium page) ·
    manage groups (premium page) · [Update options] interval in hours · update at app start · update now · delete
  - add playlist · update all playlists
- EPG: sources (name, URL, time offset h:min wheel, default source switch, delete; add source) ·
  past days to keep (7) · store descriptions · [Update options] interval · at app start · on playlist change ·
  update now · clear EPG · last update status
- Apparence: Guide TV (page) · Lecteur (page) · Groupes (page) · Logos (page) · language (System) ·
  text size (Medium) · theme colours (Dark • Blue) · UI transparency % (50)
- Lecture: buffer (Small) · audio decoder (Hardware) · video decoder (Hardware) · AFR (Off) ·
  default surround track · audio passthrough · tunneled playback · external player (No) · time jumps (page)
- Télécommande: Guide TV (page) · Lecteur (page) · [Moving options] RW/FF/Pause in catch-up (on) ·
  RW rewinds live with catch-up · Left/Right in catch-up · Left rewinds live · Down/Up in catch-up · Down rewinds live
- Contrôle parental: master switch · change PIN · PIN entry method (picker) · no PIN after unlock (always ask) ·
  only for channels · [PIN required for] Settings · Settings|Playlists · Settings|EPG · channel options · group options
- Paramètres avancés: Search · Reminders · Recording · VOD (pages)
- À propos: anonymous stats · terms · privacy · version

Layout (5.4): right panel 720 px of 1920 (360 dp), 72 dp header band lighter than the body, title 22 sp; sub-pages
replace the panel content; values under the label in grey; switches right-aligned (blue when on); section headers
small blue text; focused row = light rounded rectangle with dark text.

## 6.0.0 (Play Store, 2026-12-23; measured on the TV box at 1920x1080, density 2, on 2026-12-26)

- Panels float: 360 dp wide, 16 dp from the edges, corners 12 dp, #1D2023, title 20 dp in 64 dp, 60 % black behind. Rows sit on
  cards (#2B2E31, corners 8 dp, inset 8 dp), one per section; section titles light blue (#90CAF9), 12 dp, 8 dp under the
  card above. Rows 40 dp, 55.5 when the label wraps; value at the end of the line, 12 dp grey. Rows fade at the edges.
- Switch 36x22 dp: off, grey track and 12 dp thumb; on, highlight colour and a larger white thumb.
- Guide menu (long OK): 248 dp card; Search, Recordings, My list and Settings are round 40 dp buttons on top, 53 dp apart.
- Main menu: 240 dp card in the middle of the height over the darkened screen; entries 40 dp, 4 dp apart, logo in 64 dp.
  The groups push the guide to the right; the preview stays bright.
- Player menus: 320 dp card at the bottom right, as tall as its rows. Menu bar: every icon on a 36 dp disc.
- Films and series (seen on 2026-12-27): counts beside the categories; search, sorting and settings on one bar at the top right;
  the rating a dark chip with light blue figures; names without a strip under them except the focused one.
- Page of a title: the play button with its label, the others round (external player, trailer, My list, seen) with their name
  under the focused one. Series: seasons as 32 dp chips, one row of episodes, the focused one's name and length at the bottom.
- Empty sections: a 60 dp icon, a title, a hint. Search: a rounded 48 dp field, the wheel and the bin on discs.
- Player: buttons on 34 dp discs 48 dp apart, play 44 dp, unusable ones in a ring, watch from start / live / record on one bar; no
  knob on the seek bar without the focus; cards 118 x 90 dp, the focused one outlined. Menu bar: 12 buttons in the middle, as far
  apart as their labels need, the last one "More". Channel list: a shade over both columns that fades over about 150 dp.
- New in the settings: Recording page; General > automatic backup; Appearance > screen margins, %.
- Announced and not checked here: hold Left / Right in the guide to change day, Trakt, Google Drive.
- Not taken over: the typeface (Inter; Teluma keeps the system's) and the icons.
