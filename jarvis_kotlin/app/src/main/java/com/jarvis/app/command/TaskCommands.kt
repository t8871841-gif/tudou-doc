package com.jarvis.app.command

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 第 116 批：FoneClaw 任务工具的执行器（task_* 三个，目录 1:1）。
 *
 * 目录原话：这是“当前这次请求”的内部执行计划，不是用户的常驻待办中心——
 * 个人待办的建/查/完成/删除走备忘录（memo_*），不要把两套混起来。
 *
 * 存法：filesDir/tasks.json，一个 JSON 数组（不用 Room——计划项是临时的
 * 执行清单，加表要升库版本，本地编不过、真机上升库失败会直接崩；
 * 文件读写够用，坏了也只是这一批计划丢了）。行：{id, title, status,
 * createdAt, updatedAt}；id 自增（取现有最大 +1）。
 *
 * 状态五档（目录原话）：open / in_progress / blocked / done / abandoned。
 * 流转：done 与 abandoned 是终态，改不动；重复当前状态是 no-op；
 * 其余非终态之间随便转。一次只应有一个 in_progress——把某项标成
 * in_progress 时，其它 in_progress 的项退回 open（目录 md 版原话是
 * “只能有一个 in_progress”，JSON 版是“尽量一个”，这里按硬规则做，
 * 结果里明说退回了哪几项）。
 *
 * 调用方是 JarvisDispatcher（toolExec 后台线程），文件读写直接同步做。
 */
object TaskCommands {

    private const val FILE_NAME = "tasks.json"

    private val STATUSES = setOf("open", "in_progress", "blocked", "done", "abandoned")
    private val TERMINAL = setOf("done", "abandoned")

