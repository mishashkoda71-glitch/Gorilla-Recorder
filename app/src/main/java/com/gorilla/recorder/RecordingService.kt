package com.gorilla.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Size
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecordingService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())

    private var pendingStartRunnable: Runnable? = null
    private var pendingProjectionData: Intent? = null
    private var pendingResultCode = 0

    private var recorder: MediaRecorder? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var outputFile: File? = null
    private var outputUri: android.net.Uri? = null
    private var outputDescriptor: android.os.ParcelFileDescriptor? = null
    private var recorderPrepared = false
    private var captureStarted = false
    private var projectionStopped = false

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var cameraSession: CameraCaptureSession? = null
    private var cameraTexture: TextureView? = null
    private var cameraSurface: Surface? = null
    private var cameraOverlay: View? = null
    private var overlayAdded = false
    private var cameraCharacteristics: CameraCharacteristics? = null
    private var cameraPreviewSize: Size? = null
    private var cameraDisplayManager: DisplayManager? = null
    private var cameraDisplayListener: DisplayManager.DisplayListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                createNotificationChannel()
                startRecordingForeground()

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = getProjectionData(intent)
                if (data == null) {
                    failStart()
                    return START_NOT_STICKY
                }

                val delayMs = intent.getLongExtra(EXTRA_START_DELAY_MS, 0L).coerceIn(0L, 5_000L)
                if (delayMs > 0L) {
                    pendingResultCode = resultCode
                    pendingProjectionData = data
                    pendingStartRunnable?.let(mainHandler::removeCallbacks)
                    pendingStartRunnable = Runnable {
                        val savedData = pendingProjectionData
                        val savedResultCode = pendingResultCode
                        pendingProjectionData = null
                        pendingStartRunnable = null
                        if (savedData != null) startCaptureSafely(savedResultCode, savedData)
                    }.also { mainHandler.postDelayed(it, delayMs) }
                } else {
                    startCaptureSafely(resultCode, data)
                }
            }

            ACTION_STOP -> {
                cancelPendingStart()
                stopCapture()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecordingForeground() {
        val notification = buildNotification()
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                val types =
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                startForeground(NOTIFICATION_ID, notification, types)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            }
            else -> startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun getProjectionData(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
    }

    private fun startCaptureSafely(resultCode: Int, data: Intent) {
        try {
            startCapture(resultCode, data)
        } catch (_: Exception) {
            sendStatusBroadcast(ACTION_RECORDING_ERROR)
            stopCapture()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun failStart() {
        sendStatusBroadcast(ACTION_RECORDING_ERROR)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cancelPendingStart() {
        pendingStartRunnable?.let(mainHandler::removeCallbacks)
        pendingStartRunnable = null
        pendingProjectionData = null
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        val projectionManager =
            getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = projectionManager.getMediaProjection(resultCode, data)
            ?: error("Не удалось получить разрешение на захват экрана")

        projectionStopped = false
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                projectionStopped = true
                stopCapture()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, mainHandler)

        // MainActivity is held in landscape before this service starts; Standoff 2 is
        // opened during the short delay, so these metrics are already landscape.
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)

        runCatching { showFaceCamOverlay() }
            .onFailure { sendStatusBroadcast(ACTION_FACECAM_ERROR) }

        val scale = minOf(
            1f,
            1920f / maxOf(metrics.widthPixels, metrics.heightPixels).toFloat()
        )
        val width = ((metrics.widthPixels * scale).toInt() / 16) * 16
        val height = ((metrics.heightPixels * scale).toInt() / 16) * 16
        require(width >= 16 && height >= 16) { "Недопустимый размер экрана для кодирования" }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "Gorilla_$timestamp.mp4"

        outputDescriptor = if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/GorillaRecorder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            outputUri = contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                values
            ) ?: error("Не удалось создать файл MP4")
            contentResolver.openFileDescriptor(outputUri!!, "w")
                ?: error("Не удалось открыть файл MP4")
        } else {
            val directory = File(getExternalFilesDir(null), "Movies")
            if (!directory.exists() && !directory.mkdirs()) {
                error("Не удалось создать папку для видео")
            }
            outputFile = File(directory, fileName)
            null
        }

        val mediaRecorder = if (Build.VERSION.SDK_INT >= 31) {
            MediaRecorder(this)
        } else {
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
        mediaRecorder.setVideoSize(width, height)
        mediaRecorder.setVideoFrameRate(30)
        mediaRecorder.setVideoEncodingBitRate(8_000_000)
        mediaRecorder.setAudioEncodingBitRate(128_000)
        mediaRecorder.setAudioSamplingRate(44_100)
        mediaRecorder.prepare()
        recorderPrepared = true

        virtualDisplay = projection!!.createVirtualDisplay(
            "GorillaRecorderDisplay",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            mediaRecorder.surface,
            null,
            mainHandler
        ) ?: error("Не удалось создать виртуальный экран")

        mediaRecorder.start()
        captureStarted = true
        sendStatusBroadcast(ACTION_RECORDING_STARTED)
    }

    private fun stopCapture() {
        val hadStarted = captureStarted
        var outputIsValid = false

        try {
            virtualDisplay?.release()
            virtualDisplay = null
            if (recorderPrepared) {
                recorder?.stop()
                outputIsValid = hadStarted
            }
        } catch (_: RuntimeException) {
            outputFile?.delete()
            outputUri?.let { runCatching { contentResolver.delete(it, null, null) } }
        } finally {
            recorderPrepared = false
            runCatching { recorder?.reset() }
            runCatching { recorder?.release() }
            recorder = null

            runCatching { outputDescriptor?.close() }
            outputDescriptor = null

            outputUri?.let { uri ->
                if (outputIsValid) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    runCatching { contentResolver.update(uri, values, null, null) }
                } else {
                    runCatching { contentResolver.delete(uri, null, null) }
                }
            }

            outputUri = null
            outputFile = null
            captureStarted = false
            closeFaceCamOverlay()

            val activeProjection = projection
            projection = null
            if (!projectionStopped) {
                projectionStopped = true
                runCatching { activeProjection?.stop() }
            }
        }

        if (hadStarted) sendStatusBroadcast(ACTION_RECORDING_STOPPED)
    }

    private fun showFaceCamOverlay() {
        val texture = TextureView(this)
        cameraTexture = texture
        val density = resources.displayMetrics.density
        val sizePx = (148f * density).toInt()

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (48f * density).toInt()
            alpha = 0.8f
        }

        cameraOverlay = texture
        (getSystemService(WINDOW_SERVICE) as WindowManager).addView(texture, params)
        overlayAdded = true

        cameraThread = HandlerThread("GorillaFaceCam").also { it.start() }
        cameraHandler = Handler(cameraThread!!.looper)
        registerDisplayRotationListener()

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                surface: SurfaceTexture,
                width: Int,
                height: Int
            ) {
                openFrontCamera(surface, width, height)
            }

            override fun onSurfaceTextureSizeChanged(
                surface: SurfaceTexture,
                width: Int,
                height: Int
            ) {
                updateCameraPreviewTransform()
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
    }

    private fun registerDisplayRotationListener() {
        val manager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    updateCameraPreviewTransform()
                }
            }
        }
        cameraDisplayManager = manager
        cameraDisplayListener = listener
        manager.registerDisplayListener(listener, cameraHandler)
    }

    private fun openFrontCamera(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        try {
            val manager = getSystemService(CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
            } ?: error("Фронтальная камера не найдена")

            val characteristics = manager.getCameraCharacteristics(cameraId)
            val streamMap = characteristics.get(
                CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
            ) ?: error("Камера не сообщила поддерживаемые размеры")

            val sizes = streamMap.getOutputSizes(SurfaceTexture::class.java).orEmpty()
            val previewSize = sizes
                .filter { it.width <= 1280 && it.height <= 720 }
                .maxByOrNull { it.width * it.height }
                ?: sizes.maxByOrNull { it.width * it.height }
                ?: error("Нет подходящего размера предпросмотра")

            cameraCharacteristics = characteristics
            cameraPreviewSize = previewSize
            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)

            val surface = Surface(surfaceTexture)
            cameraSurface = surface

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    }

                    camera.createCaptureSession(
                        listOf(surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                cameraSession = session
                                runCatching {
                                    session.setRepeatingRequest(request.build(), null, cameraHandler)
                                }
                                updateCameraPreviewTransform()
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                session.close()
                                sendStatusBroadcast(ACTION_FACECAM_ERROR)
                            }
                        },
                        cameraHandler
                    )
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                    sendStatusBroadcast(ACTION_FACECAM_ERROR)
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    sendStatusBroadcast(ACTION_FACECAM_ERROR)
                }
            }, cameraHandler)
        } catch (_: Exception) {
            sendStatusBroadcast(ACTION_FACECAM_ERROR)
            closeFaceCamOverlay()
        }
    }

    private fun updateCameraPreviewTransform() {
        val texture = cameraTexture ?: return
        val characteristics = cameraCharacteristics ?: return
        val previewSize = cameraPreviewSize ?: return

        texture.post {
            val viewWidth = texture.width.toFloat()
            val viewHeight = texture.height.toFloat()
            if (viewWidth <= 0f || viewHeight <= 0f) return@post

            val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            val displayRotationDegrees =
                windowManager.defaultDisplay.rotation * 90

            val sensorOrientation =
                characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val facingSign =
                if (characteristics.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
                ) 1 else -1

            val relativeRotation = (
                sensorOrientation - displayRotationDegrees * facingSign + 360
            ) % 360
            val isRotationRequired = relativeRotation % 180 != 0

            val previewWidth = previewSize.width.toFloat()
            val previewHeight = previewSize.height.toFloat()

            val scaleX: Float
            val scaleY: Float
            if (sensorOrientation == 0) {
                scaleX = if (!isRotationRequired) {
                    viewWidth / previewHeight
                } else {
                    viewWidth / previewWidth
                }
                scaleY = if (!isRotationRequired) {
                    viewHeight / previewWidth
                } else {
                    viewHeight / previewHeight
                }
            } else {
                scaleX = if (isRotationRequired) {
                    viewWidth / previewHeight
                } else {
                    viewWidth / previewWidth
                }
                scaleY = if (isRotationRequired) {
                    viewHeight / previewWidth
                } else {
                    viewHeight / previewHeight
                }
            }

            val finalScale = maxOf(scaleX, scaleY)
            val halfWidth = viewWidth / 2f
            val halfHeight = viewHeight / 2f
            val matrix = Matrix()

            if (isRotationRequired) {
                matrix.setScale(
                    (1f / scaleX) * finalScale,
                    (1f / scaleY) * finalScale,
                    halfWidth,
                    halfHeight
                )
            } else {
                matrix.setScale(
                    (viewHeight / viewWidth) / scaleY * finalScale,
                    (viewWidth / viewHeight) / scaleX * finalScale,
                    halfWidth,
                    halfHeight
                )
            }

            matrix.postRotate(
                -displayRotationDegrees.toFloat(),
                halfWidth,
                halfHeight
            )
            texture.setTransform(matrix)
            texture.scaleX = -1f
        }
    }

    private fun closeFaceCamOverlay() {
        cameraDisplayListener?.let { listener ->
            runCatching { cameraDisplayManager?.unregisterDisplayListener(listener) }
        }
        cameraDisplayListener = null
        cameraDisplayManager = null

        runCatching { cameraSession?.stopRepeating() }
        runCatching { cameraSession?.close() }
        cameraSession = null

        runCatching { cameraDevice?.close() }
        cameraDevice = null

        runCatching { cameraSurface?.release() }
        cameraSurface = null
        cameraTexture = null
        cameraCharacteristics = null
        cameraPreviewSize = null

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

    private fun sendStatusBroadcast(action: String) {
        sendBroadcast(Intent(action).setPackage(packageName))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Screen recording",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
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
            Intent(this, RecordingService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return builder
            .setContentTitle("Gorilla Recorder")
            .setContentText("Идёт запись экрана и микрофона")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(
                        this,
                        android.R.drawable.ic_media_pause
                    ),
                    "Остановить",
                    stopIntent
                ).build()
            )
            .build()
    }

    override fun onDestroy() {
        cancelPendingStart()
        stopCapture()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.gorilla.recorder.START"
        const val ACTION_STOP = "com.gorilla.recorder.STOP"
        const val ACTION_RECORDING_STARTED = "com.gorilla.recorder.RECORDING_STARTED"
        const val ACTION_RECORDING_STOPPED = "com.gorilla.recorder.RECORDING_STOPPED"
        const val ACTION_RECORDING_ERROR = "com.gorilla.recorder.RECORDING_ERROR"
        const val ACTION_FACECAM_ERROR = "com.gorilla.recorder.FACECAM_ERROR"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        const val EXTRA_START_DELAY_MS = "capture_start_delay_ms"

        private const val CHANNEL_ID = "gorilla_recording"
        private const val NOTIFICATION_ID = 41
    }
}
