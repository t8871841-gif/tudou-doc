package com.jarvis.app

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.jarvis.app.command.SysinfoCollector
import com.jarvis.app.command.WebCommands
import com.jarvis.app.memory.MemoryDatabase
import com.jarvis.app.net.LlmRegistry
import com.jarvis.app.proactive.BriefComposer
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
* 第 119 批：定时任务自动化引擎（FoneClaw scheduled_task_* 六个，目录 1:1）。
*
* 触发：AlarmManager.setAlarmClock（跟 ReminderScheduler 同款——精确、
* 熄屏和 Doze 都准点，且不需要 SCHEDULE_EXACT_ALARM 权限）。任务存在
* filesDir/scheduled_tasks/<id>.json，一个文件一个任务；运行历史存在
* 同目录的 runs.json（只留最近 100 条）。开机后 BootReceiver 重新布防。
*
* 无人值守的安全规则（目录原话 + FoneClaw 安全页的硬规则：只有只读操作
* 能自动跑）：定时跑只做三件事——读本地数据（晨报组稿 + 系统信息缓存）、
* 只读的网上查资料（web_search / web_fetch）、模型出摘要。结果发系统
* 通知，点开进对话。不碰屏幕（不点按、不输入、不开应用）、不发消息、
* 不改任何本机状态——执行器根本不走大脑/分发器，所以没有哪一步能绕过
* 审批关：ASK 工具在无人值守时不是“被跳过”，而是根本不在执行路径上。
* 任务本身的创建/修改/删除仍走工具审批（create/update 是 EXTERNAL_EFFECT，
* delete 是 DESTRUCTIVE，默认每次确认）。
*
* 执行类型：NEWS_BRIEF（新闻简报：本地晨报 + 网上查新闻 + 摘要）与
* PROMPT（通用指令：按指令查资料 + 摘要回答）。researchMode 只对
* NEWS_BRIEF 有效：quick_summary 最多一次搜索、不抓网页；standard
* 允许一次搜索 + 最多抓两个网页。PROMPT 一律按 standard 的上限跑
* （目录没给它 researchMode，就没有可清的预设）。
*
* 诚实边界：Android 可能让执行晚几分钟；手机关机时错过的时间点不会补跑，
* 只布防下一个未来时间点；once 的任务跑完（或过期）后不再布防，任务本身
* 留在列表里。run_now 只是排队（目录原话：确认入队，不是跑完），跟
* 定时跑走同一条执行路径；同一任务已有轮次在跑时，新的触发会被合并
* （coalesced），不重跑。
*/
object ScheduledTaskScheduler {

const val DIR_NAME = "scheduled_tasks"
private const val RUNS_FILE = "runs.json"
private const val PREFS = "jarvis_scheduled_tasks"
private const val KEY_SEQ = "seq"
private const val CHANNEL_AUTOMATION = "jarvis_automation"

const val ALARM_BASE = 730000
private const val MANUAL_OFFSET = 100000
private const val MAX_RUNS = 100
private const val STALE_RUN_MS = 5 * 60_000L
private const val LLM_TIMEOUT_MS = 90_000L
private const val RESULT_MAX_CHARS = 4000
private const val HISTORY_SUMMARY_CHARS = 200

const val EXEC_NEWS_BRIEF = "news_brief"
const val EXEC_PROMPT = "prompt"
const val REPEAT_ONCE = "once"
const val REPEAT_DAILY = "daily"
const val REPEAT_WEEKDAYS = "weekdays"
const val REPEAT_WEEKLY = "weekly"
const val MODE_QUICK = "quick_summary"
const val MODE_STANDARD = "standard"

val REPEATS = listOf(REPEAT_ONCE, REPEAT_DAILY, REPEAT_WEEKDAYS, REPEAT_WEEKLY)
val EXEC_TYPES = listOf(EXEC_NEWS_BRIEF, EXEC_PROMPT)
val RESEARCH_MODES = listOf(MODE_QUICK, MODE_STANDARD)

/** 同一任务正在跑的轮次（进程内去重）；跨进程靠任务文件里的 started/finished 时间戳。 */
private val running = Collections.synchronizedSet(HashSet<String>())

data class ScheduledTask(
val id: String,
val title: String,
val prompt: String,
val executionType: String,
val hour: Int,
val minute: Int,
val repeat: String,
val daysOfWeek: List<Int>,
val researchMode: String,
val enabled: Boolean,
val revision: Int,
val alarmCode: Int,
val createdAt: Long,
val updatedAt: Long,
val lastRunAt: Long = 0L,
val lastRunOutcome: String = "",
val nextRunAt: Long = 0L,
val manualPending: Boolean = false,
val lastRunStartedAt: Long = 0L,
val lastRunFinishedAt: Long = 0L,
) {
fun toJson(): JSONObject = JSONObject()
.put("id", id)
.put("title", title)
.put("prompt", prompt)
.put("executionType", executionType)
.put("hour", hour)
.put("minute", minute)
.put("repeat", repeat)
.put("daysOfWeek", JSONArray(daysOfWeek))
.put("researchMode", researchMode)
.put("enabled", enabled)
.put("revision", revision)
.put("alarmCode", alarmCode)
.put("createdAt", createdAt)
.put("updatedAt", updatedAt)
.put("lastRunAt", lastRunAt)
.put("lastRunOutcome", lastRunOutcome)
.put("nextRunAt", nextRunAt)
.put("manualPending", manualPending)
.put("lastRunStartedAt", lastRunStartedAt)
.put("lastRunFinishedAt", lastRunFinishedAt)

companion object {
fun fromJson(o: JSONObject): ScheduledTask? {
val id = o.optString("id").trim()
if (id.isEmpty()) return null
val days = ArrayList<Int>()
val arr = o.optJSONArray("daysOfWeek")
if (arr!= null) for (i in 0 until arr.length()) {
val d = arr.optInt(i, 0)
if (d in 1..7) days.add(d)
}
return ScheduledTask(
id = id,
title = o.optString("title"),
prompt = o.optString("prompt"),
executionType = o.optString("executionType", EXEC_NEWS_BRIEF),
hour = o.optInt("hour", 7),
minute = o.optInt("minute", 0),
repeat = o.optString("repeat", REPEAT_DAILY),
daysOfWeek = days,
researchMode = o.optString("researchMode"),
enabled = o.optBoolean("enabled", true),
revision = o.optInt("revision", 1),
alarmCode = o.optInt("alarmCode", 0),
createdAt = o.optLong("createdAt", 0L),
updatedAt = o.optLong("updatedAt", 0L),
lastRunAt = o.optLong("lastRunAt", 0L),
lastRunOutcome = o.optString("lastRunOutcome"),
nextRunAt = o.optLong("nextRunAt", 0L),
manualPending = o.optBoolean("manualPending", false),
lastRunStartedAt = o.optLong("lastRunStartedAt", 0L),
lastRunFinishedAt = o.optLong("lastRunFinishedAt", 0L),
)
}
}
}

data class RunRecord(
val taskId: String,
val trigger: String,
val startedAt: Long,
val finishedAt: Long,
val outcome: String,
val summary: String,
)

// ---------- 存储 ----------

private fun tasksDir(ctx: Context): File = File(ctx.filesDir, DIR_NAME).apply { mkdirs()}
private fun taskFile(ctx: Context, id: String): File = File(tasksDir(ctx), "$id.json")
private fun runsFile(ctx: Context): File = File(tasksDir(ctx), RUNS_FILE)

fun listTasks(ctx: Context): List<ScheduledTask> {
val dir = tasksDir(ctx)
val files = dir.listFiles()?.filter { it.name.endsWith(".json") && it.name!= RUNS_FILE}
?: return emptyList()
return files.mapNotNull {
runCatching { ScheduledTask.fromJson(JSONObject(it.readText()))}.getOrNull()
}.sortedBy { it.nextRunAt.takeIf { n -> n > 0}?: Long.MAX_VALUE}
}

fun loadTask(ctx: Context, id: String): ScheduledTask? {
val f = taskFile(ctx, id.trim())
if (!f.exists()) return null
return runCatching { ScheduledTask.fromJson(JSONObject(f.readText()))}.getOrNull()
}

fun saveTask(ctx: Context, task: ScheduledTask) {
taskFile(ctx, task.id).writeText(task.toJson().toString())
}

fun deleteTaskFile(ctx: Context, id: String) {
runCatching { taskFile(ctx, id).delete()}
}

fun nextSeq(ctx: Context): Int {
val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
val next = p.getInt(KEY_SEQ, 0) + 1
p.edit().putInt(KEY_SEQ, next).apply()
return next
}

fun slugify(name: String): String? {
val s = name.trim().lowercase(Locale.US)
.replace(Regex("[\\s_]+"), "-")
.replace(Regex("[^a-z0-9-]"), "")
.replace(Regex("-+"), "-")
.trim('-')
return s.takeIf { it.isNotEmpty()}
}

// ---------- 下次触发时间 ----------

/** 从 fromMs 往后算下一次到点；weekly 没给星期几返回 null。once 的
 * “下一次”只在创建时算：错过的时间点由 restoreAll 另外处理（不补跑）。 */
fun nextOccurrence(task: ScheduledTask, fromMs: Long): Long? {
val cal = Calendar.getInstance().apply {
timeInMillis = fromMs
set(Calendar.HOUR_OF_DAY, task.hour)
set(Calendar.MINUTE, task.minute)
set(Calendar.SECOND, 0)
set(Calendar.MILLISECOND, 0)
}
when (task.repeat) {
REPEAT_ONCE, REPEAT_DAILY -> {
// once = 创建后下一次到点（今天已过就明天）；daily 同款。
if (cal.timeInMillis <= fromMs) cal.add(Calendar.DAY_OF_YEAR, 1)
return cal.timeInMillis
}
REPEAT_WEEKDAYS -> {
var guard = 0
while (guard++ < 8) {
val dow = cal.get(Calendar.DAY_OF_WEEK)
if (cal.timeInMillis > fromMs && dow in Calendar.MONDAY..Calendar.FRIDAY) {
return cal.timeInMillis
}
cal.add(Calendar.DAY_OF_YEAR, 1)
}
return null
}
REPEAT_WEEKLY -> {
val days = task.daysOfWeek.ifEmpty { return null}
var guard = 0
while (guard++ < 8) {
if (cal.timeInMillis > fromMs && cal.get(Calendar.DAY_OF_WEEK) in days) {
return cal.timeInMillis
}
cal.add(Calendar.DAY_OF_YEAR, 1)
}
return null
}
else -> return null
}
}

fun fmtTime(ms: Long): String =
SimpleDateFormat("M月d日 HH:mm", Locale.US).format(Date(ms))

fun repeatLabel(repeat: String, daysOfWeek: List<Int>): String = when (repeat) {
REPEAT_ONCE -> "一次"
REPEAT_DAILY -> "每天"
REPEAT_WEEKDAYS -> "工作日"
REPEAT_WEEKLY -> {
val names = mapOf(1 to "日", 2 to "一", 3 to "二", 4 to "三", 5 to "四", 6 to "五", 7 to "六")
"每周" + if (daysOfWeek.isEmpty()) "" else daysOfWeek.sorted()
.joinToString("、") { names[it]?: "$it"}
}
else -> repeat
}

fun execLabel(executionType: String): String = when (executionType) {
EXEC_NEWS_BRIEF -> "新闻简报"
EXEC_PROMPT -> "通用指令"
else -> executionType
}

fun effectiveResearchMode(task: ScheduledTask): String =
if (task.executionType == EXEC_NEWS_BRIEF && task.researchMode.isNotEmpty()) {
task.researchMode
} else {
MODE_STANDARD
}

// ---------- 布防 / 取消 / 恢复 ----------

private fun alarmIntent(ctx: Context, task: ScheduledTask, manual: Boolean): Intent =
Intent(ctx, ScheduledTaskReceiver::class.java)
.putExtra("taskId", task.id)
.putExtra("manual", manual)

private fun alarmOperation(ctx: Context, task: ScheduledTask, manual: Boolean): PendingIntent {
val code = if (manual) task.alarmCode + MANUAL_OFFSET else task.alarmCode
return PendingIntent.getBroadcast(
ctx, code, alarmIntent(ctx, task, manual),
PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
)
}

/** 给一个任务布防到 nextRunAt；once 过期或时间已过就不布防。成功返回布防到的时间。 */
fun schedule(ctx: Context, task: ScheduledTask): Long? {
if (!task.enabled) return null
val next = task.nextRunAt.takeIf { it > System.currentTimeMillis()}
?: nextOccurrence(task, System.currentTimeMillis())
?: return null
return try {
val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
val show = PendingIntent.getActivity(
ctx, task.alarmCode,
ReminderScheduler.launchIntent(ctx, "reminder", "定时任务「${task.title}」"),
PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
)
am.setAlarmClock(AlarmManager.AlarmClockInfo(next, show), alarmOperation(ctx, task, false))
saveTask(ctx, task.copy(nextRunAt = next))
next
} catch (_: Exception) {
null
}
}

fun cancel(ctx: Context, task: ScheduledTask) {
try {
val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
am.cancel(alarmOperation(ctx, task, false))
am.cancel(alarmOperation(ctx, task, true))
} catch (_: Exception) {
}
}

/** 开机后重新布防：错过的时间点不补跑，只布防下一个未来时间点。
 * once 的任务错过了就不再布防（nextRunAt 清零，任务本身留在列表里）。 */
fun restoreAll(ctx: Context) {
for (task in listTasks(ctx)) {
if (!task.enabled) continue
if (task.nextRunAt > System.currentTimeMillis()) {
schedule(ctx, task)
continue
}
if (task.repeat == REPEAT_ONCE) {
if (task.nextRunAt != 0L) saveTask(ctx, task.copy(nextRunAt = 0L))
continue
}
val next = nextOccurrence(task, System.currentTimeMillis())
if (next == null) {
if (task.nextRunAt != 0L) saveTask(ctx, task.copy(nextRunAt = 0L))
continue
}
schedule(ctx, task.copy(nextRunAt = next))
}
}

// ---------- 手动跑（排队） ----------

/**
* run_now：只排队，不等跑完。给任务挂一个 2 秒后的即时闹钟，走跟定时跑
* 同一条接收 + 执行路径。已在跑/在排队时合并，不再排第二轮。
*/
fun requestManualRun(ctx: Context, task: ScheduledTask): String {
if (!task.enabled) return "任务「${task.title}」已停用，先启用再手动跑（scheduled_task_set_enabled）"
if (task.id in running) return "「${task.title}」已经有一轮在跑，这次手动请求合并了，不再重跑"
val now = System.currentTimeMillis()
if (task.lastRunStartedAt > task.lastRunFinishedAt &&
now - task.lastRunStartedAt < STALE_RUN_MS
) {
return "「${task.title}」上一轮还没跑完（可能正在跑），这次手动请求合并了"
}
if (task.manualPending) return "「${task.title}」已经在排队了，等它跑完会发通知"
saveTask(ctx, task.copy(manualPending = true))
return try {
val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
val atMs = now + 2000L
val show = PendingIntent.getActivity(
ctx, task.alarmCode,
ReminderScheduler.launchIntent(ctx, "reminder", "定时任务「${task.title}」"),
PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
)
am.setAlarmClock(AlarmManager.AlarmClockInfo(atMs, show), alarmOperation(ctx, task, true))
"已排队：手动跑「${task.title}」约 2 秒后开始，跑完会发通知（这句只确认入队，不是跑完了）"
} catch (e: Exception) {
saveTask(ctx, task.copy(manualPending = false))
"手动跑排队失败：${e.message?: e.javaClass.simpleName}"
}
}

// ---------- 运行历史 ----------

fun listRuns(ctx: Context, taskId: String? = null, limit: Int = 20): List<RunRecord> {
val f = runsFile(ctx)
if (!f.exists()) return emptyList()
val arr = runCatching { JSONArray(f.readText())}.getOrNull()?: return emptyList()
val out = ArrayList<RunRecord>()
for (i in arr.length() - 1 downTo 0) {
val o = arr.optJSONObject(i)?: continue
if (taskId!= null && o.optString("taskId")!= taskId) continue
out.add(
RunRecord(
taskId = o.optString("taskId"),
trigger = o.optString("trigger"),
startedAt = o.optLong("startedAt", 0L),
finishedAt = o.optLong("finishedAt", 0L),
outcome = o.optString("outcome"),
summary = o.optString("summary"),
),
)
if (out.size >= limit) break
}
return out
}

private fun appendRun(ctx: Context, record: RunRecord) {
runCatching {
val f = runsFile(ctx)
val arr = if (f.exists()) {
runCatching { JSONArray(f.readText())}.getOrNull()?: JSONArray()
} else {
JSONArray()
}
arr.put(
JSONObject()
.put("taskId", record.taskId)
.put("trigger", record.trigger)
.put("startedAt", record.startedAt)
.put("finishedAt", record.finishedAt)
.put("outcome", record.outcome)
.put("summary", record.summary),
)
while (arr.length() > MAX_RUNS) arr.remove(0)
f.writeText(arr.toString())
}
}

// ---------- 执行 ----------

/** 闹钟到了：接收器线程调这里。手动跑先清排队标记；定时跑完再布防下一轮。 */
fun onAlarm(ctx: Context, taskId: String, manual: Boolean) {
val appCtx = ctx.applicationContext
val task = loadTask(appCtx, taskId)?: return
if (manual) saveTask(appCtx, task.copy(manualPending = false))
if (!task.enabled) {
appendRun(
appCtx,
RunRecord(task.id, if (manual) "manual" else "scheduled", System.currentTimeMillis(), System.currentTimeMillis(), "skipped", "任务已停用，没跑"),
)
return
}
executeTask(appCtx, task, if (manual) "manual" else "scheduled")
if (!manual) {
// 定时跑完布防下一轮；once 跑完不再布防。
val fresh = loadTask(appCtx, task.id)?: return
if (fresh.repeat == REPEAT_ONCE) {
saveTask(appCtx, fresh.copy(nextRunAt = 0L))
} else {
val next = nextOccurrence(fresh, System.currentTimeMillis())
if (next!= null) schedule(appCtx, fresh.copy(nextRunAt = next))
else saveTask(appCtx, fresh.copy(nextRunAt = 0L))
}
}
}

/** 同一任务已有轮次在跑/在排队时返回非空的合并说明，否则返回 null（可以跑）。 */
private fun coalesceCheck(task: ScheduledTask): String? {
if (task.id in running) return "已有轮次在跑，合并"
val now = System.currentTimeMillis()
if (task.lastRunStartedAt > task.lastRunFinishedAt &&
now - task.lastRunStartedAt < STALE_RUN_MS
) {
return "上一轮还没跑完（可能正在跑或被系统中断），合并"
}
return null
}

fun executeTask(ctx: Context, task: ScheduledTask, trigger: String): String {
val started = System.currentTimeMillis()
coalesceCheck(task)?.let { why ->
appendRun(ctx, RunRecord(task.id, trigger, started, started, "coalesced", why))
return why
}
running.add(task.id)
saveTask(ctx, (loadTask(ctx, task.id) ?: task).copy(lastRunStartedAt = started))
val result: String
try {
result = runUnattended(ctx, task)
val finished = System.currentTimeMillis()
saveTask(
ctx,
(loadTask(ctx, task.id)?: task).copy(
lastRunAt = finished,
lastRunOutcome = "ok",
lastRunFinishedAt = finished,
),
)
appendRun(ctx, RunRecord(task.id, trigger, started, finished, "ok", result.take(HISTORY_SUMMARY_CHARS)))
deliverResult(ctx, task, result)
} catch (t: Throwable) {
val finished = System.currentTimeMillis()
val msg = "跑的时候出错了：${t.message?: t.javaClass.simpleName}（本地数据与搜索结果可能不全）"
saveTask(
ctx,
(loadTask(ctx, task.id)?: task).copy(
lastRunAt = finished,
lastRunOutcome = "failed",
lastRunFinishedAt = finished,
),
)
appendRun(ctx, RunRecord(task.id, trigger, started, finished, "failed", msg.take(HISTORY_SUMMARY_CHARS)))
deliverResult(ctx, task, msg)
return msg
} finally {
running.remove(task.id)
}
return result
}

/**
* 无人值守执行本体：只读本地数据 + 只读网上查资料 + 模型摘要。
* 不走大脑/分发器，不碰屏幕，不发消息，不改本机状态。
*/
private fun runUnattended(ctx: Context, task: ScheduledTask): String {
val mode = effectiveResearchMode(task)
val topic = task.prompt.trim().ifEmpty { "今日新闻"}
val local = StringBuilder()
if (task.executionType == EXEC_NEWS_BRIEF) {
// 本地晨报（天气 + 今日日程 + 排队的提醒）+ 近 24 小时系统信息。
val brief = runBlocking { BriefComposer.compose(ctx)}
local.append(brief).append("\n")
val since = System.currentTimeMillis() - 86_400_000L
val events = runBlocking {
MemoryDatabase.getDatabase(ctx).sysinfoDao()
.listFiltered(SysinfoCollector.ALL_SOURCES, since, 0L, "", 20)
}
if (events.isNotEmpty()) {
local.append("过去 24 小时系统信息：\n")
val fmt = SimpleDateFormat("HH:mm", Locale.US)
for (e in events.take(15)) {
local.append(fmt.format(Date(e.occurredAt))).append(" ")
.append(e.title).append("：").append(e.preview.take(60)).append("\n")
}
}
}
// 只读网上查资料：quick_summary 最多一次搜索、不抓网页；
// standard 一次搜索 + 最多抓两个网页。
val research = StringBuilder()
val results = WebCommands.searchStructured(topic)
if (results.isNotEmpty()) {
research.append("网上搜索「$topic」：\n")
for ((i, r) in results.take(8).withIndex()) {
research.append("${i + 1}. ${r.title}\n ${r.url}")
if (r.snippet.isNotEmpty()) research.append("\n ${r.snippet.take(160)}")
research.append("\n")
}
if (mode == MODE_STANDARD) {
var fetched = 0
for (r in results) {
if (fetched >= 2) break
val page = WebCommands.fetchPage(r.url, 6000)
if (page.startsWith("抓网页失败") || page.startsWith("web_fetch")) continue
research.append("\n网页正文（${r.title}）：\n").append(page.take(3000)).append("\n")
fetched++
}
}
} else {
research.append("网上没搜到「$topic」（可能是网络问题）。\n")
}
val material = (local.toString().trim() + "\n\n" + research.toString().trim()).trim()
val summary = summarizeWithModel(ctx, task, material)
val body = summary?: (material.take(RESULT_MAX_CHARS) +
"\n（模型摘要失败，上面是原始材料，没丢）")
return body.take(RESULT_MAX_CHARS)
}

/** 模型出摘要（跟 112 批语音纪要同款：askOnce + 闩锁等一次结果，90 秒）。失败返回 null，调用方用原始材料兜底。 */
private fun summarizeWithModel(ctx: Context, task: ScheduledTask, material: String): String? {
if (material.isBlank()) return null
val system = if (task.executionType == EXEC_NEWS_BRIEF) {
"你是 Jarvis 的定时任务执行器。把下面的本地简报与网上搜索结果整理成一条中文简报，不超过 800 字：只写材料里的事实，查不到的就明说，不要编；时间、数字照材料写。"
} else {
"你是 Jarvis 的定时任务执行器。按下面的用户指令与搜索结果回答（中文，不超过 800 字）：只写查到的事实，查不到的就明说，不要编；不要提你是怎么跑的。"
}
val latch = CountDownLatch(1)
val result = AtomicReference<String?>(null)
try {
LlmRegistry.chatClient().askOnce(
ctx, system, material, null,
isAlive = null,
onResult = { result.set(it); latch.countDown()},
onError = { latch.countDown()},
)
} catch (_: Throwable) {
return null
}
latch.await(LLM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
return result.get()?.trim()?.takeIf { it.isNotEmpty()}
}

// ---------- 结果投递 ----------

private fun ensureChannel(ctx: Context) {
if (Build.VERSION.SDK_INT >= 26) {
val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
if (nm.getNotificationChannel(CHANNEL_AUTOMATION) == null) {
nm.createNotificationChannel(
NotificationChannel(CHANNEL_AUTOMATION, "Jarvis 定时任务", NotificationManager.IMPORTANCE_HIGH),
)
}
}
}

/** 结果发系统通知：点开进对话（走晨报/提醒同款入口，正文进对话并朗读）。 */
private fun deliverResult(ctx: Context, task: ScheduledTask, result: String) {
val text = "【定时任务 ${task.title}】\n$result"
runCatching {
ensureChannel(ctx)
val pi = PendingIntent.getActivity(
ctx, task.alarmCode,
ReminderScheduler.launchIntent(ctx, "reminder", text),
PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
)
val nb = ReminderScheduler.builder(ctx)
.setSmallIcon(android.R.drawable.ic_popup_reminder)
.setContentTitle("⏰ ${task.title}")
.setContentText(result.take(100))
.setContentIntent(pi).setAutoCancel(true)
.setStyle(android.app.Notification.BigTextStyle().bigText(text))
if (Build.VERSION.SDK_INT >= 26) nb.setChannelId(CHANNEL_AUTOMATION)
(ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
.notify(task.alarmCode, nb.build())
}
}
}

/** 定时任务的闹钟接收器：goAsync 拿延长窗口，后台线程跑执行器。 */
class ScheduledTaskReceiver: BroadcastReceiver() {
override fun onReceive(ctx: Context, intent: Intent) {
val taskId = intent.getStringExtra("taskId")?: return
val manual = intent.getBooleanExtra("manual", false)
val pending = goAsync()
val appCtx = ctx.applicationContext
Thread {
try {
ScheduledTaskScheduler.onAlarm(appCtx, taskId, manual)
} finally {
pending.finish()
}
}.start()
}
}
