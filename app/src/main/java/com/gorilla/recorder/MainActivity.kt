package com.gorilla.recorder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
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
    private val projectionManager by lazy {
        getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Purple)) {
                RecorderScreen(
                    onStart = { launchCapturePermission() },
                    onStop = { stopRecording() }
                )
            }
        }
    }

    private fun launchCapturePermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            capturePermission.launch(projectionManager.createScreenCaptureIntent())
        }
    }

    private val requestAudioPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                capturePermission.launch(projectionManager.createScreenCaptureIntent())
            }
        }

    private val capturePermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                val serviceIntent = Intent(this, RecordingService::class.java).apply {
                    action = RecordingService.ACTION_START
                    putExtra(RecordingService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(RecordingService.EXTRA_RESULT_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, serviceIntent)
            }
        }

    private fun stopRecording() {
        startService(Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_STOP
        })
    }
}

@Composable
private fun RecorderScreen(onStart: () -> Unit, onStop: () -> Unit) {
    var isRecording by remember { mutableStateOf(false) }
    var faceCamEnabled by remember { mutableStateOf(true) }

    Surface(Modifier.fillMaxSize(), color = Background) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 22.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("GORILLA RECORDER", color = Color.White, fontSize = 23.sp,
                fontWeight = FontWeight.Black, letterSpacing = 1.5.sp)
            Text("SCREEN RECORDER", color = Purple, fontSize = 11.sp, letterSpacing = 2.sp)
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
                    SettingRow("Качество", "1080p · до 60 FPS")
                    SettingRow("Звук", "Только микрофон")
                    SettingRow("Формат", "MP4")
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("FaceCam", color = Color.White)
                            Text("Подключение камеры — следующий этап",
                                color = Color.Gray, fontSize = 10.sp)
                        }
                        Switch(checked = faceCamEnabled, onCheckedChange = { faceCamEnabled = it })
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = {
                    if (isRecording) onStop() else onStart()
                    isRecording = !isRecording
                },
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
            Text("Перед записью Android запросит разрешение на захват экрана",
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
