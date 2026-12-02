package com.jarvis.app.command

import android.content.Context
import com.jarvis.app.memory.MemoryDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 第 117 批：FoneClaw 系统信息工具（sysinfo_* 四个，目录 1:1）。
 *
 * 只读本地缓存（SysinfoCollector 采的），从不扫 live 系统源、不开系统面板
 * （目录原话）。查到的行带 sourceRef，可与 live 工具（sms_list /
 * calendar_list_events）的结果去重。
 *
 * 汇总规则（显示方式一批 §15）：query 只给会话摘要，不贴原始全文；全文只
 * 在 sysinfo_thread 里给。删只删缓存，永远不动原始通知、短信、通话记录、
 * 日历（目录原话，删的结果里也会再说一遍）。
 *
 * 覆盖说明（查不到就说缺了哪路，不装作全的）：
 * - 通知：要开“通知使用权”（设置里“授权读取通知”）；没开就只剩监听器
 *   内存里的 60 条，缓存里没有。
 * - 短信 / 通话 / 日程：近 7 天（日程是昨天到未来 7 天），缓存超过 6 小时
 *   没同步时查询会先采一轮；权限没给的那路采不到。
 * - 邮件：没采，走 live mail_list；无障碍输入：没采（没有可采的源）。
 */
object SysinfoCommands {

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("M月d日 HH:mm", Locale.US).format(Date(ms))

