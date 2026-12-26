# Segno for Android: design spec

The structure follows Android patterns (rounded tiles with rating badges, list rows and actions), with full-bleed artwork wherever the cover should dominate (Now Playing and the album hero, and the motion between them). The offline retry countdown with a cached/uncached explanation, a chronological artist discography (the Timeline, §8) and a queue that shows every track are part of the design.

Companion files:
- `design/icon/`: adaptive launcher icon (SVG + VectorDrawable XML).
- `docs/wide-layouts.md`: the wide layouts (landscape phone, tablet): rail, margins, paging.
- `docs/design-language.md`: the type roles, ink levels and accent variants.

Units: dp for layout, sp for text. All layouts are specified for the 360 × 808 dp test phone in portrait. "Width" means the window width (`LocalWindowInfo`/`BoxWithConstraints`), so the layouts scale on wider phones. Everything here is built with stock Compose (Material 3, `AnimatedContent`, `HorizontalPager`, `ModalBottomSheet`, `Animatable` with `pointerInput` gestures). Nothing needs a custom rendering engine or a live background blur.

---

## 1. Principles

1. **Artwork leads, chrome recedes.** Full-bleed sleeves on Album and Now Playing; rounded tiles with rating badges on Home; flat tinted surfaces without borders.
2. **The Mac, translated rather than shrunk.** Rating badges, the accent now-playing row, the album-grouped queue and the Queues list all keep their macOS meaning.
3. **Nothing hides content.** The mini player and nav bar belong to the bottom bar stack, and lists pad for them, so the last row can always be scrolled into view. There is no floating dock and no full-screen hero.
4. **One-handed.** Primary actions sit in the lower half: the album play button on the sleeve edge, the Now Playing transport at 600–684 dp, Up next above the gesture bar, and the nav bar.
5. **Calm, fast motion.** Shared elements and container transforms only where they explain where something went. Durations stay between 150 and 500 ms. No parallax, no idle animation, no overshoot.

---

## 2. Shell and global layout

- **Single activity**, dark only, `enableEdgeToEdge()`. System bar icons are always light.
- **Combined dock:** five destinations (Home, Albums, Artists, Playlists, Search) inside the rounded dock, 8 dp side insets. A queued track adds a 56 dp mini-player row above the 52 dp navigation row. Navigation folds on downward browsing scroll and expands on upward scroll or tapping the destination chip; keyboard focus keeps it expanded. Content reserves 112 dp with a track, 56 dp without, plus the navigation-bar inset.
- **Pushed library screens** (Album, Artist, Playlist, the Albums/Artists grids, Settings) keep the nav bar and the mini player. Now Playing hides both.
- **Now Playing is a layer, not a route:** `PlayerLayer` above the library shell, a custom `Animatable` driven by `pointerInput` drags between `Collapsed` (mini) and `Expanded`. The library page state stays alive underneath. The shell shows pages with `updateTransition`/`AnimatedContent` (`PageMotion` fade-through) and handles back with plain `BackHandler`s; only the player layer uses `PredictiveBackHandler`.
- **Gutters:** 16 dp on library screens; 20 dp on the full-bleed screens (Album title block, Now Playing), because their type is bigger.
- **Touch targets** are at least 48 dp. Glass icon buttons used over artwork are 48 dp with a black 36 % fill (24 % on Now Playing).
- **Text** is in sp, and a larger font scale grows the text's own box. **Layout stability first:** long titles and names truncate with an ellipsis and never move buttons, change card heights or leave reserved empty lines. Title areas use bounded line counts (`maxLines`), never fixed dp heights that clip scaled text.

### 2.1 Common states (apply to every screen unless the screen says otherwise)

| State | Rule |
|---|---|
| **Loading with cache** | Render the index immediately (stale-while-revalidate). No spinner. Refreshed content swaps in without animation if the layout is unchanged, otherwise with a 150 ms crossfade. |
| **Loading without cache** | Static placeholders: covers as `surface2` squares with the final radius, text as 10 dp high `surface2` bars at 60 % / 40 % width. If the album's accent is already known (the index's accent), its placeholder uses `accentContainer`. No shimmer. If loading takes longer than 400 ms, show a 2 dp indeterminate `LinearProgressIndicator` (track white 8 %, indicator `accentText`) under the top bar. |
| **Image load** | Image crossfade 150 ms only for disk or network results, never for memory-cache hits. A missing cover uses the **placeholder cover** (§5.4). |
| **Empty** | Centred block at 40 % of the height: 48 dp icon (text3), title 16/600, one-line body 13 text2, and an optional tonal button. Empty shelves and sections are hidden rather than shown empty. |
| **Error (server answered with an error, no cache)** | Same block as Empty, with `cloud_off` or `error` icon, a plain-language title, and a **Retry** tonal button. Never show raw exceptions or the server URL with credentials. |
| **Offline** | Content comes from the index and cache. Uncached tracks are dimmed (38 %) and not playable. See §13. |
| **Token refused** (`401`) | The index stays visible and the re-login sheet opens (§12.2). Playback stops. |
| **No session** | The sign-in screen (§12.1). |

---

## 3. Colour and accent

### 3.1 Fixed colours

| Token | Value | Use |
|---|---|---|
| `base` | `#090B0D` | Window background, page gradient end |
| `surface1/2/3` | `#121417` / `#1A1C20` / `#22252A` | Cards, banners, search field, placeholders |
| `sheet` | `#131518` | Sheet body (flat) |
| `text1/2/3` | `#F1F1EE` at 100 / 66 / 44 % | Primary, secondary, tertiary (track numbers, durations) |
| `outline` | white 9 % | Chip outlines, banner hairlines |
| `tonal` | white 9 % | Tonal pills and buttons |
| `brandFallback` | `#2B7A82` | Accent when there is no artwork or Segno lists no palette (`accents.fallback`) |
| `danger` / `onDanger` | `#E5675E` / `#2A0B08` | Swipe-to-remove, destructive confirmations |

### 3.2 Roles derived from the accent

Input: Segno's accent palette for the cover (`api-v1.md` §6.7, resolved by `AccentResolver`, parsed by `SegnoAccent`). The UI **never samples artwork** and never uses Palette or dynamic colour. `AccentState` carries the roles below (variants as in `docs/design-language.md` §3). This spec writes `accent` for Segno's `raw`, `accentText` for `text`, and `accentContainer` for the wash.

| Role | Rule | Used for |
|---|---|---|
| `accent` (`raw`) | Segno's `raw` | Stand-alone glyphs and marks: rating badge tint, playing-row wash input, stars, spinners, progress, check marks |
| `onAccent` | Segno's `onAccent` (white if `color`'s luminance is at most 0.46, else black 82 % on `raw`; dark on grey covers). Not faded: it steps to the new value when the fill's tween is halfway | Glyph, label or ring on `fill` |
| `accentText` (`text`) | Segno's `text` (same hue, OKLab L 0.77) | Artist links, the now-playing row, elapsed seek bars, active icons and nav icon, progress |
| `fill` | Segno's fields by `kind`: chromatic and brand: `color`. **neutral and tintedNeutral: `raw`** (near-white "silver") | Album, playlist and Now Playing play/pause, the item sheet's main tile, switch tracks, the slider, the dragging scroller thumb |
| `accentContainer` (wash) | `raw` at Segno's `washOpacity` | Nav indicator, selected chips, placeholders. Over a known flat surface only; what floats over scrolling covers composites the wash onto an opaque surface first |
| `backdrop`, `strength` | Segno's `backdrop` colour and factor | Every glow and tint opacity below is multiplied by `strength` |
| `surfaceTint` | lerp(`#15171A`, `backdrop`, 0.12 × `strength`) | Mini player, queue sheet header gradient, dock |
| `page` | lerp(`#08090A`, `backdrop`, 0.24 × `strength`); 0.28 on Now Playing (the same factors for grey accents) | Page dye on Album, Artist, Now Playing |

