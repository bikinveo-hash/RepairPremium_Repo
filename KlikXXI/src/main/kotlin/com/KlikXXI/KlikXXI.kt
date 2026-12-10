package com.KlikXXI

import android.util.Log
import android.net.Uri
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URI

class KlikXXI : MainAPI() {
    override var mainUrl = "https://klikxxi.me"
    override var name    = "KlikXXI"
    override val hasMainPage       = true
    override var lang              = "id"
    override val hasDownloadSupport = true
    override val supportedTypes    = setOf(TvType.Movie, TvType.TvSeries)

    private val TAG = "KlikXXI"

    // ─────────────────────────────────────────────────────────────────────────
    //  MAIN PAGE
    // ─────────────────────────────────────────────────────────────────────────
    override val mainPage = mainPageOf(
        "$mainUrl/?s=&search=advanced&post_type=movie&index=&orderby=&genre=&movieyear=&country=&quality=" to "Latest Movies",
        "$mainUrl/tv"                     to "TV Series",
        "$mainUrl/category/action/"       to "Action",
        "$mainUrl/category/adventure/"    to "Adventure",
        "$mainUrl/category/crime/"        to "Crime",
        "$mainUrl/category/drama/"        to "Drama",
        "$mainUrl/category/korea/"        to "Korea",
        "$mainUrl/category/fantasy/"      to "Fantasy",
        "$mainUrl/category/horror/"       to "Horror",
        "$mainUrl/category/india-series/" to "India Series",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = when {
            request.data.contains("?") ->
                if (page <= 1) request.data
                else request.data.replace("/?", "/page/$page/?")
            else ->
                if (page <= 1) request.data
                else "${request.data.removeSuffix("/")}/page/$page/"
        }
        val items = app.get(url).document
            .select("article.item, article.item-infinite, div.gmr-item-modulepost")
            .mapNotNull { it.toSearchResult() }
        return newHomePageResponse(request.name, items)
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  SEARCH
    // ─────────────────────────────────────────────────────────────────────────
    override suspend fun search(query: String): List<SearchResponse> =
        app.get("$mainUrl/?s=$query&post_type[]=post&post_type[]=tv").document
            .select("article.item, article.item-infinite")
            .mapNotNull { it.toSearchResult() }

    // ─────────────────────────────────────────────────────────────────────────
    //  LOAD (detail halaman film/series)
    // ─────────────────────────────────────────────────────────────────────────
    override suspend fun load(url: String): LoadResponse {
        val doc   = app.get(url).document
        val title = doc.selectFirst("h1.entry-title")?.text()
            ?.replace("Streaming Film", "")?.trim() ?: ""

        val posterRaw = doc
            .selectFirst(".gmr-movie-data img, .content-thumbnail img, figure img")
            ?.let { it.attr("data-lazy-src").ifEmpty { it.attr("src") } }
        val poster = fixUrlNull(posterRaw)?.replace(Regex("-[0-9]+x[0-9]+(?=\\.)"), "")

        val tags    = doc.select(".gmr-moviedata:contains(Genre) a").map { it.text() }
        val year    = doc.selectFirst(".gmr-moviedata:contains(Year) a")?.text()?.toIntOrNull()
        val plot    = doc.selectFirst(".entry-content-single p, .gmr-movie-content")?.text()
        val rating  = doc.selectFirst(".gmr-rating-item")
            ?.text()?.trim()?.replace(",", ".")?.toDoubleOrNull()

        val epElements = doc.select(".gmr-season-episodes a.button-shadow")
        return if (epElements.isNotEmpty()) {
            val episodes = epElements.mapNotNull {
                val href   = it.attr("href")
                val epName = it.text()
                if (epName.contains("Batch", true)) return@mapNotNull null
                newEpisode(href) {
                    this.name    = epName
                    this.season  = Regex("""S(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull()
                    this.episode = Regex("""Eps(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull()
                }
            }.reversed()
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster; this.year = year; this.plot = plot
                this.tags = tags; this.score = Score.from10(rating)
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster; this.year = year; this.plot = plot
                this.tags = tags; this.score = Score.from10(rating)
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  LOAD LINKS
    // ─────────────────────────────────────────────────────────────────────────
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d(TAG, "══ loadLinks ══ $data")

        val pageResponse = try {
            app.get(data)
        } catch (e: Exception) {
            Log.e(TAG, "❌ Halaman playback gagal: ${e.message}")
            return false
        }
        val pageUrl = pageResponse.url.takeIf { it.isNotBlank() } ?: data
        val doc = pageResponse.document
        val ajaxId = doc.selectFirst(".gmr-server-wrap, #muvipro_player_content_id")
            ?.attr("data-id")

        if (ajaxId.isNullOrBlank()) {
            Log.e(TAG, "❌ data-id tidak ditemukan di halaman.")
            return false
        }
        Log.d(TAG, "✅ data-id: $ajaxId")

        val serverTabs = doc
            .select("ul.muvipro-player-tabs li a, .gmr-player-nav li a")
            .mapNotNull { a ->
                listOf(
                    a.attr("href"),
                    a.attr("data-tab"),
                    a.attr("data-target"),
                    a.attr("id")
                ).firstNotNullOfOrNull { value ->
                    Regex("""(?:^#)?(p[^/?#]+)$""", RegexOption.IGNORE_CASE)
                        .matchEntire(value.trim())?.groupValues?.get(1)
                }
            }.distinct()

        Log.d(TAG, "✅ ${serverTabs.size} server tab ditemukan: $serverTabs")

        if (serverTabs.isEmpty()) {
            Log.e(TAG, "❌ Tidak ada server tab.")
            return false
        }

        val ajaxUrl = advertisedAjaxUrl(doc.html(), pageUrl)
            ?: resolveUrl("/wp-admin/admin-ajax.php", pageUrl)?.takeIf(::isAjaxEndpoint)
        if (ajaxUrl == null) {
            Log.e(TAG, "❌ Endpoint AJAX tidak valid.")
            return false
        }
        Log.d(TAG, "✅ AJAX endpoint tervalidasi: $ajaxUrl")

        var emitted = false
        val emit: (ExtractorLink) -> Unit = {
            emitted = true
            callback(it)
        }

        serverTabs.forEach { tab ->
            Log.d(TAG, "→ Tab $tab")

            val ajaxResponse = try {
                app.post(
                    url     = ajaxUrl,
                    data    = mapOf(
                        "action"  to "muvipro_player_content",
                        "tab"     to tab,
                        "post_id" to ajaxId
                    ),
                    referer = pageUrl,
                    headers = mapOf("X-Requested-With" to "XMLHttpRequest")
                )
            } catch (e: Exception) {
                Log.e(TAG, "❌ AJAX gagal $tab: ${e.message}")
                return@forEach
            }

            val rawSrc = ajaxResponse.document.selectFirst("iframe[src]")?.attr("src")
                ?: Regex("""(?is)<iframe[^>]+\bsrc\s*=\s*["']([^"']+)["']""")
                    .find(ajaxResponse.text)?.groupValues?.get(1)
            if (rawSrc == null) {
                Log.w(TAG, "⚠️  Tidak ada iframe src di $tab")
                return@forEach
            }

            val iframeUrl = resolveUrl(
                rawSrc,
                ajaxResponse.url.takeIf { it.isNotBlank() } ?: ajaxUrl
            ) ?: run {
                Log.w(TAG, "⚠️  URL iframe tidak valid di $tab")
                return@forEach
            }
            Log.d(TAG, "   iframe: $iframeUrl")

            when {
                // ── STRP2P + UPNS.ONE ───────────────────────────────────────
                // Menangkap semua domain alias Strp2p yang dikonfirmasi:
                //   • klikxxi.strp2p.site  (domain utama)
                //   • klikxxi.upns.one     (domain alias, API identik)
                // Format URL yang didukung Strp2p.kt:
                //   • /e/{videoId}   (format lama)
                //   • /#{videoId}    (format baru — hash fragment)
                //
                // WAJIB pakai getSafeUrl(), bukan getUrl() langsung!
                // getSafeUrl = suspend wrapper dari ExtractorApi base class,
                // aman dipanggil dari dalam forEach di konteks suspend ini.
                    isHostOrSubdomain(iframeUrl, "strp2p.site")
                        || isHostOrSubdomain(iframeUrl, "upns.one") -> {
                    Log.d(TAG, "   → Strp2p extractor")
                    Strp2p().getSafeUrl(iframeUrl, pageUrl, subtitleCallback, emit)
                    Log.d(TAG, "   ← Strp2p done")
                }

                // ── HGCLOUD ─────────────────────────────────────────────────
                isHostOrSubdomain(iframeUrl, "hgcloud.to") -> {
                    Log.d(TAG, "   → HGCloud extractor")
                    if (!loadHgCloud(iframeUrl, pageUrl, subtitleCallback, emit)) {
                        loadExtractor(iframeUrl, pageUrl, subtitleCallback, emit)
                    }
                }

                isHostOrSubdomain(iframeUrl, "streamasia.live") -> {
                    Log.d(TAG, "   → StreamAsia parser")
                    if (!loadStreamAsia(iframeUrl, pageUrl, emit)) {
                        loadExtractor(iframeUrl, pageUrl, subtitleCallback, emit)
                    }
                }

                isHostOrSubdomain(iframeUrl, "lplaygo.com") -> {
                    Log.d(TAG, "   → Lplaygo parser")
                    if (!loadLplaygo(iframeUrl, pageUrl, subtitleCallback, emit)) {
                        loadExtractor(iframeUrl, pageUrl, subtitleCallback, emit)
                    }
                }

                // ── SERVER LAIN → fallback framework ────────────────────────
                else -> {
                    Log.d(TAG, "   → loadExtractor fallback")
                    loadExtractor(iframeUrl, pageUrl, subtitleCallback, emit)
                }
            }
        }
        return emitted
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  HELPERS — HGCloud M3U8 parsing
    // ─────────────────────────────────────────────────────────────────────────
    private fun advertisedAjaxUrl(html: String, pageUrl: String): String? {
        val raw = Regex(
            """(?is)\bmvpp\s*=\s*\{.*?["']ajax_url["']\s*:\s*["']([^"']+)["']"""
        ).find(html)?.groupValues?.get(1) ?: return null
        return resolveUrl(raw, pageUrl)?.takeIf { isAjaxEndpoint(it) }
    }

    private fun resolveUrl(raw: String, baseUrl: String): String? {
        val value = raw.trim().replace("&amp;", "&").replace("\\/", "/")
        if (value.isBlank()) return null
        return try {
            val resolved = URI(baseUrl).resolve(value).toString()
            val uri = URI(resolved)
            if (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) resolved else null
        } catch (_: Exception) {
            null
        }
    }

    private fun isAjaxEndpoint(url: String): Boolean {
        return try {
            val uri = URI(url)
            val path = uri.path.orEmpty().removeSuffix("/")
            (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) &&
                !uri.host.isNullOrBlank() && path.endsWith("/wp-admin/admin-ajax.php")
        } catch (_: Exception) {
            false
        }
    }

    private fun isHostOrSubdomain(url: String, domain: String): Boolean {
        return try {
            val host = URI(url).host?.lowercase() ?: return false
            host == domain || host.endsWith(".$domain")
        } catch (_: Exception) {
            false
        }
    }

    private fun extractHlsUrl(js: String, baseUrl: String): String? {
        listOf("hls4", "hls3", "hls2").forEach { key ->
            val url = (Regex(""""$key"\s*:\s*"([^"]+)"""").find(js)
                ?: Regex("""'$key'\s*:\s*'([^']+)'""").find(js))
                ?.groupValues?.get(1)?.takeIf { it.isNotBlank() }?.replace("\\/", "/")
                ?: return@forEach
            resolveUrl(url, baseUrl)?.let { return it }
        }
        return null
    }

    private fun hgCloudFileId(url: String): String? {
        return try {
            val path = URI(url).path.orEmpty()
            Regex("/(?:e|f)/([^/]+)").find(path)?.groupValues?.get(1)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun loadStreamAsia(
        iframeUrl: String,
        pageUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val wrapper = app.get(iframeUrl, referer = pageUrl)
            val wrapperUrl = wrapper.url.takeIf { it.isNotBlank() } ?: iframeUrl
            val nestedRaw = wrapper.document.selectFirst("iframe[src]")?.attr("src")
            val playerUrl = nestedRaw?.let { resolveUrl(it, wrapperUrl) }
            val mediaRaw = playerUrl?.let { Uri.parse(it).getQueryParameter("src") }
                ?: wrapper.document.selectFirst("video[src], source[src]")?.attr("src")
                ?: Regex("""(?is)\b(?:streamSrc|source)\s*:\s*["']([^"']+)""")
                    .find(wrapper.text)?.groupValues?.get(1)
            val mediaBase = playerUrl ?: wrapperUrl
            if (mediaRaw.isNullOrBlank()) return false
            val mediaUrl = resolveUrl(mediaRaw, mediaBase) ?: return false
            callback(newExtractorLink(name, "StreamAsia", mediaUrl, ExtractorLinkType.M3U8) {
                this.referer = mediaBase
            })
            true
        } catch (e: Exception) {
            Log.e(TAG, "   StreamAsia error: ${e.message}")
            false
        }
    }

    private suspend fun loadLplaygo(
        iframeUrl: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val response = app.get(iframeUrl, referer = pageUrl)
            val baseUrl = response.url.takeIf { it.isNotBlank() } ?: iframeUrl
            val scripts = response.document.select("script").map { script ->
                val source = script.data()
                if (getPacked(source) != null) getAndUnpack(source) else source
            }
            var emitted = false
            val sourcesBlock = Regex("""(?is)\b["']?sources["']?\s*:\s*\[([^\[\]]*)]""")
            val sourceRegex = Regex(
                """(?is)["']?(?:file|src)["']?\s*[:=]\s*["']([^"']+)["'](?:\s*,\s*["']?(?:label|quality)["']?\s*:\s*["']([^"']+)["'])?"""
            )
            val reverseSourceRegex = Regex(
                """(?is)["']?(?:label|quality)["']?\s*:\s*["']([^"']+)["']\s*,\s*["']?(?:file|src)["']?\s*:\s*["']([^"']+)["']"""
            )
            val captionBlocks = Regex(
                """(?is)\{[^{}]*\b["']?kind["']?\s*:\s*["']captions["'][^{}]*\}"""
            )
            val seen = mutableSetOf<String>()
            val seenSubtitles = mutableSetOf<String>()
            for (script in scripts) {
                if (!script.contains("m3u8", true) && !script.contains("sources", true)) continue
                val mediaSections = sourcesBlock.findAll(script).map { it.groupValues[1] }.toList()
                    .ifEmpty { listOf(script) }
                for (section in mediaSections) {
                    val sources = reverseSourceRegex.findAll(section).map { it.groupValues[2] to it.groupValues[1] } +
                        sourceRegex.findAll(section).map { it.groupValues[1] to it.groupValues[2] }
                    for ((source, label) in sources) {
                        val mediaUrl = resolveUrl(source, baseUrl) ?: continue
                        val path = URI(mediaUrl).path.orEmpty()
                        val type = when {
                            path.endsWith(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
                            path.endsWith(".mp4", ignoreCase = true) -> ExtractorLinkType.VIDEO
                            else -> continue
                        }
                        if (!seen.add(mediaUrl)) continue
                        val quality = qualityValue(label)
                        val linkName = if (quality == Qualities.Unknown.value) "Lplaygo" else "Lplaygo ${quality}p"
                        callback(newExtractorLink(name, linkName, mediaUrl, type) {
                            this.referer = baseUrl
                            this.quality = quality
                        })
                        emitted = true
                    }
                }

                for (block in captionBlocks.findAll(script)) {
                    val file = Regex("""(?is)\b["']?file["']?\s*:\s*["']([^"']+)["']""")
                        .find(block.value)?.groupValues?.get(1) ?: continue
                    val label = Regex("""(?is)\b["']?label["']?\s*:\s*["']([^"']+)["']""")
                        .find(block.value)?.groupValues?.get(1) ?: "Unknown"
                    val subtitleUrl = resolveUrl(file, baseUrl) ?: continue
                    val filename = URI(subtitleUrl).path.orEmpty().substringAfterLast('/')
                    if (filename.equals("empty.srt", ignoreCase = true)) continue
                    if (seenSubtitles.add("$label\u0000$subtitleUrl")) {
                        subtitleCallback(newSubtitleFile(label, subtitleUrl))
                    }
                }
            }
            emitted
        } catch (e: Exception) {
            Log.e(TAG, "   Lplaygo error: ${e.message}")
            false
        }
    }

    private fun qualityValue(label: String?): Int {
        val value = label.orEmpty()
        return Regex("""(\d{3,4})p?""", RegexOption.IGNORE_CASE).find(value)
            ?.groupValues?.get(1)?.toIntOrNull()
            ?: when {
                value.contains("full", true) || value.equals("HD", true) -> Qualities.P720.value
                value.equals("SD", true) -> Qualities.P480.value
                else -> Qualities.Unknown.value
            }
    }

    private suspend fun loadHgCloud(
        iframeUrl: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val fileId = hgCloudFileId(iframeUrl) ?: return false
        return try {
            val playerUrl = "https://masukestin.com/e/$fileId"
            val playerResponse = app.get(
                playerUrl,
                headers = mapOf("Referer" to iframeUrl)
            )
            val effectivePlayerUrl = playerResponse.url.takeIf { it.isNotBlank() } ?: playerUrl
            val unpacked = getAndUnpack(playerResponse.text)
            val masterUrl = extractHlsUrl(unpacked, effectivePlayerUrl) ?: return false
            var emitted = false
            parseMasterM3u8(
                masterUrl,
                effectivePlayerUrl,
                name,
                extractQualityLabels(unpacked),
            ) {
                emitted = true
                callback(it)
            }
            emitted
        } catch (e: Exception) {
            Log.e(TAG, "   HGCloud error: ${e.message}")
            false
        }
    }

    private fun extractQualityLabels(js: String): Map<Int, Int> {
        val result = mutableMapOf<Int, Int>()
        val block  = Regex("""['"]qualityLabels['"]\s*:\s*\{([^}]+)\}""")
            .find(js)?.groupValues?.get(1) ?: return result
        Regex("""['"](\d+)['"]\s*:\s*['"](\d+)p['"]""").findAll(block).forEach { m ->
            result[m.groupValues[1].toIntOrNull() ?: return@forEach] =
                m.groupValues[2].toIntOrNull() ?: return@forEach
        }
        return result
    }

    private suspend fun parseMasterM3u8(
        masterUrl: String, referer: String, sourceName: String,
        qualityLabels: Map<Int, Int>, callback: (ExtractorLink) -> Unit
    ) {
        val masterResponse = try {
            app.get(masterUrl, headers = mapOf("Referer" to referer))
        } catch (e: Exception) {
            return
        }
        val playlistUrl = masterResponse.url.takeIf { it.isNotBlank() } ?: masterUrl
        val content = masterResponse.text

        if (!content.contains("#EXT-X-STREAM-INF")) {
            callback(newExtractorLink(sourceName, "HGCloud", playlistUrl, ExtractorLinkType.M3U8) {
                this.referer = referer; this.quality = Qualities.Unknown.value })
            return
        }

        var pendingH = -1

        content.lines().forEach { line ->
            val trimmed = line.trim()
            when {
                trimmed.startsWith("#EXT-X-STREAM-INF") -> {
                    val bw = Regex("""BANDWIDTH=(\d+)""").find(trimmed)
                        ?.groupValues?.get(1)?.toIntOrNull() ?: -1
                    pendingH = Regex("""RESOLUTION=\d+x(\d+)""").find(trimmed)
                        ?.groupValues?.get(1)?.toIntOrNull()
                        ?: (if (bw > 0) qualityLabels[bw / 1000] ?: -1 else -1)
                }
                !trimmed.startsWith("#") && trimmed.isNotBlank() && pendingH != -1 -> {
                    val variantUrl = resolveUrl(trimmed, playlistUrl) ?: run {
                        pendingH = -1
                        return@forEach
                    }
                    val label = if (pendingH > 0) "${pendingH}p" else "HGCloud"
                    callback(newExtractorLink(sourceName, "HGCloud $label", variantUrl,
                        ExtractorLinkType.M3U8) {
                        this.referer = referer
                        this.quality = if (pendingH > 0) pendingH else Qualities.Unknown.value
                    })
                    pendingH = -1
                }
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  HELPER — SearchResponse builder
    // ─────────────────────────────────────────────────────────────────────────
    private fun Element.toSearchResult(): SearchResponse? {
        val a     = selectFirst(".entry-title a") ?: return null
        val title = a.text()
        val href  = a.attr("href")
        val poster = fixUrlNull(
            selectFirst("img")?.let {
                it.attr("data-lazy-src").ifEmpty { it.attr("src") }
            }
        )?.replace(Regex("-[0-9]+x[0-9]+(?=\\.)"), "")
        val quality = getQualityFromString(
            selectFirst(".gmr-quality-item, .quality, .qualitylabel, span.quality")?.text())
        val score = Score.from10(
            selectFirst(".gmr-rating-item, .rating, .star-rating")
                ?.text()?.trim()?.replace(",", ".")?.toDoubleOrNull())
        val isTv = selectFirst(".gmr-numbeps") != null || href.contains("/tv/")
        return if (isTv)
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster; this.quality = quality; this.score = score }
        else
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster; this.quality = quality; this.score = score }
    }
}
