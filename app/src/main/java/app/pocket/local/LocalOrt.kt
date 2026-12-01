package app.pocket.local

import java.io.File

internal class LocalOrtTensor(
    val shape: LongArray,
    val floats: FloatArray?,
    val longs: LongArray?
)

internal object LocalOrtNative {
    init {
        System.loadLibrary("onnxruntime")
        System.loadLibrary("pocket_ort")
    }
    external fun open(modelPath: String, threads: Int, useGpu: Boolean): Long
    external fun run(
        handle: Long,
        inputNames: Array<String>,
        inputData: Array<Any>,
        inputShapes: Array<LongArray>,
        inputIsLong: BooleanArray,
        outputNames: Array<String>?
    ): Array<LocalOrtTensor>
    external fun close(handle: Long)
}

internal sealed class OrtInput(val name: String, val shape: LongArray) {
    class Floats(name: String, val data: FloatArray, shape: LongArray) : OrtInput(name, shape)
    class Longs(name: String, val data: LongArray, shape: LongArray) : OrtInput(name, shape)
}

internal class LocalOrtSession(
    model: File,
    threads: Int = optimalCpuThreads(max = 4),
    backend: ProcessingBackend = ProcessingBackend.CPU
) : AutoCloseable {
    private var handle = LocalOrtNative.open(model.absolutePath, threads, backend == ProcessingBackend.GPU)

    fun run(inputs: List<OrtInput>, outputNames: Array<String>? = null): Array<LocalOrtTensor> {
        check(handle != 0L) { "The ONNX Runtime session has closed." }
        val names = Array(inputs.size) { inputs[it].name }
        val data = Array<Any>(inputs.size) {
            when (val item = inputs[it]) {
                is OrtInput.Floats -> item.data
                is OrtInput.Longs -> item.data
            }
        }
        val shapes = Array(inputs.size) { inputs[it].shape }
        val isLong = BooleanArray(inputs.size) { inputs[it] is OrtInput.Longs }
        return LocalOrtNative.run(handle, names, data, shapes, isLong, outputNames)
    }

    override fun close() {
        val current = handle
        if (current != 0L) {
            handle = 0L
            LocalOrtNative.close(current)
        }
    }
}