`lerp` interpolates encoded sRGB channels explicitly; Compose `lerp(Color, Color, t)` uses OKLab and must not be used for these roles. Segno clamps a chromatic `color` to OKLab L 0.48 to 0.62, so white on `fill` is at least 3.38 : 1 (worst case a light green, about #1BA055). Grey covers get a dark `onAccent` on their near-white `raw`. The play buttons are icon-only; the item sheet's main tile carries its label on `fill`.

**Page dye:** a vertical brush from `page` at 0 to lerp(`base`, `page`, 0.55) at 520 dp to `base` at the bottom (stops scale with height/808). Now Playing adds one radial **glow** on top: `backdrop` at 0.14 × `strength`, centred at (0.2 w, 0), radius 0.9 w × 0.5 h, fading out by 70 %. Album and Artist have the dye only (it ends at 640 dp) and no glow. Home's atmosphere has its own single corner glow (§6).

### 3.3 Which accent drives which surface

This follows the Mac's `ArtworkDisplayContext` and its **prepare-then-commit** rule: keep the previous accent until the new one is ready, and never flash the brand colour while artwork loads.

| Surface | Accent source |
|---|---|
| Home (backdrop, nav indicator, tiles' badges) | Playback accent; with nothing playing, the album with the newest resume point (fed to the resolver as the playback subject); otherwise no glow (plain `base`), once the index is known to hold no resume point. The last committed playback colour is kept across process death, so a cold start opens in it (prepare-then-commit then replaces it) |
| Album | That album's accent |
| Playlist | The playing album's accent, including while paused |
| Artist | The artist's own Segno accent (`AccentResolver.showArtist`), worn like an album page's |
| Now Playing, mini player, queue sheet | **Playback** accent, also when the mini player sits on top of another album's page (the mini player sets its own colour scope) |
| Rating badge on a tile (Home, Search, Albums tab, artist page) | The accent of the view it is shown in: the playing colour on Home, the library tabs, Search and the playlist page, the artist colour on the artist page (its Timeline cover badges), the album's own colour on an album page. One shared helper decides it; never the tile's own cover colour |
| Search, Settings, the Albums, Playlists and Artists tabs | Home's calm backdrop (playback accent: the playing album's faint cover and one corner light), one shared layer; the pinned header bands replay the same pixels. Rows stay neutral |
| Waiting state | Neutral (white), never an accent |
| Notification, lock screen, Android Auto | System media controls. The app does not theme them (Auto: requirements §3) |

### 3.4 Grey accents (neutral and tintedNeutral)

Dark and monochrome covers produce a grey accent. The UI then **turns graphite**, and nothing invents a hue:
- `page` becomes a graphite, the glow a soft grey, and `accentText` silver (L 0.77).
- `fill` switches to Segno's luminous silver `raw` (L 0.88), with a black 82 % icon (about 14.6:1).
- `tintedNeutral` keeps its slight warmth or coolness through the same formulas (chroma is capped, never boosted).
- The cover stays the most colourful object on screen.

### 3.5 Brand fallback

- **No artwork** (no cover, a 404, or decoding failed): the brand fallback `#2B7A82` (`accents.fallback`), treated as chromatic. The cover becomes the **placeholder cover** (§5.4).
- **Segno returns the fallback** (artwork without a usable colour family): the real artwork is shown with accent `#2B7A82`.

### 3.6 Accent change

All derived roles animate from one `Animatable` with an explicit sRGB lerp (`AccentState`), 450 ms standard. Read them in draw lambdas (`drawBehind`, `graphicsLayer`) to avoid recomposition. The Mac uses 850 ms; on a phone, a track skip has to feel immediate. See motion M6.

---

## 4. Typography, spacing, shape, elevation

Family: **Google Sans Flex**, bundled (no downloadable fonts). Fallbacks are Roboto Flex, then Roboto. Durations and counts use tabular figures (`fontFeatureSettings = "tnum"`). The type roles (sizes, weights, tracking, ink) are in `docs/design-language.md` §1 and §2; this spec names a role where it matters.

- **Spacing:** 4 dp grid. Gutter 16 (20 on full-bleed screens), shelf gap 12, section gap 30 (Home's `SECTION_GAP`), list inset 8 + 12.
- **Radii:**
  - framed art (`FramedArt`): 12 for large covers and 8 for small ones, with a hairline and a contact shadow; sleeve 0; row highlight 10;
  - dock and mini player 24 (its cover 8); banner 16; Up next peek 20; sheet top 28; chip 8; text field 6;
  - pills, buttons and the nav indicator fully rounded;
  - play buttons morph from circle (paused) to a squircle (album 22, Now Playing 28) while playing.
- **Elevation** (dark-only, so shadows rather than tonal elevation):
  - dock: elevation 10 and a 6 % hairline;
  - play button: y 10, blur 24, black 40 %;
  - sheets: flat `#131518` with the stock handle and Material's 32 % scrim;
  - dragged row: y 8, blur 22, black 55 %, lifted 4 dp, scale 1.03, `#24272C`.
  - Shelf tiles use the framed-art hairline and contact shadow.

---

## 5. Components

### 5.1 Mini player
- The mini player is a fused 56 dp row on top of the 52 dp navigation row inside the dock (radius 24, `surfaceTint` of the playback accent, shadow and hairline per §4).
- Contents, left to right:
  - cover 40 dp, radius 8;
  - the text column: title in the `body` role (14/400) and artist in text2, each 1 line with ellipsis;
  - play/pause 48 dp;
  - next 48 dp, with 4 dp end padding.
- **Progress:** a 2.5 dp line on the bottom edge, inset 14 dp, track white 12 %, fill `accent.raw`. The position is read about once a second while playing.
- **Gestures:**
  - tap or swipe up expands it (M1);
  - long-press opens the queue sheet directly;
  - a horizontal swipe skips tracks (toward the start edge is next, as the Now Playing sleeve pager pages).
- **States:**
  - playing/paused: icon swap only (150 ms crossfade);
  - buffering longer than 300 ms: a 2 dp `CircularProgressIndicator` ring around the play icon, in `accentText`;
  - **waiting for connection:** the subtitle becomes "Waiting for connection" in `accent.text`, and a 36 dp ring runs around Play;
  - track error: the subtitle becomes "Can't play this track" in `onSurfaceVariant`;
  - another device plays the live queue: the artist line starts with that device's kind icon and name ("Mac · Orchard Street Trio"), "<device> · paused", or "<device> · last seen" when contact is lost; Previous, Next and the swipe still act on the live queue;
  - empty queue: the mini player is removed (the bottom stack shrinks, 300 ms).
- TalkBack: "Now playing: {title} by {artist}", double-tap label "Open player", long-press label "Open queue".

### 5.2 Track row (album, playlist)
- 48 dp tall, or 56 dp two-line when a per-track credit differs from the album artist ("feat. …" in 12.5 text2). Inset 8, padding 4 start / 12 end.
- Columns:
  - number: 28 dp right-aligned, 13 sp text3 tabular;
  - 10 dp gap;
  - title 15/19;
  - duration 13 text3 tabular;
  - a visible ⋮ (`MoreVert`) button that opens the row menu.
- **Playing row:** white 7 % background, radius 10. The number becomes a 16 dp speaker icon, and title and number turn `accentText`. No animated EQ (nothing idle moves).
- Tap plays from that track. The ⋮ button opens the row menu: Play next, Add to queue, Go to artist. Tracks have no rating: nothing rates a track and nothing shows a track's own rating.

### 5.3 Shelf tile and rating badge
- Tile widths come from `HomeLayout` (they follow the window width). The cover is framed art (radius 12, hairline, contact shadow); title in `body.strong`, 8 dp below; subtitle 12.5 text2.
- **Rating badge:** top-right inset 7 dp, 22 dp tall, radius 11, padding 6. A 10 dp star plus the album rating (1–5), 12 sp/700 white, on the view's `accent` at 35 % over `#0E0E10` at 86 %, with a white 8 % inner hairline. Hidden when the rating is 0.
  - **Sizes, one badge:** Large (covers >= 140 dp: Home, Albums tab) as above; Medium (72–139 dp: artist Timeline) 18 dp tall, 10.5 sp, 9 dp star, 5 dp inset, radius 9; Small (<= 64 dp: Search album rows) 14 dp tall, 9 sp bold, 7 dp star, 3 dp inset, radius 7. The number follows the font scale; TalkBack reads "Rated n of 5".
- An album with an open resume point shows a small progress pie on its cover in Home's Recently Played block.
- Playlist tiles show the cover Segno serves for the playlist (`playlist.coverArt`).

### 5.4 Placeholder cover
A barred monogram in warm amber tones on an espresso ground (`#211F1C`), scaled to the cover's size. It is used wherever a cover is missing; the accent is then `brandFallback`.

### 5.4a Cover sizes
Covers come in three size classes, each the smallest Segno rendition (`GET /server` `covers.sizes`) at least its wanted
edge, WebP only: **small** (192: every row, sheet header, mini player, Up next, queue rows and heads, the queue-list
strip, search, playlists, artist avatars, mosaic cells, the Home atmosphere), **medium** (472: Home shelves, the Albums
grid, the artist Timeline, Android Auto browse) and **large** (1440: the Now Playing sleeve, the album header, the artist
banner, the session cover for the notification, lock screen and Auto Now Playing). Large covers decode at most at the
screen width; one bitmap per cover and class is shared by all elements of that class. Where this spec says 472 px or
1440 px for an element, read its class.

### 5.5 Banners
`surface2`, radius 16, padding 12/14, a 1 dp outline, 20 dp leading icon, title 13/600, body 12 text2, and an optional trailing text button. Banners expand in with M10.
The signed-out banner over the shell (after "Not now" on the re-login sheet, §12.2) is a plain row: "Signed out · Sign in" with a Sign in text button that opens the sheet again.

### 5.6 Sheets
M3 `ModalBottomSheet`: top radius 28, the stock drag handle, Material's 32 % scrim and a flat `sheet` (`#131518`) background. It respects the IME and navigation-bar insets.

---

## 6. Home

Wide layouts: `docs/wide-layouts.md` §6 (sizes come from `HomeLayout` and the width each shelf is measured at).

**Backdrop** (`HomeAtmosphere`, a quiet version of the Mac's artwork treatment): base, then the playback cover (small class) blurred by 44 dp with saturation 0.6 and opacity 0.12, one accent corner glow (`backdrop` at `homeGlow`), and a bottom fade to `base` that is complete at 78 % of the height. There is no vignette and no title scrim. The blur is a `RenderEffect` on a static layer; the bitmap is the shared small-class bitmap of the cover. When the playback cover changes, `Crossfade(450 ms)` swaps the backdrop.

The backdrop is a fixed layer behind the scrolling list and does not move with scroll.

**Layout (phone portrait):**

| Element | Notes |
|---|---|
| Title row | "Home" (`appbar`, margin 16). At the right: the DJ button, then the Queues button (below) |
| **Recently Played** (the lead block) | The heading "RECENTLY PLAYED" (caps, opens the full list). Page 1 is the **lead tile** (the newest Recently Played album that is not playing; `2 × tile + 12` wide) with two rows of the **wall** beside it; every later page is a full grid at the same tile size. The playing album is left out (it has the mini player and Best New). The shelf pages by whole pages with a dot per page |
| **New in Library** | Captioned covers (title, artist), one row a page, whole pages |
| **Best New** | Albums rated 4 or 5, in Segno's `releaseKey` order, two rows a page. Hidden when empty |
| **Playlists** | Rows with the playlist cover Segno serves (§5.3), two columns of three rows on wide content, else one column of four |
| Settings footer | A hairline, then a full-width row: gear, "Settings", chevron (24 dp inset in portrait) |

- Shelves hide when empty. Each heading, and its chevron, opens the full list. Sizes, columns and margins are `HomeLayout`'s; gaps never stretch and a cover is never cut. Between sections: 30 dp.
- **Loading:** from the index, there is no visible loading state. On first launch before the first snapshot, show the title and a delayed progress line.
- **Empty library:** "Your library is empty", "The server hasn't indexed any albums yet." Offline with nothing kept: "No saved music yet", "Albums you play or prefer offline show here."
- **Error** (no index, server error): "Couldn't load Home" with Retry.
- **Offline:** Home is drawn from the music on the phone (partial albums say "7 of 12" under the cover) and tiles stay tappable.
- **DJs (when `features` lists `autodj`):** a radio button (48 dp, TalkBack "DJs") sits at the right of the title row and opens the DJs sheet: title "DJs", the line "Segno picks one album at a time", then the server's DJs in its order as rows of at least 64 dp (a plain 24 dp icon, name 16/600, description 12.5 text2 one line, album count 12 text3); the running one has an `accentText` check and name. Tapping a row starts that DJ and closes the sheet. While a DJ feeds the queue (playing or paused) the button is a 40 dp pill (`accent.wash`, radius 20) with the radio icon and the DJ's name. Unreachable: rows at 42 % with "Needs the server". Without `autodj` Home has no DJ button.
- **Every DJ keeps its place** (`autodj` 5, BP-CONN-34): a tap on a row is always a start of that DJ (`load {stationId}`), and Segno continues the DJ's own queue where it was, also one another device plays or left. Rows carry no device hint; the output chip says where the audio is.
- **Queues button:** with `queues` 3 and a Segno device, a Queues button beside the DJ button opens the Queues sheet (§10).

---

## 7. Album

The full-bleed sleeve with a list and actions below it.

| y (dp) | Element |
|---|---|
| 0–width (0–360) | **Sleeve:** the cover, full-bleed and square (width × width), under the status bar, `ContentScale.Crop` (it is square anyway). Top scrim 104 dp (black 55 % → 0) for the status bar and buttons. **Bottom fade only 72 dp** (→ `page`), so cover typography stays intact. The large (1440) image is the sleeve; the cover is not a shared element between pages |
| 24–80 | Overlay bar: back (glass 40 dp, 48 target) at x 4, overflow at the right (opens the album's action sheet: rating, play actions including Play next and Add to queue, Add to playlist, Prefer offline, Go to artist) |
| 328–392 | **Play button** 64 dp, `fill`/`onAccent`, right 16, centred on the sleeve's bottom edge (top = width − 32). A circle with a play icon (30) when this album isn't playing; a squircle (radius 22) with a pause icon while it plays (M8). |
| 368–398 | Title: albumTitle, x 20, end padding 96 (clears the play button), 1 line with ellipsis |
| 402–423 | Artist link (artistLink, `accentText`), opens the Artist page. A compilation shows "Various Artists" (no link) |
| 426–442 | Meta (`detail.header`, text2): "2026 · 12 songs · 30m", then the album rating: stars 14 `accentText`. Tapping the stars opens a floating rating pill (1–5, clear) |
| 498– | The track list (§5.2). Multi-disc: a disc header 12 sp caps text3 with a disc icon, "DISC 1" and its counts, 14 dp top padding. An album with an open resume point (`idx_resume`) turns the play button into **Continue**: it resumes at that song and position, and the action sheet offers Resume album and Play from start |

- About 3 track rows are visible above the bottom stack at 808 dp.
- **Collapsing:** the sleeve scrolls at 1:1 (no parallax). When the title scrolls under the top bar, a pinned 56 dp bar fades in over 150 ms: an opaque `page` background, the title at 18/700 on one line, a 40 dp Play button, and the back and overflow buttons switch from glass to plain.
- **Page:** the page-dye gradient (§3.2) is behind everything.

**States:**
- **loading:** the sleeve shows the medium (472) cover from cache (already decoded for the tile) and upgrades to the large (1440) one with a 150 ms crossfade. Rows show 6 placeholders.
- **no artwork:** the placeholder sleeve and the fallback accent.
- **error:** the track area shows "Couldn't load songs" with Retry; the sleeve and title from the index stay.
- **offline:**
  - the global offline line (§13) shows; a partial album says "7 of 12" in the meta line;
  - uncached rows are dimmed to 38 % and not playable; cached rows look as usual;
  - tapping an uncached row shows the snackbar "Not saved offline".
- **empty album:** "No songs".

---

### 7.1 Playlist

- ≥3 consecutive tracks with the same normalized album ID form an album group, whatever their track order. Shorter runs remain individual tracks.
- Show Shuffle whenever there are at least two units (album groups + singles), including mixed playlists and multiple album groups. Hide it for zero or one unit. Group shuffle preserves the order inside every album group.
- Playlist colour follows the playing album. The cover is the one Segno serves for the playlist (`playlist.coverArt`).

---

## 8. Artist

The Stage: a banner with the artist's photo, the name, then the discography as a **Timeline** of releases, oldest or newest first. Covers lead and every row has the same shape for one release or many.

- **Banner:** the artist photo, `ContentScale.Crop` biased to the top third, fading into the page. Without a photo, the initials monogram on a neutral tile (no accent). Glass back and overflow buttons (40 dp visible, 48 dp target) sit over the banner until the title scrolls away; then a pinned bar takes over: page colour, a 1 dp rule at its foot, a 32 dp avatar, the name 18/700, Back and the overflow (150 ms fade).
- **Name and meta:** the name in the `display.artist` role (one line, fit to width), then the meta line (releases · years · genre) in `detail.header`. A wide window frames a square photo at the start instead of the banner (`docs/wide-layouts.md` §4).
- **Overflow:** opens the artist action sheet: Play, Play newest, Play best, Add to queue. For a single release the entries stay but are disabled where they would repeat each other.
- **Accent:** the artist's own Segno accent, worn like an album page's (§3.3).
- **Discography:** a caps heading "DISCOGRAPHY 7" (the count of the artist's own releases, quaternary ink) with the sort control **Oldest first** / **Newest first** (white, no accent, 48 dp tall; the choice is remembered app-wide). When the releases span more than one release type, each type gets its own caps heading and count.
- **Timeline row:** a 46 dp year column (`year` role in `accentText`, shown only on the first row of a year), a 112 dp medium cover with the Medium rating badge (§5.3), and a text column centred on the cover: the title (`item` role, up to two lines) and a meta line "{type} · 52m" (12.5 text2, tabular; "{artist} · " first for appearances). Tap opens the Album. Long-press opens the album action sheet.
- **Ordering:** by year, then by release date, then by title. Releases without a year go last.
- **Appears on:** after the discography, a caps heading "APPEARS ON" and rows of the same shape for compilations and other artists' albums where this artist has a per-track credit, with the album artist in the meta line.
- **States:**
  - **loading:** placeholder rows (`surface2`, final radii);
  - **no albums:** "No albums by this artist in your library";
  - **error:** "Couldn't load artist" with Retry; offline and not saved: "You're offline and this artist isn't saved.";
  - **offline:** only the albums with cached tracks are listed (from the index); a page that cannot load says "Not saved offline".

---

## 9. Now Playing (player layer)

| y (dp, 808 tall) | Element |
|---|---|
| 0–width | **Sleeve** (as on Album): top scrim 104, bottom fade → `page`. **Horizontal swipe** on the sleeve skips tracks (a `HorizontalPager` over previous/current/next with `beyondViewportPageCount = 1`; M7) |
| 24–80 | Collapse chevron (glass, 28 icon) at the left, a glass **Open queue** button at the right. There is no "Playing from" title: the sleeve already says it |
| 372–403 | Title: nowPlayingTitle, x 20/20, 1 line with ellipsis (TalkBack reads it in full) |
| 406–427 | `{artist}` artistLink (`accentText`, opens Artist) + " · {album}" text2 (opens Album), 1 line |
| 434–460 | Album rating stars 18 (tap to rate; they rate the album) + format chip (32 dp, white 75 % on white 8 %, no accent, 12 sp): the playing file's format, "FLAC 24/96", "MP3 320" or "Opus 128", plus a cloud while it streams  |
| 476–516 | **Bar seek** (the Segno bars): 44 bars of 4 dp across the 320 dp width, heights 8–34 dp resampled from Segno's waveform peaks for the song (`api-v1.md` §6.6; a waveform is never computed on the phone). Until the peaks are ready, the bars show a still, wavy placeholder line (not animated); the line is dim and touch-disabled while the track is not seekable. The peaks unfold from the playhead over 800 ms, linear (also for a stored waveform, once per track). Elapsed bars `accent.raw`, the rest white 22 %. The head is a plain 6 × 38 white bar. Drawn in one `Canvas`; the touch area is the full 48 dp row. Drag to scrub (bars update live, audio seeks on release); tap seeks |
| 522–538 | Times 12.5/500 text2 tabular: elapsed left, the track's length right ("6:53", as the Mac) |
| 600–684 | **Transport** (x 16 to width − 16, space-between): shuffle 48 (icon 24), previous 56 (icon 38), **play/pause 84** (`fill`, icon 38; circle when paused, squircle radius 28 when playing, M8), next 56, repeat 48 (off / all / one). Repeat, when on, uses `accentText` plus a 4 dp dot under the icon; shuffle is a one-shot (`SHUFFLE_REMAINING`) that shuffles the rest of the queue; inactive icons use text2 |
| 716–776 | **Up next peek**: inset 12, 60 tall, radius 20, white 7 %. Cover 40 (radius 10), kicker "UP NEXT" text3, title 14.5/650, and a queue icon. Tap it or swipe up on the page to open the queue sheet |

- **Page:** page dye + glow. No blur and no backdrop image: the sleeve is the atmosphere.
- **Other heights:** taller windows put the extra height in a weighted spacer between the times and the transport. For windows shorter than 760 dp, the sleeve height is min(width, height − 448), and the cover is centre-cropped only in that case.

**States:**
- **Playing / paused:** the play-button morph.
- **Buffering** (> 300 ms): a 3 dp ring spinner around the play button, in `accentText`.
- **Waiting for connection:**
  - the rating row is replaced by a neutral banner (white 7 %, one line): "Waiting for connection · Retrying in 12 s", which opens on tap to the explanation: "“{title}” isn't saved yet. Segno keeps the current track and the next 4 cached; this one wasn't downloaded before the connection dropped. Playback resumes on its own when the server answers." The countdown is the real backoff (1, 2, 4, 8, 16, 30 s) and ticks every second in tabular figures. The timed probes last 10 minutes; after that only Play, Retry or a network change probes again;
  - the bars are dimmed to 50 % at position 0;
  - the play button keeps its `fill`.
- **Track error** (NotFound, Decode, 4xx): the banner shows "Can't play this track" in danger, with the reason ("File not found on the server") and a **Skip** button. Playback stops (macOS parity: no silent skip).
- **Token refused:** playback stops (§12.2).
- **Empty queue:** the layer cannot open (there is no mini player).

- **Another device (Segno Connect):** the output chip is always tappable and opens the "Play on" sheet. While this phone plays it shows the playing file's format (with a cloud while it streams); while another device plays it shows that device's kind icon and name, after a dot (`raw` with a glow while it plays, white 38 % paused, a ring when contact is lost). The chip is neutral (white 75 % on white 8 %, no accent). TalkBack says "Playing on Mac" or "Paused on Mac · 5 min ago" (times from server times only). Previous, Next, the bars and tap-to-jump in the queue stay active: every control acts on the live queue, and Play follows the live queue's rules (requirements §2a). The mini player's artist line shows the same words after the device's icon (§5.1).
- **DJ:** while a DJ feeds the queue, the dislike (thumb down) takes shuffle's place and Skip album (fast forward) repeat's: same 48 dp buttons, same text2 tint, no labels; both stay enabled while a DJ runs (the dislike is off offline, and absent below `autodj` 3). The Up next pill ends with a neutral tag instead of the queue icon: radio icon 14 and the DJ's name, styled like the format chip (white 8 %, text2, no accent); the pill still opens the queue, the top-right button is unchanged. Snackbars here: "“Album” won't play on Liked" with Undo (4 s or until the next track change), "Could not skip album", "Could not dislike Album". Skip album shows no snackbar of its own. A plain queue shows shuffle and repeat.

**Grey accent:** see §3.4. The play button is silver with a dark icon, and the bars are silver.

**Predictive back and gestures:** back (gesture, button or chevron) collapses to the mini player (M2). Swiping down from the top half collapses with velocity. TalkBack: the seek is a `Modifier.semantics { progressBarRangeInfo; setProgress }` slider, "Seek, 1:06 of 2:53", stepping 5 s.

---

## 10. Queue sheet

The queue shows every track, uncluttered.

- **Opens from:** the Up next peek, swiping up on Now Playing, or long-pressing the mini player. `ModalBottomSheet`, skip partially expanded, with the sleeve visible above the scrim.
- **Top:** “Queue”, then count · time · N on this phone · cache progress. One overflow contains Collapse all / Expand all albums, Save as playlist, Cache queue ahead (any network, no confirmation; it waits only when there is no network) and New queue (neutral, greyed out while the queue is empty; under Segno Connect a new empty live queue, the old one stays in the Queues list, no Undo; a local clear keeps its Undo). No close button.
- **Content:** albums start expanded. A tap on an album header collapses or expands it (with a chevron), and the overflow collapses or expands all; collapsed rows are hidden. Played tracks are not dimmed. On opening, place the current row about one third down the viewport; a "Return to playing track" button shows while the current row is under 55 % visible. No NEXT/THEN.
- **Grouping** (BP-Q-07): ≥3 consecutive tracks with the same normalized album ID form an album block, whatever their track order (`TrackListPresentation.queueGroups`, the same rule as the playlist page). Pairs and single songs are plain rows. The split stage's Up next and Now Playing's album stars follow the same groups. Playback continuity and ReplayGain still treat consecutive album neighbours as a sequence. Header: cover, album title, “artist · year · duration”; a tap collapses or expands the album. Quiet tinted card with 20 dp gutters and internal padding; disc headers show in multi-disc runs.
- **Rows:** album rows show disc-aware number (multi-disc runs only), title and quiet duration; no artist line. Plain rows show cover, title, “artist · album” and duration. The current row shows an accent speaker and accent title, with no fill. No menus, grips or cached checkmarks.
- **Reorder:** long-press anywhere on a row; lift haptic, scale 1.03, 8 dp shadow, animated neighbours and a 2 dp accent insertion line. A frame loop continuously auto-scrolls near either edge even with a stationary finger. Release commits one move; cancellation restores the original queue. A header lifts the whole run as a compact cover/title/count card and drops only at group boundaries; the held album leaves a 35 % ghost in its place while it is held. Auto-scroll runs only while the finger is inside a 64 dp edge zone, in that edge's direction, and the first visible row stays put when the insertion slot moves (rows between it and the slot shift with the neighbour animation); an album picked up at the end of the queue does not move the rows on screen either. Single-track drops inside albums split runs; matching neighbours regroup.
- **Surfaces:** rows and headers have opaque sheet-colour backgrounds; spacing is internal padding, never gaps. Dim only contents. The lifted card has its own opaque surface above neighbours. Animated placement must never reveal the backdrop; verify drag in a slow-motion device recording.
- **Remove:** swipe left on a track or album header, with a danger background and Remove label; Undo snackbar. No per-row menu.
- **TalkBack:** rows and headers carry their labels; there are no TalkBack album moves.
- **DJ queue:** a DJ's queue looks and is edited like any queue (the current and the next album, nothing about refill): swipe, drag, Add to queue and Play next work, and Segno adds the DJ's next album when an edit leaves the playing album last (BP-CONN-40). Shuffle and Repeat stay off on a DJ queue.
- **Queues list:** with `queues` 3 and a Segno device, the Home bar's Queues button opens the Queues list in a sheet of its own (it is not part of the Now Playing queue sheet). Header "Queues", line "Last played first · tap one to play it here" (12.5 text2). Rows in Segno's order (last played first, DJ queues left out): the album the queue resumes in, or the queue's name for one loaded from a playlist (BP-Q-04) (15/600; `accentText` and a check for the current one), a decorative strip of 26 dp covers, one per album run (the album run rule, api-v1 §7.9.15: Segno's block and single-song runs of one album join; the title follows the same runs) (radius 4; played ones at 38 %, the resume cover ringed), and one line (12.5 text2): "17 songs · Playing on this phone", "Playing on Mac · 31 songs", "48 songs · Mac · 2 hours ago", "11 songs · This phone · yesterday", "19 songs · Finished on Mac" (row at 50 %). A tap opens the queue here (a strip cover: from that album); while it runs the row shows a spinner. Failed: "Could not open the queue". The last row, **New queue**, starts an empty live queue (greyed out while the live queue is empty). Offline: a banner "Offline · the current queue keeps playing" / "The other queues need the server. Listed as of 12 min ago." (the last list read in this run of the app, kept in memory), other rows at 42 % without "Playing on"; a tap says "Needs the server".
- **States:** empty shows “Queue is empty” / “Play an album or a song to start”. Offline only, uncached rows are dimmed with a hollow circle, plus the offline availability banner. Cache progress stays in the top subline; a queue download that waits for the network shows "Waiting for a network". Playlist save/error dialogs and snackbars retain their existing behavior.

---

## 11. Search

Search uses a plain top text field.

- **Search field:** an `OutlinedTextField` (single line), 16 dp margins. Leading search icon; trailing clear icon when there is text. The Search tab focuses it and opens the IME. Queries are debounced by 250 ms and use the server's `GET /search`.
- **Results** in sections, each with a headline:
  - **Artists:** a `LazyRow` of 80 dp circles + name 13/600;
  - **Albums:** rows of 72 dp with cover 56 (radius 8) and the Small rating badge, title 16/600, and "{type} · {artist} · {year}" (type from `ReleaseTypeLabel`, "Album" by default);
  - **Songs:** rows of 56 dp with cover 40 (radius 4) and never a badge, the title 15/400, "{artist credit} · {album}" with "feat. …" kept, and the duration at the right edge (13, text2). Tap plays the song; long-press opens Play next / Add to queue.
  - **Section headings** ("Artists", "Albums", "Songs") stay pinned at the top of the results while their section scrolls under them, on a band of Home's calm backdrop (the shared layer replayed at the heading's position; no new colour).
- Matching text is highlighted in `accentText` 700.
- **States:**
  - **empty query:** the hint "Search artists, albums and songs" (no history);
  - **loading:** the previous results stay visible and a 2 dp progress shows under the bar after 300 ms;
  - **no results:** "No results for “xyz”";
  - **error:** "Search failed" with Retry;
  - **offline:** search runs locally over the music on the phone, labelled "Saved music" (§16).

---

## 12. Sign-in and re-login

### 12.1 Sign-in screen
Shown when no account is stored, after Sign out, and when a restored account belongs to another server.
- Full screen on `base` with Home's corner glow (§3.2 glow, the brand cyan at 30 %), no artwork. No nav bar and no mini player.
- Top: the app icon's glyph with its own gradient (184 dp tall, 48 dp below the status bar; below 760 dp of screen height it shrinks, to at least 96 dp, and the bottom gap under Sign in is 32 dp instead of 64), the wordmark (`loginWordmark`) and the tagline "Your music library, artwork first." (15/20 text2), left-aligned at 20 dp. No footer text.
- The form is anchored to the bottom with a flexible gap above Server, so inline errors grow upward and Sign in never moves. Three see-through fields (white 6 % with a 1 dp white 6 % hairline, radius 16, at least 60 dp tall so they grow with the font, kicker labels, 12 dp apart): **Server** (URL keyboard, no scheme needed), **Username**, **Password** (eye toggle, IME Done). Focus: cyan 12 % fill, 2 dp `accentText` ring, label, icon and caret in `accentText`.
- **Server address:** checked when Sign in is pressed, never while typing. A typed `scheme://` is used as it is. Without one, an unauthenticated `GET /api/v1/health` (api-v1 §3.6, no credentials) tries `https://` first; when https cannot connect (refused, timed out, or another TLS failure without a certificate problem) it tries `http://` on the same host and port and uses it only when a Segno server answers there. A certificate this phone does not trust, or any https answer, never falls back to http. The check follows no redirects; authenticated requests (API, artwork, streams) follow only same-host redirects that never step from https to http, and the sign-in itself never to another port of the same scheme (an http server upgrading to https is then stored as https). A prefilled recent server shows its scheme dimmed in the field's prefix slot.
- **Recent servers:** up to 5 resolved URLs (no names, no passwords), newest first, in the normal app settings; a dropdown under Server while it is focused; the field is prefilled with the last one; × forgets one (48 dp target).
- **Autofill:** Username and Password carry autofill content types; a successful sign-in commits the autofill session so password managers offer to save.
- **Sign in:** a full-width 56 dp pill in `fill` `#2B7A82` with a white label and a chevron. It sends `POST /api/v1/auth/login` (api-v1 §3.1) with the device id of this install and account (the first account gets the install's id, every other account its own; BP-AUTH-08); the stored device id is the one in the answer. When Segno has that id under another account (`400 invalid_request` on `device.id`), the user name field says "Segno has this phone under another account. Remove the phone on Segno's Devices page, then try again."
- **No encryption:** for a plain-http address (resolved, or typed `http://`) the user has not agreed to, the first press of Sign in (or Done) sends nothing: a notice grows in above Sign in like an error line (200 ms, the form grows upward, Sign in stays put, the keyboard stays): open lock in `caution` `#F2C46B`, "**No encryption.** Your password is sent unencrypted, and others on this network could read it." (13/18 text2, glass card amber 8 % with a 1 dp amber 32 % ring, radius 14), a polite live region ("Not signed in yet. <host> has no encryption. …"). The pill becomes "Sign in anyway" with an open lock (TalkBack "Sign in anyway, without encryption"); presses and Done within 600 ms of the notice are ignored. Editing Server removes the notice and the consent. The agreement is kept per address (host and port of the http URL) on screen, and stored when that sign-in succeeds; later sign-ins on that screen do not ask. A sign-in that ends on https (also after the server redirected) forgets the agreements for that host. The re-login sheet for an http address always shows the notice after the first press and signs in with the second. × in Recent servers forgets it, signing out keeps it. While Sign in checks the server address, the spinner's description is "Checking server" (then "Signing in"). With the keyboard up and no room, the page scrolls so Sign in sits 16 dp above the keyboard with the notice above it. At rest, a form that grows taller than the page (the notice, an error line, large fonts) moves the page up so Sign in stays put: the logo shrinks from its top by what is missing (to 96 dp), beyond that the brand takes its keyboard lockup (or fades), in 200 ms; never further than keeps Server 16 dp under the status bar.
- **Keyboard ("Lockup"):** the keyboard's own inset animation is the clock: one progress value 0→1 from `WindowInsets.ime` / `imeAnimationSource` / `imeAnimationTarget`, applied as graphicsLayer transforms on the rest frame (no relayout per frame, no scroll afterwards). The window never pans or resizes. The form lifts linearly so Sign in ends 16 dp above the keyboard; the logo shrinks from 184 to 64 dp and docks 20 dp from the left (progress 0–0.8), the wordmark shrinks from 46 to 36 sp, 12 dp right of the logo on its centre line (0.1–1), centred in the space between the status bar and Server; the tagline moves with it and fades (0–0.45). A 48 dp lockup when the 64 dp one has no room (200 % font); without room the brand rises a little and fades. When the form does not fit above the keyboard, the lift is a scroll (driven by the same progress, draggable) that brings the focused field 16 dp below the status bar, under a status-bar fade; a focus change then shifts in 250 ms standard, otherwise only the ring moves (150 ms). A keyboard height change while open moves only the form; a keyboard that jumps is eased over 250 ms standard. Recent servers open 150 ms after the keyboard has settled. When the keyboard is really hidden (the IME window, not just its inset: floating and stylus keyboards keep focus) focus is cleared and the page returns to the rest frame; a tap on the background closes it. The logo's drop shadow is a pre-rendered bitmap, not a live blur. "Remove animations" shows the end frames at once.
- While signing in, the button shows a 20 dp spinner; the fields keep focus and the keyboard but take no input (text dimmed; accessibility reads them as unavailable), and the spinner is a polite live region ("Signing in"). On a wrong password, Password is focused with its text selected. Errors grow the form upward in 200 ms. There is no full-screen spinner.
- **Errors** appear inline under the relevant field in danger 12 sp, and the field turns danger:
  - "That doesn't look like a server address.";
  - "Can't reach the server. Check the address and your network." (on Server);
  - "The server's certificate isn't trusted." / "Couldn't set up a secure connection to the server." (on Server);
  - "This Segno is too old for this app. Update Segno and try again." (on Server);
  - "Username or password is wrong." (on Password);
  - "Too many failed sign-ins. Try again in {n} minutes." (on Password) when Segno answers `429 rate_limited`; `Retry-After` gives the wait, rounded up to whole minutes ("in a minute" under 61 s); without it, "Too many failed sign-ins. Wait a few minutes, then try again.";
  - "Couldn't sign in. Check the server and try again." for any other answer.
- Credentials go to Keystore-backed storage and are never logged or displayed.
- **Another account:** a verified sign-in to another server or as another user deletes the offline storage of every other account first (OF-1e); the same account keeps it.

### 12.2 Re-login sheet
- **Trigger:** `401` for the stored token (password changed, device removed in Segno). The app stays where it is, on the snapshot; playback stops. Nothing navigates away.
- **Sheet:**
  - header gradient from the login cyan `surfaceTint` `#19272B` to `sheet` at 220 dp, always (never the playback accent);
  - kicker "SIGN IN AGAIN" in `accentText`, title "The server needs your password again" 22/700;
  - body "The sign-in for **{user}** on **{host}** no longer works. Maybe the password was changed on the server." (host only, no path or credentials);
  - a read-only "Signed in as" row ("{user} · {host}") with a "Change" text button, then the Password field, focused, with the IME open; laid out in flow, so larger text pushes the fields down instead of overlapping;
  - a full-width **Sign in** pill (as in 12.1);
  - a text button **Not now · keep browsing**.
- **"Not now":** the sheet closes, and the banner "Signed out · Sign in" with a Sign in button stays over the shell until the user signs in.
- **"Change":** a sign-out with the confirmation dialog (12.3), then the sign-in screen.
- **Errors** appear inline as in 12.1.

### 12.3 Sign out
- **Settings → Account:** server and user as plain text, then a **Sign out** row ("Music on this phone stays").
- The confirmation dialog says "Signing out clears the saved login. Cached music stays on this phone.", plus, when music is kept offline and Kept is "As long as possible", "Music you prefer offline is removed if you then sign in to a different server or as a different user.", and, while the server is unreachable, "The server can't be reached right now. You can sign in again only once it's reachable."
- Signing out deletes the stored login and the account's own queue copy; offline music stays until another account signs in.

---

## 13. Offline (cross-screen)

Driven by `NetworkMonitor` and `ConnectivityRecovery`.

| Where | What the user sees |
|---|---|
| Home | Drawn from the music on the phone; partial albums say "7 of 12" under the cover. Tiles stay tappable |
| Album, Playlist | The global offline line (below the page); a partial album says "{n} of {m}" in its meta line. Uncached rows are dimmed (38 %) and not playable (snackbar "Not saved offline") |
| Now Playing | The **waiting for connection** banner with a **live retry countdown** that opens to the cached/uncached explanation (§9) |
| Mini player | Subtitle "Waiting for connection" in `accent.text`, with a ring around Play |
| Queue | Uncached rows dimmed with `cloud_off`; banner "Offline · {n} saved tracks will play" |
| Search | Local search over the saved music, labelled "Saved music" |
| Offline line | One 28 dp line above the dock: "Offline · saved music"; while the server is unreachable (not chosen offline) "Server unreachable" with "Show saved music"; after reconnecting, "Back online · updating" until the sync is done |
| Recovery | Banners collapse (M10). Playback resumes on its own if `autoResume` |

The copy is plain, never blames the user, and never shows an error code. The countdown text is announced to TalkBack only when the state changes (not every second).

---

## 14. Motion spec

The easing curves are the M3 cubic beziers: emphasizedDecelerate `(0.05, 0.7, 0.1, 1)`, standard `(0.2, 0, 0, 1)`, standardDecelerate `(0, 0, 0, 1)`, as `CubicBezierEasing`. Gesture releases use **springs without overshoot**:
- `settle`: dampingRatio 1.0, stiffness 500;
- `pager`: 1.0 / 400.

They carry the finger's velocity. Only transforms, clip and alpha are animated (no layout passes). Accent colours are read in the draw phase. There are no reduced-motion variants: the app always runs its normal motion; Compose's own animations follow the system animator scale.

| # | Transition | Duration / easing | Shared elements and choreography |
|---|---|---|---|
| **M1** | **Mini player → Now Playing** (tap, or drag up) | Tap: 450 ms emphasizedDecelerate. Drag: the container follows the finger 1:1 (progress = drag / (miniTop)). On release, it expands if the velocity is above 1 000 dp/s up or progress > 0.35, otherwise it collapses, using the `settle` spring | **Container transform** (`PlayerLayer`, custom `Animatable`): the mini row's bounds become the full window (radius 0). The container colour goes from `surfaceTint` to the page dye (fading in 0→100 % over progress 0–0.6). **Cover:** the mini cover's rect grows into the sleeve (0, 0, width) with its radius going to 0. The sleeve's top scrim and bottom fade fade in over the last 30 %. Mini player text and buttons fade out in the first 20 % (100 ms). Now Playing content (title through Up next) rises 160 → 0 dp and fades in over progress 0.25–1.0. The **nav bar** translates down by its full height over progress 0–0.5. Status bar icons stay light |
| **M2** | **Now Playing → mini player** (chevron, swipe down, back commit) | 350 ms standard (swipe: the `settle` spring) | M1 in reverse: content fades out in the first 120 ms with a 40 dp drop, the container shrinks into the mini player rect, and the cover returns to the mini cover's slot. The nav bar returns over the last 50 % |
| **M2b** | **Predictive back on Now Playing** | Driven by `PredictiveBackHandler` progress p (0–1) | The whole layer scales 1 → 0.90 around its centre, shifts 8 dp toward the swipe edge, and its corners round 0 → 28 dp. The library underneath is visible but not dimmed. **Commit:** run M2 from the scaled state. **Cancel:** return to scale 1 in 200 ms standardDecelerate |
| **M3** | **Album → Now Playing** (the play button, or a tap on a row) | Playback starts at once, on the same frame | Starting playback shows the mini player row in the dock (M1 opens Now Playing from it). The album page stays; there is no shared play button or cover between the two |
| **M4** | **Shelf tile → Album** and other page changes | `PageMotion` fade-through: the outgoing page fades out in 90 ms (standard-accelerate); the incoming page is composed at once and stays invisible until its own accent is ready (at the earliest 90 ms, at the latest 150 ms after the tap), then fades in over 210 ms (standard) while scaling 0.96 → 1 | A colour that is ready in time is set without a tween. Past the 150 ms cap the page fades in with neutral roles, and every accented element fades to its colour over 450 ms when it arrives. The 472 px tile image is the one shown while the 1440 px loads (shared memory key) |
| **M5** | **Album → back** | Back (button or gesture) is a plain `BackHandler`: the page closes with the same fade-through as M4 | There is no predictive-back preview on library pages; only Now Playing has one (M2b) |
| **M6** | **Accent change** (track change across albums, page change) | 450 ms standard | All derived roles animate (one `Animatable`, explicit sRGB lerp). The Home backdrop crossfades its bitmap in 450 ms. The colour is never routed through `brand`, and the previous accent holds until the new one is ready (prepare-then-commit) |
| **M7** | **Track change on Now Playing** | Swipe: follows the finger, then the `pager` spring (about 350 ms). Tap next/prev (or auto-advance): 300 ms emphasizedDecelerate | Swipe: `HorizontalPager` pages are sleeves. On settle, M6 runs and the text crossfades. Tap or auto: the sleeve slides 32 dp in the direction of travel while crossfading, the outgoing text fades in 100 ms, and the incoming text fades in 200 ms with a 6 dp drift. The bar-seek pattern crossfades in 200 ms. **Gapless auto-advance** uses the same 300 ms transition with no other effect |
| **M8** | **Play/pause morph** | 300 ms (shape); icon 200 ms | On Now Playing the corner radius animates between 50 % (paused) and a third of the button (28 dp, playing) with `animateDpAsState`; the icon crossfades without rotation. On the Album page the button changes shape and icon without animation. Mini player: icon crossfade only (150 ms). Press feedback (ripple) starts on the down frame |
| **M9** | **Queue sheet and rows** | Sheet open 350 ms emphasizedDecelerate, close 250 ms emphasizedAccelerate (M3 defaults), scrim alpha in parallel. Group expand/collapse 300 ms standard (`animateItem` + `AnimatedVisibility(expandVertically)`, rows fade in 150 ms staggered by 20 ms, max 5). Drag lift 150 ms (scale 1.03, elevation, −4 dp), drop 200 ms standard, neighbours shift with `animateItem` 250 ms. Swipe remove: the row follows the finger; past 40 % it dismisses, height collapses in 250 ms standard | Queue sheet over Now Playing: the sleeve stays visible under the scrim |
| **M10** | **Banners** (offline, signed out, caching) | Expand 250 ms standardDecelerate, collapse 200 ms standard | `AnimatedVisibility(expandVertically + fadeIn)`. Countdown digits change without animation (tabular figures) |
| **M11** | **Tab switch** (nav bar) | Fade-through: out 90 ms, in 210 ms standard, with an incoming scale of 0.96 → 1 | The dock's indicator pill moves in 300 ms. Each tab keeps its own scroll position and back stack |
| **M12** | **Album collapsing bar** | 150 ms linear alpha | The pinned bar fades in once the title crosses below the top bar. There is no size animation |
| **M13** | **Content load** | 150 ms linear | Placeholder to content crossfade. The image crossfade only for disk or network results |
| **M15** | **Splash** | Platform splash screen from the static `themes.xml` (colours below) | No hold and no custom exit animation |

**Never animated:** list scrolling (no parallax), idle states (no animated EQ, no breathing glows), countdown digits, and colour on press.

---

## 14a. Accessibility

Plain labels only: controls keep their `contentDescription`, rows their `stateDescription`, decorative
art stays `decorative()`; no TalkBack-only UI, no layouts made only for a 200 % font, no reduced-motion branches.

## 15. Launcher icon

`design/icon/SegnoAppIcon.svg` is the icon master (1024 px; the 824 px tile at (100, 100)) and `SegnoAppIcon-16.svg` its 16 px pixel master. `design/icon/make_android_icons.py` writes the Android layers from them into `res/drawable/`:

| File | Purpose |
|---|---|
| `ic_launcher_background.xml` | Background layer: the dark tile (vertical gradient `#2A2F31` → `#17191A` at 45 % → `#101112`) with a cool top lift (radial `#D3F1F3` at 10 %, centre (54, 20), r 72) |
| `ic_launcher_foreground.xml` | Foreground layer: the S of 21 rounded level-meter bars, in the teal radial gradient (`#E4FAFB` → `#2B7A82`) with the master's light overlay and a soft shadow (black 35 %, 0.53 dp down). The 824 px tile maps to the 72 dp visible area, so the glyph is 39.2 × 52.6 dp, centred, inside the **66 dp safe zone** |
| `ic_launcher_monochrome.xml` | Themed icon layer: the same glyph in white at 95.5 % of that size, on a transparent background; the launcher tints it |
| `ic_stat_segno.xml` | Notification small icon: the solid cells of the 16 px master's S (8 × 8 cells, 20 dp), white on transparent, 24 × 24 dp; the system tints it |

- `res/mipmap-anydpi/ic_launcher.xml` is the `<adaptive-icon>` (minSdk 36, so no `-v26` qualifier) with background, foreground and monochrome; `android:icon` and `android:roundIcon` are `@mipmap/ic_launcher`.
- All layers are 108 × 108 dp VectorDrawables with `aapt:attr` gradients and plain path data; there are no groups or transforms.
- **Acceptance test:** render the icon in circle, squircle and rounded-square masks and in themed mode on light and dark wallpaper (emulator screenshots). The glyph must not touch any mask, and it must read as Segno (ID-5).
- **Splash:** the platform splash only: `windowSplashScreenBackground` `#101112`, `windowSplashScreenAnimatedIcon` = the foreground layer (no animated vector), and `windowSplashScreenIconBackgroundColor` `#17191A`. There is no splash hold (it ends with the first frame) and no exit animation.
- **Notification small icon:** the media notification is Media3's default provider with `ic_stat_segno` as its small icon (`PlaybackService`).

---

## 16. Product decisions

1. **Five tabs**: Home, Albums, Artists, Playlists, Search.
2. **Horizontal swipe on the mini player skips tracks** (toward the start edge = next), with the M-spec drag threshold to avoid accidental skips.
3. **Offline search** covers cached and indexed items on the phone only, labelled "Saved music".
4. **Fixed choices:** full-bleed album sleeve, Play next and Add to queue in the album's ⋮ sheet, the brand fallback accent (`#2B7A82`), the playing album's colour on playlists, and the combined dock are permanent. There are no Settings entries for them.
5. **Font: Google Sans Flex**, bundled. The licence is SIL OFL 1.1 without reserved font names, which allows bundling in an Apache-2.0 APK (https://github.com/googlefonts/googlesans-flex/blob/main/OFL.txt). The OFL text and copyright notice ship with the in-app licences. Source: the official Android release ZIP v5.000 from that repository.
6. **Accent cross-fade: 450 ms.**

## Naming: DJ

Every user-facing "station" is a **DJ** (plural **DJs**). The DJs' own names are as Segno sends them ("Liked", "Calm", "Energy", "Unrated"), so a DJ is never called "Calm DJ" on the phone, only in the car where a bare "Calm" would be ambiguous. Code names, contract fields (`autodj`, `station`), `api-v1.md`, intent/extra strings and test tags keep "station".

| Place | Text |
|---|---|
| Home radio button (TalkBack) and Home pill (click label) | "DJs" |
| DJs sheet title | "DJs" |
| Sheet line under the title | "Segno picks one album at a time" |
| DJ row (click label, TalkBack) | "Play DJ" |
| Rows | "Liked", "Calm", "Energy", "Unrated" + album count |
| Sheet states | "Needs the server" / "Couldn't load the DJs" |
| Up next tag | radio icon + the DJ's name ("Liked"), never "station" |
| Dislike (TalkBack) | "Don't play this album on Calm" |
| Skip album | "Skip album" |
| Snackbars | "Nothing to play on Calm right now", "Could not start Calm", "“Album” won't play on Calm" + Undo, "Could not skip album", "Could not dislike Album" |
| Car tab title | "DJs" (tabs Home, DJs, Playlists, Queues) |
| Car DJ row title | "Calm DJ" |
| Car DJ row subtitle | "1 album" / "n albums" |
| Car buttons | "Don't play this album here", "Skip album" |
| Voice | No DJ-specific prompt or string exists ("Play music" starts Liked silently); Auto's own voice UI reads the row title, so "Calm DJ" |
