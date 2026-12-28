package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.Extension
import dev.brahmkshatriya.echo.dsl.EchoCredentials
import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoStorage
import dev.brahmkshatriya.echo.dsl.extension
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.AuthResult
import dev.brahmkshatriya.echo.models.ChoiceOption
import dev.brahmkshatriya.echo.models.DeepLinkTarget
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.FormField
import dev.brahmkshatriya.echo.models.Lyrics
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.QuickSearchItem
import dev.brahmkshatriya.echo.models.WebProfile
import dev.brahmkshatriya.echo.models.album
import dev.brahmkshatriya.echo.models.artist
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.radio
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toStreamMedia
import dev.brahmkshatriya.echo.models.track
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

private const val TTL_HOME_MS = 15 * 60 * 1000L
private const val TTL_SEARCH_MS = 5 * 60 * 1000L
private const val TTL_BROWSE_MS = 15 * 60 * 1000L
private const val TTL_LIBRARY_MS = 10 * 60 * 1000L
private const val TTL_PLAYER_MS = 10 * 60 * 1000L
private const val TTL_LYRICS_MS = 24 * 60 * 60 * 1000L
private const val SESSION_CHECK_INTERVAL_MS = 5 * 60 * 1000L

private val REGION_OPTIONS = listOf(
    ChoiceOption("US", "United States"),
    ChoiceOption("GB", "United Kingdom"),
    ChoiceOption("DE", "Germany"),
    ChoiceOption("FR", "France"),
    ChoiceOption("NL", "Netherlands"),
    ChoiceOption("ES", "Spain"),
    ChoiceOption("IT", "Italy"),
    ChoiceOption("BR", "Brazil"),
    ChoiceOption("IN", "India"),
    ChoiceOption("JP", "Japan"),
    ChoiceOption("KR", "South Korea"),
    ChoiceOption("AU", "Australia"),
    ChoiceOption("CA", "Canada"),
)

private val LANGUAGE_OPTIONS = listOf(
    ChoiceOption("en", "English"),
    ChoiceOption("es", "Spanish"),
    ChoiceOption("de", "German"),
    ChoiceOption("fr", "French"),
    ChoiceOption("it", "Italian"),
    ChoiceOption("pt", "Portuguese"),
    ChoiceOption("nl", "Dutch"),
    ChoiceOption("ja", "Japanese"),
    ChoiceOption("ko", "Korean"),
    ChoiceOption("zh", "Chinese"),
    ChoiceOption("hi", "Hindi"),
    ChoiceOption("ar", "Arabic"),
)

private object YtmSearchParams {
    const val SONGS = "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D"
    const val VIDEOS = "EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D"
    const val ALBUMS = "EgWKAQIYAWoKEAkQChAFEAMQBA%3D%3D"
    const val ARTISTS = "EgWKAQIgAWoKEAkQChAFEAMQBA%3D%3D"
    const val PLAYLISTS = "EgWKAQIoAWoKEAkQChAFEAMQBA%3D%3D"
}

