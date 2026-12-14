package app.watchman.android.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Color
import java.nio.FloatBuffer

/** The on-device models behind one interface, so the pipeline can be driven by a fake. */
interface Scorer {
    /** Probability the crop is explicit, from the small-image classifier. */
    fun classify(crop: Bitmap): Double
    /** Explicit-part boxes from the detector, in crop pixels; empty when no detector is loaded. */
    fun detect(crop: Bitmap): List<Box>
    val detectorOutput: ModelOutput?
}

class FakeScorer(var classifierScore: Double = 0.0, var boxes: List<Box> = emptyList()) : Scorer {
    var calls = 0
    override fun classify(crop: Bitmap): Double { calls++; return classifierScore }
    override fun detect(crop: Bitmap): List<Box> = boxes
    override val detectorOutput: ModelOutput? = null
}

/**
 * ONNX Runtime with the cheaper of two backends per model, measured at load (ADR-034, ADR-056): XNNPACK with
 * [THREADS] threads, or plain CPU with [THREADS] threads. XNNPACK is quick for float models but
 * cannot run the int8 classifier's quantized operators, which then fall back to one CPU thread.
 * NNAPI was dropped: on the test phone it ran few of these models' operators.
 * Models come verified from the household server.
 */
class OnnxScorer(classifier: ModelEntry, classifierPath: String, detector: ModelEntry?, detectorPath: String?,
                 private val metrics: Metrics? = null) : Scorer, AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val classifierEntry = classifier
    private val detectorEntry = detector
    private val classifierSession: OrtSession
    private val detectorSession: OrtSession?
    /** The backend each model ended up on, with its time on a plain picture. */
    val provider: String

    init {
        val plain = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        val chosen = ArrayList<String>()
        classifierSession = fastest("classify", classifierPath, chosen) { softmaxRun(it, classifier, plain) }
        detectorSession = if (detector != null && detectorPath != null) fastest("detect", detectorPath, chosen) { detectRun(it, detector, plain) } else null
        provider = chosen.joinToString(", ")
        plain.recycle()
    }

    /**
     * Open [path] on each backend and time [WARM_RUNS] rounds after a first run, one run per backend
     * per round, taking each backend's median. Taking turns means a burst of other work (after an
     * install the old service is often still loading) slows every backend alike instead of whichever
     * happened to be timed then; on the test phone two loads six seconds apart chose differently (ADR-057).
     * Keep the one that costs
     * the least CPU time across all its threads (what the battery pays for), unless it is more than
     * [SLOWER_OK] times slower than the quickest: the plain CPU backend ran two to three cores per run
     * for about the same wall time as XNNPACK on one.
     */
    private fun fastest(name: String, path: String, chosen: MutableList<String>, run: (OrtSession) -> Unit): OrtSession {
        class Open(val label: String, val session: OrtSession) {
            val ms = ArrayList<Double>()
            val cpuMs = ArrayList<Double>()
        }
        class Tried(val session: OrtSession, val label: String, val ms: Double, val cpuMs: Double)
        var open = backends().mapNotNull { (label, options) ->
            val session = try { env.createSession(path, options) } catch (_: Throwable) { return@mapNotNull null }
            try {
                run(session)  // the first run of a session is slow
                Open(label, session)
            } catch (_: Throwable) {
                session.close()
                null
            }
        }
        repeat(WARM_RUNS) {
            open = open.filter { o ->
                try {
                    val t0 = System.nanoTime()
                    val cpu0 = android.os.Process.getElapsedCpuTime()
                    run(o.session)
                    o.ms.add((System.nanoTime() - t0) / 1_000_000.0)
                    o.cpuMs.add((android.os.Process.getElapsedCpuTime() - cpu0).toDouble())
                    true
                } catch (_: Throwable) {
                    o.session.close()
                    false
                }
            }
        }
        val tried = open.map { o ->
            val ms = median(o.ms)
            val cpuMs = median(o.cpuMs)
            metrics?.time("warm_${name}_${o.label.substringBefore(' ')}_ms", ms)
            metrics?.time("warm_${name}_${o.label.substringBefore(' ')}_cpu_ms", cpuMs)
            Tried(o.session, o.label, ms, cpuMs)
        }
        val quickest = tried.minOfOrNull { it.ms } ?: throw IllegalStateException("$name: no backend could run the model")
        val best = tried.filter { it.ms <= quickest * SLOWER_OK }.minBy { it.cpuMs }
        tried.filter { it !== best }.forEach { it.session.close() }
        chosen.add("$name ${best.label} ${"%.0f".format(best.ms)} ms, cpu ${"%.0f".format(best.cpuMs)} ms")
        return best.session
    }

    private fun median(xs: List<Double>): Double = xs.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }

    private fun backends(): List<Pair<String, OrtSession.SessionOptions>> {
        val out = ArrayList<Pair<String, OrtSession.SessionOptions>>()
        try {
            val x = OrtSession.SessionOptions()
            // XNNPACK keeps its own thread pool; ORT's own pool stays at one thread and does not spin.
            x.addXnnpack(mapOf("intra_op_num_threads" to THREADS.toString()))
            x.setIntraOpNumThreads(1)
            x.addConfigEntry("session.intra_op.allow_spinning", "0")
            out.add("xnnpack x$THREADS" to x)
        } catch (_: Throwable) { }
        // Spinning keeps worker threads busy-waiting between runs: barely faster, and on the test phone it
        // was most of the app's battery use.
        out.add("cpu x$THREADS" to OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(THREADS)
            addConfigEntry("session.intra_op.allow_spinning", "0")
            addConfigEntry("session.inter_op.allow_spinning", "0")
        })
        return out
    }

    override val detectorOutput: ModelOutput? get() = detectorEntry?.output

    override fun classify(crop: Bitmap): Double = softmaxRun(classifierSession, classifierEntry, crop)

    override fun detect(crop: Bitmap): List<Box> {
        val session = detectorSession ?: return emptyList()
        return detectRun(session, detectorEntry!!, crop)
    }

    private fun softmaxRun(session: OrtSession, entry: ModelEntry, crop: Bitmap): Double {
        val size = entry.input.size.toLong()
        val tensor = Pixels.classifierTensor(crop, entry.input)
        val dims = when (entry.input.layout) {
            "NCHW" -> longArrayOf(1, 3, size, size)
            "CHW" -> longArrayOf(3, size, size)
            else -> longArrayOf(1, size, size, 3)
        }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(tensor), dims).use { t ->
            session.run(mapOf(session.inputNames.first() to t)).use { out ->
                @Suppress("UNCHECKED_CAST")
                val logits = (out[0].value as Array<FloatArray>)[0]
                return Yolo.softmaxPositive(logits, entry.output)
            }
        }
    }

    private fun detectRun(session: OrtSession, entry: ModelEntry, crop: Bitmap): List<Box> {
        val (tensor, lb) = Pixels.letterboxTensor(crop, entry.input)
        val size = entry.input.size.toLong()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(tensor), longArrayOf(1, 3, size, size)).use { t ->
            session.run(mapOf(session.inputNames.first() to t)).use { out ->
                @Suppress("UNCHECKED_CAST")
                val value = out[0].value as Array<Array<FloatArray>>
                val rows = value[0].size
                val anchors = value[0][0].size
                val flat = FloatArray(rows * anchors)
                for (r in 0 until rows) System.arraycopy(value[0][r], 0, flat, r * anchors, anchors)
                return Yolo.decode(flat, intArrayOf(1, rows, anchors), entry.output, lb)
            }
        }
    }

    override fun close() {
        classifierSession.close()
        detectorSession?.close()
    }

    companion object {
        const val THREADS = 4
        const val WARM_RUNS = 5
        /** How much slower than the quickest backend a cheaper one may be and still be chosen. */
        const val SLOWER_OK = 1.5
    }
}
