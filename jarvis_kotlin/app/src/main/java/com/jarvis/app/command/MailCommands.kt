package com.jarvis.app.command

import android.content.Context
import android.util.Log
import com.jarvis.app.command.MailStore.MailAccount
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import javax.mail.Address
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.Store
import javax.mail.Transport
import javax.mail.UIDFolder
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart
import javax.mail.internet.MimeUtility
import javax.mail.search.AndTerm
import javax.mail.search.BodyTerm
import javax.mail.search.ComparisonTerm
import javax.mail.search.FlagTerm
import javax.mail.search.FromStringTerm
import javax.mail.search.OrTerm
import javax.mail.search.ReceivedDateTerm
import javax.mail.search.RecipientStringTerm
import javax.mail.search.SearchTerm
import javax.mail.search.SubjectTerm
import org.json.JSONArray
import org.json.JSONObject

/**
 * 第 113 批：FoneClaw 邮件工具的执行器（mail_* 六个，目录 1:1）。
 *
 * 只走 IMAP/SMTP（com.sun.mail 的 Android 版 JavaMail，见
 * gradle/libs.versions.toml），不用 POP3：目录里 POP3 的那些特殊行为
 * （只读收件箱、不能按已读过滤、日期按发件人 Date 头）Jarvis 不实现。
 *
 * 账号：见 [MailStore]——服务器与用户名存 SharedPreferences，密码
 * AES-GCM 加密后存（钥匙在 AndroidKeyStore）。account_save 先测通
 * IMAP 与 SMTP 再保存，测不通不保存。
 *
 * messageRef 是 "账号id|文件夹全名|UID"（UID 是 IMAP 的稳定编号，
 * 文件夹全名如 INBOX、[Gmail]/Sent Mail）。mail_list 返回的 ref
 * 才能拿去 mail_read / mail_delete / 回复 / 转发。
 *
 * 附件：只接受本机文件路径（mail_send 的 attachments），文件不存在
 * 就如实失败，不编一个假附件名上去。
 *
 * 调用方是 JarvisDispatcher（toolExec 后台线程），网络调用直接阻塞
 * 在这条线程上；连接 15 秒、读写 30 秒超时，不会无限等。
 */
object MailCommands {

    private const val TAG = "MailCommands"
    private const val PREVIEW_CHARS = 500

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    private fun fmtDate(d: Date?): String = if (d == null) "" else fmtTime(d.time)

    // out 投影：调用方传的可能是 Array<InternetAddress> 或 Java 的 Address[]
    //（toAddrs 是 if 两支的公共超类型 Array<out Address!>），只读不写。
    private fun addrText(addrs: Array<out javax.mail.Address>?): String =
        addrs?.joinToString("，") { (it as? InternetAddress)?.address ?: it.toString() } ?: ""

    // ---- 时间解析（yyyy-MM-dd HH:mm[:ss]，本机时区；日期可只写到日） ----

