package com.jarvis.app.memory

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface SysinfoDao {
    /** sourceRef 唯一：重复采集返回 -1，不覆盖旧行。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(event: SysinfoEvent): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(events: List<SysinfoEvent>): List<Long>

    /**
     * 查事件：源类型为空列表时不过滤（调用方传全部四种）；fromMs/toMs <= 0
     * 时那头不设限；keyword 为空时不过滤。按发生时间倒序。
     */
    @Query(
        "SELECT * FROM jarvis_sysinfo " +
            "WHERE sourceType IN (:sourceTypes) " +
            "AND (:fromMs <= 0 OR occurredAt >= :fromMs) " +
            "AND (:toMs <= 0 OR occurredAt <= :toMs) " +
            "AND (:keyword = '' OR title LIKE '%' || :keyword || '%' " +
            "OR preview LIKE '%' || :keyword || '%' " +
            "OR body LIKE '%' || :keyword || '%') " +
            "ORDER BY occurredAt DESC LIMIT :limit"
    )
    suspend fun listFiltered(
        sourceTypes: List<String>,
        fromMs: Long,
        toMs: Long,
        keyword: String,
        limit: Int,
    ): List<SysinfoEvent>

    @Query("SELECT * FROM jarvis_sysinfo WHERE threadKey = :threadKey ORDER BY occurredAt DESC LIMIT :limit")
    suspend fun listThread(threadKey: String, limit: Int): List<SysinfoEvent>

    @Query("UPDATE jarvis_sysinfo SET reviewed = 1 WHERE id IN (:ids) AND reviewed = 0")
    suspend fun markReviewedByIds(ids: List<Long>): Int

    @Query("UPDATE jarvis_sysinfo SET reviewed = 1 WHERE threadKey = :threadKey AND reviewed = 0")
    suspend fun markReviewedByThread(threadKey: String): Int

    /**
     * 按过滤删：空过滤 = 不限那一项；调用方保证至少一个过滤或 deleteAll，
     * 这里不拦（删全表也是合法操作，只是要用户明确说）。
     */
    @Query(
        "DELETE FROM jarvis_sysinfo " +
            "WHERE (:threadKey = '' OR threadKey = :threadKey) " +
            "AND (:sourceType = '' OR sourceType = :sourceType) " +
            "AND (:keyword = '' OR title LIKE '%' || :keyword || '%' " +
            "OR preview LIKE '%' || :keyword || '%' " +
            "OR body LIKE '%' || :keyword || '%') " +
            "AND (:beforeMs <= 0 OR occurredAt < :beforeMs)"
    )
    suspend fun deleteByFilter(
        threadKey: String,
        sourceType: String,
        keyword: String,
        beforeMs: Long,
    ): Int

    /** 保留期清理：删掉发生在 cutoff 之前的全部事件。 */
    @Query("DELETE FROM jarvis_sysinfo WHERE occurredAt < :cutoffMs")
    suspend fun pruneOlderThan(cutoffMs: Long): Int

    @Query("SELECT COUNT(*) FROM jarvis_sysinfo")
    suspend fun countAll(): Int
}
