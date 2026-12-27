package com.example.b1garmin.scale.xiaomi

import android.util.Log
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 小米体脂秤 MiBeacon 广播解析（S400 / S800 通用的加密广播帧）。
 *
 * 协议来源：ESPHome `xiaomi_body_scale` 组件源码（2026.11 版）逐字节移植，
 * 与 Gadgetbridge 的 MiScaleS400 解密器、mnm-matin/miscale 三套独立实现互相印证。
 *
 * 关键点（全部已由 ESPHome 源码确认，不是猜测）：
 * - 24 字节广播走 0xFE95 服务；frame control 必须含 0x48（has_data + encrypted）
 * - 布局：[0..1]控制 [2..3]设备ID(LE) [4]帧计数 [5..16]密文(12B) [17..19]payload计数 [20..23]MIC(4B)
 * - AES-CCM：key=bindkey(16B)，tag=4B(32bit)，AAD={0x11}(1B)
 * - nonce(12B) = MAC 反转6B + frame[2..4](3B) + frame[17..19](3B)
 * - 明文：[0..1]object id(LE) [2]长度(9) [3]profile id [4..7]压缩uint32(LE) [8..]时间戳
 * - 压缩 uint32：weight=低11位(/10 kg)，心率=(>>11)&0x7F(+50)，阻抗=(>>18)(/10 Ω)
 *
 * 说明：小米秤是「被动广播」，不建立 GATT 连接；每台秤需要用户从米家云提取的
 * 32 位 hex bindkey 才能解密。S800 的广播只能拿到体重，阻抗走加密 GATT（无公开方案），
 * 因此 S800 只能给体重 + 按 BMI 估算的体脂，界面会明确标注实验性。
 */
object XiaomiBeacon {
    private const val TAG = "XiaomiBeacon"

    const val FE95_SERVICE_UUID = "0000fe95-0000-1000-8000-00805f9b34fb"

    const val OBJECT_S400 = 0x6E16
    const val OBJECT_S200 = 0x4E16
    const val OBJECT_SIZE = 9

    // 帧布局（MiBeacon v5, 0xFE95）：
    //   FC(2 LE) | PID(2) | cnt(1) | [MAC(6) 当 FC&0x10] | [capability 1-2B 当 FC&0x20]
    //   | cipher | extCnt(3) | MIC(4)
    // S400/S200 的测量帧不含 MAC（cipher 从 5 起，共 24B）；
    // S800（ms116）的测量帧含 MAC（cipher 从 11 起，共 30B）——按 FC 位动态定位，不写死帧长。
    private const val DEVICE_ID_POS = 2
    private const val FRAME_COUNT_POS = 4
    private const val CIPHER_POS = 5
    private const val TAG_SIZE = 4
    private const val FRAME_ENCRYPTED_DATA = 0x48   // 加密(0x08) + 含对象(0x40)
    private const val FC_MAC_INCLUDED = 0x10
    private const val FC_CAPABILITY_INCLUDED = 0x20
    private val AUTH_DATA = byteArrayOf(0x11)

    /** 一次解析出来的原始测量（体重/心率/阻抗可为空，取决于这一帧带了什么） */
    data class Parsed(
        val objectId: Int,
        val profileId: Int,
        val weightKg: Double?,
        val heartRateBpm: Int?,
        val impedanceOhm: Double?,
        /** true = 这帧只有阻抗（250kHz 高频帧，无体重无心率） */
        val impedanceOnly: Boolean,
        val frameCount: Int,
    )

    /** S400 各变体的产品 ID（小端广播里的 uint16）。命中即认为是小米体脂秤。 */
    val S400_PRODUCT_IDS = setOf(
        0x30D9, 0x3BD5, 0x48CF, 0x4B05,   // ESPHome 文档：S400 / S400 白 / 蓝 / Pro
        0x30D8, 0x4B06,                    // 常见邻近变体，宽松纳入
    )
    /** S800（xiaomi.scales.ms116）产品 ID */
    val S800_PRODUCT_IDS = setOf(0x51E2)
    /** S200（只有体重）产品 ID */
    val S200_PRODUCT_IDS = setOf(0x45C9, 0x4C04, 0x4DCB)

    fun isXiaomiScale(productId: Int): Boolean =
        productId in S400_PRODUCT_IDS || productId in S800_PRODUCT_IDS || productId in S200_PRODUCT_IDS

    fun isS800(productId: Int): Boolean = productId in S800_PRODUCT_IDS

    /** 从 6 字节 MAC 字符串解析成 64 位整数（用于 nonce 的反转字节） */
    fun macToLong(mac: String): Long =
        mac.split(":", "-", ".").filter { it.length == 2 }
            .fold(0L) { acc, s -> (acc shl 8) or (s.toLong(16) and 0xFF) }

