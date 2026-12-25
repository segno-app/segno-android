# ADR-010: Bounded CoverArt loader

Status: implemented.

## Context

The app needs a stable CoverArt key and fetch boundary, no arbitrary image URLs in composables, and cover bytes that
accent and UI code can share. A broader design with a signed content provider, refresh and prefetch is a separate
concern; the notification and Auto artwork go through `ArtworkContentProvider`.

## Decision

A small OkHttp/`BitmapFactory`/`ImageDecoder` loader behind `CoverArt`, `CoverArtKeyer` and `CoverArtFetcher`, with no
image-loader dependency. UI decoding shares one byte cache. The disk budget is 256 MiB. Cancellation reaches the HTTP
call. Files are hashes of stable, account-scoped keys, so disk file names carry no credential. URLs are only built inside
fetch, and no image URL is accepted by a composable. Work happens on IO/Default dispatchers.

Covers are asked for by size class and in WebP only: small 192, medium 472, large 1440, each the next size up that Segno's
`GET /server` `covers.sizes` offers. Large covers decode at most at the screen width with `ImageDecoder` (software
bitmaps, so the artist banner can still read pixels). Small and medium decode as sent, and bytes twice the class's edge or
more decode down to it. The memory key stays per cover and class.

The bitmap budget is **128 MiB**. Since Android 8 bitmap pixels live in native memory, not on the Java heap, so the memory
class is a guide, not the limit. At 32 MiB the Now Playing pager (three 1440 covers) and the album header pushed every
grid and row thumbnail out of the cache.

## Consequences

The app owns a deliberately small LRU and image loading implementation. It does not provide Coil's decode-size pooling.
Any change must preserve CoverArt's stable key contract and the three size classes.
