package io.github.gcbond.openhc.platform.media

/**
 * 播放缓冲的参数（纯逻辑，可在电脑上测）：毫秒数，以及按采样率换算出的帧数。
 *
 * 默认按有线投屏取低值：攒约 80ms 起播，AudioTrack 自己的缓冲约 40ms（不小于系统最小值），队列长期高于 100ms 就削峰。
 * （起播 60ms、削峰 80ms 在真机上会偶尔放空，所以各加了 20ms。）
 * 「声音延后」[extraDelayMillis] 加在起播门槛、削峰目标和硬上限上：在最低配置之上多攒这么多，声音整体往后挪。
 * 无线垫底 [cushionMillis] 同样加在这三处，见 [withCushion]。
 * 另外带着媒体、导航两路各放到哪个声道（[AudioStreamChoice]，默认自动），建音轨时用（[streamFor]）。
 */
class AudioTuning(
    /** 攒够这么多才开始放（欠载后重新起播也用它）。 */
    val startMillis: Int = 80,
    /** 稳态削峰的目标：每次取走一块后队列仍高于它、持续 [trimHoldMillis]，就逐块丢最旧的压回来。 */
    val targetMillis: Int = 100,
    /** 硬上限：一下子积压超过它（例如网络卡住后一口气补发）就立刻丢到 [targetMillis]。 */
    val maxMillis: Int = 300,
    /** 队列高于目标要持续这么久才开始削峰。 */
    val trimHoldMillis: Int = 2_000,
    /** 两次削峰至少隔这么久，免得听起来断一大截。 */
    val trimSpacingMillis: Int = 200,
    /** 每次削峰最多丢约这么多（至少一块：AAC 一块约 21ms，PCM 实测一包约 5ms）。 */
    val trimStepMillis: Int = 20,
    /** 起播（含放空后重新起播）后这么久之内，队列高于削峰目标就直接压回目标：手机开播时常一口气补发一批。 */
    val startWindowMillis: Int = 1_000,
    /** AudioTrack 自己的缓冲，实际不小于系统给的最小值。 */
    val trackMillis: Int = 40,
    /** 声音延后：起播门槛、削峰目标和硬上限都加这么多。 */
    val extraDelayMillis: Int = 0,
    /** 无线垫底：和声音延后一样加在三处，由连接方式决定，不归设置管（[withCushion]）。 */
    val cushionMillis: Int = 0,
    /** 高出追赶目标这么多毫秒以内算正常波动，不加速；超过则按 [catchUpRate] 微速快放平滑追回。 */
    val catchUpToleranceMillis: Int = 100,
    /** 安卓 8.0 起向系统要低延迟的输出路径（更低版本没有这个选项，照常建）。 */
    val lowLatency: Boolean = true,
    /** 媒体那一路放到哪个声道（[AudioStreamChoice]）。 */
    val mediaStream: Int = AudioStreamChoice.AUTO,
    /** 导航播报那一路放到哪个声道（[AudioStreamChoice]）。 */
    val navigationStream: Int = AudioStreamChoice.AUTO,
    /** 导航那一路额外加的数字增益（分贝，0～[MAX_NAVIGATION_GAIN_DB]），只作用于导航。 */
    val navigationGainDb: Int = 0,
    /** 快放追赶倍率上限（1.0～[MAX_CATCH_UP]）：纯听歌深缓冲或视频同步可单独限定柔和追赶上限。 */
    val maxCatchUpRate: Double = MAX_CATCH_UP,
) {
    init {
        require(startMillis > 0 && startMillis <= targetMillis && targetMillis <= maxMillis) { "要求 0 < 起播 ≤ 削峰目标 ≤ 上限" }
        require(trimHoldMillis >= 0 && trimSpacingMillis >= 0 && startWindowMillis >= 0) { "削峰的时间不能为负" }
        require(trimStepMillis > 0) { "每次削峰的时长必须为正" }
        require(trackMillis > 0) { "音轨缓冲必须为正" }
        require(extraDelayMillis in 0..MAX_EXTRA_DELAY_MILLIS) { "声音延后超出范围: $extraDelayMillis" }
        require(cushionMillis in 0..MAX_EXTRA_DELAY_MILLIS) { "无线垫底超出范围: $cushionMillis" }
        require(catchUpToleranceMillis >= 0) { "追赶容差不能为负" }
        require(AudioStreamChoice.normalize(mediaStream) == mediaStream) { "音乐声道超出范围: $mediaStream" }
        require(AudioStreamChoice.normalize(navigationStream) == navigationStream) { "导航声道超出范围: $navigationStream" }
        require(navigationGainDb in 0..MAX_NAVIGATION_GAIN_DB) { "导航增益超出范围: $navigationGainDb" }
        require(maxCatchUpRate in 1.0..MAX_CATCH_UP) { "追赶上限超出范围: $maxCatchUpRate" }
    }

    /** 这一路放到哪个声道：只有媒体和导航能指定，提示音、通话、铃声一律自动。 */
    fun streamFor(usage: AudioUsage): Int = when (usage) {
        AudioUsage.MEDIA -> mediaStream
        AudioUsage.NAVIGATION -> navigationStream
        AudioUsage.ASSISTANT, AudioUsage.CALL, AudioUsage.RINGTONE -> AudioStreamChoice.AUTO
    }

    /** 这一路要乘的数字增益：只有导航按 [navigationGainDb] 加，其余用途恒为 1。 */
    fun gainFor(usage: AudioUsage): Float = if (usage == AudioUsage.NAVIGATION) PcmGain.linear(navigationGainDb) else 1f

    fun startFrames(sampleRate: Int): Int = framesFor(sampleRate, startMillis + added)

    /** 按用途取起播帧数：导航、提示与通话不叠加无线防扫网垫底 [cushionMillis]，避免首字明显滞后或短提示音攒不够门槛。 */
    fun startFramesFor(usage: AudioUsage, sampleRate: Int): Int =
        if (usage == AudioUsage.MEDIA) startFrames(sampleRate) else framesFor(sampleRate, startMillis + extraDelayMillis)

    fun targetFrames(sampleRate: Int): Int = framesFor(sampleRate, targetMillis + added)

    /** 按用途取追赶目标帧数：通话、语音与导航同样不叠加无线防扫网垫底 [cushionMillis]，避免对话延迟长期偏高。 */
    fun targetFramesFor(usage: AudioUsage, sampleRate: Int): Int =
        if (usage == AudioUsage.MEDIA) targetFrames(sampleRate) else framesFor(sampleRate, targetMillis + extraDelayMillis)

    fun maxFrames(sampleRate: Int): Int = framesFor(sampleRate, maxMillis + added)

    private val added: Int get() = extraDelayMillis + cushionMillis

    /**
     * 同样的参数再垫 [millis]。无线投屏时车机 WiFi 扫描要离开投屏所在的信道，一次停 0.1～0.3 秒（2026-11 比亚迪实车，
     * 系统应用要定位时触发）；声音走 TCP，数据不丢、只是晚到后一口气补来，多攒这么多就能扛过去不放空。
     * [extraHeadroomMillis] 额外加在硬上限 [maxMillis] 上，为 2.4 GHz 拥堵突发补包留足吸收裕量，避免频繁撞顶触发丢音震荡。
     */
    fun withCushion(millis: Int, extraHeadroomMillis: Int = 0): AudioTuning {
        require(extraHeadroomMillis in 0..MAX_EXTRA_DELAY_MILLIS) { "突发裕量超出范围: $extraHeadroomMillis" }
        return AudioTuning(
            startMillis, targetMillis, maxMillis + extraHeadroomMillis, trimHoldMillis, trimSpacingMillis, trimStepMillis, startWindowMillis,
            trackMillis, extraDelayMillis, millis, catchUpToleranceMillis, lowLatency, mediaStream, navigationStream, navigationGainDb, maxCatchUpRate,
        )
    }

    /**
     * 队列比追赶目标高出 [excessFrames] 帧时建议的播放倍率（≥1.0）：
     * 超出 [catchUpToleranceMillis] 以内的算正常波动不加速；之后每多 100ms 快 5%，上限 [maxCatchUpRate]。
     */
    fun catchUpRate(sampleRate: Int, excessFrames: Long): Double {
        val excessMillis = AudioTuning.millisFor(sampleRate, excessFrames.coerceAtLeast(0))
        val above = excessMillis - catchUpToleranceMillis
        if (above <= 0) return 1.0
        return minOf(maxCatchUpRate, 1.0 + above / 100.0 * 0.05)
    }

    /**
     * 按用途计算快放追赶倍率：
     * - 媒体音乐沿用 [catchUpRate]（温和追赶，保音质）；
     * - 通话、语音、导航与提示音采用更紧容差（40ms）与更积极斜率（每 100ms +8%，上限仍 1.20x），快速压低对话积压延迟。
     */
    fun catchUpRateFor(usage: AudioUsage, sampleRate: Int, excessFrames: Long): Double {
        if (usage == AudioUsage.MEDIA) return catchUpRate(sampleRate, excessFrames)
        val excessMillis = AudioTuning.millisFor(sampleRate, excessFrames.coerceAtLeast(0))
        val tolerance = minOf(catchUpToleranceMillis, VOICE_CALL_CATCH_UP_TOLERANCE_MILLIS)
        val above = excessMillis - tolerance
        if (above <= 0) return 1.0
        return minOf(MAX_CATCH_UP, 1.0 + above / 100.0 * VOICE_CALL_CATCH_UP_SLOPE)
    }

    fun trimStepFrames(sampleRate: Int): Int = framesFor(sampleRate, trimStepMillis)

    /** 向系统申请的 AudioTrack 缓冲字节数：约 [trackMillis]，不小于系统最小值 [minimumBytes]。 */
    fun trackBytes(sampleRate: Int, frameBytes: Int, minimumBytes: Int): Int =
        maxOf(minimumBytes, framesFor(sampleRate, trackMillis) * frameBytes)

    override fun toString() = "起播 ${startMillis + added}ms、追赶目标 ${targetMillis + added}ms、" +
        "上限 ${maxMillis + added}ms、音轨约 ${trackMillis}ms、声音延后 +${extraDelayMillis}ms、" +
        (if (cushionMillis > 0) "无线垫底 +${cushionMillis}ms、" else "") +
        "追赶容差 ${catchUpToleranceMillis}ms、低延迟输出${if (lowLatency) "开" else "关"}、音乐声道 ${AudioStreamChoice.label(mediaStream)}、" +
        "导航声道 ${AudioStreamChoice.label(navigationStream)}" +
        (if (navigationGainDb > 0) "、导航增益 +${navigationGainDb}dB" else "")

    companion object {
        const val MAX_EXTRA_DELAY_MILLIS = 1_000

        /** 快放追赶的上限倍率：再快就能听出明显变速。 */
        const val MAX_CATCH_UP = 1.20
        private const val VOICE_CALL_CATCH_UP_TOLERANCE_MILLIS = 40
        private const val VOICE_CALL_CATCH_UP_SLOPE = 0.08

        /** 导航增益上限：+24 dB 约 16 倍，再大底噪会明显。 */
        const val MAX_NAVIGATION_GAIN_DB = 24

        /** 毫秒换算成帧（向下取整，至少 1 帧）。 */
        fun framesFor(sampleRate: Int, millis: Int): Int = maxOf(1, (sampleRate.toLong() * millis / 1000).toInt())

        /** 帧换算成毫秒（向下取整）。 */
        fun millisFor(sampleRate: Int, frames: Long): Long = frames * 1000 / sampleRate

        /**
         * 按车机性能档位查表生成 [AudioTuning]（0.3.50 DeviceProfile 统一参数表）：
         * - LOW 档：音画同步加宽抗抖动缓冲（420/640/2800ms），纯音频深缓冲封顶 5.5s（防视频切回时整段砍过长积压）；
         * - MID 档：标准平衡缓冲（320/480/2000ms，纯音频 7.5s）；
         * - HIGH 档：完整深缓冲与激进追帧（280/420/2000ms，纯音频 9s）；
         * - [memoryTrimmed] 为真（运行时 `onTrimMemory` 压力）时，适度收紧上限缓冲释放内存。
         */
        fun forTier(
            tier: io.github.gcbond.openhc.platform.device.PerformanceTier,
            audioOnly: Boolean = false,
            memoryTrimmed: Boolean = false,
            base: AudioTuning = AudioTuning(),
        ): AudioTuning {
            val p = io.github.gcbond.openhc.platform.device.DeviceTierParams.forTier(tier)
            val start = if (audioOnly) p.audioOnlyStartMs else p.videoAudioStartMs
            val target = if (audioOnly) p.audioOnlyTargetMs else p.videoAudioTargetMs
            val rawMax = if (audioOnly) p.audioOnlyMaxMs else p.videoAudioMaxMs
            val max = if (memoryTrimmed) maxOf(target + 600, rawMax / 2) else rawMax
            val catchUp = if (audioOnly) p.audioOnlyCatchUpRate else p.videoAudioCatchUpRate
            val tolerance = if (audioOnly) 2_200 else base.catchUpToleranceMillis
            return AudioTuning(
                startMillis = start,
                targetMillis = target,
                maxMillis = max,
                trimHoldMillis = base.trimHoldMillis,
                trimSpacingMillis = base.trimSpacingMillis,
                trimStepMillis = base.trimStepMillis,
                startWindowMillis = base.startWindowMillis,
                trackMillis = 200,
                extraDelayMillis = base.extraDelayMillis,
                cushionMillis = base.cushionMillis,
                catchUpToleranceMillis = tolerance,
                lowLatency = false,
                mediaStream = base.mediaStream,
                navigationStream = base.navigationStream,
                navigationGainDb = base.navigationGainDb,
                maxCatchUpRate = catchUp,
            )
        }
    }
}

