package com.jarvis.app.task

import android.content.Context
import com.jarvis.app.command.TravelPlanCommands
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 阶段 3：行程单源——行程计划只存一份，`travel_plans/*.json`。
 *
 * 选型（阶段 3 实施前定）：JSON 为单源，Markdown 不再是存法。
 * 理由：大脑的行程工具（travel_plan_*，目录 1:1，参数形状不能动）本来就
 * 说 JSON——结构化字段、修订号、冲突检测都在；出发日期/时间是可查的字段，
 * 不是要从散文里抠的文字。反过来让工具去解析散文行程不可靠。`trips/*.md`
 * 是旧格式：只读兜底（用户手机上已有的旧行程照常能看、能改），不再写新文件；
 * 改旧行程时拿到合法 days 就转存成 JSON，.md 留作备份。
 *
 * 各字段（与 TravelPlanCommands.createPlan 的 doc 同形）：
 * id / revision / destination / departure / departureTime(HH:mm) / zoneId /
 * cityLegs / days[{date, stops:[{start HH:mm, minutes, title}]}] /
 * preparation / packing / budget / currency / travelers / pace / places /
 * legs / itinerary（散文全文） / other / createdAt / updatedAt。
 * 规划循环不问 preparation/packing/budget——先空着，大脑后续按用户要求
 * 用 travel_plan_update 补；departureTime 没给就空着，不编。
 * departureTime 的来源：done 动作里用户说了就用说的；没说就取
 * days 第一天第一个 stop 的 start（那就是出发）。
 *
 * 待问问题（pending.txt，30 分钟过期）仍是机器状态，不动；但它不再只活
 * 在文件里——promptSection 每轮把它连同最新行程摘要一起注入大脑。
 *
 * id 沿用工具同一套转法（中文目的地会被滤掉，id 只剩首日日期，如 2026-12-10）：
 * 同一天出发的两趟不同行程会撞 id，后一趟视为前一趟的重排（旧版存档）。
 * 这是工具既有的行为，不是阶段 3 新引入的；真撞上时旧版在 archive 里。
 */
object TripStore {

    private const val PLANS_DIR = "travel_plans"

    private fun plansDir(ctx: Context): File = File(ctx.filesDir, PLANS_DIR).apply { mkdirs() }
    private fun planFile(ctx: Context, id: String): File = File(plansDir(ctx), "$id.json")

    private fun readPlanDoc(ctx: Context, id: String): JSONObject? {
        val f = planFile(ctx, id)
        if (!f.exists()) return null
        return runCatching { JSONObject(f.readText()) }.getOrNull()
    }

    private fun archivePlan(ctx: Context, old: JSONObject) {
        val rev = old.optInt("revision", 1)
        runCatching {
            val dir = File(plansDir(ctx), "archive").apply { mkdirs() }
            File(dir, "${old.optString("id")}-r$rev.json").writeText(old.toString())
        }
    }

    /** 有没有 JSON 行程计划。 */
    fun hasPlan(ctx: Context): Boolean = try {
        plansDir(ctx).listFiles()?.any { it.isFile && it.name.endsWith(".json") } == true
    } catch (_: Exception) {
        false
    }

    /** 最新行程计划（按 updatedAt，其次 createdAt），没有返回 null。 */
    fun latestPlanDoc(ctx: Context): JSONObject? = try {
        plansDir(ctx).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.mapNotNull { runCatching { JSONObject(it.readText()) }.getOrNull() }
            ?.maxByOrNull { it.optLong("updatedAt", it.optLong("createdAt", 0)) }
    } catch (_: Exception) {
        null
    }

    /** 一行摘要：目的地、天数、日期范围、出发时间地点、修订号。 */
    fun planSummary(doc: JSONObject): String {
        val days = doc.optJSONArray("days")
        val first = days?.optJSONObject(0)?.optString("date").orEmpty()
        val last = days?.optJSONObject((days?.length() ?: 1) - 1)?.optString("date").orEmpty()
        val range = if (first.isNotEmpty() && last.isNotEmpty()) "，$first 至 $last" else ""
        val dep = doc.optString("departure").ifBlank { "出发地未定" }
        val depTime = doc.optString("departureTime").ifBlank { "出发时间未定" }
        return "「${doc.optString("destination")}」${days?.length() ?: 0} 天$range，$depTime $dep出发，修订号 ${doc.optInt("revision", 1)}"
    }

    /** 人读版全文：标题 + 每天各站 + 散文详细行程（有才有）。 */
    fun renderPlan(doc: JSONObject): String {
        val sb = StringBuilder()
        sb.append("# ${doc.optString("destination")} 行程（${planSummary(doc)}）\n\n")
        val days = doc.optJSONArray("days")
        if (days != null) {
            for (i in 0 until days.length()) {
                val d = days.optJSONObject(i) ?: continue
                sb.append("第 ${i + 1} 天 ${d.optString("date")}：\n")
                val stops = d.optJSONArray("stops")
                if (stops != null) {
                    for (j in 0 until stops.length()) {
                        val s = stops.optJSONObject(j) ?: continue
                        sb.append("- ${s.optString("start")} ${s.optString("title")}（${s.optInt("minutes", 0)} 分钟）\n")
                    }
                }
            }
        }
        val prose = doc.optString("itinerary")
        if (prose.isNotBlank()) sb.append("\n详细行程：\n$prose")
        return sb.toString()
    }

