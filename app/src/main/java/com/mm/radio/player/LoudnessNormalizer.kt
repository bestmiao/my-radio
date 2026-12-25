package com.mm.radio.player

import androidx.media3.common.C
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 音量均衡（1.0.15，默认开，没有单独设置项——用户定：直接默认设置）：
 * 各台原始音量差很大，切换时忽大忽小。这里在解码后的 PCM 上量 RMS 响度，
 * 把偏响的台慢慢压到统一目标，偏轻的台保持原样（播放器音量最高 1.0，
 * 只能压不能放大，所以目标定在偏响一侧，压完各台听感接近）。
 *
 * 测量点在 AudioTrack 音量之前，所以调播放器音量不会影响测量值，没有反馈环。
 * handleBuffer 跑在播放器音频线程，只做累加；每攒够约 0.5 秒算一次，
 * 增益平滑逼近目标（每步走 1/4），不会忽大忽小；静音段（广告间隔/台间空白）
 * 不参与计算，免得把增益顶回去。
 */
class LoudnessNormalizer(
    private val onGainChanged: (Float) -> Unit,
) : TeeAudioProcessor.AudioBufferSink {

    @Volatile
    var gain: Float = 1f
        private set

    private var sampleRateHz = 0
    private var channelCount = 0
    private var encoding = C.ENCODING_PCM_16BIT
    private var sumSquares = 0.0
    private var sampleCount = 0L

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        this.sampleRateHz = sampleRateHz
        this.channelCount = channelCount
        this.encoding = encoding
        sumSquares = 0.0
        sampleCount = 0L
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        // 只认 16 位和浮点两种 PCM；其他编码直接跳过（不均衡也不出错）
        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                // 1.0.33：每 4 个采样抽 1 个量响度，音频线程 CPU 降到 1/4，RMS 估计足够准
                while (view.remaining() >= 8) {
                    val s = view.short / 32768.0
                    sumSquares += s * s
                    sampleCount++
                    view.position(view.position() + 6)
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                while (view.remaining() >= 16) {
                    val s = view.float.toDouble()
                    sumSquares += s * s
                    sampleCount++
                    view.position(view.position() + 12)
                }
            }
            else -> return
        }
        val window = (sampleRateHz.toLong() * channelCount.coerceAtLeast(1)) / 8 // 抽样后约 0.5 秒（1.0.33）
        if (window <= 0 || sampleCount < window) return

        val rms = sqrt(sumSquares / sampleCount)
        sumSquares = 0.0
        sampleCount = 0L
        if (rms <= 0.0) return
        val rmsDb = 20 * log10(rms)
        if (rmsDb < SILENCE_DB) return // 静音/空白段不算
        val desired = 10.0.pow((TARGET_DB - rmsDb) / 20)
            .coerceIn(MIN_GAIN.toDouble(), 1.0).toFloat()
        val next = gain + (desired - gain) * SMOOTHING
        if (kotlin.math.abs(next - gain) >= 0.005f) {
            gain = next
            onGainChanged(gain)
        }
    }

    /** 切台/停播时重置：新台从原音量开始重新量，避免带着上一个台的增益。 */
    fun reset() {
        sumSquares = 0.0
        sampleCount = 0L
        if (gain != 1f) {
            gain = 1f
            onGainChanged(gain)
        }
    }

    companion object {
        /** 目标响度（RMS dBFS）：广播/音乐流常见 -23~-14，定 -19 压响不压轻。 */
        private const val TARGET_DB = -19.0
        /** 最多压到约 -10dB，再响的台也不至于听不见。 */
        private const val MIN_GAIN = 0.32f
        private const val SILENCE_DB = -55.0
        private const val SMOOTHING = 0.25f
    }
}
