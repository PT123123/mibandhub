package com.mibandhub.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QQ 来电页的「文字兜底识别」：Activity 名对不上时，靠屏幕上同时出现
 * 接听 + 拒绝/挂断两个动作来判断。这里把边界固定下来，避免以后
 * 放宽条件后把普通聊天误判成来电。
 */
class QqCallLabelsTest {

    @Test
    fun `接听与拒绝同时出现才算来电页`() {
        assertTrue(hasCallButtonLabels(listOf("接听", "拒绝")))
        assertTrue(hasCallButtonLabels(listOf("点击接听", "挂断")))
        assertTrue(hasCallButtonLabels(listOf("接听，按钮", "拒接，按钮")))
    }

    @Test
    fun `只有一个动作不算来电页`() {
        assertFalse(hasCallButtonLabels(listOf("接听")))
        assertFalse(hasCallButtonLabels(listOf("拒绝")))
        assertFalse(hasCallButtonLabels(emptyList()))
    }

    @Test
    fun `普通聊天文字不会误判`() {
        assertFalse(
            hasCallButtonLabels(
                listOf(
                    "张三邀请你语音通话",
                    "上次通话时长 3 分钟",
                    "你好，刚才没接听到电话",
                ),
            ),
        )
    }
}
