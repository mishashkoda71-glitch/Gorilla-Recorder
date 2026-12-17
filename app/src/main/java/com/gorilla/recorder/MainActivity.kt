package com.gorilla.recorder

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

private val Purple = Color(0xFF8B5CF6)
private val Background = Color(0xFF0B0B10)
private val Panel = Color(0xFF171720)

class MainActivity : ComponentActivity() {
    companion object {
        private const val STANDOFF_2_PACKAGE = "com.axlebolt.standoff2"
        private const val GAME_LAUNCH_DELAY_MS = 350L
        private const val CAPTURE_START_DELAY_MS = 1_800L
    }

    private val projectionManager by lazy {
        getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }
    private val recordingState = mutableStateOf(false)
    private var waitingForOverlayPermission = false
    private var receiverRegistered = false

    private val recordingEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                RecordingService.ACTION_RECORDING_STARTED -> recordingState.value = true
                RecordingService.ACTION_RECORDING_STOPPED -> recordingState.value = false
                RecordingService.ACTION_RECORDING_ERROR -> {
                    recordingState.value = false
                    Toast.makeText(this@MainActivity, "Не удалось начать запись экрана.", Toast.LENGTH_LONG).show()
                }
                RecordingService.ACTION_FACECAM_ERROR -> {
                    Toast.makeText(
                        this@MainActivity,
                        "FaceCam не запустилась. Запись экрана продолжится без неё.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private val audioPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) continuePermissionFlow()
            else Toast.makeText(this, "Нужен доступ к микрофону для записи голоса.", Toast.LENGTH_LONG).show()
        }

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) continuePermissionFlow()
            else Toast.makeText(this, "Нужен доступ к камере для FaceCam.", Toast.LENGTH_LONG).show()
        }

    private val capturePermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK || result.data == null) {
                recordingState.value = false
                return@registerForActivityResult
            }

            val gameIntent = packageManager.getLaunchIntentForPackage(STANDOFF_2_PACKAGE)
            val serviceIntent = Intent(this, RecordingService::class.java).apply {
                action = RecordingService.ACTION_START
                putExtra(RecordingService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(RecordingService.EXTRA_RESULT_DATA, result.data)
                putExtra(
                    RecordingService.EXTRA_START_DELAY_MS,
                    if (gameIntent != null) CAPTURE_START_DELAY_MS else 0L
                )
            }

            try {
                ContextCompat.startForegroundService(this, serviceIntent)
                if (gameIntent != null) {
                    window.decorView.postDelayed({
                        if (!isFinishing && !isDestroyed) {
                            runCatching { startActivity(gameIntent) }.onFailure {
                                Toast.makeText(this, "Не удалось открыть Standoff 2. Запись продолжится.", Toast.LENGTH_LONG).show()
                            }
                        }
                    }, GAME_LAUNCH_DELAY_MS)
                } else {
                    Toast.makeText(
                        this,
                        "Standoff 2 не найден. Запись будет запущена без автоперехода в игру.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (_: Exception) {
                recordingState.value = false
                Toast.makeText(this, "Не удалось запустить службу записи.", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val filter = IntentFilter().apply {
            addAction(RecordingService.ACTION_RECORDING_STARTED)
            addAction(RecordingService.ACTION_RECORDING_STOPPED)
            addAction(RecordingService.ACTION_RECORDING_ERROR)
            addAction(RecordingService.ACTION_FACECAM_ERROR)
        }
        ContextCompat.registerReceiver(
            this,
            recordingEventsReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Purple)) {
                RecorderScreen(
                    isRecording = recordingState.value,
                    onStart = { beginRecording() },
                    onStop = { stopRecording() }
                )
            }
        }
    }

    private fun beginRecording() {
        // Keep the display in landscape so the encoder starts with Standoff 2's orientation.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            audioPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        continuePermissionFlow()
    }

    private fun continuePermissionFlow() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = true
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        capturePermission.launch(projectionManager.createScreenCaptureIntent())
    }

    override fun onResume() {
        super.onResume()
        if (waitingForOverlayPermission) {
            waitingForOverlayPermission = false
            if (Settings.canDrawOverlays(this)) {
                capturePermission.launch(projectionManager.createScreenCaptureIntent())
            } else {
                Toast.makeText(this, "Разреши отображение FaceCam поверх других приложений.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun stopRecording() {
        startService(Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_STOP
        })
        recordingState.value = false
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            unregisterReceiver(recordingEventsReceiver)
            receiverRegistered = false
        }
        super.onDestroy()
    }
}

@Composable
private fun RecorderScreen(isRecording: Boolean, onStart: () -> Unit, onStop: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = Background) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 22.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("GORILLA RECORDER", color = Color.White, fontSize = 23.sp,
                fontWeight = FontWeight.Black, letterSpacing = 1.5.sp)
            Text("SCREEN + FACECAM", color = Purple, fontSize = 11.sp, letterSpacing = 2.sp)
            Spacer(Modifier.height(28.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Panel),
                shape = RoundedCornerShape(24.dp)
            ) {
                Column(Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier.size(116.dp).background(
                            Brush.linearGradient(listOf(Color(0xFF30204F), Color(0xFF171720))),
                            RoundedCornerShape(18.dp)
                        ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("FACE\nCAM", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("Квадратная камера · сверху по центру",
                        color = Color.LightGray, fontSize = 12.sp)
                    Spacer(Modifier.height(22.dp))
                    Box(
                        Modifier.fillMaxWidth().height(150.dp)
                            .background(Color(0xFF242430), RoundedCornerShape(16.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(if (isRecording) "ИДЁТ ЗАПИСЬ" else "ГОТОВ К ЗАПИСИ",
                                color = if (isRecording) Color(0xFFFF6262) else Color.White,
                                fontWeight = FontWeight.Bold)
                            Text("Экран телефона · MP4", color = Color.Gray, fontSize = 11.sp)
                        }
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Panel),
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(Modifier.padding(18.dp)) {
                    SettingRow("Качество", "Высокое · 30 FPS")
                    SettingRow("Звук", "Только микрофон")
                    SettingRow("Формат", "MP4 · в галерею")
                    SettingRow("FaceCam", "Квадрат · сверху по центру")
                }
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = { if (isRecording) onStop() else onStart() },
                modifier = Modifier.fillMaxWidth().height(56.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isRecording) Color(0xFFB91C1C) else Purple
                ),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(if (isRecording) "ОСТАНОВИТЬ ЗАПИСЬ" else "НАЧАТЬ ЗАПИСЬ",
                    fontWeight = FontWeight.Bold, color = Color.White)
            }
            Spacer(Modifier.height(8.dp))
            Text("После разрешения откроется Standoff 2. Выбери «Весь экран» в окне захвата.",
                color = Color.Gray, fontSize = 10.sp)
        }
    }
}

@Composable
private fun SettingRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = Color.LightGray, fontSize = 14.sp)
        Text(value, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}
