# Synthetic library

Regenerate from the repository root (Python 3, numpy, Pillow, ffmpeg):

```sh
python3 -m venv /tmp/segno-fixtures
/tmp/segno-fixtures/bin/pip install numpy Pillow
/tmp/segno-fixtures/bin/python tools/synthetic-library/generate.py
```

Outputs are committed under `core/src/testFixtures/resources/synthetic-library/`.
The generator uses the signals and encoders of `make_fixtures.py` (ADR-001). It generates the complete seeded 44.1 kHz source before
retaining the first two consecutive tracks: 91,877 and 88,211 stereo frames.
FLAC is checked sample-for-sample against that source. Opus uses the
streaming transcode command (`opus-nd`). Encoder versions can change encoded bytes;
`manifest.json` records lengths for the committed generation.

`SyntheticLibrary` exposes two albums: Continuous Signal (the gapless pair) and
Colour Study (a separate song ID reusing the first signal to avoid extra media).
Each has a procedural 472 px JPEG, with no external artwork or personal data.

## Fake server usage

Add `testImplementation(testFixtures(project(":core")))` in another JVM module,
or `androidTestImplementation(testFixtures(project(":core")))` in the app.

```kotlin
FakeSegnoServer().use { server ->
    // Sign in with the real SegnoClient against server.baseUrl (off the Android main thread).
}
```

The server starts immediately on an ephemeral `127.0.0.1` port and shuts down on
`close()`. The public synthetic credentials are `synthetic` / `synthetic-password`.
It answers Segno's `/api/v1` (sign-in, `GET /server`, the change feed, the library
reads and writes, streams, downloads, covers, Connect) from the synthetic library;
anything else is a 404. `streamUrl` is a credential-free test stream: raw FLAC with
Content-Length and single byte ranges (closed, open-ended and suffix; unsatisfiable
ranges return 416) or `format=opus`, chunked with no Content-Length, Range ignored.
`streamMode` can also make raw responses chunked or close-delimited. Never pass real
credentials or enable HTTP request URL logging.

The debug resource overlay allows cleartext loopback for device tests. The release
network security configuration is unchanged. There are no Android dependencies
or Android APIs in the fixture code; resources travel in the test-fixtures JAR.
