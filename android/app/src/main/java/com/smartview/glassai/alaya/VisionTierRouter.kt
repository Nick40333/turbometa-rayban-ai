package com.smartview.glassai.alaya

class VisionTierRouter {
    private val agentSignals = listOf(
        "记住", "记一下", "查找", "搜索", "比较", "规划", "计划",
        "提醒", "执行", "发送", "创建", "继续分析", "结合刚才", "根据刚才",
    )

    fun route(utterance: String, context: RoutingContext): VisionTier {
        if (!context.paired || !context.gatewayReady) return VisionTier.FALLBACK
        return when (context.mode) {
            AlayaVisionMode.FAST -> VisionTier.LEVEL_1
            AlayaVisionMode.ALAYA_AGENT -> VisionTier.LEVEL_2
            AlayaVisionMode.AUTO -> if (agentSignals.any(utterance::contains)) {
                VisionTier.LEVEL_2
            } else {
                VisionTier.LEVEL_1
            }
        }
    }
}
