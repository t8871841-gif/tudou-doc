package com.jarvis.app.command

import android.content.Context
import com.jarvis.app.ScheduledTaskScheduler
import org.json.JSONArray

/**
 * 第 119 批：FoneClaw 定时任务工具的执行器（scheduled_task_* 六个，目录 1:1）。
 *
 * 任务存在 filesDir/scheduled_tasks/<id>.json，触发走 AlarmManager.setAlarmClock
 *（跟 ReminderScheduler 同款，不用 SCHEDULE_EXACT_ALARM 权限）。执行是
 * 无人值守的：只读本地数据 + 只读网上查资料 + 模型摘要，结果发系统通知；
 * 不走大脑/分发器，不碰屏幕、不发消息——ASK 工具不是被跳过，而是不在
 * 执行路径上。任务的创建/修改/删除本身仍走工具审批（create/update 是
 * EXTERNAL_EFFECT，delete 是 DESTRUCTIVE）。
 *
 * 目录要点照办：once 是创建后下一次到点（不是任意未来日期，prompt 里嵌
 * 的日期改不了排期）；run_now 只确认入队、不承诺跑完；update 只改指令
 * 与 researchMode，标题/排期/开关原样保留，换指令不带 researchMode 会
 * 清掉旧的预设；set_enabled 停用只取消未来触发，任务与运行历史都保留。
 */
object ScheduledTaskCommands {

    private fun parseDaysOfWeek(raw: String): Pair<List<Int>?, String?> {
        val t = raw.trim()
        if (t.isEmpty()) return null to null
        val nums = ArrayList<Int>()
        try {
            if (t.startsWith("[")) {
                val arr = JSONArray(t)
                for (i in 0 until arr.length()) nums.add(arr.optInt(i, 0))
            } else {
                for (part in t.split(",")) {
                    part.trim().toIntOrNull()?.let { nums.add(it) }
                }
            }
        } catch (_: Exception) {
            return null to "daysOfWeek 解析失败：要 JSON 数组，如 [2,3,4,5,6]（1=周日，7=周六）"
        }
        val bad = nums.firstOrNull { it !in 1..7 }
        if (bad != null) return null to "daysOfWeek 只要 1–7（1=周日，7=周六），你给的是 $bad"
        return nums.distinct().sorted() to null
    }

    private fun oneLine(task: ScheduledTaskScheduler.ScheduledTask): String {
        val time = "%02d:%02d".format(task.hour, task.minute)
        val state = if (task.enabled) "已启用" else "已停用"
        val next = when {
            !task.enabled -> "下次 —（已停用，没布防）"
            task.nextRunAt > 0 -> "下次 " + ScheduledTaskScheduler.fmtTime(task.nextRunAt)
            else -> "没有下次（一次性的已跑完或已过期）"
        }
        val last = if (task.lastRunAt > 0) {
            "上次 " + ScheduledTaskScheduler.fmtTime(task.lastRunAt) +
                when (task.lastRunOutcome) {
                    "ok" -> "跑完了"
                    "failed" -> "出错了"
                    else -> task.lastRunOutcome
                }
        } else {
            "还没跑过"
        }
        val mode = if (task.executionType == ScheduledTaskScheduler.EXEC_NEWS_BRIEF) {
            "，研究模式 " + ScheduledTaskScheduler.effectiveResearchMode(task)
        } else {
            ""
        }
        return "[${task.id}]「${task.title}」 $time · " +
            ScheduledTaskScheduler.repeatLabel(task.repeat, task.daysOfWeek) + " · " +
            ScheduledTaskScheduler.execLabel(task.executionType) + mode +
            " · $state · $next · $last"
    }

    // ---------- scheduled_task_create ----------

