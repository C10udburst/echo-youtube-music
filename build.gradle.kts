plugins {
    id("dev.brahmkshatriya.echo.wasm") version "1.0.0"
}

echoExtensionRepo {
    packageId = "dev.brahmkshatriya.echo.extension.ytm"
    version = "1.0.0"
    versionCode = 1
    minEchoVersion = "0.1.0"
    author("Echo Community", "https://github.com/Tris4520/Echo-YTM")
    repoUrl = "https://github.com/Tris4520/Echo-YTM"
    license = "GPL-3.0"

    extension("ytm") {
        name = "YouTube Music"
        description = "Stream songs, albums, artists, playlists, radio, and lyrics from YouTube Music"
        // D2: icon shipped from src/commonMain/resources/assets (plugin asset root).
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
                "ytimg.com",
                "*.ytimg.com",
            )
            storage()
            credentials()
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