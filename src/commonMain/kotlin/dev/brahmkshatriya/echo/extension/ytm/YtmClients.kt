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
)

internal object YtmClients {
    const val ORIGIN = "https://music.youtube.com"
    const val REFERER = "https://music.youtube.com/"
    const val USER_AGENT_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

    // Matched to MetrolistGroup/innertubex
    val WEB_REMIX = YtmClientProfile(
        id = "web_remix",
        clientName = "WEB_REMIX",
        clientVersion = "1.20260707.12.00",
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
    // profile carries clientName "IOS" under the id "iphone". It is the identity that serves HLS
    // (streamingData.hlsManifestUrl) to anonymous requests; its adaptiveFormats are SABR-only
    // (no plain url / signatureCipher), so the HLS manifest is its only playable output. Profile
    // matched to MetrolistGroup/innertubex YouTubeClient.IOS.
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

    val ANDROID_VR_1_61_48 = YtmClientProfile(
        id = "android_vr_1_61_48",
        clientName = "ANDROID_VR",
        clientVersion = "1.61.48",
        clientId = "28",
        userAgent =
            "com.google.android.apps.youtube.vr.oculus/1.61.48 " +
                "(Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1; Cronet/132.0.6808.3)",
        osName = "Android",
        osVersion = "12",
        deviceMake = "Oculus",
        deviceModel = "Quest 3",
        androidSdkVersion = "32",
        includeUserAgentInContext = true,
    )

    /** Every bundled profile, in the order settings are declared for them (B7). */
    val ALL: List<YtmClientProfile> = listOf(
        WEB_REMIX,
        IOS_MUSIC,
        VISIONOS,
        ANDROID_VR_1_65_10,
        ANDROID_VR_1_61_48,
        IPHONE,
    )

    // IPHONE (HLS) sits after the plain-URL clients and before WEB_REMIX (the ciphered last
    // resort): when every direct client refuses, an HLS manifest still plays where WEB_REMIX's
    // ciphered formats cannot be deciphered.
    val PLAYER_FALLBACKS: List<YtmClientProfile> = listOf(
        VISIONOS,
        ANDROID_VR_1_65_10,
        ANDROID_VR_1_61_48,
        IPHONE,
    )

    /** Full resolver order: the no-login clients first, WEB_REMIX as the last resort (B2). */
    val PLAYER_CLIENTS: List<YtmClientProfile> = PLAYER_FALLBACKS + WEB_REMIX
}

/** Per-client version/User-Agent overrides sourced from settings (B7). */
internal data class YtmClientOverride(
    val version: String? = null,
    val userAgent: String? = null,
)

/** Settings-driven version/User-Agent substitution for a bundled client profile (B7). */
internal fun YtmClientProfile.withClientOverride(override: YtmClientOverride?): YtmClientProfile {
    if (override == null) return this
    return copy(
        clientVersion = override.version?.takeIf { it.isNotBlank() } ?: clientVersion,
        userAgent = override.userAgent?.takeIf { it.isNotBlank() } ?: userAgent,
    )
}