@Extension("ytm")
val ytmExtension = extension {
    val api = InnerTubeClient(http)
    val creds = credentials
    // Capture the logger: @DslMarker scopes inside auth {} hide the outer EchoScope.log.
    val logger = log
    // PLAN C7/C9: capture storage-backed helpers up front; nested DSL scopes may
    // shadow the outer EchoScope properties the same way they hide `log`.
    val cache = YtmResponseCache(storage)
    val suggestionPrefs = YtmSuggestionPrefs(storage)
    val cacheJson = Json { ignoreUnknownKeys = true }
    var lastSessionCheckMs = 0L

    // A6: region (gl) and language (hl) feed InnerTubeClient.buildContext on every request.
    val regionSetting by settings.choice(
        "region", "Region", REGION_OPTIONS, "US",
        "Content region used for charts, availability, and search results",
    )
    val languageSetting by settings.choice(
        "language", "Language", LANGUAGE_OPTIONS, "en",
        "Display language for YouTube Music metadata",
    )
    regionSetting.onChange { value -> api.gl = value }
    languageSetting.onChange { value -> api.hl = value }

    // "Send listening history to Google" (default OFF): reports plays to the player
    // response's videostats ping so YouTube's recommendations see them. Signed-in only.
    val sendListeningHistory by settings.switch(
        "send_listening_history",
        "Send listening history to Google",
        false,
        "Upload your listening history to YouTube Music so recommendations improve. " +
            "Works only when signed in.",
    )

    // B7: client versions/user agents are settings-driven; keep the client in sync with them.
    val clientConfig = YtmClientConfig(settings)
    settings.onChange { _, _ -> clientConfig.applyTo(api) }

    onStart {
        api.gl = regionSetting.value
        api.hl = languageSetting.value
        clientConfig.applyTo(api)
        val savedCookie = runCatching { credentials.get("ytm_cookie") }.getOrNull()
        if (!savedCookie.isNullOrBlank()) {
            api.cookie = savedCookie
        }
        // B8: reuse visitorData across sessions; persist it whenever a response mints a new one.
        val savedVisitor = runCatching {
            storage.readText(EchoStorage.StorageArea.Persistent, "ytm_visitor_data")
        }.getOrNull()
        if (!savedVisitor.isNullOrBlank()) {
            api.visitorData = savedVisitor
        }
        api.visitorDataObserver = { value ->
            if (runCatching {
                    storage.writeText(EchoStorage.StorageArea.Persistent, "ytm_visitor_data", value)
                }.isFailure
            ) {
                logger.warn("Failed to persist YouTube Music visitorData")
            }
        }
        log.info("YouTube Music extension started (${info.version}) [signed in=${api.isAuthenticated}]")
    }

    auth {
        onAccountChanged { account ->
            if (account == null) {
                api.cookie = null
                if (runCatching { creds.remove("ytm_cookie") }.isFailure) {
                    logger.warn("Failed to remove saved YouTube Music cookie")
                }
            } else {
                val saved = runCatching { creds.get("ytm_cookie") }.getOrNull()
                if (!saved.isNullOrBlank()) api.cookie = saved
            }
        }

        webLogin(
            id = "google",
            label = "Sign in with Google",
            initialUrl = "https://accounts.google.com/ServiceLogin?continue=https://music.youtube.com",
        ) {
            profile = WebProfile.Persistent("ytm-session")
            // PLAN C4: Google's flow may land on any YouTube domain after sign-in
            // (music., www., m., or bare), so stop on any of them, not just music.
            stopUrlPattern = "^https://(?:[\\w-]+\\.)*youtube\\.com(/|\\?|$)"
            captureCookieUrls = listOf(
                "https://music.youtube.com",
                "https://www.youtube.com",
                "https://youtube.com",
                "https://accounts.google.com",
                "https://myaccount.google.com",
                "https://google.com",
            )
            onComplete { result ->
                val merged = linkedMapOf<String, String>()
                for (cookieList in result.cookies.values) {
                    for (c in cookieList) {
                        if (c.name.isNotBlank() && c.value.isNotBlank()) {
                            merged[c.name] = c.value
                        }
                    }
                }
                val cookieHeader = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
                if (cookieHeader.isBlank()) {
                    throw EchoError.LoginRequired.asException("No YouTube Music cookies captured")
                }
                api.cookie = cookieHeader
                if (!api.isAuthenticated) {
                    api.cookie = null
                    throw EchoError.LoginRequired.asException(
                        "Missing SAPISID cookie; finish signing in to music.youtube.com",
                    )
                }
                if (runCatching { creds.put("ytm_cookie", cookieHeader) }.isFailure) {
                    logger.warn("Failed to persist YouTube Music cookie")
                }
                val account = runCatching {
                    YtmParsers.parseAccountMenu(api.accountMenu())
                }.getOrNull() ?: Account(id = "ytm_user", name = "YouTube Music")
                AuthResult(account, secrets = mapOf("ytm_cookie" to cookieHeader))
            }
        }

        formLogin(
            id = "cookie",
            label = "Sign in with Cookie",
        ) {
            field(
                key = "cookie",
                label = "music.youtube.com Cookie header",
                type = FormField.FieldType.Multiline,
                hint = "SAPISID=...; __Secure-3PAPISID=...; SID=...",
            )
            onSubmit { values ->
                val raw = values["cookie"]?.trim().orEmpty()
                if (raw.isBlank()) {
                    throw EchoError.LoginRequired.asException("Cookie header cannot be empty")
                }
                api.cookie = raw
                if (!api.isAuthenticated) {
                    api.cookie = null
                    throw EchoError.LoginRequired.asException(
                        "Cookie header must include SAPISID (or __Secure-3PAPISID)",
                    )
                }
                if (runCatching { creds.put("ytm_cookie", raw) }.isFailure) {
                    logger.warn("Failed to persist YouTube Music cookie")
                }
                val account = runCatching {
                    YtmParsers.parseAccountMenu(api.accountMenu())
                }.getOrNull() ?: Account(id = "ytm_user", name = "YouTube Music")
                AuthResult(account, secrets = mapOf("ytm_cookie" to raw))
            }
        }
    }

    home {
        feed {
            page { tab, cursor ->
                val browseId = tab?.extras?.get("browseId") ?: "FEmusic_home"
                val params = tab?.extras?.get("params")
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    cachedJsonObject(cache, cacheJson, "home:$browseId:${params.orEmpty()}", TTL_HOME_MS, api.isAuthenticated) {
                        api.browse(browseId = browseId, params = params)
                    }
                }
                YtmParsers.parseHomePage(root, isFirstPage = tab == null && cursor == null)
            }
        }
    }

    library {
        feed {
            tabs(
                Tab("playlists", "Playlists", mapOf("browseId" to "FEmusic_liked_playlists")),
                Tab("songs", "Liked Songs", mapOf("browseId" to "FEmusic_liked_videos")),
                Tab("albums", "Albums", mapOf("browseId" to "FEmusic_liked_albums")),
                Tab("artists", "Artists", mapOf("browseId" to "FEmusic_library_corpus_track_artists")),
                Tab("subscriptions", "Subscriptions", mapOf("browseId" to "FEmusic_library_corpus_artists")),
                Tab("uploads", "Uploads", mapOf("browseId" to "FEmusic_library_privately_owned_releases")),
                Tab("history", "History", mapOf("browseId" to "FEmusic_history")),
                Tab("moods", "Moods & Genres", mapOf("browseId" to "FEmusic_moods_and_genres")),
            )
            page { tab, cursor ->
                // PLAN C10: friendly sign-in prompt instead of a raw error for guests.
                if (!api.isAuthenticated) {
                    throw EchoError.LoginRequired.asException(
                        "Sign in to YouTube Music to see your library, liked songs, and playlists.",
                    )
                }
                // PLAN C3: if the cookie no longer maps to an account, clear it so
                // the next action offers a fresh sign-in (throttled to one probe).
                @OptIn(ExperimentalTime::class)
                val nowMs = Clock.System.now().toEpochMilliseconds()
                if (nowMs - lastSessionCheckMs > SESSION_CHECK_INTERVAL_MS) {
                    lastSessionCheckMs = nowMs
                    verifyYtmSession(api, creds, logger)
                }
                val browseId = tab?.extras?.get("browseId") ?: "FEmusic_liked_playlists"
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    cachedJsonObject(cache, cacheJson, "library:$browseId", TTL_LIBRARY_MS, true) {
                        api.browse(browseId = browseId)
                    }
                }
                val page = YtmParsers.parseHomePage(root, isFirstPage = false)
                // Reflect like/save state from the library tabs it came from.
                val state = when (tab?.id) {
                    "songs" -> mapOf("liked" to "true", "saved" to "true")
                    "albums", "playlists" -> mapOf("saved" to "true")
                    else -> null
                }
                if (state == null) page else page.copy(items = page.items.map { it.withExtraState(state) })
            }
        }
    }

    search {
        suggestions {
            load { query ->
                if (query.isBlank()) return@load emptyList()
                // B6: typed-ahead suggestions never carry the account, so they cannot land in
                // the user's YouTube search history.
                val root = api.searchSuggestions(query, anonymous = true)
                // PLAN C9: hide history suggestions the user has deleted client-side.
                suggestionPrefs.filter(YtmParsers.parseSearchSuggestions(root))
            }
            delete { item ->
                if (item is QuickSearchItem.Query) {
                    suggestionPrefs.add(item.query)
                }
            }
        }
        feed { query ->
            tabs(
                Tab("all", "All"),
                Tab("songs", "Songs", mapOf("params" to YtmSearchParams.SONGS)),
                Tab("videos", "Videos", mapOf("params" to YtmSearchParams.VIDEOS)),
                Tab("albums", "Albums", mapOf("params" to YtmSearchParams.ALBUMS)),
                Tab("artists", "Artists", mapOf("params" to YtmSearchParams.ARTISTS)),
                Tab("playlists", "Playlists", mapOf("params" to YtmSearchParams.PLAYLISTS)),
            )
            page { tab, cursor ->
                val root = if (cursor != null) {
                    // B6: continuation pages name no query; keep them anonymous.
                    api.search(continuation = cursor, anonymous = true)
                } else {
                    // The user explicitly submitted this query, so it may carry the account.
                    val params = tab?.extras?.get("params").orEmpty()
                    cachedJsonObject(cache, cacheJson, "search:$query:$params", TTL_SEARCH_MS, api.isAuthenticated) {
                        api.search(query = query, params = tab?.extras?.get("params"))
                    }
                }
                YtmParsers.parseSearchPage(root)
            }
        }
    }

    feeds {
        feed { ref ->
            page { _, cursor ->
                val browseId = ref.extras["browseId"] ?: ref.id
                // PLAN C10: library/personalized browse ids only work signed in;
                // explain that instead of failing with a raw parse/network error.
                if (browseId.isLibraryScoped() && !api.isAuthenticated) {
                    throw EchoError.LoginRequired.asException(
                        "Sign in to YouTube Music to view \"${ref.title ?: browseId}\".",
                    )
                }
                val params = ref.extras["params"]
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    cachedJsonObject(cache, cacheJson, "feed:$browseId:${params.orEmpty()}", TTL_BROWSE_MS, api.isAuthenticated) {
                        api.browse(browseId = browseId, params = params)
                    }
                }
                YtmParsers.parseHomePage(root, isFirstPage = false)
            }
        }
    }

    tracks {
        load { partial ->
            // B2/B3/B5/C7: resolveMediaFormatsCached caches successful resolves briefly; the
            // underlying resolveMediaFormats falls back across clients and throws a mapped,
            // user-facing error (login/age/region/bot-check/ciphered) when every client fails.
            val resolved = resolveMediaFormatsCached(api, cache, cacheJson, partial.id, TTL_PLAYER_MS)
            if (
                resolved.audioFormats.isEmpty() &&
                resolved.videoFormats.isEmpty() &&
                resolved.hlsFormats.isEmpty()
            ) {
                val reason = resolved.playerRoot.obj("playabilityStatus")?.str("reason")
                    ?: "No direct audio or video stream available"
                throw EchoError.Custom("no_stream", reason).asException()
            }
            YtmParsers.extractTrackFromPlayer(
                partial,
                resolved.playerRoot,
                resolved.audioFormats,
                resolved.videoFormats,
                hlsFormats = resolved.hlsFormats,
                resolvedAtMs = resolved.resolvedAtMs,
                expiresAtMs = resolved.expiresAtMs,
                resolvedClientName = resolved.clientName,
            )
        }
        chapters { track ->
            // YouTube exposes DJ mix / podcast chapters as timestamped lines in the description
            // (videoDetails.shortDescription in the player response), not as structured data.
            val playerRoot = runCatching { api.player(track.id, YtmClients.VISIONOS).second }.getOrNull()
            val description = playerRoot?.obj("videoDetails")?.str("shortDescription")
            if (description.isNullOrBlank()) return@chapters emptyList()
            YtmParsers.extractChapters(description, track.durationMs)
        }
        stream { track, streamable ->
            if (streamable.kind == Streamable.Kind.Video) {
                val videoUrl = streamable.extras["url"]
                val videoUa = streamable.extras["ua"] ?: YtmClients.VISIONOS.userAgent
                val videoMime = streamable.extras["mime"] ?: streamable.mimeType
                val mode = streamable.extras["mode"] ?: "muxed"
                if (!videoUrl.isNullOrBlank()) {
                    val videoHeaders = mapOf(
                        "User-Agent" to videoUa,
                        "Origin" to YtmClients.ORIGIN,
                        "Referer" to YtmClients.REFERER,
                    )
                    if (mode == "merged") {
                        val audioUrl = streamable.extras["audioUrl"]
                        val audioUa = streamable.extras["audioUa"] ?: videoUa
                        val audioMime = streamable.extras["audioMime"]
                        if (!audioUrl.isNullOrBlank()) {
                            return@stream StreamMedia.Merged(
                                audio = audioUrl.toStreamMedia(
                                    headers = mapOf(
                                        "User-Agent" to audioUa,
                                        "Origin" to YtmClients.ORIGIN,
                                        "Referer" to YtmClients.REFERER,
                                    ),
                                    format = StreamMedia.Http.Format.Auto,
                                    mimeType = audioMime,
                                ),
                                video = videoUrl.toStreamMedia(
                                    headers = videoHeaders,
                                    format = StreamMedia.Http.Format.Auto,
                                    mimeType = videoMime,
                                    isVideo = true,
                                ),
                            )
                        }
                    } else {
                        return@stream videoUrl.toStreamMedia(
                            headers = videoHeaders,
                            format = StreamMedia.Http.Format.Auto,
                            mimeType = videoMime,
                            isVideo = true,
                        )
                    }
                }
                val resolved = api.resolveMediaFormats(track.id)
                    ?: throw EchoError.Custom("no_stream", "Video unavailable for ${track.id}").asException()
                val chosenVideo = resolved.videoFormats.firstOrNull { "v_itag_${it.itag}" == streamable.id }
                    ?: resolved.videoFormats.firstOrNull()
                    ?: throw EchoError.Custom("no_stream", "Video unavailable for ${track.id}").asException()
                val vMedia = chosenVideo.url.toStreamMedia(
                    headers = mapOf(
                        "User-Agent" to chosenVideo.userAgent,
                        "Origin" to YtmClients.ORIGIN,
                        "Referer" to YtmClients.REFERER,
                    ),
                    format = StreamMedia.Http.Format.Auto,
                    mimeType = chosenVideo.mimeType,
                    isVideo = true,
                )
                if (chosenVideo.isMuxed) return@stream vMedia
                val chosenAudio = resolved.audioFormats.firstOrNull { it.mimeType.contains("webm", ignoreCase = true) }
                    ?: resolved.audioFormats.firstOrNull()
                    ?: return@stream vMedia
                return@stream StreamMedia.Merged(
                    audio = chosenAudio.url.toStreamMedia(
                        headers = mapOf(
                            "User-Agent" to chosenAudio.userAgent,
                            "Origin" to YtmClients.ORIGIN,
                            "Referer" to YtmClients.REFERER,
                        ),
                        format = StreamMedia.Http.Format.Auto,
                        mimeType = chosenAudio.mimeType,
                    ),
                    video = vMedia,
                )
            }

            // HLS (.m3u8) streamable: hand the manifest to the host with Format.Hls (which it
            // maps to application/x-mpegURL playback) plus the UA/Origin/Referer the manifest needs.
            if (streamable.extras["format"] == "hls") {
                val hlsHeaders = mapOf(
                    "User-Agent" to (streamable.extras["ua"] ?: YtmClients.IPHONE.userAgent),
                    "Origin" to YtmClients.ORIGIN,
                    "Referer" to YtmClients.REFERER,
                )
                val hlsMime = streamable.extras["mime"] ?: HLS_MANIFEST_MIME
                val cachedHls = streamable.extras["url"]
                if (!cachedHls.isNullOrBlank()) {
                    if (!streamIsStale(streamable.extras)) {
                        return@stream cachedHls.toStreamMedia(
                            headers = hlsHeaders,
                            format = StreamMedia.Http.Format.Hls,
                            mimeType = hlsMime,
                        )
                    }
                    // B4: manifest URLs expire (~6h) like googlevideo URLs; re-resolve, but a
                    // stale manifest still beats nothing.
                    val fresh = runCatching { api.resolveStreamableUrl(track.id, streamable.id) }.getOrNull()
                    if (fresh != null) {
                        return@stream fresh.url.toStreamMedia(
                            headers = hlsHeaders,
                            format = StreamMedia.Http.Format.Hls,
                            mimeType = hlsMime,
                        )
                    }
                    return@stream cachedHls.toStreamMedia(
                        headers = hlsHeaders,
                        format = StreamMedia.Http.Format.Hls,
                        mimeType = hlsMime,
                    )
                }
            }

            val cachedUrl = streamable.extras["url"]
            val cachedUa = streamable.extras["ua"] ?: YtmClients.VISIONOS.userAgent
            val mime = streamable.extras["mime"] ?: streamable.mimeType
            if (!cachedUrl.isNullOrBlank()) {
                if (!streamIsStale(streamable.extras)) {
                    return@stream cachedUrl.toStreamMedia(
                        headers = mapOf("User-Agent" to cachedUa),
                        format = StreamMedia.Http.Format.Auto,
                        mimeType = mime,
                    )
                }
                // B4: googlevideo URLs expire (~6h); re-resolve for queues played much later.
                // If re-resolution fails, the stale URL still beats nothing.
                val fresh = runCatching { api.resolveStreamableUrl(track.id, streamable.id) }.getOrNull()
                if (fresh != null) {
                    return@stream fresh.url.toStreamMedia(
                        headers = mapOf("User-Agent" to fresh.userAgent),
                        format = StreamMedia.Http.Format.Auto,
                        mimeType = mime,
                    )
                }
                return@stream cachedUrl.toStreamMedia(
                    headers = mapOf("User-Agent" to cachedUa),
                    format = StreamMedia.Http.Format.Auto,
                    mimeType = mime,
                )
            }
            val resolved = api.resolveMediaFormats(track.id)
                ?: throw EchoError.Custom("no_stream", "Stream unavailable for ${track.id}").asException()
            val chosen = resolved.audioFormats.firstOrNull { "itag_${it.itag}" == streamable.id }
                ?: resolved.audioFormats.firstOrNull()
                ?: throw EchoError.Custom("no_stream", "Stream unavailable for ${track.id}").asException()
            chosen.url.toStreamMedia(
                headers = mapOf("User-Agent" to chosen.userAgent),
                format = StreamMedia.Http.Format.Auto,
                mimeType = chosen.mimeType,
            )
        }
        feed { t ->
            // A13: watch-next stays the default tab; "More by Artist" mirrors limusic's
            // more_songs() (song-filtered search on the artist name, paginated by continuation).
            tabs(
                Tab("related", "Up Next"),
                Tab("more_artist", "More by Artist"),
            )
            page { tab, cursor ->
                if (tab?.id == "more_artist") {
                    val artistName = t.artists.firstOrNull()?.name
                    if (artistName.isNullOrBlank()) {
                        return@page emptyList<StandardFeedItem>().toFeedPage()
                    }
                    val root = if (cursor != null) {
                        api.search(continuation = cursor)
                    } else {
                        cachedJsonObject(
                            cache, cacheJson, "artist-songs:$artistName", TTL_SEARCH_MS, api.isAuthenticated,
                        ) {
                            api.search(query = artistName, params = YtmSearchParams.SONGS)
                        }
                    }
                    val searchPage = YtmParsers.parseSearchPage(root)
                    val tracks = YtmParsers.collectFeedTracks(searchPage)
                        .filter { it.id != t.id }
                        .distinctBy { it.id }
                    if (tracks.isEmpty()) {
                        emptyList<StandardFeedItem>().toFeedPage(nextCursor = searchPage.nextCursor)
                    } else {
                        listOf(
                            StandardFeedItem.TrackList(
                                id = "more_artist:${t.id}",
                                title = "More by $artistName",
                                tracks = tracks,
                            )
                        ).toFeedPage(nextCursor = searchPage.nextCursor)
                    }
                } else {
                    val root = if (cursor != null) {
                        api.next(continuation = cursor)
                    } else {
                        api.next(videoId = t.id, playlistId = "RDAMVM${t.id}")
                    }
                    val page = YtmParsers.parseWatchNextTracks(root)
                    val items = page.items.filter { it.id != t.id }
                    if (items.isEmpty()) {
                        emptyList<StandardFeedItem>().toFeedPage()
                    } else {
                        listOf(
                            StandardFeedItem.TrackList(
                                id = "up_next:${t.id}",
                                title = "Up Next",
                                tracks = items,
                            )
                        ).toFeedPage(nextCursor = page.nextCursor)
                    }
                }
            }
        }
    }

    albums {
        load { partial ->
            val root = cachedJsonObject(cache, cacheJson, "album:${partial.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                api.browse(browseId = partial.id)
            }
            YtmParsers.parseAlbumHeader(partial.id, root, partial.title)
        }
        tracks { a, cursor ->
            val root = if (cursor != null) {
                api.browse(continuation = cursor)
            } else {
                cachedJsonObject(cache, cacheJson, "album-tracks:${a.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                    api.browse(browseId = a.id)
                }
            }
            YtmParsers.parseListTracks(root, parentAlbum = a)
        }
        feed { a ->
            // A13: album-screen tabs — radio-seeded recommendations plus artist-scoped
            // searches (limusic more_songs()/more_cards() equivalents).
            tabs(
                Tab("recommended", "Recommended"),
                Tab("more_artist", "More by Artist"),
                Tab("similar_albums", "Similar Albums"),
            )
            page { tab, cursor ->
                when (tab?.id) {
                    "more_artist", "similar_albums" -> {
                        val artistName = a.artists.firstOrNull()?.name
                        if (artistName.isNullOrBlank()) {
                            return@page emptyList<StandardFeedItem>().toFeedPage()
                        }
                        val params = if (tab.id == "more_artist") {
                            YtmSearchParams.SONGS
                        } else {
                            YtmSearchParams.ALBUMS
                        }
                        val root = if (cursor != null) {
                            api.search(continuation = cursor)
                        } else {
                            cachedJsonObject(
                                cache, cacheJson, "album-search:${tab.id}:$artistName", TTL_SEARCH_MS, api.isAuthenticated,
                            ) {
                                api.search(query = artistName, params = params)
                            }
                        }
                        val searchPage = YtmParsers.parseSearchPage(root)
                        if (tab.id == "similar_albums") {
                            // Drop the album the user is already looking at.
                            searchPage.copy(
                                items = searchPage.items.filterNot {
                                    (it as? StandardFeedItem.Media)?.item?.id == a.id
                                },
                            )
                        } else {
                            searchPage
                        }
                    }
                    else -> {
                        // "Recommended": seed the album radio (RDAMPL over the album's audio
                        // playlist) and serve watch-next tracks, paginated by continuation.
                        val (playlistId, seedVideoId) = albumRadioSeed(api, a)
                        val root = if (cursor != null) {
                            api.next(continuation = cursor)
                        } else {
                            api.next(videoId = seedVideoId, playlistId = playlistId)
                        }
                        val page = YtmParsers.parseWatchNextTracks(root)
                        if (page.items.isEmpty()) {
                            emptyList<StandardFeedItem>().toFeedPage(nextCursor = page.nextCursor)
                        } else {
                            listOf(
                                StandardFeedItem.TrackList(
                                    id = "recommended:${a.id}",
                                    title = "Recommended",
                                    tracks = page.items,
                                )
                            ).toFeedPage(nextCursor = page.nextCursor)
                        }
                    }
                }
            }
        }
    }

    artists {
        load { partial ->
            val root = cachedJsonObject(cache, cacheJson, "artist:${partial.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                api.browse(browseId = partial.id)
            }
            YtmParsers.parseArtistHeader(partial.id, root, partial.name)
        }
        feed { ar ->
            page { _, cursor ->
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    cachedJsonObject(cache, cacheJson, "artist-feed:${ar.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                        api.browse(browseId = ar.id)
                    }
                }
                YtmParsers.parseArtistFeed(root)
            }
        }
    }

    playlists {
        load { partial ->
            val browseId = normalizePlaylistBrowseId(partial.id)
            val root = cachedJsonObject(cache, cacheJson, "playlist:$browseId", TTL_BROWSE_MS, api.isAuthenticated) {
                api.browse(browseId = browseId)
            }
            YtmParsers.parsePlaylistHeader(partial.id, root, partial.title)
        }
        tracks { pl, cursor ->
            val root = if (cursor != null) {
                api.browse(continuation = cursor)
            } else {
                val browseId = normalizePlaylistBrowseId(pl.id)
                cachedJsonObject(cache, cacheJson, "playlist-tracks:$browseId", TTL_BROWSE_MS, api.isAuthenticated) {
                    api.browse(browseId = browseId)
                }
            }
            val page = YtmParsers.parseListTracks(root)
            // B9: jump several pages ahead in one call where the token shape allows it.
            YtmPagination.fetchPlaylistPageAhead({ token -> api.browse(continuation = token) }, page)
        }
        feed { pl ->
            // A13: "Suggestions" mirrors limusic's playlist_suggestions() radio fallback —
            // an RDAMPL radio over the playlist, minus tracks the playlist already contains.
            tabs(Tab("suggestions", "Suggestions"))
            page { _, cursor ->
                val playlistId = radioMixId("RDAMPL", pl.id)
                val root = if (cursor != null) {
                    api.next(continuation = cursor)
                } else {
                    api.next(playlistId = playlistId)
                }
                val page = YtmParsers.parseWatchNextTracks(root)
                val ownedIds = if (cursor == null) {
                    val browseId = normalizePlaylistBrowseId(pl.id)
                    val ownedRoot = cachedJsonObject(
                        cache, cacheJson, "playlist-tracks:$browseId", TTL_BROWSE_MS, api.isAuthenticated,
                    ) {
                        api.browse(browseId = browseId)
                    }
                    YtmParsers.parseListTracks(ownedRoot).items.map { it.id }.toSet()
                } else {
                    emptySet()
                }
                val items = page.items.filterNot { it.id in ownedIds }
                if (items.isEmpty()) {
                    emptyList<StandardFeedItem>().toFeedPage(nextCursor = page.nextCursor)
                } else {
                    listOf(
                        StandardFeedItem.TrackList(
                            id = "suggestions:${pl.id}",
                            title = "Suggestions",
                            tracks = items,
                        )
                    ).toFeedPage(nextCursor = page.nextCursor)
                }
            }
        }
    }

    radio {
        from { item, _ ->
            val (playlistId, seedVideoId) = when (item) {
                is dev.brahmkshatriya.echo.models.Track ->
                    "RDAMVM${item.id}" to item.id
                is dev.brahmkshatriya.echo.models.Playlist ->
                    radioMixId("RDAMPL", item.id) to null
                is dev.brahmkshatriya.echo.models.Album -> albumRadioSeed(api, item)
                else -> "RDAMVM${item.id}" to null
            }
            radio("radio:$playlistId", "${item.title} Radio") {
                cover = (item as? dev.brahmkshatriya.echo.models.MediaItem)?.cover
                extra("playlistId", playlistId)
                seedVideoId?.let { extra("videoId", it) }
            }
        }
        tracks { station, cursor ->
            val root = if (cursor != null) {
                api.next(continuation = cursor)
            } else {
                api.next(
                    videoId = station.extras["videoId"],
                    playlistId = station.extras["playlistId"] ?: station.id.removePrefix("radio:"),
                )
            }
            YtmParsers.parseWatchNextTracks(root)
        }
    }

    // Listening-history reporting: Echo fires `mark` once per play, at the threshold position.
    // Gated on the toggle + sign-in; every failure is swallowed so playback is never affected
    // (same latch semantics as limusic's history_pinged / SimpMusic's sendBackToGoogle).
    tracker {
        mark {
            thresholdMs { details ->
                historyThresholdMs(details.durationMs ?: details.track.durationMs)
            }
            handle { details ->
                if (!canReportListeningHistory(sendListeningHistory.value, api.isAuthenticated)) {
                    return@handle
                }
                val reported = runCatching {
                    api.sendListeningHistoryPing(details.track.extras)
                }.onFailure {
                    logger.warn("Failed to send listening history for ${details.track.id}")
                }.getOrDefault(false)
                if (!reported) {
                    logger.debug("Listening history ping skipped for ${details.track.id}")
                }
            }
        }
    }

    lyrics {
        forTrack { t, _ ->
            // PLAN C5: cache the lyrics-tab lookup (including "no lyrics" results)
            // so reopening lyrics does not trigger a full next() request each time.
            val cacheKey = "lyrics-id:${t.id}"
            val cached = cache.get(cacheKey, TTL_LYRICS_MS)
            val lyricsBrowseId: String? = if (cached != null) {
                cached.takeIf { it.isNotEmpty() && it != "none" }
            } else {
                val found = YtmParsers.extractLyricsBrowseId(api.next(videoId = t.id))
                cache.put(cacheKey, found ?: "none")
                found
            }
            if (lyricsBrowseId == null) return@forTrack emptyList<Lyrics>().toFeedPage()
            listOf(
                Lyrics(
                    id = lyricsBrowseId,
                    title = t.title,
                    subtitle = "YouTube Music",
                )
            ).toFeedPage()
        }
        load { lyr ->
            // Only IOS_MUSIC returns time-synced lyrics (timedLyricsModel); if that
            // profile fails or returns nothing, plain WEB_REMIX lyrics still work (C5).
            val synced = runCatching {
                val iosRoot = cachedJsonObject(cache, cacheJson, "lyrics-ios:${lyr.id}", TTL_LYRICS_MS, api.isAuthenticated) {
                    api.browse(browseId = lyr.id, profile = YtmClients.IOS_MUSIC)
                }
                YtmParsers.extractSyncedLyrics(iosRoot)
            }.getOrNull()
            if (synced != null) {
                return@load lyr.copy(subtitle = "YouTube Music (Synced)", content = synced)
            }
            val browseRoot = cachedJsonObject(cache, cacheJson, "lyrics-web:${lyr.id}", TTL_LYRICS_MS, api.isAuthenticated) {
                api.browse(browseId = lyr.id)
            }
            val text = YtmParsers.extractLyricsText(browseRoot)
                ?: return@load lyr
            lyr.copy(content = Lyrics.Simple(text))
        }
    }

    actions {
        like {
            // Like state is only known where the parser tagged it (library "Liked Songs" tab);
            // untagged items report as unliked.
            check { item -> item.extras["liked"] == "true" }
            set { item, liked ->
                when (item) {
                    is dev.brahmkshatriya.echo.models.Track -> api.rateVideo(item.id, liked)
                    else -> throw EchoError.Custom(
                        "unsupported_action", "Only songs can be liked",
                    ).asException()
                }
            }
        }
        save {
            // "saved" is tagged by the library tabs; songs are also "saved" once liked.
            check { item -> item.extras["saved"] == "true" || item.extras["liked"] == "true" }
            set { item, liked ->
                when (item) {
                    // Liked Music IS the library for songs on YouTube Music.
                    is dev.brahmkshatriya.echo.models.Track -> api.rateVideo(item.id, liked)
                    is dev.brahmkshatriya.echo.models.Album -> api.ratePlaylist(
                        item.extras["audioPlaylistId"] ?: item.id, liked,
                    )
                    else -> throw EchoError.Custom(
                        "unsupported_action", "Only songs and albums can be saved",
                    ).asException()
                }
            }
        }
        follow {
            // Follow state and count come from the artist page (subscribe button + subscriber count).
            check { item -> item.extras["subscribed"] == "true" }
            count { item -> item.extras["followerCount"]?.toLongOrNull() }
            set { item, following ->
                when (item) {
                    is dev.brahmkshatriya.echo.models.Artist -> api.subscribeChannel(item.id, following)
                    else -> throw EchoError.Custom(
                        "unsupported_action", "Only artists can be followed",
                    ).asException()
                }
            }
        }
        share { item ->
            when (item) {
                is dev.brahmkshatriya.echo.models.Track -> "https://music.youtube.com/watch?v=${item.id}"
                is dev.brahmkshatriya.echo.models.Playlist ->
                    "https://music.youtube.com/playlist?list=${item.id.removePrefix("VL")}"
                is dev.brahmkshatriya.echo.models.Album -> "https://music.youtube.com/browse/${item.id}"
                is dev.brahmkshatriya.echo.models.Artist -> "https://music.youtube.com/channel/${item.id}"
                else -> "https://music.youtube.com/"
            }
        }
    }

    links {
        resolve { url ->
            val videoId = extractQueryParam(url, "v")
            if (!videoId.isNullOrBlank()) {
                return@resolve DeepLinkTarget.Media(track(videoId, videoId))
            }
            val listId = extractQueryParam(url, "list")
            if (!listId.isNullOrBlank()) {
                // PLAN C2: only add the VL prefix to bare playlist ids; RD/VL/PL/
                // MPREb ids already carry their own prefix and must pass through.
                val playlistId = when {
                    listId.startsWith("RD") || listId.startsWith("VL") ||
                        listId.startsWith("PL") || listId.startsWith("MPREb_") -> listId
                    else -> "VL$listId"
                }
                return@resolve DeepLinkTarget.Media(playlist(playlistId, listId))
            }
            when {
                "/channel/" in url -> {
                    val id = url.substringAfter("/channel/").substringBefore("?").substringBefore("/")
                    if (id.isNotBlank()) DeepLinkTarget.Media(artist(id, id)) else null
                }
                "/browse/" in url -> {
                    val id = url.substringAfter("/browse/").substringBefore("?").substringBefore("/")
                    when {
                        id.startsWith("MPREb_") -> DeepLinkTarget.Media(album(id, id))
                        // PLAN C2: pass playlist/radio ids through without re-prefixing.
                        id.startsWith("VL") || id.startsWith("PL") || id.startsWith("RD") ->
                            DeepLinkTarget.Media(playlist(id, id))
                        else -> null
                    }
                }
                else -> null
            }
        }
    }
}

