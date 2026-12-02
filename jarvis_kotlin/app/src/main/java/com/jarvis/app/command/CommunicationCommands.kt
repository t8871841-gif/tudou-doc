package com.jarvis.app.command

import android.Manifest
import android.content.ContentProviderOperation
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 第 110 批：FoneClaw 通讯类工具的执行器（短信 / 通话记录 / 新建联系人）。
 *
 * 之前 ToolSchemas 里挂着 read_sms / send_sms / get_call_log 三个工具，
 * 但 JarvisDispatcher 第 265 行如实报"暂不支持"——执行器一直是空的。
 * 这一批是第一次真正写出来，行为按 FoneClaw 公开目录 1:1：
 * sms_list / call_log_list / contacts_create；send_sms 按用户定
 * （2026-12-02"直接发"）走 SmsManager 直接发，不走 FoneClaw 的
 * "开草稿 + 点发送"。
 *
 * 权限缺失时不抛异常、不装成功，按 Jarvis 惯例指去功能自检页申请。
 */
object CommunicationCommands {

    private const val SMS_PERM_HINT = "没有短信权限：请到设置 → 功能自检页点「申请短信权限」，给了之后再查"
    private const val CALL_LOG_PERM_HINT = "没有通话记录权限：请到设置 → 功能自检页点「申请通话记录权限」，给了之后再查"
    private const val CONTACTS_PERM_HINT = "没有通讯录权限：请到设置 → 功能自检页点「申请通讯录权限」，给了之后再查"
    private const val WRITE_CONTACTS_PERM_HINT = "没有写通讯录权限：请到设置 → 功能自检页点「申请写通讯录权限」，给了之后再建"

    private fun hasPerm(ctx: Context, perm: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    /** 号码归一化：去空格/横杠，去 +86/86 前缀，供去重与号码比对用。 */
    private fun normalizeNumber(raw: String): String {
        var n = raw.replace(" ", "").replace("-", "").trim()
        if (n.startsWith("+86")) n = n.removePrefix("+86")
        else if (n.startsWith("86") && n.length == 13) n = n.removePrefix("86")
        return n
    }

    /** 按号码反查联系人姓名（PhoneLookup）。没给通讯录权限时返回 null，不报错。 */
    private fun lookupName(ctx: Context, number: String): String? {
        if (number.isBlank()) return null
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(number),
            )
            ctx.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null,
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim()?.takeIf { it.isNotEmpty() } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    // ---------- sms_list ----------

    /**
     * 查短信。box: inbox（默认）/ sent / all；keyword 按正文模糊查；
     * address 按发件号码精确查；contact 按联系人名查（先解出号码再按
     * 号码查）；threadId 按会话查。includeBody=false 时只给发件人+时间，
     * 不贴正文。最多返回 20 条，另附按发件人的分组计数。
     */
    fun listSms(
        ctx: Context,
        box: String,
        keyword: String,
        address: String,
        contact: String,
        threadId: String,
        includeBody: Boolean,
    ): String {
        if (!hasPerm(ctx, Manifest.permission.READ_SMS)) return SMS_PERM_HINT
        val uri = when (box) {
            "sent" -> Telephony.Sms.Sent.CONTENT_URI
            "all" -> Telephony.Sms.CONTENT_URI
            else -> Telephony.Sms.Inbox.CONTENT_URI
        }
        val sel = StringBuilder()
        val selArgs = ArrayList<String>()
        fun and(cond: String, vararg args: String) {
            if (sel.isNotEmpty()) sel.append(" AND ")
            sel.append(cond)
            selArgs.addAll(args)
        }
        if (keyword.isNotEmpty()) and("${Telephony.Sms.BODY} LIKE ?", "%$keyword%")
        if (address.isNotEmpty()) and("${Telephony.Sms.ADDRESS} = ?", address)
        if (threadId.isNotEmpty()) and("${Telephony.Sms.THREAD_ID} = ?", threadId)
        if (contact.isNotEmpty()) {
            val numbers = LocalCommands.queryContacts(ctx, contact).map { it.number }
            if (numbers.isEmpty()) return "通讯录里没找到「$contact」，没法按他查短信"
            sel.append(if (sel.isNotEmpty()) " AND " else "")
            sel.append("${Telephony.Sms.ADDRESS} IN (${numbers.joinToString(",") { "?" }})")
            selArgs.addAll(numbers)
        }
        val boxName = when (box) {
            "sent" -> "发件箱"
            "all" -> "全部短信"
            else -> "收件箱"
        }
        val lines = ArrayList<String>()
        val counts = LinkedHashMap<String, Int>()
        try {
            ctx.contentResolver.query(
                uri,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.DATE,
                    Telephony.Sms.BODY,
                    Telephony.Sms.TYPE,
                    Telephony.Sms.READ,
                ),
                if (sel.isEmpty()) null else sel.toString(),
                if (selArgs.isEmpty()) null else selArgs.toTypedArray(),
                "${Telephony.Sms.DATE} DESC",
            )?.use { c ->
                val ai = c.getColumnIndex(Telephony.Sms.ADDRESS)
                val di = c.getColumnIndex(Telephony.Sms.DATE)
                val bi = c.getColumnIndex(Telephony.Sms.BODY)
                val ti = c.getColumnIndex(Telephony.Sms.TYPE)
                while (c.moveToNext()) {
                    if (lines.size >= 20) break
                    val addr = if (ai >= 0) c.getString(ai).orEmpty() else ""
                    val date = if (di >= 0) c.getLong(di) else 0L
                    val body = if (bi >= 0) c.getString(bi).orEmpty() else ""
                    val type = if (ti >= 0) c.getInt(ti) else Telephony.Sms.MESSAGE_TYPE_INBOX
                    val sender = lookupName(ctx, addr) ?: addr.ifEmpty { "未知号码" }
                    counts[sender] = (counts[sender] ?: 0) + 1
                    val dir = if (type == Telephony.Sms.MESSAGE_TYPE_SENT) "发" else "收"
                    val text = if (includeBody) {
                        val short = if (body.length > 200) body.take(200) + "…" else body
                        "：$short"
                    } else ""
                    lines.add("[${fmtTime(date)}] $dir $sender$text")
                }
            }
        } catch (e: Exception) {
            return "短信没查成：${e.message ?: e.javaClass.simpleName}"
        }
        if (lines.isEmpty()) return "短信里没找到符合条件的（$boxName）"
        val breakdown = counts.entries.joinToString("、") { "${it.key}×${it.value}" }
        return "短信 ${lines.size} 条（$boxName）：\n" + lines.joinToString("\n") +
            "\n按发件人：$breakdown"
    }

