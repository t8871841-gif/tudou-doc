package com.jarvis.app.memory

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [MemoryItem::class, MemoItem::class, SysinfoEvent::class], version = 4, exportSchema = false)
abstract class MemoryDatabase : RoomDatabase() {
    abstract fun memoryDao(): MemoryDao
    abstract fun memoDao(): MemoDao
    abstract fun sysinfoDao(): SysinfoDao

    companion object {
        @Volatile
        private var INSTANCE: MemoryDatabase? = null

        // 正式迁移 1→2：保留旧数据，不清空。旧行补默认值：source 补 STATED、
        // importance 补 1、expiresAt 补空（NULL）。NOT NULL 列加字段必须带 DEFAULT，
        // 否则 SQLite 拒绝执行；DEFAULT 须与 MemoryItem 的 @ColumnInfo 逐字一致。
        // （原合集用清空重建式迁移，已改掉：真机上已有记忆，
        // 不能按“没有真实用户数据”处理。）
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE jarvis_memories ADD COLUMN source TEXT NOT NULL DEFAULT 'STATED'")
                db.execSQL("ALTER TABLE jarvis_memories ADD COLUMN importance INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE jarvis_memories ADD COLUMN expiresAt INTEGER")
            }
        }

        // 第 112 批·迁移 2→3：新增 jarvis_memos 表（备忘录）。纯加表，不动旧数据；
        // 建表语句须与 MemoItem 逐字对应（列名/类型/NOT NULL/主键自增），否则 Room
        // 打开数据库校验表结构时报迁移未正确处理而崩溃。
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `jarvis_memos` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`content` TEXT NOT NULL, " +
                        "`tags` TEXT NOT NULL, " +
                        "`status` TEXT NOT NULL, " +
                        "`reminderAtMillis` INTEGER, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL)"
                )
            }
        }

        // 第 117 批·迁移 3→4：新增 jarvis_sysinfo 表（系统信息缓存）。纯加表，
        // 不动旧数据；建表语句须与 SysinfoEvent 逐字对应（列名/类型/NOT NULL/
        // 主键自增），唯一索引名须是 Room 的默认命名 index_jarvis_sysinfo_sourceRef，
        // 否则打开数据库校验表结构时报迁移未正确处理而崩溃。
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `jarvis_sysinfo` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`threadKey` TEXT NOT NULL, " +
                        "`sourceType` TEXT NOT NULL, " +
                        "`sourceRef` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`preview` TEXT NOT NULL, " +
                        "`body` TEXT NOT NULL, " +
                        "`appName` TEXT NOT NULL, " +
                        "`pkg` TEXT NOT NULL, " +
                        "`occurredAt` INTEGER NOT NULL, " +
                        "`reviewed` INTEGER NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_jarvis_sysinfo_sourceRef` " +
                        "ON `jarvis_sysinfo` (`sourceRef`)"
                )
            }
        }

        fun getDatabase(context: Context): MemoryDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    MemoryDatabase::class.java,
                    "jarvis_memory.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