// PLAN C2: never double-prefix ids that already carry a YouTube browse prefix.
internal fun normalizePlaylistBrowseId(id: String): String = when {
    id.startsWith("MPREb_") || id.startsWith("RD") -> id
    id.startsWith("VL") || id.startsWith("PL") -> id
    else -> "VL$id"
}

// PLAN C10: browse ids that only work for a signed-in account.
private fun String.isLibraryScoped(): Boolean =
    startsWith("FEmusic_library") ||
        startsWith("FEmusic_liked") ||
        startsWith("FEmusic_subscriptions") ||
        startsWith("FEmusic_history") ||
        startsWith("FEmusic_mood")

// PLAN C3: an empty account menu means the stored cookie no longer maps to an
// account; clear it so the user gets a clean "sign in again" path.
private suspend fun verifyYtmSession(
    api: InnerTubeClient,
    creds: EchoCredentials,
    logger: EchoLogger,
) {
    val menu = runCatching { api.accountMenu() }.getOrNull() ?: return
    if (YtmParsers.parseAccountMenu(menu) != null) return
    logger.warn("YouTube Music account menu is empty; clearing expired cookie")
    api.cookie = null
    runCatching { creds.remove("ytm_cookie") }
    throw EchoError.LoginRequired.asException(
        "Your YouTube Music session has expired. Please sign in again.",
    )
}

