package io.github.gcbond.openhc.platform.media

import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 播放前的缓冲（纯逻辑，不引用安卓类，可在电脑上测）：生产者（协议线程）[offer]，播放线程 [take]。
 *
 * - **起播**：攒到 [startFrames] 才开始放出数据，之后来多少放多少；
 * - **硬上限**：放进来后超过 [maxFrames] 就从最旧的块丢起，丢到不超过 [targetFrames]——这是内存兜底，
 *   正常情况不该走到（见下一条）；
 * - **高于目标不丢块**：积压不再靠丢数据压回去，而是交给播放器快放追赶（见 [AudioPlayer] 的自适应
 *   `AudioTrack.setPlaybackRate`）：缓冲越高于目标，放得越快一点，追平后自动回原速。丢块改成快放之后，
 *   卡顿恢复时不再「跳过几秒内容」，听感从跳秒变成轻微加速。
 * - **欠载**：播放线程发现输出快放空了调 [onStarved]，回到攒数据的状态，重新攒够 [startFrames] 再放。
 *   手机暂停播放、网络卡顿都会走到这里。
 *
 * 帧（frame）指一个采样时刻的全部声道。线程安全。时间取自 [clockNanos]（单调时钟，测试里可以换）。
 */
class AudioJitterQueue(
    val startFrames: Int,
    val targetFrames: Int,
    val maxFrames: Int,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    class Chunk(val data: ByteArray, val frames: Int)

    private val lock = ReentrantLock()
    private val ready = lock.newCondition()
    private val chunks = ArrayDeque<Chunk>()
    private var buffered = 0L
    private var releasing = false
    private var closed = false
    private var dropped = 0L
    private var starved = 0

    init {
        require(startFrames > 0) { "起播门槛必须为正" }
        require(startFrames <= targetFrames && targetFrames <= maxFrames) { "要求 起播门槛 ≤ 目标 ≤ 上限" }
    }

    /** 还没被取走的帧数。 */
    val bufferedFrames: Long get() = lock.withLock { buffered }

    /** 稳态追赶目标：播放器快放把缓冲压到这里（高于目标的部分交给快放，不丢块）。 */
    val target: Int get() = targetFrames

    /** 已经攒够、正在往外放（false 表示在攒数据）。 */
    val isReleasing: Boolean get() = lock.withLock { releasing }

    /** 因为超过硬上限丢掉的帧数（累计）。 */
    val droppedFrames: Long get() = lock.withLock { dropped }

    /** 放空、重新攒数据的次数（累计）。 */
    val starvations: Int get() = lock.withLock { starved }

    /** 放进一块（调用方已经复制好，之后不要再改它）。返回这一次因超过硬上限丢掉的帧数。关闭后什么都不做。 */
    fun offer(data: ByteArray, frames: Int): Long {
        require(frames > 0) { "帧数必须为正" }
        lock.withLock {
            if (closed) return 0L
            return add(Chunk(data, frames))
        }
    }

    private fun add(chunk: Chunk): Long {
        chunks.addLast(chunk)
        val frames = chunk.frames
        buffered += frames
        var droppedNow = 0L
        if (buffered > maxFrames) {
            // 从最旧的丢起，至少留下刚放进来的这一块。
            while (buffered > targetFrames && chunks.size > 1) {
                val old = chunks.removeFirst()
                buffered -= old.frames
                droppedNow += old.frames
            }
            dropped += droppedNow
        }
        if (!releasing && buffered >= startFrames) {
            releasing = true
        }
        if (releasing) ready.signalAll()
        return droppedNow
    }

    /**
     * 取下一块：还在攒数据或暂时没有数据时最多等 [timeoutMillis]，等不到返回 null。
     * [timeoutMillis] 为 0 时不等。关闭后返回 null。
     */
    fun take(timeoutMillis: Long): Chunk? {
        lock.withLock {
            var waitNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0))
            while (!closed) {
                if (releasing && chunks.isNotEmpty()) {
                    val chunk = chunks.removeFirst()
                    buffered -= chunk.frames
                    return chunk
                }
                if (waitNanos <= 0) return null
                waitNanos = ready.awaitNanos(waitNanos)
            }
            return null
        }
    }

    /** 输出放空了：停止往外放，重新攒够 [startFrames]。已经攒着的数据保留。 */
    fun onStarved() {
        lock.withLock {
            if (!releasing) return
            starved++
            releasing = buffered >= startFrames
        }
    }

    /** 关闭：丢掉全部数据，唤醒等待的播放线程。 */
    fun close() {
        lock.withLock {
            closed = true
            chunks.clear()
            buffered = 0
            ready.signalAll()
        }
    }
}

/** 16 位 PCM 的字节处理（纯逻辑）。 */
object PcmBytes {
    /**
     * 复制 `data[offset, offset + length)` 里完整的帧（[frameBytes] 的整数倍，尾巴不足一帧的丢掉），
     * 按需把大端的 16 位采样换成小端（AudioTrack 要小端）。不足一帧返回空数组。
     */
    fun copyLittleEndian(data: ByteArray, offset: Int, length: Int, frameBytes: Int, bigEndian: Boolean): ByteArray {
        require(offset >= 0 && length >= 0 && offset <= data.size - length) { "范围非法" }
        require(frameBytes > 0 && frameBytes % 2 == 0) { "帧长必须是正的偶数" }
        val usable = length - length % frameBytes
        val copy = ByteArray(usable)
        if (!bigEndian) {
            System.arraycopy(data, offset, copy, 0, usable)
            return copy
        }
        var i = 0
        while (i < usable) {
            copy[i] = data[offset + i + 1]
            copy[i + 1] = data[offset + i]
            i += 2
        }
        return copy
    }
}