    /** 看行程用的短版：标题 + 每天一行站名（最多 12 天）。 */
    fun planHeadlines(doc: JSONObject): String {
        val lines = mutableListOf(planSummary(doc))
        val days = doc.optJSONArray("days")
        if (days != null) {
            for (i in 0 until minOf(days.length(), 12)) {
                val d = days.optJSONObject(i) ?: continue
                val stops = d.optJSONArray("stops")
                val titles = (0 until (stops?.length() ?: 0))
                    .mapNotNull { stops?.optJSONObject(it)?.optString("title")?.ifBlank { null } }
                lines += "第 ${i + 1} 天 ${d.optString("date")}：${titles.joinToString(" → ")}"
            }
            if (days.length() > 12) lines += "…"
        }
        return lines.joinToString("\n")
    }

    /**
     * 规划循环的 done 动作落盘：写一份 JSON 行程计划（单源）。
     * 成功返回 plan id；失败返回 (null, 原因)，调用方改走 .md 兜底并明说。
     * 已有同 id 计划时视为重排：旧版存档、修订号 +1（createdAt 保留）。
     */
    fun saveLoopPlan(
        ctx: Context, destination: String, departure: String, departureTime: String,
        days: JSONArray?, itinerary: String, places: List<String>, legs: List<String>,
    ): Pair<String?, String?> {
        val dest = destination.trim()
        if (dest.isEmpty()) return null to "没给目的地"
        if (days == null || days.length() == 0) return null to "模型没给按天排的结构化行程（days 为空）"
        TravelPlanCommands.validateDays(days)?.let { return null to it }
        val firstDate = days.optJSONObject(0)?.optString("date").orEmpty()
        val pid = TravelPlanCommands.slugify("$dest-$firstDate")
            ?: return null to "行程 id 转不出来"
        val now = System.currentTimeMillis()
        val existing = readPlanDoc(ctx, pid)
        if (existing != null) archivePlan(ctx, existing)
        val depTime = departureTime.trim().ifBlank {
            days.optJSONObject(0)?.optJSONArray("stops")?.optJSONObject(0)?.optString("start").orEmpty()
        }
        val doc = JSONObject()
            .put("id", pid)
            .put("revision", (existing?.optInt("revision", 0) ?: 0) + 1)
            .put("destination", dest)
            .put("departure", departure.trim().ifBlank { "新乡" })
            .put("departureTime", depTime)
            .put("zoneId", "Asia/Shanghai")
            .put("cityLegs", JSONArray())
            .put("days", days)
            .put("preparation", JSONArray())
            .put("packing", JSONArray())
            .put("budget", "")
            .put("currency", "CNY")
            .put("travelers", 2)
            .put("pace", "")
            .put("places", places.joinToString("、"))
            .put("legs", JSONArray(legs))
            .put("itinerary", itinerary)
            .put("other", "")
            .put("createdAt", existing?.optLong("createdAt", now) ?: now)
            .put("updatedAt", now)
        return try {
            planFile(ctx, pid).writeText(doc.toString())
            pid to null
        } catch (e: Exception) {
            null to "行程计划写文件失败：${e.message}"
        }
    }

    /**
     * 改行程落盘（JSON 路）：days 给了就校验并替换，itinerary 给了就替换，
     * destination 给了就改；旧版存档、修订号 +1。成功返回新修订号，失败返回 (null, 原因)。
     */
    fun updateLoopPlan(
        ctx: Context, doc: JSONObject, days: JSONArray?, itinerary: String, destination: String?,
    ): Pair<Int?, String?> {
        if (days != null) {
            TravelPlanCommands.validateDays(days)?.let { return null to it }
        }
        archivePlan(ctx, doc)
        if (days != null) doc.put("days", days)
        if (itinerary.isNotBlank()) doc.put("itinerary", itinerary)
        if (!destination.isNullOrBlank()) doc.put("destination", destination.trim())
        val rev = doc.optInt("revision", 1) + 1
        doc.put("revision", rev)
        doc.put("updatedAt", System.currentTimeMillis())
        return try {
            planFile(ctx, doc.optString("id")).writeText(doc.toString())
            rev to null
        } catch (e: Exception) {
            null to "行程计划写文件失败：${e.message}"
        }
    }

    /** 阶段 3：大脑注入——最新行程摘要 + 待问问题（有才有）；无行程无待问返回 ""。 */
    fun promptSection(ctx: Context): String {
        val plan = latestPlanDoc(ctx)
        val pending = TripLoop.pendingSummary(ctx)
        if (plan == null && pending == null) return ""
        val sb = StringBuilder("### Current trip (live)\n")
        if (plan != null) {
            sb.append("- Latest plan: ${planSummary(plan)} (id ${plan.optString("id")}, revision ${plan.optInt("revision", 1)}).\n")
        }
        if (pending != null) {
            sb.append("- $pending — the user was asked this; their next trip-related reply is the answer, not a new task.\n")
        }
        return sb.toString().trimEnd()
    }
}
