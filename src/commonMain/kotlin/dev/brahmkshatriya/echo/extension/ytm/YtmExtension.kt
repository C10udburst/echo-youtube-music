package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.Extension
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
import dev.brahmkshatriya.echo.models.WebProfile
import dev.brahmkshatriya.echo.models.album
import dev.brahmkshatriya.echo.models.artist
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.radio
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toStreamMedia
import dev.brahmkshatriya.echo.models.track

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

    onStart {
        api.gl = regionSetting.value
        api.hl = languageSetting.value
        val savedCookie = runCatching { credentials.get("ytm_cookie") }.getOrNull()
        if (!savedCookie.isNullOrBlank()) {
            api.cookie = savedCookie
            log.info("YouTube Music extension started (${info.version}) [signed in=${api.isAuthenticated}]")
        } else {
            log.info("YouTube Music extension started (${info.version}) [guest]")
        }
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
            stopUrlPattern = "^https://music\\.youtube\\.com(/|\\?|$)"
            captureCookieUrls = listOf(
                "https://music.youtube.com",
                "https://www.youtube.com",
                "https://youtube.com",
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
                    api.browse(browseId = browseId, params = params)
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
            )
            page { tab, cursor ->
                if (!api.isAuthenticated) {
                    throw EchoError.LoginRequired.asException("Sign in to view your YouTube Music library")
                }
                val browseId = tab?.extras?.get("browseId") ?: "FEmusic_liked_playlists"
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    api.browse(browseId = browseId)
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
                val root = api.searchSuggestions(query)
                YtmParsers.parseSearchSuggestions(root)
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
                    api.search(continuation = cursor)
                } else {
                    api.search(query = query, params = tab?.extras?.get("params"))
                }
                YtmParsers.parseSearchPage(root)
            }
        }
    }

    feeds {
        feed { ref ->
            page { _, cursor ->
                val browseId = ref.extras["browseId"] ?: ref.id
                val params = ref.extras["params"]
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    api.browse(browseId = browseId, params = params)
                }
                YtmParsers.parseHomePage(root, isFirstPage = false)
            }
        }
    }

    tracks {
        load { partial ->
            val resolved = api.resolveMediaFormats(partial.id)
                ?: throw EchoError.Network(message = "Failed to load track ${partial.id}").asException()
            if (resolved.audioFormats.isEmpty() && resolved.videoFormats.isEmpty()) {
                val reason = resolved.playerRoot.obj("playabilityStatus")?.str("reason")
                    ?: "No direct audio or video stream available"
                throw EchoError.Custom("no_stream", reason).asException()
            }
            YtmParsers.extractTrackFromPlayer(
                partial,
                resolved.playerRoot,
                resolved.audioFormats,
                resolved.videoFormats,
            )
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

            val cachedUrl = streamable.extras["url"]
            val cachedUa = streamable.extras["ua"] ?: YtmClients.VISIONOS.userAgent
            val mime = streamable.extras["mime"] ?: streamable.mimeType
            if (!cachedUrl.isNullOrBlank()) {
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
            page { _, cursor ->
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

    albums {
        load { partial ->
            val root = api.browse(browseId = partial.id)
            YtmParsers.parseAlbumHeader(partial.id, root, partial.title)
        }
        tracks { a, cursor ->
            val root = if (cursor != null) {
                api.browse(continuation = cursor)
            } else {
                api.browse(browseId = a.id)
            }
            YtmParsers.parseListTracks(root, parentAlbum = a)
        }
    }

    artists {
        load { partial ->
            val root = api.browse(browseId = partial.id)
            YtmParsers.parseArtistHeader(partial.id, root, partial.name)
        }
        feed { ar ->
            page { _, cursor ->
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    api.browse(browseId = ar.id)
                }
                YtmParsers.parseArtistFeed(root)
            }
        }
    }

    playlists {
        load { partial ->
            val browseId = normalizePlaylistBrowseId(partial.id)
            val root = api.browse(browseId = browseId)
            YtmParsers.parsePlaylistHeader(partial.id, root, partial.title)
        }
        tracks { pl, cursor ->
            val root = if (cursor != null) {
                api.browse(continuation = cursor)
            } else {
                api.browse(browseId = normalizePlaylistBrowseId(pl.id))
            }
            YtmParsers.parseListTracks(root)
        }
    }

    radio {
        from { item, _ ->
            val playlistId = when (item) {
                is dev.brahmkshatriya.echo.models.Track -> "RDAMVM${item.id}"
                is dev.brahmkshatriya.echo.models.Playlist -> "RDAMPL${item.id.removePrefix("VL")}"
                else -> "RDAMVM${item.id}"
            }
            radio("radio:$playlistId", "${item.title} Radio") {
                cover = (item as? dev.brahmkshatriya.echo.models.MediaItem)?.cover
                extra("playlistId", playlistId)
                if (item is dev.brahmkshatriya.echo.models.Track) extra("videoId", item.id)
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

    lyrics {
        forTrack { t, _ ->
            val nextRoot = api.next(videoId = t.id)
            val lyricsBrowseId = YtmParsers.extractLyricsBrowseId(nextRoot)
                ?: return@forTrack emptyList<Lyrics>().toFeedPage()
            listOf(
                Lyrics(
                    id = lyricsBrowseId,
                    title = t.title,
                    subtitle = "YouTube Music",
                )
            ).toFeedPage()
        }
        load { lyr ->
            // Only IOS_MUSIC returns time-synced lyrics (timedLyricsModel); fall back to plain WEB_REMIX lyrics.
            val synced = runCatching {
                val iosRoot = api.browse(browseId = lyr.id, profile = YtmClients.IOS_MUSIC)
                YtmParsers.extractSyncedLyrics(iosRoot)
            }.getOrNull()
            if (synced != null) {
                return@load lyr.copy(subtitle = "YouTube Music (Synced)", content = synced)
            }
            val browseRoot = api.browse(browseId = lyr.id)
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
                return@resolve DeepLinkTarget.Media(playlist("VL$listId", listId))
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
                        id.startsWith("VL") -> DeepLinkTarget.Media(playlist(id, id))
                        else -> null
                    }
                }
                else -> null
            }
        }
    }
}

private fun normalizePlaylistBrowseId(id: String): String =
    if (id.startsWith("VL") || id.startsWith("MPREb_") || id.startsWith("RD")) id else "VL$id"

private fun extractQueryParam(url: String, key: String): String? {
    val query = url.substringAfter("?", "").substringBefore("#")
    if (query.isEmpty()) return null
    for (pair in query.split("&")) {
        val k = pair.substringBefore("=")
        if (k == key) return pair.substringAfter("=", "").takeIf { it.isNotBlank() }
    }
    return null
}
