package com.mibandhub.app.proto.xiaomi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneId

/**
 * 小米 Vela 协议核心的离线单测：protobuf 编解码、SPP 帧、AES-CCM / 认证派生。
 *
 * 参考值（CCM 密文、认证密钥块、CRC16）由独立实现（Node.js crypto / OpenSSL）算出后
 * 硬编码在这里 —— 防止「加解密两边一起错」还能自洽通过。
 */
class XiaomiProtocolTest {

    // ------------------------------------------------------------------
    // protobuf
    // ------------------------------------------------------------------

    @Test
    fun protobuf_roundtrip_command() {
        val nonce = ByteArray(16) { it.toByte() }
        val bytes = XiaomiCommands.authPhoneNonce(nonce)
        val pb = PbReader(bytes)
        assertEquals(XiaomiCommands.TYPE_AUTH, pb.int(1))
        assertEquals(XiaomiCommands.AUTH_NONCE, pb.int(2))
        val auth = pb.message(3)
        assertNotNull(auth)
        val phoneNonce = auth!!.message(30)
        assertNotNull(phoneNonce)
        assertArrayEquals(nonce, phoneNonce!!.bytes(1))
    }

    @Test
    fun protobuf_notification_fields() {
        val bytes = XiaomiCommands.notificationSend(
            packageName = "com.example.app",
            appName = "示例",
            title = "标题",
            body = "正文",
            timestamp = "20260101T120000",
            id = 42,
            isCall = false,
            key = "0|pkg|1|null|1",
            openOnPhone = true,
        )
        val pb = PbReader(bytes)
        assertEquals(XiaomiCommands.TYPE_NOTIFICATION, pb.int(1))
        assertEquals(XiaomiCommands.NOTIF_SEND, pb.int(2))
        val n3 = pb.message(9)!!.message(3)!!.message(1)!!
        assertEquals("com.example.app", n3.string(1))
        assertEquals("示例", n3.string(2))
        assertEquals("标题", n3.string(3))
        assertEquals("正文", n3.string(5))
        assertEquals("20260101T120000", n3.string(6))
        assertEquals(42, n3.int(7))
        assertEquals("0|pkg|1|null|1", n3.string(12))
        assertTrue(n3.bool(13))
    }

    @Test
    fun protobuf_schedule_reminders() {
        val reminder = XiaomiReminder(
            id = 3,
            year = 2027, month = 1, day = 9,
            hour = 7, minute = 30,
            repeatMode = XiaomiReminder.REPEAT_WEEKLY,
            repeatFlags = XiaomiAlarm.MON_BIT or XiaomiAlarm.WED_BIT,
            title = "交房租",
        )

        // CREATE：type=17 subtype=15，createReminder(14) 只带 ReminderDetails
        val create = PbReader(XiaomiCommands.scheduleCreateReminder(reminder))
        assertEquals(XiaomiCommands.TYPE_SCHEDULE, create.int(1))
        assertEquals(XiaomiCommands.SCHED_REMINDERS_CREATE, create.int(2))
        val details = create.message(19)!!.message(14)!!
        val date = details.message(1)!!
        assertEquals(2027, date.int(1))
        assertEquals(1, date.int(2))
        assertEquals(9, date.int(3))
        val time = details.message(2)!!
        assertEquals(7, time.int(1))
        assertEquals(30, time.int(2))
        assertEquals(XiaomiReminder.REPEAT_WEEKLY, details.int(3))
        assertEquals(XiaomiAlarm.MON_BIT or XiaomiAlarm.WED_BIT, details.int(4))
        assertEquals("交房租", details.string(5))

        // EDIT：subtype=17，editReminder(15) 带 id + 详情
        val edit = PbReader(XiaomiCommands.scheduleEditReminder(reminder))
        assertEquals(XiaomiCommands.SCHED_REMINDERS_EDIT, edit.int(2))
        val edited = edit.message(19)!!.message(15)!!
        assertEquals(3, edited.int(1))
        assertEquals("交房租", edited.message(2)!!.string(5))

        // DELETE：subtype=18，deleteReminder(17) 是 repeated id
        val delete = PbReader(XiaomiCommands.scheduleDeleteReminders(listOf(3, 5)))
        assertEquals(XiaomiCommands.SCHED_REMINDERS_DELETE, delete.int(2))
        val ids = delete.message(19)!!.message(17)!!
        assertEquals(listOf(3L, 5L), ids.uintList(1))
    }

