package com.katplus.app.ui.lock

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.White

/**
 * Full-screen overlay rendered on top of the NavHost when lockApp=true.
 * Intercepts all touches and back-press — no local bypass.
 * [onCheckNow] triggers an immediate poll cycle.
 */
@Composable
fun LockOverlay(
    message: String?,
    onCheckNow: () -> Unit
) {
    BackHandler(enabled = true) { /* swallow back press while locked */ }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.92f))
            .pointerInput(Unit) { detectTapGestures { /* swallow all taps */ } },
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(32.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = null,
                tint = Pink,
                modifier = Modifier.size(64.dp)
            )
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                text = "Приложение заблокировано",
                color = White,
                fontWeight = FontWeight.Bold,
                fontSize = 20.sp,
                textAlign = TextAlign.Center
            )
            if (!message.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = message,
                    color = White.copy(alpha = 0.7f),
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center
                )
            }
            Spacer(modifier = Modifier.height(32.dp))
            Button(
                onClick = onCheckNow,
                colors = ButtonDefaults.buttonColors(containerColor = Pink)
            ) {
                Text("Проверить сейчас", color = White)
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Проверка каждые 60 секунд",
                color = Blush.copy(alpha = 0.6f),
                fontSize = 11.sp
            )
        }
    }
}
