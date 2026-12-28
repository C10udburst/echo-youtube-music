# PLAN

Scope agreed for the next work cycle. C1 (video downgrade) is **not** a bug and stays as-is —
no video playback wanted.

## C — Broken / suspect behavior in the current port

- [ ] **C2 — `VL`/`RD` prefix bugs**
  - `links.resolve`: stop wrapping `RD...` mix ids as `VLRD...`; pass radio/mix ids through untouched.
  - `normalizePlaylistBrowseId`: don't double-prefix ids that are already `PL...`/`RD...`/`VL...`/`MPREb_...`.
- [ ] **C3 — Auth cookie expiry & re-auth prompts**
  - Detect auth failures (401/`LOGIN_REQUIRED`/empty account menu) and surface `EchoError.LoginRequired` instead of generic network errors.
  - Consider multi-account later; at minimum, one clear "sign in again" path.
- [ ] **C4 — webLogin flow fragility**
  - Relax `stopUrlPattern` / capture flow so Google redirects that don't land exactly on `music.youtube.com` still yield cookies (widen capture URLs, accept any `accounts.google.com` sign-in completion).
- [ ] **C5 — Lyrics fetch heavy & brittle**
  - Avoid full `next()` per track where possible; add graceful fallback when the IOS_MUSIC synced-lyrics profile fails (plain lyrics still work).
- [ ] **C6 — Audio codec preference can misfire**
  - Fix opus-only filter so AAC isn't dropped wholesale when webm exists but is broken; label codecs accurately per container.
- [ ] **C7 — Use the storage permission**
  - Cache home/search/player/browse responses (with TTL) via `EchoStorage` to cut refetches and speed up navigation.
- [ ] **C8 — Duration parsing edge cases**
  - Validate `fixedColumns[0]` is actually a duration (`m:ss` shape) before treating it as one; fall back to subtitle runs.
- [ ] **C9 — Search-suggestion delete**
  - Implement `search { suggestions { delete } }` (client-side removal of history suggestions).
- [ ] **C10 — Guest-mode messaging**
  - Graceful "sign in for this" handling on library/personalized surfaces instead of raw errors.

## B — Streaming reliability (limusic lessons)

- [ ] **B1 — Real ctoken handling**
  - Extract/reuse ctoken properly for continuation requests instead of reusing the continuation token as `ctoken=`.
- [ ] **B2 — Stream-failure fallback**
  - Detect player refusal (`player_refused` semantics) and fall back across remaining clients; produce a meaningful error when all fail.
- [ ] **B3 — Map playability statuses**
  - Translate `LOGIN_REQUIRED`, age-restricted, region-blocked, and bot-check responses into specific Echo errors with user-facing reasons.
- [ ] **B4 — Expired stream URLs**
  - Don't blindly reuse cached URLs from load time; re-resolve (or validate expiry) in `stream {}` so queues played later still work.
- [ ] **B5 — Ciphered-format diagnostics**
  - When formats exist but are all ciphered/unusable, report that explicitly instead of silent `no_stream`.
- [ ] **B6 — Don't pollute YouTube search history**
  - Send search/suggestion requests anonymously (no cookie/auth context) unless the user explicitly submitted the query.
- [ ] **B7 — Client versions as configuration**
  - Move client profiles (names, versions, UA strings) into settings-driven config with sane bundled defaults so versions can be updated without code changes.
- [ ] **B8 — Persist visitorData**
  - Store visitorData (per account if multi-account) in storage and reuse across sessions.
- [ ] **B9 — Large-playlist pagination jump**
  - Support positional continuation tokens (limusic #536 style) so deep pages can be fetched directly where the token shape allows.

## A — Echo features to implement

- [ ] **A1 — Like/unlike songs**
  - `actions { like }` wired to InnerTube rate/like endpoints; add `ItemAction.Like` to track actions; reflect `likeStatus` where available.
- [ ] **A2 — Save/remove from library**
  - `actions { save }` + `ItemAction.Save` for adding/removing songs and albums from the user's library (liked music / library playlist mechanics).
- [ ] **A3 — Follow artists/channels**
  - `actions { follow }` (with follower count where obtainable) + `ItemAction.Follow` via subscribe endpoint.
- [ ] **A6 — Settings**
  - Region (`gl`) and language (`hl`) choices, wired into request contexts; plus any quality/filter settings that fall out of C6/B7 work.
- [ ] **A8 — Chapters**
  - `tracks { chapters }` for DJ mixes/podcasts where YouTube exposes chapter data.
- [ ] **A10 — More library tabs**
  - Add subscriptions, uploads/"your videos", history, and moods & genres tabs to `library`.
- [ ] **A11 — Radio from album**
  - `radio { from }` supports albums (proper `RD`-style seeding, no `VL` mangling — interacts with C2).

## Explicitly out of scope

- ~~C1 — music video downgrade~~ (intended behavior; videos not wanted)
- A4 (hide), A5 (playlist editor), A7 (lyrics search), A9 (custom actions), A12, A13
- D-series (tests/icon/version pinning) unless they fall out of the above