    /** 目录的时间格式：yyyy-MM-dd HH:mm[:ss]，本机时区；只写到日也认。 */
    private fun parseLocalDateTime(raw: String): Long? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val fmts = arrayOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd")
        for (f in fmts) {
            runCatching {
                val sdf = SimpleDateFormat(f, Locale.US)
                sdf.isLenient = false
                return sdf.parse(t)?.time
            }
        }
        return null
    }

    /** 查询结果头：缓存多旧、缺了哪路、邮件/输入没采。 */
    private fun coverageHeader(ctx: Context, harvested: SysinfoCollector.HarvestReport?): String {
        val parts = ArrayList<String>()
        val last = SysinfoCollector.lastHarvestAt(ctx)
        if (harvested != null) {
            parts.add("刚同步了一轮缓存（短信新收 ${harvested.sms} 条、通话 ${harvested.calls} 条、日程 ${harvested.calendar} 条）")
        } else if (last > 0) {
            parts.add("缓存最后同步于 ${fmtTime(last)}")
        } else {
            parts.add("缓存还没同步过（通知是监听器随到随存的）")
        }
        val skipped = SysinfoCollector.lastHarvestSkipped(ctx)
        if (skipped.isNotEmpty()) parts.add("没采到的：$skipped")
        parts.add("邮件没进缓存，走 live mail_list 查；无障碍输入没采")
        return parts.joinToString("；")
    }

    // ---------- sysinfo_query ----------

    /**
     * 按来源 / 时间窗 / 关键词查缓存里的会话。sourceType：all（默认）/
     * notification / sms / call / calendar。返回会话摘要，不贴全文。
     */
    fun querySysinfo(
        ctx: Context,
        sourceType: String,
        keyword: String,
        startLocalDateTime: String,
        endLocalDateTime: String,
        limit: Int,
    ): String {
        // 先验参数再采集：参数错了不该白采一轮。
        val st = sourceType.trim().lowercase(Locale.US)
        val sources = when (st) {
            "", "all" -> SysinfoCollector.ALL_SOURCES
            "notification", "sms", "call", "calendar" -> listOf(st)
            else -> return "sysinfo_query 的 sourceType 只要 all / notification / sms / call / calendar，你给的是「$sourceType」"
        }
        val harvested = SysinfoCollector.harvestIfStale(ctx)
        val from = parseLocalDateTime(startLocalDateTime) ?: 0L
        val to = parseLocalDateTime(endLocalDateTime) ?: 0L
        if (from > 0 && to > 0 && to <= from) return "结束时间比开始还早，查不了"
        val cap = limit.coerceIn(1, 100)
        val events = runBlocking {
            MemoryDatabase.getDatabase(ctx).sysinfoDao()
                .listFiltered(sources, from, to, keyword.trim(), cap)
        }
        val header = coverageHeader(ctx, harvested)
        if (events.isEmpty()) {
            return "系统信息缓存里没找到符合条件的（$header）"
        }
        // 按会话分组：每会话只露最新一条的摘要。
        val threads = LinkedHashMap<String, ArrayList<com.jarvis.app.memory.SysinfoEvent>>()
        for (e in events) threads.getOrPut(e.threadKey) { ArrayList() }.add(e)
        val lines = ArrayList<String>()
        for ((key, list) in threads) {
            val latest = list.first()
            val allReviewed = list.all { it.reviewed == 1 }
            val sourceName = SysinfoCollector.sourceLabel(latest.sourceType)
            val countText = if (list.size > 1) "，${list.size} 条" else ""
            val reviewedText = if (allReviewed) "，已读" else ""
            lines.add("[$key] ${latest.title}（$sourceName$countText，最新 ${fmtTime(latest.occurredAt)}$reviewedText）— ${latest.preview}")
        }
        return "系统信息 ${threads.size} 个会话（$header）：\n" + lines.joinToString("\n") +
            "\n要看某个会话的全文，用 sysinfo_thread 传它的 threadKey。"
    }

    // ---------- sysinfo_thread ----------

    /** 读一个会话的全部事件（全文），最新在前。 */
    fun loadThread(ctx: Context, threadKey: String, limit: Int): String {
        val key = threadKey.trim()
        if (key.isEmpty()) return "sysinfo_thread 需要 threadKey（sysinfo_query 结果里的 [方括号]）"
        val cap = limit.coerceIn(1, 50)
        val events = runBlocking {
            MemoryDatabase.getDatabase(ctx).sysinfoDao().listThread(key, cap)
        }
        if (events.isEmpty()) return "没有 threadKey 是「$key」的会话（sysinfo_query 先查一下）"
        val first = events.first()
        val lines = events.mapIndexed { i, e ->
            val reviewedText = if (e.reviewed == 1) "（已读）" else ""
            "${i + 1}. [${fmtTime(e.occurredAt)}] ${e.title}$reviewedText\n   ${e.body}"
        }
        return "会话「${first.title}」（${SysinfoCollector.sourceLabel(first.sourceType)}，${events.size} 条）：\n" +
            lines.joinToString("\n")
    }

    // ---------- sysinfo_mark_reviewed ----------

    /**
     * 把事件标为已读：eventIds（JSON 数组或逗号分隔的 id 列表）或 threadKey
     * （整会话标已读），至少给一个。
     */
    fun markReviewed(ctx: Context, eventIds: JSONArray?, eventIdsRaw: String, threadKey: String): String {
        val ids = ArrayList<Long>()
        if (eventIds != null) {
            for (i in 0 until eventIds.length()) {
                eventIds.opt(i)?.toString()?.trim()?.toLongOrNull()?.let { ids.add(it) }
            }
        } else if (eventIdsRaw.trim().isNotEmpty()) {
            val raw = eventIdsRaw.trim()
            if (raw.startsWith("[")) {
                runCatching {
                    val arr = JSONArray(raw)
                    for (i in 0 until arr.length()) {
                        arr.opt(i)?.toString()?.trim()?.toLongOrNull()?.let { ids.add(it) }
                    }
                }
            } else {
                raw.split(",").mapNotNull { it.trim().toLongOrNull() }.forEach { ids.add(it) }
            }
        }
        val key = threadKey.trim()
        if (ids.isEmpty() && key.isEmpty()) {
            return "sysinfo_mark_reviewed 需要 eventIds（事件 id 列表）或 threadKey（二选一）"
        }
        val changed = runBlocking {
            val dao = MemoryDatabase.getDatabase(ctx).sysinfoDao()
            var n = 0
            // 只数新标的（DAO 里带 reviewed = 0 的条件）：id 与会话重叠时不重复数。
            if (ids.isNotEmpty()) n += dao.markReviewedByIds(ids)
            if (key.isNotEmpty()) n += dao.markReviewedByThread(key)
            n
        }
        return if (changed > 0) "已把 $changed 条标为已读" else "没新标的：要么已经是已读，要么 id 或 threadKey 对不上"
    }

    // ---------- sysinfo_delete ----------

    /**
     * 删缓存：threadKey / sourceType / keyword / beforeLocalDateTime 至少给
     * 一个过滤，否则要 deleteAll=true 才删全表。只删本地缓存，原始通知、
     * 短信、通话记录、日历一个都不动。
     */
    fun deleteSysinfo(
        ctx: Context,
        threadKey: String,
        sourceType: String,
        keyword: String,
        beforeLocalDateTime: String,
        deleteAll: Boolean,
    ): String {
        val key = threadKey.trim()
        val st = sourceType.trim().lowercase(Locale.US)
        val kw = keyword.trim()
        val before = parseLocalDateTime(beforeLocalDateTime) ?: 0L
        if (key.isEmpty() && st.isEmpty() && kw.isEmpty() && before <= 0 && !deleteAll) {
            return "sysinfo_delete 至少要一个过滤（threadKey / sourceType / keyword / beforeLocalDateTime），或传 deleteAll=true 删全表"
        }
        if (st.isNotEmpty() && st !in SysinfoCollector.ALL_SOURCES) {
            return "sysinfo_delete 的 sourceType 只要 notification / sms / call / calendar，你给的是「$sourceType」"
        }
        val deleted = runBlocking {
            MemoryDatabase.getDatabase(ctx).sysinfoDao()
                .deleteByFilter(key, st, kw, before)
        }
        return if (deleted > 0) {
            "已从系统信息缓存里删了 $deleted 条（只删了缓存，原始通知、短信、通话记录、日历都没动）"
        } else {
            "缓存里没有符合条件的，没删掉任何东西"
        }
    }
}
