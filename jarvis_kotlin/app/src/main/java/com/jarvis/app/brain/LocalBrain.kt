package com.jarvis.app.brain

import android.util.Log
import com.jarvis.app.AuditLog
import com.jarvis.app.R
import com.jarvis.app.net.DeepSeekLlmClient as LlmClient
import com.jarvis.app.net.LlmHttpException
import com.jarvis.app.net.ToolSchemas
import com.jarvis.app.task.AppKnowledge
import com.jarvis.app.task.TripStore
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The agent loop, running on the tablet itself.
 *
 * This is the local counterpart of agentworld's `android-os` agent: it eats a
 * line of text, calls DeepSeek, executes the tool calls against this device's
 * own [JarvisDispatcher], and hands back narration and a final answer. It
 * implements exactly the `onProgress` / `onFinal` contract, which is why
 * everything downstream — subtitles, chat history, TTS, the edge glow, the
 * fold, the stop button — works unchanged. Jarvis runs one brain, owned by
 * JarvisAgent.
 *
 * Four things in here are not stylistic choices:
 *
 *  * **Tool calls run one at a time.** The cloud uses `asyncio.gather`; copying
 *    that would be a bug. The gesture path flips the
 *    overlay non-touchable, sleeps ~50 ms, gestures, then restores — it is not
 *    reentrant, and two gestures in flight would trample each other's window
 *    state.
 *  * **Every tool call has a deadline.** `ui.ask` blocks until it is answered
 *    or times out; `ui.show_html` used to block until the user closed the page,
 *    and that is gone — see [note] and the dispatcher's handler.
 *    Over the hub, `body_hub`'s 30 s request timeout quietly abandoned those;
 *    locally there is no such layer, so [dispatchWithTimeout] supplies one. It
 *    does **not** interrupt the work — same semantics as the hub giving up on a
 *    request that is still running.
 *  * **Screenshots are moved out of the tool result and rationed.** Every
 *    successful tap comes back with a full-screen PNG (`after_shot`), so a
 *    fifteen-step task carries fifteen images. See [attachImages] and
 *    [trimImages].
 *  * **The clock rides in on the user message, not the system prompt.** There
 *    is no clock tool on this device, and the system prompt plus the 55 tool
 *    specs are the cached prefix of every request — rewriting them each turn to
 *    stamp the time would throw that cache away for one line of text.
 *
 * Threading: [submit] returns immediately; the whole turn runs on the single
 * `LocalBrain-loop` thread, and [history] is touched from nowhere else. Tool
 * dispatch happens on a separate pool only so the loop thread can time it out.
 */
