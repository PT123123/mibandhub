package com.mibandhub.app.proto.xiaomi

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 小米 Vela 协议的加密原语。
 *
 * 全部照 Gadgetbridge 的 `XiaomiAuthService` 移植：
 *   - 认证：HMAC-SHA256 派生出 64 字节的 (解密key, 加密key, 解密nonce, 加密nonce)；
 *   - V1 数据包：AES-CCM，12 字节 nonce、4 字节 MAC（密文后跟 4 字节 tag）；
 *   - V2 数据包：AES-CTR，**key 和 IV 都是同一把 16 字节密钥**（上游注释：I wish I was kidding）。
 *
 * CCM 用 AES/ECB 手工实现（CBC-MAC + CTR），不依赖 BouncyCastle ——
 * 安卓的 JCE 虽然有 AES/CCM，但 JVM 单测环境没有，自己写才能在两个环境里行为一致。
 */
object XiaomiCrypto {

    private const val CCM_TAG_BYTES = 4
    private val MIWEAR_AUTH = "miwear-auth".toByteArray(Charsets.US_ASCII)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /**
     * 认证第 2 步的 64 字节密钥块：
     * `[0..16)` 解密 key、`[16..32)` 加密 key、`[32..36)` 解密 nonce、`[36..40)` 加密 nonce。
     */
    fun deriveAuthKeys(secretKey: ByteArray, phoneNonce: ByteArray, watchNonce: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(phoneNonce + watchNonce, "HmacSHA256"))
        val hmacKey = mac.doFinal(secretKey)
        mac.init(SecretKeySpec(hmacKey, "HmacSHA256"))
        val out = ByteArray(64)
        var tmp = ByteArray(0)
        var b = 1
        var i = 0
        while (i < out.size) {
            mac.update(tmp)
            mac.update(MIWEAR_AUTH)
            mac.update(b.toByte())
            tmp = mac.doFinal()
            for (j in tmp.indices) {
                if (i >= out.size) break
                out[i++] = tmp[j]
            }
            b++
        }
        return out
    }

    /** 认证第 2 步手机回给手环的确认 HMAC：`HMAC(加密key, 手机nonce ‖ 手环nonce)`。 */
    fun authConfirmation(encryptionKey: ByteArray, phoneNonce: ByteArray, watchNonce: ByteArray): ByteArray =
        hmacSha256(encryptionKey, phoneNonce + watchNonce)

    /** 手环发来的确认 HMAC：`HMAC(解密key, 手环nonce ‖ 手机nonce)`。 */
    fun watchConfirmation(decryptionKey: ByteArray, phoneNonce: ByteArray, watchNonce: ByteArray): ByteArray =
        hmacSha256(decryptionKey, watchNonce + phoneNonce)

    // ------------------------------------------------------------------
    // AES-CTR（V2 数据包）
    // ------------------------------------------------------------------

    /** AES-CTR；加解密是同一操作。key 与 iv 都是 16 字节。 */
    fun aesCtr(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    // ------------------------------------------------------------------
    // AES-CCM（V1 数据包）
    // ------------------------------------------------------------------

    /**
     * AES-CCM 加密：返回 `密文 ‖ tag(4 字节)`。
     *
     * 参数固定为无 AAD、4 字节 tag；nonce 长度 7..13（协议里是 12 字节，L=3）。
     */
    fun aesCcmEncrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        tagBytes: Int = CCM_TAG_BYTES,
    ): ByteArray {
        require(nonce.size in 7..13) { "CCM nonce 长度必须在 7..13，实际 ${nonce.size}" }
        val l = 15 - nonce.size

        // CBC-MAC
        val b0 = ByteArray(16)
        b0[0] = ((((tagBytes - 2) / 2) shl 3) or (l - 1)).toByte()
        System.arraycopy(nonce, 0, b0, 1, nonce.size)
        var len = plaintext.size.toLong()
        for (i in 0 until l) {
            b0[15 - i] = (len and 0xff).toByte()
            len = len ushr 8
        }
        var x = aesBlock(key, b0)
        var pos = 0
        while (pos < plaintext.size) {
            val block = ByteArray(16)
            val n = minOf(16, plaintext.size - pos)
            System.arraycopy(plaintext, pos, block, 0, n)
            for (i in 0 until 16) block[i] = (block[i].toInt() xor x[i].toInt()).toByte()
            x = aesBlock(key, block)
            pos += n
        }
        val tag = x.copyOf(tagBytes)

        // CTR
        val out = ByteArray(plaintext.size + tagBytes)
        val a = ByteArray(16)
        a[0] = (l - 1).toByte()
        System.arraycopy(nonce, 0, a, 1, nonce.size)
        var counter = 1
        pos = 0
        while (pos < plaintext.size) {
            a[15] = (counter and 0xff).toByte()
            a[14] = ((counter ushr 8) and 0xff).toByte()
            a[13] = ((counter ushr 16) and 0xff).toByte()
            val s = aesBlock(key, a)
            val n = minOf(16, plaintext.size - pos)
            for (i in 0 until n) {
                out[pos + i] = (plaintext[pos + i].toInt() xor s[i].toInt()).toByte()
            }
            pos += n
            counter++
        }

        // 加密 tag：T xor S0
        a[13] = 0
        a[14] = 0
        a[15] = 0
        val s0 = aesBlock(key, a)
        for (i in 0 until tagBytes) {
            out[plaintext.size + i] = (tag[i].toInt() xor s0[i].toInt()).toByte()
        }
        return out
    }

    /**
     * AES-CCM 解密：输入 `密文 ‖ tag(4 字节)`。
     * [checkMac] 为 false 时跳过 tag 校验（Gadgetbridge 对个别固件的兜底）。
     */
    fun aesCcmDecrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextWithTag: ByteArray,
        tagBytes: Int = CCM_TAG_BYTES,
        checkMac: Boolean = true,
    ): ByteArray {
        require(nonce.size in 7..13) { "CCM nonce 长度必须在 7..13，实际 ${nonce.size}" }
        val l = 15 - nonce.size
        val ctLen = (ciphertextWithTag.size - tagBytes).coerceAtLeast(0)
        val ciphertext = ciphertextWithTag.copyOfRange(0, ctLen)

        // CTR 解密
        val plain = ByteArray(ctLen)
        val a = ByteArray(16)
        a[0] = (l - 1).toByte()
        System.arraycopy(nonce, 0, a, 1, nonce.size)
        var counter = 1
        var pos = 0
        while (pos < ctLen) {
            a[15] = (counter and 0xff).toByte()
            a[14] = ((counter ushr 8) and 0xff).toByte()
            a[13] = ((counter ushr 16) and 0xff).toByte()
            val s = aesBlock(key, a)
            val n = minOf(16, ctLen - pos)
            for (i in 0 until n) {
                plain[pos + i] = (ciphertext[pos + i].toInt() xor s[i].toInt()).toByte()
            }
            pos += n
            counter++
        }

        if (checkMac) {
            // 解密 tag
            a[13] = 0
            a[14] = 0
            a[15] = 0
            val s0 = aesBlock(key, a)
            val tag = ByteArray(tagBytes)
            for (i in 0 until tagBytes) {
                val enc = if (ctLen + i < ciphertextWithTag.size) ciphertextWithTag[ctLen + i] else 0
                tag[i] = (enc.toInt() xor s0[i].toInt()).toByte()
            }

            // 重算 CBC-MAC
            val b0 = ByteArray(16)
            b0[0] = ((((tagBytes - 2) / 2) shl 3) or (l - 1)).toByte()
            System.arraycopy(nonce, 0, b0, 1, nonce.size)
            var len = plain.size.toLong()
            for (i in 0 until l) {
                b0[15 - i] = (len and 0xff).toByte()
                len = len ushr 8
            }
            var x = aesBlock(key, b0)
            pos = 0
            while (pos < plain.size) {
                val block = ByteArray(16)
                val n = minOf(16, plain.size - pos)
                System.arraycopy(plain, pos, block, 0, n)
                for (i in 0 until 16) block[i] = (block[i].toInt() xor x[i].toInt()).toByte()
                x = aesBlock(key, block)
                pos += n
            }
            val calc = x.copyOf(tagBytes)
            if (!MessageDigest.isEqual(calc, tag)) {
                throw IllegalArgumentException("CCM tag 校验失败")
            }
        }
        return plain
    }

    private fun aesBlock(key: ByteArray, block: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(block)
    }
}
