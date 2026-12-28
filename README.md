# Echo — YouTube Music

A [Echo](https://github.com/brahmkshatriya/echo) extension that brings YouTube Music to the Echo app, built with the Echo Kotlin/Wasm extension template. It talks to YouTube Music's public InnerTube API — no API key required.

## Features

- **Home feed** — personalized shelves, charts, and genre carousels from `music.youtube.com`
- **Search** — full-text search with suggestions and Songs / Videos / Albums / Artists / Playlists tabs
- **Tracks** — song metadata, duration, artists, album art, explicit badges, and audio streams (Opus-preferred for desktop compatibility)
- **Albums & playlists** — headers, track listings with pagination
- **Artists** — bio, top tracks, albums, and related carousels
- **Radio** — autoplay stations seeded from any track or playlist
- **Library** *(sign-in required)* — liked songs, playlists, albums, and subscribed artists
- **Lyrics** — plain and time-synced lyrics where YouTube Music provides them
- **Deep links** — resolves `music.youtube.com` track / playlist / album / artist URLs
- **Sign-in** — Google WebView login or paste-a-cookie login; enables library and personalized home

## Building

Requires JDK 21.

```bash
./gradlew echoPackage     # build build/echo/ytm-1.0.0.ewasm
./gradlew echoCheck       # validate manifest, assets, and Wasm instantiation
./gradlew wasmWasiWasmtimeTest  # run unit tests in Wasmtime
```

Install the `.ewasm` file directly in the Echo app (open, share, or drag-and-drop it).

## Signing in

The extension works fully as a guest. To unlock your library and personalized recommendations:

1. **Sign in with Google** — completes inside a WebView and captures your `music.youtube.com` session cookies, or
2. **Sign in with Cookie** — paste the `Cookie` header from a logged-in `music.youtube.com` session (must include `SAPISID` or `__Secure-3PAPISID`).

## Credits

- Based on the [Echo extension template](https://github.com/brahmkshatriya/echo)
- InnerTube approach inspired by [Tris4520/Echo-YTM](https://github.com/Tris4520/Echo-YTM) and [abhishekkchoudharyy/Eco-Youtube_Music](https://github.com/abhishekkchoudharyy/Eco-Youtube_Music)

## License

GPL-3.0