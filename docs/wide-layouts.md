# Segno for Android: wide layouts (phone landscape, tablets)

Landscape and tablets change the *layout*, never the *UX*. Every page keeps phone portrait's controls and where they
live: one Play button, everything else in ⋮. The Mac is inspiration, not a template: no split button, no "Play ⌄"
menu, no facts table, no genre chips, no stars row. A wide page draws nothing the phone-portrait page does not show;
genre stays in the artist meta line.

**Window shapes** (`windowShape`, `ui/common/PageWidth.kt`), from the window's size in dp:

| Shape | Rule | Reference size |
|---|---|---|
| Phone portrait (PP) | width < 600 (split screen included) | 412 × 915 |
| Phone landscape (PL) | width ≥ 600 and height < 480 | 915 × 412 |
| Tablet landscape (TL) | width ≥ 600, height ≥ 480, and wider than tall or near square (long side ≤ 1.15 × short side, e.g. a foldable's inner screen) | 1280 × 800 |
| Tablet portrait (TP) | the other tablet windows | 800 × 1280 |

Pages and lists never stretch: their content is a centred column of at most 720 dp, while the backdrop or dye runs to
the edges.

## 1. Frame (one spec for all framed art)
- **Radius 12 dp** for art of 64 dp and more (framed covers and photos, Home tiles, Albums grid, Timeline covers);
  **8 dp** for thumbnails below 64 (row thumbnails 40, run headers 52, the mini player's and the rail's covers).
- **Hairline:** 1 dp, drawn inside the clip, white 9 %.
- **Shadow:** framed art y 10 / blur 28 / black 55 % plus y 1 / blur 3 / black 40 %; grid tiles and row thumbnails
  only the small one.
- **Margins:** PP 16, PL 24 (beside the rail the content starts 16 after it: 88 from the window's start edge), tablets
  40. Art to text: 32 (PL, TP), 48 (TL).
- **Largest art:** detail pages 300 (PL), 380 (TL), 320 (TP); Now Playing 320 (PL), 440 (TL), 480 (TP). Beside the list
  (PL, TL) a detail page's art is at most `safe bottom − top − 16` (top = status bar + the 48 dp top row), and never
  more than half the width left after the margins and the gap, so a taller nav bar or a split-screen window shrinks it
  instead of clipping it.
- Segno-generated playlist pictures (`coverGenerated`, transparent) keep their square: no frame, no shadow.
- PP keeps the full-bleed sleeve with the bottom fade. The page dye (`backdrop`) stays a vertical dye from the top.

## 2. Play becomes Continue (every size, phone portrait included)
- **The point.** Continue and the resume row read the **album's own resume point**: the change feed's resume items
  (`api-v1.md` §4.5/§8: `songId`, `index`, `positionMs`, `songDurationMs`) joined into `IndexReader.album(id)` as
  `Album.resume`, whatever its age. `albumResumeIndex` is the one rule for offering it: no point while the album is
  the one playing, and offline none when the resume song is not on the phone.
- **One button, one footprint.** With a point past the album's very start the 64 dp button is **Continue**: a circle in
  `raw`, the play glyph (26 dp) in `onAccent`, and a **progress ring** (3 dp stroke, its centre line 6 dp inside the
  edge, `onAccent` on a 30 % `onAccent` track) filled to `AlbumResume.fraction(songCount)`, the number the unfinished
  pie on a cover shows. No point: Play (circle, 30 dp glyph). This album plays: Pause (squircle, radius 22). Nothing
  around the button moves when its state changes. The pinned bar's copy is 40 dp with a 2.5 dp ring.
- **No resume card.** The resume song's own row carries the point. The columns stay: number, title, ⋮, duration. Its
  duration column reads **"1:09 of 5:01"** (`small`, tnum, secondary instead of tertiary), and a **2 dp line in
  `raw`** on a quaternary track runs under the row from the title's start to the row's end, filled to
  `positionMs / songDurationMs`.
- **Under one second** (stopped at a song boundary): the row shows its plain duration and no line; the button is still
  Continue if the fraction is above 0 (an earlier song finished). Fraction 0 (song 1 at 0:00): plain Play.
- **Where Continue starts:** at the saved `positionMs` of the resume song (`AlbumResume.startMs`, shared with the car).
  Tapping the resume row continues there too; every other row plays from its start. Offline, when the start moves on
  to another song (the resume song left the phone), that song starts at 0:00.
- **⋮ sheet:** no new item. While the album has a point, the sheet's PLAY button (which starts at song 1) reads
  "Play from start"; Resume album and Add remaining stay, as on every screen.
- **TalkBack:** Play "Play album"; Continue "Continue album, song 3, Rope Bridge, at 1 minute 9 seconds", click label
  "Continue"; Pause "Pause album". Resume row: "3, Rope Bridge, 1 minute 9 seconds of 5 minutes 1 second, paused here",
  click label "Continue". Ring and line are decorative.
- **Playlists stay Play:** the playlist page offers no Continue; the app reads no playlist resume points (§9).

## 3. Album page (`AlbumScreen.kt`, `AlbumTitleBlock.kt`)
- **PP:** the phone page with Continue, the resume row and disc headings in `caps`.
- **Wide:** framed cover at the start (fixed); the end column scrolls, and its pinned bar spans the end column only.
  Beside the cover the title block, unchanged in content: title, artist link (`title2`, `accent.text`), meta and stars
  (`detail.header`, stars in `raw`), with Play/Continue 64 dp at the block's end, centred on it. The text stops 80 dp
  before the block's end. Then the songs.
  - PL: cover 300 under the top row; title `display` 26.
  - TL: cover 380; title `display.wide` 40 / 44, artist link 18 / 24.
  - TP: cover 320 at the top; the block bottom-aligned beside it (at 130 % font scale the title steps down and
    truncates to one line); the songs full width below.
- Back and ⋮ sit on the top row (48 dp under the status bar) over the dye. On PL Back starts at the content edge,
  clear of the rail.

## 4. Artist page (`ArtistPage.kt`)
The page: photo, name, meta "releases · span · genre", Discography with its sort control, Timeline, "Appears on".
**No Play button**: Best of, Play newest, Shuffle and Add to queue are in ⋮.
- **PP:** headings in `caps` with the count in quaternary ("DISCOGRAPHY 7", "APPEARS ON", release-type sections); the
  sort control in `label`, primary, no accent.
- **Wide:** the banner becomes a framed square photo at the start (no fade); name, meta and the Timeline beside it, the
  pinned bar over the end column only.
  - PL: photo 300; name `display.artist` 32 stepping to 22; Timeline covers 88.
  - TL: photo 380, fixed; name `display.wide` 48 / 52; covers 112.
  - TP: photo 320, name and meta bottom-aligned beside it; the Timeline full width below.
- Timeline rows as on the phone (year, framed cover with the rating badge, title, meta): no playing chip, no pie, no
  row highlight. No photo: the monogram in the square.

## 5. Playlist page (`PlaylistScreen.kt`)
- **PP:** 128 dp picture, title, meta, kind line, Play 48 + Shuffle + collapse-all, album runs, singles.
- **Wide:** the album page's grammar: framed picture at the start (300 / 380 / 320), then the header text (title
  `display` on PL, `display.wide` on tablets; meta; the kind line when shown) and the same action row, then runs and
  singles (no new headings). The pinned bar and the sticky album headers pin within the end column.

## 6. Other views
- **Now Playing:** a framed cover. PL: cover 320 beside the title, artist, stars, format chip, waveform, a 72 dp play
  squircle and the Up next peek. TL: the split stage, cover 440 and the controls, the playing run at the end under a header
  naming it: a queue loaded from a playlist (`playlistId`) is "PLAYLIST" and the queue's name over all its songs as
  plain rows, whatever albums it holds (BP-Q-04); else an album block (`design/spec.md` §10 Grouping) is its release ("ALBUM", "EP"…) and plain songs
  "UP NEXT". TP: the 480 cover above the portrait controls (84 dp play). Landscape (phone and tablet) uses the 72 dp squircle and a tighter
  transport.
- **Home** (`HomeLayout`): `caps` headings everywhere (PP too); page dots at the heading's end, one a page, at most
  four pages a shelf; a "Last played · <day>" pill on the lead tile. Recently Played: page 1 is the lead tile
  (`2 × tile + 12`) with a wall of two rows beside it, later pages a full grid of `columns + 2`; columns are counted at
  a 76 dp tile (at least three), then the tile fills the block (PP 3 × 2 at 66, PL beside the rail 7 × 2 at 78, TL
  11 × 2 at 81). New in Library: the fewest columns whose cover is at most 160, 20 apart. Best New: two rows, cover at
  most 104, at least four columns. Playlists: two columns of three rows from a 660 dp content width, else one of four.
- **Artists:** `ArtistRow` in columns: 1 on PP, 2 on PL and TP, **3 on TL** (2 at font scale ≥ 1.5); with columns,
  full-span letter headers in `caps.letter` replace the gutter letter; the fast scroller at the end edge.
- **Albums:** as on the phone; on PL only the start edge moves for the rail.

## 7. Navigation
**Tablets:** the combined `BottomDock`, centred, at most 600 wide, folding to 56 on scroll.

**Phone landscape: the rail** (`shell/SideRail.kt`). A 64 dp floating capsule, 8 dp past the system start inset,
**356 dp tall**, centred in the safe band (between the status-bar and nav-bar insets: 360–388 dp on a 412 dp phone).
Top to bottom: 4 padding, five 48 dp tabs (icons only; the selected one on a 52 × 40 wash capsule, icon in
`accent.text`), 8 with a 40 dp hairline, the cover 44 (radius 8) with its 2 dp progress line, 3, a 48 dp play/pause, 4.
If the safe band is under 372 dp (356 + 8 each side), the pause button drops out and the capsule is 304 tall; a band
too short even for that keeps the dock, resting folded (the dock rests folded under 480 dp of height). Nothing queued:
cover and pause collapse (the dock's `queued` animation). In RTL the rail stays on the start side (the right edge).
TalkBack reads it after the page: the tabs as a selectable group, the cover "Now playing: <title> by <artist>", then
"Pause".
- **The mini player's gestures:** tap the cover to open Now Playing, long-press to open the queue (labels "Open
  player" / "Open queue"). The rail has no next button and no swipe-to-skip; skip is in Now Playing and the
  notification.
- **Now Playing opens from the rail's cover.** The rail publishes its cover rect (computed from its geometry, not
  measured), and Now Playing opens from and closes onto it, as it does from the album page's sleeve; the rail slides out
  to the start (`translationX = −72 dp × progress`). Swipe-up-to-open does not apply on the rail.
- **Offline line:** bottom-centre of the content area (start = the page's start inset), `nav inset + 8` from the
  bottom, at most 616 wide; no fold offset (the rail does not fold).
- **Page insets:** `pageSafeSides().start` is the system start inset + 80 on PL beside the rail (the one place the rail
  is counted, so nothing adds it twice); `LocalDockPadding` (the bottom padding of lists, snackbars and "↑ playing") is
  0 there.
- **Shared with the dock:** the tab labels and icons, the press feedback and focus ring (width 52), the courtesy tint,
  the surface (radius 24, 6 % hairline, elevation 10), the selected wash with `accent.text`; from the mini player its
  progress ticker, cover and play/pause with the spinner. The rail does not use `DockState` (fold and focus only); the
  tab comes from `LibraryShell`.

## 8. Type and ink roles used
`display`, `display.artist`, `display.wide` (tablets only: 40 / 44, Artist 48 / 52), `title2` (18 / 24 on tablets),
`detail.header`, `row`, `small` (tnum), `item`, `label`, `caps`, `caps.letter`, `year`; ink levels 1–4
(`docs/design-language.md` §1–§2). Accent (`docs/design-language.md` §3): `raw` (button fill, resume line, stars,
progress), `onAccent` (glyph, ring), `text` (artist link, years, selected tab, playing title), `washOpacity` (selected
tab), `backdrop` (page dye).

## 9. Data
What the phone pages show, plus the album's own resume point joined in `IndexReader.album(id)` (§2). No API gap.
The app reads no playlist resume points, so playlists keep Play.
