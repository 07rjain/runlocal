package app.pocket.local

import java.io.File

internal data class WorldPreset(
    val index: Int,
    val fileName: String,
    val title: String,
    val shortTitle: String
)

internal data class WorldAction(
    val steer: Float = 0f,
    val pitch: Float = 0f,
    val throttle: Float = 0.85f,
    val boost: Float = 0f,
    val strafe: Float = 0f
) {
    fun clamped(): WorldAction = WorldAction(
        steer = clamp(steer, -1f, 1f),
        pitch = clamp(pitch, -1f, 1f),
        throttle = clamp(throttle, 0f, 1f),
        boost = clamp(boost, 0f, 1f),
        strafe = clamp(strafe, -1f, 1f)
    )

    companion object {
        private fun clamp(v: Float, lo: Float, hi: Float): Float =
            if (!v.isFinite()) lo else v.coerceIn(lo, hi)
    }
}

internal object WorldModelCatalog {
    const val TINYREALM_BACKEND = "tinyrealm-v1"
    const val FRAME_SIZE = 256
    const val SEED_BYTES = 25_559_040L
    const val DEFAULT_THROTTLE = 0.85f

    val presets: List<WorldPreset> = listOf(
        WorldPreset(0, "seed_0.f16", "Red-Rock Canyon", "Canyon"),
        WorldPreset(1, "seed_1.f16", "Neon Skyway", "Skyway"),
        WorldPreset(2, "seed_2.f16", "Aurora Fjord", "Fjord"),
        WorldPreset(3, "seed_3.f16", "Volcanic Trench", "Trench")
    )

    fun modelFile(directory: File): File = File(directory, "world.onnx")
    fun seedFile(directory: File, preset: WorldPreset): File = File(directory, preset.fileName)
}

internal object WorldNative {
    init {
        System.loadLibrary("onnxruntime")
        System.loadLibrary("pocket_ort")
    }

    external fun open(modelPath: String, threads: Int, useGpu: Boolean): Long
    external fun loadSeed(handle: Long, seedPath: String)
    external fun step(
        handle: Long,
        steer: Float,
        pitch: Float,
        throttle: Float,
        boost: Float,
        strafe: Float,
        argbOut: IntArray
    ): Float
    external fun close(handle: Long)
}

internal class TinyRealmWorldSession(
    modelFile: File,
    threads: Int = optimalCpuThreads(min = 2, max = 6),
    backend: ProcessingBackend = ProcessingBackend.CPU
) : AutoCloseable {
    private var handle: Long = WorldNative.open(
        modelFile.absolutePath,
        threads,
        backend == ProcessingBackend.GPU
    )

    fun loadSeed(seedFile: File) {
        check(handle != 0L) { "The world model session has closed." }
        require(seedFile.isFile && seedFile.length() == WorldModelCatalog.SEED_BYTES) {
            "World seed file is missing or incomplete (${seedFile.name})."
        }
        WorldNative.loadSeed(handle, seedFile.absolutePath)
    }

    /** Advances the world by one frame and writes 256x256 ARGB pixels into [argbOut]. Returns exact native inference ms. */
    fun step(action: WorldAction, argbOut: IntArray): Float {
        check(handle != 0L) { "The world model session has closed." }
        require(argbOut.size == WorldModelCatalog.FRAME_SIZE * WorldModelCatalog.FRAME_SIZE) {
            "Output pixel buffer must be ${WorldModelCatalog.FRAME_SIZE}x${WorldModelCatalog.FRAME_SIZE}."
        }
        val safe = action.clamped()
        return WorldNative.step(handle, safe.steer, safe.pitch, safe.throttle, safe.boost, safe.strafe, argbOut)
    }

    override fun close() {
        val current = handle
        if (current != 0L) {
            handle = 0L
            WorldNative.close(current)
        }
    }
}
