# Segno for Android: design language (type, ink, accent)

Dark only, Jetpack Compose, values in sp and dp. This is the Android counterpart of the
macOS client's design language (its §1 Type, §2 Spacing, §4 Accent). It covers type, ink and the
accent. The frame (radius, shadow, hairline) is in the wide-layouts spec (`docs/wide-layouts.md`).

Paths are relative to `app/src/main/kotlin/io/github/segno_app/android/ui/` unless they start with `core/` or `app/`.

---

## 1. Type

**One family: Google Sans Flex**, bundled as `app/src/main/res/font/google_sans_flex.ttf` (variable: `wght` 1–1000,
`opsz` 1–144, default 18; `wdth`, `ROND` and `slnt` are present but unused). `SegnoTheme` registers six weight instances
(400, 500, 600, 650, 700, 800; `SegnoFontFamily` in `theme/SegnoType.kt`). Only those six weights are used, and nothing else is
registered. Numbers that change while you watch them (durations, counts, times, years) use tabular figures
(`fontFeatureSettings = "tnum"`). Tracking is 0 unless the table gives a value. Material's default tracking
(bodyLarge +0.5 sp, titleMedium +0.15 sp …) is not used.

| Role | Mac | Android: weight, sp / line, tracking | Ink | Used for |
|---|---|---|---|---|
| `display` | 40 bold | 800, **26 / 30** stepping to 20 to fit one line, −0.02 em | primary | Album and Playlist titles |
| `display.artist` | 44 bold | 800, **32 / 36** stepping to 22, −0.02 em | primary | the Artist name |
| `display.wide` | 40 / 44 | 800, **40 / 44** (Album, Playlist), **48 / 52** (Artist), −0.02 em, same fit-to-one-line steps | primary | detail-page titles on tablets (width ≥ 600 and height ≥ 480); phone landscape keeps `display` / `display.artist` |
| `title` | 28 bold | 800, 27 / 31, −0.02 em, one line | primary | Now Playing song title |
| `appbar` | (toolbar) | 650, 22 / 28, −0.01 em; a count beside it is 13 / 500, tertiary, tnum | primary | "Home", "Albums", "Settings", sheet titles ("Queue", "Add to playlist") |
| `bar` | – | 700, 18 / 24 | primary | the title in a collapsed (pinned) page bar |
| `title2` | 20 semibold | 700, 16 / 21; 18 / 24 on tablets | `accent.text` | the artist link under a title (Album, Now Playing) |
| `runTitle` | – | 600, 24 / 29 | primary | the split stage's Up Next header: the album's or playlist's name, up to two lines |
| `title2.quiet` | – | 400, 16 / 21 (18 / 24 on tablets with `title2`) | secondary | what follows the artist link on its line: " · " and the album link (Now Playing) |
| `item` | – | 500, 16 / 21 | primary | two-line list items with an avatar or icon (Artists, Queues, DJs, Play on, Settings, Timeline album titles) |
| `row` | 15 regular | 400, 15 / 20 | primary | song rows, menu and sheet actions, Playlists rows, search fields |
| `body` | 13 regular | 400, 14 / 18 | primary | queue rows, mini player title, Up next, snackbars |
| `body.strong` | 13 medium | 600, 14 / 18 | primary | names under covers (Home, Albums), album-group headers in Queue and Playlist |
| `detail` | 12 regular | 400, 12.5 / 16 | secondary | subtitles, meta under covers |
| `detail.header` | 13 | 400, 13 / 17 | secondary | the meta line under a detail-page title (Album, Artist, Playlist); kept apart from `detail` because it sits under a 26–32 sp title, as on the Mac (12 vs 13) |
| `small` | 11 regular | 400, 12 / 16, tnum | tertiary | track numbers, row durations, totals; the Now Playing time labels in secondary ink |
| `label` | – | 600, 13.5 / 18 | primary or `accent.text` when selected | chips, pills, small buttons, the dock's tab label, the DJ tag |
| `caps` | 11 semibold, uppercase, tracking 1.1 | **650, 12 / 16, UPPERCASE, +0.1 em (1.2 sp)**; the count after it is 12 / 400, not uppercase, tnum | secondary; on the Albums tab `accent.text`, as the Mac's `BrowserHeading`; count quaternary | section and shelf headings ("RECENTLY PLAYED", "DISC 2", "UP NEXT"); the Albums tab's section labels that are not letters: months, years (Recent Releases, Best New, "Undated"), play tiers |
| `index` | 13 semibold (letters) | 700, 15 / 20, tnum; the count 12 / 400 | `accent.text`; count quaternary | section letters: the Albums tab's Title sort, the Playlists tab's Name sort and the Artists tab's column headers (and their pinned copies) |
| `caps.letter` | 13 semibold, `accent.text` | 700, 20 / 24 | `accent.text` | letters in the Artists gutter on phone portrait (and its sticky copy) |
| `year` | (caps.index) | 800, 15 / 20, −0.01 em, tnum | `accent.text` | the Artist Timeline's year column |
| `bubble.letter` | – | 800, 30 / 36 | `accent.text` on an opaque wash | the fast scroller's teardrop |
| `bubble.label` | – | 700, 15 / 20 | `accent.text` on an opaque wash | the fast scroller's pill (months, years, tiers, stars) |