// PLAN C7: cache player resolutions per video so reloading a track does not
// re-run the multi-client resolve; successful results only, short TTL.
// B4 metadata (resolvedAt/expiresAt) travels in the envelope so cached entries
// still know when their URLs go stale.
private suspend fun resolveMediaFormatsCached(
    api: InnerTubeClient,
    cache: YtmResponseCache,
    json: Json,
    videoId: String,
    ttlMillis: Long,
): YtmResolvedMedia {
    val key = "player:${Sha1.hex(videoId)}"
    cache.get(key, ttlMillis)?.let { raw ->
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
        val playerRoot = root?.obj("playerRoot")
        if (playerRoot != null) {
            val userAgent = root.str("userAgent") ?: YtmClients.VISIONOS.userAgent
            return YtmResolvedMedia(
                playerRoot,
                YtmParsers.extractAudioFormats(playerRoot, userAgent),
                YtmParsers.extractVideoFormats(playerRoot, userAgent),
                hlsFormats = parseCachedHlsFormats(root, userAgent),
                clientName = root.str("clientName") ?: "UNKNOWN",
                resolvedAtMs = root.lng("resolvedAtMs") ?: nowEpochMs(),
                expiresAtMs = root.lng("expiresAtMs"),
                cipheredFormatCount = root.int("cipheredFormatCount") ?: 0,
            )
        }
    }
    val resolved = api.resolveMediaFormats(videoId)
    if (
        resolved.audioFormats.isNotEmpty() ||
        resolved.videoFormats.isNotEmpty() ||
        resolved.hlsFormats.isNotEmpty()
    ) {
        val envelope = buildJsonObject {
            put("userAgent", (api.lastPlayerProfile ?: YtmClients.VISIONOS).userAgent)
            put("clientName", resolved.clientName)
            put("playerRoot", resolved.playerRoot)
            put("resolvedAtMs", resolved.resolvedAtMs)
            put("expiresAtMs", resolved.expiresAtMs)
            put("cipheredFormatCount", resolved.cipheredFormatCount)
            // HLS rendition URLs are not derivable from playerRoot alone, so they ride the envelope.
            put("hlsFormats", buildJsonArray {
                resolved.hlsFormats.forEach { fmt ->
                    add(
                        buildJsonObject {
                            put("url", fmt.url)
                            put("mimeType", fmt.mimeType)
                            put("userAgent", fmt.userAgent)
                            fmt.itag?.let { put("itag", it) }
                            put("isAudioOnly", fmt.isAudioOnly)
                            put("bitrate", fmt.bitrate)
                        },
                    )
                }
            })
        }
        cache.put(key, json.encodeToString(JsonObject.serializer(), envelope))
    }
    return resolved
}

