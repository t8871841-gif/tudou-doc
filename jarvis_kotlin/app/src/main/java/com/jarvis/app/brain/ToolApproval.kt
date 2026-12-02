package com.jarvis.app.brain

/**
 * 第 110 批：工具审批关卡（FoneClaw 审批模型的前置钩子）。
 *
 * FoneClaw 给每个工具定风险分级：LOW 自动放行，SENSITIVE_READ /
 * DEVICE_CONTROL / EXTERNAL_EFFECT / DESTRUCTIVE 一律要审批。
 * Jarvis 现在还没有按工具审批的概念——这道关先占位，恒返回 true
 * （全部自动放行，行为与以前一致）；下一批（功能 3：工具审批设置）
 * 接上真正的设置（自动 / 要确认 / 拒绝）后，check() 按工具名查那
 * 份设置，dispatch() 门口已经调了它，不用再改分发器。
 *
 * 参数传的是分发键（method，如 device.sms.send），它是工具在
 * Jarvis 里的唯一身份，与 ToolSchemas.methodOf 是一一对应的。
 */
object ToolApproval {
    fun check(toolName: String): Boolean = true
}