One role is one `TextStyle` (a `SegnoType` object); a role with a fit-to-width step gives its largest size. The sign-in
screen's wordmark is its own (`design/spec.md` §12).

**Where Android differs from the Mac, and why**

- **Sizes are sp**, so they follow the system font scale. Containers grow with the text: `heightIn(min = …)`, never a
  fixed height, and a title truncates rather than moves anything (spec §2). There is no tuning
  for very large scales (no 200 % font tuning); 130 % must still not clip.
- **Touch rows are taller** (48 dp minimum, 56 dp for two lines; the Mac's song row is 32 pt). Taller rows carry one
  more role than the Mac has: `item` (16 / 500), which is Material 3's list-item headline. The Mac's `row` / `body` /
  `detail` sit 1–2 sp larger on the phone because it is read in the hand, often while walking.
- **Display is smaller** (26–32 against 40–44) because a phone column is 360–412 dp wide. Wide layouts add `display.wide` (40 / 44, Artist 48 / 52) and `title2` at 18 / 24 on tablets, back near the Mac's
  sizes (`docs/wide-layouts.md`).
- **`caps` is 12 sp, not 11**: 11 sp caps in Google Sans Flex look thin on a phone held at arm's length. The weight is
  650, which is registered; the Mac's semibold equals 600, and 650 reads closer to it at this size.
- **Letters in the Artists gutter are 20 sp**: the gutter is the 40 dp touch index beside 64 dp rows, not a heading
  line as on the Mac.
- **Material 3's type scale** is a set of slots that Material components read (chips, buttons, dialogs, snackbars,
  `Text` without a style through `LocalTextStyle` = `bodyLarge`). The app fills those slots from its roles, so a component
  default always lands on a role. All 15 slots: `display*` = `display`; `headline*` = `appbar` (an `AlertDialog`
  title reads `headlineSmall`: it must not become an 800 display title); `titleLarge` = `appbar`; `titleMedium` =
  `item`; `titleSmall` = `body.strong`; `bodyLarge` = `row`; `bodyMedium` = `body`; `bodySmall` = `detail`;
  `labelLarge` / `labelMedium` = `label`; `labelSmall` = `caps` without the uppercase (Compose can't uppercase from a
  style).
- **Optical size:** the `display*` roles and `title` set `opsz` to their size (tighter, crisper big type); every other
  role renders at `opsz` 18.

## 2. Ink

White on the window (`#090B0D`). Android's text white is the warm `#F1F1EE`; the Mac uses pure white at 92 %.

