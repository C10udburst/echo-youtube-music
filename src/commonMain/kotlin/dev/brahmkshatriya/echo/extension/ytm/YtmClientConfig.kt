package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.SettingsScope

/**
 * Client profiles (versions, User-Agent strings) as settings-driven configuration.
 *
 * Declares one text setting per bundled client profile — `client.<id>.version` and
 * `client.<id>.user_agent` — defaulting to the bundled values, so versions can be updated
 * without a code change when YouTube retires an old client. New clients (or other per-client
 * knobs) just add a property pair here and an entry in [YtmClients.ALL].
 *
 * Region/language (`gl`/`hl`) settings are deliberately NOT declared here — they live with the
 * region/language settings feature; this mechanism is the place they would plug into.
 */
internal class YtmClientConfig(settings: SettingsScope) {
    private val webRemixVersion by settings.text(
        key = "client.web_remix.version",
        title = "WEB_REMIX client version",
        default = YtmClients.WEB_REMIX.clientVersion,
        hint = "InnerTube clientVersion sent for WEB_REMIX.",
    )
    private val webRemixUserAgent by settings.text(
        key = "client.web_remix.user_agent",
        title = "WEB_REMIX User-Agent",
        default = YtmClients.WEB_REMIX.userAgent,
        hint = "User-Agent header sent for WEB_REMIX.",
    )

    private val iosMusicVersion by settings.text(
        key = "client.ios_music.version",
        title = "IOS_MUSIC client version",
        default = YtmClients.IOS_MUSIC.clientVersion,
        hint = "InnerTube clientVersion sent for IOS_MUSIC.",
    )
    private val iosMusicUserAgent by settings.text(
        key = "client.ios_music.user_agent",
        title = "IOS_MUSIC User-Agent",
        default = YtmClients.IOS_MUSIC.userAgent,
        hint = "User-Agent header sent for IOS_MUSIC.",
    )

    private val visionosVersion by settings.text(
        key = "client.visionos.version",
        title = "VISIONOS client version",
        default = YtmClients.VISIONOS.clientVersion,
        hint = "InnerTube clientVersion sent for VISIONOS.",
    )
    private val visionosUserAgent by settings.text(
        key = "client.visionos.user_agent",
        title = "VISIONOS User-Agent",
        default = YtmClients.VISIONOS.userAgent,
        hint = "User-Agent header sent for VISIONOS.",
    )

    private val androidVr65Version by settings.text(
        key = "client.android_vr_1_65_10.version",
        title = "ANDROID_VR 1.65 client version",
        default = YtmClients.ANDROID_VR_1_65_10.clientVersion,
        hint = "InnerTube clientVersion sent for the ANDROID_VR 1.65 fallback.",
    )
    private val androidVr65UserAgent by settings.text(
        key = "client.android_vr_1_65_10.user_agent",
        title = "ANDROID_VR 1.65 User-Agent",
        default = YtmClients.ANDROID_VR_1_65_10.userAgent,
        hint = "User-Agent header sent for the ANDROID_VR 1.65 fallback.",
    )

    private val iphoneVersion by settings.text(
        key = "client.iphone.version",
        title = "iPhone (IOS) client version",
        default = YtmClients.IPHONE.clientVersion,
        hint = "InnerTube clientVersion sent for the iPhone (IOS) HLS client.",
    )
    private val iphoneUserAgent by settings.text(
        key = "client.iphone.user_agent",
        title = "iPhone (IOS) User-Agent",
        default = YtmClients.IPHONE.userAgent,
        hint = "User-Agent header sent for the iPhone (IOS) HLS client.",
    )

    private val androidVr61Version by settings.text(
        key = "client.android_vr_1_61_48.version",
        title = "ANDROID_VR 1.61 client version",
        default = YtmClients.ANDROID_VR_1_61_48.clientVersion,
        hint = "InnerTube clientVersion sent for the ANDROID_VR 1.61 fallback.",
    )
    private val androidVr61UserAgent by settings.text(
        key = "client.android_vr_1_61_48.user_agent",
        title = "ANDROID_VR 1.61 User-Agent",
        default = YtmClients.ANDROID_VR_1_61_48.userAgent,
        hint = "User-Agent header sent for the ANDROID_VR 1.61 fallback.",
    )

    /** Pushes current setting values into the client (call on start and on any change). */
    fun applyTo(api: InnerTubeClient) {
        val current = mapOf(
            "web_remix" to (webRemixVersion.value to webRemixUserAgent.value),
            "ios_music" to (iosMusicVersion.value to iosMusicUserAgent.value),
            "visionos" to (visionosVersion.value to visionosUserAgent.value),
            "android_vr_1_65_10" to (androidVr65Version.value to androidVr65UserAgent.value),
            "android_vr_1_61_48" to (androidVr61Version.value to androidVr61UserAgent.value),
            "iphone" to (iphoneVersion.value to iphoneUserAgent.value),
        )
        val overrides = buildMap {
            for (profile in YtmClients.ALL) {
                val (version, userAgent) = current[profile.id] ?: continue
                val v = version.trim().takeIf { it.isNotEmpty() }
                val ua = userAgent.trim().takeIf { it.isNotEmpty() }
                if (v != null || ua != null) {
                    put(profile.id, YtmClientOverride(version = v, userAgent = ua))
                }
            }
        }
        api.clientOverrides = overrides
    }
}