    @Test
    fun protobuf_clock_and_heart_rate() {
        val clock = PbReader(
            XiaomiCommands.systemClock(
                year = 2026, month = 12, day = 30, hour = 9, minute = 5, second = 7, millisecond = 123,
                zoneOffsetQuarterHours = 32, dstOffsetQuarterHours = 0, timezoneName = "Asia/Shanghai",
                isNot24Hour = false,
            ),
        )
        val sys = clock.message(4)!!.message(4)!! // Command.system -> System.clock
        val date = sys.message(1)!!
        assertEquals(2026, date.int(1))
        assertEquals(12, date.int(2))
        assertEquals(30, date.int(3))
        val time = sys.message(2)!!
        assertEquals(9, time.int(1))
        assertEquals(5, time.int(2))
        assertEquals(7, time.int(3))
        val tz = sys.message(3)!!
        assertEquals(32, tz.sint(1))
        assertEquals("Asia/Shanghai", tz.string(3))

        val hr = PbReader(XiaomiCommands.healthHeartRateSet(true, 0, false, false, 0, 0))
        val h = hr.message(10)!!.message(8)!!
        assertTrue(h.bool(1))
        assertEquals(0, h.int(2))
    }

    // ------------------------------------------------------------------
    // AES-CCM / 认证派生
    // ------------------------------------------------------------------

    @Test
    fun ccm_matches_reference_vector() {
        val key = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { (0x10 + it).toByte() }
        val plaintext = "hello xiaomi ccm".toByteArray(Charsets.UTF_8)
        val expected = "4bd0d5cc2dd455db6bc312a95407b8eb61f9d213".hexToBytes()
        val encrypted = XiaomiCrypto.aesCcmEncrypt(key, nonce, plaintext)
        assertArrayEquals(expected, encrypted)
        assertArrayEquals(plaintext, XiaomiCrypto.aesCcmDecrypt(key, nonce, encrypted))
    }

    @Test
    fun ccm_tampered_tag_rejected() {
        val key = ByteArray(16) { 0x11 }
        val nonce = ByteArray(12) { 0x22 }
        val encrypted = XiaomiCrypto.aesCcmEncrypt(key, nonce, "abc".toByteArray())
        encrypted[encrypted.size - 1] = (encrypted[encrypted.size - 1].toInt() xor 1).toByte()
        var failed = false
        try {
            XiaomiCrypto.aesCcmDecrypt(key, nonce, encrypted)
        } catch (e: IllegalArgumentException) {
            failed = true
        }
        assertTrue("改过的 tag 必须校验失败", failed)
    }

    @Test
    fun auth_keys_match_reference() {
        val secret = "00112233445566778899aabbccddeeff".hexToBytes()
        val phone = "0102030405060708090a0b0c0d0e0f10".hexToBytes()
        val watch = "1112131415161718191a1b1c1d1e1f20".hexToBytes()
        val expected = (
            "a8d7d1565376df45c75154e1da8e905d26e43f5e20fa70a5fd17e3f57a874d84" +
                "2bf855c5673f4e22fdaa959d0c2368e656d5140cee0ffd0aca44bdea91dac69c"
            ).hexToBytes()
        assertArrayEquals(expected, XiaomiCrypto.deriveAuthKeys(secret, phone, watch))
        assertEquals(32, XiaomiCrypto.authConfirmation(expected.copyOfRange(16, 32), phone, watch).size)
    }

