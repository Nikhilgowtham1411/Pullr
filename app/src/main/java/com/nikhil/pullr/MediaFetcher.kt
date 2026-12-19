package com.nikhil.pullr

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.min

enum class MediaKind { VIDEO, PHOTO, GIF, AUDIO }

/** [Variant.selector] value that means "audio only, converted to MP3". */
const val AUDIO_SELECTOR = "audio"

/**
 * One downloadable file. Videos can have several qualities; photos have a single "Original".
 *
 * Direct variants (X) carry a file [url] that our own fast downloader fetches.
 * Engine variants (YouTube, Instagram, Facebook, TikTok, ...) have a [selector]: [url] is then the
 * page link and the yt-dlp engine does the download ([item] picks one entry of a multi-item post).
 */
data class Variant(
    val url: String,
    val label: String,
    val bitrate: Int,
    val size: Long = 0,
    val selector: String? = null,
    val item: Int = 0,
) {
    val isAudio: Boolean get() = selector == AUDIO_SELECTOR
}

data class MediaItem(
    val kind: MediaKind,
    val thumbnail: String?,
    val variants: List<Variant>,
) {
    /** What "best quality" means for one tap: the top quality, but no higher than 1080p (4K files are huge). */
    fun best(): Variant =
        variants.firstOrNull { !it.isAudio && it.label.removeSuffix("p").toIntOrNull()?.let { h -> h in 1..1080 } == true }
            ?: variants.first()
}

data class Post(
    val id: String,
    val authorName: String,
    val authorHandle: String,
    val text: String,
    val media: List<MediaItem>,
    /** Where it came from: "X", "YouTube", "Instagram", "Facebook"... */
    val source: String = "X",
    /** The page link that was pasted (needed by the engine to download). */
    val pageUrl: String = "",
)

class FetchException(message: String) : Exception(message)

/**
 * Turns a pasted link into a [Post] with downloadable media.
 *  - X / Twitter links: fast path through three public endpoints (fxtwitter, vxtwitter, X syndication).
 *  - Everything else (YouTube, Instagram, Facebook, TikTok, Reddit, Vimeo... 1000+ sites): the on-device
 *    yt-dlp engine, see [EngineResolver].
 */
object MediaFetcher {
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0 Mobile Safari/537.36"

    private val ID_REGEX = Regex(
        """(?:twitter\.com|x\.com|fxtwitter\.com|vxtwitter\.com|fixupx\.com)/(?:[A-Za-z0-9_]+|i/web|i)/status(?:es)?/(\d+)"""
    )
    private val SHORT_REGEX = Regex("""https?://t\.co/[A-Za-z0-9]+""")
    private val SIZE_REGEX = Regex("""/(\d{2,5})x(\d{2,5})/""")

    fun extractTweetId(text: String): String? = ID_REGEX.find(text)?.groupValues?.get(1)

    private val URL_REGEX = Regex("""https?://[^\s<>"']+""")
    private val BAD_NAME_CHARS = Regex("""[\\/:*?"<>|\r\n\t]""")

    /** First web link inside shared text such as "Check this reel https://www.instagram.com/reel/…". */
    fun firstUrl(text: String): String? =
        URL_REGEX.find(text)?.value?.trimEnd('.', ',', ')', ']', '!', ';')

    private fun cleanName(raw: String, max: Int): String =
        raw.replace(BAD_NAME_CHARS, " ").replace(Regex("\\s+"), " ").trim().take(max).trim()

    /**
     * X:      "someuser_1234567890_1_720p.mp4"
     * others: "Video title_1080p.mp4" (the real extension is set after the engine finishes).
     * The quality is part of the name so re-downloads at another quality don't clash.
     */
    fun fileName(post: Post, index: Int, variant: Variant, kind: MediaKind): String {
        val audio = kind == MediaKind.AUDIO || variant.isAudio
        val directExt = if (variant.selector == null && post.source != "X") WebScraper.ext(variant.url).takeIf { it.length in 2..5 } else null
        val ext = when {
            directExt != null -> directExt
            audio -> "mp3"
            kind == MediaKind.PHOTO -> if (variant.selector == null) photoExtension(variant.url) else "jpg"
            else -> "mp4"
        }
        val quality = if (kind == MediaKind.PHOTO || variant.label == "Original") "" else "_" + variant.label.filter { it.isLetterOrDigit() }
        if (post.source != "X") {
            val base = cleanName(post.text, 70).ifEmpty { cleanName(post.id, 40).ifEmpty { "video" } }
            val multi = if (post.media.size > 1) "_${index + 1}" else ""
            return "$base$multi$quality.$ext"
        }
        val handle = post.authorHandle.ifEmpty { "x" }
        return "${handle}_${post.id}_${index + 1}$quality.$ext"
    }

