package com.awe.wallpaper

import android.graphics.BitmapFactory
import android.opengl.EGL14
import android.opengl.GLES20
import android.opengl.GLUtils
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.egl.EGLSurface

class DepthLiveWallpaperService : WallpaperService() {
    override fun onCreateEngine(): Engine = DepthEngine()

    inner class DepthEngine : Engine(), SensorEventListener {
        private val sensorManager by lazy { getSystemService(SENSOR_SERVICE) as SensorManager }
        private val rotationSensor by lazy { sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) }
        private val accelerometer by lazy { sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) }
        private val thread = HandlerThread("AWE-Wallpaper").apply { start() }
        private val handler = Handler(thread.looper)
        private var renderer: DepthRenderer? = null
        @Volatile private var motionX = 0f
        @Volatile private var motionY = 0f
        private var visible = false
        private var surfaceReady = false
        private var baselinePitch: Float? = null
        private var baselineRoll: Float? = null
        private val rotationMatrix = FloatArray(9)
        private val remappedMatrix = FloatArray(9)
        private val orientation = FloatArray(3)
        private val frame = object : Runnable {
            override fun run() {
                if (!visible || !surfaceReady) return
                try {
                    renderer?.draw(motionX, motionY)
                } catch (_: Exception) { }
                handler.postDelayed(this, 33L)
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            handler.post {
                try {
                    renderer?.close()
                    renderer = DepthRenderer(holder, File(filesDir, "awe_wallpaper_photo.png"), File(filesDir, "awe_wallpaper_depth.png"))
                    surfaceReady = true
                    if (visible) handler.removeCallbacks(frame).also { handler.post(frame) }
                } catch (_: Exception) {
                    surfaceReady = false
                }
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            handler.removeCallbacks(frame)
            handler.post { renderer?.close(); renderer = null }
            super.onSurfaceDestroyed(holder)
        }

        override fun onVisibilityChanged(isVisible: Boolean) {
            visible = isVisible
            if (isVisible) {
                baselinePitch = null
                baselineRoll = null
                val sensor = rotationSensor ?: accelerometer
                sensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
                if (surfaceReady) { handler.removeCallbacks(frame); handler.post(frame) }
            } else {
                sensorManager.unregisterListener(this)
                handler.removeCallbacks(frame)
            }
            super.onVisibilityChanged(isVisible)
        }

        override fun onSensorChanged(event: SensorEvent) {
            val pitch: Float
            val roll: Float
            if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                val rotation = (getSystemService(WINDOW_SERVICE) as android.view.WindowManager)
                    .defaultDisplay.rotation
                val (axisX, axisY) = when (rotation) {
                    android.view.Surface.ROTATION_90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
                    android.view.Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
                    android.view.Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
                    else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
                }
                SensorManager.remapCoordinateSystem(rotationMatrix, axisX, axisY, remappedMatrix)
                SensorManager.getOrientation(remappedMatrix, orientation)
                pitch = orientation[1]
                roll = orientation[2]
            } else if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                // Fallback for devices without a rotation-vector sensor.
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                pitch = kotlin.math.atan2(-ax, kotlin.math.sqrt(ay * ay + az * az))
                roll = kotlin.math.atan2(ay, kotlin.math.sqrt(ax * ax + az * az))
            } else {
                return
            }

            if (baselinePitch == null || baselineRoll == null) {
                baselinePitch = pitch
                baselineRoll = roll
                return
            }
            val deltaPitch = pitch - (baselinePitch ?: pitch)
            val deltaRoll = roll - (baselineRoll ?: roll)
            // Independent pitch and roll channels allow full up/down and left/right tilt.
            val targetX = (deltaRoll / 0.45f * 1.35f).coerceIn(-1f, 1f)
            val targetY = (-deltaPitch / 0.45f * 1.35f).coerceIn(-1f, 1f)
            motionX = motionX * 0.82f + targetX * 0.18f
            motionY = motionY * 0.82f + targetY * 0.18f
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

        override fun onDestroy() {
            sensorManager.unregisterListener(this)
            handler.removeCallbacksAndMessages(null)
            handler.post { renderer?.close(); renderer = null; thread.quitSafely() }
            super.onDestroy()
        }
    }
}

