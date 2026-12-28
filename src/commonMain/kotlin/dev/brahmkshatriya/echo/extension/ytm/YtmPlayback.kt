package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.asException
import kotlinx.serialization.json.JsonObject

/** Why a given client could not serve a track (diagnostics). */
internal enum class YtmPlaybackIssue {
    LOGIN_REQUIRED,
    AGE_RESTRICTED,
    REGION_BLOCKED,
    BOT_CHECK,
    UNAVAILABLE,
    GENERIC,
}

/** Classifies an InnerTube `playabilityStatus` block. */
internal data class YtmPlayability(
    val status: String?,
    val reason: String?,
    val issue: YtmPlaybackIssue?,
) {
    val isOk: Boolean get() = issue == null
    val detail: String get() = listOfNotNull(status, reason).joinToString(": ")
}

internal object YtmPlayabilityMapper {
    fun evaluate(root: JsonObject): YtmPlayability {
        val ps = root.obj("playabilityStatus")
        val status = ps?.str("status")
        val reason = ps?.str("reason")?.takeIf { it.isNotBlank() }
        if (status == null || status == "OK") return YtmPlayability(status, reason, null)
        // Reason keywords first: age gates and bot checks often arrive as LOGIN_REQUIRED or ERROR.
        val issue = classifyReason(reason) ?: when (status) {
            "LOGIN_REQUIRED" -> YtmPlaybackIssue.LOGIN_REQUIRED
            "AGE_VERIFIED", "AGE_CHECK_REQUIRED" -> YtmPlaybackIssue.AGE_RESTRICTED
            "UNPLAYABLE" -> YtmPlaybackIssue.UNAVAILABLE
            else -> YtmPlaybackIssue.GENERIC
        }
        return YtmPlayability(status, reason, issue)
    }

    private fun classifyReason(reason: String?): YtmPlaybackIssue? {
        if (reason.isNullOrBlank()) return null
        val r = reason.lowercase()
        return when {
            r.contains("bot") || r.contains("captcha") || r.contains("unusual") ||
                r.contains("automated") || r.contains("confirm you") ||
                r.contains("sign in to confirm") -> YtmPlaybackIssue.BOT_CHECK
            r.contains("age-restricted") || r.contains("age restricted") ||
                r.contains("age verify") || r.contains("age-verified") ||
                r.contains("age check") || r.contains("mature content") ||
                r.contains("inappropriate content") -> YtmPlaybackIssue.AGE_RESTRICTED
            r.contains("country") || r.contains("region") || r.contains("geo") ||
                r.contains("licensed") || r.contains("not available in your") ->
                YtmPlaybackIssue.REGION_BLOCKED
            r.contains("private") || r.contains("removed") || r.contains("deleted") ||
                r.contains("unavailable") || r.contains("broken") -> YtmPlaybackIssue.UNAVAILABLE
            else -> null
        }
    }

    /** The user-facing error for a refusal: specific codes + reasons, not a bare no_stream. */
    fun toException(issue: YtmPlaybackIssue, status: String?, reason: String?): Exception {
        val why = listOfNotNull(status, reason).filter { it.isNotBlank() }.joinToString(": ")
        return when (issue) {
            YtmPlaybackIssue.LOGIN_REQUIRED -> EchoError.LoginRequired.asException(
                "Sign in to YouTube Music to play this track" +
                    (why.takeIf { it.isNotBlank() }?.let { " (YouTube returned $it)" } ?: ""),
            )
            YtmPlaybackIssue.AGE_RESTRICTED -> EchoError.Custom(
                "age_restricted",
                "Age-restricted and unavailable here" +
                    (why.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
            ).asException()
            YtmPlaybackIssue.REGION_BLOCKED -> EchoError.Custom(
                "region_blocked",
                "Not available in your region" +
                    (why.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
            ).asException()
            YtmPlaybackIssue.BOT_CHECK -> EchoError.Custom(
                "bot_check",
                "YouTube is asking for a bot check" +
                    (why.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "") +
                    ". Try again later or sign in.",
            ).asException()
            YtmPlaybackIssue.UNAVAILABLE -> EchoError.Custom(
                "unavailable",
                "Track unavailable" + (why.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
            ).asException()
            YtmPlaybackIssue.GENERIC -> EchoError.Custom(
                "playback_error",
                "Playback failed" + (why.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
            ).asException()
        }
    }
}

/** One client's answer during stream resolution. */
internal data class YtmClientAttempt(
    val clientId: String,
    val clientName: String,
    val playability: YtmPlayability?,
    val httpStatus: Int?,
    val networkError: String?,
    val cipheredFormats: Int,
    /** Formats answered SABR-only (no url, no cipher) — unplayable by this extension. */
    val sabrOnlyFormats: Int = 0,
)
