package com.meetspace.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.meetspace.app.MeetSpaceApplication
import com.meetspace.core.data.*
import com.meetspace.core.model.AppFailure
import kotlinx.coroutines.*

@Composable
private fun deviceRepository() =
    (LocalContext.current.applicationContext as? MeetSpaceApplication)?.repository as? DeviceLinkRepository

@Composable
internal fun MaintainDevice(origin: String, userId: String, refresh: () -> Unit) {
    val repo = deviceRepository() ?: return
    val scope = rememberCoroutineScope()
    val onSynced by rememberUpdatedState(refresh)
    LifecycleResumeEffect(origin, userId) {
        val job = scope.launch {
            try {
                val status = repo.deviceAction(DeviceAction.BOOTSTRAP, origin, userId)
                if (status.imported > 0) onSynced()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Network and device errors are shown in the encryption panel. */ }
        }
        onPauseOrDispose { job.cancel() }
    }
}

@Composable
internal fun DeviceLoginButton(origin: String, enabled: Boolean) {
    val repo = deviceRepository() ?: return
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }, enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag("qr-login")) {
        Icon(Icons.Outlined.QrCodeScanner, null)
        Spacer(Modifier.width(10.dp))
        Text("Войти по QR-коду")
    }
    if (open) PairingDialog(repo, origin, "") { open = false }
}

@Composable
internal fun DeviceEncryptionPanel(origin: String, userId: String) {
    val repo = deviceRepository() ?: return
    var status by remember { mutableStateOf<DeviceLinkState?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var pairing by remember { mutableStateOf(false) }
    var recovery by remember { mutableStateOf(false) }
    LaunchedEffect(origin, userId, retry) {
        error = null
        try { status = repo.deviceAction(DeviceAction.BOOTSTRAP, origin, userId) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.safeReason() }
    }
    Column(Modifier.fillMaxWidth().widthIn(max = 510.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Сквозное шифрование", style = MaterialTheme.typography.headlineSmall)
        Text("Зашифрованные сообщения и вложения доступны только на подключённых устройствах.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        val state = status
        when {
            error != null -> {
                Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                OutlinedButton({ retry++ }) { Text("Повторить синхронизацию") }
            }
            state == null -> CircularProgressIndicator(Modifier.size(24.dp))
            else -> {
                Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (state.connected) "Это устройство подключено" else "Устройство пока не подключено",
                            style = MaterialTheme.typography.titleMedium)
                        Text(when {
                            !state.connected -> "Для получения истории выйдите из аккаунта и войдите по QR-коду с помощью доверенного устройства."
                            !state.canApprove -> "Чтобы подключать другие устройства, восстановите доступ с помощью резервного ключа."
                            else -> "При подключении на новое устройство отправится зашифрованная копия доступной истории."
                        }, style = MaterialTheme.typography.bodyMedium)
                        if (state.imported > 0) Text("Получено сообщений: ${state.imported}")
                    }
                }
                if (state.canApprove) Button({ pairing = true }, Modifier.fillMaxWidth().testTag("qr-link")) {
                    Icon(Icons.Outlined.QrCodeScanner, null); Spacer(Modifier.width(9.dp))
                    Text("Подключить устройство")
                }
                OutlinedButton({ recovery = true }, Modifier.fillMaxWidth()) {
                    Text(if (state.canApprove) "Показать резервный ключ" else "Восстановить доступ по ключу")
                }
                if (pairing) PairingDialog(repo, origin, userId) { pairing = false }
                if (recovery) RecoveryDialog(repo, origin, userId, state.canApprove) { recovery = false; retry++ }
            }
        }
    }
}

private fun Exception.safeReason() = (this as? AppFailure)?.message ?: "Не удалось выполнить операцию. Попробуйте ещё раз."
private val secure = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false)
private enum class Step { CHOICE, SCAN, CONFIRM_SERVER, WAIT, CONFIRM, SUBMIT, DONE, ERROR }

