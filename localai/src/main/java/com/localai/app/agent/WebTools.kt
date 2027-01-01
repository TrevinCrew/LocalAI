package com.localai.app.agent

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Lightweight on-device web search & webpage fetching tools.
 * Only invoked when the user enables the "Allow Internet & Browser" checkbox.
 */
object WebTools {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private const val MAX_FETCH_BYTES = 512 * 1024 // 512 KB

    private data class SearchHit(val title: String, val url: String, val snippet: String)

    fun searchWeb(query: String, maxResults: Int = 5): String {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return "Empty search query."

        val encoded = URLEncoder.encode(cleanQuery, "UTF-8")
        val hits = mutableListOf<SearchHit>()

        // 1. Primary: DuckDuckGo HTML endpoint
        runCatching {
            val req = Request.Builder()
                .url("https://html.duckduckgo.com/html/?q=$encoded")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val html = readBoundedText(resp.body?.byteStream(), MAX_FETCH_BYTES)
                    hits.addAll(parseDuckDuckGoHtml(html, maxResults))
                }
            }
        }

        // 2. Fallback: DuckDuckGo Instant Answer JSON + Wikipedia OpenSearch
        if (hits.isEmpty()) {
            runCatching {
                val req = Request.Builder()
                    .url("https://api.duckduckgo.com/?q=$encoded&format=json&no_html=1&skip_disambig=1")
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val json = JSONObject(readBoundedText(resp.body?.byteStream(), MAX_FETCH_BYTES))
                        val abstractText = json.optString("AbstractText", "").trim()
                        val abstractUrl = json.optString("AbstractURL", "").trim()
                        val heading = json.optString("Heading", cleanQuery).trim()
                        if (abstractText.isNotBlank()) {
                            hits.add(SearchHit(heading, abstractUrl, abstractText))
                        }
                        val related = json.optJSONArray("RelatedTopics") ?: JSONArray()
                        for (i in 0 until related.length()) {
                            if (hits.size >= maxResults) break
                            val item = related.optJSONObject(i) ?: continue
                            val text = item.optString("Text", "").trim()
                            val firstUrl = item.optString("FirstURL", "").trim()
                            if (text.isNotBlank() && firstUrl.isNotBlank()) {
                                hits.add(SearchHit(text.take(80), firstUrl, text))
                            }
                        }
                    }
                }
            }
        }

        if (hits.size < maxResults) {
            runCatching {
                val req = Request.Builder()
                    .url("https://en.wikipedia.org/w/api.php?action=opensearch&search=$encoded&limit=$maxResults&format=json")
                    .header("User-Agent", "LocalAI-Android/2.2.0")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONArray(readBoundedText(resp.body?.byteStream(), MAX_FETCH_BYTES))
                        val titles = arr.optJSONArray(1) ?: JSONArray()
                        val descs = arr.optJSONArray(2) ?: JSONArray()
                        val urls = arr.optJSONArray(3) ?: JSONArray()
                        for (i in 0 until titles.length()) {
                            if (hits.size >= maxResults) break
                            val t = titles.optString(i, "")
                            val d = descs.optString(i, "")
                            val u = urls.optString(i, "")
                            if (t.isNotBlank() && u.isNotBlank()) {
                                hits.add(SearchHit(t, u, d.ifBlank { "Wikipedia article for $t" }))
                            }
                        }
                    }
                }
            }
        }

        if (hits.isEmpty()) {
            return "No web results found for \"$cleanQuery\" (check internet connection or try a different query)."
        }

        return buildString {
            appendLine("Web search results for \"$cleanQuery\":")
            hits.take(maxResults).forEachIndexed { idx, hit ->
                appendLine("${idx + 1}. ${hit.title}")
                if (hit.url.isNotBlank()) appendLine("   URL: ${hit.url}")
                if (hit.snippet.isNotBlank()) appendLine("   Snippet: ${hit.snippet}")
            }
        }.trim()
    }

    fun fetchUrl(url: String, maxChars: Int = 10000): String {
        val cleanUrl = url.trim()
        require(cleanUrl.startsWith("https://", ignoreCase = true) || cleanUrl.startsWith("http://", ignoreCase = true)) {
            "Only http:// or https:// URLs are supported."
        }

        val req = Request.Builder()
            .url(cleanUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,text/plain,application/json;q=0.9,*/*;q=0.8")
            .get()
            .build()

        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                return@use "HTTP ${resp.code} fetching $cleanUrl"
            }
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            val raw = readBoundedText(resp.body?.byteStream(), MAX_FETCH_BYTES)
            val text = when {
                contentType.contains("application/json") || contentType.contains("text/plain") -> raw.trim()
                else -> htmlToReadableText(raw)
            }
            if (text.length > maxChars) {
                text.substring(0, maxChars) + "\n... [truncated after $maxChars chars]"
            } else {
                text.ifBlank { "(Page returned no readable text)" }
            }
        }
    }

    private fun parseDuckDuckGoHtml(html: String, maxResults: Int): List<SearchHit> {
        val hits = mutableListOf<SearchHit>()
        val anchorRegex = Regex(
            "<a[^>]*class=\"[^\"]*result__a[^\"]*\"[^>]*href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>",
            RegexOption.IGNORE_CASE
        )
        val snippetRegex = Regex(
            "<(?:a|div|span)[^>]*class=\"[^\"]*result__snippet[^\"]*\"[^>]*>([\\s\\S]*?)</(?:a|div|span)>",
            RegexOption.IGNORE_CASE
        )

        val anchors = anchorRegex.findAll(html).toList()
        val snippets = snippetRegex.findAll(html).toList()

        for (i in anchors.indices) {
            if (hits.size >= maxResults) break
            val rawHref = anchors[i].groupValues[1]
            val title = decodeHtmlEntities(anchors[i].groupValues[2].replace(Regex("<[^>]+>"), " "))
                .replace(Regex("\\s+"), " ")
                .trim()
            val snippet = snippets.getOrNull(i)?.groupValues?.get(1)?.let {
                decodeHtmlEntities(it.replace(Regex("<[^>]+>"), " "))
                    .replace(Regex("\\s+"), " ")
                    .trim()
            }.orEmpty()
            val resolvedUrl = unwrapDuckDuckGoUrl(rawHref)
            if (title.isNotBlank() && resolvedUrl.isNotBlank()) {
                hits.add(SearchHit(title, resolvedUrl, snippet))
            }
        }
        return hits
    }

    private fun unwrapDuckDuckGoUrl(rawHref: String): String {
        val unescaped = decodeHtmlEntities(rawHref)
        val uddgMatch = Regex("[?&]uddg=([^&]+)").find(unescaped)
        if (uddgMatch != null) {
            return runCatching { URLDecoder.decode(uddgMatch.groupValues[1], "UTF-8") }
                .getOrDefault(unescaped)
        }
        return if (unescaped.startsWith("//")) "https:$unescaped" else unescaped
    }

    internal fun htmlToReadableText(html: String): String {
        val title = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)
            .find(html)
            ?.groupValues?.getOrNull(1)
            ?.let { decodeHtmlEntities(it.replace(Regex("<[^>]+>"), " ")).trim() }
            .orEmpty()

        var text = html
            .replace(Regex("<!--[\\s\\S]*?-->"), " ")
            .replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<svg[^>]*>[\\s\\S]*?</svg>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<noscript[^>]*>[\\s\\S]*?</noscript>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</(?:p|div|li|tr|h[1-6]|section|article|header|footer|pre|blockquote)>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), " ")

        text = decodeHtmlEntities(text)
        val lines = text.lines()
            .map { it.replace(Regex("[ \\t\\r]+"), " ").trim() }
            .filter { it.isNotBlank() }

        return buildString {
            if (title.isNotBlank()) {
                appendLine("Title: $title")
                appendLine()
            }
            append(lines.joinToString("\n"))
        }.trim()
    }

    private fun decodeHtmlEntities(input: String): String {
        var s = input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
        s = Regex("&#(\\d+);").replace(s) { m ->
            m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
        }
        s = Regex("&#x([0-9a-fA-F]+);").replace(s) { m ->
            m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
        }
        return s
    }

    private fun readBoundedText(stream: java.io.InputStream?, maxBytes: Int): String {
        if (stream == null) return ""
        stream.use { input ->
            val buf = ByteArray(8192)
            val out = java.io.ByteArrayOutputStream()
            var total = 0
            while (total < maxBytes) {
                val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            return out.toString("UTF-8")
        }
    }
}
