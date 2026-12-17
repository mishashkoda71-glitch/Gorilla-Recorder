package com.gorilla.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.os.Handler
import android.os.HandlerThread
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.graphics.drawable.Icon
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecordingService : Service() {
    private var recorder: MediaRecorder? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var outputFile: File? = null
    private var outputUri: android.net.Uri? = null
    private var outputDescriptor: android.os.ParcelFileDescriptor? = null
    private var isPrepared = false
    private var projectionStopped = false
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var cameraSession: CameraCaptureSession? = null
    private var cameraTexture: TextureView? = null
    private var cameraSurface: android.view.Surface? = null
    private var captureStarted = false
    private var cameraOverlay: View? = null
    private var overlayAdded = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                createNotificationChannel()
                startForeground(NOTIFICATION_ID, buildNotification())
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = getProjectionData(intent) ?: run {
                    stopSelf()
                    return START_NOT_STICKY
                }
                try {
                    startCapture(resultCode, data)
                } catch (_: Exception) {
                    stopCapture()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            ACTION_STOP -> {
                stopCapture()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun getProjectionData(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = manager.getMediaProjection(resultCode, data)
        projectionStopped = false
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                projectionStopped = true
                stopCapture()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, null)

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)

        showFaceCamOverlay()
        val scale = minOf(1f, 1920f / maxOf(metrics.widthPixels, metrics.heightPixels).toFloat())
        val width = ((metrics.widthPixels * scale).toInt() / 16) * 16
        val height = ((metrics.heightPixels * scale).toInt() / 16) * 16
        val density = metrics.densityDpi

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "Gorilla_$timestamp.mp4"
        outputDescriptor = if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/GorillaRecorder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            outputUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Не удалось создать файл видео")
            contentResolver.openFileDescriptor(outputUri!!, "w")
                ?: error("Не удалось открыть файл видео")
        } else {
            val directory = File(getExternalFilesDir(null), "Movies")
            if (!directory.exists()) directory.mkdirs()
            outputFile = File(directory, fileName)
            null
        }

        val mediaRecorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        recorder = mediaRecorder
        mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
        mediaRecorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        if (outputDescriptor != null) {
            mediaRecorder.setOutputFile(outputDescriptor!!.fileDescriptor)
        } else {
            mediaRecorder.setOutputFile(outputFile!!.absolutePath)
        }
        mediaRecorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        mediaRecorder.setVideoSize(width.coerceAtLeast(2), height.coerceAtLeast(2))
        mediaRecorder.setVideoFrameRate(30)
        mediaRecorder.setVideoEncodingBitRate(8_000_000)
        mediaRecorder.setAudioEncodingBitRate(128_000)
        mediaRecorder.setAudioSamplingRate(44_100)
        mediaRecorder.prepare()
        isPrepared = true

        virtualDisplay = projection!!.createVirtualDisplay(
            "GorillaRecorderDisplay",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            mediaRecorder.surface,
            null,
            null
        )
        mediaRecorder.start()
        captureStarted = true
    }

    private fun stopCapture() {
        try {
            virtualDisplay?.release()
            virtualDisplay = null
            if (isPrepared) recorder?.stop()
        } catch (_: RuntimeException) {
            outputFile?.delete()
            outputUri?.let { contentResolver.delete(it, null, null) }
        } finally {
            isPrepared = false
            recorder?.reset()
            recorder?.release()
            recorder = null
            runCatching { outputDescriptor?.close() }
            outputDescriptor = null
            if (outputUri != null) {
                if (captureStarted) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    runCatching { contentResolver.update(outputUri!!, values, null, null) }
                } else {
                    runCatching { contentResolver.delete(outputUri!!, null, null) }
                }
            }
            captureStarted = false
            outputUri = null
            outputFile = null
            closeFaceCamOverlay()
            val activeProjection = projection
            projection = null
            if (!projectionStopped) {
                projectionStopped = true
                runCatching { activeProjection?.stop() }
            }
        }
    }


    private fun showFaceCamOverlay() {
        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val texture = TextureView(this)
        cameraTexture = texture
        val size = (148 * resources.displayMetrics.density).toInt()
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (48 * resources.displayMetrics.density).toInt()
        }
        cameraOverlay = texture
        windowManager.addView(texture, params)
        overlayAdded = true

        cameraThread = HandlerThread("GorillaFaceCam").also { it.start() }
        cameraHandler = Handler(cameraThread!!.looper)
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                openFrontCamera(surface, width, height)
            }
            override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                val cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
                val id = cameraManager.cameraIdList.firstOrNull { cameraId ->
                    cameraManager.getCameraCharacteristics(cameraId)
                        .get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                        android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
                } ?: return
                val map = cameraManager.getCameraCharacteristics(id).get(
                    android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
                )
                val size = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                    ?.firstOrNull { it.width <= 1280 && it.height <= 720 }
                    ?: return
                applyCenterCropTransform(texture, width, height, size.width, size.height)
            }
            override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) = Unit
        }
    }

    private fun openFrontCamera(surfaceTexture: android.graphics.SurfaceTexture, width: Int, height: Int) {
        try {
            val cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
            } ?: return
            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val configurationMap = characteristics.get(
                android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
            )
            val previewSize = configurationMap
                ?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                ?.firstOrNull { it.width <= 1280 && it.height <= 720 }
                ?: configurationMap?.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.firstOrNull()
                ?: return
            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            cameraTexture?.let {
                it.scaleX = -1f
                applyCenterCropTransform(it, width, height, previewSize.width, previewSize.height)
            }
            val surface = android.view.Surface(surfaceTexture)
            cameraSurface = surface
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    }
                    camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            cameraSession = session
                            runCatching { session.setRepeatingRequest(request.build(), null, cameraHandler) }
                        }
                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            session.close()
                        }
                    }, cameraHandler)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, cameraHandler)
        } catch (_: Exception) {
            closeFaceCamOverlay()
        }
    }

    // Center-crop the camera preview into the square FaceCam without distorting faces.
    private fun applyCenterCropTransform(
        view: TextureView,
        viewWidth: Int,
        viewHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int
    ) {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return
        val scale = maxOf(
            viewWidth.toFloat() / bufferWidth.toFloat(),
            viewHeight.toFloat() / bufferHeight.toFloat()
        )
        val transform = Matrix().apply {
            setScale(scale, scale, viewWidth / 2f, viewHeight / 2f)
        }
        view.setTransform(transform)
    }

    private fun closeFaceCamOverlay() {
        runCatching { cameraSession?.stopRepeating() }
        runCatching { cameraSession?.close() }
        cameraSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        cameraTexture = null
        runCatching { cameraSurface?.release() }
        cameraSurface = null
        if (overlayAdded) {
            runCatching {
                cameraOverlay?.let {
                    (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it)
                }
            }
        }
        overlayAdded = false
        cameraOverlay = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Screen recording", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RecordingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return builder
            .setContentTitle("Gorilla Recorder")
            .setContentText("Идёт запись экрана и микрофона")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                    "Остановить",
                    stopIntent
                ).build()
            )
            .build()
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.gorilla.recorder.START"
        const val ACTION_STOP = "com.gorilla.recorder.STOP"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        private const val CHANNEL_ID = "gorilla_recording"
        private const val NOTIFICATION_ID = 41
    }
}