    @Test
    fun aes_ctr_is_involution() {
        val key = ByteArray(16) { (it * 3).toByte() }
        val data = "v2 encrypted protobuf payload".toByteArray()
        val enc = XiaomiCrypto.aesCtr(key, key, data)
        assertArrayEquals(data, XiaomiCrypto.aesCtr(key, key, enc))
    }

    // ------------------------------------------------------------------
    // SPP 帧
    // ------------------------------------------------------------------

    @Test
    fun spp_crc16_standard_check_value() {
        assertEquals(0xBB3D, XiaomiSpp.crc16("123456789".toByteArray(Charsets.US_ASCII)))
        assertEquals(0xBB0E, XiaomiSpp.crc16(byteArrayOf(1, 2, 3, 4, 5)))
    }

    @Test
    fun spp_v1_roundtrip() {
        val payload = byteArrayOf(0x10, 0x01, 0x01, 0x02, 0x03)
        val frame = XiaomiSpp.encodeV1(
            rawChannel = XiaomiSpp.V1_CH_PROTO_TX,
            opCode = XiaomiSpp.V1_OP_SEND,
            frameSerial = 7,
            dataType = XiaomiSpp.V1_DATA_AUTH,
            payload = payload,
            needsResponse = true,
        )
        assertEquals(frame.size, XiaomiSpp.v1FrameSize(frame))
        val decoded = XiaomiSpp.decodeV1(frame)
        assertNotNull(decoded)
        assertEquals(XiaomiSpp.V1_CH_PROTO_TX, decoded!!.rawChannel)
        assertEquals(7, decoded.frameSerial)
        assertEquals(XiaomiSpp.V1_DATA_AUTH, decoded.dataType)
        assertTrue(decoded.needsResponse)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun spp_v2_roundtrip_and_crc_reject() {
        val payload = XiaomiSpp.encodeV2Data(
            XiaomiSpp.V2_CH_PROTO,
            XiaomiSpp.V2_OP_ENCRYPTED,
            byteArrayOf(9, 8, 7, 6),
        )
        val frame = XiaomiSpp.encodeV2(XiaomiSpp.V2_TYPE_DATA, 3, payload)
        assertEquals(frame.size, XiaomiSpp.v2FrameSize(frame))
        val decoded = XiaomiSpp.decodeV2(frame)
        assertNotNull(decoded)
        assertEquals(XiaomiSpp.V2_TYPE_DATA, decoded!!.type)
        assertEquals(3, decoded.seq)
        val data = XiaomiSpp.decodeV2Data(decoded.payload)!!
        assertEquals(XiaomiSpp.V2_CH_PROTO, data.channel)
        assertEquals(XiaomiSpp.V2_OP_ENCRYPTED, data.opCode)
        assertArrayEquals(byteArrayOf(9, 8, 7, 6), data.payload)

        val corrupted = frame.copyOf()
        corrupted[corrupted.size - 1] = (corrupted[corrupted.size - 1].toInt() xor 0x55).toByte()
        assertEquals(null, XiaomiSpp.decodeV2(corrupted))
    }

    // ------------------------------------------------------------------
    // 活动文件解析
    // ------------------------------------------------------------------

    @Test
    fun file_id_roundtrip() {
        val id = XiaomiActivity.FileId(
            timestampSeconds = 1_767_225_600L,
            timezone = 32,
            version = 2,
            type = XiaomiActivity.TYPE_ACTIVITY,
            subtype = XiaomiActivity.SUBTYPE_SLEEP_STAGES,
            detailType = XiaomiActivity.DETAIL_DETAILS,
        )
        val bytes = id.toBytes()
        assertEquals(7, bytes.size)
        val parsed = XiaomiActivity.FileId.from(bytes)!!
        assertEquals(id.key(), parsed.key())
        assertEquals(32, parsed.timezone)
        assertEquals(XiaomiActivity.SUBTYPE_SLEEP_STAGES, parsed.subtype)
    }

    @Test
    fun sleep_stages_v2_builds_one_night() {
        val zone = ZoneId.of("UTC")
        val bed = Instant.parse("2026-01-01T23:00:00Z").epochSecond
        val wake = Instant.parse("2026-01-02T02:00:00Z").epochSecond
        val fileId = XiaomiActivity.FileId(
            timestampSeconds = bed,
            timezone = 0,
            version = 2,
            type = XiaomiActivity.TYPE_ACTIVITY,
            subtype = XiaomiActivity.SUBTYPE_SLEEP_STAGES,
            detailType = XiaomiActivity.DETAIL_DETAILS,
        )
        val out = java.io.ByteArrayOutputStream()
        out.write(fileId.toBytes()) // 7
        out.write(0) // padding
        out.write(ByteArray(7) { 0xFF.toByte() }) // unk1
        writeShortLe(out, 180) // sleepDuration
        writeIntLe(out, bed.toInt())
        writeIntLe(out, wake.toInt())
        out.write(byteArrayOf(0, 0, 0)) // unk2
        writeShortLe(out, 60) // deep
        writeShortLe(out, 60) // light
        writeShortLe(out, 60) // rem
        writeShortLe(out, 0) // wake
        out.write(0) // unk3
        // 时间线：23:00 浅睡 → 00:00 深睡 → 01:00 REM → 02:00 清醒
        listOf(
            Instant.parse("2026-01-01T23:00:00Z").epochSecond to 3,
            Instant.parse("2026-01-02T00:00:00Z").epochSecond to 2,
            Instant.parse("2026-01-02T01:00:00Z").epochSecond to 4,
            Instant.parse("2026-01-02T02:00:00Z").epochSecond to 5,
        ).forEach { (ts, phase) ->
            writeIntLe(out, ts.toInt())
            out.write(phase)
        }
        // 末尾 4 字节 CRC（解析器会按剩余 <5 字节忽略）
        writeIntLe(out, 0)

        val parsed = XiaomiActivity.parse(fileId, out.toByteArray(), zone)
        assertEquals(180, parsed.samples.size)
        assertEquals(60, parsed.samples.count { it.deepLevel > 42 })
        assertEquals(60, parsed.samples.count { it.remLevel > 55 })
        assertEquals(60, parsed.samples.count { it.hasSleepStage && it.deepLevel <= 42 && it.remLevel <= 55 })
        val nights = com.mibandhub.app.proto.ActivitySync.nightsFromSamples(parsed.samples)
        assertEquals(1, nights.size)
        val night = nights[0]
        assertEquals(180, night.totalMinutes)
        assertEquals(60, night.deepMinutes)
        assertEquals(60, night.lightMinutes)
        assertEquals(60, night.remMinutes)
        assertEquals(23 * 60, night.bedMinutes)
        assertEquals(2 * 60, night.wakeMinutes)
        assertEquals(Instant.parse("2026-01-02T00:00:00Z").atZone(zone).toLocalDate().toEpochDay(), night.epochDay)
    }

    @Test
    fun daily_details_parses_steps_and_heart_rate() {
        val zone = ZoneId.of("UTC")
        val fileId = XiaomiActivity.FileId(
            timestampSeconds = Instant.parse("2026-01-02T00:00:00Z").epochSecond,
            timezone = 0,
            version = 2,
            type = XiaomiActivity.TYPE_ACTIVITY,
            subtype = XiaomiActivity.SUBTYPE_DAILY,
            detailType = XiaomiActivity.DETAIL_DETAILS,
        )
        // 版本 2：头部 4 字节（8 个 4 位组描述符：bit3=存在, bit2=hasFirst, bit1=hasSecond, bit0=hasThird）
        // group0：存在 + hasThird（步数 14 位）→ 0b1001；group4：存在 + hasFirst（心率 8 位）→ 0b1100
        // nibble 分布：group0=header[0] 高 4 位，group4=header[2] 高 4 位
        val header = byteArrayOf(0x90.toByte(), 0x00, 0xC0.toByte(), 0x00)
        val out = java.io.ByteArrayOutputStream()
        out.write(fileId.toBytes())
        out.write(0)
        out.write(header)
        // group0（16bit）：步数 100 在低 14 位
        writeShortLe(out, 100)
        // group4（8bit）：心率 72
        out.write(72)
        // 第二条：步数 0 + 心率 0
        writeShortLe(out, 0)
        out.write(0)
        // 末尾 CRC 4 字节
        out.write(byteArrayOf(1, 2, 3, 4))

        val parsed = XiaomiActivity.parse(fileId, out.toByteArray(), zone)
        assertEquals(2, parsed.samples.size)
        assertEquals(100, parsed.samples[0].steps)
        assertEquals(72, parsed.samples[0].heartRate)
        assertEquals(0, parsed.samples[1].steps)
        assertEquals(0, parsed.samples[1].heartRate)
        assertEquals(Instant.parse("2026-01-02T00:00:00Z").atZone(zone).toLocalDateTime(), parsed.samples[0].time)
        assertEquals(Instant.parse("2026-01-02T00:01:00Z").atZone(zone).toLocalDateTime(), parsed.samples[1].time)
    }

    // ------------------------------------------------------------------
    // 8 Pro 专属：闹钟 / 设置 / 菜单 / 媒体
    // ------------------------------------------------------------------

    @Test
    fun schedule_create_edit_delete_alarm_fields() {
        val alarm = XiaomiAlarm(hour = 7, minute = 30, repeatMode = XiaomiAlarm.REPEAT_WEEKLY, repeatFlags = XiaomiAlarm.WEEKDAYS, enabled = true, smart = true)
        val create = PbReader(XiaomiCommands.scheduleCreateAlarm(alarm))
        assertEquals(XiaomiCommands.TYPE_SCHEDULE, create.int(1))
        assertEquals(XiaomiCommands.SCHED_ALARMS_CREATE, create.int(2))
        val details = create.message(19)!!.message(2)!!
        val time = details.message(2)!!
        assertEquals(7, time.int(1))
        assertEquals(30, time.int(2))
        assertEquals(XiaomiAlarm.REPEAT_WEEKLY, details.int(3))
        assertEquals(XiaomiAlarm.WEEKDAYS, details.int(4))
        assertTrue(details.bool(5))
        assertEquals(XiaomiAlarm.SMART_ON, details.int(7))

        val edit = PbReader(XiaomiCommands.scheduleEditAlarm(alarm.copy(id = 3)))
        assertEquals(XiaomiCommands.SCHED_ALARMS_EDIT, edit.int(2))
        val editAlarm = edit.message(19)!!.message(3)!!
        assertEquals(3, editAlarm.int(1))
        assertEquals(7, editAlarm.message(2)!!.message(2)!!.int(1))

        val delete = PbReader(XiaomiCommands.scheduleDeleteAlarms(listOf(1, 4)))
        assertEquals(XiaomiCommands.SCHED_ALARMS_DELETE, delete.int(2))
        val ids = delete.message(19)!!.message(5)!!.uintList(1).map { it.toInt() }
        assertEquals(listOf(1, 4), ids)
    }

    @Test
    fun schedule_sleep_mode_set() {
        val pb = PbReader(XiaomiCommands.scheduleSetSleepMode(true, 22 * 60, 6 * 60))
        assertEquals(XiaomiCommands.TYPE_SCHEDULE, pb.int(1))
        assertEquals(XiaomiCommands.SCHED_SLEEP_MODE_SET, pb.int(2))
        val sleep = pb.message(19)!!.message(9)!!
        assertTrue(sleep.bool(1))
        val schedule = sleep.message(2)!!
        assertEquals(22, schedule.message(1)!!.int(1))
        assertEquals(0, schedule.message(1)!!.int(2))
        assertEquals(6, schedule.message(2)!!.int(1))
        assertEquals(0, schedule.message(2)!!.int(2))
    }

    @Test
    fun health_settings_fields() {
        val spo2 = PbReader(XiaomiCommands.healthSpo2Set(true, 85))
        assertEquals(XiaomiCommands.HEALTH_SPO2_SET, spo2.int(2))
        val spo2Body = spo2.message(10)!!.message(7)!!
        assertEquals(1, spo2Body.int(1))
        assertTrue(spo2Body.bool(2))
        val low = spo2Body.message(4)!!
        assertTrue(low.bool(1))
        assertEquals(85, low.int(2))

        val stress = PbReader(XiaomiCommands.healthStressSet(true, false))
        val stressBody = stress.message(10)!!.message(10)!!
        assertTrue(stressBody.bool(1))
        assertTrue(!stressBody.message(2)!!.bool(1))

        val goal = PbReader(XiaomiCommands.healthGoalNotificationSet(true))
        val goalBody = goal.message(10)!!.message(13)!!
        assertTrue(goalBody.bool(1))
        assertEquals(1, goalBody.int(2))

        val standing = PbReader(
            XiaomiCommands.healthStandingReminderSet(true, 6 * 60, 22 * 60, true, 12 * 60, 14 * 60),
        )
        assertEquals(XiaomiCommands.HEALTH_STANDING_SET, standing.int(2))
        val sr = standing.message(10)!!.message(9)!!
        assertTrue(sr.bool(1))
        assertEquals(6, sr.message(2)!!.int(1))
        assertEquals(22, sr.message(3)!!.int(1))
        assertTrue(sr.bool(4))
        assertEquals(12, sr.message(6)!!.int(1))
        assertEquals(14, sr.message(7)!!.int(1))
    }

    @Test
    fun display_items_set_orders_enabled_first() {
        val items = listOf(
            XiaomiDisplayItem("alarm", "闹钟", enabled = false),
            XiaomiDisplayItem("settings", "设置", enabled = true, isSettings = true),
            XiaomiDisplayItem("sleep", "睡眠", enabled = true, inMoreSection = true),
            XiaomiDisplayItem("weather", "天气", enabled = true),
        )
        val pb = PbReader(XiaomiCommands.systemDisplayItemsSet(items))
        assertEquals(XiaomiCommands.TYPE_SYSTEM, pb.int(1))
        assertEquals(XiaomiCommands.SYS_DISPLAY_ITEMS_SET, pb.int(2))
        val list = pb.message(4)!!.message(10)!!.messages(1)
        assertEquals(4, list.size)
        // 启用的在前（保持原顺序），停用的在后
        assertEquals(listOf("settings", "sleep", "weather", "alarm"), list.map { it.string(1) })
        assertEquals(1, list[0].int(4))
        assertTrue(list[1].bool(6))
        assertTrue(list[3].bool(3))
        assertEquals(1, list[0].int(5))
    }

    @Test
    fun music_info_fields() {
        val pb = PbReader(XiaomiCommands.musicInfo(1, 42, "晴天", "周杰伦", 61, 269))
        assertEquals(XiaomiCommands.TYPE_MUSIC, pb.int(1))
        assertEquals(XiaomiCommands.MUSIC_SEND, pb.int(2))
        val info = pb.message(20)!!.message(1)!!
        assertEquals(1, info.int(1))
        assertEquals(42, info.int(2))
        assertEquals("晴天", info.string(4))
        assertEquals("周杰伦", info.string(5))
        assertEquals(61, info.int(6))
        assertEquals(269, info.int(7))
    }

    @Test
    fun weekday_summary_labels() {
        assertEquals("每天", weekdaySummary(XiaomiAlarm.ALL_DAYS))
        assertEquals("工作日", weekdaySummary(XiaomiAlarm.WEEKDAYS))
        assertEquals("周末", weekdaySummary(XiaomiAlarm.WEEKENDS))
        assertEquals("周一、周三", weekdaySummary(XiaomiAlarm.MON_BIT or XiaomiAlarm.WED_BIT))
    }

    @Test
    fun watchface_list_set_delete_install_commands() {
        val list = PbReader(XiaomiCommands.watchfaceList())
        assertEquals(XiaomiCommands.TYPE_WATCHFACE, list.int(1))
        assertEquals(XiaomiCommands.WF_LIST, list.int(2))

        val set = PbReader(XiaomiCommands.watchfaceSet("1234567890"))
        assertEquals(XiaomiCommands.WF_SET, set.int(2))
        assertEquals("1234567890", set.message(6)!!.string(2))

        val delete = PbReader(XiaomiCommands.watchfaceDelete("42"))
        assertEquals(XiaomiCommands.WF_DELETE, delete.int(2))
        assertEquals("42", delete.message(6)!!.string(2))

        val install = PbReader(XiaomiCommands.watchfaceInstallStart("999", 2048))
        assertEquals(XiaomiCommands.WF_INSTALL, install.int(2))
        val start = install.message(6)!!.message(6)!!
        assertEquals("999", start.string(1))
        assertEquals(2048, start.int(2))
    }

    @Test
    fun data_upload_request_fields() {
        val md5 = ByteArray(16) { it.toByte() }
        val pb = PbReader(XiaomiCommands.dataUploadRequest(XiaomiCommands.UPLOAD_TYPE_WATCHFACE, md5, 4096))
        assertEquals(XiaomiCommands.TYPE_DATA_UPLOAD, pb.int(1))
        assertEquals(XiaomiCommands.UPLOAD_START, pb.int(2))
        val req = pb.message(24)!!.message(1)!!
        assertEquals(XiaomiCommands.UPLOAD_TYPE_WATCHFACE, req.int(1))
        assertArrayEquals(md5, req.bytes(2))
        assertEquals(4096, req.int(3))
    }

    @Test
    fun watchface_file_plain_name_and_invalid_header() {
        val bytes = ByteArray(0x80)
        bytes[0] = 0x5A
        bytes[1] = 0xA5.toByte()
        val id = "1234567890"
        for (i in id.indices) bytes[0x28 + i] = id[i].code.toByte()
        val name = "测试表盘".toByteArray(Charsets.UTF_8)
        System.arraycopy(name, 0, bytes, 0x68, name.size)
        val parsed = XiaomiWatchfaceFile.parse(bytes, includePreview = false).getOrThrow()
        assertEquals(id, parsed.id)
        assertEquals("测试表盘", parsed.name)

        assertTrue(XiaomiWatchfaceFile.parse(ByteArray(0x80), includePreview = false).isFailure)
        val badId = bytes.copyOf()
        badId[0x28] = 'x'.code.toByte()
        assertTrue(XiaomiWatchfaceFile.parse(badId, includePreview = false).isFailure)
    }

    @Test
    fun watchface_file_prefers_chinese_localized_name() {
        val bytes = ByteArray(0x100)
        bytes[0] = 0x5A
        bytes[1] = 0xA5.toByte()
        val id = "20250101"
        for (i in id.indices) bytes[0x28 + i] = id[i].code.toByte()
        for (i in 0x68..0x6B) bytes[i] = 0xFF.toByte()
        val tableOffset = 0x80
        val en = "Hello Face".toByteArray(Charsets.UTF_8)
        val zh = "你好表盘".toByteArray(Charsets.UTF_8)
        val table = ByteBuffer.allocate(8 + 4 * 2 + en.size + zh.size).order(ByteOrder.LITTLE_ENDIAN)
        table.putLong(0b11L) // en_US(0) + zh_CN(1)
        table.putInt(en.size)
        table.putInt(zh.size)
        table.put(en)
        table.put(zh)
        val tableBytes = table.array()
        System.arraycopy(tableBytes, 0, bytes, tableOffset, tableBytes.size)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0x74, tableOffset)
        bb.putInt(0x78, tableBytes.size)

        val parsed = XiaomiWatchfaceFile.parse(bytes, includePreview = false).getOrThrow()
        assertEquals(id, parsed.id)
        assertEquals("你好表盘", parsed.name)
    }

