package studio.recap.android.core

import java.net.URI

data class ValidatedYouTubeUrl(
    val videoId: String,
    val canonicalUrl: String,
)

/**
 * Strict SSRF & scheme-injection guard for YouTube links pasted on Android.
 * Only allows HTTPS links to official YouTube hosts and extracts a validated 11-char video ID.
 */
object YouTubeUrlValidator {
    private val ALLOWED_HOSTS = setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "youtu.be",
        "www.youtu.be",
    )

    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")

    fun validate(rawInput: String): Result<ValidatedYouTubeUrl> {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("YouTube link cannot be empty"))
        }
        if (trimmed.length > 512) {
            return Result.failure(IllegalArgumentException("YouTube link is too long"))
        }

        val uri = runCatching { URI(trimmed) }.getOrElse {
            return Result.failure(IllegalArgumentException("Invalid URL syntax"))
        }

        val scheme = uri.scheme?.lowercase()
        if (scheme != "https") {
            return Result.failure(IllegalArgumentException("Only https:// YouTube links are allowed"))
        }
        if (uri.userInfo != null) {
            return Result.failure(IllegalArgumentException("Credentials in URL are not allowed"))
        }
        if (uri.port != -1 && uri.port != 443) {
            return Result.failure(IllegalArgumentException("Non-standard port is not allowed"))
        }

        val host = uri.host?.lowercase()
            ?: return Result.failure(IllegalArgumentException("Missing host in URL"))
        if (host !in ALLOWED_HOSTS) {
            return Result.failure(IllegalArgumentException("Only youtube.com and youtu.be links are supported"))
        }

        val videoId = extractVideoId(host, uri)
            ?: return Result.failure(IllegalArgumentException("Could not extract a valid 11-character YouTube video ID"))

        if (!VIDEO_ID_REGEX.matches(videoId)) {
            return Result.failure(IllegalArgumentException("Invalid YouTube video ID format"))
        }

        return Result.success(
            ValidatedYouTubeUrl(
                videoId = videoId,
                canonicalUrl = "https://www.youtube.com/watch?v=$videoId",
            ),
        )
    }

    private fun extractVideoId(host: String, uri: URI): String? {
        val pathSegments = uri.path.orEmpty()
            .split('/')
            .filter { it.isNotBlank() }

        if (host == "youtu.be" || host == "www.youtu.be") {
            return pathSegments.firstOrNull()
        }

        // Handle /watch?v=VIDEO_ID
        val query = uri.rawQuery.orEmpty()
        if (query.isNotEmpty()) {
            query.split('&').forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0 && pair.substring(0, idx) == "v") {
                    return pair.substring(idx + 1)
                }
            }
        }

        // Handle /shorts/VIDEO_ID, /embed/VIDEO_ID, /live/VIDEO_ID
        if (pathSegments.size >= 2 && pathSegments[0] in setOf("shorts", "embed", "live")) {
            return pathSegments[1]
        }

        return null
    }
}
