package com.katplus.app.ui.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.katplus.app.data.session.UserSession
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.TokenVerificationResult
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Layer
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.Surface
import com.katplus.app.ui.theme.Void
import com.katplus.app.ui.theme.White

/**
 * Phone + password is the default login method. The "Расширенно" panel folds
 * out to expose the legacy paths (paste-token, import via root) as backups in
 * case VK throttles the OAuth direct grant from this device.
 */
@Composable
fun LoginScreen(
    userSession: UserSession,
    onLoginSuccess: () -> Unit,
    viewModel: MusicViewModel = sharedMusicViewModel()
) {
    val loginState by viewModel.loginUiState.collectAsStateWithLifecycle()
    val verifyResult by viewModel.tokenVerificationResult.collectAsStateWithLifecycle()

    // Two convergent success paths: OAuth login + legacy verifyToken/import.
    LaunchedEffect(loginState, verifyResult) {
        if (loginState is MusicViewModel.LoginUiState.Success || verifyResult is TokenVerificationResult.Success) {
            viewModel.resetLoginState()
            viewModel.clearTokenVerificationResult()
            onLoginSuccess()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Void)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp, vertical = 32.dp)
                .verticalScrollIfNeeded(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(48.dp))
            Text(
                text = "EMO",
                color = Pink,
                style = MaterialTheme.typography.displayMedium,
            )
            Text(
                text = "вход в VK",
                color = Gray,
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(modifier = Modifier.height(36.dp))

            when (val s = loginState) {
                is MusicViewModel.LoginUiState.NeedSms -> SmsForm(
                    phoneMask = s.phoneMask,
                    onSubmit = viewModel::submitSmsCode,
                    onCancel = viewModel::resetLoginState,
                    submitting = false
                )
                is MusicViewModel.LoginUiState.NeedCaptcha -> CaptchaForm(
                    imgUrl = s.captchaImg,
                    onSubmit = viewModel::submitCaptcha,
                    onCancel = viewModel::resetLoginState,
                    submitting = false,
                    userAgent = viewModel.vkUserAgent
                )
                MusicViewModel.LoginUiState.Submitting -> {
                    CircularProgressIndicator(color = Pink)
                    Spacer(modifier = Modifier.height(12.dp))
                    Text("Подключаемся к VK...", color = Gray, style = MaterialTheme.typography.bodyMedium)
                }
                else -> CredentialsForm(
                    onLogin = viewModel::loginWithPassword,
                    error = (loginState as? MusicViewModel.LoginUiState.Error)?.message
                )
            }

            Spacer(modifier = Modifier.height(28.dp))
            AdvancedSection(viewModel = viewModel, userSession = userSession)
        }
    }
}