@Composable
private fun PairingDialog(repo: DeviceLinkRepository, initial: String, account: String, close: () -> Unit) {
    val trusted = account.isNotEmpty()
    var origin by remember { mutableStateOf(initial) }
    var link by remember { mutableStateOf("") }
    var step by remember { mutableStateOf(Step.CHOICE) }
    var shown by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var expiry by remember { mutableLongStateOf(0) }
    var seconds by remember { mutableLongStateOf(0) }
    fun fail(reason: String) { error = reason; step = Step.ERROR }
    LaunchedEffect(expiry) {
        if (expiry > 0) while (step == Step.WAIT || step == Step.CONFIRM) {
            seconds = ((expiry - System.currentTimeMillis() + 999) / 1000).coerceAtLeast(0)
            if (seconds == 0L) { fail("Срок действия кода истёк. Начните заново."); return@LaunchedEffect }
            delay(1000)
        }
    }
    LaunchedEffect(step) {
        try {
            when (step) {
                Step.WAIT -> {
                    if (trusted) {
                        if (link.isEmpty()) {
                            val invitation = repo.deviceAction(DeviceAction.INVITE, origin, account)
                            link = invitation.qr; shown = link; expiry = invitation.expires
                        }
                    } else {
                        val attempt = repo.deviceAction(DeviceAction.BEGIN, origin, qr = link)
                        if (link.isEmpty()) shown = attempt.qr
                        code = attempt.fingerprint; expiry = attempt.expires
                    }
                    while (isActive) {
                        val result = if (trusted) repo.deviceAction(DeviceAction.REQUEST, origin, account, qr = link)
                            else repo.deviceAction(DeviceAction.PREVIEW, origin)
                        if (!result.pending) {
                            if (result.fingerprint.isEmpty() || (!trusted && result.fingerprint != code)) {
                                fail("Коды подтверждения не совпадают."); return@LaunchedEffect
                            }
                            if (trusted) expiry = result.expires
                            code = result.fingerprint
                            target = if (trusted) result.label else result.email
                            step = Step.CONFIRM
                            break
                        }
                        delay(2000)
                    }
                }
                Step.SUBMIT -> {
                    repo.deviceAction(if (trusted) DeviceAction.APPROVE else DeviceAction.FINISH, origin, account, fingerprint = code)
                    step = Step.DONE
                }
                else -> Unit
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { fail(e.safeReason()) }
    }
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    fun cancel() {
        if (closing || step == Step.SUBMIT) return
        if (step == Step.DONE || origin.isEmpty()) { close(); return }
        closing = true
        step = Step.ERROR
        scope.launch {
            try { withTimeoutOrNull(2000) { repo.deviceAction(DeviceAction.CANCEL, origin, account) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* A closed or expired request cannot be approved locally. */ }
            close()
        }
    }
    AlertDialog(onDismissRequest = ::cancel, properties = secure,
        title = { Text(if (trusted) "Подключить устройство" else "Вход по QR-коду") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (origin.isNotEmpty()) Text(origin, style = MaterialTheme.typography.titleSmall)
                when (step) {
                    Step.CHOICE -> {
                        Text(if (trusted) "На новом устройстве выберите вход по QR-коду." else
                            "На доверенном устройстве откройте «Сквозное шифрование» и выберите «Подключить устройство».")
                        Button({ step = Step.SCAN }, Modifier.fillMaxWidth().testTag("qr-scan")) { Text("Сканировать код") }
                        if (origin.isNotEmpty()) OutlinedButton({ step = Step.WAIT }, Modifier.fillMaxWidth().testTag("qr-show")) {
                            Text("Показать QR-код")
                        } else Text("Чтобы показать свой код, сначала укажите сервер на экране подключения.")
                    }
                    Step.SCAN -> DeviceQrScanner({ value ->
                        try {
                            origin = PairingLink.origin(value, initial.takeIf { trusted })
                            link = value
                            step = if (trusted) Step.WAIT else Step.CONFIRM_SERVER
                        } catch (e: Exception) { fail(e.safeReason()) }
                    }, ::fail)
                    Step.CONFIRM_SERVER -> Text("Проверьте адрес сервера из QR-кода перед подключением.")
                    Step.WAIT, Step.CONFIRM -> {
                        if (step == Step.WAIT) {
                            if (shown.isNotEmpty()) {
                                rememberInvitationQr(shown)?.let { matrix ->
                                    InvitationQrCode(matrix, Modifier.fillMaxWidth().aspectRatio(1f)
                                        .background(Color.White), "QR-код подключения MeetSpace")
                                }
                            } else CircularProgressIndicator(Modifier.size(24.dp))
                            Text(if (trusted) "Ждём подключения нового устройства…" else "Ждём подтверждения на доверенном устройстве…")
                        } else Text(if (trusted) "Подключить «$target» и передать зашифрованную историю?" else
                            "Войти как $target и получить доступную историю?")
                        if (code.isNotEmpty()) {
                            Text(code, style = MaterialTheme.typography.headlineMedium, fontFamily = FontFamily.Monospace,
                                modifier = Modifier.align(Alignment.CenterHorizontally).testTag("qr-fingerprint"))
                            Text("Сверьте код на обоих устройствах. Если он отличается, отмените подключение.")
                        }
                        if (seconds > 0) Text("Осталось $seconds с", style = MaterialTheme.typography.bodySmall)
                    }
                    Step.SUBMIT -> {
                        CircularProgressIndicator(Modifier.size(24.dp))
                        Text(if (trusted) "Готовим зашифрованную историю…" else "Завершаем вход…")
                    }
                    Step.DONE -> Text("Подтверждение отправлено. Завершите вход на новом устройстве.")
                    Step.ERROR -> if (!closing) Text(error, color = MaterialTheme.colorScheme.error)
                }
            }
        }, confirmButton = {
            when (step) {
                Step.CONFIRM_SERVER -> Button({ step = Step.WAIT }) { Text("Подключиться") }
                Step.CONFIRM -> Button({ step = Step.SUBMIT }, Modifier.testTag("qr-confirm")) {
                    Text(if (trusted) "Коды совпадают, подключить" else "Подтвердить вход")
                }
                else -> Unit
            }
        }, dismissButton = {
            if (step != Step.SUBMIT) TextButton(::cancel, enabled = !closing) {
                Text(if (step in listOf(Step.ERROR, Step.DONE)) "Закрыть" else "Отмена")
            }
        })
}

@Composable
private fun RecoveryDialog(repo: DeviceLinkRepository, origin: String, account: String, export: Boolean, close: () -> Unit) {
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = close, properties = secure, title = { Text("Резервный ключ") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Никому не сообщайте ключ. Он даёт право подключать устройства к аккаунту. Храните его отдельно от телефона.")
            if (export) {
                if (code.isNotEmpty()) Text(code, fontFamily = FontFamily.Monospace)
            } else OutlinedTextField(code, { code = it.take(128) }, label = { Text("Ваш ключ") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        if (!export || code.isEmpty()) Button({
            busy = true
            scope.launch {
                try {
                    if (export) code = repo.deviceAction(DeviceAction.RECOVERY_KEY, origin, account).code
                    else { repo.deviceAction(DeviceAction.RECOVER, origin, account, code = code.trim()); close() }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = e.safeReason() }
                finally { busy = false }
            }
        }, enabled = !busy && (export || code.isNotBlank())) { Text(if (export) "Показать ключ" else "Восстановить") }
    }, dismissButton = { TextButton(close) { Text("Закрыть") } })
}
