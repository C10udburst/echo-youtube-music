package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.SettingProperty
import dev.brahmkshatriya.echo.dsl.SettingsScope
import kotlin.properties.ReadOnlyProperty

/**
 * Client profiles (versions, User-Agent strings) as settings-driven configuration.
 *
 * Declares one text setting per bundled client profile — `client.<id>.version` and
 * `client.<id>.user_agent` — defaulting to the bundled values, so versions can be updated
 * without a code change when YouTube retires an old client. New clients (or other per-client
 * knobs) just add a property pair here and an entry in [YtmClients.ALL].
 *
 * All of these live under one collapsible `settings.category` so they don't clutter the
 * extension's settings page. Region/language (`gl`/`hl`) settings stay top-level.
 */
internal class YtmClientConfig(settings: SettingsScope) {
    private class ClientProps(
        val webRemixVersion: ReadOnlyProperty<Any?, SettingProperty<String>>,
        val webRemixUserAgent: ReadOnlyProperty<Any?, SettingProperty<String>>,
        val iosMusicVersion: ReadOnlyProperty<Any?, SettingProperty<String>>,
        val iosMusicUserAgent: ReadOnlyProperty<Any?, SettingProperty<String>>,
        val visionosVersion: ReadOnlyProperty<Any?, SettingProperty<String>>,
        val visionosUserAgent: ReadOnlyProperty<Any?, SettingProperty<String>>,
        val androidVr65Version: ReadOnlyProperty<Any?, SettingProperty<String>>,
        val androidVr65UserAgent: ReadOnlyProperty<Any?, SettingProperty<String>>,
        val androidVr61Version: ReadOnlyProperty<Any?, SettingProperty<String>>,
        val androidVr61UserAgent: ReadOnlyProperty<Any?, SettingProperty<String>>,
        val iphoneVersion: ReadOnlyProperty<Any?, SettingProperty<String>>,
        val iphoneUserAgent: ReadOnlyProperty<Any?, SettingProperty<String>>,
    )

    private val props = settings.category(
        key = "clients",
        title = "Client & user agent overrides",
        summary = "Advanced InnerTube client versions and User-Agent strings. " +
            "Only change these if playback or metadata breaks.",
    ) {
        ClientProps(
            webRemixVersion = text(
                key = "client.web_remix.version",
                title = "WEB_REMIX client version",
                default = YtmClients.WEB_REMIX.clientVersion,
                hint = "InnerTube clientVersion sent for WEB_REMIX.",
            ),
            webRemixUserAgent = text(
                key = "client.web_remix.user_agent",
                title = "WEB_REMIX User-Agent",
                default = YtmClients.WEB_REMIX.userAgent,
                hint = "User-Agent header sent for WEB_REMIX.",
            ),
            iosMusicVersion = text(
                key = "client.ios_music.version",
                title = "IOS_MUSIC client version",
                default = YtmClients.IOS_MUSIC.clientVersion,
                hint = "InnerTube clientVersion sent for IOS_MUSIC.",
            ),
            iosMusicUserAgent = text(
                key = "client.ios_music.user_agent",
                title = "IOS_MUSIC User-Agent",
                default = YtmClients.IOS_MUSIC.userAgent,
                hint = "User-Agent header sent for IOS_MUSIC.",
            ),
            visionosVersion = text(
                key = "client.visionos.version",
                title = "VISIONOS client version",
                default = YtmClients.VISIONOS.clientVersion,
                hint = "InnerTube clientVersion sent for VISIONOS.",
            ),
            visionosUserAgent = text(
                key = "client.visionos.user_agent",
                title = "VISIONOS User-Agent",
                default = YtmClients.VISIONOS.userAgent,
                hint = "User-Agent header sent for VISIONOS.",
            ),
            androidVr65Version = text(
                key = "client.android_vr_1_65_10.version",
                title = "ANDROID_VR 1.65 client version",
                default = YtmClients.ANDROID_VR_1_65_10.clientVersion,
                hint = "InnerTube clientVersion sent for the ANDROID_VR 1.65 fallback.",
            ),
            androidVr65UserAgent = text(
                key = "client.android_vr_1_65_10.user_agent",
                title = "ANDROID_VR 1.65 User-Agent",
                default = YtmClients.ANDROID_VR_1_65_10.userAgent,
                hint = "User-Agent header sent for the ANDROID_VR 1.65 fallback.",
            ),
            androidVr61Version = text(
                key = "client.android_vr_1_61_48.version",
                title = "ANDROID_VR 1.61 client version",
                default = YtmClients.ANDROID_VR_1_61_48.clientVersion,
                hint = "InnerTube clientVersion sent for the ANDROID_VR 1.61 fallback.",
            ),
            androidVr61UserAgent = text(
                key = "client.android_vr_1_61_48.user_agent",
                title = "ANDROID_VR 1.61 User-Agent",
                default = YtmClients.ANDROID_VR_1_61_48.userAgent,
                hint = "User-Agent header sent for the ANDROID_VR 1.61 fallback.",
            ),
            iphoneVersion = text(
                key = "client.iphone.version",
                title = "iPhone (IOS) client version",
                default = YtmClients.IPHONE.clientVersion,
                hint = "InnerTube clientVersion sent for the iPhone (IOS) HLS client.",
            ),
            iphoneUserAgent = text(
                key = "client.iphone.user_agent",
                title = "iPhone (IOS) User-Agent",
                default = YtmClients.IPHONE.userAgent,
                hint = "User-Agent header sent for the iPhone (IOS) HLS client.",
            ),
        )
    }

    private val webRemixVersion by props.webRemixVersion
    private val webRemixUserAgent by props.webRemixUserAgent
    private val iosMusicVersion by props.iosMusicVersion
    private val iosMusicUserAgent by props.iosMusicUserAgent
    private val visionosVersion by props.visionosVersion
    private val visionosUserAgent by props.visionosUserAgent
    private val androidVr65Version by props.androidVr65Version
    private val androidVr65UserAgent by props.androidVr65UserAgent
    private val androidVr61Version by props.androidVr61Version
    private val androidVr61UserAgent by props.androidVr61UserAgent
    private val iphoneVersion by props.iphoneVersion
    private val iphoneUserAgent by props.iphoneUserAgent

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