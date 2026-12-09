package io.github.gcbond.openhc.platform.device

/**
 * 车机硬件性能档位（0.3.50 DeviceProfile 统一分级）：
 * - [LOW]：低配车机（<2GB 内存或小核-only，如 RK3228 / 全志 A33 级）→ 720p30 ≤4Mbps、禁重动效、仅视频解码线程提权、加宽抗抖动缓冲；
 * - [MID]：中配车机（2~3GB，如 msm8953 / msm8996 级）→ 1080p30 ≤8Mbps、保留焦点动效、标准缓冲；
 * - [HIGH]：高配车机（≥4GB，如 sdm660 / 8155 / 8295 级）→ 1080p60 全量清晰度、完整动效、深缓冲激进追帧。
 */
enum class PerformanceTier(val label: String, val rank: Int) {
    LOW("LOW", 0),
    MID("MID", 1),
    HIGH("HIGH", 2),
    ;

    fun stepDown(steps: Int = 1): PerformanceTier {
        val next = (rank - steps.coerceAtLeast(0)).coerceAtLeast(0)
        return fromRank(next)
    }

    fun stepUp(steps: Int = 1, maxTier: PerformanceTier = HIGH): PerformanceTier {
        val next = (rank + steps.coerceAtLeast(0)).coerceAtMost(maxTier.rank)
        return fromRank(next)
    }

    companion object {
        fun fromRank(rank: Int): PerformanceTier = when {
            rank <= 0 -> LOW
            rank == 1 -> MID
            else -> HIGH
        }

        fun fromNameOrNull(raw: String?): PerformanceTier? = when (raw?.trim()?.uppercase(java.util.Locale.ROOT)) {
            "LOW" -> LOW
            "MID" -> MID
            "HIGH" -> HIGH
            else -> null
        }
    }
}