    /** Any pasted/shared text that contains a web link is accepted; the engine knows 1000+ sites. */
    fun looksLikeLink(text: String): Boolean =
        extractTweetId(text) != null || SHORT_REGEX.containsMatchIn(text) || firstUrl(text) != null

    /** Resolve the link, fetch the post and measure how many bytes each quality will use. */
    fun load(text: String): Post = withSizes(fetchPost(text))

    /** Same as [load] but without measuring sizes (quick save doesn't need them). */
    fun fetchPost(text: String): Post {
        val xId = resolveTweetId(text)
        val post = if (xId != null) {
            fetchX(xId)
        } else {
            val url = firstUrl(text) ?: throw FetchException("I couldn't find a link in that. Paste a video link.")
            resolveAnyLink(url)
        }
        if (post.media.isEmpty()) throw FetchException("No video, photo or GIF found at this link.")
        return post
    }

    /** Direct file links, then the engine (1000+ sites), then a scan of the page itself for videos, audio and images. */
    private fun resolveAnyLink(url: String): Post {
        WebScraper.direct(url)?.let { return it }
        val engineError: FetchException = try {
            val post = if (InstagramResolver.isInstagram(url)) InstagramResolver.load(url) else EngineResolver.load(url)
            if (post.media.isNotEmpty()) return post
            FetchException("No video, photo or GIF found at this link.")
        } catch (e: FetchException) {
            e
        }
        // Page scan: real video/audio files found in the HTML win straight away.
        val scraped = WebScraper.scrape(url)
        if (scraped != null && scraped.post.media.any { it.kind == MediaKind.VIDEO || it.kind == MediaKind.AUDIO }) {
            return scraped.post
        }
        // Many sites load the video with JavaScript: open the page in a hidden browser and catch the file.
        WebSniffer.sniff(url)?.let { r ->
            val host = try { java.net.URI(url).host?.removePrefix("www.") ?: "Web" } catch (e: Exception) { "Web" }
            val thumb = scraped?.post?.media?.firstOrNull { it.kind == MediaKind.PHOTO }?.thumbnail
            val items = r.videos.map { v ->
                val hls = v.substringBefore('?').endsWith(".m3u8", true)
                MediaItem(MediaKind.VIDEO, thumb,
                    listOf(if (hls) Variant(v, "Stream", 0, 0L, selector = "bv*+ba/b") else Variant(v, "Original", 0)))
            } + r.audios.map { MediaItem(MediaKind.AUDIO, null, listOf(Variant(it, "Original", 0))) }
            return Post(
                id = Integer.toHexString(url.hashCode()), authorName = "", authorHandle = "",
                text = r.title.ifEmpty { host }, media = items, source = host, pageUrl = url,
            )
        }
        // Pictures only: fine for a photo page, but on a video page they are just thumbnails.
        if (scraped != null && !scraped.videoPage) return scraped.post
        if (scraped != null) {
            throw FetchException(
                "Found the page but not the video file. It may need a login or age check, " +
                    "be blocked in your region (try a VPN or Private DNS), or the player didn't start."
            )
        }
        throw engineError
    }

    /** Looks up every file's size in parallel so the app can say "1280p · 5.0 MB" before downloading. */
    private fun withSizes(tweet: Post): Post {
        val pool = Executors.newFixedThreadPool(6)
        try {
            val futures = tweet.media.map { m ->
                m.variants.map { v -> pool.submit(Callable { if (v.selector != null) v.size else probeSize(v.url) }) }
            }
            val media = tweet.media.mapIndexed { i, m ->
                m.copy(
                    variants = m.variants.mapIndexed { j, v ->
                        val size = try {
                            futures[i][j].get(10, TimeUnit.SECONDS)
                        } catch (e: Exception) {
                            0L
                        }
                        v.copy(size = size)
                    }
                )
            }
            return tweet.copy(media = media)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun probeSize(url: String): Long {
        try {
            val head = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 6_000
                readTimeout = 6_000
                setRequestProperty("User-Agent", USER_AGENT)
            }
            try {
                if (head.responseCode in 200..299) {
                    val length = head.contentLengthLong
                    if (length > 0) return length
                }
            } finally {
                head.disconnect()
            }
        } catch (e: Exception) {
            // fall through to the range probe
        }
        try {
            val get = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 6_000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Range", "bytes=0-0")
            }
            try {
                // "Content-Range: bytes 0-0/5242880"
                val total = get.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                if (total != null && total > 0) return total
            } finally {
                get.disconnect()
            }
        } catch (e: Exception) {
            // unknown size
        }
        return 0L
    }

