package com.katplus.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Layer
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.White

/**
 * Dialog for composing and sending a manual text report.
 * [onSend] is called with (text, attachLog) when the user confirms.
 */
@Composable
fun ReportComposeDialog(
    isSending: Boolean,
    onSend: (text: String, attachLog: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var reportText by remember { mutableStateOf("") }
    var attachLog by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = { if (!isSending) onDismiss() },
        containerColor = Layer,
        title = {
            Text("Отправить отчёт", color = White, fontWeight = FontWeight.Bold)
        },
        text = {
            Column {
                OutlinedTextField(
                    value = reportText,
                    onValueChange = { reportText = it },
                    label = { Text("Опиши проблему", color = Gray) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                    maxLines = 8,
                    enabled = !isSending,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = White,
                        unfocusedTextColor = White,
                        focusedBorderColor = Blush,
                        unfocusedBorderColor = Gray
                    ),
                    shape = RoundedCornerShape(8.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = attachLog,
                        onCheckedChange = { attachLog = it },
                        enabled = !isSending,
                        colors = CheckboxDefaults.colors(
                            checkedColor = Pink,
                            uncheckedColor = Gray
                        )
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Прикрепить лог", color = White, style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (reportText.isNotBlank()) onSend(reportText, attachLog)
                },
                enabled = !isSending && reportText.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = Pink)
            ) {
                if (isSending) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = White,
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text("Отправить", color = White)
            }
        },
        dismissButton = {
            TextButton(onClick = { if (!isSending) onDismiss() }) {
                Text("Отмена", color = Gray)
            }
        }
    )
}
