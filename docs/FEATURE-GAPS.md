# Feature Gap & Bug Audit — ytm extension

Audit of the current extension against:
- Echo 1.0.0 extension DSL (brahmkshatriya/echo, `compose` branch)
- [Tris4520/Echo-YTM](https://github.com/Tris4520/Echo-YTM) (original port base)
- [abhishekkchoudharyy/Eco-Youtube_Music](https://github.com/abhishekkchoudharyy/Eco-Youtube_Music)
- [SimoHypers/limusic](https://github.com/SimoHypers/limusic) (Rust desktop client; `crates/innertube` documents InnerTube quirks)

## A. Echo-hosted features that exist but are unimplemented

| # | Feature | Echo DSL hook | limusic reference |
|---|---------|---------------|-------------------|
| A1 | Like/unlike songs | `actions { like }` + `ItemAction.Like` | `rate()`, `like_playlist()` |
| A2 | Save/remove from library | `actions { save }` + `ItemAction.Save` | like-playlist mechanics |
| A3 | Follow artists/channels | `actions { follow }` + `ItemAction.Follow` | `subscribe()` |
| A4 | Hide item | `actions { hide }` | blocklist concept |
| A5 | Full playlist editor (create/delete/rename/add/remove/move/cover/privacy) | `playlists { editing { ... } }` | `create_playlist`, `playlist_add/remove/move_many`, `playlist_edit_details`, `playlist_set_cover`, collaboration endpoints |
| A6 | Settings (region gl/hl, quality, hide music videos, filters) | `settings.switch/choice/action` | limusic settings + client override JSON |
| A7 | Lyrics search | `lyrics { search }` | `lyrics_plain/timed` |
| A8 | Chapters (DJ mixes/podcasts) | `tracks { chapters }` | — |
| A9 | Search-suggestion delete | `search { suggestions { delete } }` | — |
| A10 | Library tabs: subscriptions, uploads, history, moods & genres | `library { feed { tabs } }` | `history()`, `moods()`, `library_subscriptions()`, `upload_albums()` |
| A11 | Radio from album | `radio { from }` (Actionable) | `RD` seeding |
| A12 | Custom actions | `actions { custom }` | — |
| A13 | Extra feed tabs on tracks/albums/playlists ("More by artist", "Suggestions") | `feedTabs` scopes | `more_songs()`, `more_cards()`, `playlist_suggestions()` |

## B. Streaming reliability (limusic lessons)

| # | Issue | Detail |
|---|-------|--------|
| B1 | Fake ctoken | Continuation token reused as `ctoken=`; real ctoken extraction (limusic `ctoken.rs`) is more robust |
| B2 | No stream-failure fallback | limusic has per-videoId resolver fallback + `player_refused()` detection |
| B3 | Bot-check / LOGIN_REQUIRED unmapped | Age-restricted responses become generic `no_stream` errors |
| B4 | Expired stream URLs | `stream {}` prefers URL cached at load time; googlevideo URLs expire (~6h) |
| B5 | Ciphered formats dropped silently | Only plain-`url` clients used; no diagnostic when all formats are ciphered |
| B6 | Search pollutes YouTube history | Every search/suggestion sends auth cookie (limusic #203); only submitted queries should carry the account |
| B7 | Hardcoded client versions | WEB_REMIX/VISIONOS versions rot; limusic uses overridable config |
| B8 | visitorData not persisted | limusic binds visitorData per account |
| B9 | No large-playlist pagination jump | limusic #536 rebuilds positional continuation tokens for direct page access |

## C. Broken / suspect behavior in the current port

| # | Issue | Detail |
|---|-------|--------|
| C1 | Music videos forcibly downgraded to audio-only Song | Comment cites Echo 0.2.0; may be obsolete — at minimum make it a setting |
| C2 | `VL` prefix bugs | `links.resolve` prefixes `RD...` mix ids as `VLRD...`; `normalizePlaylistBrowseId` double-prefixes `PL...` |
| C3 | Auth cookie expiry unhandled; no multi-account | Expired cookie → confusing network errors; limusic supports multiple accounts + channel identity |
| C4 | webLogin flow fragility | `stopUrlPattern` requires landing on music.youtube.com; Google flows can end elsewhere |
| C5 | Lyrics fetch heavy & brittle | Full `next()` per track to find lyrics tab; synced lyrics depend on IOS_MUSIC profile |
| C6 | Audio codec preference can misfire | Opus-only filter drops AAC wholesale; codec mislabeling across containers |
| C7 | Storage permission unused | No caching; every navigation refetches; nothing offline |
| C8 | Duration parsing edge cases | `fixedColumns[0]` isn't always duration |
| C9 | No suggestion delete | History suggestions can't be cleared |
| C10 | Silent guest degradation | Only one LoginRequired path with helpful messaging |

## D. Quality / engineering

| # | Item |
|---|------|
| D1 | No live smoke tests (`echoTest -PechoTestLive=true` unused) |
| D2 | No icon asset shipped |
| D3 | `minEchoVersion` untested against host versions |
| D4 | Parser tests cover 2 of ~20 parser paths (no carousel/shelf/grid/watch-next/lyrics fixtures) |