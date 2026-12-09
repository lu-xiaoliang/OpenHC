package io.github.gcbond.openhc.platform.media

import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 播放手机投过来的一路声音：PCM 直接写 AudioTrack；AAC 先经 MediaCodec 解成 PCM 再写。
 *
 * - **线程**：[queuePcm] / [queueAac] 可以在任意线程调用（通常是协议线程），只复制数据、入队，不阻塞；
 *   解码和阻塞的 AudioTrack.write 都在本类自己的线程上做，[Listener] 也在那个线程上回调。
 * - **缓冲**（参数见 [AudioTuning]）：先攒够起播门槛再开始放；队列长期高于削峰目标就逐块丢最旧的，突发积压超过上限
 *   一次丢回目标；输出快放空（欠载，包括手机暂停播放）时暂停，重新攒够再放。策略在 [AudioJitterQueue]。
 * - **输出**：按 [usage] 设音轨的用途（媒体、导航、提示与语音、通话，见 [AudioUsage.attributes]），音量跟系统对应的那一档走；
 *   设置里给媒体、导航指定了声道号的按号建（[AudioTuning.streamFor]，建音轨见 [PcmTrack]）；
 *   安卓 8.0 起按 [AudioTuning.lowLatency] 向系统要低延迟的输出路径。本类不申请音频焦点（见 [AudioFocusController]），
 *   失去焦点时由调用方用 [setVolume] 压低或静音。
 * - **延迟**：播放线程每隔一会儿算一次 [latency]（队列、解码、音轨已写未播、硬件四段），日志用。
 * - 一个对象对应一次数据会话里的一路：会话结束就 [close]，之后不再出声，线程退出、AudioTrack 和解码器释放。
 */