    fun createTask(
        ctx: Context,
        title: String,
        prompt: String,
        hour: Int,
        minute: Int,
        repeat: String,
        daysOfWeekRaw: String,
        executionType: String,
        researchMode: String,
    ): String {
        val t = title.trim()
        if (t.isEmpty()) return "scheduled_task_create 需要 title（任务名，如“每天早报”）"
        if (hour !in 0..23 || minute !in 0..59) {
            return "scheduled_task_create 的时间只要 hour 0–23、minute 0–59，你给的是 $hour:$minute"
        }
        val rep = repeat.trim().lowercase().ifEmpty { ScheduledTaskScheduler.REPEAT_DAILY }
        if (rep !in ScheduledTaskScheduler.REPEATS) {
            return "scheduled_task_create 的 repeat 只要 once / daily / weekdays / weekly，你给的是「$repeat」"
        }
        val exec = executionType.trim().lowercase().ifEmpty { ScheduledTaskScheduler.EXEC_NEWS_BRIEF }
        if (exec !in ScheduledTaskScheduler.EXEC_TYPES) {
            return "scheduled_task_create 的 executionType 只要 news_brief（新闻简报）或 prompt（通用指令），你给的是「$executionType」"
        }
        val mode = researchMode.trim().lowercase()
        if (mode.isNotEmpty() && mode !in ScheduledTaskScheduler.RESEARCH_MODES) {
            return "scheduled_task_create 的 researchMode 只要 quick_summary / standard，你给的是「$researchMode」"
        }
        if (mode.isNotEmpty() && exec != ScheduledTaskScheduler.EXEC_NEWS_BRIEF) {
            return "researchMode 只对 news_brief（新闻简报）任务有效，prompt 任务没有研究模式"
        }
        val p = prompt.trim()
        if (exec == ScheduledTaskScheduler.EXEC_PROMPT && p.isEmpty()) {
            return "prompt 任务需要 prompt（到点要执行的指令）"
        }
        val (days, daysErr) = parseDaysOfWeek(daysOfWeekRaw)
        if (daysErr != null) return daysErr
        val dayList = days ?: emptyList()
        if (rep == ScheduledTaskScheduler.REPEAT_WEEKLY && dayList.isEmpty()) {
            return "weekly 要给 daysOfWeek（星期几跑，如 [2,3,4,5,6]，1=周日，7=周六）"
        }
        val seq = ScheduledTaskScheduler.nextSeq(ctx)
        val base = ScheduledTaskScheduler.slugify(t)?.let { "$it-$hour$minute" } ?: "task-$seq"
        var id = base
        var n = 2
        while (ScheduledTaskScheduler.loadTask(ctx, id) != null) {
            id = "$base-$n"
            n++
        }
        val now = System.currentTimeMillis()
        val task = ScheduledTaskScheduler.ScheduledTask(
            id = id,
            title = t,
            prompt = p,
            executionType = exec,
            hour = hour,
            minute = minute,
            repeat = rep,
            daysOfWeek = dayList,
            researchMode = if (exec == ScheduledTaskScheduler.EXEC_NEWS_BRIEF) mode else "",
            enabled = true,
            revision = 1,
            alarmCode = ScheduledTaskScheduler.ALARM_BASE + seq,
            createdAt = now,
            updatedAt = now,
        )
        val next = ScheduledTaskScheduler.nextOccurrence(task, now)
            ?: return "这个排期算不出下一次到点：weekly 要给 daysOfWeek"
        ScheduledTaskScheduler.saveTask(ctx, task.copy(nextRunAt = next))
        val armed = ScheduledTaskScheduler.schedule(ctx, task.copy(nextRunAt = next))
        if (armed == null) {
            ScheduledTaskScheduler.deleteTaskFile(ctx, id)
            return "定时任务没布防成功（闹钟没挂上），任务没存下来，换个时间再试"
        }
        return "已创建定时任务 [${task.id}]：${oneLine(task.copy(nextRunAt = armed))}\n" +
            "到点自动跑，结果发系统通知（点开进对话）；Android 可能晚几分钟。" +
            "无人值守时只做只读查资料，不点屏幕、不发消息。once 的话是下次到点跑一次，" +
            "prompt 里写的日期改不了排期。"
    }

    // ---------- scheduled_task_update ----------

