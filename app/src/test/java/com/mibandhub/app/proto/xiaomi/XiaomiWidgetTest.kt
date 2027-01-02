package com.mibandhub.app.proto.xiaomi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手环小组件（卡片）的离线单测：真实 GET 51 应答解析 + SET 52 报文形状。
 *
 * 报文样本取自 8 Pro（固件 1.6.113）实测：4 张卡片，第一张是「天气 + 户外跑步」。
 */
class XiaomiWidgetTest {

    /** GET_WIDGET_GROUP_LIST(51) 的真实应答（214 字节）。 */
    private val realGroupListResponse = (
        "08 02 10 33 22 cf 01 e2 01 cb 01 0a 21 08 01 10 80 40 1a 0f 08 04 10 0d 18 c1 50 22 06 " +
            "e5 a4 a9 e6 b0 94 1a 09 08 02 10 10 18 a1 12 28 01 0a 38 08 02 10 80 10 1a 0f 08 04 " +
            "10 03 18 c2 22 22 06 e5 bf 83 e7 8e 87 1a 0f 08 01 10 14 18 91 38 22 06 e8 a1 80 e6 " +
            "b0 a7 1a 0f 08 01 10 06 18 91 42 22 06 e7 9d a1 e7 9c a0 0a 41 08 03 10 80 08 1a 15 " +
            "08 01 10 25 18 91 68 22 0c e5 be ae e4 bf a1 e6 94 af e4 bb 98 1a 12 08 01 10 20 18 " +
            "91 60 22 09 e6 94 af e4 bb 98 e5 ae 9d 1a 0f 08 04 10 12 18 c1 72 22 06 e9 9f b3 e4 " +
            "b9 90 0a 1d 08 04 10 80 80 01 1a 15 08 05 10 13 18 d1 58 22 0c e5 b0 8f e7 88 b1 e5 " +
            "90 8c e5 ad a6 10 01 1a 08 08 01 10 04 18 80 f8 01"
        ).split(" ").map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun parse_real_widget_group_response() {
        val pb = PbReader(realGroupListResponse)
        assertEquals(XiaomiCommands.TYPE_SYSTEM, pb.int(1))
        assertEquals(XiaomiCommands.SYS_GET_WIDGET_GROUP_LIST, pb.int(2))
        val list = XiaomiWidgetGroupList.parse(pb.message(4)!!.message(28)!!)

        assertEquals(4, list.groups.size)
        assertTrue(list.full)
        assertEquals(1, list.minGroupNumber)
        assertEquals(4, list.maxGroupNumber)
        assertEquals(31744, list.supportGroupStyles)
        assertEquals(listOf(8192, 2048, 1024, 16384), list.groups.map { it.style })
        assertEquals(listOf("天气", "户外跑步"), list.groups[0].widgets.map { it.label })
        assertEquals(listOf("心率", "血氧", "睡眠"), list.groups[1].widgets.map { it.label })
        assertEquals(listOf("微信支付", "支付宝", "音乐"), list.groups[2].widgets.map { it.label })
        assertEquals(listOf("小爱同学"), list.groups[3].widgets.map { it.label })

        // 运动类小组件：function=16，sport_type=1（户外跑步），name 为空
        val sport = list.groups[0].widgets[1]
        assertEquals(XiaomiWidget.FUNCTION_SPORT, sport.function)
        assertEquals(1, sport.sportType)
        assertEquals("2:16:2337:1", sport.key)
        assertEquals("4:13:10305:0", list.groups[0].widgets[0].key)
    }

    @Test
    fun set_command_carries_single_group_without_full_or_config() {
        val group = XiaomiWidgetGroup(
            sequency = 1,
            style = 8192,
            widgets = listOf(
                XiaomiWidget(style = 4, function = 13, subType = 10305, name = "天气"),
                XiaomiWidget(style = 2, function = 2, subType = 3106, name = "步数"),
            ),
        )
        val bytes = XiaomiCommands.systemSetWidgetGroups(
            XiaomiWidgetGroupList(groups = listOf(group), full = false),
        )
        val pb = PbReader(bytes)
        assertEquals(XiaomiCommands.TYPE_SYSTEM, pb.int(1))
        assertEquals(XiaomiCommands.SYS_SET_WIDGET_GROUP_LIST, pb.int(2))
        val listPb = pb.message(4)!!.message(28)!!
        assertFalse("SET 不带 full", listPb.has(2))
        assertFalse("SET 不带 config", listPb.has(3))
        val groups = listPb.messages(1)
        assertEquals(1, groups.size)
        val g = XiaomiWidgetGroup.parse(groups[0])
        assertEquals(1, g.sequency)
        assertEquals(8192, g.style)
        assertEquals(listOf("天气", "步数"), g.widgets.map { it.label })
        assertEquals(listOf("4:13:10305:0", "2:2:3106:0"), g.widgets.map { it.key })
    }
}
