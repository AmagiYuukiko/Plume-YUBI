package com.yg.frenchasr.asr

import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.yg.frenchasr.core.DiarizationModels
import com.yg.frenchasr.core.DiarizationResolvedPaths
import com.yg.frenchasr.core.DiarizationSegment
import java.io.Closeable
import java.io.File

/**
 * 说话人分离推理引擎（封装 sherpa-onnx [OfflineSpeakerDiarization]）。
 *
 * 关键红线（见 PITFALLS #1）：模型文件全部位于外部存储绝对路径，构造
 * `OfflineSpeakerDiarization` 时 `assetManager` **必须传 `null`**，
 * 传非 null 会走 AAsset 分支并导致原生层静默退出。
 */
class DiarizerEngine : Closeable {

    private val lock = Any()
    private var diarizer: OfflineSpeakerDiarization? = null
    private var loadedKey: LoadedKey? = null

    @Volatile var loadError: String? = null; private set
    @Volatile var loadMs: Long = 0L; private set
    @Volatile var lastDiarizeMs: Long = 0L; private set

    val isLoaded: Boolean get() = synchronized(lock) { diarizer != null }

    private data class LoadedKey(
        val segPath: String,
        val embPath: String,
        val threads: Int,
        val numClusters: Int,
        val threshold: Float,
        val minDurationOn: Float,
        val minDurationOff: Float
    )

    /**
     * 加载 Pyannote 分段模型与 3D-Speaker 声纹模型。
     * `numClusters <= 0` 时向 [FastClusteringConfig] 传 `-1`，由 `threshold` 自动聚类人数。
     */
    fun load(
        modelsRoot: File,
        threads: Int = 2,
        numClusters: Int = 0,
        threshold: Float = 0.5f,
        minDurationOn: Float = 0.3f,
        minDurationOff: Float = 0.5f
    ): Boolean {
        val paths = DiarizationModels.resolve(modelsRoot)
        if (paths == null) {
            loadError = "说话人分离模型未安装或缺少必需文件"
            return false
        }
        val safeThreads = sanitizeThreads(threads)
        val effectiveClusters = effectiveNumClusters(numClusters)
        val safeThreshold = sanitizeThreshold(threshold)
        val safeMinOn = minDurationOn.coerceAtLeast(0.05f)
        val safeMinOff = minDurationOff.coerceAtLeast(0.05f)
        val key = LoadedKey(
            segPath = paths.segmentationModel.absolutePath,
            embPath = paths.embeddingModel.absolutePath,
            threads = safeThreads,
            numClusters = effectiveClusters,
            threshold = safeThreshold,
            minDurationOn = safeMinOn,
            minDurationOff = safeMinOff
        )

        synchronized(lock) {
            if (diarizer != null && loadedKey == key) {
                loadError = null
                return true
            }
            releaseLocked()
            val t0 = System.currentTimeMillis()
            loadError = null
            return try {
                val cfg = buildConfig(
                    paths = paths,
                    threads = safeThreads,
                    numClusters = effectiveClusters,
                    threshold = safeThreshold,
                    minDurationOn = safeMinOn,
                    minDurationOff = safeMinOff
                )
                // 关键：模型路径是文件系统绝对路径，AssetManager 必须传 null
                diarizer = OfflineSpeakerDiarization(null, cfg)
                loadedKey = key
                loadMs = System.currentTimeMillis() - t0
                true
            } catch (t: Throwable) {
                loadError = (t.message ?: t.javaClass.simpleName).take(400)
                diarizer = null
                loadedKey = null
                false
            }
        }
    }

    /** 对 16 kHz 单声道 Float32 音频执行离线说话人分离，返回按时间排序的片段列表。 */
    fun diarize(
        samples16k: FloatArray,
        onProgress: ((processedChunks: Int, totalChunks: Int) -> Unit)? = null
    ): List<DiarizationSegment> {
        if (samples16k.isEmpty()) return emptyList()
        return synchronized(lock) {
            val engine = diarizer ?: return emptyList()
            val t0 = System.currentTimeMillis()
            val raw = if (onProgress != null) {
                engine.processWithCallback(
                    samples = samples16k,
                    callback = { processed, total, _ ->
                        onProgress(processed, total)
                        0
                    },
                    arg = 0L
                )
            } else {
                engine.process(samples16k)
            }
            lastDiarizeMs = System.currentTimeMillis() - t0
            raw.map {
                DiarizationSegment(
                    startSec = it.start.toDouble(),
                    endSec = it.end.toDouble(),
                    speaker = it.speaker,
                    confidence = it.confidence
                )
            }.sortedBy { it.startSec }
        }
    }

    fun sampleRate(): Int = synchronized(lock) { diarizer?.sampleRate() ?: 16000 }

    fun release() {
        synchronized(lock) {
            releaseLocked()
        }
    }

    override fun close() {
        release()
    }

    private fun releaseLocked() {
        runCatching { diarizer?.release() }
        diarizer = null
        loadedKey = null
    }

    companion object {
        internal fun effectiveNumClusters(numClusters: Int): Int =
            if (numClusters <= 0) -1 else numClusters.coerceIn(2, 8)

        internal fun sanitizeThreads(threads: Int): Int = threads.coerceIn(1, 8)

        internal fun sanitizeThreshold(threshold: Float): Float =
            if (threshold.isNaN()) 0.5f else threshold.coerceIn(0.2f, 0.9f)

        internal fun buildConfig(
            paths: DiarizationResolvedPaths,
            threads: Int,
            numClusters: Int,
            threshold: Float,
            minDurationOn: Float,
            minDurationOff: Float
        ): OfflineSpeakerDiarizationConfig {
            val pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                model = paths.segmentationModel.absolutePath,
                windowShiftRatio = 0.1f
            )
            val segmentation = OfflineSpeakerSegmentationModelConfig(
                pyannote = pyannote,
                numThreads = threads,
                debug = false,
                provider = "cpu"
            )
            val embedding = SpeakerEmbeddingExtractorConfig(
                model = paths.embeddingModel.absolutePath,
                numThreads = threads,
                debug = false,
                provider = "cpu"
            )
            val clustering = FastClusteringConfig(
                numClusters = numClusters,
                threshold = threshold,
                computeConfidence = true
            )
            return OfflineSpeakerDiarizationConfig(
                segmentation = segmentation,
                embedding = embedding,
                clustering = clustering,
                minDurationOn = minDurationOn,
                minDurationOff = minDurationOff
            )
        }
    }
}