/** Reads the cached [YtmResolvedMedia.hlsFormats] envelope field back (additive; absent = none). */
private fun parseCachedHlsFormats(root: JsonObject, fallbackUserAgent: String): List<YtmHlsFormat> =
    root.arr("hlsFormats")?.mapNotNull { el ->
        val o = el.asObj() ?: return@mapNotNull null
        val url = o.str("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        YtmHlsFormat(
            url = url,
            mimeType = o.str("mimeType") ?: HLS_MANIFEST_MIME,
            userAgent = o.str("userAgent") ?: fallbackUserAgent,
            itag = o.int("itag"),
            isAudioOnly = o.str("isAudioOnly")?.toBoolean() ?: false,
            bitrate = o.int("bitrate") ?: 0,
        )
    }.orEmpty()

private const val STREAM_EXPIRY_MARGIN_MS = 10 * 60 * 1000L
private const val STREAM_MAX_CACHED_AGE_MS = 5 * 60 * 60 * 1000L

/** B4: true when a cached stream URL is expired or close enough to expiry to refresh. */
private fun streamIsStale(extras: Map<String, String>): Boolean {
    val now = nowEpochMs()
    extras["expiresAtMs"]?.toLongOrNull()?.let { return now >= it - STREAM_EXPIRY_MARGIN_MS }
    extras["fetchedAtMs"]?.toLongOrNull()?.let { return now - it > STREAM_MAX_CACHED_AGE_MS }
    return false
}