    private fun parseLocalDateTime(raw: String): Long? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val fmts = arrayOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd")
        for (f in fmts) {
            runCatching {
                val sdf = SimpleDateFormat(f, Locale.US)
                sdf.isLenient = false
                return sdf.parse(t)?.time
            }
        }
        return null
    }

    // ---- 会话 / 连接 ---------------------------------------------------

    private fun imapProps(acct: MailAccount): Properties {
        val p = Properties()
        val proto = if (acct.imapSsl) "imaps" else "imap"
        p["mail.store.protocol"] = proto
        p["mail.$proto.host"] = acct.imapHost
        p["mail.$proto.port"] = acct.imapPort.toString()
        p["mail.$proto.connectiontimeout"] = "15000"
        p["mail.$proto.timeout"] = "30000"
        return p
    }

    private fun openStore(acct: MailAccount, password: String): Store {
        val session = Session.getInstance(imapProps(acct))
        val store = session.getStore(if (acct.imapSsl) "imaps" else "imap")
        store.connect(acct.imapHost, acct.imapPort, acct.username, password)
        return store
    }

    private fun smtpProps(acct: MailAccount): Properties {
        val p = Properties()
        p["mail.transport.protocol"] = "smtp"
        p["mail.smtp.host"] = acct.smtpHost
        p["mail.smtp.port"] = acct.smtpPort.toString()
        p["mail.smtp.auth"] = "true"
        if (acct.smtpSsl) p["mail.smtp.ssl.enable"] = "true"
        else p["mail.smtp.starttls.enable"] = "true"
        p["mail.smtp.connectiontimeout"] = "15000"
        p["mail.smtp.timeout"] = "30000"
        return p
    }

    /** 取账号并解出密码。账号不存在和密码解不开是两回事，调用方分开报。 */
    private fun resolveAccount(ctx: Context, accountId: String): MailAccount? =
        MailStore.resolve(ctx, accountId)

    private fun decryptError(acct: MailAccount): String =
        "账号 ${acct.email} 的密码解不开了（可能是系统钥匙库被清空或恢复了备份），" +
            "请重新调 mail_account_save 保存账号"

    private fun noAccountHint(ctx: Context, accountId: String): String {
        val n = MailStore.listAccounts(ctx).size
        return if (n == 0) {
            "还没配邮箱账号：先让用户给邮箱地址和应用专用密码（Gmail/QQ/163 都要用" +
                "应用专用密码，不是登录密码），调 mail_account_save 保存"
        } else {
            "没找到账号「$accountId」，现有账号：${
                MailStore.listAccounts(ctx).joinToString("、") { it.email }
            }；accountId 留空会用默认账号"
        }
    }

    // ---- 文件夹 ---------------------------------------------------------

    /** 收件箱固定叫 INBOX；已发送与垃圾箱按名字找（不猜某个服务商的写法）。 */
    private fun findFolderByName(store: Store, vararg needles: String): Folder? {
        val all = runCatching { store.defaultFolder.list("*") }.getOrNull() ?: return null
        val lower = needles.map { it.lowercase(Locale.US) }
        // 先找名字正好等于的，再找包含的。
        for (f in all) {
            val name = f.fullName.lowercase(Locale.US)
            if (lower.any { name == it }) return f
        }
        for (f in all) {
            val name = f.fullName.lowercase(Locale.US)
            if (lower.any { name.contains(it) }) return f
        }
        return null
    }

    private fun sentFolder(store: Store): Folder? =
        findFolderByName(store, "Sent", "sent", "已发送", "发件")

    private fun trashFolder(store: Store): Folder? =
        findFolderByName(store, "Trash", "trash", "已删除", "垃圾")

    private fun foldersFor(store: Store, folder: String): List<Folder> {
        return when (folder.trim().uppercase(Locale.US)) {
            "INBOX" -> listOfNotNull(runCatching { store.getFolder("INBOX") }.getOrNull())
            "SENT" -> listOfNotNull(sentFolder(store))
            else -> {
                // ALL：收件箱 + 已发送（目录原话：不分方向时一次查两边）。
                val inbox = runCatching { store.getFolder("INBOX") }.getOrNull()
                val sent = sentFolder(store)
                listOfNotNull(inbox, sent)
            }
        }
    }

    // ---- 正文抽取 ---------------------------------------------------------

    private fun messageText(msg: Message): String {
        return runCatching {
            when (val c = msg.content) {
                is String -> c
                is Multipart -> extractText(c)
                else -> ""
            }
        }.getOrDefault("").trim()
    }

    private fun extractText(mp: Multipart): String {
        val sb = StringBuilder()
        for (i in 0 until mp.count) {
            val part = mp.getBodyPart(i)
            val isAttach = Part.ATTACHMENT.equals(part.disposition, ignoreCase = true)
            if (isAttach) continue
            when {
                part.isMimeType("text/plain") -> sb.append(part.content as? String ?: "")
                part.isMimeType("multipart/*") -> sb.append(extractText(part.content as Multipart))
                part.isMimeType("text/html") && sb.isEmpty() -> {
                    val html = part.content as? String ?: ""
                    sb.append(html.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " "))
                }
            }
        }
        return sb.toString()
    }

    /** 附件元数据（名 + 大小），只读名不下载正文。 */
    private fun attachmentMeta(msg: Message): List<String> {
        val out = ArrayList<String>()
        runCatching {
            val c = msg.content
            if (c is Multipart) collectAttachments(c, out)
        }
        return out
    }

    private fun collectAttachments(mp: Multipart, out: MutableList<String>) {
        for (i in 0 until mp.count) {
            val part = mp.getBodyPart(i)
            if (part.isMimeType("multipart/*")) {
                collectAttachments(part.content as Multipart, out)
                continue
            }
            val name = runCatching { MimeUtility.decodeText(part.fileName ?: "") }.getOrDefault("")
            val isAttach = Part.ATTACHMENT.equals(part.disposition, ignoreCase = true)
            if (name.isNotBlank() && (isAttach || part.disposition == null)) {
                val size = if (part.size >= 0) "（${part.size / 1024}KB）" else ""
                out.add("$name$size")
            }
        }
    }

    private fun refOf(acct: MailAccount, folder: Folder, msg: Message): String {
        val uid = (folder as? UIDFolder)?.getUID(msg) ?: -1L
        return "${acct.id}|${folder.fullName}|$uid"
    }

    private fun oneLine(acct: MailAccount, folder: Folder, msg: Message): String {
        return runCatching {
            val date = msg.receivedDate ?: msg.sentDate
            val preview = messageText(msg).replace(Regex("\\s+"), " ").take(PREVIEW_CHARS)
            val read = if (msg.isSet(Flags.Flag.SEEN)) "已读" else "未读"
            "[${refOf(acct, folder, msg)}] ${addrText(msg.from)}：${msg.subject ?: "（无主题）"}" +
                "（${fmtDate(date)}，$read）\n$preview"
        }.getOrElse {
            "[${acct.id}|${folder.fullName}|?] （这封邮件读不出来：${it.message ?: it.javaClass.simpleName}）"
        }
    }

    // ---------- mail_account_list ----------

    /**
     * 列账号。query 为空列全部；有 query 时按账号 id、邮箱、别名、
     * 模糊别名/邮箱的优先级找（目录原话）。Gmail 地址查无匹配时附上
     * providerSetupGuide：完整的非密文字段，原样带进 save。
     */
    fun listAccounts(ctx: Context, query: String): String {
        val all = MailStore.listAccounts(ctx)
        val q = query.trim()
        if (q.isEmpty()) {
            if (all.isEmpty()) return "还没配邮箱账号"
            return "邮箱账号 ${all.size} 个：\n" + all.joinToString("\n") {
                val d = if (it.isDefault) "（默认）" else ""
                "[${it.id}] ${it.email}" +
                    (if (it.alias.isNotBlank()) "（${it.alias}）" else "") +
                    " IMAP ${it.imapHost}:${it.imapPort} / SMTP ${it.smtpHost}:${it.smtpPort}$d"
            }
        }
        val hits = all.filter {
            it.id == q || it.email.equals(q, ignoreCase = true) || it.alias == q ||
                it.alias.contains(q, ignoreCase = true) || it.email.contains(q, ignoreCase = true)
        }
        if (hits.isNotEmpty()) {
            return "找到账号 ${hits.size} 个：\n" + hits.joinToString("\n") {
                "[${it.id}] ${it.email}" + (if (it.alias.isNotBlank()) "（${it.alias}）" else "")
            }
        }
        val preset = MailStore.presetFor(q)
        if (preset != null && q.contains("@")) {
            return "没配过 $q 这个邮箱。providerSetupGuide（Gmail 预设，非密文字段，" +
                "原样带进 mail_account_save，只问用户要应用专用密码）：\n" +
                "imapHost=${preset.imapHost}，imapPort=${preset.imapPort}，imapSsl=true，" +
                "smtpHost=${preset.smtpHost}，smtpPort=${preset.smtpPort}，smtpSsl=false（STARTTLS），" +
                "username=$q"
        }
        return "没找到账号「$q」，现有账号：${all.joinToString("、") { it.email }.ifEmpty { "（一个没有）" }}"
    }

    // ---------- mail_account_save ----------

    /**
     * 保存账号：先测通 IMAP 与 SMTP，两个都通才保存（目录原话）。
     * Gmail 地址没给服务器时用预设；别的域名服务器必填。密码是应用专用
     * 密码（Gmail/QQ/163 等都要单独开），不是登录密码。
     */
    fun saveAccount(
        ctx: Context,
        email: String,
        password: String,
        alias: String,
        imapHost: String,
        imapPort: Int,
        imapSsl: Boolean,
        smtpHost: String,
        smtpPort: Int,
        smtpSsl: Boolean,
        username: String,
        isDefault: Boolean,
    ): String {
        val mail = email.trim().lowercase(Locale.US)
        if (mail.isBlank() || !mail.contains("@")) return "mail_account_save 需要一个邮箱地址"
        if (password.isBlank()) return "mail_account_save 需要密码：Gmail/QQ/163 用应用专用密码，不是登录密码"
        val preset = MailStore.presetFor(mail)
        val ih = imapHost.trim().ifEmpty { preset?.imapHost ?: "" }
        val sh = smtpHost.trim().ifEmpty { preset?.smtpHost ?: "" }
        if (ih.isBlank() || sh.isBlank()) {
            return "mail_account_save 需要 IMAP 与 SMTP 服务器地址（Gmail 可不填，会用预设 " +
                "imap.gmail.com / smtp.gmail.com；别的邮箱请把两个服务器地址给全）"
        }
        val ip = if (imapPort > 0) imapPort else (preset?.imapPort ?: 993)
        val sp = if (smtpPort > 0) smtpPort else (preset?.smtpPort ?: 587)
        val user = username.trim().ifEmpty { mail }
        val acct = MailAccount(
            id = mail, email = mail, alias = alias.trim(),
            imapHost = ih, imapPort = ip, imapSsl = if (preset != null && imapHost.isBlank()) true else imapSsl,
            smtpHost = sh, smtpPort = sp, smtpSsl = if (preset != null && smtpHost.isBlank()) false else smtpSsl,
            username = user, passwordEnc = "", isDefault = isDefault,
        )
        // 先测 IMAP，再测 SMTP，两个都通才存。
        val imapErr = runCatching {
            val st = openStore(acct, password)
            try {
                st.defaultFolder.list()
            } finally {
                runCatching { st.close() }
            }
        }.exceptionOrNull()?.let { "IMAP 连不上（$ih:$ip）：${it.message ?: it.javaClass.simpleName}" }
        if (imapErr != null) return "$imapErr，账号没保存，请核对服务器地址、端口和应用专用密码"
        val smtpErr = runCatching {
            val session = Session.getInstance(smtpProps(acct))
            val t = session.getTransport("smtp")
            try {
                t.connect(sh, sp, user, password)
            } finally {
                runCatching { t.close() }
            }
        }.exceptionOrNull()?.let { "SMTP 连不上（$sh:$sp）：${it.message ?: it.javaClass.simpleName}" }
        if (smtpErr != null) return "$smtpErr，账号没保存，请核对服务器地址、端口和应用专用密码"
        val enc = MailStore.encryptPassword(password)
            ?: return "密码加密失败，账号没保存（可能是系统钥匙库出了问题），再试一次"
        MailStore.saveAccount(ctx, acct.copy(passwordEnc = enc))
        return "邮箱账号已保存：$mail（IMAP $ih:$ip / SMTP $sh:$sp），两个服务器都测通了" +
            if (alias.isNotBlank()) "，别名「$alias」" else ""
    }

    // ---------- mail_list ----------

    /**
     * 列/搜邮件摘要。folder：ALL（默认，不分方向时一次查收件箱+已发送）、
     * INBOX、SENT。query 搜主题、发件人、收件人、正文；sender 只按发件人；
     * isRead 按已读/未读过滤；起止时间按收到时间。每次只返回 limit 条
     * （默认 20），预览最多 500 字；不再往下翻页，多的让用户下次再要。
     */
    fun listMail(
        ctx: Context,
        accountId: String,
        folder: String,
        query: String,
        sender: String,
        startLocalDateTime: String,
        endLocalDateTime: String,
        isRead: Boolean?,
        limit: Int,
    ): String {
        val acct = resolveAccount(ctx, accountId)
            ?: return noAccountHint(ctx, accountId)
        val pw = MailStore.decryptPassword(acct.passwordEnc)
            ?: return decryptError(acct)
        val cap = limit.coerceIn(1, 50)
        val terms = ArrayList<SearchTerm>()
        val q = query.trim()
        if (q.isNotEmpty()) {
            terms.add(
                OrTerm(
                    arrayOf<SearchTerm>(
                        SubjectTerm(q),
                        FromStringTerm(q),
                        RecipientStringTerm(Message.RecipientType.TO, q),
                        RecipientStringTerm(Message.RecipientType.CC, q),
                        BodyTerm(q),
                    )
                )
            )
        }
        val s = sender.trim()
        if (s.isNotEmpty()) terms.add(FromStringTerm(s))
        if (isRead != null) terms.add(FlagTerm(Flags(Flags.Flag.SEEN), isRead))
        parseLocalDateTime(startLocalDateTime)?.let {
            terms.add(ReceivedDateTerm(ComparisonTerm.GE, Date(it)))
        }
        parseLocalDateTime(endLocalDateTime)?.let {
            terms.add(ReceivedDateTerm(ComparisonTerm.LE, Date(it)))
        }
        val term: SearchTerm? = when (terms.size) {
            0 -> null
            1 -> terms[0]
            else -> AndTerm(terms.toTypedArray())
        }
        return runCatching {
            val store = openStore(acct, pw)
            try {
                val folders = foldersFor(store, folder)
                if (folders.isEmpty()) {
                    return "账号 ${acct.email} 里没找到" +
                        if (folder.trim().equals("SENT", ignoreCase = true)) "已发送文件夹" else "收件箱"
                }
                val found = ArrayList<Triple<Folder, Message, Long>>()
                for (f in folders) {
                    if (!f.exists()) continue
                    f.open(Folder.READ_ONLY)
                    try {
                        val msgs = if (term == null) f.messages else f.search(term)
                        for (m in msgs) {
                            val d = (m.receivedDate ?: m.sentDate)?.time ?: 0L
                            found.add(Triple(f, m, d))
                        }
                    } finally {
                        runCatching { f.close(false) }
                    }
                }
                found.sortByDescending { it.third }
                val shown = found.take(cap)
                if (shown.isEmpty()) return "账号 ${acct.email} 里没找到符合条件的邮件"
                val more = if (found.size > cap) "\n（还有 ${found.size - cap} 封，下次再列）" else ""
                "邮件 ${shown.size} 封：\n" + shown.joinToString("\n\n") {
                    oneLine(acct, it.first, it.second)
                } + more
            } finally {
                runCatching { store.close() }
            }
        }.getOrElse {
            Log.w(TAG, "mail_list failed", it)
            "查邮件失败：${it.message ?: it.javaClass.simpleName}（可能是网络或服务器问题）"
        }
    }

    // ---------- mail_read ----------

    /**
     * 读一封全文（messageRef 来自 mail_list），并在服务器上标已读。
     * 读完把全文和附件清单都返回，调用方接着给用户做摘要。
     */
    fun readMail(ctx: Context, accountId: String, messageRef: String): String {
        val acct = resolveAccount(ctx, accountId)
            ?: return noAccountHint(ctx, accountId)
        val pw = MailStore.decryptPassword(acct.passwordEnc)
            ?: return decryptError(acct)
        val ref = parseRef(messageRef) ?: return "mail_read 需要 mail_list 返回的 messageRef"
        if (ref.first != acct.id) {
            return "这封邮件属于账号「${ref.first}」，不是当前账号「${acct.id}」；" +
                "换 accountId 再读"
        }
        return runCatching {
            val store = openStore(acct, pw)
            try {
                val folder = store.getFolder(ref.second)
                if (!folder.exists()) return "找不到文件夹「${ref.second}」"
                folder.open(Folder.READ_WRITE)
                try {
                    val uidFolder = folder as? UIDFolder
                        ?: return "这个文件夹不支持按编号取邮件"
                    val msg = uidFolder.getMessageByUID(ref.third)
                        ?: return "找不到这封邮件（可能已被删或已移走）"
                    msg.setFlag(Flags.Flag.SEEN, true)
                    val body = messageText(msg)
                    val atts = attachmentMeta(msg)
                    val sb = StringBuilder()
                    sb.append("主题：${msg.subject ?: "（无主题）"}\n")
                    sb.append("发件：${addrText(msg.from)}\n")
                    sb.append("收件：${addrText(msg.getRecipients(Message.RecipientType.TO))}\n")
                    val cc = addrText(msg.getRecipients(Message.RecipientType.CC))
                    if (cc.isNotBlank()) sb.append("抄送：$cc\n")
                    sb.append("时间：${fmtDate(msg.receivedDate ?: msg.sentDate)}\n")
                    if (atts.isNotEmpty()) sb.append("附件：${atts.joinToString("、")}\n")
                    sb.append("\n$body")
                    sb.toString()
                } finally {
                    runCatching { folder.close(false) }
                }
            } finally {
                runCatching { store.close() }
            }
        }.getOrElse {
            Log.w(TAG, "mail_read failed", it)
            "读邮件失败：${it.message ?: it.javaClass.simpleName}"
        }
    }

    // ---------- mail_send ----------

    /**
     * 直接发邮件（用户定的“直接发”，不走草稿）。新邮件、回复（replyToRef）、
     * 转发（forwardRef）三合一；attachments 是本机文件路径数组（JSON 数组
     * 或逗号分隔），文件不存在就如实失败。
     */
    fun sendMail(
        ctx: Context,
        accountId: String,
        to: String,
        cc: String,
        bcc: String,
        subject: String,
        body: String,
        replyToRef: String,
        forwardRef: String,
        attachments: JSONArray?,
    ): String {
        val acct = resolveAccount(ctx, accountId)
            ?: return noAccountHint(ctx, accountId)
        val pw = MailStore.decryptPassword(acct.passwordEnc)
            ?: return decryptError(acct)
        return runCatching {
            val session = Session.getInstance(smtpProps(acct))
            var orig: Message? = null
            var origFolder: Folder? = null
            var store: Store? = null
            val ref = parseRef(replyToRef.ifBlank { forwardRef })
            if (ref != null) {
                store = openStore(acct, pw)
                val folder = store.getFolder(ref.second)
                if (folder.exists()) {
                    folder.open(Folder.READ_ONLY)
                    origFolder = folder
                    orig = (folder as? UIDFolder)?.getMessageByUID(ref.third)
                }
            }
            try {
                val msg = MimeMessage(session)
                if (acct.alias.isNotBlank()) msg.setFrom(InternetAddress(acct.email, acct.alias))
                else msg.setFrom(InternetAddress(acct.email))
                val toAddrs = if (replyToRef.isNotBlank() && orig != null && to.isBlank()) {
                    orig.replyTo ?: orig.from
                } else {
                    InternetAddress.parse(to)
                }
                if (toAddrs == null || toAddrs.isEmpty()) return "mail_send 需要收件人"
                msg.setRecipients(Message.RecipientType.TO, toAddrs)
                if (cc.isNotBlank()) msg.setRecipients(Message.RecipientType.CC, InternetAddress.parse(cc))
                if (bcc.isNotBlank()) msg.setRecipients(Message.RecipientType.BCC, InternetAddress.parse(bcc))
                val origSubject = orig?.subject ?: ""
                val subj = when {
                    subject.isNotBlank() -> subject
                    replyToRef.isNotBlank() && orig != null -> "Re: $origSubject"
                    forwardRef.isNotBlank() && orig != null -> "Fwd: $origSubject"
                    else -> ""
                }
                msg.subject = subj
                if (orig != null) {
                    val mid = orig.getHeader("Message-ID")?.firstOrNull()
                    if (replyToRef.isNotBlank() && mid != null) {
                        msg.setHeader("In-Reply-To", mid)
                        val refs = orig.getHeader("References")?.firstOrNull()
                        msg.setHeader("References", if (refs.isNullOrBlank()) mid else "$refs $mid")
                    }
                }
                val fullBody = StringBuilder(body)
                if (orig != null) {
                    val origText = messageText(orig).take(5000)
                    val head = if (replyToRef.isNotBlank()) "\n\n----- 原邮件 -----\n" else "\n\n----- 转发的邮件 -----\n"
                    fullBody.append(head)
                        .append("发件：${addrText(orig.from)}；时间：${fmtDate(orig.receivedDate ?: orig.sentDate)}\n")
                        .append("主题：$origSubject\n\n")
                        .append(origText)
                }
                val files = parseAttachments(attachments)
                for (path in files) {
                    if (!File(path).exists()) return "附件不存在：$path，邮件没发"
                }
                if (files.isEmpty()) {
                    msg.setText(fullBody.toString(), "UTF-8")
                } else {
                    val mp = MimeMultipart()
                    val textPart = MimeBodyPart().apply { setText(fullBody.toString(), "UTF-8") }
                    mp.addBodyPart(textPart)
                    for (path in files) {
                        val file = File(path)
                        val att = MimeBodyPart().apply {
                            attachFile(file)
                            fileName = MimeUtility.encodeText(file.name)
                        }
                        mp.addBodyPart(att)
                    }
                    msg.setContent(mp)
                }
                msg.sentDate = Date()
                val transport = session.getTransport("smtp")
                try {
                    transport.connect(acct.smtpHost, acct.smtpPort, acct.username, pw)
                    // allRecipients 是 Java 的 Address[]（平台类型）：toTypedArray()
                    // 推出来带 out 投影，过不了 sendMessage 的 Array<Address>
                    // 参数；直接按尺寸建真正的 Array<Address>。没有收件人时
                    // sendMessage 会抛错，提前如实返回。
                    val recipients = ArrayList<Address>()
                    msg.allRecipients?.forEach { recipients.add(it) }
                    if (recipients.isEmpty()) return "mail_send 需要收件人"
                    val arr = Array<Address>(recipients.size) { i -> recipients[i] }
                    transport.sendMessage(msg, arr)
                } finally {
                    runCatching { transport.close() }
                }
                "邮件已发给 ${addrText(toAddrs)}" +
                    (if (subj.isNotBlank()) "，主题「$subj」" else "") +
                    if (files.isNotEmpty()) "，带 ${files.size} 个附件" else ""
            } finally {
                runCatching { origFolder?.close(false) }
                runCatching { store?.close() }
            }
        }.getOrElse {
            Log.w(TAG, "mail_send failed", it)
            "发邮件失败：${it.message ?: it.javaClass.simpleName}（请核对收件人地址和账号）"
        }
    }

    // ---------- mail_delete ----------

    /**
     * 删邮件：默认移到垃圾箱（目录原话：最多 20 封，messageRefs 逗号分隔
     * 或 JSON 数组）；只有用户明确说了“彻底删除”才 permanent=true 真删。
     * 找不到垃圾箱时不删，如实报。
     */
    fun deleteMail(
        ctx: Context,
        accountId: String,
        messageRefs: String,
        permanent: Boolean,
    ): String {
        val acct = resolveAccount(ctx, accountId)
            ?: return noAccountHint(ctx, accountId)
        val pw = MailStore.decryptPassword(acct.passwordEnc)
            ?: return decryptError(acct)
        val refs = parseRefList(messageRefs)
        if (refs.isEmpty()) return "mail_delete 需要 mail_list 返回的 messageRef（最多 20 封）"
        if (refs.size > 20) return "一次最多删 20 封，你给了 ${refs.size} 封"
        // ref 里带的账号必须就是当前账号，别把别的账号的邮件删了。
        val foreign = refs.filter { it.first != acct.id }
        val own = refs.filter { it.first == acct.id }
        if (own.isEmpty()) {
            return "这些邮件属于账号「${foreign.firstOrNull()?.first}」，不是当前账号「${acct.id}」；换 accountId 再删"
        }
        return runCatching {
            val store = openStore(acct, pw)
            try {
                // 垃圾箱只找一次：找不到就整批不动，别出现“前面移了、后面没处移”。
                val trash = if (permanent) null else trashFolder(store)
                if (!permanent && (trash == null || !trash.exists())) {
                    return "没找到垃圾箱文件夹，邮件一封没删；明确说“彻底删除”才能直接删"
                }
                val byFolder = own.groupBy { it.second }
                var moved = 0
                var deleted = 0
                val missing = ArrayList<String>()
                for ((folderName, group) in byFolder) {
                    val folder = store.getFolder(folderName)
                    if (!folder.exists()) {
                        missing.addAll(group.map { it.first })
                        continue
                    }
                    folder.open(Folder.READ_WRITE)
                    try {
                        val uidFolder = folder as? UIDFolder ?: continue
                        val msgs = group.mapNotNull { uidFolder.getMessageByUID(it.third) }
                        if (msgs.size < group.size) {
                            missing.addAll(group.filter {
                                uidFolder.getMessageByUID(it.third) == null
                            }.map { it.first })
                        }
                        if (msgs.isEmpty()) continue
                        if (permanent) {
                            msgs.forEach { it.setFlag(Flags.Flag.DELETED, true) }
                            deleted += msgs.size
                        } else {
                            folder.copyMessages(msgs.toTypedArray(), trash!!)
                            msgs.forEach { it.setFlag(Flags.Flag.DELETED, true) }
                            moved += msgs.size
                        }
                    } finally {
                        // close(true) 把标了 DELETED 的清掉（移走的原地也清掉）。
                        runCatching { folder.close(true) }
                    }
                }
                val tail = buildString {
                    if (missing.isNotEmpty()) append("；没找到 ${missing.size} 封（可能已被删）")
                    if (foreign.isNotEmpty()) append("；${foreign.size} 封属于别的账号，没动")
                }
                when {
                    moved > 0 -> "已把 $moved 封邮件移到垃圾箱$tail"
                    deleted > 0 -> "已彻底删除 $deleted 封邮件$tail"
                    else -> "没有邮件被删$tail"
                }
            } finally {
                runCatching { store.close() }
            }
        }.getOrElse {
            Log.w(TAG, "mail_delete failed", it)
            "删邮件失败：${it.message ?: it.javaClass.simpleName}"
        }
    }

    // ---- messageRef 解析 -------------------------------------------------

    /** "账号id|文件夹全名|UID"；文件夹名本身不含 |，直接按 | 切三段。 */
    private fun parseRef(raw: String): Triple<String, String, Long>? {
        val parts = raw.trim().split("|")
        if (parts.size != 3) return null
        val uid = parts[2].toLongOrNull() ?: return null
        return Triple(parts[0], parts[1], uid)
    }

    /** 逗号分隔的多个 ref；也接受 JSON 数组字符串。 */
    private fun parseRefList(raw: String): List<Triple<String, String, Long>> {
        val t = raw.trim()
        if (t.isEmpty()) return emptyList()
        val items = ArrayList<String>()
        if (t.startsWith("[")) {
            runCatching {
                val arr = JSONArray(t)
                for (i in 0 until arr.length()) items.add(arr.optString(i))
            }
        } else {
            items.addAll(t.split(",").map { it.trim() }.filter { it.isNotEmpty() })
        }
        return items.mapNotNull { parseRef(it) }
    }

    /** attachments：JSON 数组（字符串路径或 {path} 对象），或逗号分隔的路径串。 */
    private fun parseAttachments(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val v = arr.opt(i) ?: continue
            when (v) {
                is String -> out.addAll(v.split(",").map { it.trim() }.filter { it.isNotEmpty() })
                is JSONObject -> v.optString("path").trim().takeIf { it.isNotEmpty() }?.let { out.add(it) }
            }
        }
        return out
    }
}