private class DepthRenderer(
    private val holder: SurfaceHolder,
    private val photoFile: File,
    private val depthFile: File
) {
    private val egl = EGLContext.getEGL() as EGL10
    private val display: EGLDisplay = egl.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY)
    private lateinit var config: EGLConfig
    private lateinit var context: EGLContext
    private lateinit var surface: EGLSurface
    private var program = 0
    private var photoTexture = 0
    private var mesh: FloatBuffer
    private lateinit var indices: java.nio.ShortBuffer
    private val grid = 128
    private val vertexCount = (grid + 1) * (grid + 1)
    private val strideFloats = 5
    private val depthValues = FloatArray(vertexCount)
    private val meshValues = FloatArray(vertexCount * strideFloats)
    private var imageAspect = 1f
    private var viewAspect = 1f

    init {
        val photo = BitmapFactory.decodeFile(photoFile.absolutePath) ?: error("Wallpaper photo missing")
        val depth = BitmapFactory.decodeFile(depthFile.absolutePath) ?: error("Wallpaper depth map missing")
        imageAspect = photo.width.toFloat() / photo.height.toFloat()

        // Sample the saved depth map once. The wallpaper render loop does no AI inference.
        for (row in 0..grid) {
            for (column in 0..grid) {
                val x = (column.toFloat() / grid * (depth.width - 1)).toInt()
                val y = (row.toFloat() / grid * (depth.height - 1)).toInt()
                val color = depth.getPixel(x, y)
                depthValues[row * (grid + 1) + column] =
                    (android.graphics.Color.red(color) / 255f - 0.5f) * 2f
            }
        }
        depth.recycle()

        var vertex = 0
        for (row in 0..grid) {
            for (column in 0..grid) {
                val x = column.toFloat() / grid * 2f - 1f
                val y = 1f - row.toFloat() / grid * 2f
                val u = column.toFloat() / grid
                val v = row.toFloat() / grid
                val offset = vertex * strideFloats
                meshValues[offset] = x
                meshValues[offset + 1] = y
                meshValues[offset + 2] = depthValues[vertex] * 0.18f
                meshValues[offset + 3] = u
                meshValues[offset + 4] = v
                vertex++
            }
        }

        val indexArray = ShortArray(grid * grid * 6)
        var index = 0
        for (row in 0 until grid) {
            for (column in 0 until grid) {
                val topLeft = row * (grid + 1) + column
                val topRight = topLeft + 1
                val bottomLeft = topLeft + grid + 1
                val bottomRight = bottomLeft + 1
                indexArray[index++] = topLeft.toShort()
                indexArray[index++] = bottomLeft.toShort()
                indexArray[index++] = topRight.toShort()
                indexArray[index++] = topRight.toShort()
                indexArray[index++] = bottomLeft.toShort()
                indexArray[index++] = bottomRight.toShort()
            }
        }
        indices = ByteBuffer.allocateDirect(indexArray.size * 2)
            .order(ByteOrder.nativeOrder()).asShortBuffer().put(indexArray).apply { position(0) }
        mesh = ByteBuffer.allocateDirect(meshValues.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()

        val versions = IntArray(2)
        check(egl.eglInitialize(display, versions))
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attrs = intArrayOf(EGL10.EGL_RENDERABLE_TYPE, 4, EGL10.EGL_SURFACE_TYPE, EGL10.EGL_WINDOW_BIT,
            EGL10.EGL_RED_SIZE,8, EGL10.EGL_GREEN_SIZE,8, EGL10.EGL_BLUE_SIZE,8, EGL10.EGL_ALPHA_SIZE,8, EGL10.EGL_NONE)
        check(egl.eglChooseConfig(display, attrs, configs, 1, count) && count[0] > 0)
        config = configs[0]!!
        context = egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT,
            intArrayOf(0x3098, 2, EGL10.EGL_NONE))
        surface = egl.eglCreateWindowSurface(display, config, holder, null)
        check(egl.eglMakeCurrent(display, surface, surface, context))
        program = createProgram(VERTEX, FRAGMENT)
        photoTexture = loadTexture(photoFile)
        photo.recycle()
    }

    fun draw(x: Float, y: Float) {
        if (!egl.eglMakeCurrent(display, surface, surface, context)) return
        val w = holder.surfaceFrame.width().coerceAtLeast(1)
        val h = holder.surfaceFrame.height().coerceAtLeast(1)
        viewAspect = w.toFloat() / h
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClearColor(0f,0f,0f,1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthFunc(GLES20.GL_LEQUAL)

        // Move actual subdivided surface vertices. Texture coordinates stay attached to the mesh.
        for (vertex in 0 until vertexCount) {
            val offset = vertex * strideFloats
            val depth = depthValues[vertex]
            meshValues[offset] = meshValues[offset] // base x is retained between frames below
            val column = vertex % (grid + 1)
            val row = vertex / (grid + 1)
            val baseX = column.toFloat() / grid * 2f - 1f
            val baseY = 1f - row.toFloat() / grid * 2f
            meshValues[offset] = baseX + x * depth * 0.22f
            meshValues[offset + 1] = baseY + y * depth * 0.22f
            meshValues[offset + 2] = depth * 0.18f
        }
        mesh.position(0)
        mesh.put(meshValues)
        mesh.position(0)

        GLES20.glUseProgram(program)
        val strideBytes = strideFloats * 4
        val p = GLES20.glGetAttribLocation(program, "aPosition")
        val t = GLES20.glGetAttribLocation(program, "aTexCoord")
        GLES20.glEnableVertexAttribArray(p)
        GLES20.glVertexAttribPointer(p,3,GLES20.GL_FLOAT,false,strideBytes,mesh)
        mesh.position(3)
        GLES20.glEnableVertexAttribArray(t)
        GLES20.glVertexAttribPointer(t,2,GLES20.GL_FLOAT,false,strideBytes,mesh)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, photoTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program,"uPhoto"),0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program,"uImageAspect"),imageAspect)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program,"uViewAspect"),viewAspect)
        indices.position(0)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, grid * grid * 6, GLES20.GL_UNSIGNED_SHORT, indices)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        egl.eglSwapBuffers(display,surface)
    }

    fun close() {
        if (display != EGL10.EGL_NO_DISPLAY) {
            egl.eglMakeCurrent(display,EGL10.EGL_NO_SURFACE,EGL10.EGL_NO_SURFACE,EGL10.EGL_NO_CONTEXT)
            if (photoTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(photoTexture), 0)
            if (program != 0) GLES20.glDeleteProgram(program)
            if (::surface.isInitialized) egl.eglDestroySurface(display,surface)
            if (::context.isInitialized) egl.eglDestroyContext(display,context)
            egl.eglTerminate(display)
        }
    }

    private fun loadTexture(file: File): Int {
        val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: error("Wallpaper image missing: ${file.name}")
        val ids = IntArray(1)
        GLES20.glGenTextures(1,ids,0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D,0,bitmap,0)
        bitmap.recycle()
        return ids[0]
    }

    private fun createProgram(vertex: String, fragment: String): Int {
        fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id,source)
            GLES20.glCompileShader(id)
            val status = IntArray(1)
            GLES20.glGetShaderiv(id,GLES20.GL_COMPILE_STATUS,status,0)
            check(status[0] == GLES20.GL_TRUE) { GLES20.glGetShaderInfoLog(id) }
            return id
        }
        val v = shader(GLES20.GL_VERTEX_SHADER,vertex)
        val f = shader(GLES20.GL_FRAGMENT_SHADER,fragment)
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id,v)
        GLES20.glAttachShader(id,f)
        GLES20.glLinkProgram(id)
        val status = IntArray(1)
        GLES20.glGetProgramiv(id,GLES20.GL_LINK_STATUS,status,0)
        check(status[0] == GLES20.GL_TRUE) { GLES20.glGetProgramInfoLog(id) }
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        return id
    }

    companion object {
        private const val VERTEX = "attribute vec3 aPosition; attribute vec2 aTexCoord; varying vec2 vUv; void main(){ gl_Position=vec4(aPosition,1.0); vUv=aTexCoord; }"
        private const val FRAGMENT = "precision mediump float; varying vec2 vUv; uniform sampler2D uPhoto; uniform float uImageAspect; uniform float uViewAspect; void main(){ vec2 uv=vUv; if(uImageAspect>uViewAspect){ float scale=uViewAspect/uImageAspect; uv.x=(uv.x-0.5)*scale+0.5; } else { float scale=uImageAspect/uViewAspect; uv.y=(uv.y-0.5)*scale+0.5; } uv=(uv-0.5)*0.94+0.5; gl_FragColor=texture2D(uPhoto,clamp(uv,vec2(0.001),vec2(0.999))); }"
    }
}
