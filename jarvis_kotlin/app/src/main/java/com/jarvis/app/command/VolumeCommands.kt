package com.jarvis.app.command

import android.content.Context
import android.media.AudioManager

/**
 * 第 114 批：FoneClaw 音量工具的执行器（volume_* 六个，目录 1:1）。
 *
 * 与已有的 set_volume（device.volume，只管媒体音量、0..max 刻度）的
 * 区别：这六个按目录走——任意音频流、百分比、上下一格、单流静音、
 * 全流静音、响铃模式。改完都读回再报，到底/到顶时如实说没变。
 * 静音只改流的静音状态，不改响铃模式（目录原话）；响铃模式切静音被
 * 系统拒绝时，按目录退路把全部音频流静音（而不是谎报已静音）。
 */
object VolumeCommands {

    private val STREAMS = listOf(
        "music" to AudioManager.STREAM_MUSIC,
        "ring" to AudioManager.STREAM_RING,
        "alarm" to AudioManager.STREAM_ALARM,
        "notification" to AudioManager.STREAM_NOTIFICATION,
        "call" to AudioManager.STREAM_VOICE_CALL,
        "system" to AudioManager.STREAM_SYSTEM,
    )

    private val STREAM_LABELS = mapOf(
        "music" to "媒体",
        "ring" to "铃声",
        "alarm" to "闹钟",
        "notification" to "通知",
        "call" to "通话",
        "system" to "系统",
    )

    private fun audioManager(ctx: Context): AudioManager =
        ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** 流名字归一化：music/media、ring/ringer、alarm、notification、call、system。 */
    private fun streamOf(raw: String): Pair<String, Int>? {
        val s = raw.trim().lowercase()
        val key = when (s) {
            "", "music", "media", "multimedia" -> "music"
            "ring", "ringer" -> "ring"
            "alarm" -> "alarm"
            "notification", "notify" -> "notification"
            "call", "voice_call", "voicecall" -> "call"
            "system" -> "system"
            else -> return null
        }
        val code = STREAMS.first { it.first == key }.second
        return key to code
    }

    private fun streamNames(): String = "music / ring / alarm / notification / call / system"

    private fun pctOf(am: AudioManager, stream: Int): Int {
        val max = am.getStreamMaxVolume(stream)
        if (max <= 0) return 0
        return am.getStreamVolume(stream) * 100 / max
    }

    private fun ringerText(am: AudioManager): String = when (am.ringerMode) {
        AudioManager.RINGER_MODE_SILENT -> "静音"
        AudioManager.RINGER_MODE_VIBRATE -> "振动"
        AudioManager.RINGER_MODE_NORMAL -> "正常"
        else -> "未知"
    }

    // ---------- volume_status ----------

    /** 全部音频流的音量（百分比 + 是否静音）与当前响铃模式。只读。 */
    fun volumeStatus(ctx: Context): String {
        val am = audioManager(ctx)
        val sb = StringBuilder("音量（响铃模式：${ringerText(am)}）：\n")
        for ((key, code) in STREAMS) {
            val label = STREAM_LABELS[key] ?: key
            val muted = if (am.isStreamMute(code)) "已静音" else "未静音"
            sb.append("$label：${pctOf(am, code)}%（$muted）\n")
        }
        return sb.toString().trimEnd()
    }

    // ---------- volume_set_stream ----------

    /** 把一个音频流设到指定百分比（0..100），改完读回再报。 */
    fun setStream(ctx: Context, stream: String, percent: Int): String {
        val (key, code) = streamOf(stream)
            ?: return "volume_set_stream 的 stream 不认识「$stream」，用 ${streamNames()}"
        if (percent !in 0..100) return "音量百分比要在 0 到 100 之间"
        val am = audioManager(ctx)
        val max = am.getStreamMaxVolume(code)
        val v = (percent * max / 100).coerceIn(0, max)
        runCatching { am.setStreamVolume(code, v, AudioManager.FLAG_SHOW_UI) }
        val actual = pctOf(am, code)
        val label = STREAM_LABELS[key] ?: key
        // 音量是按系统步进取整的，读回的百分比和要的不完全相等是正常的；
        // 只有“要了非零、读回却是 0”才算系统没吃下。
        return if (percent > 0 && actual == 0) {
            "$label 音量没设成，系统没吃下这个值"
        } else {
            "$label 音量已设到 $actual%"
        }
    }

