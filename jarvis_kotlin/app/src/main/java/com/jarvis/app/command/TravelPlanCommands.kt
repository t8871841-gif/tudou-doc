package com.jarvis.app.command

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 第 118 批：FoneClaw 行程计划工具的执行器（travel_plan_* 四个，目录 1:1）。
 *
 * 存法（跟第 116 批的工作流同款）：filesDir/travel_plans/<id>.json，一个
 * 文件一个计划；改行程（days 变了）或加天时，旧版先存进 archive/<旧修订号>.json。
 * Jarvis 现成的 TripLoop 是跑行程的循环，不是存行程的地方，所以不接它。
 *
 * 计划是数据，不是预订：这里只存行程，不建日历、不建待办、不订票、不订房
 * （目录原话）。行程内容（每天去哪、几点、待多久）是大脑按用户给的事实
 * 编的，工具只校验形状，不编行程：days 非空、每天有 date + 非空 stops、
 * 每个 stop 有 start（HH:mm）+ minutes（1–1440）+ title；日期格式
 * yyyy-MM-dd。缺了必填的行程事实（目的地、出发地、出发时间）工具直接
 * 拒绝，不编默认值。
 *
 * 修订号（revision）：每次 update / append_days 成功 +1；update 与
 * append_days 必须传当前修订号，对不上就报冲突、让大脑重读再合（目录原话），
 * 绝不覆盖别人的编辑。create 时同 id 内容完全一样返回已有计划，内容不
 * 一样拒绝（目录原话）。
 */
object TravelPlanCommands {

    private fun plansDir(ctx: Context): File = File(ctx.filesDir, "travel_plans").apply { mkdirs() }
    private fun planFile(ctx: Context, id: String): File = File(plansDir(ctx), "$id.json")
    private fun archiveDir(ctx: Context): File = File(plansDir(ctx), "archive").apply { mkdirs() }

    private fun validId(id: String): Boolean =
        id.matches(Regex("^[a-z0-9][a-z0-9-]*$"))

    /** 名字/目的地转 id：小写、空白变连字符、去掉非法字符；转出来是空的返回 null。阶段 3：TripStore 共用同一套转法。 */
    fun slugify(name: String): String? {
        val s = name.trim().lowercase(Locale.US)
            .replace(Regex("[\\s_]+"), "-")
            .replace(Regex("[^a-z0-9-]"), "")
            .replace(Regex("-+"), "-")
            .trim('-')
        return s.takeIf { it.isNotEmpty() }
    }