    @Test
    fun world_clock_get_set_fields() {
        val get = PbReader(XiaomiCommands.scheduleGetWorldClocks())
        assertEquals(XiaomiCommands.TYPE_SCHEDULE, get.int(1))
        assertEquals(XiaomiCommands.SCHED_WORLD_CLOCKS_GET, get.int(2))

        val set = PbReader(XiaomiCommands.scheduleSetWorldClocks(listOf("C173", "C151")))
        assertEquals(XiaomiCommands.SCHED_WORLD_CLOCKS_SET, set.int(2))
        val list = set.message(19)!!.message(11)!!
        assertEquals(listOf("C173", "C151"), list.strings(1))

        assertEquals("里斯本（C173）", XiaomiWorldClockCatalog.label("c173"))
        assertEquals("C999", XiaomiWorldClockCatalog.label(" c999 "))
        assertEquals("C173", XiaomiWorldClockCatalog.normalize(" c173 "))
        assertEquals(null, XiaomiWorldClockCatalog.normalize("   "))
    }

    @Test
    fun dnd_mode_and_status_set_fields() {
        val mode = PbReader(XiaomiCommands.systemSetDndMode(XiaomiDndState.MODE_TIMED, 22 * 60, 7 * 60))
        assertEquals(XiaomiCommands.TYPE_SYSTEM, mode.int(1))
        assertEquals(XiaomiCommands.SYS_DND_MODE_SET, mode.int(2))
        val night = mode.message(4)!!.message(23)!!
        assertEquals(XiaomiDndState.MODE_TIMED, night.int(1))
        assertEquals(22, night.message(2)!!.int(1))
        assertEquals(0, night.message(2)!!.int(2))
        assertEquals(7, night.message(3)!!.int(1))

        val on = PbReader(XiaomiCommands.systemSetDndStatus(true))
        assertEquals(XiaomiCommands.SYS_DND_MODE_SET, on.int(2))
        assertEquals(0, on.message(4)!!.message(11)!!.int(1))
        val off = PbReader(XiaomiCommands.systemSetDndStatus(false))
        assertEquals(2, off.message(4)!!.message(11)!!.int(1))

        val get = PbReader(XiaomiCommands.systemGetDndMode())
        assertEquals(XiaomiCommands.SYS_GET_DND_MODE, get.int(2))
    }

    @Test
    fun notification_reply_ack_field() {
        val ok = PbReader(XiaomiCommands.notificationReplyAck(true))
        assertEquals(XiaomiCommands.TYPE_NOTIFICATION, ok.int(1))
        assertEquals(XiaomiCommands.NOTIF_CALL_REPLY_ACK, ok.int(2))
        assertEquals(0, ok.message(9)!!.int(13))
        val fail = PbReader(XiaomiCommands.notificationReplyAck(false))
        assertEquals(1, fail.message(9)!!.int(13))
    }

    private fun writeShortLe(out: java.io.ByteArrayOutputStream, v: Int) {
        val b = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
        out.write(b)
    }

    private fun writeIntLe(out: java.io.ByteArrayOutputStream, v: Int) {
        val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        out.write(b)
    }

    private fun String.hexToBytes(): ByteArray {
        require(length % 2 == 0)
        return ByteArray(length / 2) { i ->
            ((Character.digit(this[i * 2], 16) shl 4) or Character.digit(this[i * 2 + 1], 16)).toByte()
        }
    }
}
