package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 降延迟的纯逻辑：缓冲参数与声音延后的帧数换算、队列在高水位不丢块、快放追赶的倍率、延迟拆分的推算。 */
class AudioLatencyTuningTest {

    // ---------------- 参数换算 ----------------

    @Test
    fun defaultTuningIsTheLowestBuffering() {
        val tuning = AudioTuning()
        assertEquals(3840, tuning.startFrames(48_000), "起播 80ms")
        assertEquals(4800, tuning.targetFrames(48_000), "追赶目标 100ms")
        assertEquals(14_400, tuning.maxFrames(48_000), "上限 300ms")
        // 音轨约 40ms：48kHz 双声道 16 位是 1920 帧 × 4 字节；系统最小值更大时用系统的。
        assertEquals(7680, tuning.trackBytes(48_000, 4, minimumBytes = 3528))
        assertEquals(15_360, tuning.trackBytes(48_000, 4, minimumBytes = 15_360))
        assertTrue(tuning.lowLatency)
        assertEquals(100, tuning.catchUpToleranceMillis)
    }

    @Test
    fun extraDelayIsAddedOnTopOfEveryThreshold() {
        val tuning = AudioTuning(extraDelayMillis = 100)
        assertEquals(8640, tuning.startFrames(48_000), "80 + 100ms")
        assertEquals(9600, tuning.targetFrames(48_000), "100 + 100ms")
        assertEquals(19_200, tuning.maxFrames(48_000), "300 + 100ms")
        assertEquals(7680, tuning.trackBytes(48_000, 4, minimumBytes = 0), "音轨缓冲不跟着延后")
        assertEquals(2400, AudioTuning.framesFor(48_000, 50))
        assertEquals(13_230, AudioTuning.framesFor(44_100, 300))
        assertEquals(1, AudioTuning.framesFor(8_000, 0), "至少 1 帧")
        assertEquals(21, AudioTuning.millisFor(48_000, 1024))
        assertTrue("声音延后 +100ms" in tuning.toString())
    }

    @Test
    fun wirelessCushionStacksOnTheUserDelay() {
        val user = AudioTuning(extraDelayMillis = 100, mediaStream = AudioStreamChoice.AUTO)
        val tuning = user.withCushion(500)
        assertEquals(AudioTuning.framesFor(48_000, 80 + 100 + 500), tuning.startFrames(48_000))
        assertEquals(AudioTuning.framesFor(48_000, 100 + 100 + 500), tuning.targetFrames(48_000))
        assertEquals(AudioTuning.framesFor(48_000, 300 + 100 + 500), tuning.maxFrames(48_000))
        assertEquals(user.trackBytes(48_000, 4, 0), tuning.trackBytes(48_000, 4, 0), "音轨缓冲不跟着垫")
        assertEquals(user.lowLatency, tuning.lowLatency)
        assertTrue("无线垫底 +500ms" in tuning.toString() && "声音延后 +100ms" in tuning.toString(), tuning.toString())
        assertTrue("无线垫底" !in user.toString())
        assertFailsWith<IllegalArgumentException> { user.withCushion(-1) }
    }

    // ---------------- 快放追赶的倍率 ----------------

    @Test
    fun catchUpRateStaysAtOneUntilTheToleranceIsExceeded() {
        val tuning = AudioTuning(catchUpToleranceMillis = 100)
        assertEquals(1.0, tuning.catchUpRate(48_000, 0))
        assertEquals(1.0, tuning.catchUpRate(48_000, 4_800), "100ms 以内是正常波动，不加速")
        assertEquals(1.0, tuning.catchUpRate(48_000, -100), "负数按 0")
    }

    @Test
    fun catchUpRateGrowsWithTheExcessAndIsCapped() {
        val tuning = AudioTuning(catchUpToleranceMillis = 100)
        assertEquals(1.05, tuning.catchUpRate(48_000, 9_600), "高出 200ms → +5%")
        assertEquals(1.10, tuning.catchUpRate(48_000, 14_400), "高出 300ms → +10%")
        assertEquals(1.20, tuning.catchUpRate(48_000, 28_800), "高出 600ms 顶到上限")
        assertEquals(AudioTuning.MAX_CATCH_UP, tuning.catchUpRate(48_000, 480_000), "再高也不超上限")
    }

    @Test
    fun tuningRejectsBadValues() {
        assertFailsWith<IllegalArgumentException> { AudioTuning(startMillis = 0) }
        assertFailsWith<IllegalArgumentException> { AudioTuning(startMillis = 120, targetMillis = 100) }
        assertFailsWith<IllegalArgumentException> { AudioTuning(extraDelayMillis = -50) }
        assertFailsWith<IllegalArgumentException> { AudioTuning(extraDelayMillis = 2_000) }
        assertFailsWith<IllegalArgumentException> { AudioTuning(catchUpToleranceMillis = -1) }
    }

    // ---------------- 队列在高水位不丢块 ----------------

    private class FakeClock {
        var millis = 0L
        fun nanos() = millis * 1_000_000
    }

