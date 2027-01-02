plugins {
    id("dev.brahmkshatriya.echo.wasm") version "1.2.0"
}

echoExtensionRepo {
    packageId = "dev.brahmkshatriya.echo.extension.ytm"
    version = "1.0.0"
    versionCode = 1
    minEchoVersion = "0.1.0"
    author("Echo Community", "https://github.com/C10udburst/echo-youtube-music")
    repoUrl = "https://github.com/C10udburst/echo-youtube-music"
    license = "GPL-3.0"

    extension("ytm") {
        name = "YouTube Music"
        description = "Stream songs, albums, artists, playlists, radio, and lyrics from YouTube Music"
        icon = "assets/icon.png"
        tags("music", "streaming", "youtube", "ytm")

        permissions {
            http(
                "music.youtube.com",
                "youtube.com",
                "*.youtube.com",
                "googlevideo.com",
                "*.googlevideo.com",
                "googleusercontent.com",
                "*.googleusercontent.com",
                "ggpht.com",
                "*.ggpht.com",
                "gstatic.com",
                "*.gstatic.com",
                "ytimg.com",
                "*.ytimg.com",
                // The music.youtube.com HTML bootstrap can redirect through the consent wall,
                // which hops via google.com in some regions; without this the redirect chain
                // fails the permission check and visitorData rotation silently no-ops.
                "google.com",
                "*.google.com",
            )
            webView(
                "music.youtube.com",
                "youtube.com",
                "*.youtube.com",
                "google.com",
                "*.google.com",
                "accounts.google.com",
            )
        }

        links {
            https("music.youtube.com")
            http("music.youtube.com")
        }
    }
}
