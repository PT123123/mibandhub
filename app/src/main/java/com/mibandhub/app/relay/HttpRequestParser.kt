package com.mibandhub.app.relay

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 极简 HTTP/1.1 请求解析：只取桌面端需要的那几样 —— 方法、路径、body。
 *
 * 单独拆成纯 Kotlin 对象是为了能上 JVM 单测。这段代码的坑全在
 * **字节与字符的区别**上：
 *
 * - `Content-Length` 是**字节数**，而状态报告正文是中文，一个字符三个字节。
 *   按字符数去读 body 会读少，然后一直等到 socket 超时 —— 表现就是
 *   「桌面端说推送失败、手机端说没收到」，两边都不知道发生了什么。
 * - 请求头必须按**字节**读，不能用 `BufferedReader`：`BufferedReader` 会预读，
 *   预读进来的 body 字节就再也拿不回来了。
 *
 * 所以这里只用 `InputStream`，字节自己读。
 */
object HttpRequestParser {

    /** 解析出来的一个请求。 */
    data class Request(
        val method: String,
        val path: String,
        val body: String,
    )

    /**
     * 读一个完整请求（请求行 + 头 + body）。
     *
     * @return 连接已经断了（对端提前关闭）时返回 null。
     */
    fun read(input: InputStream): Request? {
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(" ")
        val method = parts.getOrNull(0)?.takeIf { it.isNotEmpty() } ?: "GET"
        val path = parts.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: "/"
        var contentLength = 0
        // 读掉请求头，直到空行（HTTP 头结束）
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            if (line.lowercase().startsWith("content-length:")) {
                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
            }
        }
        return Request(method, path, readBody(input, contentLength))
    }

    /** 按字节读一行（不含结尾 CRLF）。返回 null 表示连接已经断了。 */
    fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8)
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, end, Charsets.UTF_8)
            }
            buf.write(b)
        }
    }

    /** 按 `Content-Length` 精确读 body —— 单位是**字节**，不是字符。 */
    fun readBody(input: InputStream, length: Int): String {
        if (length <= 0) return ""
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n < 0) break
            read += n
        }
        return String(buf, 0, read, Charsets.UTF_8)
    }
}
