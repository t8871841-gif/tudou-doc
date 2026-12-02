package com.jarvis.app.command

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 第 116 批：FoneClaw 插件工具的执行器（plugin_* 两个，目录 1:1）。
 *
 * Jarvis 没有插件 APK 系统（MarketTools 是 Andee 集市的空壳，CallExtensionRegistry
 * 也是空壳），所以这批不建安装系统，只做目录给的两件事：
 *  - plugin_search：只搜官方插件元数据，绝不下载、不安装；
 *  - plugin_request_install：只生成结构化的安装提案并存下来，不下载、
 *    不安装，用户确认后怎么装是以后一批的事——提案里明说。
 *
 * 索引来源：先拉在线索引（FoneClaw 官方插件索引的公开地址），拉不到就
 * 用内置快照并明说。快照是 2026-12-02 从官方仓库的 plugin/plugins/
 * index.min.json 原样抄的两个官方插件（当时索引里就这两个），在线拉到
 * 了就以在线的为准。
 *
 * 安装提案存 filesDir/plugin_proposals.json：{id, pluginName,
 * displayName, pkg, version, createdAt, status}。
 *
 * 调用方是 JarvisDispatcher（toolExec 后台线程），联网同步做。
 */
object PluginCommands {

    private const val INDEX_URL =
        "https://raw.githubusercontent.com/FoneClaw-AI/foneclaw-android/main/plugin/plugins/index.min.json"
    private const val PROPOSALS_FILE = "plugin_proposals.json"
    private const val SNAPSHOT_DATE = "2026-12-02"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private data class PluginMeta(
        val name: String,
        val displayName: String,
        val pkg: String,
        val version: String,
        val capabilities: List<String>,
        val permissions: List<String>,
        val sha256: String,
    )

    /** 内置快照：2026-12-02 从官方索引原样抄的两个官方插件。 */
    private val SNAPSHOT = listOf(
        PluginMeta(
            name = "foneclaw:file-manager",
            displayName = "File Manager Plugin",
            pkg = "ai.android.claw.plugin.device.filemanager",
            version = "0.0.4",
            capabilities = listOf(
                "file.status", "file.open_settings", "file.list", "file.search",
                "file.read_text", "file.create", "file.write_text", "file.create_folder",
                "file.rename", "file.batch_rename", "file.delete", "file.download",
            ),
            permissions = listOf(
                "android.permission.MANAGE_EXTERNAL_STORAGE",
                "android.permission.INTERNET",
            ),
            sha256 = "9e3fde1145d13baa154e92fe609c85d11595083baa8ca1968825359cb1f50555",
        ),
        PluginMeta(
            name = "foneclaw:youtube-downloader",
            displayName = "YouTube Downloader Plugin",
            pkg = "ai.android.claw.plugin.media.youtubedownloader",
            version = "0.0.3",
            capabilities = listOf(
                "youtube.video_info", "youtube.download",
                "youtube.download_status", "youtube.download_cancel",
            ),
            permissions = listOf(
                "android.permission.INTERNET",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
                "android.permission.POST_NOTIFICATIONS",
            ),
            sha256 = "83839975dd3c0cf61af437d85711483be09df245e3647d896525bb147d3131d6",
        ),
    )

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    private fun proposalsFile(ctx: Context): File = File(ctx.filesDir, PROPOSALS_FILE)

    private fun readProposals(ctx: Context): JSONArray {
        val f = proposalsFile(ctx)
        if (!f.exists()) return JSONArray()
        return try {
            JSONArray(f.readText())
        } catch (_: Exception) {
            JSONArray()
        }
    }

    private fun writeProposals(ctx: Context, arr: JSONArray) {
        runCatching { proposalsFile(ctx).writeText(arr.toString()) }
    }

