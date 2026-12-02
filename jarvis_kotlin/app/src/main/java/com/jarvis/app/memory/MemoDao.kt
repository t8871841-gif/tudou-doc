package com.jarvis.app.memory

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update

@Dao
interface MemoDao {
    @Insert
    suspend fun insertMemo(memo: MemoItem): Long

    @Query("SELECT * FROM jarvis_memos WHERE id = :id")
    suspend fun getMemoById(id: Long): MemoItem?

    // status 传 "all" 不过滤；其余只取该状态。软删的（archived）平时不出现，
    // status=archived / all 才能列出来（FoneClaw 目录原话）。
    @Query("SELECT * FROM jarvis_memos WHERE (:status = 'all' OR status = :status) ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun listMemos(status: String, limit: Int): List<MemoItem>

    @Query("SELECT * FROM jarvis_memos WHERE (:status = 'all' OR status = :status) AND (title LIKE '%' || :keyword || '%' OR content LIKE '%' || :keyword || '%' OR tags LIKE '%' || :keyword || '%') ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun searchMemos(keyword: String, status: String, limit: Int): List<MemoItem>

    @Update
    suspend fun updateMemo(memo: MemoItem)

    // 返回改的行数：0 = id 不存在，调用方据此回“没找到”。
    @Query("UPDATE jarvis_memos SET status = :status, updatedAt = :now WHERE id = :id")
    suspend fun setStatus(id: Long, status: String, now: Long): Int
}