    private fun queue(clock: FakeClock, target: Int = 300, start: Int = 100, max: Int = 10_000) = AudioJitterQueue(
        startFrames = start,
        targetFrames = target,
        maxFrames = max,
        clockNanos = clock::nanos,
    )

    /** 高于目标稳住不动（一进一出）时，既不丢块也不重新攒数据。 */
    @Test
    fun backlogAboveTargetIsKeptAndPlayedOutByCatchUp() {
        val clock = FakeClock()
        val queue = queue(clock)
        repeat(6) { queue.offer(ByteArray(4), 100) }
        repeat(200) {
            queue.offer(ByteArray(4), 100)
            val chunk = queue.take(0)
            kotlin.test.assertNotNull(chunk)
            clock.millis += 20
        }
        assertEquals(600, queue.bufferedFrames, "一进一出，低点 600 帧高于目标 300：不丢、不削")
        assertEquals(0, queue.droppedFrames)
        assertTrue(queue.isReleasing)
    }

    /** 硬上限还是兜内存的：超过上限从最旧的丢到目标。 */
    @Test
    fun oversizeBurstStillDropsTheOldestDownToTarget() {
        val clock = FakeClock()
        val queue = queue(clock, max = 1_000)
        repeat(30) { queue.offer(ByteArray(4), 100) }
        // 每 8 包触发一次丢到目标（1000 上限 → 300 目标），最后剩 3 包没再超限：600 帧。
        assertEquals(600, queue.bufferedFrames)
        assertEquals(2_400, queue.droppedFrames, "3000 − 600")
    }

    @Test
    fun starvationOnlyPausesAndKeepsTheBacklog() {
        val clock = FakeClock()
        val queue = queue(clock)
        repeat(6) { queue.offer(ByteArray(4), 100) }
        repeat(3) { kotlin.test.assertNotNull(queue.take(0)) }
        assertEquals(300, queue.bufferedFrames)
        queue.onStarved()
        assertTrue(queue.isReleasing, "还有存货：不重新攒数据")
        assertEquals(300, queue.bufferedFrames)
        queue.close()
        assertNull(queue.take(0))
    }

    // ---------------- 延迟拆分 ----------------

    @Test
    fun latencyIsSplitIntoFourParts() {
        val latency = AudioLatency.estimate(
            sampleRate = 48_000,
            queueFrames = 2048,
            decoderFrames = 1024,
            framesWritten = 100_000,
            headPosition = 98_080,
            timestampFrame = 96_640,
            timestampNanos = 1_000_000_000,
            nowNanos = 1_010_000_000,
        )
        assertEquals(42, latency.queueMillis)
        assertEquals(21, latency.decoderMillis)
        assertEquals(40, latency.trackMillis, "写入 100000、播放头 98080：1920 帧")
        // 时间戳那一刻正在输出 96640，过了 10ms（480 帧）推到 97120，比播放头晚 960 帧。
        assertEquals(20, latency.hardwareMillis)
        assertEquals(123, latency.totalMillis)
        assertTrue(latency.toString().startsWith("我们这边总延迟 123ms = 队列 42ms + 解码 21ms + 音轨已写未播 40ms + 硬件 20ms"))
    }

    @Test
    fun unknownHardwarePartIsNotGuessed() {
        val latency = AudioLatency.estimate(48_000, 0, 0, 4800, 0, null, 0, 0)
        assertNull(latency.hardwareMillis)
        assertNull(latency.totalMillis)
        assertTrue("硬件部分未知" in latency.toString() && "至少 100ms" in latency.toString(), latency.toString())
    }

    @Test
    fun positionsWrapAtThirtyTwoBits() {
        val wrapped = 1L shl 32
        // 真实位置：写入 2^32 + 500、播放头 2^32 + 20（报上来的 32 位值是 20）、正在输出 2^32 − 460（还没回绕）。
        val latency = AudioLatency.estimate(
            sampleRate = 48_000,
            queueFrames = 0,
            decoderFrames = -5,
            framesWritten = wrapped + 500,
            headPosition = 20,
            timestampFrame = wrapped - 460,
            timestampNanos = 0,
            nowNanos = 0,
        )
        assertEquals(0, latency.decoderMillis, "负数按 0")
        assertEquals(10, latency.trackMillis, "跨过 2^32 仍是 480 帧")
        assertEquals(10, latency.hardwareMillis, "跨过 2^32 仍是 480 帧")
        // 推算略超过播放头（10ms 以内，取整误差）按 0；超过太多（时间戳太旧）记为未知，不出负数也不估。
        val slightly = AudioLatency.estimate(48_000, 0, 0, 1000, 500, 600, 0, 0)
        assertEquals(0, slightly.hardwareMillis)
        val stale = AudioLatency.estimate(48_000, 0, 0, 1000, 500, 400, 0, 1_000_000_000)
        assertNull(stale.hardwareMillis)
        assertTrue("硬件部分未知" in stale.toString())
    }
}