    /**
     * 解析一帧 24 字节加密广播。bindkey 为 32 位 hex（16 字节）。
     * 返回 null 表示这帧无效/不是加密帧/解密失败（密钥错或 MAC 错）。
     */
    fun parse(frame: ByteArray, mac: String, bindkeyHex: String): Parsed? {
        // 帧长按内容自描述，不写死 24：S400/S200 不含 MAC（24B），S800 含 MAC（30B）
        if (frame.size < 12 + 7) return null
        if (frame[0].toInt() and FRAME_ENCRYPTED_DATA != FRAME_ENCRYPTED_DATA) return null

        val key = hexToBytes(bindkeyHex) ?: return null
        if (key.size != 16) return null

        val plaintext = ccmDecryptFrame(frame, key, mac) ?: return null
        return parsePlaintext(plaintext, frame)
    }

    /**
     * 解析解密后的明文（12 字节 object）+ 原帧。纯逻辑，不依赖 Android Cipher，便于单测。
     */
    fun parsePlaintext(plaintext: ByteArray, frame: ByteArray): Parsed? {
        // 明文布局：object id(2 LE) + size(1) + data(9)
        val objectId = u16(plaintext[0], plaintext[1])
        val size = plaintext[2].toInt() and 0xFF
        if (size != OBJECT_SIZE || plaintext.size < 3 + OBJECT_SIZE) return null

        val data = plaintext.copyOfRange(3, 3 + OBJECT_SIZE)
        val profileId = data[0].toInt() and 0xFF
        val packed = u32(data[1], data[2], data[3], data[4])

        return when (objectId) {
            OBJECT_S400 -> decodeS400(packed, frame[FRAME_COUNT_POS].toInt() and 0xFF, profileId)
            OBJECT_S200 -> {
                // 0x4E16 被 S200 与 S800 共用，但布局不同（openScale/ble-scale-sync 真机验证）：
                // S800（ms116，产品 ID 0x51E2）体重在 value 第 7 字节（u16 LE ÷100）；
                // S200 在第 1 字节（u32 LE ÷100）。按帧内产品 ID 区分，解错布局
                // 会得到 0 或超范围垃圾值，必须按机型选布局。
                val pid = u16(frame[DEVICE_ID_POS], frame[DEVICE_ID_POS + 1])
                val frameCount = frame[FRAME_COUNT_POS].toInt() and 0xFF
                if (isS800(pid)) decodeS800(objectId, profileId, frameCount, data)
                else Parsed(
                    objectId = objectId,
                    profileId = profileId,
                    weightKg = if (packed != 0L) packed / 100.0 else null,
                    heartRateBpm = null,
                    impedanceOhm = null,
                    impedanceOnly = false,
                    frameCount = frameCount,
                )
            }
            else -> {
                Log.d(TAG, "未知 object 0x%04X".format(Locale.US, objectId))
                null
            }
        }
    }

    /**
     * S800（ms116，产品 ID 0x51E2）：与 S200 同用 object 0x4E16，但体重在 value 第 7 字节
     * （u16 LE ÷100 = kg）。一次称重发 6 帧、约 1 帧/秒。范围校验 10–250 kg：
     * 解错布局/非测量值会落在这个区间外，一律当没读到。
     * 心率位置社区有提及但未确认，暂不解析；阻抗只在加密 GATT 路径（无公开方案）。
     */
    private fun decodeS800(
        objectId: Int,
        profileId: Int,
        frameCount: Int,
        data: ByteArray,
    ): Parsed {
        val raw = u16(data[7], data[8])
        val weightKg = if (raw in 1000..25000) raw / 100.0 else null
        return Parsed(
            objectId = objectId,
            profileId = profileId,
            weightKg = weightKg,
            heartRateBpm = null,
            impedanceOhm = null,
            impedanceOnly = false,
            frameCount = frameCount,
        )
    }

    /** S400 系（0x6E16）：压缩 uint32 → 体重(0.1kg)/心率/50kHz 阻抗 */
    private fun decodeS400(packed: Long, frameCount: Int, profileId: Int): Parsed {
        val rawWeight = (packed and 0x7FF).toInt()
        // S400 Pro 用「全 1」表示「无体重」，不是 0
        val weight = if (rawWeight == 0x7FF) 0 else rawWeight
        val hr = ((packed shr 11) and 0x7F).toInt()
        val imp = (packed shr 18).toInt()

        val weightKg = if (weight != 0) weight / 10.0 else null
        val heartRate = if (hr in 1..126) hr + 50 else null
        val impedance = if (imp != 0) imp / 10.0 else null
        val impedanceOnly = weight == 0 && hr == 0

        return Parsed(
            objectId = OBJECT_S400,
            profileId = profileId,
            weightKg = weightKg,
            heartRateBpm = heartRate,
            impedanceOhm = impedance,
            impedanceOnly = impedanceOnly,
            frameCount = frameCount,
        )
    }

