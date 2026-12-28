# Echo — YouTube Music

A [Echo](https://github.com/brahmkshatriya/echo) extension that brings YouTube Music to the Echo app, built with the Echo Kotlin/Wasm extension template. It talks to YouTube Music's public InnerTube API — no API key required.

## Features

### Browsing & search
- **Home feed** — personalized shelves, charts, and genre carousels from `music.youtube.com`
- **Search** — full-text search with tabs (Songs / Videos / Albums / Artists / Playlists), suggestions, and client-side deletion of history suggestions
- **Albums & playlists** — headers, track listings with pagination, plus feed tabs: radio-seeded *Recommended*, *More by Artist*, *Similar Albums* (albums) and *Suggestions* (playlists)
- **Artists** — bio, top tracks, albums, and related carousels
- **Radio** — autoplay stations seeded from any track, playlist, or album (RD-style seeding, HLS-friendly clients)
- **Library** *(sign-in required)* — Liked Songs, Playlists, Albums, Artists, Subscriptions, Uploads, History, and Moods & Genres tabs, with friendly sign-in prompts for guests
- **Deep links** — resolves `music.youtube.com` track / playlist / album / artist / radio URLs

### Playback
- **Tracks** — song metadata, duration, artists, album art, explicit badges, and like/save state where known
- **Audio streams** — Opus-preferred webm with AAC kept as fallback; codec labels reflect the real `codecs=` parameter per container
- **HLS streams** — clients that serve `streamingData.hlsManifestUrl` (today: VISIONOS) expose multi-variant HLS alongside the plain URLs; audio-only AAC renditions are preferred when available (verified against the Echo host's `Format.Hls` support). The iOS (`IOS`) client no longer serves HLS — it is SABR-only since 2026-12 (verified live), which produces a specific `sabr_only` error instead of a silent failure
- **Stream fallback** — resolves across multiple InnerTube clients (VISIONOS → ANDROID_VR → … → WEB_REMIX last resort); player refusals, age/region restrictions, bot checks, cipher-only and SABR-only formats produce specific, user-facing errors instead of silent failures
- **Range-pinned stream requests** — googlevideo rate-limits sustained responses to ~256 kbps unless the request carries a `Range` header (verified live 2026-12-28); plain stream URLs are handed to the host pinned with `Range: bytes=0-` so playback is not capped (the host overrides `Range` itself when seeking, so seeking is unaffected)
- **Expiring URLs** — stream URLs carry their expiry and are re-resolved before they go stale, so queues played later still work (an expired googlevideo URL answers HTTP 403 immediately, so a stale fallback surfaces as an error rather than a stall)
- **Chapters** — `tracks { chapters }` parses timestamped tracklists from DJ mixes and podcast descriptions
- **Lyrics** — Musixmatch lyrics (time-synced where available), with an optional caption-track fallback (disable via the *Use YouTube captions as lyrics* setting)

### Account & actions *(sign-in required)*
- **Like / unlike** songs — and **save / remove** songs and albums from your library
- **Follow / unfollow** artists and channels, with subscriber counts
- **Share** links for tracks, playlists, albums, and artists
- **Sign-in** — Google WebView login or paste-a-cookie login; expired sessions are detected and surfaced as a clear "sign in again" prompt
- **Listening history** — optional *Send listening history to Google* toggle (default off) reports plays via the player-response videostats ping so YouTube's recommendations see them

### Settings
- **Region** (`gl`) and **language** (`hl`) for content and metadata
- **Send listening history to Google** (see above)
- **Use YouTube captions as lyrics** (default on) — falls back to the video's caption tracks (line- or word-synced) when Musixmatch lyrics are missing; turn it off to only use proper lyrics

### Reliability & performance
- **Response caching** — home, search, browse, library, and player resolutions are cached with TTLs through `EchoStorage`; cache keys never mix guest and signed-in state
- **Anonymous search** — typed-ahead suggestions and search continuations carry no account context, so browsing never pollutes your YouTube search history
- **visitorData persistence** — reused across sessions instead of re-minted per launch

## Building

Requires JDK 21.

```bash
./gradlew echoPackage            # build build/echo/ytm-1.0.0.ewasm
./gradlew echoCheck              # validate manifest, assets, and Wasm instantiation
./gradlew wasmWasiWasmtimeTest   # run unit tests in Wasmtime
```

## Testing

Unit tests and headless host smoke tests live in two GitHub Actions workflows:

- **`Test`** (`.github/workflows/test.yml`) — runs on pull requests and pushes to `main`, plus manual dispatch:
  - `unit-tests` — `wasmWasiWasmtimeTest` + `echoCheck` (fully offline)
  - `offline-smoke` — `echoTest`: packages the `.ewasm`, instantiates it in a headless Echo host, and lists capabilities
  - `live-smoke` — `echoTest -PechoTestLive=true`: exercises the packaged extension against real `music.youtube.com` InnerTube (home feed, quick search, search). Runs on pushes to `main` and manual dispatch; uses `-PechoTestQuery` to choose the search query (default `electronic`).
- **`Build and Release`** (`.github/workflows/build.yml`) — packages the `.ewasm` and publishes nightly/tagged GitHub releases.

Run them locally the same way:

```bash
./gradlew build                                          # unit tests (offline)
./gradlew echoTest                                       # offline smoke
./gradlew echoTest -PechoTestLive=true                   # live smoke vs real InnerTube
./gradlew echoTest -PechoTestLive=true -PechoTestQuery="daft punk"
```

Use the live smoke whenever you change InnerTube request shapes or client profiles — it catches breakage the offline unit tests can't see.

Install the `.ewasm` file directly in the Echo app (open, share, or drag-and-drop it).

## Signing in

The extension works fully as a guest. To unlock your library and personalized recommendations:

1. **Sign in with Google** — completes inside a WebView and captures your `music.youtube.com` session cookies, or
2. **Sign in with Cookie** — paste the `Cookie` header from a logged-in `music.youtube.com` session (must include `SAPISID` or `__Secure-3PAPISID`).

## Credits

- Built on the [Echo extension template](https://github.com/brahmkshatriya/echo) and the [Echo](https://github.com/brahmkshatriya/echo) app by brahmkshatriya
- InnerTube approach inspired by [Tris4520/Echo-YTM](https://github.com/Tris4520/Echo-YTM) (the original port base) and [abhishekkchoudharyy/Eco-Youtube_Music](https://github.com/abhishekkchoudharyy/Eco-Youtube_Music)
- Streaming reliability, pagination, and endpoint knowledge (ctoken handling, positional continuation tokens, player-refusal fallback, like/subscribe/history endpoints) from [SimoHypers/limusic](https://github.com/SimoHypers/limusic)
- Listening-history playback ping mechanism referenced from the [SimpMusic](https://github.com/maxrave-dev/simpmusic) codebase
- Bundled InnerTube client profiles matched to [MetrolistGroup/innertubex](https://github.com/MetrolistGroup/innertubex)

## License

GPL-3.0