    fun updateTask(ctx: Context, id: String, prompt: String, researchMode: String): String {
        val pid = id.trim()
        if (pid.isEmpty()) return "scheduled_task_update 需要 id（scheduled_task_list 里看）"
        val old = ScheduledTaskScheduler.loadTask(ctx, pid)
            ?: return "没有 id 是「$pid」的定时任务（scheduled_task_list 先看一下）"
        val p = prompt.trim()
        val mode = researchMode.trim().lowercase()
        if (p.isEmpty() && mode.isEmpty()) {
            return "scheduled_task_update 要改 prompt（指令）或 researchMode（二选一）；标题、排期与开关不改"
        }
        if (mode.isNotEmpty() && mode !in ScheduledTaskScheduler.RESEARCH_MODES) {
            return "researchMode 只要 quick_summary / standard，你给的是「$researchMode」"
        }
        if (mode.isNotEmpty() && old.executionType != ScheduledTaskScheduler.EXEC_NEWS_BRIEF) {
            return "researchMode 只对 news_brief（新闻简报）任务有效，这个任务是通用指令"
        }
        // 目录原话：换指令不带 researchMode，清掉旧的预设研究模式。
        val newMode = if (p.isNotEmpty() && mode.isEmpty()) "" else if (mode.isNotEmpty()) mode else old.researchMode
        val updated = old.copy(
            prompt = if (p.isNotEmpty()) p else old.prompt,
            researchMode = newMode,
            revision = old.revision + 1,
            updatedAt = System.currentTimeMillis(),
        )
        ScheduledTaskScheduler.saveTask(ctx, updated)
        return "定时任务 [${updated.id}] 已更新（标题、排期、开关没动）：${oneLine(updated)}"
    }

    // ---------- scheduled_task_delete ----------

    fun deleteTask(ctx: Context, id: String): String {
        val pid = id.trim()
        if (pid.isEmpty()) return "scheduled_task_delete 需要 id（scheduled_task_list 里看）"
        val task = ScheduledTaskScheduler.loadTask(ctx, pid)
            ?: return "没有 id 是「$pid」的定时任务"
        ScheduledTaskScheduler.cancel(ctx, task)
        ScheduledTaskScheduler.deleteTaskFile(ctx, pid)
        return "已永久删除定时任务 [${task.id}]「${task.title}」，触发器已取消；它以前的运行历史还留着"
    }

    // ---------- scheduled_task_list ----------

    fun listTasks(ctx: Context): String {
        val tasks = ScheduledTaskScheduler.listTasks(ctx)
        if (tasks.isEmpty()) {
            return "还没有定时任务（scheduled_task_create 建一个：标题、几点、重复规则、指令）"
        }
        val lines = tasks.map { oneLine(it) }
        return "定时任务 ${tasks.size} 个（管理：在设置 → 定时任务里点一行开关，✕ 删除；手动跑用 scheduled_task_run_now）：\n" +
            lines.joinToString("\n")
    }

    // ---------- scheduled_task_run_now ----------

    fun runNow(ctx: Context, id: String): String {
        val pid = id.trim()
        if (pid.isEmpty()) return "scheduled_task_run_now 需要 id（scheduled_task_list 里看）"
        val task = ScheduledTaskScheduler.loadTask(ctx, pid)
            ?: return "没有 id 是「$pid」的定时任务"
        return ScheduledTaskScheduler.requestManualRun(ctx, task)
    }

    // ---------- scheduled_task_set_enabled ----------

    fun setEnabled(ctx: Context, id: String, enabled: Boolean): String {
        val pid = id.trim()
        if (pid.isEmpty()) return "scheduled_task_set_enabled 需要 id（scheduled_task_list 里看）"
        val task = ScheduledTaskScheduler.loadTask(ctx, pid)
            ?: return "没有 id 是「$pid」的定时任务"
        if (task.enabled == enabled) {
            return "任务 [${task.id}]「${task.title}」本来就是${if (enabled) "启用" else "停用"}的，没变"
        }
        val updated = task.copy(
            enabled = enabled,
            revision = task.revision + 1,
            updatedAt = System.currentTimeMillis(),
        )
        ScheduledTaskScheduler.saveTask(ctx, updated)
        if (enabled) {
            val armed = ScheduledTaskScheduler.schedule(ctx, updated)
            if (armed == null) {
                return "任务 [${task.id}] 已启用，但布防没挂上（闹钟失败），下次时间算不出来"
            }
            return "任务 [${task.id}]「${task.title}」已启用，下次 " +
                ScheduledTaskScheduler.fmtTime(armed)
        }
        ScheduledTaskScheduler.cancel(ctx, task)
        return "任务 [${task.id}]「${task.title}」已停用，未来触发已取消；任务本身与运行历史都留着"
    }
}
