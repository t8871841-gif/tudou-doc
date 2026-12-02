package com.jarvis.app.command

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.jarvis.app.JarvisPrefs
import com.jarvis.app.memory.MemoryDatabase
import com.jarvis.app.memory.SysinfoEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 第 117 批：系统信息采集（FoneClaw SysInfo 的本地缓存层）。
 *
 * 采什么（只采本机已有权限、已有现成读法的数据）：
 * - 通知：JarvisNotificationListener 收到就存一条（持续采集，唯一真“连续”的源）。
 * - 短信 / 通话记录 / 日程：harvest() 直接读系统 Provider（近 7 天短信与通话、
 *   昨天到未来 7 天的日程），按 sourceRef 去重写进库。
 * - 邮件：不采。IMAP 拉取慢、要账号往返，live mail_list 仍是查邮件的路；
 *   查询结果头里会明说。
 * - 无障碍输入：不采。Jarvis 的无障碍服务不记输入事件，没有可采的源。
 * 采集覆盖不全是目录允许的状态（“Collection coverage may be incomplete”），
 * 缺了哪路、缓存多旧，查询结果头里都明说，不装作全的。
 *
 * 什么时候采：
 * - 通知：监听器回调里随到随存（后台协程，不堵主线程）。
 * - 其余三路：sysinfo_query 里缓存超过 6 小时（或从没采过）时先采后查；
 *   MainActivity 启动时也触发一次（后台线程），让缓存平时就是热的。
 * 保留 30 天：每次 harvest 删掉 occurredAt 早于 30 天前的行。
 */
object SysinfoCollector {

    const val SOURCE_NOTIFICATION = "notification"
    const val SOURCE_SMS = "sms"
    const val SOURCE_CALL = "call"
    const val SOURCE_CALENDAR = "calendar"

    val ALL_SOURCES = listOf(SOURCE_NOTIFICATION, SOURCE_SMS, SOURCE_CALL, SOURCE_CALENDAR)

    /** 缓存超过这么久没同步，查询时先采后查。 */
    const val STALE_MS = 6 * 3600_000L

    private const val RETENTION_MS = 30L * 86_400_000L
    private const val HARVEST_WINDOW_MS = 7L * 86_400_000L
    private const val SMS_CAP = 300
    private const val CALL_CAP = 200
    private const val CALENDAR_CAP = 200

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("M月d日 HH:mm", Locale.US).format(Date(ms))

    fun sourceLabel(source: String): String = when (source) {
        SOURCE_NOTIFICATION -> "通知"
        SOURCE_SMS -> "短信"
        SOURCE_CALL -> "通话"
        SOURCE_CALENDAR -> "日程"
        else -> source
    }

    /** 通知监听授权开了没有（系统“通知使用权”）。 */
    fun isNotificationListenerEnabled(ctx: Context): Boolean =
        runCatching {
            NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
        }.getOrDefault(false)