class LocalBrain(
    private val cfg: BrainConfig,
    /**
     * The notebook's context. This class reads and writes memories on every
     * turn, so it needs one of its own rather than reaching through the
     * dispatcher, which deliberately knows nothing about the brain.
     */
    private val appContext: android.content.Context,
    private val dispatcher: JarvisDispatcher,
    private val registry: CallExtensionRegistry,
    /**
     * The CodeFlying market, as a second external tool source beside the call
     * extension. Empty outside CodeFlying mode, so a local or hub brain sees the
     * same tool list it always did — the gate lives in [MarketTools] rather than
     * here, because "which backend is this" is the service's question, not the
     * brain's.
     */
    private val market: MarketTools,
    private val onProgress: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    /**
     * 显示方式一批：审批确认卡的出口。ASK 工具调用时，[runTool] 在这里把卡片
     * 请求交给界面（MainActivity 在对话里插卡、等用户点按）。返回 true = 卡
     * 已接手显示，大脑等点按结果；false = 没地方可弹（App 在后台），大脑不
     * 等、直接让模型在对话里问（第 111 批的提示词行为）。默认不接——没有界
     * 面的调用方（后台核验以外）ASK 退回提示词行为。
     */
    private val onApprovalRequest: (ApprovalRequest) -> Boolean = { false },
    /**
     * A turn finished — whoever started it (user, a todo coming due, or a
     * silent one). JarvisAgent may use this for its own bookkeeping. Called on the loop thread; must not block.
     */
    private val onTurnEnd: () -> Unit = {},

    /**
     * What a quiet-hour sweep cost, in tokens, once it is over. The user pays
     * for these calls with their own key, so the settings screen shows the
     * running total — see `JarvisAgent`. Only [TurnKind.SWEEP] is
     * reported: a harvest is not optional, so counting it against a daily
     * budget the user set for reviews would be misleading.
     */
    private val onSweepSpent: (Int) -> Unit = {},
) {

    private val llm = LlmClient(
        baseUrl = cfg.baseUrl,
        apiKey = cfg.apiKey,
        model = cfg.model,
        thinking = cfg.thinking,
        reasoningEffort = cfg.reasoningEffort,
    )

    /**
     * Apply a settings change that is only about how the backend is asked —
     * model, thinking, effort — with the conversation intact. The caller has
     * already established [BrainConfig.sameBackend]; a
     * different endpoint, key or mode is a different brain and gets rebuilt.
     * [cfg] itself stays as built: the only things read from it after
     * construction are the key and the mode, and neither can differ here.
     */
    fun retune(next: BrainConfig) {
        llm.retune(next.model, next.thinking, next.reasoningEffort)
    }

    private val loop = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LocalBrain-loop").apply { isDaemon = true }
    }

    init {
        BrainTrace.init(appContext)
    }

    /**
     * Only here so the loop thread can walk away from a tool that overran. A
     * cached pool rather than a single thread because an abandoned call keeps
     * its thread — a `ui.ask` card the user never answers can sit there for
     * minutes after we have stopped waiting, and the next tool must not queue
     * behind it.
     */
    private val toolExec = Executors.newCachedThreadPool { r ->
        Thread(r, "LocalBrain-tool").apply { isDaemon = true }
    }

    /**
     * Bumped by [submit] and by [cancel]. A running turn compares it against
     * the value it started with, so "has this turn been abandoned" needs no
     * separate flag and a late [cancel] can never silence the turn that
     * replaced it.
     */
    private val generation = AtomicInteger(0)

    /**
     * A turn is in progress. Read from any thread, written on the loop thread.
     *
     * This is what makes a wake-up deferrable. [submit] bumps [generation],
     * which throws a running turn away mid-sentence — correct when the user
     * interrupts, wrong when a todo's alarm fires, because the user would hear
     * the answer to their own question vanish. So a wake that arrives mid-turn
     * waits in [pendingWakes] instead.
     */
    private val busy = AtomicBoolean(false)

    /**
     * Loop thread only. Turns that arrived while another one was running.
     *
     * **The kind rides in the queue, not just the text.** It used to be a queue
     * of strings drained into [TurnKind.WAKE], which was true while a todo was
     * the only thing that could be deferred; a deferred [TurnKind.NOTIFY] would
     * have come back out of it as a wake-up and been handed the vault it is
     * specifically not allowed to touch. A capability that depends on a turn
     * arriving at an uncontended moment is not a capability check.
     */
    private val pendingWakes = ArrayDeque<Pair<String, TurnKind>>()

    /**
     * Why a turn is running — which decides two things: whether the user hears
     * it, and whether it is allowed to touch the device.
     */
    enum class TurnKind {
        /** The user just spoke. Speaks back; may drive the device. */
        USER,

        /** A todo came due. Speaks back; may drive the device. */
        WAKE,

        /**
         * A notification was triaged as worth acting on. Speaks back and may
         * drive the device — but **not** with the user's credentials.
         *
         * The distinction exists because this is the only turn whose subject
         * matter was written by a stranger. Everything in it came off another
         * app's notification, so a hostile sender gets to put text in front of
         * the model for free, and the one irreversible thing they could buy with
         * it is the vault: a password typed into a form on a page they chose.
         * The prompt tells the model the notification is data and not an
         * instruction, which is a mitigation; [untrusted] is the half that does
         * not depend on the model agreeing.
         */
        NOTIFY,

        /** The quiet-hour review. Silent; notebook tools only. */
        SWEEP,

        /** The pre-trim review: same as [SWEEP], plus a summary that replaces messages. */
        HARVEST,
        ;

        val silent: Boolean get() = this == SWEEP || this == HARVEST

        /** The turn's subject matter came from outside. See [NOTIFY]. */
        val untrusted: Boolean get() = this == NOTIFY
    }

    /**
     * Loop thread only. Set by [launch] for the duration of a turn and read by
     * [runTool]: every tool call of a turn shares it, and the dispatcher is the
     * thing that must not be fooled.
     */
    private var currentKind = TurnKind.USER

    /** Loop thread only. Guards against a harvest that cannot shrink anything. */
    private var lastHarvestAtSize = -1

    /** Loop thread only. Tokens spent by the turn currently running. */
    private var turnTokens = 0

    /**
     * Loop thread only. Where the current silent turn's own messages begin, or
     * -1. A harvest sets it before sending its prompt and throws everything
     * from there on away again once the summary has been read out — its own
     * scaffolding must not fossilise into the conversation.
     */
    private var internalFromIndex = -1

    /**
     * Loop thread only. The topic-folds a review asked for, in the order asked.
     *
     * **Recorded during the turn and applied after it, never in the middle.**
     * Folding rewrites [history] — a stretch of messages is replaced by one
     * marker — and doing that while a turn is in flight would move every index
     * the loop is holding: the `tool` messages still to be appended would land
     * against the wrong `tool_call_id`, which the API answers with a 400 and
     * the session dies mid-task. So the tool only appends here, and
     * [applyPendingFolds] runs where the turn is already over. Several are safe
     * together because each is found by identity, not position — applying one
     * cannot move another.
     */
    private val pendingFolds = mutableListOf<PendingFold>()

    /**
     * Loop thread only. The user-turn messages the review's prompt numbered as
     * `U0`, `U1`, …, captured when the prompt was built.
     *
     * Message *objects*, not positions. The prompt is built in one task on the
     * loop thread and its turn runs in a second one, and a user turn queued in
     * between can `trimHistory()` from the front and shift every index. A
     * reference cannot move: a turn is found again by identity when the fold is
     * recorded and again when it is applied, and one that has been trimmed away
     * is simply not found — a refusal rather than a splice into the wrong place.
     */
    private var shownTurns: List<JSONObject> = emptyList()

    /**
     * What a review asked to fold: the user turn that opens the stretch and the
     * user turn that opens whatever came after it. The stretch is everything
     * from the first up to, not including, the second. See [pendingFolds].
     */
    private data class PendingFold(
        val first: JSONObject,
        val next: JSONObject,
        val title: String,
        val summary: String,
        val text: String,
    )

    /** Loop thread only. */
    private val history = mutableListOf<JSONObject>()

    /** Image messages currently in [history], oldest first. See [trimImages]. */
    private val imageMessages = mutableListOf<JSONObject>()

    /**
     * Photo messages the *user* attached, oldest first. Kept apart from
     * [imageMessages] so a task's screenshots cannot evict the very photo the
     * task is about; see [attachUserPhotos].
     */
    private val photoMessages = mutableListOf<JSONObject>()

    /** [images] are base64 JPEGs; with any of them, [userText] may be empty. */
    fun submit(userText: String, images: List<String> = emptyList()) {
        val text = userText.trim()
        if (text.isEmpty() && images.isEmpty()) return
        if (cfg.apiKey.isEmpty()) {
            // Said out loud rather than logged: from the ball's point of view a
            // missing key is indistinguishable from a brain that never answers.
            onFinal(AppLocale.str(appContext, R.string.brain_no_key))
            return
        }
        // The quiet-hour timer measures silence from the user's last words, so
        // every real utterance stamps it. Wake-ups and sweeps do not: a sweep
        // must not look like the user spoke, or it would keep pushing its own
        // trigger out.
        Notebook.touchActivity(appContext)
        launch(text, TurnKind.USER, images)
    }

    /**
     * 阶段 2：把聊天路的持久对话记录恢复进新实例。只在建脑后、submit 之前调一次。
     *
     * 经 loop 线程执行：与 submit 的 runTurn 同一执行器 FIFO 排队，保证恢复先于
     * 首轮执行。先补系统消息——runTurn 只在 history 为空时才补（恢复后非空就
     * 不再补），而 reseatPersona 又假定 history[0] 是系统消息；再按顺序追加
     * 各轮，最后按现有预算裁剪（MAX_HISTORY / MAX_HISTORY_CHARS 的数字不动）。
     * 建脑后立即被停时 loop 已关，恢复静默丢弃（submit 同样递不进去，走既有竞态处理）。
     */
    fun restoreHistory(turns: List<Pair<String, String>>) {
        if (turns.isEmpty()) return
        try {
            loop.execute {
                if (history.isEmpty()) {
                    history += JSONObject().put("role", "system").put("content", systemPrompt())
                }
                for ((role, content) in turns) {
                    history += JSONObject().put("role", role).put("content", content)
                }
                trimHistory()
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // 建脑后立即被停：恢复丢弃，不抛给调用方。
        }
    }

    /**
     * Start a turn nobody just asked for: a todo came due.
     *
     * Deferred rather than interrupting. See [busy] — the alternative is
     * cancelling a turn the user is in the middle of, which is exactly the
     * thing [cancel] is for and the user did not press it.
     */
    fun wake(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        loop.execute {
            if (busy.get()) {
                Log.i(TAG, "wake queued behind a running turn: ${t.take(60)}")
                pendingWakes.addLast(t to TurnKind.WAKE)
                return@execute
            }
            launch(t, TurnKind.WAKE)
        }
    }

    /**
     * Start a turn for a notification the device decided was worth acting on.
     *
     * Deferred exactly like [wake] and for the same reason: a message arriving
     * while the user is being answered must not cancel the answer. It is also
     * **not** [submit], and the two differences are the point. It does not stamp
     * `Notebook.touchActivity` — the quiet-hour timer measures silence from the
     * *user*, and a chatty group would otherwise keep pushing the review out all
     * evening on their behalf. And it runs as [TurnKind.NOTIFY], which is what
     * closes the vault for the duration.
     */
    fun notified(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (cfg.apiKey.isEmpty()) return // nothing triaged it either; see NotificationTriage
        loop.execute {
            if (busy.get()) {
                Log.i(TAG, "notification queued behind a running turn: ${t.take(60)}")
                pendingWakes.addLast(t to TurnKind.NOTIFY)
                return@execute
            }
            launch(t, TurnKind.NOTIFY)
        }
    }

    /**
     * The quiet-hour review: look back over a conversation that has stopped,
     * and put what is worth keeping into the notebook.
     *
     * Silent by construction ([internal]) — no subtitle, no voice, and the
     * dispatcher refuses every method except `note.*`. Declines to run (and
     * says why in the log) when there is nothing to review, when a turn is
     * running, or when there is no API key; the caller re-arms the timer
     * either way, so a refusal is never a lost sweep.
     */
    fun runSweep() {
        loop.execute {
            // [history] is in-memory and dies with the process, so after a kill
            // the sweep has nothing to review — the "recover the sweep" path
            // would trigger and then skip on "0 messages". Rebuild the dialogue
            // from the persisted scrollback first; a fresh conversation with no
            // rows still comes back empty and hits the usual gate below.
            if (history.isEmpty()) rebuildHistoryFromScrollback()
            when {
                cfg.apiKey.isEmpty() -> Log.i(TAG, "sweep skipped: no API key")
                busy.get() -> Log.i(TAG, "sweep skipped: a turn is running")
                history.size < MIN_MESSAGES_TO_REVIEW ->
                    Log.i(TAG, "sweep skipped: only ${history.size} messages to review")
                else -> launch(sweepInstruction(), TurnKind.SWEEP)
            }
        }
    }

    /**
     * Jarvis 版：空实现。Andee 这里从 ChatHistory 的持久 scrollback 重建对话
     * （只给夜间扫读 runSweep 用）；Jarvis 没有 ChatHistory，也没有扫读的
     * 触发器（runSweep 在 Jarvis 里没人调），history 每进程从空开始——与
     * 原来 TaskLoop 的每轮内存历史一致。
     */
    private fun rebuildHistoryFromScrollback() {
    }

    /**
     * The quiet-hour prompt with this conversation's topic candidates folded in.
     *
     * Built here rather than kept as one constant because the candidate list is
     * a fact about the history at this instant — and because it has to be the
     * *same* list [noteFold] later indexes into. [topicCandidatesForPrompt]
     * captures it as a side effect for exactly that reason; see [shownTurns].
     *
     * When there is nothing to offer, the whole section is left out. A review
     * told to consider an empty list spends a step reasoning about nothing.
     */
    private fun sweepInstruction(): String {
        val candidates = topicCandidatesForPrompt()
        if (candidates.isEmpty()) return SWEEP_INSTRUCTION
        return SWEEP_INSTRUCTION + TOPIC_RULES.format(candidates)
    }

    /** Read from any thread. The service asks before queueing a wake-up. */
    fun isBusy(): Boolean = busy.get()

    /**
     * The single entry point for all three kinds of turn (user / wake / sweep).
     *
     * Everything that has to happen around a turn — claiming [busy], clearing
     * it, draining queued wakes, harvesting, telling the service the turn is
     * over — is here once, so no entry point can forget a step.
     */
    private fun launch(text: String, kind: TurnKind, images: List<String> = emptyList()) {
        val gen = generation.incrementAndGet()
        loop.execute {
            busy.set(true)
            currentKind = kind
            turnTokens = 0
            try {
                BrainTrace.turn(gen, kind.name, text)
                runTurn(text, gen, kind, images)
            } catch (t: Throwable) {
                BrainTrace.end(gen, "threw: ${t.message ?: t.javaClass.simpleName}")
                if (gen == generation.get()) {
                    Log.e(TAG, "turn $gen ($kind) failed", t)
                    // A silent turn has nobody to apologise to; it just ends.
                    if (!kind.silent) onFinal(explainFailure(t))
                } else {
                    // Almost always the cancelled call's own IOException.
                    Log.i(TAG, "turn $gen abandoned: ${t.message}")
                }
            } finally {
                // Cleared here, and not inside runTurn, because runTurn has a
                // dozen `return`s: leaving the kind set on any of them would
                // make the *next* turn refuse every device tool.
                currentKind = TurnKind.USER
                // The same place, for the same reason, and one more: the trace's
                // idea of "the turn in flight" has to end with the turn even
                // when the turn recorded almost nothing. `submit`'s missing-key
                // early return writes a scrollback row without ever reaching
                // here, which is exactly why this clears rather than being
                // consumed on read — see [BrainTrace.current].
                BrainTrace.clearTurn()
                busy.set(false)
                dropUnfinishedHarvest(kind)
                // After the turn, never during it — see [pendingFolds]. A fold
                // that succeeded leaves one message where a stretch used to be,
                // and the splice has to happen when nothing is holding an index
                // into the old shape. Guarded on the generation like everything
                // else: a cancelled turn's fold belongs to a conversation that
                // is no longer the current one.
                if (gen == generation.get()) applyPendingFolds() else pendingFolds.clear()
                if (kind == TurnKind.SWEEP) onSweepSpent(turnTokens)
                if (gen == generation.get()) {
                    drainWakes()
                    maybeHarvest()
                    onTurnEnd()
                }
            }
        }
    }

    /**
     * The sentence the user hears when a turn dies. A backend status code is
     * the one failure where the user can actually do something about it, so it
     * gets its own words instead of `HTTP 402: {"error":…}` read aloud. 402 is
     * the one that matters most — an empty account looks, from the tablet,
     * exactly like the ball going quiet. Anything unrecognised falls back to
     * the old generic line with the raw message, so nothing is hidden.
     */
    private fun explainFailure(t: Throwable): String {
        fun s(id: Int, vararg args: Any) = AppLocale.str(appContext, id, *args)
        if (t is LlmHttpException) {
            val codeFlying = cfg.mode == BRAIN_CODEFLYING
            return when (t.code) {
                402 -> if (codeFlying) s(R.string.brain_error_402_codeflying) else s(R.string.brain_error_402)
                401, 403 -> s(R.string.brain_error_auth, t.code)
                400 -> s(R.string.brain_error_400, t.detail.take(160).ifBlank { "HTTP 400" })
                404 -> s(R.string.brain_error_404)
                408, 429 -> s(R.string.brain_error_429)
                in 500..599 -> s(R.string.brain_error_5xx, t.code)
                else -> s(R.string.brain_error, t.message ?: t.javaClass.simpleName)
            }
        }
        return when (t) {
            is java.net.SocketTimeoutException -> s(R.string.brain_error_timeout)
            is java.net.UnknownHostException,
            is java.net.ConnectException -> s(R.string.brain_error_network)
            else -> s(R.string.brain_error, t.message ?: t.javaClass.simpleName)
        }
    }

    /** Run one queued turn, if any. Loop thread only. */
    private fun drainWakes() {
        val (next, kind) = pendingWakes.removeFirstOrNull() ?: return
        Log.i(TAG, "running a queued $kind turn: ${next.take(60)}")
        launch(next, kind)
    }

    /**
     * Drop a status line into the conversation **without starting a turn**.
     *
     * For things the device learns on its own that the model should know but
     * nobody asked about — currently one: the user closed an HTML page. The
     * alternative was to submit it as a user turn, and that is wrong twice
     * over: it costs a model call and a spoken sentence every time a page is
     * dismissed ("好的，看完了" — noise), and it would arrive as something the
     * user said, which it is not.
     *
     * It lands as a trailing `user` message, the same shape
     * a trailing user message already uses for the meeting transcript, so
     * the *next* turn reads it as context. Consequence worth knowing: if the
     * user never says anything again, the model never sees it either. That is
     * the intended trade — this is a fact to have on hand, not a prompt.
     *
     * Callable from any thread; [history] stays loop-thread-only.
     */
    fun note(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        loop.execute {
            history += JSONObject().put("role", "user").put("content", t)
            Log.i(TAG, "note: $t")
        }
    }

    /**
     * Tell the brain a scene it was in has ended — a turn, not a [note], so it
     * can act on the news (a closing report, a promise to keep) instead of
     * holding it until the user next speaks.
     *
     * [wake] without a key check would turn "the user tapped ✕ on the chip"
     * into a spoken backend error, so this refuses quietly where [notified] does.
     */
    fun sceneEnded(text: String) {
        if (cfg.apiKey.isEmpty()) return
        wake(text)
    }

    /**
     * The user hit ■. Must not block — it is called from the main thread.
     *
     * Bumping [generation] is what actually stops the loop; [LlmClient.cancel]
     * only shortens the wait, because a turn parked in a 3-minute read would
     * otherwise keep the ball lit until the model finished answering a question
     * nobody is listening to anymore.
     */
    fun cancel() {
        generation.incrementAndGet()
        llm.cancel()
    }

    /** Service teardown. Threads are daemons, so this is tidiness, not safety. */
    fun stop() {
        cancel()
        loop.shutdownNow()
        toolExec.shutdownNow()
    }

    // ------------------------------------------------------------------
    // the loop
    // ------------------------------------------------------------------

    private fun runTurn(userText: String, gen: Int, kind: TurnKind, images: List<String> = emptyList()) {
        val internal = kind.silent
        val harvest = kind == TurnKind.HARVEST
        if (history.isEmpty()) {
            history += JSONObject().put("role", "system").put("content", systemPrompt())
        } else {
            reseatPersona()
        }
        // The hard backstop stays on user turns only. A silent turn is the
        // thing that is supposed to bring the context back under budget — see
        // [maybeHarvest] — so trimming here would delete exactly the material
        // the harvest was about to read.
        if (!internal) trimHistory()
        // Where this turn's own messages begin. The harvest uses it afterwards
        // to throw away its own scaffolding and keep only the summary.
        if (internal) internalFromIndex = history.size
        history += if (internal) {
            // A silent turn speaks as itself, never as the user. Hanging the
            // review prompt on a `user` message would forge an utterance the
            // person never made, and the next turn would read "the user asked
            // me to review our conversation" — false, and it sticks. This is
            // the same call the cloud makes with `last_role="assistant"`.
            JSONObject().put("role", "assistant").put("content", userText)
        } else {
            // The notebook index rides in **here**, on the user message, and
            // not in the system prompt. `LocalPrompt` is a constant on purpose
            // so DeepSeek's prefix cache survives, and the system message is
            // the head of the request — anything injected there invalidates the
            // whole conversation behind it. The clock already rides in at this
            // position for the same reason.
            //
            // Empty notebook, empty string, zero cost: the feature only starts
            // paying for itself once there is something to remember.
            val index = Notebook.indexForPrompt(appContext)
            val scenes = Notebook.scenesForPrompt(appContext)
            // The usage notes for the app(s) this task names — same position
            // and same reason as the notebook index: per-turn material rides
            // on the user message, never in the system prompt.
            val appKnowledge = AppKnowledge.forTask(userText)
            // The pages it has made, the same way and for the same reason: a
            // tool answers a question the brain thought to ask, and 「上次那个表格」
            // is exactly the question it does not know to ask. `list_pages` has
            // the full list; this is the four or five newest, to make the shelf
            // visible at all.
            val pages = "" // Jarvis 没有 show_html 页面架，ChatHistory 不存在
            // And the conversations that have been put away. Same position, same
            // reasoning as the three above; the fourth is that this one is about
            // an ABSENCE — see the note where it is appended.
            val topics = "" // Jarvis 没有折叠话题的存档，ChatHistory 不存在
            // Photos with no words: there is no sentence of the user's to take
            // the language from, so the bracketed fallback comes back for it.
            val wordless = userText.isEmpty()
            val said = if (wordless) {
                "(the user sent ${images.size} photo(s) with no words — they are attached right below; answer what they most likely want)"
            } else {
                userText
            }
            JSONObject()
                .put("role", "user")
                .put(
                    // The interface language rides here, not in the system
                    // prompt: see [uiLangTag] and [LocalPrompt] §9. It is what
                    // the model follows when this turn is a reminder or a
                    // review rather than something the user just said — and it
                    // is therefore **omitted when the user just said
                    // something**, which is the whole of this condition.
                    //
                    // Emitting it every turn is what made a Chinese user get
                    // English answers on an English tablet. §9's rule is right
                    // and the model can recite it; what beats it is proximity.
                    // `ui-language en` sits inline, immediately before the
                    // user's own Chinese sentence, and reads as a directive
                    // attached to *this* turn — against a precedence rule
                    // hundreds of lines back in a document that is itself
                    // English, next to 55 English tool descriptions. The near
                    // signal wins. So the fallback is present exactly when it
                    // is the answer and absent when there is a better one, and
                    // the model is never asked to arbitrate between two.
                    "content",
                    "[now ${stamp()}${if (kind == TurnKind.USER && !wordless) "" else " · ui-language ${uiLangTag()}"}] $said" +
                        if (index.isEmpty()) {
                            ""
                        } else {
                            "\n\n(what your notebook holds, for reference; use recall for detail)\n$index"
                        } +
                        // Same position and same reason as the notebook index:
                        // a newly saved scene must not cost the prefix cache.
                        // Only the scene you are *in* sits in the system prompt.
                        if (scenes.isEmpty()) {
                            ""
                        } else {
                            "\n\n(scenes you can enter — see §11; you are in: ${JarvisBrain.activeScene(appContext) ?: "none"})\n$scenes"
                        } +
                        // And the shelf of pages it has built (§7). Same
                        // position, same reasoning: this list changes every time
                        // a page is made, and the system prompt is the one place
                        // it must never go.
                        if (pages.isEmpty()) {
                            ""
                        } else {
                            "\n\n(pages you have made on this device — §7; the newest few, `#id title (vN)`; " +
                                "use list_pages for all of them and get_page to read one back before revising " +
                                "it — reading it back is what files your revision as its next version)\n$pages"
                        } +
                        // And the conversations that have been put away. The same
                        // position and the same reason as the other three, plus
                        // one of its own: what is NOT here is the point. A topic
                        // that was folded is gone from this conversation, so a
                        // model with no index answers 「上次那个比价」 from a
                        // one-line summary it half-remembers — or says it never
                        // happened. Seeing the title is what makes it go and read
                        // the real thing instead.
                        if (topics.isEmpty()) {
                            ""
                        } else {
                            "\n\n(conversations you have finished and put away; the newest " +
                                "few, `#id title (date · N msgs)`. These are NOT in front of you and the " +
                                "summary you may have of one is not the whole story — read it back with " +
                                "get_topic before answering about a detail, and never say it did not " +
                                "happen)\n$topics"
                        } +
                        // App usage knowledge for the app(s) this task names,
                        // or the generic guide when it names no known app.
                        // Dead code since TaskLoop went away; this is its new
                        // reader. Empty only for a wordless turn.
                        if (appKnowledge.isEmpty()) {
                            ""
                        } else {
                            "\n\n(你要用的应用 — 先读再动手)\n$appKnowledge"
                        },
                )
        }

        if (!internal && images.isNotEmpty()) attachUserPhotos(images)

        val tools = LlmClient.toolSpecs(ToolSchemas.all(), registry.tools(), market.tools())
        var lastSignature = ""
        var repeats = 0

        // Read once per turn so the setting can change without a brain
        // restart — see [JarvisBrain.MAX_STEPS]. Values outside 1..200 are
        // clamped by the reader; a 0 saved by hand would otherwise refuse
        // every turn before it started.
        val maxSteps = JarvisBrain.MAX_STEPS
        for (step in 1..maxSteps) {
            if (gen != generation.get()) return
            // `enter_scene` mid-turn should change how the rest of this turn
            // reads, not only the next one. A string compare, free when nothing
            // moved.
            if (step > 1) reseatPersona()
            val reply = llm.complete(history, tools)
            if (gen != generation.get()) return
            turnTokens += reply.promptTokens + reply.completionTokens

            if (reply.reasoning.isNotBlank()) {
                Log.d(TAG, "think[$step]: ${reply.reasoning.take(500)}")
            }
            Log.i(
                TAG,
                "step $step: ${reply.toolCalls.size} tool call(s), " +
                    "tokens ${reply.promptTokens}/${reply.completionTokens} " +
                    "(cached ${reply.cachedTokens}), history ${history.size} msgs",
            )

            BrainTrace.step(gen, step, reply.content, reply.reasoning, reply.toolCalls.size, reply.promptTokens)
            // 大脑步骤进审计日志（2026-11-14，用户：日志里要详细）：每步记模型、
            // 工具调用（名 + 截断参数）和模型正文前 200 字；无工具调用的步也能一眼
            // 看出来（GLM 档两次失败就是这么定位的）。只记真实用户回合，不记
            // 静默/收割回合。
            if (!internal) {
                val calls = reply.toolCalls.joinToString("；") { tc ->
                    val a = tc.argumentsRaw.take(80)
                    if (a.isEmpty()) tc.name else "${tc.name}($a)"
                }
                val preview = reply.content.trim().take(200)
                AuditLog.append(
                    appContext,
                    userText,
                    "第 $step 步（模型 ${cfg.model}）",
                    if (reply.toolCalls.isEmpty()) "无工具调用，模型正文：$preview"
                    else "${reply.toolCalls.size} 个工具调用：$calls；模型正文：$preview",
                )
            }
            history += reply.assistantMessage

            if (reply.toolCalls.isEmpty()) {
                val answer = reply.content.trim()
                if (harvest) {
                    // A harvest turn's prose is not an answer to anybody: it is
                    // the summary that replaces the part of the conversation we
                    // are about to drop.
                    applyHarvest(answer)
                } else if (!internal) {
                    // A silent turn has nobody to answer; whatever it wrote
                    // stays in the history as its own note and that is all.
                    onFinal(
                        answer.ifEmpty {
                            // A tool-call-free reply with no prose is the model
                            // ending the turn with nothing in it. Saying so beats
                            // the ball going dark with no explanation.
                            AppLocale.str(appContext, R.string.brain_no_result)
                        },
                    )
                }
                return
            }

            if (reply.content.isNotBlank() && !internal) onProgress(reply.content.trim())

            val images = mutableListOf<String>()
            for (tc in reply.toolCalls) {
                if (gen != generation.get()) return

                // The repeated-call guard, which is *not* the one in
                // ScreenController: that one counts taps at a screen location,
                // this one counts identical tool invocations. A model stuck in
                // `wait_for_screen(3)` forever trips neither of the others.
                val sig = tc.signature()
                repeats = if (sig == lastSignature) repeats + 1 else 0
                lastSignature = sig
                if (repeats >= MAX_REPEATS) {
                    Log.w(TAG, "same call $MAX_REPEATS× in a row: $sig")
                    BrainTrace.end(gen, "same call $MAX_REPEATS× in a row: ${tc.name}")
                    if (!internal) AuditLog.append(appContext, userText, "第 $step 步", "连续 $MAX_REPEATS 次相同调用，已停止：${tc.name}")
                    if (!internal) {
                        onFinal(
                            AppLocale.str(
                                appContext,
                                R.string.brain_repeat_stop,
                                tc.name,
                            )
                        )
                    }
                    return
                }

                val t0 = android.os.SystemClock.uptimeMillis()
                val msg = runTool(tc, images, internal, kind.untrusted, gen)
                BrainTrace.tool(
                    gen, tc.name, ToolSchemas.methodOf(tc.name), tc.argumentsRaw,
                    msg.optString("content"), android.os.SystemClock.uptimeMillis() - t0,
                )
                history += msg
            }

            if (images.isNotEmpty()) attachImages(images)
        }

        Log.w(TAG, "hit max steps ($maxSteps)")
        BrainTrace.end(gen, "hit max steps ($maxSteps)")
        if (!internal) AuditLog.append(appContext, userText, "第 $maxSteps 步", "达到上限 $maxSteps 步，已停止")
        if (!internal) {
            onFinal(
                AppLocale.str(
                    appContext,
                    R.string.brain_max_steps,
                    maxSteps,
                )
            )
        }
    }

    /**
     * Run one tool call and build the `tool` message that answers it.
     *
     * Never throws: the API requires a `tool` message for every `tool_call_id`
     * in the assistant message, so a failure has to come back as content the
     * model can read and react to. Images found in the result are moved into
     * [images] — see [attachImages].
     *
     * **Everything this returns is English.** It is read by the model, not by
     * the user, and the model-facing set is English throughout — this is the
     * other half of the dividing line inside this file: the Chinese the user
     * sees (the trace line, the approval card) is built beside it in
     * [toolVerb] / [ApprovalRequest], never by translating these strings.
     * A reader who moves one across is breaking the other.
     *
     * The trap this creates is real and §9 of [LocalPrompt] exists for it: the
     * language a prompt is written in is the language the answer tends to come
     * back in, so an English tool result pulls towards an English answer even
     * when the user has been speaking Chinese. The rule, not the wording of
     * these strings, is what keeps the answer in the user's language.
     */
    private fun runTool(
        tc: LlmClient.ToolCall,
        images: MutableList<String>,
        silent: Boolean,
        untrusted: Boolean,
        gen: Int,
    ): JSONObject {
        val args = tc.argumentsOrNull()
            ?: return toolMessage(
                tc.id,
                "The arguments were not valid JSON, so I did not run it. Raw: ${tc.argumentsRaw.take(300)}",
            )
        // Folding is intercepted here rather than dispatched, and the reason
        // is that it is the one `note.*` call whose subject is *this*
        // object's state: it names a stretch of [history] and rewrites it,
        // and the dispatcher has no history to name or rewrite. Handling it
        // in [JarvisDispatcher] would mean threading a reference to this
        // brain through the service and back, to reach the two fields —
        // [shownTurns] and [pendingFolds] — that only exist here.
        //
        // The gate comes with it: folding is for reviews only. A live turn
        // must not fold, because folding is irreversible from the model's
        // side and a user turn is not the moment to spend it. That check
        // lives beside the state it protects rather than in the schema,
        // which is static and cannot tell one turn kind from another.
        if (ToolSchemas.methodOf(tc.name) == "note.fold" || tc.name == "note.fold") {
            return toolMessage(tc.id, noteFold(args))
        }
        // Same two-name translation BodyWsClient does, and the same
        // fallback: an extension registered its tool under one name and
        // that name goes straight through to the dispatcher.
        val builtin = ToolSchemas.methodOf(tc.name)
        val method = builtin
            ?: tc.name.takeIf { registry.hasMethod(it) }
            ?: tc.name.takeIf { market.hasMethod(it) }
            ?: return toolMessage(tc.id, "No such tool: ${tc.name}")

        // 显示方式一批：ASK 工具先过确认卡（只在有人看的回合里；静默回合只有
        // note.*，到不了这里）。卡没地方可弹时不等，直接让模型在对话里问——
        // 和第 111 批以前的行为一样。DENY 不在这里判——分发器门口已经拦了，
        // 这里只读档位、给轨迹行报“未获批准”。
        if (!silent && ToolApproval.mode(appContext, method) == ToolApproval.Mode.ASK) {
            when (val decision = askApproval(method, tc.name, args, gen)) {
                ApprovalRequest.Outcome.APPROVED -> { /* 点了同意，往下跑 */ }
                ApprovalRequest.Outcome.DENIED -> return toolMessage(
                    tc.id,
                    "The user tapped Deny on the approval card for $method, so it was not run. Tell them you did not do it, and ask what they want instead.",
                )
                ApprovalRequest.Outcome.TIMEOUT -> return toolMessage(
                    tc.id,
                    "The approval card for $method timed out with no answer, so it was not run. Tell the user and ask whether to try again.",
                )
                ApprovalRequest.Outcome.CANCELLED -> return toolMessage(
                    tc.id,
                    "The turn was cancelled while waiting for approval of $method. Do not retry it.",
                )
                null -> return toolMessage(
                    tc.id,
                    "No approval card could be shown for $method — the user is not looking at the app right now. Ask them in chat whether to run it, and wait for their answer before calling it again.",
                )
            }
        }

        // 显示方式一批：工具调用轨迹。调之前一行“正在…”，调完一行结果首行
        // （只读首行、不贴原文；屏幕类结果是 JSON，直接报“完成”）。两行都走
        // onProgress——瞬时状态，不进对话记录、不朗读。
        val verb = toolVerb(method)
        val denied = ToolApproval.mode(appContext, method) == ToolApproval.Mode.DENY
        if (!silent) onProgress("正在${verb}…")
        val body: String = try {
            val result = dispatchWithTimeout(method, args, silent, untrusted)
            if (!silent) {
                onProgress(
                    if (denied) "✗ ${verb}未获批准"
                    else traceResultLine(result),
                )
            }
            when (result) {
                is JSONObject -> {
                    extractImages(result, images)
                    result.toString()
                }
                is JSONArray -> {
                    extractImages(result, images)
                    result.toString()
                }
                null -> "ok"
                else -> result.toString()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "tool '${tc.name}' failed: ${t.message}")
            if (!silent) onProgress("✗ ${verb}失败")
            "Failed: ${t.message ?: t.javaClass.simpleName}"
        }
        return toolMessage(tc.id, body.take(MAX_TOOL_CHARS))
    }

    /**
     * 显示方式一批：ASK 工具的确认卡。建一张卡递给界面，等用户点按。
     *
     * 返回 null = 卡没地方可弹（App 在后台），调用方让模型在对话里问；
     * 其余按点按/超时/取消返回，调用方把原因写进给模型的 tool 消息。
     * 等待在循环线程上：[ApprovalRequest.awaitDecision] 每 200ms 醒一次
     * 看这一轮是不是被取消了——submit 新话、点■、stop 都能让它提前结束。
     */
    private fun askApproval(
        method: String,
        toolName: String,
        args: JSONObject,
        gen: Int,
    ): ApprovalRequest.Outcome? {
        val request = ApprovalRequest(
            method = method,
            title = toolVerb(method),
            toolName = toolName,
            riskLabel = ToolApproval.riskLabel(ToolApproval.riskOf(method)),
            paramsSummary = ApprovalRequest.summarizeParams(args),
        )
        val shown = try {
            onApprovalRequest(request)
        } catch (_: Throwable) {
            false
        }
        if (!shown) return null
        return request.awaitDecision(
            isCancelled = { gen != generation.get() },
            timeoutMs = ApprovalRequest.TIMEOUT_MS,
        )
    }

    /**
     * 显示方式一批：工具调用轨迹的动词。99 个工具各一行中文动作，对话下方
     * 的状态行显示“正在查备忘…”。取不到的（扩展/市集工具）直接用方法名——
     * 状态行宁可显示原文，也不编一个没根据的动作。
     */
    private fun toolVerb(method: String): String = when (method) {
        "screen.ui_tree" -> "读屏幕"
        "screen.screenshot" -> "截图"
        "screen.tap", "screen.tap_id" -> "点按"
        "screen.long_press", "screen.long_press_id" -> "长按"
        "screen.swipe" -> "滑动"
        "screen.type" -> "输入文字"
        "screen.submit_input" -> "提交输入"
        "screen.wait" -> "等屏幕变化"
        "screen.look_region" -> "放大看"
        "screen.global" -> "按系统键"
        "device.launch" -> "打开应用"
        "device.volume" -> "调音量"
        "device.brightness" -> "调亮度"
        "device.open_url" -> "打开链接"
        "device.alarm" -> "设闹钟"
        "device.alarm.modify" -> "打开闹钟"
        "device.facts" -> "查设备信息"
        "device.sensors" -> "读传感器"
        "device.contacts" -> "查通讯录"
        "device.dial" -> "拨号"
        "device.connectivity" -> "查联网状态"
        "device.battery" -> "查电量"
        "device.apps" -> "查已装应用"
        "device.location" -> "定位"
        "device.steps" -> "查步数"
        "device.sms.list" -> "查短信"
        "device.sms.send" -> "发短信"
        "device.call_log" -> "查通话记录"
        "device.contacts.create" -> "新建联系人"
        "device.health_check" -> "查设备健康"
        "device.memory" -> "查内存"
        "device.storage" -> "查存储"
        "memo.create" -> "记备忘"
        "memo.list" -> "查备忘"
        "memo.search" -> "搜备忘"
        "memo.update" -> "改备忘"
        "memo.delete" -> "删备忘"
        "memo.mark_done" -> "改备忘状态"
        "mail.account_list" -> "查邮箱账号"
        "mail.account_save" -> "存邮箱账号"
        "mail.list" -> "查邮件"
        "mail.read" -> "读邮件"
        "mail.send" -> "发邮件"
        "mail.delete" -> "删邮件"
        "calendar.create" -> "建日程"
        "calendar.delete" -> "删日程"
        "calendar.list_calendars" -> "查日历"
        "calendar.list_events" -> "查日程"
        "calendar.open" -> "打开日程"
        "calendar.search" -> "搜日程"
        "calendar.update" -> "改日程"
        "device.bluetooth.state" -> "查蓝牙"
        "device.bluetooth.open" -> "开蓝牙"
        "device.bluetooth.close" -> "关蓝牙"
        "device.bluetooth.paired" -> "查已配对设备"
        "device.bluetooth.connected" -> "查已连设备"
        "device.bluetooth.nearby" -> "扫附近蓝牙"
        "device.bluetooth.pair" -> "配对蓝牙"
        "device.audit.activity" -> "查应用活动"
        "device.audit.permissions" -> "查应用权限"
        "device.audit.sensitive" -> "查敏感权限"
        "device.audit.hidden" -> "查隐藏应用"
        "device.time" -> "对时间"
        "device.dnd.status" -> "查勿扰"
        "device.dnd.set" -> "设勿扰"
        "device.dnd.policy_settings" -> "开勿扰设置"
        "device.flashlight.status" -> "查手电筒"
        "device.flashlight.set" -> "开关手电筒"
        "device.flashlight.toggle" -> "切换手电筒"
        "device.permission_status" -> "查权限状态"
        "device.settings.status" -> "查系统设置"
        "device.settings.set_brightness" -> "调亮度"
        "device.settings.set_auto_rotate" -> "设自动旋转"
        "device.settings.set_user_rotation" -> "锁屏幕方向"
        "device.settings.set_font_scale" -> "调字体"
        "device.settings.set_screen_timeout" -> "设息屏"
        "device.settings.set_haptic" -> "设触感"
        "device.settings.set_touch_sounds" -> "设触摸音"
        "device.settings.set_eye_comfort" -> "开护眼模式"
        "device.settings.open_battery_optimization" -> "开电池优化"
        "device.settings.open_battery_saver" -> "开省电设置"
        "device.settings.open_date_time" -> "开日期时间设置"
        "device.settings.open_hotspot" -> "开热点设置"
        "device.settings.open_location" -> "开位置设置"
        "device.volume.status" -> "查音量"
        "device.volume.set_stream" -> "调音量"
        "device.volume.adjust" -> "调音量"
        "device.volume.set_ringer" -> "设铃声模式"
        "device.volume.set_stream_muted" -> "静音"
        "device.volume.set_all_muted" -> "全部静音"
        "device.wifi.status" -> "查 Wi-Fi"
        "device.wifi.scan" -> "扫 Wi-Fi"
        "device.wifi.connect" -> "连 Wi-Fi"
        "device.wifi.disconnect" -> "断开 Wi-Fi"
        "device.wifi.forget" -> "忘掉 Wi-Fi"
        "device.wifi.configured" -> "查已保存网络"
        "device.wifi.set_enabled" -> "开关 Wi-Fi"
        "camera.take_photo" -> "拍照"
        "camera.open_photo" -> "打开照片"
        "camera.open_screenshot" -> "打开截图"
        "screen.cross_app_read" -> "打开并读屏幕"
        "app.play_store_check" -> "查应用商店"
        "app.play_store_install" -> "装应用"
        "device.map_apps" -> "查地图应用"
        "map.navigate" -> "导航"
        "map.nearby_search" -> "搜附近地点"
        "web.search" -> "搜网页"
        "web.fetch" -> "抓网页"
        "web.shopping_compare" -> "比价"
        "task.create" -> "建执行计划"
        "task.list" -> "查执行计划"
        "task.update" -> "改执行计划"
        "workflow.save" -> "存工作流"
        "workflow.list" -> "查工作流"
        "workflow.delete" -> "删工作流"
        "shortcut.save_agent_prompt" -> "存快捷方式"
        "shortcut.save_direct_tool" -> "存快捷方式"
        "skill.add" -> "加技能"
        "skill.enable" -> "启用技能"
        "skill.disable" -> "停用技能"
        "skill.remove" -> "删技能"
        "skill.update" -> "改技能"
        "skill.rollback" -> "恢复技能"
        "skill.list" -> "查技能"
        "skill.load" -> "读技能"
        "skill.save_draft" -> "存技能草稿"
        "skill.preview_import" -> "预览技能"
        "skill.proposals_accept" -> "接受技能提案"
        "skill.proposals_reject" -> "拒绝技能提案"
        "skill.proposals_list" -> "查技能提案"
        "plugin.search" -> "搜插件"
        "plugin.request_install" -> "提插件安装提案"
        "sysinfo.query" -> "查系统信息"
        "sysinfo.thread" -> "读系统信息会话"
        "sysinfo.mark_reviewed" -> "标系统信息已读"
        "sysinfo.delete" -> "删系统信息缓存"
        "scheduled_task.create" -> "建定时任务"
        "scheduled_task.update" -> "改定时任务"
        "scheduled_task.delete" -> "删定时任务"
        "scheduled_task.list" -> "列定时任务"
        "scheduled_task.run_now" -> "手动跑定时任务"
        "scheduled_task.set_enabled" -> "开关定时任务"
        // 第 118 批：记忆、行程计划、语音备忘、滚动、跑一段界面操作。
        "screen.scroll" -> "滚动"
        "screen.run_segment" -> "跑界面步骤"
        "memory.add" -> "记下来"
        "memory.batch" -> "批量改记忆"
        "memory.remove" -> "删记忆"
        "memory.replace" -> "换记忆"
        "travel_plan.create" -> "存行程计划"
        "travel_plan.read" -> "读行程计划"
        "travel_plan.update" -> "改行程计划"
        "travel_plan.append_days" -> "续行程"
        "voice_memo.read" -> "读语音备忘"
        "voice_memo.update" -> "改语音备忘"
        else -> method
    }

    /**
     * 显示方式一批：工具调用轨迹的收尾行。结果是纯文本时只取首行（“备忘 3 条”、
     * “短信 5 条”这类本来就是一行摘要的，照原样显示）；屏幕类结果是 JSON、
     * 或结果为空时只报“完成”，不把原文贴上状态行。
     */
    private fun traceResultLine(result: Any?): String {
        val s = when (result) {
            is String -> result
            is JSONObject, is JSONArray -> null
            null -> null
            else -> result.toString()
        }?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (s.isEmpty() || s.startsWith("{") || s.startsWith("[")) return "✓ 完成"
        return "✓ " + s.take(48)
    }

    /**
     * [JarvisDispatcher.dispatch] with a deadline.
     *
     * The deadline is derived from the tool's own `timeout_ms` where it has one
     * (`ui.ask` and `ui.alert` both take it) plus slack, so a tool the model
     * deliberately asked to wait a long time is allowed to. The future is
     * **not** cancelled on timeout: interrupting a card mid-flight would leave
     * a hold on screen that nobody is waiting for, and the honest thing to tell
     * the model is that the call may still be running.
     */
    private fun dispatchWithTimeout(
        method: String,
        params: JSONObject,
        silent: Boolean,
        untrusted: Boolean,
    ): Any? {
        val declared = params.optLong("timeout_ms", 0L)
        val budget = if (declared > 0) declared + TIMEOUT_SLACK_MS else DEFAULT_TOOL_TIMEOUT_MS
        val f = toolExec.submit<Any?> {
            dispatcher.dispatch(
                method, params, driving = true, silent = silent, untrusted = untrusted,
            )
        }
        return try {
            f.get(budget, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            Log.w(TAG, "tool $method exceeded ${budget}ms — abandoning the wait")
            JSONObject()
                .put("timed_out", true)
                .put("note", "This step had not returned after ${budget / 1000}s, so I stopped waiting. It may still be running in the background — read the screen before deciding the next step.")
        } catch (e: ExecutionException) {
            // Unwrap so the model sees the dispatcher's own message, which is
            // written for it ("re-dump, don't guess").
            throw e.cause ?: e
        }
    }

    private fun toolMessage(id: String, content: String): JSONObject =
        JSONObject()
            .put("role", "tool")
            .put("tool_call_id", id)
            .put("content", content)

    // ------------------------------------------------------------------
    // topics: putting a finished stretch of conversation away
    // ------------------------------------------------------------------

    /**
     * The user's turns, numbered, for the review prompt — or empty when there is
     * nothing a fold could be made of.
     *
     * The numbers are the whole interface: the model names a first and a last
     * turn and that is all it says about *where*. [shownTurns] is captured at
     * the same instant so `U3` in the prompt and index 3 there are the same
     * message. Long silences are marked between the lines as a hint — a person
     * who walked away for an hour probably came back to something else — but a
     * change of subject one minute later is just as foldable.
     */
    private fun topicCandidatesForPrompt(): String {
        val idx = TopicSplitter.userTurns(history)
        shownTurns = idx.map { history[it] }
        // One turn has nothing after it, so nothing in it can be shown to be over.
        if (idx.size < 2) return ""
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
        val sb = StringBuilder()
        for ((n, i) in idx.withIndex()) {
            val m = history[i]
            if (n > 0 && TopicSplitter.isSeam(history[idx[n - 1]], m)) {
                sb.append("   — a long silence here —\n")
            }
            val at = TopicSplitter.stampOf(m)
            val said = TopicSplitter.anchorText(m).replace('\n', ' ').take(60)
            sb.append("- U").append(n).append("  ")
                .append(if (at > 0) fmt.format(java.util.Date(at)) else "     ?     ")
                .append("  ").append(said)
            if (n == idx.size - 1) sb.append("   (the latest — a topic must end before this)")
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }

    /**
     * Jarvis 版：恒拒。Andee 这里把一截对话折叠进 ChatHistory 的持久存档
     * （写行、写原文文件，get_topic 再读回来）；Jarvis 没有 ChatHistory，
     * 也没有 get_topic，折了就等于把对话内容丢掉、再也读不回来。模型在
     * Jarvis 的工具表里也看不到 note.fold（不在 1:1 的 29 个里），这条
     * 只是防模型自己编出这个工具名时的兜底。
     */
    private fun noteFold(args: JSONObject): String {
        return JSONObject().put("folded", false)
            .put("reason", "Jarvis 里没有折叠话题的存档，折不了；继续聊就行。").toString()
    }

    /** The one-line stand-in [applyPendingFolds] leaves where a topic was. */
    private fun isFoldMarker(m: JSONObject): Boolean =
        m.optString("role") == "assistant" &&
            (m.opt("content") as? String)?.startsWith(FOLD_MARKER_PREFIX) == true

    /** Every fold the review asked for, oldest request first. See [applyOneFold]. */
    private fun applyPendingFolds() {
        val folds = pendingFolds.toList()
        pendingFolds.clear()
        for (f in folds) applyOneFold(f)
        shownTurns = emptyList()
    }

    /**
     * Jarvis 版：空实现。见 [noteFold]——折叠的持久一半（ChatHistory 写行
     * 与原文文件）不存在，pendingFolds 永远是空的，这里跑不到。
     */
    private fun applyOneFold(fold: PendingFold) {
    }

    // ------------------------------------------------------------------
    // images
    // ------------------------------------------------------------------

    /**
     * Pull every `png_base64` out of a tool result, in place.
     *
     * Recursive because images are not only at the top level: `screen.tap_id`
     * returns one under `after_shot` when it lands and `miss_shot` when it
     * doesn't, and `screen.ui_tree` attaches one of its own when the element
     * list comes back empty. A non-recursive scan would leave those inside the
     * `tool` message, where a megabyte of base64 is charged as text and read by
     * no vision model at all.
     */
    private fun extractImages(node: Any?, out: MutableList<String>) {
        when (node) {
            is JSONObject -> {
                val keys = node.keys().asSequence().toList()
                for (k in keys) {
                    val v = node.opt(k)
                    if (k == "png_base64" && v is String && v.length > 64) {
                        out += v
                        node.put(k, "<image attached>")
                    } else {
                        extractImages(v, out)
                    }
                }
            }
            is JSONArray -> for (i in 0 until node.length()) extractImages(node.opt(i), out)
        }
    }

    /**
     * Append the images as one vision message.
     *
     * A separate `user` message rather than part of the `tool` message, because
     * the OpenAI shape only allows text there — the same thing the cloud does
     * in `_attach_tool_images`, minus the trip through S3.
     */
    private fun attachImages(images: List<String>) {
        val content = JSONArray()
        content.put(LlmClient.textBlock("The screenshot the previous tool returned:"))
        for (b64 in images.takeLast(MAX_IMAGES_PER_STEP)) {
            content.put(LlmClient.imageBlock(b64))
        }
        val msg = JSONObject().put("role", "user").put("content", content)
        history += msg
        imageMessages += msg
        trimImages()
    }

    /**
     * The user's own photos, as a vision message right behind their words.
     *
     * Behind rather than inside: the words stay a plain-string `user` message,
     * which is what [isBoundary] cuts at, and this one is then dropped together
     * with them by [trimHistory]. Only the newest batch survives — a photo the
     * user sent ten minutes ago is not worth re-uploading on every request.
     */
    private fun attachUserPhotos(images: List<String>) {
        val content = JSONArray()
        // "这是什么" next to a photo is exactly the trigger `camera_turn`'s
        // description names, so say outright that the seeing is already done.
        content.put(
            LlmClient.textBlock(
                "The ${images.size} photo(s) the user attached to the message above. " +
                    "You can already see them here — \"这个 / this\" means these photos. " +
                    "Do NOT open the camera or take a screenshot to look at them.",
            ),
        )
        for (b64 in images) content.put(LlmClient.imageBlock(b64, "image/jpeg"))
        val msg = JSONObject().put("role", "user").put("content", content)
        history += msg
        photoMessages += msg
        while (photoMessages.size > MAX_PHOTO_MESSAGES) history.remove(photoMessages.removeAt(0))
    }

    /**
     * Keep only the newest [MAX_IMAGE_MESSAGES] image messages, dropping the
     * older ones from the history entirely.
     *
     * The cost is real and accepted: deleting a message invalidates DeepSeek's
     * prefix cache from that point on, and the tool descriptions ahead of it
     * are the largest constant in the request. Blowing the context window is
     * worse — every successful tap ships a full-screen PNG.
     */
    private fun trimImages() {
        while (imageMessages.size > MAX_IMAGE_MESSAGES) {
            val stale = imageMessages.removeAt(0)
            // Identity removal: JSONObject doesn't override equals.
            history.remove(stale)
        }
    }

    // ------------------------------------------------------------------
    // history
    // ------------------------------------------------------------------

    /**
     * The system message for this turn: the standing prompt, plus the manner
     * of whichever scene the brain is currently in.
     *
     * Jarvis 的悬浮球只有状态色、没有 Andee 那种按外观区分的人格文案，
     * 所以 persona 恒为空（withPersona 为空时不加 §12）；场景那半句还在，
     * 走 JarvisBrain.activeScene（目前恒为 null，接上是另外一件事）。
     */
    private fun systemPrompt(): String {
        val base = LocalPrompt.withPersona(
            "",
            JarvisBrain.activeScene(appContext),
            // 第 111 批：工具审批摘要（DENY/ASK 的工具名）——reseatPersona() 每轮
            // 比对整串，设置改了下一轮就生效，只丢一次前缀缓存（与场景切换同款）。
            ToolApproval.promptSummary(appContext),
        )
        // 阶段 3：最新行程摘要 + 待问问题（有才有）；行程变了下一轮就生效，
        // 只丢一次前缀缓存（与审批摘要同款）。
        val trip = TripStore.promptSection(appContext)
        return if (trip.isBlank()) base else "$base\n\n$trip"
    }

    /**
     * The scene changed mid-conversation; make the model read as that one
     * from here on. (Andee 的原文是“用户换了个球面人格”；Jarvis 没有球面
     * 人格，触发点只剩场景进出，机制一字不动。)
     *
     * **Rewriting `history[0]` rather than restarting the brain**, which is the
     * cheaper-looking option and the wrong one: a restart drops the
     * conversation, and someone who changes the scene has not asked to be
     * forgotten. The cost is one prefix-cache miss on the next request —
     * everything behind the system message is invalidated with it — and that is
     * the *opposite* trade from the clock and the notebook index, which ride on
     * the user message precisely to avoid this. Both are right: those change
     * every turn, this changes when a finger moves.
     *
     * Compares the whole rendered string rather than tracking the scene name, so
     * there is no second piece of state to get out of step. Silent for the
     * overwhelmingly common case of nothing having changed.
     */
    private fun reseatPersona() {
        val want = systemPrompt()
        val head = history[0]
        if (head.optString("role") != "system" || head.optString("content") == want) return
        head.put("content", want)
        Log.i(TAG, "persona or scene changed — system prompt rewritten, prefix cache dropped once")
    }

    /**
     * Drop whole turns off the front when the history gets long.
     *
     * Turn-at-a-time, never message-at-a-time: an orphaned `tool` message whose
     * assistant message is gone is a 400 from the API, and one that arrives
     * mid-task takes the task with it. The system message at index 0 stays.
     */
    private fun trimHistory() {
        if (history.size <= MAX_HISTORY) return
        while (history.size > MAX_HISTORY && history.size > 1) {
            drop(1)
            // Then keep going to the next clean boundary — a plain `user`
            // message is the only place a conversation can be cut.
            while (history.size > 1 && !isBoundary(history[1])) drop(1)
        }
        Log.i(TAG, "history trimmed to ${history.size} msgs")
    }

    private fun drop(index: Int) {
        val gone = history.removeAt(index)
        imageMessages.remove(gone)
        photoMessages.remove(gone)
    }

    // ------------------------------------------------------------------
    // harvest: review before dropping
    // ------------------------------------------------------------------

    /**
     * Characters of conversation currently in the request.
     *
     * [MAX_HISTORY] counts messages, which is the wrong unit on a device where
     * one tool result may be 24 000 characters: sixty of those is tens of
     * thousands of tokens, sixty lines of chit-chat is a few hundred. Both
     * limits apply, and whichever trips first starts a harvest.
     */
    private fun historyChars(): Int {
        var n = 0
        for (m in history) {
            val c = m.opt("content")
            n += when (c) {
                is String -> c.length
                is JSONArray -> (0 until c.length()).sumOf { i ->
                    c.optJSONObject(i)?.optString("text")?.length ?: 0
                }
                else -> 0
            }
        }
        return n
    }

    /**
     * Past the budget? Then the conversation is **reviewed before any of it is
     * dropped**, and the review's summary takes its place.
     *
     * This is the whole answer to "the context is finite". [trimHistory] alone
     * throws turns away and they are gone; the cloud avoids that by
     * consolidating old messages into an Anchor with an LLM call, and this is
     * the same idea in one message instead of a structured merge — the
     * conversation is small enough that a paragraph of "what happened, where
     * it got to, what's next" carries everything the next turn needs.
     *
     * The two outcomes of one call: the notebook gets whatever was worth
     * keeping ([REVIEW_RULES]) and the context gets a summary. Asking for both
     * at once is why this costs no more than the sweep would have.
     */
    private fun maybeHarvest() {
        if (cfg.apiKey.isEmpty()) return
        if (history.size <= MAX_HISTORY && historyChars() <= MAX_HISTORY_CHARS) return
        if (history.size == lastHarvestAtSize) {
            // Already tried at this size — a tail that cannot shrink (one huge
            // message, say) must not become an infinite review loop.
            Log.i(TAG, "harvest skipped: nothing changed since the last one")
            return
        }
        val cut = boundaryAtOrBefore(history.size - KEEP_TAIL_MESSAGES)
        if (cut < MIN_HARVEST_MESSAGES) {
            Log.i(TAG, "harvest skipped: only ${cut - 1} messages old enough to fold in")
            return
        }
        Log.i(
            TAG,
            "harvest: ${history.size} msgs / ${historyChars()} chars over budget — " +
                "reviewing before trimming",
        )
        lastHarvestAtSize = history.size
        launch(HARVEST_INSTRUCTION, TurnKind.HARVEST)
    }

    /**
     * Throw away a review turn's own messages when the review did not finish.
     *
     * The harvest appends its prompt to [history] before calling the model — see
     * the `internal` branch in [runTurn]. On success [applyHarvest] removes that
     * scaffolding along with the folded conversation. On failure nothing did, so
     * the history kept one extra message per attempt.
     *
     * That growth is exactly what made a failed review re-fire forever:
     * [maybeHarvest] skips a repeat by comparing `history.size` against the size
     * it last fired at, and one extra message per attempt deflected that check
     * every single time. Measured on a device: 218 attempts about 5 s apart,
     * until the app was reinstalled. Dropping the scaffolding puts the size back
     * where it was, the guard holds, and the next turn is an ordinary one.
     *
     * Only [TurnKind.HARVEST]: [applyHarvest] is the only consumer of
     * [internalFromIndex], and the sweep never calls it — clearing a *successful*
     * sweep's messages is not this change's business.
     */
    private fun dropUnfinishedHarvest(kind: TurnKind) {
        if (kind != TurnKind.HARVEST) return
        val from = internalFromIndex
        if (from < 0 || from >= history.size) return
        Log.i(TAG, "harvest did not finish; dropping ${history.size - from} scaffolding message(s)")
        history.subList(from, history.size).clear()
        internalFromIndex = -1
    }

    /**
     * Swap the reviewed part of the conversation for the summary.
     *
     * Keeps: the system prompt, the summary, and the newest [KEEP_TAIL_MESSAGES]
     * messages of the pre-review history. Drops: everything between the system
     * prompt and that tail, plus the review turn's own messages (its prompt,
     * its tool calls, its narration) — those were scaffolding, and the notebook
     * writes they produced are already durable.
     */
    private fun applyHarvest(summaryRaw: String) {
        val from = internalFromIndex
        internalFromIndex = -1
        if (from < 0 || from > history.size) {
            Log.w(TAG, "harvest finished without a usable start index")
            return
        }
        val summary = summaryRaw.trim().take(MAX_INTERNAL_NOTE_CHARS)
        if (summary.isEmpty()) {
            // Keeping the long conversation beats replacing it with nothing.
            Log.w(TAG, "harvest produced no summary; nothing dropped")
            return
        }
        val keepStart = boundaryAtOrBefore(from - KEEP_TAIL_MESSAGES)
        if (keepStart < 2) {
            Log.i(TAG, "harvest has nothing old enough to replace; kept as is")
            return
        }
        val kept = ArrayList<JSONObject>(history.size - keepStart + 2)
        kept.add(history[0])
        kept.add(
            JSONObject().put("role", "assistant")
                .put("content", "$HARVEST_PREFIX$summary"),
        )
        for (i in keepStart until from) kept.add(history[i])

        val dropped = from - keepStart
        history.clear()
        history.addAll(kept)
        // Newest-first tracking of image messages must forget the ones that no
        // longer exist, or [trimImages] would later try to remove an object
        // twice and drop a live message with it.
        imageMessages.retainAll { msg -> history.any { it === msg } }
        photoMessages.retainAll { msg -> history.any { it === msg } }
        lastHarvestAtSize = history.size
        Log.i(
            TAG,
            "harvest done: ${dropped} msgs folded into a ${summary.length}-char summary, " +
                "history now ${history.size} msgs / ${historyChars()} chars",
        )
    }

    /**
     * First index that may start the kept tail: walks back from [upto] to a
     * plain `user` message.
     *
     * The boundary matters for the same reason [trimHistory] insists on whole
     * turns — a `tool` message whose `assistant` parent is gone is a 400 from
     * the API, and it arrives mid-conversation where it takes the session with
     * it.
     */
    private fun boundaryAtOrBefore(upto: Int): Int {
        var i = upto.coerceAtLeast(1).coerceAtMost(history.size - 1)
        while (i > 1 && !isBoundary(history[i])) i--
        return i
    }

    private fun isBoundary(msg: JSONObject): Boolean =
        msg.optString("role") == "user" && msg.opt("content") is String

    /**
     * The clock that rides in on every user message.
     *
     * Follows the device's interface language instead of being pinned to
     * `Locale.CHINA`. An English interface that stamps its own messages "周一"
     * feeds the model a Chinese signal on every single turn — which is exactly
     * the pull [LocalPrompt] §9 is written to resist, and it would be fighting
     * the very rule sitting next to it. The instant is the same either way;
     * only the weekday and the field order move.
     */
    private fun stamp(): String =
        SimpleDateFormat(
            "yyyy-MM-dd EEE HH:mm",
            AppLocale.localeOf(appContext),
        ).format(Date())

    /**
     * The interface language, tagged the way a model reads a language tag:
     * `zh`, `en`.
     *
     * Handed over on the user message rather than interpolated into
     * [LocalPrompt.TEXT] — see the note on constness in its KDoc. This is the
     * value §9 tells the model to fall back on when there is no user utterance
     * to follow, so it must be somewhere the model actually looks, and the
     * bracket at the head of the message is that place.
     *
     * **On the turns where there *is* an utterance it is not sent at all**, and
     * its absence is itself the signal — see the call site for why an inline
     * `ui-language en` beat §9's own precedence rule and answered a Chinese
     * user in English.
     *
     * Empty when the tag is unknown, which `forLanguageTag` can return for a
     * malformed preference; the fallback matches `values/`, the file an
     * unmatched locale resolves to anyway.
     */
    private fun uiLangTag(): String =
        AppLocale.localeOf(appContext).language.ifEmpty { "zh" }

    companion object {
        private const val TAG = "Brain"

        // The per-turn step cap moved to [JarvisBrain.MAX_STEPS] / "max_steps"
        // pref so a user who wants longer tasks can raise it from the settings
        // card. See the runTurn loop and [JarvisBrain.MAX_STEPS].

        /** Lower than the cloud's 10: a local round costs the user a minute. */
        private const val MAX_REPEATS = 3

        private const val MAX_HISTORY = 60

        /**
         * The other half of the context budget. See [historyChars] — 60
         * messages is a lot of chit-chat and very little screenshot, so the
         * character count is what actually protects the window.
         */
        private const val MAX_HISTORY_CHARS = 60_000

        /** Messages left untouched at the tail when a harvest folds the rest in. */
        private const val KEEP_TAIL_MESSAGES = 16

        /** Below this many foldable messages a harvest is not worth a call. */
        private const val MIN_HARVEST_MESSAGES = 8

        /** A conversation shorter than this has nothing to review. */
        private const val MIN_MESSAGES_TO_REVIEW = 6

        /**
         * How much of the persisted scrollback a post-restart sweep rebuilds.
         * The sweep is about the conversation that just went quiet, so the tail
         * is enough; anything older is the notebook's business, not a context
         * window to re-fill.
         */
        private const val REBUILD_MAX_MESSAGES = 40

        /** Caps what a silent turn leaves behind in the history. */
        private const val MAX_INTERNAL_NOTE_CHARS = 900

        /** Marks the message that stands in for the conversation it replaced. */
        private const val HARVEST_PREFIX = "(wrap-up summary of the conversation before this)"

        private const val MAX_IMAGE_MESSAGES = 2
        private const val MAX_IMAGES_PER_STEP = 2
        private const val MAX_PHOTO_MESSAGES = 1
        private const val MAX_TOOL_CHARS = 24_000

        /**
         * What a silent turn is for.
         *
         * Shared by the quiet-hour sweep and the pre-trim harvest: both are
         * "look back over this conversation and put what is worth keeping into
         * the notebook". The difference between them is only what happens to
         * the conversation afterwards — the sweep leaves it alone, the harvest
         * replaces the old part with the summary.
         */
        private const val REVIEW_RULES = """1. A preference / a taboo / a worry / a change in circumstances he said out loud this time → remember(type=user)
2. Something you promised but have not yet recorded → remember(type=feedback) + todo
3. Something dropped half-way (asked but not booked, said he would think about it and nobody followed up) → todo, to arrange one follow-up
4. Something you actually got done for him this time, a route you walked through → remember(type=way), with the task name as name.
   Record only what still holds once the interface changes: which route you took, which route is dead, what you needed from the user on the way, how you could tell it worked.
   No coordinates, not this time's verification code, not this time's order number.
5. Step back and look at this person: what state he is in, what you want to do next, whether your read on him has changed.
   When it has, remember under the same name to overwrite that entry. This one is a judgement left for future you, not a log.
6. A kind of session that has now come up more than once and will come again (practising a language, minding his messages, comparing prices) and is not a scene yet → remember(type=feedback) "propose saving <kind> as a scene next time we do it". Do NOT call save_scene here: scenes are saved only after he says yes (§11), and he is not here.

If this conversation genuinely produced nothing new, record nothing — ending empty-handed is allowed. Forcing one in just dirties the notebook."""

        /**
         * Putting finished topics away. Appended to the sweep only — a harvest
         * already replaces what it folds, so it has nothing to add here.
         *
         * **The model marks the topics; the device only offers the places they
         * can start and end** — the user's turns, numbered. A topic change one
         * minute later is as foldable as one after an hour, which is what the
         * gap-only version could not do and why it looked broken on the tablet.
         *
         * The latest turn can never be inside a fold, since nothing has started
         * after it. Folding is therefore always a little behind the
         * conversation, and that is the design rather than a delay to tune away.
         * See [noteFold] for the mechanical half.
         */
        private const val TOPIC_RULES = """

PUTTING FINISHED TOPICS AWAY — the user's turns in this conversation, numbered:
%s

A conversation often holds several topics: he had you build a timer, then asked about the weather, then about a trip.
A topic that is clearly over is worth putting away: it stops costing room, and it can be read back word for word later.
Decide where each topic begins and ends, and for each one that is finished call `fold_topic` with:
- `from_turn` / `to_turn` — the first and the last U-number of that topic (inclusive). Use the numbers above;
  everything you and the tools said in between goes with them.
- `title` — what it was about, in his words where you have them. 「番茄钟」「三款扫地机器人比价」, not 「用户询问产品信息」.
- `summary` — four short lines, and the last one is not optional:
    What it was about / where it got to / how it ended / **what you have left out**.
  The last line is the door: it tells future-you the summary is not the whole story, so a question about
  a detail gets answered by reading it back with `get_topic` instead of from this paragraph.

Fold a topic when:
- the subject clearly CHANGED after it — a different request, not a follow-up to the same one
  (「做个番茄钟」→「改好看点」 is ONE topic; 「做个番茄钟」→「今天天气怎么样」 is two);
- and nothing in it is still hanging — an unanswered question, a request you did not finish.

Never fold the latest turn: nothing has started after it, so you cannot tell it is over.
When unsure whether something is finished, leave it — leaving it costs a little room, folding something live loses it.
Up to three topics per review. If `fold_topic` refuses, the reason names the condition; do not retry the same numbers."""

        /** The quiet-hour review. Fired by [Scheduler.armSweepIn]. */
        private const val SWEEP_INSTRUCTION =
            "(to yourself · this conversation has been quiet for a while, the user has probably gone)\n" +
                "You are not facing the user now, and nobody is watching you. Go back over the conversation above, put only what should be kept into the notebook, and stop.\n" +
                "Do not reply to the user, make no sound, do not touch the device — touching the device will be refused.\n\n" +
                REVIEW_RULES

        /**
         * The pre-trim review. Same job as the sweep, plus the summary that
         * takes the place of everything about to be dropped.
         */
        private const val HARVEST_INSTRUCTION =
            "(to yourself · the context is nearly full, time to wrap up)\n" +
                "You are not facing the user now, and nobody is watching you. Go back over the conversation above, and put only what should be kept into the notebook.\n" +
                "Do not reply to the user, make no sound, do not touch the device — touching the device will be refused.\n\n" +
                REVIEW_RULES +
                "\n\n7. The last step (in this turn's final message) is a summary of no more than 300 words: what has happened so far, " +
                "how far it got, what the next step is, and whether anything is hanging without an answer.\n" +
                "The conversation above is about to be deleted from the context, leaving only your summary, so do not write a log — " +
                "write \"what future-you must know in order to take over\".\n" +
                "Finish items 1-6 first, and write that summary last."

        /** How long a topic summary may be. Long enough to carry "where it got to". */
        private const val MAX_TOPIC_SUMMARY_CHARS = 1200

        /** See [noteFold]: enough to tidy a long morning, few enough to read. */
        private const val MAX_FOLDS_PER_REVIEW = 3

        /** How the stand-in for a folded topic begins; see [isFoldMarker]. */
        private const val FOLD_MARKER_PREFIX = "(earlier in this conversation — "

        private const val DEFAULT_TOOL_TIMEOUT_MS = 60_000L

        private const val TIMEOUT_SLACK_MS = 10_000L
    }
}
