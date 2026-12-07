package com.openminis.app.ui.vm

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.sandbox.backend.RemoteSandboxBackend
import com.openminis.app.sandbox.vm.VmConnection
import com.openminis.app.sandbox.vm.VmConnectionStore
import com.openminis.app.sandbox.vm.VmServerAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [T-code-mode-vm-migration] Server + password login. Shown on app open when
 * no sandbox server is configured; the same fields back the Settings dialog
 * for changing server or disconnecting.
 *
 * The password is verified against sandboxd's authenticated `/healthz`
 * before anything is saved, so a typo fails here instead of on the first
 * shell command. It is never logged.
 */
@Composable
fun VmLoginScreen(onConnected: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(R.string.vm_login_title),
            style = MaterialTheme.typography.headlineMedium,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.vm_login_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        VmConnectionForm(initialServer = "", onConnected = onConnected)
    }
}

/** Settings variant: change server/password, or disconnect entirely. */
@Composable
fun VmServerDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val current = remember { VmConnectionStore.load(context) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vm_login_title)) },
        text = {
            Column {
                VmConnectionForm(
                    initialServer = current?.server ?: "",
                    onConnected = onDismiss,
                )
                if (current != null) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(
                        onClick = {
                            VmConnectionStore.clear(context)
                            onDismiss()
                        },
                    ) {
                        Text(stringResource(R.string.vm_disconnect))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.vm_cancel))
            }
        },
    )
}

@Composable
private fun VmConnectionForm(initialServer: String, onConnected: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var server by remember { mutableStateOf(initialServer) }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }

    val invalidServer = stringResource(R.string.vm_error_invalid_server)
    val wrongPassword = stringResource(R.string.vm_error_wrong_password)
    val unreachable = stringResource(R.string.vm_error_unreachable)

    Column {
        OutlinedTextField(
            value = server,
            onValueChange = { server = it; error = null },
            label = { Text(stringResource(R.string.vm_server_label)) },
            placeholder = { Text("100.79.15.104:8787") },
            singleLine = true,
            enabled = !checking,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it; error = null },
            label = { Text(stringResource(R.string.vm_password_label)) },
            singleLine = true,
            enabled = !checking,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        error?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = {
                if (checking) return@Button
                val normalized = VmServerAddress.normalize(server)
                if (normalized == null) {
                    error = invalidServer
                    return@Button
                }
                checking = true
                error = null
                scope.launch {
                    val failure = withContext(Dispatchers.IO) {
                        runCatching {
                            RemoteSandboxBackend(normalized, password).boot(context)
                        }.exceptionOrNull()
                    }
                    checking = false
                    if (failure == null) {
                        VmConnectionStore.save(context, VmConnection(normalized, password))
                        password = ""
                        onConnected()
                    } else {
                        // Generic on purpose: distinguish only "server said no"
                        // from "could not reach it"; no internals leak.
                        error = if (failure.message?.contains("401") == true) {
                            wrongPassword
                        } else {
                            unreachable
                        }
                    }
                }
            },
            enabled = !checking && server.isNotBlank() && password.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (checking) {
                CircularProgressIndicator(modifier = Modifier.height(20.dp))
            } else {
                Text(stringResource(R.string.vm_connect))
            }
        }
    }
}