    private fun tasksFile(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    private fun statusLabel(status: String): String = when (status) {
        "open" -> "待开始"
        "in_progress" -> "进行中"
        "blocked" -> "卡住了"
        "done" -> "已完成"
        "abandoned" -> "已放弃"
        else -> status
    }

    /** 读全表；文件不存在或坏了返回空数组（坏文件不删，下次写会覆盖）。 */
    @Synchronized
    private fun readAll(ctx: Context): JSONArray {
        val f = tasksFile(ctx)
        if (!f.exists()) return JSONArray()
        return try {
            JSONArray(f.readText())
        } catch (_: Exception) {
            JSONArray()
        }
    }

    @Synchronized
    private fun writeAll(ctx: Context, arr: JSONArray) {
        runCatching { tasksFile(ctx).writeText(arr.toString()) }
    }

    private fun oneLine(o: JSONObject): String {
        val id = o.optLong("id", 0L)
        val title = o.optString("title")
        val status = o.optString("status", "open")
        val updated = o.optLong("updatedAt", 0L)
        val whenText = if (updated > 0) "，${fmtTime(updated)}" else ""
        return "[#$id] $title（${statusLabel(status)}$whenText）"
    }

    /**
     * items 既可以是 JSON 数组（字符串数组，或 {"title": ...} 对象数组），
     * 也可以是单个标题字符串——模型传哪种都接。空标题跳过。
     */
    private fun parseTitles(items: JSONArray?, raw: String): List<String> {
        val out = ArrayList<String>()
        if (items != null) {
            for (i in 0 until items.length()) {
                val t = when (val v = items.opt(i)) {
                    is JSONObject -> v.optString("title")
                    else -> v?.toString().orEmpty()
                }.trim()
                if (t.isNotEmpty()) out.add(t)
            }
            return out
        }
        val s = raw.trim()
        if (s.isEmpty()) return out
        try {
            val arr = JSONArray(s)
            for (i in 0 until arr.length()) {
                val t = when (val v = arr.opt(i)) {
                    is JSONObject -> v.optString("title")
                    else -> v?.toString().orEmpty()
                }.trim()
                if (t.isNotEmpty()) out.add(t)
            }
            if (out.isNotEmpty()) return out
        } catch (_: Exception) {
            // 不是 JSON 数组，就当单个标题。
        }
        out.add(s)
        return out
    }

    // ---------- task_create ----------

    /** 建执行计划：一次把这次请求的步骤全列进来；后来再调是追加，不清旧项。 */
    fun createTasks(ctx: Context, items: JSONArray?, itemsRaw: String): String {
        val titles = parseTitles(items, itemsRaw)
        if (titles.isEmpty()) return "task_create 需要 items（步骤标题列表），空的建不出来"
        val all = readAll(ctx)
        var maxId = 0L
        for (i in 0 until all.length()) maxId = maxOf(maxId, all.optJSONObject(i)?.optLong("id", 0L) ?: 0L)
        val now = System.currentTimeMillis()
        val added = ArrayList<JSONObject>()
        for (t in titles) {
            maxId += 1
            val o = JSONObject()
                .put("id", maxId)
                .put("title", t)
                .put("status", "open")
                .put("createdAt", now)
                .put("updatedAt", now)
            all.put(o)
            added.add(o)
        }
        writeAll(ctx, all)
        return "执行计划已建，共 ${added.size} 项：\n" + added.joinToString("\n") { oneLine(it) }
    }

    // ---------- task_list ----------

    /**
     * 列计划项。status 不传时只列 open / in_progress / blocked（目录默认）；
     * 传 all 列全部；传某一档只列那一档。
     */
    fun listTasks(ctx: Context, status: String, limit: Int): String {
        val all = readAll(ctx)
        if (all.length() == 0) return "还没有执行计划项（task_create 先建）"
        val want = status.trim().lowercase(Locale.US)
        val rows = ArrayList<JSONObject>()
        for (i in 0 until all.length()) {
            val o = all.optJSONObject(i) ?: continue
            val st = o.optString("status", "open")
            // 空或非法值按目录默认：只列非终态（open / in_progress / blocked）。
            val keep = when (want) {
                "all" -> true
                "open", "in_progress", "blocked", "done", "abandoned" -> st == want
                else -> st == "open" || st == "in_progress" || st == "blocked"
            }
            if (keep) rows.add(o)
        }
        if (rows.isEmpty()) {
            return if (want.isEmpty() || want == "all") "没有执行计划项" else "没有「${statusLabel(want)}」的计划项"
        }
        val cap = limit.coerceIn(1, 100)
        return "执行计划 ${rows.size} 项：\n" + rows.take(cap).joinToString("\n") { oneLine(it) }
    }

    // ---------- task_update ----------

    /** 改一项的状态：终态改不动；重复当前状态是 no-op；标 in_progress 会退回其它进行中的项。 */
    fun updateTask(ctx: Context, taskId: String, status: String): String {
        val id = taskId.trim().toLongOrNull()
            ?: return "task_update 的 taskId 要数字 id（task_list 结果里的 [#数字]），你给的是「$taskId」"
        val st = status.trim().lowercase(Locale.US)
        if (st !in STATUSES) return "task_update 的 status 只要 open / in_progress / blocked / done / abandoned，你给的是「$status」"
        val all = readAll(ctx)
        var target: JSONObject? = null
        var targetIdx = -1
        for (i in 0 until all.length()) {
            val o = all.optJSONObject(i) ?: continue
            if (o.optLong("id", 0L) == id) {
                target = o
                targetIdx = i
                break
            }
        }
        if (target == null) return "没有 [#$id] 这一项（task_list 先看看有哪些）"
        val cur = target.optString("status", "open")
        if (cur in TERMINAL) return "[#$id]「${target.optString("title")}」已经是${statusLabel(cur)}（终态），改不动了"
        if (cur == st) return "[#$id]「${target.optString("title")}」已经是${statusLabel(st)}，不用改"
        val now = System.currentTimeMillis()
        val demoted = ArrayList<String>()
        if (st == "in_progress") {
            for (i in 0 until all.length()) {
                if (i == targetIdx) continue
                val o = all.optJSONObject(i) ?: continue
                if (o.optString("status") == "in_progress") {
                    o.put("status", "open")
                    o.put("updatedAt", now)
                    demoted.add("[#${o.optLong("id")}]「${o.optString("title")}」")
                }
            }
        }
        target.put("status", st)
        target.put("updatedAt", now)
        writeAll(ctx, all)
        val note = if (demoted.isEmpty()) "" else "；同时把 ${demoted.joinToString("、")}退回待开始（一次只做一项）"
        return "[#$id]「${target.optString("title")}」已从${statusLabel(cur)}改为${statusLabel(st)}$note"
    }
}
