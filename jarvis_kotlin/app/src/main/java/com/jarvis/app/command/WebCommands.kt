package com.jarvis.app.command

import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 第 115 批：FoneClaw 网页与购物工具的执行器（web_search / web_fetch /
 * shopping_compare）。
 *
 * Jarvis 之前没有联网搜索：MarketTools 是 Andee 集市的空壳，BrowserActivity
 * 是内置浏览器、不是给模型用的抓取器。所以这里新写一个 OkHttp 抓取层。
 *
 * 搜索源：先走 Bing（cn.bing.com，国内能打开），不行再走 DuckDuckGo
 * HTML 端。两个都没返回就如实说搜不到，不编结果、不编网址、不编价格。
 * 购物比价：目录原样是搜 Shopee 台湾和 momo，地区只是搜索提示——这台
 * 手机的用户在国内，比的是淘宝/京东/拼多多；返回的是搜索快照里的报价
 * 线索，不是实时结算价、库存或优惠价，描述和结果里都明说。
 */
object WebCommands {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    private const val MAX_RESULTS = 8

    data class WebResult(val title: String, val url: String, val snippet: String)

    /** 上网搜相关网页，返回标题、网址和摘要。 */
    fun searchWeb(query: String): String {
        val q = query.trim()
        if (q.isEmpty()) return "web_search 要搜索词"
        val results = searchBing(q) ?: searchDuckDuckGo(q)
        if (results.isNullOrEmpty()) {
            return "网上没搜到「$q」（Bing 和 DuckDuckGo 都没返回结果，可能是网络问题）"
        }
        return formatResults(q, results)
    }

