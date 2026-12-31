package com.daddylive

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder

/**
 * DaddyLive - live sports schedule + 24/7 channels (dlstreams family).
 *
 * The public directory https://daddylive.pk lists every active mirror and exposes
 * check_status.php?url=... which answers JSON with the final (current) domain, so the
 * provider follows domain rotations by itself.
 *
 * Watch pages (/watch.php?id=N) expose 7 player wrappers; each wrapper leads to one of
 * several player families:
 *   - chaosdie.net  : window._econfig (custom base64 shuffle) -> JSON with direct HLS urls
 *   - wideiptv.top  : player page JS vars streamUrl/currentToken (short-lived token)
 *   - dembed.st     : Turnstile-gated edge playlist (only emitted when its URL answers)
 *   - others        : generic follow (iframe / .m3u8 sniffing)
 */
class DaddyLiveProvider : MainAPI() {
    override var mainUrl = "https://dlstreams.pk"
    override var name = "DaddyLive"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Live)

    private val directoryUrl = "https://daddylive.pk"
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private var baseCache: String? = null
    private var baseAt = 0L

    // ------------------------------------------------------------------ domain discovery

    private suspend fun resolveBase(): String {
        val now = System.currentTimeMillis()
        val cached = baseCache
        if (cached != null && now - baseAt < 30 * 60_000L) return cached

        val mirrors = LinkedHashSet<String>()
        runCatching {
            val html = app.get("$directoryUrl/", headers = mapOf("User-Agent" to ua)).text
            Regex("data-url=\"(https?://[^\"]+)\"").findAll(html).forEach { m ->
                val u = m.groupValues[1].trim().trimEnd('/')
                if (u.isNotEmpty()) mirrors.add(u)
            }
        }

        for (m in mirrors) {
            val finalUrl = runCatching {
                val txt = app.get(
                    "$directoryUrl/check_status.php?url=" + URLEncoder.encode(m, "UTF-8"),
                    headers = mapOf("User-Agent" to ua, "Referer" to "$directoryUrl/")
                ).text
                val j = JSONObject(txt)
                if (j.optString("status") == "online") j.optString("final_url") else ""
            }.getOrDefault("")
            val origin = originOf(finalUrl)
            if (origin.isNotEmpty()) {
                baseCache = origin
                baseAt = now
                return origin
            }
        }

        // Fallback: probe the mirrors (and the known hosts) directly for a schedule page.
        val candidates = ArrayList<String>()
        candidates.addAll(mirrors)
        candidates.addAll(listOf("https://dlstreams.pk", "https://dlhd.pk", "https://dlhd.st", "https://dlstreams.st"))
        for (c in candidates) {
            val html = runCatching { app.get("$c/", headers = mapOf("User-Agent" to ua)).text }.getOrNull().orEmpty()
            if (html.contains("watch.php") && (html.contains("schedule__event") || html.contains("24-7-channels"))) {
                val origin = originOf(c).ifEmpty { c }
                baseCache = origin
                baseAt = now
                return origin
            }
        }
        return cached ?: mainUrl
    }

    // ------------------------------------------------------------------ main page / search

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), false)
        val base = resolveBase()
        val lists = ArrayList<HomePageList>()

        val channels = runCatching { fetchChannels(base) }.getOrDefault(emptyList())
        if (channels.isNotEmpty()) lists.add(HomePageList("24/7 Channels", channels))

        runCatching {
            val html = app.get("$base/", headers = mapOf("User-Agent" to ua)).text
            val byCategory = LinkedHashMap<String, MutableList<SearchResponse>>()
            for ((cat, item) in scheduleItems(html, base)) {
                byCategory.getOrPut(cat) { ArrayList() }.add(item)
            }
            for ((cat, items) in byCategory) {
                if (items.isNotEmpty() && lists.none { it.name == cat }) {
                    lists.add(HomePageList(cat, items))
                }
            }
        }

        return newHomePageResponse(lists, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val base = resolveBase()
        val all = ArrayList<SearchResponse>()
        runCatching { all.addAll(fetchChannels(base)) }
        runCatching {
            val html = app.get("$base/", headers = mapOf("User-Agent" to ua)).text
            all.addAll(scheduleItems(html, base).map { it.second })
        }
        return all.filter { it.name.lowercase().contains(q) }.distinctBy { it.url }.take(80)
    }

    private suspend fun fetchChannels(base: String): List<SearchResponse> {
        val html = app.get("$base/24-7-channels.php", headers = mapOf("User-Agent" to ua)).text
        val doc = Jsoup.parse(html, base)
        val out = ArrayList<SearchResponse>()
        for (a in doc.select("a.card[href*=watch.php]")) {
            val id = Regex("[?&]id=([0-9]+)").find(a.attr("href"))?.groupValues?.get(1) ?: continue
            val name = a.selectFirst(".card__title")?.text()?.trim().orEmpty()
                .ifBlank { a.attr("data-title").trim() }
                .ifBlank { "Channel $id" }
            out.add(newMovieSearchResponse(name, "$base/watch.php?id=$id", TvType.Live))
        }
        return out.distinctBy { it.url }
    }

    private fun scheduleItems(html: String, base: String): List<Pair<String, SearchResponse>> {
        val doc = Jsoup.parse(html, base)
        val out = ArrayList<Pair<String, SearchResponse>>()
        for (cat in doc.select(".schedule__category")) {
            val catName = cat.selectFirst(".card__meta")?.text()?.trim().orEmpty().ifBlank { "Schedule" }
            for (ev in cat.select(".schedule__event")) {
                val title = ev.selectFirst(".schedule__eventTitle")?.text()?.trim().orEmpty()
                if (title.isBlank()) continue
                val time = ev.selectFirst(".schedule__time")?.attr("data-time").orEmpty()
                for (a in ev.select(".schedule__channels a[href]")) {
                    val href = a.attr("href")
                    if (!href.contains("watch.php")) continue
                    val id = Regex("[?&]id=([0-9]+)").find(href)?.groupValues?.get(1) ?: continue
                    val chName = a.attr("title").ifBlank { a.text() }.trim()
                    val label = buildString {
                        if (time.isNotBlank()) append(time).append("  ")
                        append(title)
                        if (chName.isNotBlank()) append(" — ").append(chName)
                    }
                    out.add(catName to newMovieSearchResponse(label, "$base/watch.php?id=$id", TvType.Live))
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------------ load / loadLinks

    override suspend fun load(url: String): LoadResponse? {
        val html = runCatching { app.get(url, headers = mapOf("User-Agent" to ua)).text }.getOrNull() ?: return null
        val title = Regex("<h2[^>]*>([^<]+)</h2>").find(html)?.groupValues?.get(1)?.trim().orEmpty()
            .ifBlank { Regex("<title>([^<|]+)").find(html)?.groupValues?.get(1)?.trim().orEmpty() }
            .ifBlank { "DaddyLive" }
        return newMovieLoadResponse(title, url, TvType.Live, url) {
            this.plot = "DaddyLive live stream"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val watchUrl = data
        val html = runCatching { app.get(watchUrl, headers = mapOf("User-Agent" to ua)).text }.getOrNull() ?: return false
        val doc = Jsoup.parse(html, watchUrl)
        val buttons = doc.select("button.player-btn[data-url]")
        var found = false
        var index = 0
        for (b in buttons) {
            index++
            val wrapper = abs(watchUrl, b.attr("data-url").trim())
            if (wrapper.isEmpty()) continue
            val label = "بث $index"
            val ok = runCatching { resolveWrapper(callback, watchUrl, wrapper, label) }.getOrDefault(false)
            if (ok) found = true
        }
        return found
    }

    private suspend fun resolveWrapper(
        callback: (ExtractorLink) -> Unit,
        watchUrl: String,
        wrapperUrl: String,
        label: String
    ): Boolean {
        val html = runCatching {
            app.get(wrapperUrl, headers = mapOf("User-Agent" to ua, "Referer" to watchUrl)).text
        }.getOrNull() ?: return false
        val target = firstIframe(html, wrapperUrl) ?: return false
        val host = hostOf(target)
        return when {
            host.contains("chaosdie") -> resolveChaosdie(callback, target, watchUrl, label)
            host.contains("ehgembxe") || host.contains("prodigyliquise") -> resolveJw(callback, target, label)
            target.contains("premiumtv/daddy.php") || host.contains("dembed") -> resolveDembed(callback, target, label)
            host.contains("wideiptv") || host.contains("ksohls") || target.contains("daddyhd.php") ->
                resolveWideFamily(callback, target, label, 0)
            else -> resolveGeneric(callback, target, label, 0)
        }
    }

    private suspend fun resolveChaosdie(
        callback: (ExtractorLink) -> Unit,
        embedUrl: String,
        watchUrl: String,
        label: String
    ): Boolean {
        val html = runCatching {
            app.get(embedUrl, headers = mapOf("User-Agent" to ua, "Referer" to watchUrl)).text
        }.getOrNull() ?: return false
        val blob = Regex("window\\._econfig\\s*=\\s*'([^']+)'").find(html)?.groupValues?.get(1) ?: return false
        val json = decodeEconfig(blob) ?: return false
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return false
        val url = obj.optString("stream_url_nop2p").ifBlank { obj.optString("stream_url") }
        if (!url.startsWith("http")) return false
        val origin = originOf(embedUrl).ifEmpty { "https://chaosdie.net" }
        emit(
            callback, "$label · مشغّل 2", url, "$origin/",
            mapOf("User-Agent" to ua, "Referer" to "$origin/", "Origin" to origin)
        )
        return true
    }

    private class Raw(val code: Int, val body: ByteArray, val finalUrl: String) {
        val text: String get() = String(body, Charsets.UTF_8)
    }

    /** Plain HttpURLConnection GET (follows redirects, returns final URL + bytes). */
    private fun httpRaw(url: String, referer: String? = null, origin: String? = null, timeoutMs: Int = 15000): Raw? {
        return runCatching {
            val con = URL(url).openConnection() as HttpURLConnection
            con.instanceFollowRedirects = true
            con.connectTimeout = timeoutMs
            con.readTimeout = timeoutMs
            con.setRequestProperty("User-Agent", ua)
            con.setRequestProperty("Accept", "*/*")
            if (!referer.isNullOrBlank()) con.setRequestProperty("Referer", referer)
            if (!origin.isNullOrBlank()) con.setRequestProperty("Origin", origin)
            val code = con.responseCode
            val stream = if (code in 200..299) con.inputStream else con.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            val finalUrl = con.url?.toString().orEmpty()
            con.disconnect()
            Raw(code, bytes, finalUrl)
        }.getOrNull()
    }

    /**
     * JW wrapper (player 4 family): the embed page (after ehgembxe.cfd's 301 to
     * prodigyliquise.ddns.net) carries <meta name="tk">, the ticket endpoint returns a 1+N byte
     * blob and the HLS URL is XOR-encoded in it: url[i-1] = blob[i] ^ tk[(i-1)%len] ^ (blob[0]+i-1).
     */
    private suspend fun resolveJw(callback: (ExtractorLink) -> Unit, pageUrl: String, label: String): Boolean {
        val page = httpRaw(pageUrl, referer = "https://dlstreams.pk/") ?: return false
        if (page.code != 200) return false
        val html = page.text
        val tk = Regex("<meta\\s+name=[\"']tk[\"']\\s+content=[\"']([^\"']+)[\"']").find(html)?.groupValues?.get(1) ?: return false
        val metas = Regex("<meta\\s+name=[\"']([^\"']+)[\"']\\s+content=[\"']([^\"']*)[\"']").findAll(html)
            .associate { it.groupValues[1] to it.groupValues[2] }
        val ticketBase = metas["tu"]?.takeIf { it.startsWith("http") } ?: "https://tims-001.servehttp.com"
        val ticket = httpRaw("$ticketBase/p/$tk", referer = page.finalUrl) ?: return false
        if (ticket.code != 200 || ticket.body.size < 2) return false
        val url = decodeTicketXor(ticket.body, tk)
        if (!url.startsWith("http")) return false
        val origin = originOf(page.finalUrl).ifEmpty { originOf(pageUrl) }
        val probe = httpRaw(url, referer = "$origin/", origin = origin) ?: return false
        if (probe.code != 200 || !probe.text.contains("#EXTM3U")) return false
        emit(
            callback, "$label · JW", url, page.finalUrl,
            mapOf("User-Agent" to ua, "Referer" to "$origin/", "Origin" to origin)
        )
        return true
    }

    private fun decodeTicketXor(blob: ByteArray, tk: String): String {
        val first = blob[0].toInt() and 0xFF
        val sb = StringBuilder(blob.size)
        for (i in 1 until blob.size) {
            val v = (blob[i].toInt() and 0xFF) xor (tk[(i - 1) % tk.length].code and 0xFF) xor ((first + i - 1) and 0xFF)
            sb.append(v.toChar())
        }
        return sb.toString()
    }

    /** chaosdie / reportswop _econfig: base64 -> 4 quarters, drop the 4th char of each, permute [2,0,3,1], base64 -> JSON */
    private fun decodeEconfig(blob: String): String? {
        return runCatching {
            val raw = String(Base64.decode(blob, Base64.DEFAULT), Charsets.ISO_8859_1)
            val n = raw.length / 4
            if (n < 8) return@runCatching null
            val order = intArrayOf(2, 0, 3, 1)
            val slots = arrayOfNulls<String>(4)
            for (i in 0 until 4) {
                val part = raw.substring(i * n, (i + 1) * n)
                val chopped = part.substring(0, 3) + part.substring(4)
                val decoded = Base64.decode(chopped.toByteArray(Charsets.ISO_8859_1), Base64.DEFAULT)
                slots[order[i]] = String(decoded, Charsets.ISO_8859_1)
            }
            val joined = slots.joinToString("") { it ?: "" }
            String(Base64.decode(joined.toByteArray(Charsets.ISO_8859_1), Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()
    }

    private suspend fun resolveDembed(callback: (ExtractorLink) -> Unit, pageUrl: String, label: String): Boolean {
        val html = runCatching {
            app.get(pageUrl, headers = mapOf("User-Agent" to ua, "Referer" to "https://dlstreams.pk/")).text
        }.getOrNull() ?: return false
        val src = Regex("const\\s+SRC\\s*=\\s*\"([^\"]+)\"").find(html)?.groupValues?.get(1)
            ?.replace("\\/", "/") ?: return false
        val origin = originOf(pageUrl)
        if (!probePlaylist(src, pageUrl, origin)) return false
        emit(callback, "$label · dembed", src, pageUrl, mapOf("User-Agent" to ua, "Referer" to pageUrl, "Origin" to origin))
        return true
    }

    private suspend fun resolveWideFamily(
        callback: (ExtractorLink) -> Unit,
        pageUrl: String,
        label: String,
        depth: Int
    ): Boolean {
        val html = runCatching {
            app.get(pageUrl, headers = mapOf("User-Agent" to ua, "Referer" to "https://dlstreams.pk/")).text
        }.getOrNull() ?: return false

        val streamMatch = Regex("streamUrl\\s*:\\s*\"([^\"]+)\"").find(html)
        if (streamMatch != null) {
            val url = streamMatch.groupValues[1].replace("\\/", "/")
            val origin = originOf(pageUrl)
            if (probePlaylist(url, pageUrl, origin)) {
                emit(callback, "$label · wideiptv", url, pageUrl, mapOf("User-Agent" to ua, "Referer" to pageUrl, "Origin" to origin))
                return true
            }
            return false
        }
        if (depth < 2) {
            val fr = firstIframe(html, pageUrl)
            if (fr != null && (hostOf(fr).contains("wideiptv") || fr.contains("/player/"))) {
                return resolveWideFamily(callback, fr, label, depth + 1)
            }
        }
        return resolveGeneric(callback, pageUrl, label, depth)
    }

    private suspend fun resolveGeneric(
        callback: (ExtractorLink) -> Unit,
        pageUrl: String,
        label: String,
        depth: Int
    ): Boolean {
        val html = runCatching { app.get(pageUrl, headers = mapOf("User-Agent" to ua)).text }.getOrNull() ?: return false
        val text = html.replace("\\/", "/").replace("\\u002F", "/")
        val m3u8 = Regex("https?://[^\"'<> ]+?\\.m3u8[^\"'<> ]*").find(text)?.value
        if (m3u8 != null) {
            val origin = originOf(pageUrl)
            if (probePlaylist(m3u8, pageUrl, origin)) {
                emit(callback, "$label · stream", m3u8, pageUrl, mapOf("User-Agent" to ua, "Referer" to pageUrl, "Origin" to origin))
                return true
            }
        }
        if (depth < 2) {
            val fr = firstIframe(html, pageUrl)
            if (fr != null && !fr.contains("about:blank")) {
                return resolveGeneric(callback, fr, label, depth + 1)
            }
        }
        return false
    }

    // ------------------------------------------------------------------ helpers

    private suspend fun probePlaylist(url: String, referer: String, origin: String): Boolean {
        val body = runCatching {
            app.get(url, headers = mapOf("User-Agent" to ua, "Referer" to referer, "Origin" to origin)).text
        }.getOrNull().orEmpty()
        return body.contains("#EXTM3U")
    }

    private suspend fun emit(
        callback: (ExtractorLink) -> Unit,
        label: String,
        url: String,
        referer: String,
        headers: Map<String, String>
    ) {
        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = label,
                url = url,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = referer
                this.headers = headers
                this.quality = Qualities.Unknown.value
            }
        )
    }

    private fun firstIframe(html: String, pageUrl: String): String? {
        for (tag in Regex("<iframe[^>]+>", RegexOption.IGNORE_CASE).findAll(html).map { it.value }) {
            val src = Regex("src\\s*=\\s*\"([^\"]+)\"").find(tag)?.groupValues?.get(1)?.trim().orEmpty()
            if (src.isBlank() || src == "about:blank" || src.startsWith("javascript")) continue
            if (isAdHost(src)) continue
            return abs(pageUrl, src)
        }
        return null
    }

    private fun isAdHost(u: String): Boolean {
        val l = u.lowercase()
        val ads = listOf(
            "histats", "profitablerate", "adsboosters", "daffytrainel", "babisharzawa",
            "effectivecpmnetwork", "gstatic", "doubleclick", "capitalhospitals",
            "reliedhounder", "justestslacked", "chatango", "google.com/recaptcha",
            "challenges.cloudflare.com", "disable-devtool"
        )
        return ads.any { l.contains(it) }
    }

    private fun abs(base: String, href: String): String {
        val h = href.trim()
        return when {
            h.startsWith("http://") || h.startsWith("https://") -> h
            h.startsWith("//") -> "https:$h"
            h.startsWith("/") -> originOf(base).ifEmpty { mainUrl } + h
            h.isEmpty() -> ""
            else -> base.substringBefore("?").trimEnd('/') + "/" + h
        }
    }

    private fun hostOf(url: String): String = runCatching {
        URI(url).host.orEmpty().lowercase()
    }.getOrDefault("")

    private fun originOf(url: String): String = runCatching {
        val u = URI(url)
        if (u.scheme == null || u.host == null) "" else u.scheme + "://" + u.host
    }.getOrDefault("")
}