    /** 拉在线索引；失败返回 null（调用方退到内置快照）。 */
    private fun fetchLiveIndex(): List<PluginMeta>? {
        return try {
            val req = Request.Builder().url(INDEX_URL)
                .header("User-Agent", "Jarvis/1.0 (plugin_search)").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val arr = JSONArray(body)
                val out = ArrayList<PluginMeta>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val caps = ArrayList<String>()
                    val capArr = o.optJSONArray("capabilities")
                    if (capArr != null) {
                        for (j in 0 until capArr.length()) capArr.optString(j).takeIf { it.isNotEmpty() }?.let { caps.add(it) }
                    }
                    val perms = ArrayList<String>()
                    val permArr = o.optJSONArray("permissions")
                    if (permArr != null) {
                        for (j in 0 until permArr.length()) permArr.optString(j).takeIf { it.isNotEmpty() }?.let { perms.add(it) }
                    }
                    out.add(
                        PluginMeta(
                            name = o.optString("name"),
                            displayName = o.optString("displayName"),
                            pkg = o.optString("pkg"),
                            version = o.optString("version"),
                            capabilities = caps,
                            permissions = perms,
                            sha256 = o.optString("sha256"),
                        )
                    )
                }
                if (out.isEmpty()) null else out
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun oneLine(p: PluginMeta): String {
        val caps = if (p.capabilities.isEmpty()) "（没列能力）" else p.capabilities.joinToString("、")
        return "「${p.displayName}」（${p.name}，${p.version}）——包 ${p.pkg}；能力：$caps"
    }

    // ---------- plugin_search ----------

    /**
     * 搜官方插件元数据：query 为空列全部；否则按名字/显示名/包名/能力
     * 模糊匹配。只搜元数据，不下载、不安装。
     */
    fun searchPlugins(query: String): String {
        val q = query.trim().lowercase(Locale.US)
        val live = fetchLiveIndex()
        val (index, source) = if (live != null) {
            live to "在线索引"
        } else {
            SNAPSHOT to "在线索引够不到，列的是 $SNAPSHOT_DATE 的内置快照（当时官方索引里就这两个插件）"
        }
        val hits = if (q.isEmpty()) {
            index
        } else {
            index.filter { p ->
                p.name.lowercase(Locale.US).contains(q) ||
                    p.displayName.lowercase(Locale.US).contains(q) ||
                    p.pkg.lowercase(Locale.US).contains(q) ||
                    p.capabilities.any { it.lowercase(Locale.US).contains(q) }
            }
        }
        if (hits.isEmpty()) return "官方插件里没找到跟「$query」有关的（$source）；想装哪个用 plugin_request_install 提安装提案"
        val head = if (q.isEmpty()) "官方插件 ${hits.size} 个（$source）：" else "找到 ${hits.size} 个跟「$query」有关的官方插件（$source）："
        return head + "\n" + hits.joinToString("\n") { oneLine(it) } +
            "\n只搜了元数据，没下载、没安装任何东西"
    }

    // ---------- plugin_request_install ----------

    /**
     * 生成安装提案并存下来：按 name / 包名 / 显示名在索引里找，找到才立
     * 提案。什么都不下载、不安装——Jarvis 现在没有插件安装系统，提案先
     * 存着，等用户确认、等装插件的功能有了再走下一步。
     */
    fun requestInstall(ctx: Context, pluginName: String): String {
        val q = pluginName.trim()
        if (q.isEmpty()) return "plugin_request_install 需要 pluginName（插件名、包名或显示名，plugin_search 里看）"
        val live = fetchLiveIndex()
        val (index, source) = if (live != null) {
            live to "在线索引"
        } else {
            SNAPSHOT to "在线索引够不到，用 $SNAPSHOT_DATE 的内置快照找的"
        }
        val lower = q.lowercase(Locale.US)
        val found = index.firstOrNull { it.name.equals(q, ignoreCase = true) }
            ?: index.firstOrNull { it.pkg.equals(q, ignoreCase = true) }
            ?: index.firstOrNull { it.displayName.equals(q, ignoreCase = true) }
            ?: index.firstOrNull {
                it.name.lowercase(Locale.US).contains(lower) ||
                    it.displayName.lowercase(Locale.US).contains(lower)
            }
        if (found == null) {
            return "官方插件索引里没有「$q」（$source），提案立不起来——plugin_search 先看看有哪些"
        }
        val arr = readProposals(ctx)
        var maxId = 0L
        for (i in 0 until arr.length()) {
            val raw = arr.optJSONObject(i)?.optString("id").orEmpty()
            maxId = maxOf(maxId, raw.removePrefix("pp").toLongOrNull() ?: 0L)
        }
        val pid = "pp${maxId + 1}"
        val now = System.currentTimeMillis()
        arr.put(
            JSONObject()
                .put("id", pid)
                .put("pluginName", found.name)
                .put("displayName", found.displayName)
                .put("pkg", found.pkg)
                .put("version", found.version)
                .put("createdAt", now)
                .put("status", "pending")
        )
        writeProposals(ctx, arr)
        val perms = if (found.permissions.isEmpty()) "（没列）" else found.permissions.joinToString("、")
        val sha = if (found.sha256.isEmpty()) "（没给）" else found.sha256.take(16) + "…"
        return "安装提案 [$pid] 已立好（$source，${fmtTime(now)}）：\n" +
            "插件：${found.displayName}（${found.name}，${found.version}）\n" +
            "包名：${found.pkg}\n" +
            "能力：${if (found.capabilities.isEmpty()) "（没列）" else found.capabilities.joinToString("、")}\n" +
            "要的权限：$perms\n" +
            "包校验 sha256：$sha\n" +
            "注意：这只是提案，什么都没下载、没安装——Jarvis 现在没有插件安装系统，提案先存着，等你确认、等装插件的功能有了再走下一步"
    }
}
