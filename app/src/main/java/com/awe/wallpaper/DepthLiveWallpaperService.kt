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
    private var depthTexture = 0
    private var position: FloatBuffer
    private var texCoord: FloatBuffer
    private var imageAspect = 1f
    private var viewAspect = 1f

    init {
        val vertices = floatArrayOf(-1f,-1f, 1f,-1f, -1f,1f, 1f,1f)
        val coords = floatArrayOf(0f,1f, 1f,1f, 0f,0f, 1f,0f)
        position = buffer(vertices)
        texCoord = buffer(coords)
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
        depthTexture = loadTexture(depthFile)
        val photo = BitmapFactory.decodeFile(photoFile.absolutePath) ?: error("Wallpaper photo missing")
        imageAspect = photo.width.toFloat() / photo.height
        photo.recycle()
    }

    fun draw(x: Float, y: Float) {
        if (!egl.eglMakeCurrent(display, surface, surface, context)) return
        val w = holder.surfaceFrame.width().coerceAtLeast(1)
        val h = holder.surfaceFrame.height().coerceAtLeast(1)
        viewAspect = w.toFloat() / h
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClearColor(0f,0f,0f,1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        val p = GLES20.glGetAttribLocation(program, "aPosition")
        val t = GLES20.glGetAttribLocation(program, "aTexCoord")
        position.position(0); GLES20.glEnableVertexAttribArray(p); GLES20.glVertexAttribPointer(p,2,GLES20.GL_FLOAT,false,0,position)
        texCoord.position(0); GLES20.glEnableVertexAttribArray(t); GLES20.glVertexAttribPointer(t,2,GLES20.GL_FLOAT,false,0,texCoord)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, photoTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program,"uPhoto"),0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program,"uDepth"),1)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program,"uMotion"),x,y)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program,"uImageAspect"),imageAspect)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program,"uViewAspect"),viewAspect)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4)
        egl.eglSwapBuffers(display,surface)
    }

    fun close() {
        if (display != EGL10.EGL_NO_DISPLAY) {
            egl.eglMakeCurrent(display,EGL10.EGL_NO_SURFACE,EGL10.EGL_NO_SURFACE,EGL10.EGL_NO_CONTEXT)
            if (::surface.isInitialized) egl.eglDestroySurface(display,surface)
            if (::context.isInitialized) egl.eglDestroyContext(display,context)
            egl.eglTerminate(display)
        }
    }

    private fun loadTexture(file: File): Int {
        val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: error("Wallpaper image missing: ${file.name}")
        val ids = IntArray(1); GLES20.glGenTextures(1,ids,0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D,0,bitmap,0); bitmap.recycle()
        return ids[0]
    }

    private fun buffer(values: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(values.size*4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().put(values).apply { position(0) }

    private fun createProgram(vertex: String, fragment: String): Int {
        fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type); GLES20.glShaderSource(id,source); GLES20.glCompileShader(id)
            val status = IntArray(1); GLES20.glGetShaderiv(id,GLES20.GL_COMPILE_STATUS,status,0)
            check(status[0] == GLES20.GL_TRUE) { GLES20.glGetShaderInfoLog(id) }
            return id
        }
        val v = shader(GLES20.GL_VERTEX_SHADER,vertex); val f = shader(GLES20.GL_FRAGMENT_SHADER,fragment)
        val id = GLES20.glCreateProgram(); GLES20.glAttachShader(id,v); GLES20.glAttachShader(id,f); GLES20.glLinkProgram(id)
        val status = IntArray(1); GLES20.glGetProgramiv(id,GLES20.GL_LINK_STATUS,status,0)
        check(status[0] == GLES20.GL_TRUE) { GLES20.glGetProgramInfoLog(id) }
        GLES20.glDeleteShader(v); GLES20.glDeleteShader(f); return id
    }

    companion object {
        private const val VERTEX = "attribute vec2 aPosition; attribute vec2 aTexCoord; varying vec2 vUv; void main(){ gl_Position=vec4(aPosition,0.0,1.0); vUv=aTexCoord; }"
        private const val FRAGMENT = "precision mediump float; varying vec2 vUv; uniform sampler2D uPhoto; uniform sampler2D uDepth; uniform vec2 uMotion; uniform float uImageAspect; uniform float uViewAspect; void main(){ vec2 uv=vUv; if(uImageAspect>uViewAspect){ float scale=uViewAspect/uImageAspect; uv.x=(uv.x-0.5)*scale+0.5; } else { float scale=uImageAspect/uViewAspect; uv.y=(uv.y-0.5)*scale+0.5; } uv=(uv-0.5)*0.90+0.5; float d=texture2D(uDepth,uv).r; float centeredDepth=clamp((d-0.5)*1.35,-0.70,0.70); vec2 displaced=uv+centeredDepth*uMotion*0.14; displaced=clamp(displaced,vec2(0.002),vec2(0.998)); gl_FragColor=texture2D(uPhoto,displaced); }"
    }
}
