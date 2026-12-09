package io.github.gcbond.openhc.platform.media

import android.os.Process
import io.github.gcbond.openhc.platform.device.ActiveDeviceTier
import io.github.gcbond.openhc.platform.device.DeviceTierParams
import io.github.gcbond.openhc.platform.device.PerformanceTier
import io.github.gcbond.openhc.platform.log.Log
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 投屏关键线程优先级分层与大核拓扑探测（纯 Kotlin/Android API，不依赖 JNI）：
 *
 * - 0.3.50 升级为精确标签白名单（修复子串匹配过宽问题）并与 [ActiveDeviceTier] 联动：
 *   - **LOW 档**：仅提升视频解码线程（`CarO-VideoDecoder`），不提升控制/网络线程，防止低配车机 CPU 饥饿；
 *   - **MID / HIGH 档**：两级分层提权——第一梯队（`URGENT_AUDIO` -19）服务视频解码、音频播放与音视频接收，
 *     第二梯队（`THREAD_PRIORITY_AUDIO` -16）服务控制、发送与麦克风采集。
 */
object ThreadBoost {
    private const val TAG = "CarO-Boost"
    private val loggedSummary = AtomicBoolean(false)

    @Volatile
    private var cachedBigCores: IntArray? = null

    private const val VIDEO_DECODER_LABEL = "caro-videodecoder"

    /** 精确/规范前缀白名单（取代旧版宽泛子串匹配，避免无关线程误进最高优梯队）。 */
    private val TOP_TIER_EXACT_OR_PREFIX = listOf(
        "caro-videodecoder",
        "caro-audioplayer",
        "caro-usb-rx",
        "socket-video",
        "socket-audio",
    )

    /** 严格判定某标签是否为视频解码线程（LOW 档唯一允许提权的线程）。 */
    fun isVideoDecoderLabel(label: String): Boolean =
        label.trim().lowercase(Locale.ROOT) == VIDEO_DECODER_LABEL

    /** 判断该线程标签是否属于最高优先梯队（精确白名单匹配，不再做宽泛子串包含）。 */
    fun isTopTierLabel(label: String): Boolean {
        val norm = label.trim().lowercase(Locale.ROOT)
        if (norm.isEmpty()) return false
        if (TOP_TIER_EXACT_OR_PREFIX.any { prefix -> norm == prefix || norm.startsWith("$prefix-") }) {
            return true
        }
        // 兼容 `*-video-rx` / `*-audio-rx` / `*-rx` 数据接收通道（排除 `*-tx` / `keepalive` / `control`）。
        return norm.endsWith("-rx") || norm.endsWith("-recv")
    }

    /** 按指定档位判定当前线程是否允许提权及目标梯队（0 = 不提权，1 = 次优，2 = 最高优）。 */
    fun boostLevelFor(label: String, tier: PerformanceTier = ActiveDeviceTier.hardwareTier): Int {
        val params = DeviceTierParams.forTier(tier)
        if (isVideoDecoderLabel(label)) {
            return if (params.boostVideoDecoder) 2 else 0
        }
        if (isTopTierLabel(label)) {
            return if (params.boostAudioThreads) 2 else 0
        }
        return if (params.boostControlThreads) 1 else 0
    }

    /**
     * 按线程标签与设备档位自动分级提权（保留既有调用点签名）：
     * LOW 档仅提视频解码线程；MID/HIGH 档按两级白名单分层提权。
     */
    fun boostNetworkThread(label: String) {
        when (boostLevelFor(label)) {
            2 -> applyTier(label, targetNice = Process.THREAD_PRIORITY_URGENT_AUDIO, fallbackNice = Process.THREAD_PRIORITY_AUDIO, tierName = "高优梯队")
            1 -> applyTier(label, targetNice = Process.THREAD_PRIORITY_AUDIO, fallbackNice = Process.THREAD_PRIORITY_URGENT_DISPLAY, tierName = "次优梯队")
            else -> Unit
        }
    }

    /** 第一梯队提权（`URGENT_AUDIO` -19，受限时降级 `AUDIO` -16）；LOW 档对非视频解码线程静默跳过。 */
    fun boostTopTier(label: String) {
        if (boostLevelFor(label) < 2) return
        applyTier(label, targetNice = Process.THREAD_PRIORITY_URGENT_AUDIO, fallbackNice = Process.THREAD_PRIORITY_AUDIO, tierName = "高优梯队")
    }

    /** 第二梯队提权（`AUDIO` -16，受限时降级 `URGENT_DISPLAY` -8）；LOW 档静默跳过控制/发送线程提权。 */
    fun boostSecondaryTier(label: String) {
        if (boostLevelFor(label) < 1) return
        applyTier(label, targetNice = Process.THREAD_PRIORITY_AUDIO, fallbackNice = Process.THREAD_PRIORITY_URGENT_DISPLAY, tierName = "次优梯队")
    }

    private fun applyTier(label: String, targetNice: Int, fallbackNice: Int, tierName: String) {
        val current = Thread.currentThread()
        runCatching { current.priority = if (targetNice <= Process.THREAD_PRIORITY_URGENT_AUDIO) Thread.MAX_PRIORITY else Thread.NORM_PRIORITY + 3 }
        val appliedNice = try {
            Process.setThreadPriority(targetNice)
            targetNice
        } catch (_: Throwable) {
            try {
                Process.setThreadPriority(fallbackNice)
                fallbackNice
            } catch (_: Throwable) {
                Int.MIN_VALUE
            }
        }
        val bigCores = detectBigCores()
        if (loggedSummary.compareAndSet(false, true)) {
            val niceDesc = if (appliedNice == Int.MIN_VALUE) "默认（系统未授予提权）" else "nice=$appliedNice"
            val coreDesc = if (bigCores.isEmpty()) "未读到频点" else "大核 CPU ${bigCores.joinToString(",")}"
            Log.i(TAG, "投屏线程分级提权已启用（首个线程 $label[$tierName]：$niceDesc，$coreDesc）")
        }
    }

    /** 读取各核心最大主频并识别大核索引（只探测一次，失败返回空数组）。 */
    fun detectBigCores(): IntArray {
        cachedBigCores?.let { return it }
        val detected = runCatching {
            val freqs = LinkedHashMap<Int, Long>()
            val cpuDir = File("/sys/devices/system/cpu")
            val entries = cpuDir.listFiles() ?: emptyArray()
            for (entry in entries) {
                val name = entry.name
                if (!name.startsWith("cpu")) continue
                val index = name.substring(3).toIntOrNull() ?: continue
                val maxFreqFile = File(entry, "cpufreq/cpuinfo_max_freq")
                if (!maxFreqFile.isFile || !maxFreqFile.canRead()) continue
                val khz = maxFreqFile.readText().trim().toLongOrNull() ?: continue
                if (khz > 0L) freqs[index] = khz
            }
            if (freqs.isEmpty()) return@runCatching IntArray(0)
            val maxFreq = freqs.values.maxOrNull() ?: return@runCatching IntArray(0)
            val minFreq = freqs.values.minOrNull() ?: maxFreq
            val threshold = if (maxFreq > minFreq) maxFreq - (maxFreq - minFreq) / 4L else maxFreq
            freqs.entries.filter { it.value >= threshold }.map { it.key }.sorted().toIntArray()
        }.getOrElse { IntArray(0) }
        cachedBigCores = detected
        return detected
    }
}
