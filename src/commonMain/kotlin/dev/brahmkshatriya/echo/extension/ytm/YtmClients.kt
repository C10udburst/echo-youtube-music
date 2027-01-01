package dev.brahmkshatriya.echo.extension.ytm

internal data class YtmClientProfile(
    val id: String,
    val clientName: String,
    val clientVersion: String,
    val clientId: String,
    val userAgent: String,
    val osName: String? = null,
    val osVersion: String? = null,
    val deviceMake: String? = null,
    val deviceModel: String? = null,
    val androidSdkVersion: String? = null,
    val platform: String? = null,
    val includeUserAgentInContext: Boolean = false,
    val loginSupported: Boolean = false,
    val baseUrl: String = YtmClients.ORIGIN,
)

internal object YtmClients {
    const val ORIGIN = "https://music.youtube.com"
    const val REFERER = "https://music.youtube.com/"
    const val YOUTUBE_ORIGIN = "https://www.youtube.com"
    const val USER_AGENT_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

    // Matched to live music.youtube.com WEB_REMIX web client (verified 2027-01-01)
    val WEB_REMIX = YtmClientProfile(
        id = "web_remix",
        clientName = "WEB_REMIX",
        clientVersion = "1.20261213.16.00",
        clientId = "67",
        userAgent = USER_AGENT_WEB,
        loginSupported = true,
    )

    // Only the iOS Music client receives time-synced lyrics (timedLyricsModel)
    val IOS_MUSIC = YtmClientProfile(
        id = "ios_music",
        clientName = "IOS_MUSIC",
        clientVersion = "7.27.0",
        clientId = "26",
        userAgent = "com.google.ios.youtubemusic/7.27.0 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X;)",
        osName = "iPhone",
        osVersion = "18.1.0.22B83",
        deviceMake = "Apple",
        deviceModel = "iPhone16,2",
        platform = "MOBILE",
    )

    // YouTube iOS (iPhone). NOTE: the InnerTube clientName is "IOS" — the literal "IPHONE"
    // is rejected by InnerTube with HTTP 400 INVALID_ARGUMENT (verified live 2026-12), so this
    // profile carries clientName "IOS" under the id "iphone". As of 2026-12-28 (verified live)
    // it answers with SABR-only adaptiveFormats — no plain url, no signatureCipher, and no
    // hlsManifestUrl (the payload lives behind streamingData.serverAbrStreamingUrl, which this
    // extension cannot open); older versions like 20.10.4 still served plain URLs. Kept in the
    // chain because refusal behavior varies by response/region. Profile matched to
    // MetrolistGroup/innertubex YouTubeClient.IOS.
    val IPHONE = YtmClientProfile(
        id = "iphone",
        clientName = "IOS",
        clientVersion = "21.26.4",
        clientId = "5",
        userAgent = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        osName = "iPhone",
        osVersion = "18.3.2.22D82",
        deviceMake = "Apple",
        deviceModel = "iPhone16,2",
        includeUserAgentInContext = true,
    )

    val VISIONOS = YtmClientProfile(
        id = "visionos",
        clientName = "VISIONOS",
        clientVersion = "1.02",
        clientId = "101",
        userAgent =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        osName = "visionOS",
        osVersion = "26.5.23O471",
        deviceMake = "Apple",
        deviceModel = "RealityDevice17,1",
    )

    val ANDROID_VR_1_65_10 = YtmClientProfile(
        id = "android_vr_1_65_10",
        clientName = "ANDROID_VR",
        clientVersion = "1.65.10",
        clientId = "28",
        userAgent =
            "com.google.android.apps.youtube.vr.oculus/1.65.10 " +
                "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
        osName = "Android",
        osVersion = "12L",
        deviceMake = "Oculus",
        deviceModel = "Quest 3",
        androidSdkVersion = "32",
        includeUserAgentInContext = true,
    )

    // Downgraded TVHTML5 (5.x): yt-dlp's primary authenticated Premium client; supports cookie
    // auth and serves 256 kbps Premium audio (itag 141 AAC / 774 Opus) without requiring PO tokens
    // for Premium accounts once signatureCipher is deciphered via base.js.
    val TV_DOWNGRADED = YtmClientProfile(
        id = "tv_downgraded",
        clientName = "TVHTML5",
        clientVersion = "5.20261213",
        clientId = "7",
        userAgent =
            "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold " +
                "(unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)",
        loginSupported = true,
        baseUrl = YOUTUBE_ORIGIN,
    )

    /** Every bundled profile. */
    val ALL: List<YtmClientProfile> = listOf(
        WEB_REMIX,
        TV_DOWNGRADED,
        IOS_MUSIC,
        VISIONOS,
        ANDROID_VR_1_65_10,
        IPHONE,
    )

    /** Cookie-authenticated web/TV clients tried first when signed in to unlock 256k Premium audio. */
    val PREMIUM_AUTH_CLIENTS: List<YtmClientProfile> = listOf(
        WEB_REMIX,
        TV_DOWNGRADED,
    )

    // IPHONE sits after the plain-URL clients and before WEB_REMIX (the ciphered last
    // resort): it sometimes serves plain URLs (older responses/regions), and its SABR-only
    // answers are diagnosed explicitly (sabr_only) instead of failing opaquely.
    val PLAYER_FALLBACKS: List<YtmClientProfile> = listOf(
        VISIONOS,
        ANDROID_VR_1_65_10,
        IPHONE,
    )

    /** Full resolver order: the no-login clients first, WEB_REMIX as the last resort. */
    val PLAYER_CLIENTS: List<YtmClientProfile> = PLAYER_FALLBACKS + WEB_REMIX
}