    /** 第 119 批：给定时任务执行器用的结构化搜索（标题/网址/摘要列表，空搜索词返回空列表）。 */
    fun searchStructured(query: String): List<WebResult> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return searchBing(q) ?: searchDuckDuckGo(q) ?: emptyList()
    }

    /** 按网址抓一个网页，返回可读正文（最多 maxChars 字）。 */
    fun fetchPage(url: String, maxChars: Int): String {
        val u = url.trim()
        if (u.isEmpty()) return "web_fetch 要网址"
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            return "web_fetch 只要 http(s) 网址，你给的是「$u」"
        }
        val cap = maxChars.coerceIn(500, 20000)
        val req = Request.Builder().url(u).header("User-Agent", BROWSER_UA).build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return "抓网页失败：$u 返回 ${resp.code}"
                val contentType = resp.header("Content-Type").orEmpty()
                val body = resp.body?.string().orEmpty()
                if (body.isEmpty()) return "抓到了 $u，但内容是空的"
                if ("text/html" !in contentType &&
                    "<html" !in body.take(2000).lowercase()
                ) {
                    // 纯文本 / JSON 之类：直接贴原文（截断）。
                    return "（$u，非 HTML，直接贴原文）\n" + body.take(cap)
                }
                val title = Regex(
                    "<title>(.*?)</title>",
                    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
                ).find(body)?.groupValues?.get(1)?.let { stripTags(it).trim() }.orEmpty()
                val text = htmlToText(body)
                if (text.isBlank()) {
                    return "抓到了 $u，但没读出正文（可能是纯 JS 渲染的页面，只能看到空壳）"
                }
                "（$u）" + (if (title.isNotEmpty()) "\n标题：$title" else "") +
                    "\n正文：\n" + text.take(cap)
            }
        } catch (e: Exception) {
            "抓网页失败：${e.message ?: e.javaClass.simpleName}（可能是网址不对、没联网、或对方拒绝了这次抓取）"
        }
    }

    /** 给商品比价：搜淘宝/京东/拼多多的公开报价，返回比价线索。 */
    fun compareShopping(product: String): String {
        val p = product.trim()
        if (p.isEmpty()) return "shopping_compare 要商品名（例如“Pixel 9 手机壳”）"
        val results = searchBing("$p 淘宝 京东 拼多多 价格")
            ?: searchDuckDuckGo("$p 淘宝 京东 拼多多 价格")
        if (results.isNullOrEmpty()) {
            return "没搜到「$p」的比价信息（两个搜索源都没返回结果，可能是网络问题）"
        }
        return "「$p」的比价线索（来自网页搜索快照，是公开页面的报价，不是实时" +
            "结算价、库存或优惠价，买之前到商品页再核对）：\n" + formatResultLines(results)
    }

    // ---------- 搜索源 ----------

    /** Bing：cn.bing.com，国内能打开。返回 null = 没拿到可用结果。 */
    private fun searchBing(q: String): List<WebResult>? {
        val url = "https://cn.bing.com/search?q=${URLEncoder.encode(q, "UTF-8")}&count=10"
        val html = httpGet(url) ?: return null
        val out = ArrayList<WebResult>()
        val h2Re = Regex(
            """<h2><a href="([^"]+)"[^>]*>(.*?)</a></h2>""",
            RegexOption.DOT_MATCHES_ALL,
        )
        for (m in h2Re.findAll(html)) {
            val href = m.groupValues[1]
            // Bing 的站内跳转（/ck/a?...）解不出真实网址，直接跳过。
            if (!href.startsWith("http") || "bing.com/ck/" in href) continue
            val title = stripTags(m.groupValues[2]).trim()
            if (title.isEmpty()) continue
            // 摘要：h2 后面 1500 字内的第一个 <p>…</p>。
            val tailStart = (m.range.last + 1).coerceAtMost(html.length)
            val tailEnd = minOf(html.length, tailStart + 1500)
            val tail = html.substring(tailStart, tailEnd)
            val snip = Regex("""<p>(.*?)</p>""", RegexOption.DOT_MATCHES_ALL)
                .find(tail)?.groupValues?.get(1)?.let { stripTags(it).trim() }.orEmpty()
            out.add(WebResult(title, href, snip))
            if (out.size >= MAX_RESULTS) break
        }
        return out.ifEmpty { null }
    }

    /** DuckDuckGo HTML 端（无 Key 的公开搜索页），Bing 不行时兜底。 */
    private fun searchDuckDuckGo(q: String): List<WebResult>? {
        val url = "https://html.duckduckgo.com/html/?q=${URLEncoder.encode(q, "UTF-8")}"
        val html = httpGet(url) ?: return null
        val titles = Regex(
            """class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""",
            RegexOption.DOT_MATCHES_ALL,
        ).findAll(html).toList()
        val snips = Regex(
            """class="result__snippet"[^>]*>(.*?)</a>""",
            RegexOption.DOT_MATCHES_ALL,
        ).findAll(html).toList()
        val out = ArrayList<WebResult>()
        for (i in titles.indices) {
            val href = decodeDdgHref(titles[i].groupValues[1]) ?: continue
            val title = stripTags(titles[i].groupValues[2]).trim()
            if (title.isEmpty()) continue
            val snip = snips.getOrNull(i)?.groupValues?.get(1)
                ?.let { stripTags(it).trim() }.orEmpty()
            out.add(WebResult(title, href, snip))
            if (out.size >= MAX_RESULTS) break
        }
        return out.ifEmpty { null }
    }

    /** DuckDuckGo 的结果链接是 /l/?uddg=<真实网址>，解出真实网址。 */
    private fun decodeDdgHref(href: String): String? {
        if (href.startsWith("http")) return href
        val uddg = Regex("[?&]uddg=([^&]+)").find(href)?.groupValues?.get(1)
            ?: return null
        return runCatching { URLDecoder.decode(uddg, "UTF-8") }.getOrNull()
            ?.takeIf { it.startsWith("http") }
    }

    private fun httpGet(url: String): String? {
        val req = Request.Builder().url(url)
            .header("User-Agent", BROWSER_UA)
            .header("Accept-Language", "zh-CN,zh;q=0.9").build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    // ---------- 格式化 ----------

    private fun formatResults(q: String, results: List<WebResult>): String =
        "搜「$q」找到 ${results.size} 条：\n" + formatResultLines(results)

    private fun formatResultLines(results: List<WebResult>): String =
        results.mapIndexed { i, r ->
            "${i + 1}. ${r.title}\n   ${r.url}" +
                if (r.snippet.isNotEmpty()) "\n   ${r.snippet.take(160)}" else ""
        }.joinToString("\n")

    // ---------- HTML → 纯文本 ----------

    private fun htmlToText(html: String): String {
        var t = html
        t = Regex(
            "<script[\\s>].*?</script>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        ).replace(t, " ")
        t = Regex(
            "<style[\\s>].*?</style>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        ).replace(t, " ")
        t = Regex("<!--[\\s\\S]*?-->", RegexOption.DOT_MATCHES_ALL).replace(t, " ")
        t = Regex("<(p|div|li|h[1-6]|tr|br|section|article)[^>]*>", RegexOption.IGNORE_CASE)
            .replace(t, "\n")
        t = Regex("<[^>]+>").replace(t, " ")
        t = decodeEntities(t)
        return t.lines().map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString("\n").take(20000)
    }

    private fun stripTags(s: String): String =
        decodeEntities(Regex("<[^>]+>").replace(s, " "))
            .replace(Regex("\\s+"), " ").trim()

    private fun decodeEntities(s: String): String {
        var t = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
            .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
            .replace("&apos;", "'")
        t = Regex("&#(\\d+);").replace(t) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code == null || code <= 0 || code > 0x10FFFF) {
                m.value
            } else {
                String(Character.toChars(code))
            }
        }
        t = Regex("&#x([0-9a-fA-F]+);").replace(t) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code == null || code <= 0 || code > 0x10FFFF) {
                m.value
            } else {
                String(Character.toChars(code))
            }
        }
        return t
    }
}