    /**
     * 构造 AES-CCM 的 12 字节 nonce。
     * [0..5] = MAC（低位在前）：帧自带 MAC（FC&0x10）时直接取帧内 6 字节，
     *         否则从设备地址字符串反转（ESPHome 逐字节确认）。
     * [6..8] = frame[2..4]（产品 ID 2B + 帧计数 1B），[9..11] = 帧尾 extCnt（tag 前 3 字节）。
     * 公开以便单测锁定字节序。
     */
    fun buildNonce(frame: ByteArray, mac: String): ByteArray {
        val nonce = ByteArray(12)
        val fc = frameControlOf(frame)
        if (fc and FC_MAC_INCLUDED != 0) {
            // 帧内 MAC（低位在前，与 nonce 段同序）
            frame.copyInto(nonce, 0, 5, 11)
        } else {
            val macLong = macToLong(mac)
            for (i in 0..5) nonce[i] = ((macLong shr (i * 8)) and 0xFF).toByte()
        }
        nonce[6] = frame[DEVICE_ID_POS]
        nonce[7] = frame[DEVICE_ID_POS + 1]
        nonce[8] = frame[FRAME_COUNT_POS]
        val extPos = frame.size - 7   // tag(4) 前 3 字节 = extCnt
        nonce[9] = frame[extPos]
        nonce[10] = frame[extPos + 1]
        nonce[11] = frame[extPos + 2]
        return nonce
    }

    private fun frameControlOf(frame: ByteArray): Int =
        (frame[0].toInt() and 0xFF) or ((frame[1].toInt() and 0xFF) shl 8)

    /**
     * 密文起点：跳过可选的 MAC（FC&0x10，+6）与 capability（FC&0x20，1~2 字节）。
     * S400/S200 测量帧不含这两段（起点 5）；S800（ms116）测量帧带 MAC（起点 11，总长 30B）。
     */
    private fun cipherStartOf(frame: ByteArray): Int {
        val fc = frameControlOf(frame)
        var pos = CIPHER_POS
        if (fc and FC_MAC_INCLUDED != 0) pos += 6
        if (fc and FC_CAPABILITY_INCLUDED != 0) {
            val capability = frame[pos].toInt() and 0xFF
            pos += if (capability and 0x20 != 0) 2 else 1
        }
        return pos
    }

    /**
     * AES-CCM 解密。Android 的 "AES/CCM/NoPadding" 用 GCMParameterSpec 提供 tag 长度 + nonce，
     * 密文与 tag 需拼接传入，AAD 用 updateAAD。按 FC 位动态定位，兼容含/不含 MAC 的帧。
     */
    private fun ccmDecryptFrame(frame: ByteArray, key: ByteArray, mac: String): ByteArray? {
        return try {
            val start = cipherStartOf(frame)
            val tagPos = frame.size - TAG_SIZE
            val cipherEnd = tagPos - 3        // extCnt(3B) 在密文与 tag 之间
            if (start + 7 > frame.size || cipherEnd < start) return null

            val nonce = buildNonce(frame, mac)
            val cipherText = frame.copyOfRange(start, cipherEnd)
            val tag = frame.copyOfRange(tagPos, tagPos + TAG_SIZE)
            val input = cipherText + tag

            val cipher = Cipher.getInstance("AES/CCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(32, nonce))
            cipher.updateAAD(AUTH_DATA)
            cipher.doFinal(input)
        } catch (e: Exception) {
            Log.d(TAG, "CCM 解密失败（bindkey 或 MAC 不对？）：${e.message}")
            null
        }
    }

    private fun u16(lo: Byte, hi: Byte): Int =
        (lo.toInt() and 0xFF) or ((hi.toInt() and 0xFF) shl 8)

    private fun u32(b0: Byte, b1: Byte, b2: Byte, b3: Byte): Long =
        (b0.toInt() and 0xFF).toLong() or
            ((b1.toInt() and 0xFF).toLong() shl 8) or
            ((b2.toInt() and 0xFF).toLong() shl 16) or
            ((b3.toInt() and 0xFF).toLong() shl 24)

    private fun hexToBytes(hex: String): ByteArray? {
        val s = hex.trim().replace(" ", "").replace(":", "")
        if (s.length % 2 != 0) return null
        val out = ByteArray(s.length / 2)
        var i = 0
        while (i < s.length) {
            val hi = Character.digit(s[i], 16)
            val lo = Character.digit(s[i + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i / 2] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return out
    }
}