class AudioPlayer(
    val format: Format,
    private val listener: Listener = Listener { },
    tuning: AudioTuning = AudioTuning(),
    val usage: AudioUsage = AudioUsage.MEDIA,
    /** 写音轨前乘的固定数字增益（1 原样）；只有导航那一路会大于 1，见 [AudioTuning.gainFor]。 */
    val gain: Float = 1f,
) : Closeable {
    /** 当前生效的缓冲与追赶参数；支持运行时按视频活跃度平滑切换，无需重建 AudioTrack。 */
    @Volatile
    var tuning: AudioTuning = tuning
        private set

    enum class Encoding { PCM_16, AAC }

    /** 输入的格式。PCM 是 16 位小端交错（大端的由 [queuePcm] 转换）；AAC 是逐帧的 AAC-LC（可以带 ADTS 头）。 */
    class Format(val sampleRate: Int, val channels: Int, val encoding: Encoding) {
        init {
            require(sampleRate in 8_000..192_000) { "采样率超出范围: $sampleRate" }
            require(channels in 1..2) { "只支持单声道和双声道: $channels" }
        }

        val frameBytes: Int get() = 2 * channels

        override fun toString() = "${sampleRate}Hz/${channels}声道/$encoding"
    }

    sealed class Event {
        /**
         * AudioTrack 建好了：系统最小缓冲、申请的和实际拿到的缓冲（帧数来自 `getBufferSizeInFrames`），
         * 安卓 7.0 起的缓冲容量、安卓 8.0 起实际拿到的性能模式（拿不到的为 null）。
         */
        class TrackReady(
            val sampleRate: Int,
            val frameBytes: Int,
            val minimumBytes: Int,
            val requestedBytes: Int,
            val bufferFrames: Int,
            val capacityFrames: Int?,
            val lowLatencyRequested: Boolean,
            val performanceMode: Int?,
            /** 这一路实际走了哪条路（指定的声道号、导航那一路的属性，见 [PcmTrack.Built.route]），普通情况为空。 */
            val attributesNote: String = "",
        ) : Event() {
            private fun millis(frames: Long) = AudioTuning.millisFor(sampleRate, frames)

            override fun toString(): String {
                val capacity = capacityFrames?.let { "，容量 $it 帧（${millis(it.toLong())}ms）" } ?: ""
                val mode = when (performanceMode) {
                    null -> "系统低于安卓 8.0，没有性能模式"
                    AudioTrack.PERFORMANCE_MODE_LOW_LATENCY -> "低延迟"
                    AudioTrack.PERFORMANCE_MODE_POWER_SAVING -> "省电"
                    AudioTrack.PERFORMANCE_MODE_NONE -> "普通"
                    else -> "未知（$performanceMode）"
                }
                return "音轨就绪：系统最小缓冲 $minimumBytes 字节（${millis(minimumBytes.toLong() / frameBytes)}ms），" +
                    "申请 $requestedBytes 字节（${millis(requestedBytes.toLong() / frameBytes)}ms），" +
                    "实际 $bufferFrames 帧 = ${bufferFrames.toLong() * frameBytes} 字节（${millis(bufferFrames.toLong())}ms）$capacity；" +
                    "性能模式 $mode（${if (lowLatencyRequested) "申请了低延迟" else "没申请低延迟"}）" +
                    (if (attributesNote.isNotEmpty()) "；音轨属性 $attributesNote" else "")
            }
        }


        /** 第一次开始出声：起播时攒了多少毫秒。 */
        class Started(val bufferedMillis: Long) : Event() {
            override fun toString() = "开始出声（起播缓冲 ${bufferedMillis}ms）"
        }

        /** 输出放空，暂停并重新攒数据（手机暂停播放或数据断流）。[count] 是累计次数。 */
        class Starved(val count: Int) : Event() {
            override fun toString() = "缓冲放空，暂停并重新攒数据（累计 $count 次）"
        }

        /** 放空之后重新攒够、又开始出声。 */
        class Resumed(val bufferedMillis: Long) : Event() {
            override fun toString() = "重新开始出声（起播缓冲 ${bufferedMillis}ms）"
        }

        /** 积压超限丢了数据；[totalFrames] 是累计丢掉的帧数。 */
        class Dropped(val totalFrames: Long, val totalMillis: Long) : Event() {
            override fun toString() = "积压超限丢掉旧数据（累计 $totalFrames 帧，约 ${totalMillis}ms）"
        }

        /** 缓冲高出追赶目标，微速快放平滑追回（不丢块）；[excessMillis] 是超出毫秒数，[rate] 是当前倍率。 */
        class CatchUp(val excessMillis: Long, val rate: Double) : Event() {
            override fun toString() = "缓冲高出目标 ${excessMillis}ms，快放 ${"%.2f".format(rate)}x 追赶"
        }

        /** 解码器报告的输出格式。 */
        class OutputFormat(val sampleRate: Int, val channels: Int) : Event() {
            override fun toString() = "解码输出 ${sampleRate}Hz/$channels 声道"
        }

        /** 出错：AudioTrack 或解码器建不起来、写失败等。[fatal] 为 true 时之后不再出声。 */
        class Failed(val detail: String, val fatal: Boolean) : Event() {
            override fun toString() = (if (fatal) "播放失败，之后不再出声：" else "播放出错：") + detail
        }
    }

    fun interface Listener {
        fun onAudioPlayerEvent(event: Event)
    }

    private val queue = AudioJitterQueue(
        startFrames = tuning.startFramesFor(usage, format.sampleRate),
        targetFrames = tuning.targetFramesFor(usage, format.sampleRate),
        maxFrames = tuning.maxFrames(format.sampleRate),
        trimHoldMillis = tuning.trimHoldMillis.toLong(),
        trimSpacingMillis = tuning.trimSpacingMillis.toLong(),
        trimStepFrames = tuning.trimStepFrames(format.sampleRate),
        startWindowMillis = tuning.startWindowMillis.toLong(),
        // 尾包快速排空仅用于短语音/导航/提示/通话；连续媒体必须攒足起播缓冲，防止车机扫网/开门抖动时 40～80ms 反复碎播。
        tailFlushMillis = if (usage == AudioUsage.MEDIA) 0L else TAIL_FLUSH_MILLIS,
        staleDiscardMillis = STALE_DISCARD_MILLIS,
        // 连续媒体启用突发溢出静默收敛：遇到数秒断流后 TCP 集中补包时，一次性对齐到最新实时位置，杜绝 10 倍速快进听感。
        burstSettleMillis = if (usage == AudioUsage.MEDIA) BURST_SETTLE_MILLIS else 0L,
        burstMaxHoldMillis = if (usage == AudioUsage.MEDIA) BURST_MAX_HOLD_MILLIS else 0L,
        // 正常高水位不再靠丢块削峰，改由 AudioTrack 微速快放平滑追赶，彻底消除跳秒/咔哒听感；
        // 媒体流同步启用超限惩罚软化，避免单次突发洪峰整段丢弃数十秒音频。
        steadyTrimEnabled = false,
        softOverflowDrop = (usage == AudioUsage.MEDIA),
    )

    /** 运行时平滑更新缓冲与追赶参数（例如纯听歌 9000ms 深缓冲 ↔ 视频同步 2000ms 之间自动切换）。 */
    fun updateTuning(newTuning: AudioTuning) {
        if (closed) return
        tuning = newTuning
        queue.updateThresholds(
            start = newTuning.startFramesFor(usage, format.sampleRate),
            target = newTuning.targetFramesFor(usage, format.sampleRate),
            max = newTuning.maxFrames(format.sampleRate),
        )
    }

    @Volatile
    private var closed = false

    private val thread = Thread({ run() }, "CarO-AudioPlayer-${usage.name.lowercase()}")

    /** 调用方要的音量（0～1），播放线程发现变了就设到音轨上。 */
    @Volatile
    private var requestedVolume = 1f

    // ---------------- 以下只在播放线程上访问 ----------------
    private var track: AudioTrack? = null
    private var trackRate = 0
    private var trackChannels = 0
    private var trackFrameBytes = 4
    private var framesWritten = 0L
    private var playing = false
    private var started = false
    private var dead = false
    private var decoder: MediaCodec? = null
    private var decoderErrors = 0
    private var trackRebuilds = 0
    private var presentationUs = 0L
    private var pcm = ByteArray(PCM_SCRATCH)
    /** 加增益的临时缓冲（只在播放线程上访问）；[gain] 为 1 时不用。 */
    private var gainBuffer = ByteArray(0)
    private val info = MediaCodec.BufferInfo()
    private var reportedDropped = 0L
    private var appliedVolume = 1f
    private val timestamp = AudioTimestamp()
    private var latencyAt = 0L
    /** 当前快放追赶倍率（1.0 = 原速）；高于追赶目标时 >1.0，追平后回 1.0。 */
    @Volatile
    private var catchUp = 1.0
    private var appliedPlaybackRate = 0
    private var lastCatchUpUpdateNanos = 0L
    private var lastCatchUpLogNanos = 0L
    /** 上次观测到的播放头位置及卡住起始时间（解决部分车机快放空时读头停在离尾部几毫秒不动导致导航焦点不放）。 */
    private var lastHead = -1L
    private var headStuckSinceNanos = 0L

    /** 送进解码器、解出来的帧数：差值就是还在解码器里的。 */
    private var decoderInFrames = 0L
    private var decoderOutFrames = 0L

    /** 最近一次算出的延迟拆分（播放线程约每 250ms 更新一次）；还没开始放时为 null。 */
    @Volatile
    var latency: AudioLatency? = null
        private set

    /** AudioTrack 自己统计的欠载次数（安卓 7.0 起才有，之前为 null）。 */
    @Volatile
    var trackUnderruns: Int? = null
        private set

    init {
        thread.isDaemon = true
        thread.start()
    }

    /** 已经入队、还没写进 AudioTrack 的毫秒数（粗略，给日志用）。 */
    val queuedMillis: Long get() = queue.bufferedFrames * 1000 / format.sampleRate

    /** 累计放空次数。 */
    val starvations: Int get() = queue.starvations

    /** 稳态削峰丢掉的块数和毫秒数（累计）。 */
    val trimmedChunks: Int get() = queue.trimmedChunks
    val trimmedMillis: Long get() = queue.trimmedFrames * 1000 / format.sampleRate

    /** 起播窗口里压回目标丢掉的毫秒数（累计）。 */
    val startTrimmedMillis: Long get() = queue.startTrimmedFrames * 1000 / format.sampleRate

    /** 当前快放追赶倍率（1.0 = 原速）。 */
    val catchUpRate: Double get() = catchUp

    /** 突发积压超过上限时丢掉的毫秒数（累计）。 */
    val droppedMillis: Long get() = queue.droppedFrames * 1000 / format.sampleRate

    /** 放一段 PCM（[bigEndian] 为 true 时按大端的 16 位采样读）。复制后入队，不阻塞。尾部不足一帧的字节丢掉。 */
    fun queuePcm(data: ByteArray, offset: Int, length: Int, bigEndian: Boolean) {
        check(format.encoding == Encoding.PCM_16) { "这个播放器不是 PCM 的" }
        if (closed) return
        queue.offerPcm(data, offset, length, format.frameBytes, bigEndian)
    }

    /** 放一个 AAC 帧（一个 RTP 包的载荷，可以带 ADTS 头）。复制后入队，不阻塞。 */
    fun queueAac(data: ByteArray, offset: Int, length: Int) {
        check(format.encoding == Encoding.AAC) { "这个播放器不是 AAC 的" }
        if (closed || length <= 0) return
        queue.offerCopy(data, offset, length, AacConfig.SAMPLES_PER_FRAME)
    }

    /**
     * 这一路的音量（0 静音、1 原样），用来在失去音频焦点时压低或静音。任意线程调用，不阻塞；
     * 播放线程随即或下一块数据前设到音轨上（音轨重建后也沿用）。
     */
    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        if (clamped != requestedVolume) {
            requestedVolume = clamped
            queue.wakeup()
        }
    }

    /**
     * 停止：丢掉还没写进 AudioTrack 的数据，播放线程随即停下、释放 AudioTrack 和解码器。不阻塞（可以在协议线程上调），
     * 可以重复调用。要等资源真正释放完用 [awaitReleased]。
     */
    override fun close() {
        if (closed) return
        closed = true
        queue.close()
    }

    /** 等播放线程退出（资源已释放），最多 [timeoutMillis]。返回是否已经退出。 */
    fun awaitReleased(timeoutMillis: Long): Boolean {
        if (Thread.currentThread() === thread) return false
        try {
            thread.join(timeoutMillis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return !thread.isAlive
    }

    // ---------------- 播放线程 ----------------

    private fun run() {
        try {
            ThreadBoost.boostTopTier("CarO-AudioPlayer-${usage.name.lowercase()}")
        } catch (e: RuntimeException) {
            // 拿不到高优先级也照样放。
        }
        try {
            ensureTrack(format.sampleRate, format.channels)
            // AAC 先把解码器建起来，首包攒够时立即送解，省掉首包才开解码器的几十毫秒冷启动。
            if (format.encoding == Encoding.AAC && !dead) createDecoder(null)
            while (!closed && !dead) {
                val chunk = queue.take(pollTimeoutMillis())
                applyVolume(false)
                reportDrops()
                if (chunk == null) {
                    // 正在放时把解码器里晚出来的帧也写进去；放空暂停期间不取，免得提前把音轨拉起来。
                    if (playing) decoder?.let { drainQuietly(it, 0L) }
                    checkStarved()
                } else {
                    try {
                        when (format.encoding) {
                            Encoding.PCM_16 -> writePcm(chunk.data, 0, chunk.length)
                            Encoding.AAC -> decode(chunk.data, chunk.length)
                        }
                    } finally {
                        queue.recycle(chunk)
                    }
                }
                applyCatchUp()
                // 这一块处理完再算：它已经在解码器或音轨里，不会漏算。
                refreshLatency()
            }
        } catch (e: Exception) {
            emit(Event.Failed("${e.javaClass.simpleName}：${e.message}", fatal = true))
        } finally {
            release()
        }
    }

    private fun pollTimeoutMillis(): Long {
        if (!playing) return IDLE_POLL_MILLIS
        val t = track ?: return POLL_MILLIS
        val left = remainingTrackFrames(t)
        val window = trackRate.toLong() * LOW_WATER_WINDOW_MILLIS / 1000
        return if (left <= window) LOW_WATER_POLL_MILLIS else POLL_MILLIS
    }

    private fun remainingTrackFrames(t: AudioTrack): Long {
        val head = t.playbackHeadPosition.toLong() and UINT32
        return (framesWritten - head).toInt().toLong().coerceAtLeast(0L)
    }

    private fun ensureTrack(sampleRate: Int, channels: Int): AudioTrack? {
        val current = track
        if (current != null && trackRate == sampleRate && trackChannels == channels) return current
        releaseTrack()
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val frameBytes = 2 * channels
        val minimum = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) {
            fatal("系统不支持 ${sampleRate}Hz/$channels 声道的 16 位 PCM（getMinBufferSize=$minimum）")
            return null
        }
        val requested = tuning.trackBytes(sampleRate, frameBytes, minimum)
        val built = try {
            PcmTrack.build(usage, tuning.streamFor(usage), sampleRate, mask, requested, tuning.lowLatency)
        } catch (e: Exception) {
            fatal("建不起 AudioTrack：${e.javaClass.simpleName}：${e.message}")
            return null
        }
        val created = built.track
        track = created
        trackRate = sampleRate
        trackChannels = channels
        trackFrameBytes = frameBytes
        framesWritten = 0
        playing = false
        catchUp = 1.0
        appliedPlaybackRate = sampleRate
        lastCatchUpUpdateNanos = 0L
        lastCatchUpLogNanos = 0L
        lastHead = -1L
        headStuckSinceNanos = 0L
        latency = null
        applyVolume(true)
        emit(
            Event.TrackReady(
                sampleRate = sampleRate,
                frameBytes = frameBytes,
                minimumBytes = minimum,
                requestedBytes = requested,
                bufferFrames = created.bufferSizeInFrames,
                capacityFrames = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) created.bufferCapacityInFrames else null,
                lowLatencyRequested = built.lowLatencyRequested,
                performanceMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) created.performanceMode else null,
                attributesNote = built.route,
            ),
        )
        return created
    }

    /**
     * 约每 250ms 算一次延迟拆分。硬件部分用 `getTimestamp`：它给出某一时刻正在输出的帧，按经过的时间推到此刻；
     * 没在播放或拿不到时间戳就记为未知，不估。
     */
    private fun refreshLatency() {
        val now = System.nanoTime()
        if (now - latencyAt < LATENCY_REFRESH_NANOS) return
        latencyAt = now
        val t = track ?: return
        if (!started) return
        val head = t.playbackHeadPosition.toLong() and UINT32
        val stamped = playing && t.getTimestamp(timestamp)
        latency = AudioLatency.estimate(
            sampleRate = trackRate,
            queueFrames = queuedFramesAtTrackRate(),
            decoderFrames = decoderInFrames - decoderOutFrames,
            framesWritten = framesWritten,
            headPosition = head,
            timestampFrame = if (stamped) timestamp.framePosition else null,
            timestampNanos = if (stamped) timestamp.nanoTime else 0L,
            nowNanos = System.nanoTime(),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) trackUnderruns = t.underrunCount
    }

    /** 队列里的帧按输入采样率计；解码输出的采样率和输入不同时换算到音轨的采样率。 */
    private fun queuedFramesAtTrackRate(): Long {
        val frames = queue.bufferedFrames
        return if (format.encoding == Encoding.AAC || trackRate == format.sampleRate) frames else frames * trackRate / format.sampleRate
    }

    /** 写一段 16 位小端 PCM；没在放就先尽量预填再开始放（数据已经攒够了才会到这里）。遇到音轨失效（如车机开门切音频路由）自动重建。 */
    private fun writePcm(data: ByteArray, offset: Int, length: Int, allowExtraPrefill: Boolean = true) {
        var t = track ?: return
        var source = data
        var sourceOffset = offset
        if (gain != 1f && length > 0) {
            if (gainBuffer.size < length) gainBuffer = ByteArray(length)
            PcmGain.apply(data, offset, length, gain, gainBuffer)
            source = gainBuffer
            sourceOffset = 0
        }
        var done = 0
        var zeroWrites = 0
        while (done < length && !closed && !dead) {
            if (!playing) {
                // 停着时先非阻塞预填：PCM 单块仅 ~5ms，顺带把队列里已就绪的块也尽量填满音轨缓冲再 play()，避免首拍欠载。
                val prefill = t.write(source, sourceOffset + done, length - done, AudioTrack.WRITE_NON_BLOCKING)
                if (prefill == ERROR_DEAD_OBJECT) {
                    t = rebuildTrack("AudioTrack.write（预填）返回 ERROR_DEAD_OBJECT") ?: return
                    continue
                }
                if (prefill < 0) {
                    fatal("AudioTrack.write 返回 $prefill")
                    return
                }
                done += prefill
                framesWritten += prefill / trackFrameBytes
                var leftover: AudioJitterQueue.Chunk? = null
                var leftoverOff = 0
                if (allowExtraPrefill && done >= length && format.encoding == Encoding.PCM_16 && gain == 1f) {
                    var extraChunks = 0
                    while (extraChunks < MAX_PREFILL_CHUNKS && !closed && !dead) {
                        val next = queue.take(0) ?: break
                        val w = t.write(next.data, 0, next.length, AudioTrack.WRITE_NON_BLOCKING)
                        if (w == ERROR_DEAD_OBJECT) {
                            queue.recycle(next)
                            rebuildTrack("AudioTrack.write（连续预填）返回 ERROR_DEAD_OBJECT")
                            return
                        }
                        if (w < 0) {
                            queue.recycle(next)
                            fatal("AudioTrack.write 返回 $w")
                            return
                        }
                        framesWritten += w / trackFrameBytes
                        extraChunks++
                        if (w < next.length) {
                            leftover = next
                            leftoverOff = w
                            break
                        }
                        queue.recycle(next)
                    }
                }
                if (closed || dead) {
                    leftover?.let(queue::recycle)
                    return
                }
                try {
                    t.play()
                } catch (e: IllegalStateException) {
                    leftover?.let(queue::recycle)
                    t = rebuildTrack("AudioTrack.play 异常（${e.message}）") ?: return
                    continue
                }
                playing = true
                lastHead = -1L
                headStuckSinceNanos = 0L
                val leftoverFrames = leftover?.let { (it.length - leftoverOff) / trackFrameBytes } ?: 0
                val buffered = (queue.bufferedFrames + (length - done) / trackFrameBytes + leftoverFrames + remainingTrackFrames(t)) * 1000 / trackRate
                if (!started) {
                    started = true
                    emit(Event.Started(buffered))
                } else {
                    emit(Event.Resumed(buffered))
                }
                if (leftover != null) {
                    try {
                        writePcm(leftover.data, leftoverOff, leftover.length - leftoverOff, allowExtraPrefill = false)
                    } finally {
                        queue.recycle(leftover)
                    }
                    return
                }
                if (done >= length) break
            }
            val n = t.write(source, sourceOffset + done, length - done, AudioTrack.WRITE_BLOCKING)
            if (n == ERROR_DEAD_OBJECT) {
                t = rebuildTrack("AudioTrack.write 返回 ERROR_DEAD_OBJECT") ?: return
                continue
            }
            if (n < 0) {
                fatal("AudioTrack.write 返回 $n")
                return
            }
            if (n == 0) {
                zeroWrites++
                if (zeroWrites >= MAX_ZERO_WRITES) {
                    t = rebuildTrack("AudioTrack.write 连续返回 0（音轨可能被系统路由挂起）") ?: return
                    zeroWrites = 0
                    continue
                }
                if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    try {
                        t.play()
                    } catch (e: IllegalStateException) {
                        t = rebuildTrack("AudioTrack 恢复播放异常（${e.message}）") ?: return
                        zeroWrites = 0
                        continue
                    }
                }
                try {
                    Thread.sleep(ZERO_WRITE_SLEEP_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                continue
            }
            zeroWrites = 0
            done += n
            framesWritten += n / trackFrameBytes
        }
    }

    /** 车机开门提示音或音频路由切换导致 AudioTrack 失效时，原地重建音轨继续播，不永久断流。 */
    private fun rebuildTrack(reason: String): AudioTrack? {
        if (trackRebuilds >= MAX_TRACK_REBUILDS) {
            fatal("$reason（重建音轨已达上限 $MAX_TRACK_REBUILDS 次）")
            return null
        }
        trackRebuilds++
        emit(Event.Failed("$reason，正在重建音轨（第 $trackRebuilds 次）", fatal = false))
        val rate = if (trackRate > 0) trackRate else format.sampleRate
        val ch = if (trackChannels > 0) trackChannels else format.channels
        releaseTrack()
        return ensureTrack(rate, ch)
    }

    /** 调用方要的音量变了（或刚建好音轨，[force]）就设到音轨上。 */
    private fun applyVolume(force: Boolean) {
        val t = track ?: return
        val volume = requestedVolume
        if (!force && volume == appliedVolume) return
        try {
            t.setVolume(volume)
            appliedVolume = volume
        } catch (e: IllegalStateException) {
            // 音轨刚好在释放：下一块数据时再设。
        }
    }

    /**
     * 队列空了：AudioTrack 里也快放完时暂停并 flush 清残渣，等重新攒够再放；突发收敛期同步静默暂停音轨防欠载爆音。
     * 部分车机在缓冲快空时读头会停在离尾部几毫秒不动，持续 [HEAD_STUCK_NANOS] 也按放完处理，避免导航/语音焦点一直不放。
     */
    private fun checkStarved() {
        val t = track ?: return
        if (!playing) return
        if (queue.bufferedFrames > 0) {
            if (!queue.isBurstSettling) return
            if (remainingTrackFrames(t) > trackRate.toLong() * LOW_WATER_MILLIS / 1000) return
            try {
                t.pause()
            } catch (_: IllegalStateException) {
            }
            playing = false
            return
        }
        val head = t.playbackHeadPosition.toLong() and UINT32
        val left = (framesWritten - head).toInt().toLong().coerceAtLeast(0L)
        if (left <= trackRate.toLong() * LOW_WATER_MILLIS / 1000) {
            pauseAndStarve(t)
            return
        }
        if (head != lastHead) {
            lastHead = head
            headStuckSinceNanos = 0L
            return
        }
        val now = System.nanoTime()
        if (headStuckSinceNanos == 0L) headStuckSinceNanos = now
        if (now - headStuckSinceNanos >= HEAD_STUCK_NANOS) pauseAndStarve(t)
    }

    /** 暂停并清掉音轨里未播残渣，防止恢复播放时重复尾巴/抢拍。 */
    private fun pauseAndStarve(t: AudioTrack) {
        try {
            t.pause()
        } catch (_: IllegalStateException) {
        }
        try {
            t.flush()
        } catch (_: Exception) {
        }
        framesWritten = 0
        playing = false
        if (catchUp != 1.0 && trackRate > 0) {
            runCatching { t.playbackRate = trackRate }
        }
        catchUp = 1.0
        appliedPlaybackRate = trackRate
        lastCatchUpUpdateNanos = 0L
        lastCatchUpLogNanos = 0L
        lastHead = -1L
        headStuckSinceNanos = 0L
        queue.onStarved()
        emit(Event.Starved(queue.starvations))
    }

    /**
     * 队列高出追赶目标时不丢块，改由 AudioTrack 微速快放（上限 1.20x）平滑追赶，追平后回原速。
     * 倍率按 0.02 步进量化并带更新节流，避免每包 5ms 反复触发 AudioTrack.setPlaybackRate IPC 与日志刷屏。
     */
    private fun applyCatchUp() {
        val t = track ?: return
        if (!playing || trackRate <= 0) return
        val frames = queuedFramesAtTrackRate()
        val target = queue.target.toLong()
        val raw = if (frames > target) tuning.catchUpRateFor(usage, trackRate, frames - target) else 1.0
        val wanted = quantizeCatchUpRate(raw)
        val rate = (trackRate * wanted).toInt().coerceIn(trackRate / 2, trackRate * 2)
        if (rate == appliedPlaybackRate) return
        val now = System.nanoTime()
        // 非回原速调整做 250ms 节流，防止水位在台阶边界来回抖动。
        if (wanted > 1.0 && catchUp > 1.0 && now - lastCatchUpUpdateNanos < CATCH_UP_MIN_UPDATE_NANOS) return
        val wasCatchingUp = catchUp > 1.0
        catchUp = wanted
        appliedPlaybackRate = rate
        lastCatchUpUpdateNanos = now
        try {
            t.playbackRate = rate
        } catch (_: IllegalStateException) {
        }
        if (wanted > 1.0 && (!wasCatchingUp || now - lastCatchUpLogNanos >= CATCH_UP_LOG_INTERVAL_NANOS)) {
            lastCatchUpLogNanos = now
            emit(Event.CatchUp(AudioTuning.millisFor(trackRate, frames - target), wanted))
        }
    }

    private fun reportDrops() {
        val dropped = queue.droppedFrames
        if (dropped == reportedDropped) return
        reportedDropped = dropped
        emit(Event.Dropped(dropped, dropped * 1000 / format.sampleRate))
    }

    // ---------------- AAC ----------------

    private var decoderRate = 0
    private var decoderChannels = 0
    private val adtsScratch = AacConfig.AdtsScratch()

    private fun decode(unit: ByteArray, length: Int) {
        val adts = if (AacConfig.parseAdtsInto(unit, 0, length, adtsScratch)) adtsScratch else null
        val from = adts?.headerLength ?: 0
        val to = adts?.frameLength ?: length
        if (to <= from) return
        if (adts != null && decoder != null) {
            val ch = if (adts.channelConfig in 1..2) adts.channelConfig else format.channels
            if (adts.sampleRate != decoderRate || ch != decoderChannels) {
                decoder?.let { drainQuietly(it, OUTPUT_WAIT_US) }
                releaseDecoder()
            }
        }
        val codec = decoder ?: createDecoder(adts) ?: return
        try {
            var queued = false
            for (attempt in 0 until MAX_INPUT_RETRIES) {
                if (closed || dead) return
                drain(codec, 0L)
                if (closed || dead) return
                val index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (index >= 0) {
                    val input: ByteBuffer = codec.getInputBuffer(index) ?: return
                    input.clear()
                    input.put(unit, from, to - from)
                    codec.queueInputBuffer(index, 0, to - from, presentationUs, 0)
                    val stepRate = if (decoderRate > 0) decoderRate else format.sampleRate
                    presentationUs += AacConfig.SAMPLES_PER_FRAME * 1_000_000L / stepRate
                    decoderInFrames += AacConfig.SAMPLES_PER_FRAME
                    queued = true
                    break
                }
                // 输入缓冲暂时被输出占用：先排空输出并写音轨再重试，不丢这一帧音乐。
                drain(codec, OUTPUT_WAIT_US)
            }
            if (!queued) return
            // 队列里还有待解包时缩短等待，尽快继续喂；无后续包时多等一会儿立刻取出。
            val waitUs = if (queue.bufferedFrames > 0) OUTPUT_WAIT_BURST_US else OUTPUT_WAIT_US
            drain(codec, waitUs)
        } catch (e: Exception) {
            decoderFailed("解码出错：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun drainQuietly(codec: MediaCodec, waitUs: Long) {
        try {
            drain(codec, waitUs)
        } catch (e: Exception) {
            decoderFailed("解码出错：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun createDecoder(adts: AacConfig.AdtsScratch?): MediaCodec? {
        if (decoderErrors >= MAX_DECODER_ERRORS) return null
        val csd = adts?.audioSpecificConfig() ?: AacConfig.audioSpecificConfig(format.sampleRate, format.channels)
        val rate = adts?.sampleRate ?: format.sampleRate
        val channels = if (adts != null && adts.channelConfig in 1..2) adts.channelConfig else format.channels
        return try {
            val codec = configureAacCodec(rate, channels, csd, realtime = true)
                ?: configureAacCodec(rate, channels, csd, realtime = false)
            decoder = codec
            decoderRate = rate
            decoderChannels = channels
            codec
        } catch (e: Exception) {
            decoderFailed("建不起 AAC 解码器：${e.javaClass.simpleName}：${e.message}")
            null
        }
    }

    private fun configureAacCodec(rate: Int, channels: Int, csd: ByteArray, realtime: Boolean): MediaCodec? {
        val mediaFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels)
        mediaFormat.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
        if (realtime) mediaFormat.setInteger(MediaFormat.KEY_PRIORITY, 0)
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        return try {
            codec.configure(mediaFormat, null, null, 0)
            codec.start()
            codec
        } catch (e: RuntimeException) {
            codec.release()
            if (realtime) null else throw e
        }
    }

    /** 取出解码器里已经解好的 PCM 写进音轨。第一次最多等 [waitUs]，拿到一块之后不再等。 */
    private fun drain(codec: MediaCodec, waitUs: Long) {
        var wait = waitUs
        while (!closed) {
            val index = codec.dequeueOutputBuffer(info, wait)
            when {
                index >= 0 -> {
                    wait = 0L
                    val size = info.size
                    var copied = false
                    if (size > 0) {
                        val output = codec.getOutputBuffer(index)
                        if (output != null) {
                            if (pcm.size < size) pcm = ByteArray(size)
                            output.position(info.offset)
                            output.get(pcm, 0, size)
                            decoderOutFrames += size / trackFrameBytes
                            copied = true
                        }
                    }
                    // 拷贝完 PCM 立刻归还解码器输出缓冲，避免阻塞写 AudioTrack 期间占着解码器池。
                    codec.releaseOutputBuffer(index, false)
                    if (copied) writePcm(pcm, 0, size)
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val out = codec.outputFormat
                    val rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    val channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    emit(Event.OutputFormat(rate, channels))
                    if (channels in 1..2) ensureTrack(rate, channels) else fatal("解码输出 $channels 声道，不支持")
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                // 其余（老接口的输出缓冲变化）不用处理。
            }
        }
    }

    private fun decoderFailed(detail: String) {
        decoderErrors++
        releaseDecoder()
        decoderInFrames = 0
        decoderOutFrames = 0
        val fatal = decoderErrors >= MAX_DECODER_ERRORS
        emit(Event.Failed(detail, fatal))
        if (fatal) dead = true
    }

    // ---------------- 收尾 ----------------

    private fun fatal(detail: String) {
        dead = true
        emit(Event.Failed(detail, fatal = true))
    }

    private fun release() {
        releaseDecoder()
        releaseTrack()
    }

    private fun releaseDecoder() {
        val codec = decoder ?: return
        decoder = null
        try {
            codec.stop()
        } catch (e: Exception) {
            // 已经坏掉的解码器 stop 也可能抛，照样释放。
        }
        try {
            codec.release()
        } catch (e: Exception) {
            // 忽略。
        }
    }

    private fun releaseTrack() {
        val t = track ?: return
        track = null
        playing = false
        try {
            t.pause()
            t.flush()
        } catch (e: Exception) {
            // 忽略。
        }
        t.release()
    }

    private fun emit(event: Event) {
        try {
            listener.onAudioPlayerEvent(event)
        } catch (e: Exception) {
            // 回调自己的问题不影响播放。
        }
    }

    internal companion object {
        private const val POLL_MILLIS = 10L
        private const val LOW_WATER_POLL_MILLIS = 3L
        private const val IDLE_POLL_MILLIS = 250L
        private const val TAIL_FLUSH_MILLIS = 80L
        private const val STALE_DISCARD_MILLIS = 2_500L
        /** 突发收敛等待须短于车机 AudioTrack 硬件缓冲（比亚迪约 80ms），避免单次轻度溢出强行把音轨抽干停顿。 */
        private const val BURST_SETTLE_MILLIS = 60L
        private const val BURST_MAX_HOLD_MILLIS = 400L
        private const val LATENCY_REFRESH_NANOS = 250_000_000L
        private const val CATCH_UP_MIN_UPDATE_NANOS = 250_000_000L
        private const val CATCH_UP_LOG_INTERVAL_NANOS = 3_000_000_000L

        /** 把连续快放倍率按 0.02 步进量化，避免微弱水位变化高频改写 AudioTrack 采样率。 */
        internal fun quantizeCatchUpRate(raw: Double): Double {
            if (raw <= 1.005) return 1.0
            val steps = kotlin.math.round((raw - 1.0) / 0.02).toInt().coerceAtLeast(1)
            return minOf(AudioTuning.MAX_CATCH_UP, 1.0 + steps * 0.02)
        }

        /** AudioTrack 里剩下不到这么多毫秒、队列又空着，就算放空。 */
        private const val LOW_WATER_MILLIS = 2L
        /** 队列空着、播放头这么久没动，当作放完（防止导航/语音焦点卡死）。 */
        private const val HEAD_STUCK_NANOS = 250_000_000L
        private const val LOW_WATER_WINDOW_MILLIS = 12L
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val MAX_INPUT_RETRIES = 5

        /** 送进一帧后等它解出来的上限；队列里还有待解包时缩短等待避免拖慢补流。 */
        private const val OUTPUT_WAIT_US = 5_000L
        private const val OUTPUT_WAIT_BURST_US = 1_000L
        private const val MAX_DECODER_ERRORS = 5
        private const val MAX_TRACK_REBUILDS = 5
        private const val MAX_ZERO_WRITES = 20
        private const val ZERO_WRITE_SLEEP_MS = 5L
        private const val MAX_PREFILL_CHUNKS = 12
        /** 等同于 AudioTrack.ERROR_DEAD_OBJECT（API 24 公开，值固定为 -6，兼容 minSdk 23）。 */
        private const val ERROR_DEAD_OBJECT = -6
        private const val PCM_SCRATCH = 16 * 1024
        private const val UINT32 = 0xFFFF_FFFFL
    }
}
