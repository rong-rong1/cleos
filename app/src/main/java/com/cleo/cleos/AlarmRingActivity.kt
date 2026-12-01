package com.cleo.cleos

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.weight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cleo.cleos.ai.OwnAlarms
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Cleos 自己的闹钟到点的响铃页：锁屏上也能显示，亮屏、保持常亮，贪睡或关掉。
 * 不依赖 App 的容器和设置，越简单越可靠。
 */
class AlarmRingActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(); super.onCreate(savedInstanceState)
        setShowWhenLocked(true); setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val id = intent.getStringExtra("id")
        if (id.isNullOrBlank()) { finish(); return }
        val alarm = OwnAlarms.find(this, id)
        if (alarm == null) { finish(); return }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize().background(Color(0xFF101418)), color = Color.Transparent) {
                    Column(
                        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(if (alarm.timer) "计时器到了" else "闹钟", color = Color(0xFF9FB3C8), fontSize = 18.sp)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")),
                            color = Color.White, fontSize = 64.sp, fontWeight = FontWeight.Bold,
                        )
                        if (alarm.label.isNotBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(alarm.label, color = Color.White, fontSize = 22.sp)
                        }
                        Spacer(Modifier.height(48.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            OutlinedButton(
                                onClick = { OwnAlarms.snooze(this@AlarmRingActivity, id); finish() },
                                modifier = Modifier.weight(1f).height(52.dp),
                                shape = RoundedCornerShape(26.dp),
                            ) { Text("贪睡 10 分钟", color = Color.White) }
                            Button(
                                onClick = { OwnAlarms.dismiss(this@AlarmRingActivity, id); finish() },
                                modifier = Modifier.weight(1f).height(52.dp),
                                shape = RoundedCornerShape(26.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3D6D8F)),
                            ) { Text("关闭") }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent); recreate()
    }
}