/**
 * Build an RD mix id from a raw playlist id defensively: strip a single VL prefix and pass
 * already-RD ids through untouched (interacts with C2 — never produce VLRD... ids).
 */
internal fun radioMixId(prefix: String, rawId: String): String {
    val id = rawId.removePrefix("radio:").removePrefix("VL")
    return if (id.startsWith("RD")) id else prefix + id
}

/**
 * Seed an album radio: prefer RDAMPL over the album's own audio playlist (OLAK5uy_…),
 * falling back to RDAMVM over the album's first track. Returns (playlistId, seedVideoId).
 */
private suspend fun albumRadioSeed(
    api: InnerTubeClient,
    album: dev.brahmkshatriya.echo.models.Album,
): Pair<String, String?> {
    val root = runCatching { api.browse(browseId = album.id) }.getOrNull()
    if (root != null) {
        YtmParsers.extractAlbumAudioPlaylistId(root)?.let { audioPlaylist ->
            return radioMixId("RDAMPL", audioPlaylist) to null
        }
        val firstTrack = YtmParsers.parseListTracks(root).items.firstOrNull()
        if (firstTrack != null) {
            return "RDAMVM${firstTrack.id}" to firstTrack.id
        }
    }
    throw EchoError.Network(message = "Failed to seed radio for album ${album.id}").asException()
}

private fun extractQueryParam(url: String, key: String): String? {
    val query = url.substringAfter("?", "").substringBefore("#")
    if (query.isEmpty()) return null
    for (pair in query.split("&")) {
        val k = pair.substringBefore("=")
        if (k == key) return pair.substringAfter("=", "").takeIf { it.isNotBlank() }
    }
    return null
}