    private fun hasPerm(ctx: Context, perm: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

    // ---------- 通知：随到随存 ----------

    /** 监听器收到一条新通知就调：只存，不动内存里的 60 条缓存。 */
    fun recordNotification(
        ctx: Context,
        pkg: String,
        appName: String,
        title: String,
        text: String,
        postTime: Long,
    ) {
        val t = title.trim()
        val x = text.trim()
        if (t.isEmpty() && x.isEmpty()) return
        val preview = if (t.isNotEmpty() && x.isNotEmpty()) "$t：${x.take(200)}" else (t.ifEmpty { x }).take(200)
        val event = SysinfoEvent(
            threadKey = "$SOURCE_NOTIFICATION:$pkg",
            sourceType = SOURCE_NOTIFICATION,
            sourceRef = "$SOURCE_NOTIFICATION:$pkg:$postTime",
            title = appName.ifEmpty { pkg },
            preview = preview,
            body = if (x.isEmpty()) t else if (t.isEmpty()) x else "$t\n$x",
            appName = appName,
            pkg = pkg,
            occurredAt = postTime,
        )
        scope.launch {
            runCatching {
                MemoryDatabase.getDatabase(ctx).sysinfoDao().insert(event)
            }
        }
    }

    // ---------- harvest：短信 / 通话 / 日程 ----------

    data class HarvestReport(
        val sms: Int,
        val calls: Int,
        val calendar: Int,
        val skipped: List<String>,
    )

    /** 采一轮短信/通话/日程进库。同步调用方在后台线程跑（查询工具线程或 App 启动线程）。 */
    fun harvest(ctx: Context): HarvestReport {
        val skipped = ArrayList<String>()
        var sms = 0
        var calls = 0
        var calendar = 0
        if (hasPerm(ctx, Manifest.permission.READ_SMS)) {
            sms = harvestSms(ctx)
        } else {
            skipped.add("短信（没给短信权限，去设置 → 功能自检页申请）")
        }
        if (hasPerm(ctx, Manifest.permission.READ_CALL_LOG)) {
            calls = harvestCalls(ctx)
        } else {
            skipped.add("通话记录（没给通话记录权限，去设置 → 功能自检页申请）")
        }
        if (hasPerm(ctx, Manifest.permission.READ_CALENDAR)) {
            calendar = harvestCalendar(ctx)
        } else {
            skipped.add("日程（没给日历权限，去设置 → 功能自检页申请）")
        }
        if (!isNotificationListenerEnabled(ctx)) {
            skipped.add("通知（没开通知使用权，去设置里“授权读取通知”）")
        }
        val now = System.currentTimeMillis()
        runBlocking {
            val dao = MemoryDatabase.getDatabase(ctx).sysinfoDao()
            dao.pruneOlderThan(now - RETENTION_MS)
        }
        JarvisPrefs.setSysinfoLastHarvest(ctx, now)
        JarvisPrefs.setSysinfoLastHarvestNote(ctx, skipped.joinToString("；"))
        return HarvestReport(sms, calls, calendar, skipped)
    }

    /**
     * 缓存从没采过、或超过 6 小时没同步时采一轮；否则返回 null（缓存还新鲜）。
     * sysinfo_query 调它：先采后查，但查询本身只读缓存（目录原话）。
     */
    fun harvestIfStale(ctx: Context): HarvestReport? {
        val last = JarvisPrefs.getSysinfoLastHarvest(ctx)
        if (last > 0 && System.currentTimeMillis() - last < STALE_MS) return null
        return harvest(ctx)
    }

    /** 缓存最后同步时间（0 = 从没采过），给查询结果头用。 */
    fun lastHarvestAt(ctx: Context): Long = JarvisPrefs.getSysinfoLastHarvest(ctx)

    /** 上次采集时缺了哪路（空 = 全采到了），给查询结果头用。 */
    fun lastHarvestSkipped(ctx: Context): String = JarvisPrefs.getSysinfoLastHarvestNote(ctx)

    // ---------- 短信 ----------

    private fun harvestSms(ctx: Context): Int {
        val since = System.currentTimeMillis() - HARVEST_WINDOW_MS
        val rows = ArrayList<SysinfoEvent>()
        runCatching {
            ctx.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.DATE,
                    Telephony.Sms.BODY,
                    Telephony.Sms.TYPE,
                ),
                "${Telephony.Sms.DATE} >= ?",
                arrayOf(since.toString()),
                "${Telephony.Sms.DATE} DESC",
            )?.use { c ->
                val idI = c.getColumnIndex(Telephony.Sms._ID)
                val thI = c.getColumnIndex(Telephony.Sms.THREAD_ID)
                val adI = c.getColumnIndex(Telephony.Sms.ADDRESS)
                val daI = c.getColumnIndex(Telephony.Sms.DATE)
                val boI = c.getColumnIndex(Telephony.Sms.BODY)
                val tyI = c.getColumnIndex(Telephony.Sms.TYPE)
                val nameCache = HashMap<String, String>()
                while (c.moveToNext()) {
                    if (rows.size >= SMS_CAP) break
                    val id = if (idI >= 0) c.getLong(idI) else 0L
                    val threadId = if (thI >= 0) c.getLong(thI) else 0L
                    val addr = if (adI >= 0) c.getString(adI).orEmpty() else ""
                    val date = if (daI >= 0) c.getLong(daI) else 0L
                    val body = if (boI >= 0) c.getString(boI).orEmpty() else ""
                    val type = if (tyI >= 0) c.getInt(tyI) else Telephony.Sms.MESSAGE_TYPE_INBOX
                    if (body.isEmpty() || date <= 0) continue
                    val sender = lookupContactName(ctx, addr, nameCache) ?: addr.ifEmpty { "未知号码" }
                    val dir = if (type == Telephony.Sms.MESSAGE_TYPE_SENT) "发给 $sender" else sender
                    rows.add(
                        SysinfoEvent(
                            threadKey = "$SOURCE_SMS:$threadId",
                            sourceType = SOURCE_SMS,
                            sourceRef = "$SOURCE_SMS:$id",
                            title = dir,
                            preview = body.take(200),
                            body = body.take(2000),
                            occurredAt = date,
                        )
                    )
                }
            }
        }
        if (rows.isEmpty()) return 0
        return runBlocking {
            MemoryDatabase.getDatabase(ctx).sysinfoDao().insertAll(rows).count { it != -1L }
        }
    }

    /** PhoneLookup 查通讯录名字（按号码缓存，一轮里同一号码只查一次）。 */
    private fun lookupContactName(ctx: Context, number: String, cache: HashMap<String, String>): String? {
        if (number.isEmpty()) return null
        cache[number]?.let { return it }
        val name = runCatching {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(number),
            )
            ctx.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null,
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim().orEmpty().ifEmpty { null } else null
            }
        }.getOrNull()
        if (name != null) cache[number] = name
        return name
    }

    // ---------- 通话记录 ----------

    private fun harvestCalls(ctx: Context): Int {
        val since = System.currentTimeMillis() - HARVEST_WINDOW_MS
        val rows = ArrayList<SysinfoEvent>()
        runCatching {
            ctx.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls._ID,
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.DURATION,
                ),
                "${CallLog.Calls.DATE} >= ?",
                arrayOf(since.toString()),
                "${CallLog.Calls.DATE} DESC",
            )?.use { c ->
                val idI = c.getColumnIndex(CallLog.Calls._ID)
                val nuI = c.getColumnIndex(CallLog.Calls.NUMBER)
                val naI = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val tyI = c.getColumnIndex(CallLog.Calls.TYPE)
                val daI = c.getColumnIndex(CallLog.Calls.DATE)
                val duI = c.getColumnIndex(CallLog.Calls.DURATION)
                while (c.moveToNext()) {
                    if (rows.size >= CALL_CAP) break
                    val id = if (idI >= 0) c.getLong(idI) else 0L
                    val number = if (nuI >= 0) c.getString(nuI).orEmpty() else ""
                    val name = if (naI >= 0) c.getString(naI)?.trim().orEmpty() else ""
                    val type = if (tyI >= 0) c.getInt(tyI) else -1
                    val date = if (daI >= 0) c.getLong(daI) else 0L
                    val dur = if (duI >= 0) c.getLong(duI) else 0L
                    if (date <= 0) continue
                    val label = when (type) {
                        CallLog.Calls.INCOMING_TYPE -> "来电"
                        CallLog.Calls.OUTGOING_TYPE -> "去电"
                        CallLog.Calls.MISSED_TYPE -> "未接来电"
                        CallLog.Calls.REJECTED_TYPE -> "拒接"
                        else -> "通话"
                    }
                    val who = if (name.isNotEmpty()) "$name $number" else number.ifEmpty { "未知号码" }
                    val durText = if (dur <= 0) "未接通" else if (dur < 60) "${dur}秒" else "${dur / 60}分${dur % 60}秒"
                    rows.add(
                        SysinfoEvent(
                            threadKey = "$SOURCE_CALL:$number",
                            sourceType = SOURCE_CALL,
                            sourceRef = "$SOURCE_CALL:$id",
                            title = "$label $who",
                            preview = durText,
                            body = "$label $who（$durText，${fmtTime(date)}）",
                            occurredAt = date,
                        )
                    )
                }
            }
        }
        if (rows.isEmpty()) return 0
        return runBlocking {
            MemoryDatabase.getDatabase(ctx).sysinfoDao().insertAll(rows).count { it != -1L }
        }
    }

    // ---------- 日程 ----------

    private fun harvestCalendar(ctx: Context): Int {
        val now = System.currentTimeMillis()
        val from = now - 86_400_000L
        val to = now + HARVEST_WINDOW_MS
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(from.toString()).appendPath(to.toString()).build()
        val rows = ArrayList<SysinfoEvent>()
        runCatching {
            ctx.contentResolver.query(
                uri,
                arrayOf(
                    CalendarContract.Instances.EVENT_ID,
                    CalendarContract.Instances.TITLE,
                    CalendarContract.Instances.BEGIN,
                    CalendarContract.Instances.END,
                    CalendarContract.Instances.EVENT_LOCATION,
                    CalendarContract.Instances.DESCRIPTION,
                ),
                null, null,
                "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { c ->
                val evI = c.getColumnIndex(CalendarContract.Instances.EVENT_ID)
                val tiI = c.getColumnIndex(CalendarContract.Instances.TITLE)
                val beI = c.getColumnIndex(CalendarContract.Instances.BEGIN)
                val enI = c.getColumnIndex(CalendarContract.Instances.END)
                val loI = c.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
                val deI = c.getColumnIndex(CalendarContract.Instances.DESCRIPTION)
                while (c.moveToNext()) {
                    if (rows.size >= CALENDAR_CAP) break
                    val eventId = if (evI >= 0) c.getLong(evI) else 0L
                    val title = if (tiI >= 0) c.getString(tiI).orEmpty() else ""
                    val begin = if (beI >= 0) c.getLong(beI) else 0L
                    val end = if (enI >= 0) c.getLong(enI) else 0L
                    val location = if (loI >= 0) c.getString(loI).orEmpty() else ""
                    val description = if (deI >= 0) c.getString(deI).orEmpty() else ""
                    if (title.isEmpty() || begin <= 0) continue
                    val whenText = if (end > begin) "${fmtTime(begin)} – ${fmtTime(end)}" else fmtTime(begin)
                    val body = buildString {
                        append(title)
                        append("（$whenText）")
                        if (location.isNotEmpty()) append("，地点：$location")
                        if (description.isNotEmpty()) append("\n$description")
                    }.take(2000)
                    rows.add(
                        SysinfoEvent(
                            threadKey = "$SOURCE_CALENDAR:$eventId",
                            sourceType = SOURCE_CALENDAR,
                            sourceRef = "$SOURCE_CALENDAR:$eventId:$begin",
                            title = title,
                            preview = whenText + if (location.isNotEmpty()) "，$location" else "",
                            body = body,
                            occurredAt = begin,
                        )
                    )
                }
            }
        }
        if (rows.isEmpty()) return 0
        return runBlocking {
            MemoryDatabase.getDatabase(ctx).sysinfoDao().insertAll(rows).count { it != -1L }
        }
    }
}
