package com.mibandhub.app.relay

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 桌面端推「状态报告」那条链路的解析门。
 *
 * 这里盯的是一个具体的坑：**`Content-Length` 是字节数，不是字符数**。
 * 报告正文是中文，一个字符三个字节。如果按字符数读 body，就会读少，
 * 然后一直等到 socket 超时 —— 桌面端看到的是「推送失败」，手机端看到的是
 * 「什么都没收到」，两边都不知道发生了什么。
 *
 * 所以：
 * - control：夹具本身要能复现这个坑（按字符读一定读不全）。
 * - 断言都走**生产解析路径** [HttpRequestParser.read]，不在测试里复刻一遍逻辑。
 */
class HttpRequestParserTest {

    private fun rawRequest(method: String, path: String, body: String): ByteArray {
        val payload = body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("$method $path HTTP/1.1\r\n")
            append("Host: 192.168.1.20:34567\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: ${payload.size}\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        return head.toByteArray(Charsets.UTF_8) + payload
    }

    /** control：中文 body 的字节数大于字符数，按字符读必然读不全。 */
    @Test
    fun control_chineseBodyHasMoreBytesThanChars() {
        val body = """{"summary":"睡眠 6.8 小时/晚"}"""
        val bytes = body.toByteArray(Charsets.UTF_8)
        assertTrue(
            "夹具要能复现「字节数 ≠ 字符数」这个坑，否则这条测试盯不住东西",
            bytes.size > body.length,
        )
    }

    @Test
    fun parsesGetWithoutBody() {
        val bytes = rawRequest("GET", "/api/health-motion/v1/info", "")
        val req = HttpRequestParser.read(ByteArrayInputStream(bytes))
        assertEquals("GET", req?.method)
        assertEquals("/api/health-motion/v1/info", req?.path)
        assertEquals("", req?.body)
    }

    @Test
    fun parsesChineseBodyCompletely() {
        val body = """{"report_id":"2026-11-19-1","title":"最近 5 天状态","summary":"睡眠 6.8 小时/晚 · 训练 4 天 32 组","lines":["睡眠：5 晚，平均 6.8 小时","运动：4 天共 32 组、860 次"]}"""
        val bytes = rawRequest("POST", "/api/health-motion/v1/report", body)
        val req = HttpRequestParser.read(ByteArrayInputStream(bytes))
        assertEquals("POST", req?.method)
        assertEquals("/api/health-motion/v1/report", req?.path)
        // 一字不差：少读一个字节，JSON 就会在这里挂掉。
        assertEquals(body, req?.body)
    }

    /** body 比一次 read 返回的块还大时，要能循环读满。 */
    @Test
    fun readsBodyLongerThanOneChunk() {
        val body = "x".repeat(200_000)
        val bytes = rawRequest("POST", "/api/health-motion/v1/report", body)
        val req = HttpRequestParser.read(ByteArrayInputStream(bytes))
        assertEquals(200_000, req?.body?.length)
    }

    /** 对端连请求行都没发就断开：返回 null，不能当成空请求处理。 */
    @Test
    fun returnsNullWhenConnectionClosedEarly() {
        val req = HttpRequestParser.read(ByteArrayInputStream(ByteArray(0)))
        assertNull(req)
    }
}