/** 各性能档位对应的全模块查表参数（音视频解码、码率上限、线程提权、动效开关、丢帧降码率阈值）。 */
data class DeviceTierParams(
    val tier: PerformanceTier,
    val maxVideoLongSide: Int,
    val maxVideoShortSide: Int,
    val maxFps: Int,
    val maxBitrateBps: Int,
    /** LOW 档关闭厂商激进低延迟解码参数与超频 operatingRate，防止低配机硬解配置失败回落软解卡顿。 */
    val allowVendorLowLatencyCodec: Boolean,
    val allowHighOperatingRate: Boolean,
    val enableUiAnimations: Boolean,
    val enableUiEffects: Boolean,
    /** 音画同步（投屏画面活跃）模式音频缓冲参数。 */
    val videoAudioStartMs: Int,
    val videoAudioTargetMs: Int,
    val videoAudioMaxMs: Int,
    val videoAudioCatchUpRate: Double,
    /** 纯音频深缓冲模式参数（LOW 档上限收敛至 5.5s，避免视频切回时整段砍掉过长音频积压）。 */
    val audioOnlyStartMs: Int,
    val audioOnlyTargetMs: Int,
    val audioOnlyMaxMs: Int,
    val audioOnlyCatchUpRate: Double,
    /** 线程提权策略：LOW 档仅提视频解码线程，避免控制/网络线程抢占低配车机 CPU。 */
    val boostVideoDecoder: Boolean,
    val boostAudioThreads: Boolean,
    val boostControlThreads: Boolean,
    /** 解码器丢帧率触发动态降码率的阈值与持续秒数。 */
    val dropRateDowngradeThreshold: Float,
    val dropRateSustainSeconds: Int,
) {
    companion object {
        val LOW_PARAMS = DeviceTierParams(
            tier = PerformanceTier.LOW,
            maxVideoLongSide = 1280,
            maxVideoShortSide = 720,
            maxFps = 30,
            maxBitrateBps = 4_000_000,
            allowVendorLowLatencyCodec = false,
            allowHighOperatingRate = false,
            enableUiAnimations = false,
            enableUiEffects = false,
            videoAudioStartMs = 420,
            videoAudioTargetMs = 640,
            videoAudioMaxMs = 2_800,
            videoAudioCatchUpRate = 1.06,
            audioOnlyStartMs = 520,
            audioOnlyTargetMs = 880,
            audioOnlyMaxMs = 5_500,
            audioOnlyCatchUpRate = 1.08,
            boostVideoDecoder = true,
            boostAudioThreads = false,
            boostControlThreads = false,
            dropRateDowngradeThreshold = 0.08f,
            dropRateSustainSeconds = 3,
        )

        val MID_PARAMS = DeviceTierParams(
            tier = PerformanceTier.MID,
            maxVideoLongSide = 1920,
            maxVideoShortSide = 1080,
            maxFps = 30,
            maxBitrateBps = 8_000_000,
            allowVendorLowLatencyCodec = true,
            allowHighOperatingRate = true,
            enableUiAnimations = true,
            enableUiEffects = true,
            videoAudioStartMs = 320,
            videoAudioTargetMs = 480,
            videoAudioMaxMs = 2_000,
            videoAudioCatchUpRate = 1.08,
            audioOnlyStartMs = 480,
            audioOnlyTargetMs = 800,
            audioOnlyMaxMs = 7_500,
            audioOnlyCatchUpRate = 1.10,
            boostVideoDecoder = true,
            boostAudioThreads = true,
            boostControlThreads = true,
            dropRateDowngradeThreshold = 0.12f,
            dropRateSustainSeconds = 4,
        )

        val HIGH_PARAMS = DeviceTierParams(
            tier = PerformanceTier.HIGH,
            maxVideoLongSide = 2560,
            maxVideoShortSide = 1600,
            maxFps = 60,
            maxBitrateBps = 20_000_000,
            allowVendorLowLatencyCodec = true,
            allowHighOperatingRate = true,
            enableUiAnimations = true,
            enableUiEffects = true,
            videoAudioStartMs = 280,
            videoAudioTargetMs = 420,
            videoAudioMaxMs = 2_000,
            videoAudioCatchUpRate = 1.12,
            audioOnlyStartMs = 480,
            audioOnlyTargetMs = 800,
            audioOnlyMaxMs = 9_000,
            audioOnlyCatchUpRate = 1.12,
            boostVideoDecoder = true,
            boostAudioThreads = true,
            boostControlThreads = true,
            dropRateDowngradeThreshold = 0.15f,
            dropRateSustainSeconds = 5,
        )

        fun forTier(tier: PerformanceTier): DeviceTierParams = when (tier) {
            PerformanceTier.LOW -> LOW_PARAMS
            PerformanceTier.MID -> MID_PARAMS
            PerformanceTier.HIGH -> HIGH_PARAMS
        }
    }
}

/**
 * 跨模块共享的当前活跃性能档位桥接槽（由 app 层 `DeviceProfile` 初始化与运行时 `onTrimMemory` 同步写入，
 * 供 `:platform` 层 `AudioTuning` / `ThreadBoost` / `VideoDecoder` / `CongestionBitrateController` 零依赖读取）。
 *
 * 默认使用保守的 [PerformanceTier.MID]（绝不默认 HIGH），待冷启动异步采样完成后立即更新为真实硬件档位。
 */
object ActiveDeviceTier {
    /** 硬件基线档位：决定会话启动时的分辨率/帧率/码率上限与解码器 profile（投屏中途不变更，避免重建解码器）。 */
    @Volatile
    var hardwareTier: PerformanceTier = PerformanceTier.MID

    /** 运行时生效档位（受 `onTrimMemory` 压力滞回降档控制，<= [hardwareTier]）：决定动效开关与音频缓冲策略。 */
    @Volatile
    var effectiveTier: PerformanceTier = PerformanceTier.MID

    /** 当前是否处于 `onTrimMemory` 内存紧张临时收紧缓冲状态。 */
    @Volatile
    var memoryPressureTrimmed: Boolean = false

    fun hardwareParams(): DeviceTierParams = DeviceTierParams.forTier(hardwareTier)

    fun effectiveParams(): DeviceTierParams = DeviceTierParams.forTier(effectiveTier)
}
