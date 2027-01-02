package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.toImageSource
import kotlinx.serialization.json.JsonObject


internal fun extractText(obj: JsonObject?): String? {
    if (obj == null) return null
    obj.str("simpleText")?.takeIf { it.isNotBlank() }?.let { return it }
    val runs = obj.arr("runs") ?: return null
    val joined = buildString {
        for (el in runs) {
            el.asObj()?.str("text")?.let(::append)
        }
    }
    return joined.takeIf { it.isNotBlank() }
}


internal fun extractRuns(obj: JsonObject?): List<JsonObject> =
    obj?.arr("runs")?.mapNotNull { it.asObj() }.orEmpty()


internal fun extractBestThumbnail(
    container: JsonObject?,
    cookie: String? = null,
): ImageSource.Url? {
    if (container == null) return null
    val isCroppedSquare = container.obj("croppedSquareThumbnailRenderer") != null ||
        container.obj("thumbnail")?.obj("croppedSquareThumbnailRenderer") != null
    val thumbs = container.arr("thumbnails")
        ?: container.arr("sources")
        ?: container.obj("musicThumbnailRenderer")?.obj("thumbnail")?.arr("thumbnails")
        ?: container.obj("croppedSquareThumbnailRenderer")?.obj("thumbnail")?.arr("thumbnails")
        ?: container.obj("thumbnail")?.obj("musicThumbnailRenderer")?.obj("thumbnail")?.arr("thumbnails")
        ?: container.obj("thumbnail")?.obj("croppedSquareThumbnailRenderer")?.obj("thumbnail")?.arr("thumbnails")
        ?: container.obj("foregroundThumbnail")?.obj("musicThumbnailRenderer")?.obj("thumbnail")?.arr("thumbnails")
        ?: container.obj("thumbnailRenderer")?.obj("musicThumbnailRenderer")?.obj("thumbnail")?.arr("thumbnails")
        ?: container.obj("thumbnail")?.arr("thumbnails")
        ?: container.obj("thumbnailViewModel")?.obj("image")?.arr("sources")
        ?: container.obj("collectionThumbnailViewModel")?.obj("primaryThumbnail")
            ?.obj("thumbnailViewModel")?.obj("image")?.arr("sources")
        ?: container.obj("decoratedAvatarViewModel")?.obj("avatar")
            ?.obj("avatarViewModel")?.obj("image")?.arr("sources")
        ?: container.obj("image")?.arr("sources")
        ?: return null
    val best = thumbs.mapNotNull { it.asObj() }
        .maxByOrNull { (it.int("width") ?: 0) * (it.int("height") ?: 0) }
        ?: return null
    val rawUrl = best.str("url") ?: return null
    val url = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl
    val headers = if (!cookie.isNullOrBlank() && url.startsWith(YtmClients.ORIGIN)) {
        mapOf("Cookie" to cookie)
    } else {
        emptyMap()
    }
    return url.toImageSource(headers = headers, crop = isCroppedSquare)
}

// Only accept real m:ss / h:mm:ss shapes so stray numbers (years,
// track counts) are never parsed as durations.
internal val durationShape = Regex("""^\d{1,3}(:\d{1,2}){1,2}$""")


internal fun isDurationText(text: String?): Boolean =
    text != null && durationShape.matches(text.trim())


internal fun parseDurationMs(text: String?): Long? {
    val trimmed = text?.trim().orEmpty()
    if (!isDurationText(trimmed)) return null
    val parts = trimmed.split(":").map { it.toLong() }
    var seconds = 0L
    for (p in parts) seconds = seconds * 60L + p
    return seconds * 1000L
}
