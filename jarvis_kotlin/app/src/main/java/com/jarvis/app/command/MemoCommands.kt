package com.jarvis.app.command

import android.content.Context
import com.jarvis.app.memory.MemoItem
import com.jarvis.app.memory.MemoryDatabase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 第 112 批：FoneClaw 备忘录工具的执行器（memo_* 六个，目录 1:1）。
 *
 * 存法：Room，jarvis_memos 表（见 memory/MemoItem、MemoDao），与记忆同库。
 * memo_delete 是软删除（status 改 archived，行还在）；memo_list / memo_search
 * 的 status 可取 active / done / archived / all。
 *
 * 注意：目录 memo_update 里说的 startDate/endDate，Jarvis 的备忘没有那两个
 * 字段，只有 reminderAtMillis——update 改提醒用 reminderAtMillis /
 * clearReminder，不按日期字符串传。空字段一律保留旧值（目录原话）。
 *
 * 调用方是 JarvisDispatcher（toolExec 后台线程），DAO 的 suspend 调用在
 * 这里用 runBlocking 包一层；本地库调用快，不会顶到 60 秒的工具超时。
 */
object MemoCommands {

    private fun dao(ctx: Context) = MemoryDatabase.getDatabase(ctx).memoDao()

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    private fun statusLabel(status: String): String = when (status) {
        "active" -> "进行中"
        "done" -> "已完成"
        "archived" -> "已归档"
        else -> status
    }

    /** status 入参归一化：不在四档里的按 active 计（目录的默认值）。 */
    private fun normStatus(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
        "done" -> "done"
        "archived" -> "archived"
        "all" -> "all"
        else -> "active"
    }

    private fun oneLine(m: MemoItem): String {
        val head = m.content.replace("\n", " ").trim().take(40)
        val tags = if (m.tags.isBlank()) "" else " #${m.tags.replace(",", " #")}"
        return "[#${m.id}] ${m.title} — $head（${statusLabel(m.status)}，${fmtTime(m.updatedAt)}）$tags"
    }

    /** 供 VoiceNoteProcessor 用：直接插一条，返回行 id（createMemo 的里层）。 */
    fun insertMemo(ctx: Context, title: String, content: String, tags: String = ""): Long {
        val now = System.currentTimeMillis()
        return kotlinx.coroutines.runBlocking {
            dao(ctx).insertMemo(
                MemoItem(title = title, content = content, tags = tags, createdAt = now, updatedAt = now)
            )
        }
    }

    // ---------- memo_create ----------

    /** 建备忘：title 为空时取 content 开头 12 字当标题。content 必填。 */
    fun createMemo(
        ctx: Context,
        title: String,
        content: String,
        tags: String,
        reminderAtMillis: Long,
    ): String {
        if (content.isBlank()) return "memo_create 需要 content（备忘内容不能为空）"
        val t = title.trim().ifEmpty {
            content.trim().replace("\n", " ").take(12).ifEmpty { "备忘" }
        }
        val reminder = if (reminderAtMillis > 0) reminderAtMillis else null
        val now = System.currentTimeMillis()
        val id = kotlinx.coroutines.runBlocking {
            dao(ctx).insertMemo(
                MemoItem(
                    title = t, content = content.trim(), tags = tags.trim(),
                    reminderAtMillis = reminder, createdAt = now, updatedAt = now,
                )
            )
        }
        return "已记备忘「$t」（#${id}）" +
            if (reminder != null) "，提醒时间 ${fmtTime(reminder)}（只记下了，到时响铃以后再接）" else ""
    }

    // ---------- memo_list ----------

    /** 列备忘：status 默认 active；all 列全部（含已归档）。 */
    fun listMemos(ctx: Context, status: String, limit: Int): String {
        val st = normStatus(status)
        val cap = limit.coerceIn(1, 100)
        val rows = kotlinx.coroutines.runBlocking { dao(ctx).listMemos(st, cap) }
        if (rows.isEmpty()) {
            return if (st == "all") "备忘录是空的" else "备忘里没有${statusLabel(st)}的记录"
        }
        val head = if (st == "all") "全部" else statusLabel(st)
        return "备忘 ${rows.size} 条（$head）：\n" + rows.joinToString("\n") { oneLine(it) }
    }

