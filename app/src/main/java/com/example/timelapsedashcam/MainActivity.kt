package com.example.timelapsedashcam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.*
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.*
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var viewFinder: PreviewView
    private lateinit var tvTopOverlay: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvTelemetry: TextView
    private lateinit var etCustomText: EditText
    private lateinit var btnRecord: Button

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private var currentSpeedKmh = 0
    private var currentLat = 0.0
    private var currentLon = 0.0
    private var hasGps = false

    private var isRecording = false
    private var frameCount = 0
    private val handler = Handler(Looper.getMainLooper())
    private val encoderExecutor = Executors.newSingleThreadExecutor()

    private var mediaCodec: MediaCodec? = null
    private var mediaMuxer: MediaMuxer? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var tempMp4File: File? = null

    private val VIDEO_WIDTH = 1280
    private val VIDEO_HEIGHT = 720
    private val TARGET_FPS = 15

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        viewFinder = findViewById(R.id.viewFinder)
        tvTopOverlay = findViewById(R.id.tvTopOverlay)
        tvStatus = findViewById(R.id.tvStatus)
        tvTelemetry = findViewById(R.id.tvTelemetry)
        etCustomText = findViewById(R.id.etCustomText)
        btnRecord = findViewById(R.id.btnRecord)

        etCustomText.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val txt = s?.toString()?.trim() ?: ""
                tvTopOverlay.text = if (txt.isEmpty()) "DashCam" else txt
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        if (allPermissionsGranted()) {
            startCamera()
            startGpsUpdates()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION),
                101
            )
        }

        btnRecord.setOnClickListener {
            if (!isRecording) {
                startTimeLapseRecording()
            } else {
                stopTimeLapseRecording()
            }
        }
    }

    private fun allPermissionsGranted(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
               ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (allPermissionsGranted()) {
            startCamera()
            startGpsUpdates()
        } else {
            Toast.makeText(this, "Potrebne su dozvole za Kameru i GPS!", Toast.LENGTH_LONG).show()
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(viewFinder.surfaceProvider)
            }
            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(this, cameraSelector, preview)
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("MissingPermission")
    private fun startGpsUpdates() {
        val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L).build()
        fusedLocationClient.requestLocationUpdates(locationRequest, object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                hasGps = true
                currentLat = loc.latitude
                currentLon = loc.longitude
                currentSpeedKmh = if (loc.hasSpeed()) Math.round(loc.speed * 3.6f) else 0

                val coords = String.format(Locale.US, "%.5f, %.5f", currentLat, currentLon)
                tvTelemetry.text = "GPS: $coords | $currentSpeedKmh km/h"
            }
        }, Looper.getMainLooper())
    }

    private fun startTimeLapseRecording() {
        val timeStamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault()).format(Date())
        tempMp4File = File(cacheDir, "DashCam_$timeStamp.mp4")

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, VIDEO_WIDTH, VIDEO_HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, TARGET_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }

        mediaMuxer = MediaMuxer(tempMp4File!!.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        trackIndex = -1
        muxerStarted = false
        frameCount = 0
        isRecording = true

        etCustomText.visibility = View.GONE
        btnRecord.text = "ZAUSTAVI"
        btnRecord.setBackgroundColor(Color.parseColor("#43A047"))
        tvStatus.setTextColor(Color.parseColor("#FF1744"))

        handler.post(captureRunnable)
    }

    private val captureRunnable = object : Runnable {
        override fun run() {
            if (!isRecording) return

            val rawBitmap = viewFinder.bitmap
            if (rawBitmap != null) {
                val frameBitmap = drawTelemetryOnBitmap(rawBitmap)
                val currentFrameIdx = frameCount++
                val vidSec = String.format(Locale.US, "%.1f", frameCount / TARGET_FPS.toFloat())
                tvStatus.text = "SNIMA: $frameCount sl. (${vidSec}s MP4)"

                encoderExecutor.execute {
                    encodeBitmapFrame(frameBitmap, currentFrameIdx)
                    frameBitmap.recycle()
                }
            }
            handler.postDelayed(this, 1000L / TARGET_FPS)
        }
    }

    private fun drawTelemetryOnBitmap(source: Bitmap): Bitmap {
        val scaled = Bitmap.createScaledBitmap(source, VIDEO_WIDTH, VIDEO_HEIGHT, true)
        val result = scaled.copy(Bitmap.Config.ARGB_8888, true)
        if (scaled != result) scaled.recycle()

        val canvas = Canvas(result)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        val userText = etCustomText.text.toString().trim()
        if (userText.isNotEmpty()) {
            paint.textSize = 32f
            paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            val textWidth = paint.measureText(userText)
            paint.color = Color.argb(180, 0, 0, 0)
            canvas.drawRect(20f, 20f, 44f + textWidth, 74f, paint)
            paint.color = Color.WHITE
            canvas.drawText(userText, 32f, 58f, paint)
        }

        val barTop = VIDEO_HEIGHT - 75f
        paint.color = Color.argb(195, 0, 0, 0)
        canvas.drawRect(0f, barTop, VIDEO_WIDTH.toFloat(), VIDEO_HEIGHT.toFloat(), paint)

        paint.textSize = 28f
        paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        val yText = VIDEO_HEIGHT - 28f

        val dateStr = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date())
        paint.color = Color.WHITE
        paint.textAlign = Paint.Align.LEFT
        canvas.drawText(dateStr, 24f, yText, paint)

        val coordsStr = if (hasGps) String.format(Locale.US, "GPS: %.5f, %.5f", currentLat, currentLon) else "Čekam GPS..."
        paint.color = Color.parseColor("#FFD54F")
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(coordsStr, VIDEO_WIDTH / 2f, yText, paint)

        paint.color = Color.parseColor("#4CAF50")
        paint.textAlign = Paint.Align.RIGHT
        canvas.drawText("$currentSpeedKmh km/h", VIDEO_WIDTH - 24f, yText, paint)

        return result
    }

    private fun encodeBitmapFrame(bitmap: Bitmap, frameIndex: Int) {
        val codec = mediaCodec ?: return
        val yuvData = bitmapToNV12(bitmap, VIDEO_WIDTH, VIDEO_HEIGHT)
        val presentationTimeUs = (frameIndex * 1_000_000L) / TARGET_FPS

        val inputBufferIndex = codec.dequeueInputBuffer(10_000)
        if (inputBufferIndex >= 0) {
            val inputBuffer = codec.getInputBuffer(inputBufferIndex)
            inputBuffer?.clear()
            inputBuffer?.put(yuvData)
            codec.queueInputBuffer(inputBufferIndex, 0, yuvData.size, presentationTimeUs, 0)
        }

        drainEncoder(false)
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val codec = mediaCodec ?: return
        val muxer = mediaMuxer ?: return

        if (endOfStream) {
            val inputIndex = codec.dequeueInputBuffer(10_000)
            if (inputIndex >= 0) {
                codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        }

        val bufferInfo = MediaCodec.BufferInfo()
        while (true) {
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
            if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break
            } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxerStarted) {
                    trackIndex = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                }
            } else if (outputIndex >= 0) {
                val encodedData = codec.getOutputBuffer(outputIndex) ?: continue
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    bufferInfo.size = 0
                }
                if (bufferInfo.size > 0 && muxerStarted) {
                    encodedData.position(bufferInfo.offset)
                    encodedData.limit(bufferInfo.offset + bufferInfo.size)
                    muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                }
                codec.releaseOutputBuffer(outputIndex, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        }
    }

    private fun stopTimeLapseRecording() {
        isRecording = false
        handler.removeCallbacks(captureRunnable)

        btnRecord.isEnabled = false
        tvStatus.text = "ČUVANJE MP4 U GALERIJU..."

        encoderExecutor.execute {
            try {
                drainEncoder(true)
                mediaCodec?.stop()
                mediaCodec?.release()
                mediaCodec = null

                if (muxerStarted) {
                    mediaMuxer?.stop()
                }
                mediaMuxer?.release()
                mediaMuxer = null

                tempMp4File?.let { file ->
                    if (file.exists() && file.length() > 0) {
                        saveVideoToGallery(file)
                        file.delete()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            runOnUiThread {
                btnRecord.isEnabled = true
                etCustomText.visibility = View.VISIBLE
                btnRecord.text = "SNIMAJ"
                btnRecord.setBackgroundColor(Color.parseColor("#E53935"))
                tvStatus.setTextColor(Color.parseColor("#4CAF50"))
                tvStatus.text = "SAČUVANO U GALERIJU (MP4)"
                Toast.makeText(this, "MP4 video je automatski sačuvan u Galeriju!", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun saveVideoToGallery(sourceFile: File) {
        val rawTitle = etCustomText.text.toString().trim().replace("[^a-zA-Z0-9_-]".toRegex(), "_")
        val prefix = if (rawTitle.isNotEmpty()) rawTitle else "DashCam"
        val timeStamp = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.getDefault()).format(Date())
        val finalName = "${prefix}_${timeStamp}.mp4"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, finalName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/TimeLapseDashCam")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return

        resolver.openOutputStream(uri)?.use { out ->
            sourceFile.inputStream().use { input ->
                input.copyTo(out)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
    }

    private fun bitmapToNV12(bitmap: Bitmap, width: Int, height: Int): ByteArray {
        val argb = IntArray(width * height)
        bitmap.getPixels(argb, 0, width, 0, 0, width, height)
        val yuv = ByteArray(width * height * 3 / 2)
        var yIndex = 0
        var uvIndex = width * height

        for (j in 0 until height) {
            for (i in 0 until width) {
                val c = argb[j * width + i]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff

                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yuv[yIndex++] = y.coerceIn(0, 255).toByte()

                if (j % 2 == 0 && i % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    yuv[uvIndex++] = u.coerceIn(0, 255).toByte()
                    yuv[uvIndex++] = v.coerceIn(0, 255).toByte()
                }
            }
        }
        return yuv
    }
}