| Level | Value | Use |
|---|---|---|
| primary | `#F1F1EE` 100 % | titles, rows, anything you read first |
| secondary | `#F1F1EE` 66 % (opaque on base ≈ `#A0A09D`) | subtitles, meta, durations, `caps` headings, inactive icons |
| tertiary | `#F1F1EE` 44 % (≈ `#707479`) | track numbers, a title's count, disabled text |
| quaternary | `#F1F1EE` 28 % | counts after `caps` / `index`, empty stars, bar tracks; never carries information alone |

**Ink rule** (after the Mac's): text on pages, sheets and menus takes these four levels from one place
(an `Ink` object in `theme`). Use the alpha values; use the opaque equivalents only where alpha would stack (text
on glass or on an image). `Color.White.copy(alpha = …)` and hand-picked greys are not ink. Danger (`#E5675E`) and
caution (`#F2C46B`) are status colours, not ink.

## 3. Accent

Two sources, never mixed in one view:

- **The album or artist accent** from Segno (`api-v1.md` §6.7, version 2). Segno serves the palette so the clients
  look consistent. Segno owns derived data (AGENTS.md); the client only chooses opacities, blur and layout.
- **The brand fallback**: `GET /server` `accents.fallback` (kind `brand`, `#2B7A82` with its own palette) for objects
  without a cover. The built-in constants (`AccentPalette.brand`, the same values) stand in before `GET /server` has
  answered and for a server that lists no `accents`.

| Variant | Use on Android |
|---|---|
| `raw` | stand-alone glyphs and marks: the Now Playing waveform's played bars, the mini player's progress line, stars, spinners and progress bars, the queue's drop line, check marks (DJ, device), the rating badge plate, storage bars |
| `text` | any text in the accent: artist link (`title2`), the playing song's title, `index`, `caps.letter`, `year` and the Albums tab's `caps` section labels, exact search matches, "Resume", the snackbar action, an accent menu action; also a glyph that sits inside a text line (the speaker before a playing title) |
| `fill` | filled controls (BP-ACC-03): Segno's `color` on chromatic and brand covers, its `raw` on `neutral` and `tintedNeutral` ones (Segno makes those near-white). Not a colour of the app's own: it picks one of Segno's fields by `kind`. The album, playlist and Now Playing play / pause buttons, the item sheet's main tile, switch tracks, the slider, the fast-scroller thumb while dragging; Material's `primaryContainer` |
| `onAccent` | the glyph, label or ring on a `fill`: the play / pause icon and Continue ring, the main tile's icon and label, switch thumbs, the slider's ticks, the dragging thumb's icon. White on most coloured covers, dark on grey ones (Segno picks it by the luminance of `color`). Not faded with the fill: it steps to the new value when the fill is halfway |
| `washOpacity` | `raw` at this opacity behind text or glyphs: selected states (dock tab, sort chip, view toggle, sheet row), the DJ pill. **Over a known flat surface only.** Anything that floats over scrolling covers (the scroller bubbles and thumb, the queue drop chip) composites the wash onto an opaque surface first (`raw.copy(alpha = washOpacity).compositeOver(surface)`), so no cover shows through behind `text` |
| `backdrop` | the page dye and the Now Playing and Home glows: `backdrop.color`, with the client's opacities multiplied by `backdrop.strength` |

- **Material's `colorScheme`.** `primary` (and `secondary`, `tertiary`) stay `text`: most Material components read
  `primary` for text (`TextButton`, the snackbar action, focus). Material fills that also read `primary`
  (`LinearProgressIndicator`, `CircularProgressIndicator`) get `raw`, and filled controls (`Slider`, `Switch`, the play
  buttons) `fill` with `onAccent`, passed explicitly from a `LocalSegnoAccent` (`raw`, `fill`, `text`, `onAccent`, `wash`,
  `backdrop`). `primaryContainer` / `onPrimaryContainer` are `fill` / `onAccent`; `onPrimary` (content on `text`) is black
  82 %, since `text` is always light; `inversePrimary` is `text` (the snackbar action).
- **Selected states** use the wash with their label and icon in `text`, so the pair reads as one. The
  system's own focus and selection stay Material's.
- **Which accent.** A detail page (album, artist) uses its own, and so do the menus and
  snackbars over it and the dock's courtesy guard (one accent per view, the page's, as on the Mac); Home, the tabs,
  Search and Now Playing use the playing album's. A badge uses the accent of the view it is in never its tile's own.
