package com.jarvis.app.proactive

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.jarvis.app.JarvisPrefs
import com.jarvis.app.ReminderScheduler
import com.jarvis.app.command.SysinfoCommands
import com.jarvis.app.data.WeatherTool
import com.jarvis.app.net.LlmRegistry
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 批六：晨报组稿。只用本地可得数据（日期/星期、今日日历、待触发的提醒）+
 * 第二梯队批四新增的真实天气数据。日历没授权时如实说看不到，不假装没有日程；
 * 天气城市没配置/查询失败时如实说没有，不编造数值（这条红线继承自 CustomClient
 * 的系统提示词，晨报走的是独立的本地组稿通道，同样要守）。
 *
 * 简报接系统信息（2026-12-03，用户定“查询结果写一段摘要”）：组稿时先调
 * sysinfo_query 查昨天 0 点到现在的缓存（先采后查，超过 6 小时没同步就补采
 * 一轮），再让聊天模型（LlmRegistry.chatClient，单轮 askOnce，不进聊天历史）
 * 写一段不超过 100 字的摘要。查不到、没什么新的、模型没连上时各有去处，
 * 简报本身不断、不编数。
 */
object BriefComposer {

    data class CalEvent(val eventId: Long, val title: String, val beginMs: Long, val location: String)

    fun hasCalendarPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** 系统信息摘要的指令：只说值得早上知道的事，不编造，不寒暄。 */
    private const val SYSINFO_SUMMARY_PROMPT = "你是 Jarvis 的晨报助手。下面是手机系统信息缓存的查询结果（通知、短信、通话、日程的会话摘要，带一句缓存覆盖说明）。写一段不超过 100 字的中文摘要，只说值得先生早上知道的事：未接来电、未读的重要短信和通知。已经标“已读”的不用提；覆盖说明里写了没采到的来源，不要假装全。没有值得说的事就只回“没什么新的”四个字，不要编造查询结果里没有的人名、时间和数字，不要加寒暄。"

    /** 模型 30 秒内没回（或报错）：简报里如实说一句，不贴原始错误串。 */
    private const val SYSINFO_SUMMARY_FAILED = "系统信息摘要没写出来。"

    /**
     * 系统信息摘要：查昨天 0 点到现在的缓存，让模型写一段摘要。
     * 返回 null 时本段直接不出现（查不到、或没什么新的）；模型失败时返回一句
     * 如实说明，简报本身不断。单轮问答，不进聊天历史；超时 30 秒就放弃。
     */
    private suspend fun summarizeSysinfo(ctx: Context): String? {
        val startCal = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, -1)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        // querySysinfo 内部先验参、再按需补采一轮缓存；空结果是它自己的固定句式。
        val query = SysinfoCommands.querySysinfo(ctx, "all", "", fmt.format(startCal.time), fmt.format(Date()), 30)
        if (query.startsWith("系统信息缓存里没找到符合条件的")) return null
        val summary = withTimeoutOrNull(30_000) {
            suspendCancellableCoroutine<String?> { cont ->
                LlmRegistry.chatClient().askOnce(
                    ctx, SYSINFO_SUMMARY_PROMPT, query, null,
                    isAlive = { cont.isActive },
                    onResult = { if (cont.isActive) cont.resume(it) },
                    onError = { if (cont.isActive) cont.resume(null) }
                )
            }
        } ?: return SYSINFO_SUMMARY_FAILED
        val s = summary.trim()
        if (s.isEmpty() || s.trimEnd('。') == "没什么新的") return null
        return "系统信息：$s" + if (s.endsWith("。") || s.endsWith("！") || s.endsWith("？")) "" else "。"
    }

    /** 今天 0 点到明天 0 点的日程，按开始时间排序；没授权或查询失败返回空列表（调用方靠 hasCalendarPermission 区分）。 */
    fun todaysEvents(ctx: Context): List<CalEvent> {
        if (!hasCalendarPermission(ctx)) return emptyList()
        val start = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val end = (start.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(start.timeInMillis.toString())
            .appendPath(end.timeInMillis.toString())
            .build()
        val out = mutableListOf<CalEvent>()
        try {
            ctx.contentResolver.query(
                uri,
                arrayOf(
                    CalendarContract.Instances.EVENT_ID,
                    CalendarContract.Instances.TITLE,
                    CalendarContract.Instances.BEGIN,
                    CalendarContract.Instances.EVENT_LOCATION
                ),
                null, null, "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    out.add(
                        CalEvent(
                            eventId = c.getLong(0),
                            title = c.getString(1)?.takeIf { it.isNotBlank() } ?: "日程",
                            beginMs = c.getLong(2),
                            location = c.getString(3) ?: ""
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** 第二梯队批四：compose 改成 suspend——天气查询是网络 I/O，调用方（ReminderReceiver/
     * MainActivity）都已经相应改成异步调用，不在主线程/BroadcastReceiver 生命周期里卡住。 */
    suspend fun compose(ctx: Context): String {
        val now = Date()
        val dateStr = SimpleDateFormat("M月d日 EEEE", Locale.CHINESE).format(now)
        val sb = StringBuilder("早上好，先生。今天是$dateStr。")

        val city = JarvisPrefs.getWeatherCity(ctx)
        if (city.isBlank()) {
            // 没配置城市就不提天气这茬，不是每条晨报都要念叨"天气查不到"——用户没配置
            // 说明可能压根不在乎这个，安静跳过比反复报错更礼貌。
        } else {
            // 第二梯队批六修正：原本这里打算新开一个 net/WeatherClient.kt，后来发现工程里
            // "批十"早就有一个更成熟的 data/WeatherTool.kt（专门给聊天里问天气用的）——
            // Nominatim 优先、中文地名消歧更准，还带今明两日高低温/降水概率，比临时新写的
            // 那版更好。晨报改接这个既有的，删掉了重复的 WeatherClient.kt，不留两套。
            val weatherLine = suspendCancellableCoroutine<String?> { cont ->
                WeatherTool.fetch(city, tomorrow = false) { result ->
                    if (cont.isActive) cont.resume(result)
                }
            }
            sb.append(weatherLine ?: "天气没查到，可能是网络问题或者城市名没填对。")
            if (!sb.endsWith("。")) sb.append("。")
        }

        if (!hasCalendarPermission(ctx)) {
            sb.append("日历没有授权，今天的日程我看不到。")
        } else {
            val events = todaysEvents(ctx)
            if (events.isEmpty()) {
                sb.append("今天没有日程安排。")
            } else {
                val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
                sb.append("今天有 ${events.size} 个日程：")
                events.take(5).forEach { e ->
                    sb.append("${timeFmt.format(Date(e.beginMs))} ${e.title}")
                    if (e.location.isNotBlank()) sb.append("（${e.location}）")
                    sb.append("；")
                }
                if (events.size > 5) sb.append("还有 ${events.size - 5} 个就不念了。")
            }
        }
        val upcoming = ReminderScheduler.list(ctx).count {
            (it["atMs"] as? Long ?: 0L) > System.currentTimeMillis()
        }
        if (upcoming > 0) sb.append("另外有 $upcoming 条提醒在排队。")
        // 系统信息摘要：查不到、没什么新的时不出现；模型失败时如实说一句。
        summarizeSysinfo(ctx)?.let { sb.append(it) }
        sb.append("祝今天顺利。")
        return sb.toString()
    }
}
