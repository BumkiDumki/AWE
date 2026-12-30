package com.awe.wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

class DepthEstimator(context: Context) : Closeable {
    private val interpreter: Interpreter

    init {
        val mappedModel = context.assets.openFd("midas_small.tflite").use { asset ->
            FileInputStream(asset.fileDescriptor).channel.map(
                FileChannel.MapMode.READ_ONLY,
                asset.startOffset,
                asset.declaredLength
            )
        }
        interpreter = Interpreter(
            mappedModel,
            Interpreter.Options().apply { setNumThreads(4) }
        )

        val inputShape = interpreter.getInputTensor(0).shape()
        require(inputShape.size == 4 && inputShape[0] == 1) {
            "Unsupported model input shape: ${inputShape.contentToString()}"
        }
    }

    fun estimate(source: Bitmap): Bitmap {
        val inputTensor = interpreter.getInputTensor(0)
        val shape = inputTensor.shape()
        val isNchw = shape[1] == 3
        val height = if (isNchw) shape[2] else shape[1]
        val width = if (isNchw) shape[3] else shape[2]
        val channels = if (isNchw) shape[1] else shape[3]
        require(channels == 3 && width > 0 && height > 0) {
            "Unsupported model input layout: ${shape.contentToString()}"
        }

        val resized = Bitmap.createScaledBitmap(source, width, height, true)
        val pixels = IntArray(width * height)
        resized.getPixels(pixels, 0, width, 0, 0, width, height)

        val input = ByteBuffer.allocateDirect(inputTensor.numBytes())
            .order(ByteOrder.nativeOrder())

        fun writeChannel(value: Int) {
            when (inputTensor.dataType()) {
                DataType.UINT8 -> input.put(value.toByte())
                DataType.FLOAT32 -> {
                    val channelIndex = when (input.position() % 12) {
                        0, 1, 2, 3 -> 0
                        4, 5, 6, 7 -> 1
                        else -> 2
                    }
                    val normalized = value / 255f
                    val mean = floatArrayOf(0.485f, 0.456f, 0.406f)[channelIndex]
                    val std = floatArrayOf(0.229f, 0.224f, 0.225f)[channelIndex]
                    input.putFloat((normalized - mean) / std)
                }
                else -> error("Unsupported model input type: ${inputTensor.dataType()}")
            }
        }

        if (isNchw) {
            for (channel in 0..2) {
                for (color in pixels) {
                    val value = when (channel) {
                        0 -> Color.red(color)
                        1 -> Color.green(color)
                        else -> Color.blue(color)
                    }
                    writeChannel(value)
                }
            }
        } else {
            for (color in pixels) {
                writeChannel(Color.red(color))
                writeChannel(Color.green(color))
                writeChannel(Color.blue(color))
            }
        }
        input.rewind()

        val outputTensor = interpreter.getOutputTensor(0)
        val outputShape = outputTensor.shape()
        val outputCount = outputShape.fold(1) { total, dimension -> total * dimension }
        val outputBuffer = ByteBuffer.allocateDirect(outputTensor.numBytes())
            .order(ByteOrder.nativeOrder())
        interpreter.run(input, outputBuffer)
        outputBuffer.rewind()

        val values = FloatArray(outputCount)
        when (outputTensor.dataType()) {
            DataType.FLOAT32 -> for (i in values.indices) values[i] = outputBuffer.float
            DataType.UINT8 -> {
                val quant = outputTensor.quantizationParams()
                for (i in values.indices) {
                    values[i] = ((outputBuffer.get().toInt() and 0xFF) - quant.zeroPoint) * quant.scale
                }
            }
            else -> error("Unsupported model output type: ${outputTensor.dataType()}")
        }

        var min = Float.POSITIVE_INFINITY
        var max = Float.NEGATIVE_INFINITY
        for (value in values) {
            if (value.isFinite()) {
                min = minOf(min, value)
                max = maxOf(max, value)
            }
        }
        require(min.isFinite() && max.isFinite() && max > min) {
            "The model returned an invalid depth map."
        }

        val spatialDimensions = outputShape.filter { it > 1 }
        require(spatialDimensions.size >= 2) {
            "Unexpected depth output shape: ${outputShape.contentToString()}"
        }
        val depthHeight = spatialDimensions[spatialDimensions.size - 2]
        val depthWidth = spatialDimensions.last()
        require(depthWidth * depthHeight == outputCount) {
            "Unexpected depth output shape: ${outputShape.contentToString()}"
        }

        val colors = IntArray(outputCount)
        val range = max - min
        for (i in values.indices) {
            val normalized = ((values[i] - min) / range).coerceIn(0f, 1f)
            val shade = (normalized * 255f).toInt()
            colors[i] = Color.rgb(shade, shade, shade)
        }
        val depthBitmap = Bitmap.createBitmap(
            colors,
            depthWidth,
            depthHeight,
            Bitmap.Config.ARGB_8888
        )
        return if (depthBitmap.width == source.width && depthBitmap.height == source.height) {
            depthBitmap
        } else {
            Bitmap.createScaledBitmap(depthBitmap, source.width, source.height, true)
        }
    }

    override fun close() {
        interpreter.close()
    }
}