/**
 * 我们这边「从排进队列到真正从输出端出去」的延迟拆分（毫秒），由播放线程每隔一会儿算一次（纯逻辑，可在电脑上测）：
 *
 * - **队列**：已经收到、还没写进 AudioTrack 的；
 * - **解码**：已经送进 AAC 解码器、还没解出来的（PCM 为 0）；
 * - **音轨已写未播**：写进 AudioTrack、播放头还没走到的（写入帧数 − 播放头位置）；
 * - **硬件**：播放头走过、还没真正从输出端出去的（播放头位置 − 由 `getTimestamp` 推算的此刻正在输出的帧）。
 *   拿不到时间戳、或时间戳太旧（推算出的位置超过播放头 10ms 以上，例如刚从暂停恢复）时为 null（未知），不估。
 *
 * 用户感到的音画差减去 [totalMillis]，就是手机那边加传输占的部分。
 */
class AudioLatency(
    val queueMillis: Long,
    val decoderMillis: Long,
    val trackMillis: Long,
    val hardwareMillis: Long?,
) {
    /** 我们这边的总延迟；硬件部分未知时为 null。 */
    val totalMillis: Long? get() = hardwareMillis?.let { queueMillis + decoderMillis + trackMillis + it }

    override fun toString(): String {
        val parts = "队列 ${queueMillis}ms + 解码 ${decoderMillis}ms + 音轨已写未播 ${trackMillis}ms"
        val total = totalMillis
        return if (total != null) {
            "我们这边总延迟 ${total}ms = $parts + 硬件 ${hardwareMillis}ms（getTimestamp 推算）"
        } else {
            "我们这边总延迟至少 ${queueMillis + decoderMillis + trackMillis}ms = $parts + 硬件部分未知（拿不到时间戳）"
        }
    }

    companion object {
        /**
         * 由播放线程手上的计数算出拆分。
         *
         * @param framesWritten 这个 AudioTrack 建好以来写进去的帧数。
         * @param headPosition 播放头位置（`getPlaybackHeadPosition`，32 位，按无符号传入）。
         * @param timestampFrame `getTimestamp` 给出的「[timestampNanos] 那一刻正在输出的帧」；拿不到或没在播放时传 null。
         * 位置是 32 位的，会回绕：差值按 32 位有符号数解释（真实差值远小于 2^31 帧）。
         */
        fun estimate(
            sampleRate: Int,
            queueFrames: Long,
            decoderFrames: Long,
            framesWritten: Long,
            headPosition: Long,
            timestampFrame: Long?,
            timestampNanos: Long,
            nowNanos: Long,
        ): AudioLatency {
            require(sampleRate > 0) { "采样率必须为正" }
            val pending = signed32(framesWritten - headPosition).coerceAtLeast(0)
            val hardware = timestampFrame?.let { frame ->
                val elapsed = (nowNanos - timestampNanos).coerceAtLeast(0)
                val presentedNow = frame + elapsed * sampleRate / NANOS_PER_SECOND
                val behind = signed32(headPosition - presentedNow)
                // 推算出的位置略超过播放头（取整误差）按 0；超过太多说明时间戳太旧，记为未知。
                if (behind < -(sampleRate / STALE_TOLERANCE_DIVISOR).toLong()) null else behind.coerceAtLeast(0)
            }
            fun millis(frames: Long) = AudioTuning.millisFor(sampleRate, frames)
            return AudioLatency(
                queueMillis = millis(queueFrames.coerceAtLeast(0)),
                decoderMillis = millis(decoderFrames.coerceAtLeast(0)),
                trackMillis = millis(pending),
                hardwareMillis = hardware?.let { millis(it) },
            )
        }

        private const val NANOS_PER_SECOND = 1_000_000_000L

        /** 容差 = 采样率 / 100，即 10ms。 */
        private const val STALE_TOLERANCE_DIVISOR = 100

        private fun signed32(value: Long): Long = value.toInt().toLong()
    }
}
