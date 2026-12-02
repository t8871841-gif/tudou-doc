package com.jarvis.app.memory

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 第 112 批：备忘录（FoneClaw memo_* 工具 1:1 的本地存储）。
 *
 * 跟 MemoryItem 同库（MemoryDatabase），status 存字符串（"active" /
 * "done" / "archived"），与 MemoryItem.domain 同款做法，不另加转换器。
 * memo_delete 是软删除：只把 status 改成 "archived"，行还在，status =
 * archived / all 还能列出来（目录原话）；真删只有以后加的清理动作才做。
 * reminderAtMillis 只存、不调度——提醒到时响铃是以后一批的活。
 */
@Entity(tableName = "jarvis_memos")
data class MemoItem(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val title: String,
    val content: String,
    val tags: String = "",
    val status: String = "active",
    val reminderAtMillis: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)
