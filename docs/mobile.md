# Phone and tablet interface

The TV interface (remote, `GuideScreen`, `PlayerScreen`, `BrowseScreen`...) stays as it is. Phones and tablets
(`MainActivity.isTv == false`: touch screen, or Appearance > Layout set to phone/tablet) get their own screens,
built on the same logic (`data/`, `feature/`, `player/`) and the same look: dark background and surfaces from
Appearance > Theme colours, the highlight colour for accents, the light focus pill as the "selected" state
(chips, tabs, navigation), rounded cards.

Every screen works in both orientations. The activity handles rotation itself (`configChanges`), so playback, the
stack of screens, the scroll positions and the selections stay; each mobile screen lays its views out again in
`onConfig()`.

## Sections

The same sections and order as the TV main menu:
Search, TV, Sport, Movies, Series, Recordings, My list, Settings. History and Reminders are reached from TV and from
"More".

| Form factor            | Navigation                                                                             |
|------------------------|----------------------------------------------------------------------------------------|
| Phone, portrait        | bottom bar: Search, TV, Sport, Movies, Series, More (Recordings, My list, History, Reminders, Settings) |
| Phone, landscape       | navigation rail on the left, icons only: Search, TV, Sport, Movies, Series, More, Settings |
| Tablet, both           | navigation rail with labels, every section                                              |

TV is the home section (the bottom of the stack); the other sections replace each other above it, so Back from a
section returns to TV and Back on TV leaves the app (with the exit confirmation of Settings > General).
Full-screen pages (player, details, wizard, terms) hide the navigation.

A channel playing on TV keeps playing in a **mini player** in the corner of the other sections (bottom left in tablet
Settings): tap goes back to TV (to the player on a phone held sideways), the cross stops. Pages without the navigation
(a title's page) suspend it as before.

## Categories

Playlists can have hundreds of groups: never one chip per group. The **category list** (`MobileCategories.kt`,
`CategoryList`) has a search field, the pinned categories, then each playlist's under its name as a folding heading
(`App.prefs.foldedPlaylists`, as on TV), with counts; drawn rows (`ListPane`), filtered at each key. Long press on a TV
group opens its options (Movies, Series: hide). Hidden and locked groups behave as on TV (the PIN is asked for a locked
one). The category is remembered per section.

TV, Movies and Series show the **group bar** (`GroupBar`) on phones (both ways) and tablets held upright, where the
category button was (in the top bar in place of the title on a phone held sideways):

- at the left, fixed, the **all groups** button (list icon, the number of groups when there is room): it opens the
  category list as a **sheet** over the screen (`categorySheet`, a `SidePanel` holding the list): from the bottom on a
  phone held upright (most of the height, rounded top, a handle; dragged down, a tap outside or Back closes it), from
  the left on a phone held sideways and a tablet held upright. The keyboard waits for a tap on the field and the sheet
  makes room for it; the list opens on the group in use. A group picked closes it.
- then a row of chips that scrolls, fading at its ends: the section's own entries (TV: Favorites and All channels, as
  their settings show them, those of all playlists when several are on; Movies, Series: Continue watching, My list,
  History, All), then the **groups used last** (`RecentGroups`: the last 6 per section and per set of playlists on,
  most recent first), filled with the playlist's first groups while fewer were used. A group picked in the sheet comes
  first after the section's entries. With several playlists, a group's chip ends with its playlist's name, smaller.
- a tap switches the group in place; a long press does what it does in the list. The group in use has the light pill.
- a clear sideways fling on the channel list or the poster wall goes to the next / previous chip, the content sliding
  (`SwipeFrame`: taken only when the finger goes clearly more sideways than up or down; never on the guide grid).

Tablets held sideways keep the category list as a **pane at the left** (no bar). Sport keeps its category button and
the list as a page. Small fixed filters (My list, the seasons, the days of the guide) stay chips; a row of chips that
overflows fades at its ends and gets a button listing them all.

## Screen map

### TV (`MobileLiveScreen`)

- a `Channels | Guide` switch at the right of the title (an icon and a word each, the light pill slides to the one in
  use; remembered).
- phone portrait: the video on top when a channel plays (tap: player) with what is on under it (times, progress, the
  minutes left), the group bar, then:
  - Channels: channel rows with logo, number, now (title + progress, the minutes left at the end of the bar), next (a
    third line on phones, a column on tablets); tap
    plays, long press opens the channel sheet.
  - Guide: the touch EPG grid (drag in time and channels) with a narrow channel column (the logo, the number or the
    start of the name under it; the playing channel marked by a bar) and about 1 h 45 across the rest, rows 56 dp.
- phone landscape: rail | group bar in the top bar, the list or the EPG grid (rows 48 dp: the row of the days takes room).
- tablet portrait: video + now, next, description and buttons (full screen, favourite, record, channel) on top, then the
  group bar and the list with a "next" column, or the EPG grid.
- tablet landscape: rail | groups pane | the video and the programme on top, the list or the EPG grid under them.
- the guide, everywhere: above the grid one row with **Now** (back to the present, lit while the grid shows it) and the
  days (as far back as the catch-up of the channels, as far ahead as the guide is kept; a day picked shows the same
  time of day). Tap on a programme opens its sheet; tap on the channel column plays the channel, long press opens the
  channel sheet. The group bar above filters it.