    // ---------- memo_search ----------

    /** 按关键词搜标题/正文/标签。空结果只代表备忘库里没有，不代表记忆里没有。 */
    fun searchMemos(ctx: Context, keyword: String, status: String, limit: Int): String {
        if (keyword.isBlank()) return "memo_search 需要 keyword"
        val st = normStatus(status)
        val cap = limit.coerceIn(1, 100)
        val rows = kotlinx.coroutines.runBlocking { dao(ctx).searchMemos(keyword.trim(), st, cap) }
        if (rows.isEmpty()) return "备忘里没找到「$keyword」"
        val head = if (st == "all") "全部" else statusLabel(st)
        return "备忘里找到 ${rows.size} 条「$keyword」（$head）：\n" + rows.joinToString("\n") { oneLine(it) }
    }

    // ---------- memo_update ----------

    /**
     * 改备忘：先按 id 查，空字段保留旧值（目录原话）；status 只认 active/done/
     * archived 三档；reminderAtMillis>0 改提醒，clearReminder=true 清提醒。
     */
    fun updateMemo(
        ctx: Context,
        id: Long,
        title: String,
        content: String,
        tags: String,
        status: String,
        reminderAtMillis: Long,
        clearReminder: Boolean,
    ): String {
        val old = kotlinx.coroutines.runBlocking { dao(ctx).getMemoById(id) }
            ?: return "没找到 #$id 的备忘，先查一下（memo_list / memo_search）再改"
        val newStatus = when (status.trim().lowercase(Locale.US)) {
            "done" -> "done"
            "archived" -> "archived"
            "active" -> "active"
            else -> old.status
        }
        val updated = old.copy(
            title = title.trim().ifEmpty { old.title },
            content = content.trim().ifEmpty { old.content },
            tags = tags.trim().ifEmpty { old.tags },
            status = newStatus,
            reminderAtMillis = when {
                clearReminder -> null
                reminderAtMillis > 0 -> reminderAtMillis
                else -> old.reminderAtMillis
            },
            updatedAt = System.currentTimeMillis(),
        )
        kotlinx.coroutines.runBlocking { dao(ctx).updateMemo(updated) }
        return "已改备忘「${updated.title}」（#${updated.id}，${statusLabel(updated.status)}）"
    }

    // ---------- memo_delete ----------

    /** 软删除：status 改 archived，行还在，status=archived / all 还能列出来。 */
    fun deleteMemo(ctx: Context, id: Long): String {
        val old = kotlinx.coroutines.runBlocking { dao(ctx).getMemoById(id) }
            ?: return "没找到 #$id 的备忘"
        if (old.status == "archived") return "「${old.title}」（#$id）已经归档过了"
        kotlinx.coroutines.runBlocking {
            dao(ctx).setStatus(id, "archived", System.currentTimeMillis())
        }
        return "已把「${old.title}」（#$id）归档（软删除，status=archived 还能查到）"
    }

    // ---------- memo_mark_done ----------

    /** done=true 标完成，false 改回进行中。 */
    fun markDone(ctx: Context, id: Long, done: Boolean): String {
        val old = kotlinx.coroutines.runBlocking { dao(ctx).getMemoById(id) }
            ?: return "没找到 #$id 的备忘"
        val target = if (done) "done" else "active"
        if (old.status == target) {
            return "「${old.title}」（#$id）已经是${statusLabel(target)}了"
        }
        if (old.status == "archived") {
            return "「${old.title}」（#$id）已归档，先改回进行中再标"
        }
        kotlinx.coroutines.runBlocking {
            dao(ctx).setStatus(id, target, System.currentTimeMillis())
        }
        return "已把「${old.title}」（#$id）标为${statusLabel(target)}"
    }

    // ---------- 语音纪要页用 ----------

    /** 最近的备忘（页里列表用）：不过滤状态外的归档，只取 active/done，按更新时间倒序。 */
    fun recentMemos(ctx: Context, limit: Int): List<MemoItem> {
        val cap = limit.coerceIn(1, 50)
        return kotlinx.coroutines.runBlocking {
            val dao = dao(ctx)
            val active = dao.listMemos("active", cap)
            if (active.size >= cap) active else active + dao.listMemos("done", cap - active.size)
        }
    }
}