    private fun photoExtension(url: String): String {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".png") -> "png"
            path.endsWith(".webp") -> "webp"
            else -> "jpg"
        }
    }

    /** Accepts a pasted/shared link or the full share text; also follows t.co short links. */
    fun resolveTweetId(text: String): String? {
        extractTweetId(text)?.let { return it }
        val short = SHORT_REGEX.find(text)?.value ?: return null
        return try {
            val conn = (URL(short).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 10_000
                readTimeout = 10_000
                // t.co answers non-browser clients with a plain redirect header.
                setRequestProperty("User-Agent", "curl/8.5.0")
            }
            val location = try {
                conn.getHeaderField("Location")
            } finally {
                conn.disconnect()
            }
            location?.let { extractTweetId(it) }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * X post: the fast public endpoints first; if all of them fail (they get blocked/changed often),
     * fall back to the on-device yt-dlp engine, which reads X directly.
     */
    private fun fetchX(id: String): Post {
        var apiError: FetchException? = null
        var noMedia: Post? = null
        try {
            val p = fetch(id)
            if (p.media.isNotEmpty()) return p
            noMedia = p
        } catch (e: FetchException) {
            apiError = e
        }
        val urls = listOf("https://x.com/i/status/$id", "https://twitter.com/i/status/$id")
        var engineError: FetchException? = null
        for (u in urls) {
            try {
                val p = EngineResolver.load(u)
                if (p.media.isNotEmpty()) return p
            } catch (e: FetchException) {
                engineError = e
            }
        }
        if (noMedia != null) return noMedia
        throw FetchException(
            (apiError?.message ?: "Couldn't load this post.") + "\n[engine: " +
                (engineError?.message ?: "no media").replace('\n', ' ').take(120) + "]"
        )
    }

    fun fetch(id: String): Post {
        val sources = listOf<Pair<String, (String) -> Post>>(
            "fx2" to { fromFxV2(it) },
            "fx" to { fromFx(it) },
            "fixupx" to { fromFxMirror(it) },
            "vx" to { fromVx(it) },
            "synd" to { fromSyndication(it) },
            "og" to { fromOgTags(it) },
        )
        var withoutMedia: Post? = null
        val errors = mutableListOf<String>()
        for ((name, source) in sources) {
            try {
                val tweet = source(id)
                if (tweet.media.isNotEmpty()) return tweet
                if (withoutMedia == null) withoutMedia = tweet
                errors.add("$name: no media")
            } catch (e: Exception) {
                errors.add("$name: ${(e.message ?: e.javaClass.simpleName).take(40)}")
            }
        }
        return withoutMedia ?: throw FetchException(
            "Couldn't load this post. It may be private or deleted, or you may be offline.\n[" + errors.joinToString(" | ") + "]"
        )
    }

    /** Last resort: read the video link from the preview tags that fxtwitter serves to chat-app bots. */
    private fun fromOgTags(id: String): Post {
        val html = httpGet(
            "https://fxtwitter.com/i/status/$id",
            ua = "Mozilla/5.0 (compatible; Discordbot/2.0; +https://discordapp.com)",
            accept = "text/html",
        )
        fun og(prop: String): String? =
            Regex("""<meta[^>]+(?:property|name)="$prop"[^>]+content="([^"]*)"""").find(html)?.groupValues?.get(1)
                ?.replace("&amp;", "&")
        val video = og("og:video") ?: og("og:video:url") ?: throw FetchException("no og:video")
        val thumb = og("og:image")
        return Post(
            id = id, authorName = "", authorHandle = "", text = og("og:description").orEmpty(),
            media = listOf(MediaItem(MediaKind.VIDEO, thumb, listOf(Variant(video, labelFromUrl(video, 0), 0)))),
        )
    }

    // ---- source 1: FxTwitter API v2 ------------------------------------------------------

    // The newer API wraps the post in "status" (not the legacy "tweet") and exposes
    // photos/videos/all under status.media. Keep the legacy parser as a fallback.
    private fun fromFxV2(id: String): Post {
        val root = JSONObject(httpGet("https://api.fxtwitter.com/2/status/$id"))
        val status = root.optJSONObject("status") ?: throw FetchException("FxTwitter v2: no status")
        val media = fxMedia(status.optJSONObject("media"))
        val author = status.optJSONObject("author")
        return Post(
            id = id,
            authorName = author?.optString("name").orEmpty(),
            authorHandle = author?.optString("screen_name").orEmpty(),
            text = status.optString("text"),
            media = media,
        )
    }

    // ---- source 2: legacy fxtwitter -------------------------------------------------------

    private fun fromFx(id: String): Post {
        val root = JSONObject(httpGet("https://api.fxtwitter.com/status/$id"))
        val t = root.optJSONObject("tweet") ?: throw FetchException("fxtwitter: no tweet")
        var media = fxMedia(t.optJSONObject("media"))
        if (media.isEmpty()) media = fxMedia(t.optJSONObject("quote")?.optJSONObject("media"))
        val author = t.optJSONObject("author")
        return Post(
            id = id,
            authorName = author?.optString("name").orEmpty(),
            authorHandle = author?.optString("screen_name").orEmpty(),
            text = t.optString("text"),
            media = media,
        )
    }

    private fun fromFxMirror(id: String): Post {
        val root = JSONObject(httpGet("https://api.fixupx.com/status/$id"))
        val t = root.optJSONObject("tweet") ?: throw FetchException("fixupx: no tweet")
        var media = fxMedia(t.optJSONObject("media"))
        if (media.isEmpty()) media = fxMedia(t.optJSONObject("quote")?.optJSONObject("media"))
        val author = t.optJSONObject("author")
        return Post(
            id = id,
            authorName = author?.optString("name").orEmpty(),
            authorHandle = author?.optString("screen_name").orEmpty(),
            text = t.optString("text"),
            media = media,
        )
    }

    private fun fxMedia(media: JSONObject?): List<MediaItem> {
        if (media == null) return emptyList()
        val all = media.optJSONArray("all")
            ?: mergeArrays(media.optJSONArray("videos"), media.optJSONArray("photos"))
        val out = mutableListOf<MediaItem>()
        for (i in 0 until all.length()) {
            val m = all.optJSONObject(i) ?: continue
            val url = m.optString("url")
            if (url.isEmpty()) continue
            val type = m.optString("type").ifEmpty { if (url.contains(".mp4")) "video" else "photo" }
            when (type) {
                "photo" -> out.add(photoItem(url))
                "video", "gif" -> {
                    val variants = mp4Variants(m.optJSONArray("variants") ?: m.optJSONArray("formats"))
                        .ifEmpty { listOf(Variant(url, labelFromUrl(url, 0), 0)) }
                    val kind = if (type == "gif") MediaKind.GIF else MediaKind.VIDEO
                    out.add(MediaItem(kind, m.optString("thumbnail_url").ifEmpty { null }, variants))
                }
            }
        }
        return out
    }

    // ---- source 2: vxtwitter -------------------------------------------------------------

    private fun fromVx(id: String): Post {
        val t = JSONObject(httpGet("https://api.vxtwitter.com/Twitter/status/$id"))
        val arr = t.optJSONArray("media_extended") ?: JSONArray()
        val out = mutableListOf<MediaItem>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val url = m.optString("url")
            if (url.isEmpty()) continue
            val type = m.optString("type")
            when (type) {
                "image" -> out.add(photoItem(url))
                "video", "gif" -> {
                    val kind = if (type == "gif") MediaKind.GIF else MediaKind.VIDEO
                    out.add(
                        MediaItem(
                            kind,
                            m.optString("thumbnail_url").ifEmpty { null },
                            listOf(Variant(url, labelFromUrl(url, 0), 0)),
                        )
                    )
                }
            }
        }
        return Post(
            id = id,
            authorName = t.optString("user_name"),
            authorHandle = t.optString("user_screen_name"),
            text = t.optString("text"),
            media = out,
        )
    }

    // ---- source 3: X syndication (what embedded tweets use) ------------------------------

    private fun fromSyndication(id: String): Post {
        val url = "https://cdn.syndication.twimg.com/tweet-result?id=$id&lang=en&token=${syndicationToken(id)}"
        val root = JSONObject(httpGet(url))
        val details = root.optJSONArray("mediaDetails") ?: JSONArray()
        val out = mutableListOf<MediaItem>()
        for (i in 0 until details.length()) {
            val m = details.optJSONObject(i) ?: continue
            val thumb = m.optString("media_url_https").ifEmpty { null }
            val type = m.optString("type")
            if (type == "photo") {
                if (thumb != null) out.add(photoItem(thumb))
            } else if (type == "video" || type == "animated_gif") {
                val variants = mp4Variants(m.optJSONObject("video_info")?.optJSONArray("variants"))
                if (variants.isNotEmpty()) {
                    val kind = if (type == "animated_gif") MediaKind.GIF else MediaKind.VIDEO
                    out.add(MediaItem(kind, thumb, variants))
                }
            }
        }
        val user = root.optJSONObject("user")
        return Post(
            id = id,
            authorName = user?.optString("name").orEmpty(),
            authorHandle = user?.optString("screen_name").orEmpty(),
            text = root.optString("text"),
            media = out,
        )
    }

    /** Same formula X's own embed widget uses; the endpoint is lenient but wants something plausible. */
    private fun syndicationToken(id: String): String {
        val value = id.toDouble() / 1e15 * Math.PI
        val whole = value.toLong()
        var frac = value - whole
        val sb = StringBuilder(java.lang.Long.toString(whole, 36))
        repeat(11) {
            frac *= 36
            val digit = frac.toInt()
            frac -= digit
            sb.append(Character.forDigit(digit, 36))
        }
        return sb.toString().replace("0", "")
    }

    // ---- helpers -------------------------------------------------------------------------

    private fun httpGet(url: String, ua: String = USER_AGENT, accept: String = "application/json"): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", ua)
            setRequestProperty("Accept", accept)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw FetchException("HTTP $code")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun mergeArrays(a: JSONArray?, b: JSONArray?): JSONArray {
        val merged = JSONArray()
        for (arr in listOf(a, b)) {
            if (arr == null) continue
            for (i in 0 until arr.length()) merged.put(arr.get(i))
        }
        return merged
    }

    private fun mp4Variants(arr: JSONArray?): List<Variant> {
        if (arr == null) return emptyList()
        val list = mutableListOf<Variant>()
        for (i in 0 until arr.length()) {
            val v = arr.optJSONObject(i) ?: continue
            val url = v.optString("url")
            val type = v.optString("content_type").ifEmpty { v.optString("container") }
            val isMp4 = type.contains("mp4") ||
                (type.isEmpty() && url.substringBefore('?').endsWith(".mp4"))
            if (url.isEmpty() || !isMp4) continue
            val bitrate = v.optInt("bitrate")
            list.add(Variant(url, labelFromUrl(url, bitrate), bitrate))
        }
        return list.distinctBy { it.url }.sortedByDescending { it.bitrate }
    }

    /** "…/vid/avc1/720x1280/…" -> "720p" (shorter side, so portrait clips read naturally). */
    private fun labelFromUrl(url: String, bitrate: Int): String {
        SIZE_REGEX.find(url)?.let {
            val w = it.groupValues[1].toInt()
            val h = it.groupValues[2].toInt()
            return "${min(w, h)}p"
        }
        return if (bitrate > 0) "${bitrate / 1000} kbps" else "Best"
    }

    private fun photoItem(url: String): MediaItem =
        MediaItem(MediaKind.PHOTO, url, listOf(Variant(originalPhoto(url), "Original", 0)))

    /** Ask X's image server for the full-resolution file instead of the "large" preview. */
    private fun originalPhoto(url: String): String {
        if (!url.contains("pbs.twimg.com/media/")) return url
        val base = url.substringBefore('?')
        val last = base.substringAfterLast('/')
        if (last.contains('.')) {
            return base.replace(Regex(":(orig|large|medium|small|thumb)$"), "") + "?name=orig"
        }
        val format = Regex("format=(\\w+)").find(url)?.groupValues?.get(1) ?: "jpg"
        return "$base.$format?name=orig"
    }
}
