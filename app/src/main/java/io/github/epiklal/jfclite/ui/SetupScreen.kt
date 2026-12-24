package io.github.epiklal.jfclite.ui

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.epiklal.jfclite.Graph
import io.github.epiklal.jfclite.R
import io.github.epiklal.jfclite.data.ApiError
import io.github.epiklal.jfclite.data.Login
import io.github.epiklal.jfclite.data.ServerInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.URI

sealed interface SetupStep {
    data object Server : SetupStep
    data class Login(val info: ServerInfo, val httpWarning: Boolean) : SetupStep
    data class QuickConnect(val info: ServerInfo, val code: String) : SetupStep
}

class SetupViewModel(app: Application) : AndroidViewModel(app) {
    private val api = Graph.api
    private val _step = MutableStateFlow<SetupStep>(SetupStep.Server)
    val step = _step.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    private var qcJob: Job? = null

    private fun str(id: Int, vararg args: Any) = getApplication<Application>().getString(id, *args)

    private fun message(e: Throwable): String = when {
        e is ApiError && e.kind == ApiError.Kind.WRONG_PASSWORD -> str(R.string.error_wrong_password)
        e is ApiError && e.kind == ApiError.Kind.QUICK_CONNECT_DISABLED -> str(R.string.error_quick_connect_disabled)
        e is ApiError && e.kind == ApiError.Kind.NOT_JELLYFIN -> str(R.string.error_not_jellyfin)
        else -> str(R.string.error_unreachable, e.message ?: e.javaClass.simpleName)
    }

    private fun run(block: suspend () -> Unit) {
        viewModelScope.launch {
            _busy.value = true
            _error.value = null
            try {
                block()
            } catch (e: Exception) {
                _error.value = message(e)
            } finally {
                _busy.value = false
            }
        }
    }

    fun checkServer(input: String) = run {
        var url = input.trim()
        if (url.isEmpty()) return@run
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
        api.serverUrl = url
        val info = withContext(Dispatchers.IO) {
            try {
                api.serverInfo()
            } catch (e: IllegalArgumentException) {
                throw ApiError(ApiError.Kind.NOT_JELLYFIN)
            }
        }
        val warn = withContext(Dispatchers.IO) { looksPublicHttp(api.serverUrl) }
        _step.value = SetupStep.Login(info, warn)
    }

    /** http:// zu einer Adresse, die nach Internet aussieht (nicht LAN/localhost/Tailscale) */
    private fun looksPublicHttp(url: String): Boolean {
        if (!url.startsWith("http://")) return false
        return try {
            val host = URI(url).host ?: return false
            if (host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".ts.net")) return false
            val addr = InetAddress.getByName(host)
            val b = addr.address
            val cgnat = b.size == 4 && (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
            !(addr.isSiteLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || cgnat ||
                (b.size == 16 && (b[0].toInt() and 0xfe) == 0xfc))
        } catch (_: Exception) {
            false
        }
    }

    fun login(user: String, password: String, done: () -> Unit) = run {
        val login = withContext(Dispatchers.IO) { api.login(user.trim(), password) }
        finish(login, done)
    }

    fun startQuickConnect(done: () -> Unit) {
        val before = step.value as? SetupStep.Login ?: return
        run {
            val (code, secret) = withContext(Dispatchers.IO) { api.quickConnectStart() }
            _step.value = SetupStep.QuickConnect(before.info, code)
            qcJob = viewModelScope.launch {
                while (isActive) {
                    delay(3000)
                    val ok = try {
                        withContext(Dispatchers.IO) { api.quickConnectAuthorized(secret) }
                    } catch (_: Exception) {
                        false
                    }
                    if (ok) {
                        try {
                            finish(withContext(Dispatchers.IO) { api.quickConnectLogin(secret) }, done)
                        } catch (e: Exception) {
                            _error.value = message(e)
                            _step.value = before // der Code ist verbraucht
                        }
                        break
                    }
                }
            }
        }
    }

    fun cancelQuickConnect() {
        qcJob?.cancel()
        val s = step.value
        if (s is SetupStep.QuickConnect) _step.value = SetupStep.Login(s.info, false)
    }

    fun back() {
        qcJob?.cancel()
        _error.value = null
        _step.value = SetupStep.Server
    }

    private fun finish(login: Login, done: () -> Unit) {
        Graph.settings.saveLogin(login)
        _step.value = SetupStep.Server // nach dem Abmelden wieder von vorn, nicht mit dem alten Code
        done()
    }
}

@Composable
fun SetupScreen(onDone: () -> Unit, vm: SetupViewModel = viewModel()) {
    val step by vm.step.collectAsState()
    val busy by vm.busy.collectAsState()
    val error by vm.error.collectAsState()

    // Im Querformat und auf Tablets nicht über die ganze Breite ziehen
    Box(Modifier.fillMaxSize().systemBarsPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = 560.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Spacer(Modifier.height(24.dp))
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.setup_title), style = MaterialTheme.typography.titleMedium)

            when (val s = step) {
                SetupStep.Server -> {
                    var url by remember { mutableStateOf(Graph.settings.lastServerUrl) }
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text(stringResource(R.string.setup_server_hint)) },
                        placeholder = { Text(stringResource(R.string.setup_server_example)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { vm.checkServer(url) }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(onClick = { vm.checkServer(url) }, enabled = !busy && url.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.setup_check))
                    }
                }

                is SetupStep.Login -> {
                    Text(stringResource(R.string.setup_found, s.info.ServerName, s.info.Version))
                    if (s.httpWarning) {
                        Card { Text(stringResource(R.string.setup_http_warning), Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error) }
                    }
                    Button(onClick = { vm.startQuickConnect(onDone) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.setup_quick_connect))
                    }
                    Text(stringResource(R.string.setup_password_login), style = MaterialTheme.typography.titleSmall)
                    var user by remember { mutableStateOf("") }
                    var pw by remember { mutableStateOf("") }
                    OutlinedTextField(
                        value = user, onValueChange = { user = it },
                        label = { Text(stringResource(R.string.setup_username)) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = pw, onValueChange = { pw = it },
                        label = { Text(stringResource(R.string.setup_password)) }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { vm.login(user, pw, onDone) }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(stringResource(R.string.setup_password_note), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = vm::back) { Text(stringResource(R.string.setup_back)) }
                        Button(onClick = { vm.login(user, pw, onDone) }, enabled = !busy && user.isNotBlank()) {
                            Text(stringResource(R.string.setup_login))
                        }
                    }
                }

                is SetupStep.QuickConnect -> {
                    Text(stringResource(R.string.setup_quick_connect_info))
                    Text(
                        s.code,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 40.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.setup_quick_connect_waiting))
                    }
                    TextButton(onClick = vm::cancelQuickConnect) { Text(stringResource(R.string.cancel)) }
                }
            }

            if (busy) CircularProgressIndicator()
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
