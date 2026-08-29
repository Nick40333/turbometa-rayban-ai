package com.smartview.glassai.alaya

import org.junit.Assert.assertEquals
import org.junit.Test

class VisionTierRouterTest {
    private val router = VisionTierRouter()

    @Test fun `offline Alaya always uses provider fallback`() {
        val context = RoutingContext(AlayaVisionMode.ALAYA_AGENT, paired = true, gatewayReady = false)
        assertEquals(VisionTier.FALLBACK, router.route("记住这是我的药盒", context))
    }

    @Test fun `unpaired Alaya always uses provider fallback`() {
        val context = RoutingContext(AlayaVisionMode.FAST, paired = false, gatewayReady = true)
        assertEquals(VisionTier.FALLBACK, router.route("看看这是什么", context))
    }

    @Test fun `fast preference always selects level one`() {
        val context = RoutingContext(AlayaVisionMode.FAST, paired = true, gatewayReady = true)
        assertEquals(VisionTier.LEVEL_1, router.route("记住这是我的药盒", context))
    }

    @Test fun `agent preference always selects level two`() {
        val context = RoutingContext(AlayaVisionMode.ALAYA_AGENT, paired = true, gatewayReady = true)
        assertEquals(VisionTier.LEVEL_2, router.route("看看这是什么", context))
    }

    @Test fun `auto sends memory and action requests to level two`() {
        val context = RoutingContext(AlayaVisionMode.AUTO, paired = true, gatewayReady = true)
        listOf("记住这是我的药盒", "比较这两个商品", "结合刚才的内容继续分析", "提醒我晚上吃药")
            .forEach { assertEquals(it, VisionTier.LEVEL_2, router.route(it, context)) }
    }

    @Test fun `auto keeps one shot descriptions in level one`() {
        val context = RoutingContext(AlayaVisionMode.AUTO, paired = true, gatewayReady = true)
        listOf("看看这是什么", "读一下上面的字", "前面是什么颜色")
            .forEach { assertEquals(it, VisionTier.LEVEL_1, router.route(it, context)) }
    }

    @Test fun `ambiguous empty utterance defaults to level one`() {
        val context = RoutingContext(AlayaVisionMode.AUTO, paired = true, gatewayReady = true)
        assertEquals(VisionTier.LEVEL_1, router.route("", context))
    }
}
