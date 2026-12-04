# Reference: settings tree of the TV-guide app we align with (5.4.0 beta, scanned 2026-12-01)

Scanned in the free version: items marked (premium) could not be opened then; they are scanned again with
premium unlocked. Teluma has no paid tier: everything is available. Search the code for `TODO(parity)` for what
is not fully implemented.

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

Layout: right panel 720 px of 1920 (360 dp), 72 dp header band lighter than the body, title 22 sp; sub-pages
replace the panel content; values under the label in grey; switches right-aligned (blue when on); section headers
small blue text; focused row = light rounded rectangle with dark text.
