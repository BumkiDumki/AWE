package com.awe.wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

class DepthEstimator(context: Context) : Closeable {
    private val interpreter: Interpreter

    init {
        val modelFile = context.assets.openFd("midas_small.tflite")
        val model = FileInputStream(modelFile.fileDescriptor).channel.map(
            FileChannel.MapMode.READ_ONLY,
            modelFile.startOffset,
            modelFile.declaredLength
        )
        val options = Interpreter.Options().apply { setNumThreads(4) }
        interpreter = Interpreter(model, options)
        require(interpreter.getInputTensor(0).shape().contentEquals(intArrayOf(1, 256, 256, 3))) {
            "Unexpected MiDaS input shape: ${interpreter.getInputTensor(0).shape().contentToString()}"
        }
    }

    fun estimate(source: Bitmap): Bitmap {
        val inputBitmap = Bitmap.createScaledBitmap(source, 256, 256, true)
        val input = ByteBuffer.allocateDirect(1 * 256 * 256 * 3).order(ByteOrder.nativeOrder())
        val pixel = IntArray(256 * 256)
        inputBitmap.getPixels(pixel, 0, 256, 0, 0, 256, 256)
        for (color in pixel) {
            input.put(Color.red(color).toByte())
            input.put(Color.green(color).toByte())
            input.put(Color.blue(color).toByte())
        }
        input.rewind()

        val output = Array(1) { Array(256) { FloatArray(256) } }
        interpreter.run(input, output)

        var min = Float.POSITIVE_INFINITY
        var max = Float.NEGATIVE_INFINITY
        for (row in output[0]) for (value in row) {
            if (value.isFinite()) {
                min = minOf(min, value)
                max = maxOf(max, value)
            }
        }
        require(min.isFinite() && max.isFinite() && max > min) {
            "The model returned an invalid depth map."
        }

        val colors = IntArray(256 * 256)
        val range = max - min
        for (y in 0 until 256) {
            for (x in 0 until 256) {
                val normalized = ((output[0][y][x] - min) / range).coerceIn(0f, 1f)
                val shade = (normalized * 255f).toInt()
                colors[y * 256 + x] = Color.rgb(shade, shade, shade)
            }
        }
        return Bitmap.createBitmap(colors, 256, 256, Bitmap.Config.ARGB_8888)
    }

    override fun close() {
        interpreter.close()
    }
}
