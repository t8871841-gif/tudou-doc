package com.jarvis.app.memory

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 第 117 批：系统信息缓存（FoneClaw sysinfo_* 工具 1:1 的本地存储）。
 *
 * 一行 = 一个已采集到的事件（通知 / 短信 / 通话 / 日程）。FoneClaw 把事件按
 * threadKey 分组叫“会话”：通知按应用分（notification:<包名>），短信按系统
 * 会话分（sms:<Telephony THREAD_ID>），通话按号码分（call:<号码>），日程按
 * 事件分（calendar:<eventId>）。sysinfo_query 列会话，sysinfo_thread 读一
 * 个会话里的全部事件。
 *
 * sourceRef 是去重键（唯一索引）：同一条原始记录反复采集只留一行。
 * 邮件没采（IMAP 拉取慢，live mail_list 仍是查邮件的路）；无障碍输入没采
 * （Jarvis 的无障碍服务不记输入事件）。采集覆盖不全是目录允许的状态，
 * 查询结果头里会明说缺了哪路。
 *
 * 保留 30 天：采集时删掉 occurredAt 早于 30 天前的行。
 */
@Entity(
    tableName = "jarvis_sysinfo",
    indices = [Index(value = ["sourceRef"], unique = true)],
)
data class SysinfoEvent(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val threadKey: String,
    val sourceType: String,
    val sourceRef: String,
    val title: String,
    val preview: String,
    val body: String,
    val appName: String = "",
    val pkg: String = "",
    val occurredAt: Long,
    val reviewed: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
)
