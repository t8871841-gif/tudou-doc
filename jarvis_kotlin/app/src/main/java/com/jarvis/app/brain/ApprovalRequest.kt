package com.jarvis.app.brain

import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 显示方式一批（FoneClaw 确认卡 1:1）：一张审批确认卡对应一次 ASK 工具调用。
 *
 * 流程：模型调了一个 ASK 档工具 → [LocalBrain] 在分发之前建一个这个请求，
 * 经 [onApprovalRequest] 递给界面（MainActivity 在对话里插卡：工具动作 +
 * 模型叫的名字 + 风险 + 脱敏后的参数，同意/拒绝两个钮）→ 大脑在循环线程上
 * 等用户点按（[awaitDecision]），点了才分发。分发器门口的 DENY 硬拦不动，
 * LOW 自动放行也不动——卡只管 ASK 那一档。
 *
 * 等待是可中断的：[awaitDecision] 每 200ms 醒一次，看这一轮是不是已经被
 * 取消（新话进来、点■、stop），不会卡满整个超时；stop() 关线程池时中断
 * 也当取消处理。超时、取消、界面没接手时工具都不跑，模型从 tool 消息里
 * 读到原因、如实回话。
 *
 * 第一次决议生效：用户连点、超时与取消同时到时只有一个结果进大脑；
 * 卡片方用 [onResolved] 知道是哪一个、把卡标成已决。
 */
class ApprovalRequest(
    val method: String,
    /** 对话里显示的工具动作，如“发短信”。 */
    val title: String,
    /** 模型调工具用的名字，如 send_sms；卡上小字给用户对上号。 */
    val toolName: String,
    /** 风险中文，如“对外生效”。 */
    val riskLabel: String,
    /** 脱敏后的参数摘要，绝不含密码/密钥原文。 */
    val paramsSummary: String,
) {
    enum class Outcome { APPROVED, DENIED, TIMEOUT, CANCELLED }

    private val latch = CountDownLatch(1)
    private val outcomeRef = AtomicReference<Outcome?>(null)

    /** 卡片方在决议落定时设置：第一次生效，回调里把卡标成已决。 */
    var onResolved: ((Outcome) -> Unit)? = null

    val outcome: Outcome? get() = outcomeRef.get()
    val isResolved: Boolean get() = outcomeRef.get() != null

    /** 用户在卡上点“同意”。 */
    fun approve(): Boolean = resolve(Outcome.APPROVED)

    /** 用户在卡上点“拒绝”。 */
    fun deny(): Boolean = resolve(Outcome.DENIED)

    fun resolve(o: Outcome): Boolean {
        if (!outcomeRef.compareAndSet(null, o)) return false
        latch.countDown()
        onResolved?.invoke(o)
        return true
    }

    /**
     * 大脑等用户点按。超时或这一轮被取消时自己落一个决议再返回，调用方
     * 按返回值决定跑不跑工具——工具没跑，原因写进给模型的 tool 消息。
     */
    fun awaitDecision(isCancelled: () -> Boolean, timeoutMs: Long): Outcome {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                resolve(Outcome.TIMEOUT)
                return Outcome.TIMEOUT
            }
            if (isCancelled()) {
                resolve(Outcome.CANCELLED)
                return Outcome.CANCELLED
            }
            try {
                if (latch.await(minOf(remaining, 200L), TimeUnit.MILLISECONDS)) {
                    return outcomeRef.get() ?: Outcome.CANCELLED
                }
            } catch (_: InterruptedException) {
                // stop() 关线程池会中断这里：当成取消，不抛出去。
                resolve(Outcome.CANCELLED)
                return Outcome.CANCELLED
            }
        }
    }

    companion object {
        /** 用户点确认卡时最长等多久：人在看手机时够点一下；不在看时到点就走，不拖住这一轮。 */
        const val TIMEOUT_MS = 120_000L

        private val SENSITIVE_KEYS = listOf(
            "password", "passwd", "pwd", "secret", "token",
            "apikey", "api_key", "api-key", "credential", "auth",
        )

        /**
         * 参数摘要：只列键和截断后的值。密码/密钥类一律打码（值里哪怕只有一个
         * 字符也不露）；短信/邮件正文这类长值只留前 30 字。空参数返回 ""，
         * 卡上不显示这一行。
         *
         * 注意 "key" 不在脱敏词里：sms_list 的 keyword 含 key、只是搜索词，
         * 按 key 打码会把正常参数也遮掉。
         */
        fun summarizeParams(params: JSONObject?): String {
            if (params == null || params.length() == 0) return ""
            val sb = StringBuilder()
            val keys = params.keys()
            var shown = 0
            while (keys.hasNext() && shown < 4) {
                val k = keys.next()
                val raw = params.opt(k)?.toString().orEmpty()
                val v = when {
                    SENSITIVE_KEYS.any { k.lowercase().contains(it) } -> "••••••"
                    raw.length > 30 -> raw.take(30) + "…"
                    else -> raw
                }
                if (v.isEmpty()) continue
                if (sb.isNotEmpty()) sb.append(" · ")
                sb.append(k).append("=").append(v)
                shown++
            }
            if (params.length() > shown) sb.append(" · …")
            return sb.toString()
        }
    }
}
