package io.github.gcbond.openhc.platform.media

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 播放前给 16 位 PCM 乘一个固定增益（纯逻辑，可在电脑上测）。
 *
 * 只用在手机送来的电平偏低的那一路（导航）：放大采样，超出 16 位范围的夹住；
 * 不改采样率、声道和缓冲，也不动别的路。
 */
object PcmGain {
    /** 分贝换成线性倍数；0 dB 正好 1。 */
    fun linear(db: Int): Float = if (db == 0) 1f else 10.0.pow(db / 20.0).toFloat()

    /**
     * 把 [src] 从 [offset] 起的 [length] 字节按小端 16 位采样乘 [gain]，写进 [dst] 开头；
     * 超出 16 位范围的夹到 [MIN]～[MAX]。长度不是偶数时最后一个字节原样复制。
     * 要求 [dst] 至少有 [length] 字节。
     */
    fun apply(src: ByteArray, offset: Int, length: Int, gain: Float, dst: ByteArray) {
        require(offset >= 0 && length >= 0 && offset <= src.size - length) { "范围非法" }
        require(dst.size >= length) { "目标缓冲太小" }
        val usable = length - (length and 1)
        var i = 0
        while (i < usable) {
            val sample = ((src[offset + i + 1].toInt() shl 8) or (src[offset + i].toInt() and 0xFF)).toShort()
            val scaled = (sample * gain).roundToInt().coerceIn(MIN, MAX)
            dst[i] = (scaled and 0xFF).toByte()
            dst[i + 1] = ((scaled shr 8) and 0xFF).toByte()
            i += 2
        }
        if (usable < length) dst[usable] = src[offset + usable]
    }

    const val MIN = -32768
    const val MAX = 32767
}
