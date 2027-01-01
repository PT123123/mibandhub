package com.mibandhub.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UsageStats 兜底靠 Activity 类名判断「来电界面被拉到前台」。
 *
 * 这里把 QQ/微信已知的类名和几条容易误判的普通页面固定下来：
 * 收紧匹配比放宽重要 —— 误判会把普通聊天/视频播放变成手环来电页。
 */
class CallActivityMatcherTest {

    @Test
    fun `QQ 响铃页与接通后的页面区分开`() {
        assertTrue(isCallActivity("com.tencent.mobileqq", "com.tencent.av.ui.VideoInviteActivity"))
        assertTrue(isCallActivity("com.tencent.tim", "com.tencent.av.ui.VoiceInviteActivity"))
        // 接通后的通话页不是「响铃页」，不能当新来电
        assertFalse(isCallActivity("com.tencent.mobileqq", "com.tencent.av.ui.VChatActivity"))
        assertFalse(isCallActivity("com.tencent.mobileqq", "com.tencent.mobileqq.activity.ChatActivity"))
    }

    @Test
    fun `微信只看 voip 插件页面`() {
        assertTrue(isCallActivity("com.tencent.mm", "com.tencent.mm.plugin.voip.ui.VideoActivity"))
        assertTrue(isCallActivity("com.tencent.mm", "com.tencent.mm.plugin.voip.ui.InviteActivity"))
        // 普通聊天、视频播放、朋友圈不能误判
        assertFalse(isCallActivity("com.tencent.mm", "com.tencent.mm.ui.chatting.ChattingUI"))
        assertFalse(isCallActivity("com.tencent.mm", "com.tencent.mm.plugin.video.ui.VideoPlayerUI"))
        assertFalse(isCallActivity("com.tencent.mm", "com.tencent.mm.plugin.sns.ui.SnsTimeLineUI"))
    }

    @Test
    fun `其他应用不参与`() {
        assertFalse(isCallActivity("com.example.app", "com.example.CallActivity"))
        assertFalse(isCallActivity("com.android.dialer", "com.android.dialer.InCallActivity"))
    }
}
