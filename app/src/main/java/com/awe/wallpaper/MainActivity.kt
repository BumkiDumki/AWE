package com.awe.wallpaper

import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import androidx.exifinterface.media.ExifInterface
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var originalView: ImageView
    private lateinit var depthView: ImageView
    private lateinit var progress: ProgressBar
    private lateinit var saveButton: Button
    private lateinit var applyButton: Button
    private var latestDepth: Bitmap? = null
    private var latestPhoto: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 24, 20, 20)
            setBackgroundColor(Color.rgb(17, 20, 28))
        }

        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "AWE"
            textSize = 30f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "Android Wallpaper Enhancement"
            textSize = 14f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
        }
        val chooseButton = Button(this).apply {
            text = "Choose a photo"
            setOnClickListener { openPhotoPicker() }
        }

        status = TextView(this).apply {
            text = "Choose a photo to generate its depth map."
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(8, 16, 8, 16)
        }
        progress = ProgressBar(this).apply { visibility = View.GONE }

        originalView = makeImageView()
        depthView = makeImageView()
        saveButton = Button(this).apply {
            text = "Save depth map"
            isEnabled = false
            setOnClickListener { saveDepthMap() }
        }
        applyButton = Button(this).apply {
            text = "Apply as live wallpaper"
            isEnabled = false
            setOnClickListener { applyLiveWallpaper() }
        }

        content.addView(title, matchWidth())
        content.addView(subtitle, matchWidth())
        content.addView(chooseButton, matchWidth())
        content.addView(status, matchWidth())
        content.addView(progress)
        content.addView(sectionLabel("Original photo"))
        content.addView(originalView, imageLayout())
        content.addView(sectionLabel("Generated depth map"))
        content.addView(depthView, imageLayout())
        content.addView(saveButton, matchWidth())
        content.addView(applyButton, matchWidth())

        scroll.addView(content)
        root.addView(scroll)
        setContentView(root)
    }

    private fun openPhotoPicker() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQUEST_IMAGE)
    }

    @Deprecated("Uses the system document picker for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == REQUEST_SAVE) {
            if (resultCode != RESULT_OK) {
                status.text = "Save cancelled."
                return
            }
            val destination = data?.data
            if (destination == null) {
                status.text = "Save failed: no destination was selected."
                return
            }
            writeDepthMap(destination)
            return
        }

        if (requestCode != REQUEST_IMAGE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        processPhoto(uri)
    }

    private fun processPhoto(uri: Uri) {
        progress.visibility = View.VISIBLE
        saveButton.isEnabled = false
        applyButton.isEnabled = false
        status.text = "Loading photo…"

        executor.execute {
            try {
                val orientationDegrees = contentResolver.openInputStream(uri).use { stream ->
                    requireNotNull(stream) { "Could not read photo metadata." }
                    ExifInterface(stream).rotationDegrees
                }
                val decoded = contentResolver.openInputStream(uri).use { stream ->
                    requireNotNull(stream) { "Could not open the selected photo." }
                    BitmapFactory.decodeStream(stream)
                } ?: error("The selected image could not be decoded.")

                val bitmap = if (orientationDegrees != 0) {
                    val matrix = Matrix().apply { postRotate(orientationDegrees.toFloat()) }
                    Bitmap.createBitmap(
                        decoded, 0, 0, decoded.width, decoded.height, matrix, true
                    ).also { if (it !== decoded) decoded.recycle() }
                } else {
                    decoded
                }
                val scaled = downscale(bitmap, 2048)
                val depth = DepthEstimator(this).use { it.estimate(scaled) }

                runOnUiThread {
                    originalView.setImageBitmap(scaled)
                    depthView.setImageBitmap(depth)
                    latestDepth = depth
                    latestPhoto = scaled
                    applyButton.isEnabled = true
                    progress.visibility = View.GONE
                    saveButton.isEnabled = true
                    status.text = "Depth map generated. This is relative depth, not measured distance."
                }
            } catch (error: Throwable) {
                runOnUiThread {
                    progress.visibility = View.GONE
                    status.text = "Could not generate depth: ${error.message ?: "unknown error"}"
                }
            }
        }
    }

    private fun applyLiveWallpaper() {
        val photo = latestPhoto
        val depth = latestDepth
        if (photo == null || depth == null) {
            status.text = "Generate a depth map before applying wallpaper."
            return
        }
        progress.visibility = View.VISIBLE
        status.text = "Preparing live wallpaper…"
        executor.execute {
            try {
                writePrivateBitmap(photo, "awe_wallpaper_photo.png")
                writePrivateBitmap(depth, "awe_wallpaper_depth.png")
                runOnUiThread {
                    progress.visibility = View.GONE
                    try {
                        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
                            putExtra(
                                WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                                ComponentName(this@MainActivity, DepthLiveWallpaperService::class.java)
                            )
                        }
                        startActivity(intent)
                        status.text = "Choose AWE Depth Wallpaper in Android's preview, then tap Set wallpaper."
                    } catch (error: Exception) {
                        status.text = "Could not open wallpaper preview: ${error.message ?: "unknown error"}"
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    progress.visibility = View.GONE
                    status.text = "Could not prepare wallpaper: ${error.message ?: "unknown error"}"
                }
            }
        }
    }

    private fun writePrivateBitmap(bitmap: Bitmap, name: String) {
        openFileOutput(name, MODE_PRIVATE).use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                "Could not encode ${name}."
            }
            output.flush()
        }
    }

    private fun saveDepthMap() {
        if (latestDepth == null) {
            status.text = "Generate a depth map before saving."
            return
        }

        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/png"
            putExtra(Intent.EXTRA_TITLE, "AWE-depth.png")
        }

        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_SAVE)
        } catch (error: Exception) {
            status.text = "Could not open the save dialog: ${error.message ?: "unknown error"}"
        }
    }

    private fun writeDepthMap(destination: Uri) {
        val bitmap = latestDepth ?: run {
            status.text = "The depth map is no longer available. Generate it again."
            return
        }

        try {
            val output = contentResolver.openOutputStream(destination, "w")
                ?: error("Android could not open the selected destination.")
            output.use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) {
                    "PNG encoding failed."
                }
                it.flush()
            }
            status.text = "Depth map saved successfully as PNG."
        } catch (error: Exception) {
            status.text = "Save failed: ${error.message ?: "unknown error"}"
        }
    }

    private fun downscale(source: Bitmap, maxSide: Int): Bitmap {
        val largest = maxOf(source.width, source.height)
        if (largest <= maxSide) return source
        val scale = maxSide.toFloat() / largest
        return Bitmap.createScaledBitmap(
            source,
            (source.width * scale).toInt().coerceAtLeast(1),
            (source.height * scale).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun makeImageView() = ImageView(this).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        setBackgroundColor(Color.rgb(35, 39, 49))
        adjustViewBounds = true
    }

    private fun sectionLabel(value: String) = TextView(this).apply {
        text = value
        textSize = 16f
        setTextColor(Color.WHITE)
        setPadding(0, 18, 0, 8)
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    )

    private fun imageLayout() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        260
    ).apply { bottomMargin = 8 }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_IMAGE = 1001
        private const val REQUEST_SAVE = 1002
    }
}