    // ---------- volume_adjust_stream ----------

    /** 把一个音频流调高/调低一格（系统步进），改完读回再报。 */
    fun adjustStream(ctx: Context, stream: String, direction: String): String {
        val (key, code) = streamOf(stream)
            ?: return "volume_adjust_stream 的 stream 不认识「$stream」，用 ${streamNames()}"
        val dir = when (direction.trim().lowercase()) {
            "up", "raise", "louder", "increase", "调高", "调大" -> AudioManager.ADJUST_RAISE
            "down", "lower", "quieter", "decrease", "调低", "调小" -> AudioManager.ADJUST_LOWER
            else -> return "volume_adjust_stream 的 direction 只要 up 或 down"
        }
        val am = audioManager(ctx)
        val before = pctOf(am, code)
        runCatching { am.adjustStreamVolume(code, dir, AudioManager.FLAG_SHOW_UI) }
        val after = pctOf(am, code)
        val label = STREAM_LABELS[key] ?: key
        if (after == before) {
            val edge = if (dir == AudioManager.ADJUST_RAISE) "已经是最大了" else "已经是最小了"
            return "$label 音量没变，$edge（$after%）"
        }
        return "$label 音量从 $before% 调到 $after%"
    }

    // ---------- volume_set_stream_muted ----------

    /** 静音/取消静音一个音频流（只改流的静音状态，不改响铃模式）。 */
    fun setStreamMuted(ctx: Context, stream: String, muted: Boolean): String {
        val (key, code) = streamOf(stream)
            ?: return "volume_set_stream_muted 的 stream 不认识「$stream」，用 ${streamNames()}"
        val am = audioManager(ctx)
        runCatching {
            am.adjustStreamVolume(
                code,
                if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
                0,
            )
        }
        val actual = am.isStreamMute(code)
        val label = STREAM_LABELS[key] ?: key
        return if (actual != muted) {
            "$label 音量静音状态没改成（系统没吃下）"
        } else {
            "$label 音量已${if (muted) "静音" else "取消静音"}"
        }
    }

    // ---------- volume_set_all_streams_muted ----------

    /** 全部音频流静音/取消静音，逐个报哪些真变了。 */
    fun setAllStreamsMuted(ctx: Context, muted: Boolean): String {
        val am = audioManager(ctx)
        val changed = ArrayList<String>()
        val unchanged = ArrayList<String>()
        for ((key, code) in STREAMS) {
            val label = STREAM_LABELS[key] ?: key
            val before = am.isStreamMute(code)
            runCatching {
                am.adjustStreamVolume(
                    code,
                    if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
                    0,
                )
            }
            if (am.isStreamMute(code) != before) changed.add(label) else unchanged.add(label)
        }
        val want = if (muted) "静音" else "取消静音"
        return if (changed.isEmpty()) {
            "全部音频流本来就已经是${if (muted) "静音" else "非静音"}状态，没变"
        } else {
            "已把 ${changed.joinToString("、")} ${want}" +
                if (unchanged.isNotEmpty()) "；${unchanged.joinToString("、")}没变" else ""
        }
    }

    // ---------- volume_set_ringer_mode ----------

    /**
     * 设手机响铃模式：normal / vibrate / silent。切静音被系统拒绝时，
     * 按目录退路把全部音频流静音（而不是谎报已静音）。
     */
    fun setRingerMode(ctx: Context, mode: String): String {
        val want = when (mode.trim().lowercase()) {
            "normal", "ring", "响铃", "正常" -> AudioManager.RINGER_MODE_NORMAL
            "vibrate", "vibration", "振动" -> AudioManager.RINGER_MODE_VIBRATE
            "silent", "mute", "静音" -> AudioManager.RINGER_MODE_SILENT
            else -> return "volume_set_ringer_mode 的 mode 只要 normal / vibrate / silent"
        }
        val am = audioManager(ctx)
        runCatching { am.ringerMode = want }
        if (am.ringerMode == want) {
            return "响铃模式已设为${ringerText(am)}"
        }
        if (want == AudioManager.RINGER_MODE_SILENT) {
            // 退路：响铃模式写不进去时，改静音全部音频流（目录原话）。
            setAllStreamsMuted(ctx, true)
            return "响铃模式系统没吃下（读回是${ringerText(am)}），已退而把全部音频流静音了"
        }
        return "响铃模式没设成：系统把模式顶回了${ringerText(am)}"
    }
}
