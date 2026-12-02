package com.jarvis.app.command

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import javax.crypto.KeyGenerator

/**
 * 第 113 批：邮件账号的存取（FoneClaw mail_account_* 工具的本地存储）。
 *
 * 目录模型：账号存在本机，mail_list / mail_read / mail_send / mail_delete
 * 按 accountId 取账号；accountId 为空时用唯一账号或默认账号。
 *
 * 存法：SharedPreferences（mail_accounts）里一个 JSON 数组，每账号一个
 * 对象；密码不存明文——用 AndroidKeyStore 里的 AES-GCM 钥匙加密后存
 * base64(iv || 密文)，与 Notebook / Vault 同款构造（见
 * brain/Notebook.kt 的 crypto 一节），钥匙别名单独一个（jarvis_mail_key），
 * 不与笔记本共用。API Key 那种明文存 SharedPreferences 的做法这里不用。
 * 恢复备份或清空 Keystore 后密码解不开：如实报“请重新保存账号”，不静默
 * 当成没配账号。
 *
 * 只走 IMAP/SMTP，不做 POP3（目录里 POP3 的那些特殊行为——只读收件箱、
 * 不能按已读过滤——Jarvis 不实现，账号保存时也不接受 POP3）。
 */
object MailStore {

    private const val TAG = "MailStore"
    private const val PREFS = "mail_accounts"
    private const val KEY_ACCOUNTS = "accounts_json"
    private const val KEY_ALIAS = "jarvis_mail_key"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12

    data class MailAccount(
        /** 账号 id：就是小写后的邮箱，一个邮箱只存一个账号。 */
        val id: String,
        val email: String,
        val alias: String,
        val imapHost: String,
        val imapPort: Int,
        val imapSsl: Boolean,
        val smtpHost: String,
        val smtpPort: Int,
        /** true = SMTP 直连 SSL（465）；false = STARTTLS（587）。 */
        val smtpSsl: Boolean,
        val username: String,
        /** 加密后的密码（base64(iv || 密文））；明文密码永不落盘。 */
        val passwordEnc: String,
        val isDefault: Boolean,
    )

    // ---- Gmail 预设（目录原话：mail_account_list 对 Gmail 查询无匹配时，
    // 返回的 providerSetupGuide 里就是这套完整的非密文字段，原样带进 save，
    // 只问用户要应用专用密码）。163/QQ 等没有这种固定预设，必须用户给全。 ----
    data class ServerPreset(
        val imapHost: String, val imapPort: Int, val imapSsl: Boolean,
        val smtpHost: String, val smtpPort: Int, val smtpSsl: Boolean,
    )

    val GMAIL_PRESET = ServerPreset(
        imapHost = "imap.gmail.com", imapPort = 993, imapSsl = true,
        smtpHost = "smtp.gmail.com", smtpPort = 587, smtpSsl = false,
    )

    fun presetFor(email: String): ServerPreset? =
        if (email.trim().lowercase().endsWith("@gmail.com") ||
            email.trim().lowercase().endsWith("@googlemail.com")
        ) GMAIL_PRESET else null

    // ---- 加密（与 Notebook 同款构造） -----------------------------------

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    fun encryptPassword(plain: String): String? = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, secretKey())
        val body = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(c.iv + body, Base64.NO_WRAP)
    }.getOrNull()

    fun decryptPassword(blob: String): String? = runCatching {
        val raw = Base64.decode(blob, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(
            Cipher.DECRYPT_MODE,
            secretKey(),
            GCMParameterSpec(GCM_TAG_BITS, raw, 0, IV_BYTES),
        )
        String(c.doFinal(raw, IV_BYTES, raw.size - IV_BYTES), Charsets.UTF_8)
    }.getOrElse {
        Log.e(TAG, "mail password decrypt failed — re-save the account", it)
        null
    }

    // ---- 存取 ----------------------------------------------------------

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun listAccounts(ctx: Context): List<MailAccount> {
        val raw = prefs(ctx).getString(KEY_ACCOUNTS, null) ?: return emptyList()
        val out = ArrayList<MailAccount>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    MailAccount(
                        id = o.optString("id"),
                        email = o.optString("email"),
                        alias = o.optString("alias"),
                        imapHost = o.optString("imapHost"),
                        imapPort = o.optInt("imapPort", 993),
                        imapSsl = o.optBoolean("imapSsl", true),
                        smtpHost = o.optString("smtpHost"),
                        smtpPort = o.optInt("smtpPort", 587),
                        smtpSsl = o.optBoolean("smtpSsl", false),
                        username = o.optString("username"),
                        passwordEnc = o.optString("passwordEnc"),
                        isDefault = o.optBoolean("isDefault", false),
                    )
                )
            }
        }.onFailure { Log.w(TAG, "mail accounts json unreadable", it) }
        return out
    }

    fun saveAccount(ctx: Context, account: MailAccount) {
        val kept = listAccounts(ctx).filter { it.id != account.id }.toMutableList()
        // 第一个账号自动成默认；调用方显式 isDefault=true 时把别的默认清掉。
        val fixed = if (kept.isEmpty() && !account.isDefault) {
            kept.add(account.copy(isDefault = true))
            kept
        } else {
            if (account.isDefault) {
                kept.replaceAll { it.copy(isDefault = false) }
            }
            kept.add(account)
            kept
        }
        val arr = JSONArray()
        for (a in fixed) {
            arr.put(
                JSONObject()
                    .put("id", a.id)
                    .put("email", a.email)
                    .put("alias", a.alias)
                    .put("imapHost", a.imapHost)
                    .put("imapPort", a.imapPort)
                    .put("imapSsl", a.imapSsl)
                    .put("smtpHost", a.smtpHost)
                    .put("smtpPort", a.smtpPort)
                    .put("smtpSsl", a.smtpSsl)
                    .put("username", a.username)
                    .put("passwordEnc", a.passwordEnc)
                    .put("isDefault", a.isDefault)
            )
        }
        prefs(ctx).edit().putString(KEY_ACCOUNTS, arr.toString()).apply()
    }

    /**
     * 按 accountId 取账号（目录原话）：空 = 唯一账号或默认账号；非空先按
     * id、再按邮箱、再按别名找。找不到时返回 null，调用方按“没配账号”报。
     */
    fun resolve(ctx: Context, accountId: String): MailAccount? {
        val all = listAccounts(ctx)
        if (all.isEmpty()) return null
        val q = accountId.trim()
        if (q.isEmpty()) {
            if (all.size == 1) return all[0]
            return all.firstOrNull { it.isDefault }
        }
        all.firstOrNull { it.id == q }?.let { return it }
        all.firstOrNull { it.email.equals(q, ignoreCase = true) }?.let { return it }
        all.firstOrNull { it.alias.isNotBlank() && it.alias == q }?.let { return it }
        // 模糊：别名或邮箱包含查询串（目录的匹配优先级最后一位）。
        return all.firstOrNull {
            it.alias.contains(q, ignoreCase = true) || it.email.contains(q, ignoreCase = true)
        }
    }
}