@Composable
private fun CredentialsForm(
    onLogin: (String, String) -> Unit,
    error: String?
) {
    var phone by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }

    OutlinedTextField(
        value = phone,
        onValueChange = { phone = it.trim() },
        label = { Text("Телефон или email") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        colors = vkFieldColors()
    )
    Spacer(modifier = Modifier.height(12.dp))
    OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        label = { Text("Пароль") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        visualTransformation = if (showPassword) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            TextButton(onClick = { showPassword = !showPassword }) {
                Text(if (showPassword) "скрыть" else "показать", color = Blush, style = MaterialTheme.typography.bodySmall)
            }
        },
        colors = vkFieldColors()
    )
    if (error != null) {
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = error,
            color = Color(0xFFFF6B6B),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center
        )
    }
    Spacer(modifier = Modifier.height(20.dp))
    Button(
        onClick = { onLogin(phone, password) },
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Pink),
        shape = RoundedCornerShape(12.dp)
    ) {
        Text(text = "ВОЙТИ", style = MaterialTheme.typography.titleMedium, color = White)
    }
    Spacer(modifier = Modifier.height(12.dp))
    Text(
        text = "Логин и пароль улетают только на oauth.vk.com — мы их не сохраняем.",
        color = Gray,
        style = MaterialTheme.typography.bodySmall,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun SmsForm(
    phoneMask: String?,
    onSubmit: (String) -> Unit,
    onCancel: () -> Unit,
    submitting: Boolean
) {
    var code by remember { mutableStateOf("") }
    Text(
        text = "Подтверждение входа",
        color = White,
        style = MaterialTheme.typography.titleMedium
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = if (phoneMask.isNullOrBlank())
            "VK прислал код в SMS или приложение-аутентификатор. Введи его ниже."
        else
            "Код отправлен на $phoneMask. Если не пришёл — проверь push в приложении VK или попробуй позже.",
        color = Gray,
        style = MaterialTheme.typography.bodySmall,
        textAlign = TextAlign.Center
    )
    Spacer(modifier = Modifier.height(16.dp))
    OutlinedTextField(
        value = code,
        onValueChange = { code = it.filter { c -> c.isDigit() }.take(8) },
        label = { Text("Код") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        colors = vkFieldColors()
    )
    Spacer(modifier = Modifier.height(16.dp))
    Button(
        onClick = { onSubmit(code) },
        enabled = !submitting && code.isNotBlank(),
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Pink),
        shape = RoundedCornerShape(12.dp)
    ) {
        Text(text = "ОТПРАВИТЬ", style = MaterialTheme.typography.titleMedium, color = White)
    }
    Spacer(modifier = Modifier.height(8.dp))
    TextButton(onClick = onCancel) {
        Text("Отмена", color = Gray)
    }
}

@Composable
private fun CaptchaForm(
    imgUrl: String,
    onSubmit: (String) -> Unit,
    onCancel: () -> Unit,
    submitting: Boolean,
    userAgent: String
) {
    var text by remember { mutableStateOf("") }
    Text(
        text = "VK хочет убедиться что ты — человек",
        color = White,
        style = MaterialTheme.typography.titleMedium,
        textAlign = TextAlign.Center
    )
    Spacer(modifier = Modifier.height(12.dp))
    // VK gates the captcha image endpoint behind a real client UA. Without
    // headers matching `oauth.vk.com/token`, `api.vk.com/captcha.php` returns
    // a placeholder PNG ("Картинка не поддерживается") — that's anti-scrape
    // detection, not a Coil decode failure.
    AsyncImage(
        model = ImageRequest.Builder(LocalContext.current)
            .data(imgUrl)
            .addHeader("User-Agent", userAgent)
            .addHeader("X-VK-Android-Client", "new")
            .addHeader("Accept", "image/png,image/jpeg,image/*;q=0.8")
            .crossfade(true)
            .build(),
        contentDescription = "Captcha",
        modifier = Modifier
            .height(70.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(White)
            .padding(8.dp)
    )
    Spacer(modifier = Modifier.height(12.dp))
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text("Что на картинке") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        colors = vkFieldColors()
    )
    Spacer(modifier = Modifier.height(16.dp))
    Button(
        onClick = { onSubmit(text) },
        enabled = !submitting && text.isNotBlank(),
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Pink),
        shape = RoundedCornerShape(12.dp)
    ) {
        Text(text = "ПРОДОЛЖИТЬ", style = MaterialTheme.typography.titleMedium, color = White)
    }
    Spacer(modifier = Modifier.height(8.dp))
    TextButton(onClick = onCancel) {
        Text("Отмена", color = Gray)
    }
}

@Composable
private fun AdvancedSection(viewModel: MusicViewModel, userSession: UserSession) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Расширенно", color = Gray, modifier = Modifier.weight(1f))
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null,
                tint = Gray
            )
        }
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Layer)
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                LegacyTokenPaste(viewModel = viewModel, userSession = userSession)
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedButton(
                    onClick = { viewModel.importTokenFromVkApp() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(10.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Blush.copy(alpha = 0.5f))
                ) {
                    Text("Импорт из VK (root)", color = Blush, style = MaterialTheme.typography.bodyMedium)
                }
                Text(
                    text = "Резервный путь: читает токен из официального VK через su. Нужны установленный VK и Magisk.",
                    color = Gray,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 6.dp).fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun LegacyTokenPaste(viewModel: MusicViewModel, userSession: UserSession) {
    var token by remember { mutableStateOf("") }
    val verifyState by viewModel.tokenVerificationResult.collectAsStateWithLifecycle()

    OutlinedTextField(
        value = token,
        onValueChange = { token = it },
        label = { Text("access_token или ссылка oauth.vk.com/blank.html#...") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        colors = vkFieldColors()
    )
    Spacer(modifier = Modifier.height(8.dp))
    Button(
        onClick = {
            // Do NOT persist before verification — verifyToken's success
            // handler in MusicViewModel writes to UserSession itself, so a
            // failed verify never replaces a valid stored token with a bad one.
            if (token.isNotBlank()) viewModel.verifyToken(token)
        },
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Surface, contentColor = White),
        shape = RoundedCornerShape(10.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Pink.copy(alpha = 0.5f))
    ) {
        Text("Проверить токен", style = MaterialTheme.typography.bodyMedium)
    }
    if (verifyState is TokenVerificationResult.Failure) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = (verifyState as TokenVerificationResult.Failure).message,
            color = Color(0xFFFF6B6B),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun vkFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Pink,
    unfocusedBorderColor = Color.White.copy(alpha = 0.25f),
    focusedTextColor = White,
    unfocusedTextColor = White,
    focusedLabelColor = Pink,
    unfocusedLabelColor = Gray,
    cursorColor = Pink
)

@Composable
private fun Modifier.verticalScrollIfNeeded(): Modifier {
    val state = androidx.compose.foundation.rememberScrollState()
    return this then Modifier.verticalScroll(state)
}