    // ---------- send_sms（直接发，用户 2026-12-02 定） ----------

    /** SmsManager 直接发短信。超长自动分段（divideMessage + sendMultipartTextMessage）。 */
    fun sendSms(ctx: Context, number: String, body: String): String {
        if (number.isBlank()) return "send_sms 需要 number"
        if (body.isBlank()) return "send_sms 需要 body（不能发空短信）"
        if (!hasPerm(ctx, Manifest.permission.SEND_SMS)) return SMS_PERM_HINT
        return try {
            @Suppress("DEPRECATION")
            val sm = SmsManager.getDefault()
            val parts = sm.divideMessage(body)
            if (parts.size <= 1) {
                sm.sendTextMessage(number, null, body, null, null)
            } else {
                sm.sendMultipartTextMessage(number, null, parts, null, null)
            }
            "短信已发出：给 $number 发了「${body.take(50)}${if (body.length > 50) "…" else ""}」"
        } catch (e: Exception) {
            "短信没发出去：${e.message ?: e.javaClass.simpleName}"
        }
    }

    // ---------- call_log_list ----------

    /** 查通话记录。type: all（默认）/ incoming / outgoing / missed；limit 默认 20。 */
    fun listCallLog(ctx: Context, type: String, limit: Int): String {
        if (!hasPerm(ctx, Manifest.permission.READ_CALL_LOG)) return CALL_LOG_PERM_HINT
        val cap = limit.coerceIn(1, 100)
        val typeValue = when (type) {
            "incoming" -> CallLog.Calls.INCOMING_TYPE
            "outgoing" -> CallLog.Calls.OUTGOING_TYPE
            "missed" -> CallLog.Calls.MISSED_TYPE
            else -> null
        }
        val typeName = when (type) {
            "incoming" -> "来电"
            "outgoing" -> "去电"
            "missed" -> "未接"
            else -> "全部"
        }
        val lines = ArrayList<String>()
        try {
            ctx.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.DURATION,
                ),
                if (typeValue == null) null else "${CallLog.Calls.TYPE} = ?",
                if (typeValue == null) null else arrayOf(typeValue.toString()),
                "${CallLog.Calls.DATE} DESC",
            )?.use { c ->
                val ni = c.getColumnIndex(CallLog.Calls.NUMBER)
                val ci = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val ti = c.getColumnIndex(CallLog.Calls.TYPE)
                val di = c.getColumnIndex(CallLog.Calls.DATE)
                val du = c.getColumnIndex(CallLog.Calls.DURATION)
                while (c.moveToNext()) {
                    if (lines.size >= cap) break
                    val number = if (ni >= 0) c.getString(ni).orEmpty() else ""
                    val name = if (ci >= 0) c.getString(ci)?.trim().orEmpty() else ""
                    val t = if (ti >= 0) c.getInt(ti) else -1
                    val date = if (di >= 0) c.getLong(di) else 0L
                    val dur = if (du >= 0) c.getLong(du) else 0L
                    val label = when (t) {
                        CallLog.Calls.INCOMING_TYPE -> "来电"
                        CallLog.Calls.OUTGOING_TYPE -> "去电"
                        CallLog.Calls.MISSED_TYPE -> "未接"
                        CallLog.Calls.REJECTED_TYPE -> "拒接"
                        else -> "通话"
                    }
                    val who = if (name.isNotEmpty()) "$name $number" else number.ifEmpty { "未知号码" }
                    val durText = if (dur <= 0) "未接通" else if (dur < 60) "${dur}秒" else "${dur / 60}分${dur % 60}秒"
                    lines.add("[${fmtTime(date)}] $label $who（$durText）")
                }
            }
        } catch (e: Exception) {
            return "通话记录没查成：${e.message ?: e.javaClass.simpleName}"
        }
        if (lines.isEmpty()) return "通话记录里没有${typeName}的记录"
        return "最近通话 ${lines.size} 条（$typeName）：\n" + lines.joinToString("\n")
    }

    // ---------- contacts_create ----------

    /**
     * 新建联系人：直接写 Contacts Provider（RawContacts + StructuredName +
     * Phone + Email），不打开通讯录 App。displayName 必填；phoneNumber 与
     * emailAddress 至少一个。精确去重：号码或邮箱已存在时不建重复。
     */
    fun createContact(
        ctx: Context,
        displayName: String,
        phoneNumber: String,
        emailAddress: String,
    ): String {
        if (displayName.isBlank()) return "contacts_create 需要 displayName"
        if (phoneNumber.isBlank() && emailAddress.isBlank()) {
            return "contacts_create 需要 phoneNumber 或 emailAddress，至少一个"
        }
        if (!hasPerm(ctx, Manifest.permission.READ_CONTACTS)) return CONTACTS_PERM_HINT
        if (!hasPerm(ctx, Manifest.permission.WRITE_CONTACTS)) return WRITE_CONTACTS_PERM_HINT
        val normPhone = normalizeNumber(phoneNumber)
        val normEmail = emailAddress.trim().lowercase(Locale.US)
        try {
            if (normPhone.isNotEmpty()) {
                ctx.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                    null, null, null,
                )?.use { c ->
                    val ni = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    while (c.moveToNext()) {
                        val n = if (ni >= 0) normalizeNumber(c.getString(ni).orEmpty()) else ""
                        if (n.isNotEmpty() && n == normPhone) {
                            return "通讯录里已有这个号码（$phoneNumber），没重复建"
                        }
                    }
                }
            }
            if (normEmail.isNotEmpty()) {
                ctx.contentResolver.query(
                    ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS),
                    null, null, null,
                )?.use { c ->
                    val ei = c.getColumnIndex(ContactsContract.CommonDataKinds.Email.ADDRESS)
                    while (c.moveToNext()) {
                        val e = if (ei >= 0) c.getString(ei)?.trim()?.lowercase(Locale.US).orEmpty() else ""
                        if (e.isNotEmpty() && e == normEmail) {
                            return "通讯录里已有这个邮箱（$emailAddress），没重复建"
                        }
                    }
                }
            }
            val ops = ArrayList<ContentProviderOperation>()
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                    // 本地联系人（不归属任何账号）：null 必须显式转 String?，
                    // 否则 withValue 的多个重载（String/Integer/Long…）无法决议，编译报错。
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null as String?)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null as String?)
                    .build(),
            )
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(
                        ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
                    )
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, displayName)
                    .build(),
            )
            if (normPhone.isNotEmpty()) {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
                        )
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phoneNumber)
                        .withValue(
                            ContactsContract.CommonDataKinds.Phone.TYPE,
                            ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE,
                        )
                        .build(),
                )
            }
            if (normEmail.isNotEmpty()) {
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE,
                        )
                        .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, emailAddress)
                        .withValue(
                            ContactsContract.CommonDataKinds.Email.TYPE,
                            ContactsContract.CommonDataKinds.Email.TYPE_HOME,
                        )
                        .build(),
                )
            }
            ctx.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
        } catch (e: Exception) {
            return "联系人没建上：${e.message ?: e.javaClass.simpleName}"
        }
        val detail = listOfNotNull(
            phoneNumber.takeIf { it.isNotBlank() },
            emailAddress.takeIf { it.isNotBlank() },
        ).joinToString("、")
        return "已新建联系人「$displayName」（$detail）"
    }
}