    private fun parseDate(raw: String): Long? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        return runCatching {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            sdf.isLenient = false
            sdf.parse(t)?.time
        }.getOrNull()
    }

    private fun parseTime(raw: String): Boolean {
        val t = raw.trim()
        if (!t.matches(Regex("^([01]\\d|2[0-3]):[0-5]\\d$"))) return false
        return true
    }

    /** 校验 days 数组形状：[{date, stops: [{start, minutes, title, kind?, note?}]}]。错了返回原因。阶段 3：TripStore 共用同一套校验。 */
    fun validateDays(days: JSONArray): String? {
        if (days.length() == 0) return "days 是空的：每天都要有 date 和非空的 stops"
        var prevDate: Long? = null
        for (i in 0 until days.length()) {
            val d = days.optJSONObject(i) ?: return "第 ${i + 1} 天不是对象，每天的格式是 {date, stops}"
            val date = parseDate(d.optString("date"))
                ?: return "第 ${i + 1} 天的 date 看不懂：写 yyyy-MM-dd，如 2026-12-20"
            if (prevDate != null && date <= prevDate) {
                return "第 ${i + 1} 天的 date 不在前一天之后：行程的日期要按顺序排"
            }
            prevDate = date
            val stops = d.optJSONArray("stops")
                ?: return "第 ${i + 1} 天（${d.optString("date")}）没有 stops：每天至少要一个行程点"
            if (stops.length() == 0) return "第 ${i + 1} 天（${d.optString("date")}）的 stops 是空的"
            for (j in 0 until stops.length()) {
                val s = stops.optJSONObject(j)
                    ?: return "第 ${i + 1} 天第 ${j + 1} 个行程点不是对象"
                if (!parseTime(s.optString("start"))) {
                    return "第 ${i + 1} 天第 ${j + 1} 个行程点的 start 看不懂：写 HH:mm，如 09:30"
                }
                val minutes = s.optInt("minutes", 0)
                if (minutes < 1 || minutes > 1440) {
                    return "第 ${i + 1} 天第 ${j + 1} 个行程点的 minutes 只要 1–1440（分钟），你给的是 $minutes"
                }
                if (s.optString("title").trim().isEmpty()) {
                    return "第 ${i + 1} 天第 ${j + 1} 个行程点没有 title"
                }
            }
        }
        return null
    }

    private fun parseJsonArray(raw: String, what: String): Pair<JSONArray?, String?> {
        val t = raw.trim()
        if (t.isEmpty()) return null to null
        return try {
            JSONArray(t) to null
        } catch (_: Exception) {
            null to "$what 解析失败：要 JSON 数组字符串"
        }
    }

    private fun parseJsonObject(raw: String, what: String): Pair<JSONObject?, String?> {
        val t = raw.trim()
        if (t.isEmpty()) return null to null
        return try {
            JSONObject(t) to null
        } catch (_: Exception) {
            null to "$what 解析失败：要 JSON 对象字符串"
        }
    }

    private fun readPlanDoc(ctx: Context, id: String): JSONObject? {
        val f = planFile(ctx, id)
        if (!f.exists()) return null
        return runCatching { JSONObject(f.readText()) }.getOrNull()
    }

    private fun writePlan(ctx: Context, doc: JSONObject) {
        planFile(ctx, doc.getString("id")).writeText(doc.toString())
    }

    /** 改行程前把旧版存一份（archive/<旧修订号>.json）。 */
    private fun archivePlan(ctx: Context, old: JSONObject) {
        val rev = old.optInt("revision", 1)
        runCatching {
            File(archiveDir(ctx), "${old.optString("id")}-r$rev.json").writeText(old.toString())
        }
    }

    private fun summary(doc: JSONObject): String {
        val days = doc.optJSONArray("days")
        val first = days?.optJSONObject(0)?.optString("date").orEmpty()
        val last = days?.optJSONObject((days?.length() ?: 1) - 1)?.optString("date").orEmpty()
        val range = if (first.isNotEmpty() && last.isNotEmpty()) "，$first 至 $last" else ""
        return "「${doc.optString("destination")}」${days?.length() ?: 0} 天$range，修订号 ${doc.optInt("revision", 1)}"
    }

    // ---------- travel_plan_create ----------

    /** 存一个完整的新行程计划。必填：目的地、出发地、出发时间、days、preparation、packing。 */
    fun createPlan(
        ctx: Context,
        id: String,
        destination: String,
        departure: String,
        departureTime: String,
        cityLegs: String,
        days: String,
        preparation: String,
        packing: String,
        budget: String,
        currency: String,
        travelers: Int,
        pace: String,
        places: String,
        zoneId: String,
        other: String,
    ): String {
        val dest = destination.trim()
        if (dest.isEmpty()) return "travel_plan_create 需要 destination（目的地或按顺序的城市路线）"
        val dep = departure.trim()
        if (dep.isEmpty()) return "travel_plan_create 需要 departure（出发地）"
        val depTime = departureTime.trim()
        if (!parseTime(depTime)) return "travel_plan_create 需要 departureTime（出发时间，HH:mm，如 08:30），不要编一个默认时间"
        val (legs, legsErr) = parseJsonArray(cityLegs, "cityLegs")
        if (legsErr != null) return legsErr
        val (daysArr, daysErr) = parseJsonArray(days, "days")
        if (daysErr != null) return daysErr
        if (daysArr == null) return "travel_plan_create 需要 days（每天的行程，JSON 数组，每天都要有 date 和非空的 stops）"
        validateDays(daysArr)?.let { return it }
        val (prep, prepErr) = parseJsonArray(preparation, "preparation")
        if (prepErr != null) return prepErr
        if (prep == null || prep.length() == 0) return "travel_plan_create 需要 preparation（行前准备清单，不能是空的）"
        val packingObj = if (packing.trim().isEmpty()) null
            else (parseJsonObject(packing, "packing").first ?: parseJsonArray(packing, "packing").first)
        if (packing.trim().isEmpty()) return "travel_plan_create 需要 packing（分类打包清单，不能是空的）"
        if (packingObj == null) return "packing 解析失败：要 JSON 对象或数组字符串"
        val pid = id.trim().takeIf { it.isNotEmpty() } ?: slugify("$dest-${daysArr.optJSONObject(0)?.optString("date").orEmpty()}")
            ?: return "travel_plan_create 的 id 转不出来：给一个明确的 id（如 beijing-2026-12-20）"
        if (!validId(pid)) return "travel_plan_create 的 id 只要小写字母、数字、连字符，你给的是「$pid」"
        val existing = readPlanDoc(ctx, pid)
        val now = System.currentTimeMillis()
        if (existing != null) {
            val same = existing.optString("destination") == dest &&
                existing.optString("departure") == dep &&
                existing.optString("departureTime") == depTime &&
                existing.optString("zoneId") == zoneId.trim() &&
                existing.optJSONArray("cityLegs").toString() == (legs ?: JSONArray()).toString() &&
                existing.optJSONArray("days").toString() == daysArr.toString() &&
                existing.optJSONArray("preparation").toString() == prep.toString() &&
                existing.opt("packing").toString() == packingObj.toString() &&
                existing.optString("budget") == budget.trim() &&
                existing.optString("currency") == currency.trim() &&
                existing.optInt("travelers", 0) == travelers &&
                existing.optString("pace") == pace.trim() &&
                existing.optString("places") == places.trim() &&
                existing.optString("other") == other.trim()
            if (same) return "这个行程已经存过了（id 是 $pid）：${summary(existing)}"
            return "id「$pid」已经有一个内容不一样的行程，换个 id 再存（重试同样的内容会返回已有的那个）"
        }
        val doc = JSONObject()
            .put("id", pid)
            .put("revision", 1)
            .put("destination", dest)
            .put("departure", dep)
            .put("departureTime", depTime)
            .put("zoneId", zoneId.trim())
            .put("cityLegs", legs ?: JSONArray())
            .put("days", daysArr)
            .put("preparation", prep)
            .put("packing", packingObj)
            .put("budget", budget.trim())
            .put("currency", currency.trim())
            .put("travelers", travelers)
            .put("pace", pace.trim())
            .put("places", places.trim())
            .put("other", other.trim())
            .put("createdAt", now)
            .put("updatedAt", now)
        runCatching { writePlan(ctx, doc) }
            .onFailure { return "行程没存下来：${it.message ?: it.javaClass.simpleName}" }
        return "行程计划已保存（id 是 $pid）：${summary(doc)}。只存了行程，没建日历、没订票、没订房。"
    }

    // ---------- travel_plan_read ----------

    /** 读一个已存的行程计划全文（改之前先读，拿当前修订号）。 */
    fun readPlan(ctx: Context, id: String): String {
        val pid = id.trim()
        if (pid.isEmpty()) return "travel_plan_read 需要 id（行程计划的 id）"
        val doc = readPlanDoc(ctx, pid) ?: return "没有 id 是「$pid」的行程计划"
        return doc.toString()
    }

    // ---------- travel_plan_update ----------

    /**
     * 改一个已存的行程计划：只传改了的字段，不传的不动；days 变了才存档旧版。
     * revision 必须跟当前的一致，对不上就报冲突、不覆盖。
     */
    fun updatePlan(
        ctx: Context,
        id: String,
        revision: Int,
        mode: String,
        destination: String,
        departure: String,
        departureTime: String,
        cityLegs: String,
        days: String,
        preparation: String,
        packing: String,
        budget: String,
        currency: String,
        travelers: Int,
        pace: String,
        places: String,
        zoneId: String,
        other: String,
    ): String {
        val pid = id.trim()
        if (pid.isEmpty()) return "travel_plan_update 需要 id"
        val old = readPlanDoc(ctx, pid) ?: return "没有 id 是「$pid」的行程计划（travel_plan_read 先读一下）"
        val curRev = old.optInt("revision", 1)
        if (revision != curRev) {
            return "修订号对不上：你传的是 $revision，现在是 $curRev——先 travel_plan_read 重读，再合进去改，不要直接覆盖"
        }
        val m = mode.trim().uppercase(Locale.US).ifEmpty { "EDIT" }
        if (m != "EDIT" && m != "REPLAN") return "travel_plan_update 的 mode 只要 EDIT（局部改）或 REPLAN（整趟重排），你给的是「$mode」"
        val depTime = departureTime.trim()
        if (depTime.isNotEmpty() && !parseTime(depTime)) return "departureTime 看不懂：写 HH:mm，如 08:30"
        val (legs, legsErr) = parseJsonArray(cityLegs, "cityLegs")
        if (legsErr != null) return legsErr
        val (daysArr, daysErr) = parseJsonArray(days, "days")
        if (daysErr != null) return daysErr
        if (daysArr != null) validateDays(daysArr)?.let { return it }
        val (prep, prepErr) = parseJsonArray(preparation, "preparation")
        if (prepErr != null) return prepErr
        val packingObj = if (packing.trim().isEmpty()) null
            else (parseJsonObject(packing, "packing").first ?: parseJsonArray(packing, "packing").first)
        if (packing.trim().isNotEmpty() && packingObj == null) return "packing 解析失败：要 JSON 对象或数组字符串"
        val daysChanged = daysArr != null && daysArr.toString() != old.optJSONArray("days").toString()
        if (daysChanged) archivePlan(ctx, old)
        if (destination.trim().isNotEmpty()) old.put("destination", destination.trim())
        if (departure.trim().isNotEmpty()) old.put("departure", departure.trim())
        if (depTime.isNotEmpty()) old.put("departureTime", depTime)
        if (zoneId.trim().isNotEmpty()) old.put("zoneId", zoneId.trim())
        if (legs != null) old.put("cityLegs", legs)
        if (daysArr != null) old.put("days", daysArr)
        if (prep != null) old.put("preparation", prep)
        if (packingObj != null) old.put("packing", packingObj)
        if (budget.trim().isNotEmpty()) old.put("budget", budget.trim())
        if (currency.trim().isNotEmpty()) old.put("currency", currency.trim())
        if (travelers > 0) old.put("travelers", travelers)
        if (pace.trim().isNotEmpty()) old.put("pace", pace.trim())
        if (places.trim().isNotEmpty()) old.put("places", places.trim())
        if (other.trim().isNotEmpty()) old.put("other", other.trim())
        old.put("revision", curRev + 1)
        old.put("updatedAt", System.currentTimeMillis())
        runCatching { writePlan(ctx, old) }
            .onFailure { return "行程没改成：${it.message ?: it.javaClass.simpleName}" }
        return "行程计划已更新：${summary(old)}${if (daysChanged) "（旧版已存档）" else ""}。只改了行程，没建日历、没订票。"
    }

    // ---------- travel_plan_append_days ----------

    /**
     * 在已存行程最后一天后面续上新天数：新天数必须从最后一天的下一天开始、
     * 天与天连续；旧版存档，修订号 +1。
     */
    fun appendDays(ctx: Context, id: String, revision: Int, newDays: String): String {
        val pid = id.trim()
        if (pid.isEmpty()) return "travel_plan_append_days 需要 id"
        val old = readPlanDoc(ctx, pid) ?: return "没有 id 是「$pid」的行程计划（travel_plan_read 先读一下）"
        val curRev = old.optInt("revision", 1)
        if (revision != curRev) {
            return "修订号对不上：你传的是 $revision，现在是 $curRev——先 travel_plan_read 重读，再合进去改，不要直接覆盖"
        }
        val (newArr, err) = parseJsonArray(newDays, "newDays")
        if (err != null) return err
        if (newArr == null || newArr.length() == 0) return "travel_plan_append_days 需要 newDays（要续上的天数，JSON 数组）"
        validateDays(newArr)?.let { return it }
        val oldDays = old.optJSONArray("days") ?: JSONArray()
        if (oldDays.length() == 0) return "旧行程里一天都没有，续不上去——先看看这个行程是不是空的"
        val lastDate = parseDate(oldDays.optJSONObject(oldDays.length() - 1).optString("date"))
            ?: return "旧行程最后一天的日期看不懂，续不上去"
        val cal = Calendar.getInstance(Locale.US).apply { timeInMillis = lastDate }
        for (i in 0 until newArr.length()) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
            val want = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
            val got = newArr.optJSONObject(i).optString("date")
            if (got != want) {
                return "新天数不连续：第 ${i + 1} 天应该是 $want（接在最后一天后面），你给的是 $got"
            }
        }
        archivePlan(ctx, old)
        for (i in 0 until newArr.length()) oldDays.put(newArr.optJSONObject(i))
        old.put("days", oldDays)
        old.put("revision", curRev + 1)
        old.put("updatedAt", System.currentTimeMillis())
        runCatching { writePlan(ctx, old) }
            .onFailure { return "行程没续上：${it.message ?: it.javaClass.simpleName}" }
        return "行程计划已续上 ${newArr.length()} 天：${summary(old)}（旧版已存档）。只续了行程，没建日历、没订票。"
    }
}