- **No accent:** the output chip in both states (white 75 % on white 8 %; only its dot is `raw` while another device
  plays), the DJ tag on Now Playing (a neutral tag), "Stopped at", the Artist banner's initials, inactive dock icons, the
  playing chip on a cover (white on dark glass, as the Mac's §6). On the folded dock the progress line stays the only
  accent.
- **The Mac is inconsistent on one point.** Its §4 lists the speaker glyph as `raw`, its §6 as `accent.text`. On
  Android the speaker inside a row's text line is `text`; on a cover it is white (above).

**Nothing on the phone derives an accent colour.** Android paints Segno's palette as the Mac does:

- `core/src/main/kotlin/io/github/segno_app/core/segno/SegnoAccent.kt` parses the whole palette into `AccentPalette` (`core/src/main/kotlin/io/github/segno_app/core/accent/ArtworkColor.kt`); an
  object without a valid palette (`version: 1`, briefly after a Segno upgrade) counts as no accent and shows the brand
  fallback until its version-2 upsert arrives.
- The brand fallback is `GET /server` `accents.fallback` (`SegnoAccent.fallback`); the constants `AccentPalette.brand`
  (Segno's brand row, BP-ACC-03) only stand in before the server answers and for a server that lists no `accents`. As on
  the Mac, an unknown or missing `kind` paints as chromatic, and a `brand` object without a valid palette is the brand.
- `theme/AccentState.kt` carries `raw`, `fill`, `text`, `onAccent`, the wash, `backdrop` and its strength; the page dye,
  the Now Playing and Home glows and the dock tint start from `backdrop.color`, each client opacity (`OneVoice`) x
  strength. `primaryContainer` is `fill` with `onAccent`; badges read `raw`; the secondary and tertiary containers are
  the wash.
- The artist page wears the artist's own Segno accent like an album page (the resolver's artist page context,
  `AccentResolver.showArtist`).
- The courtesy guard (`OneVoice.dockTint`, hue distance and chroma) is presentation; it reads `raw`.

## 4. Spacing that belongs with type

| Token | dp | Use |
|---|---|---|
| hair | 2 | title → subtitle in a row or under a cover |
| heading | 12 | a `caps` heading → its content (Home's `HEADING_GAP`) |
| section | 30 | between sections (Home's `SECTION_GAP`) |
| caps height | 24 min | a `caps` row; 48 when it is clickable ("Show all") |

Row heights: song row 48 (min), two-line row 56, `item` with a 48 avatar 64, queue row 52, Queues selector row 64
(min; `item` title over a `detail` line, whole 26 dp covers 4 apart on the right edge, at most 6, the text at least
200 × font scale), collapsed bar 56. On the portrait Album page the title block is centred on the sleeve's bottom edge when the sleeve fills the column, and sits below the sleeve otherwise.

## 5. Rules

1. Caps headings (Home, Search, Artist, discs, "UP NEXT") are 12 sp on phone portrait too.
2. The Albums tab's section labels: months, years and play tiers are `caps` in `accent.text`; the Title sort's letters are
   `index`, which the Artists tab's column headers use too. The hairline stays.
3. Artist Timeline years are `year` at full `accent.text`.
4. Selected states use Segno's wash (16 %), not a 30 % container. Floating overlays (scroller bubbles, drop chip) keep an
   opaque fill.
5. Settings group labels are caps, like the rest.
6. `opsz` equals the size for `display*` and `title`.
7. "Waiting for Wi-Fi" is the caution amber (`#F2C46B`): an app-level wait, not an accent moment.
8. Wide layouts: `display.wide` (40 / 44, Artist 48 / 52) and `title2` at 18 / 24 on tablets only.