- channel sheet: favourite, lock, hide, channel options, assign guide, this channel's schedule, My list. The schedule is
  the grid on that channel on tablets and sideways; on a phone held upright a page titled with the channel's name
  (`ChannelSchedule`): its programmes day by day (yesterday to the coming days, catch-up marked), tap watches what is
  on or opens the programme sheet.
- programme sheet: watch / watch from start (catch-up), remind, record, custom recording, My list, description.

### Player (`MobilePlayerScreen`)

- portrait: the video on top (16:9), under it the title, now/next or the episode, the controls and the channel list
  of the group (live), the episodes of the season (series) or the film's details (plot, cast, poster).
- tablet landscape: the video and what plays on the left, the list (channels, episodes, film) on the right; the
  full-screen button goes full screen in place (Back leaves it).
- landscape (phone): full screen; tap shows the controls (top bar: back, title, PiP, options; middle: previous / back,
  play/pause, forward / next, by the jumps set in Settings, a minute by default; bottom: seek bar for catch-up and VOD, channel list, guide, tracks, subtitles, display).
- gestures: double tap left/right = those same two buttons, in the middle = play/pause, vertical swipe on the left = brightness, on the right = volume,
  horizontal swipe on live = previous / next channel.
- channel list: bottom sheet in portrait, side panel in landscape.
- sheets (same `SidePanel` items, laid out for touch): audio, subtitles, video, display mode, audio offset,
  sleep timer, speed, player engine, reload.
- skip intro / credits / recap button, "Still watching?" (activity), picture-in-picture on Home and from the button.
- the fullscreen button turns a phone to landscape (`requestedOrientation` sensorLandscape) and back upright; with
  auto-rotate on, the sensor takes over again once the phone is held that way. Back in landscape after the button
  returns to portrait.
- long press on Watch / Resume / From the start (title pages) picks the player for that play.

### Movies / Series (`MobileVodScreen`, `MobileMovieScreen`, `MobileSeriesScreen`)

- the group bar and its sheet / the pane (Continue watching, My list, History, All, each category; one heading per
  playlist and Jellyfin server when several have content), search button, sort.
- poster grid whose columns follow the width (about 110 dp per poster on phones, 140 dp on tablets); progress bar,
  "New episodes" badge.
- details: backdrop with the poster (a taller picture on a phone held upright; a title without a backdrop shows its
  poster blurred into a wash of its colours), title, year / length / genre / ratings, plot, cast; buttons Resume / Watch /
  From the start, trailer, external player, My list; series: season chips and episode rows with progress, next
  episode button; audio and subtitle languages (Jellyfin). On a phone held upright the main button takes the width,
  the others keep their icon. Landscape and tablets put the poster and the text side by
  side; a tablet held sideways puts the seasons and episodes in a second column.

### Other sections

- Search: field (keyboard, voice), chips for the kind of result, channels / programmes / movies / series rows.
- Sport: category chips (All, My teams, scores, each sport), rows of games and programmes; tap watches or reminds,
  long press opens the sheet (other channels, follow a team).
- Recordings, My list, History, Reminders: lists or poster grids with the same actions as on TV, as sheets.
- Settings: the root list of `SettingsMenu` as a page; each section opens as a full-screen page on phones, a side
  sheet on phones held sideways, and in the right pane beside the list on tablets (`DockHost`). The same `MenuItem`s,
  rows at least 48 dp, a back arrow in the header.
- Sheets of choices and actions: from the bottom on phones held upright, from the right sideways, a dialog in the
  middle on tablets. Dialogs never get wider than the screen.
- First start: the terms and the welcome screen as a readable column (at most 520-640 dp wide) with the main button
  across the bottom and the second choice as a text button under it.
- Add-a-playlist wizard (`WizardTouch`, same steps and checks as the TV's `WizardScreen`): top bar with the back arrow,
  the step's title and its place in the flow ("2/3" and a thin progress line), then a scrolling column at most 600 dp
  wide: labelled outlined fields (`FormField`: hint, clear cross or password eye, error line under the field, Next /
  Done on the keyboard), choice cards with icon and description (`choiceCard`), check boxes and radio buttons on whole
  rows. The main button ("Continue", "Add playlist") is docked at the bottom above the keyboard; a form with something
  missing shows the errors under the fields instead of a dimmed button. The column only scrolls when dragged or when the
  system brings the field being typed into view; a tap outside the fields puts the keyboard away. While a playlist
  loads, the Teluma mark loops over the status (`LogoMark`, also at the foot of the TV wizard).
  The phone setup by QR code is a TV feature: phones and tablets never show it (wizard, Settings) nor start its server.

## Code

- `ui/MobileKit.kt`: sizes, colours, chips, buttons, top bars, the `Channels | Guide` switch (`Segmented`), the swipe
  between groups (`SwipeFrame`), the touch sheet style of `SidePanel`.
- `ui/MobileCategories.kt`: the category list, the group bar, the recent groups, the sheet, Sport's button and page.
- `ui/MobileForm.kt`: form pieces (centred column, fields, choice cards, check rows, wide and text buttons).
- `ui/MobileNav.kt`: bottom bar / rail, sections.
- `ui/MobileLiveScreen.kt`, `ui/MobilePlayerScreen.kt`, `ui/MobileVod.kt`, `ui/MobileSearchScreen.kt`,
  `ui/MobileSportScreen.kt`, `ui/MobileSections.kt` (Settings, My list, Recordings): the sections.
- `MainActivity` builds the navigation only when `!isTv`; `isTv` keeps every path of the TV interface unchanged.
