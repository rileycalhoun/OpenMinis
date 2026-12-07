package com.openminis.app.sandbox.vm

import android.content.Context
import android.util.Log
import com.openminis.app.sandbox.backend.RemoteSandboxBackend
import com.openminis.app.sandbox.backend.SandboxBackends
import com.openminis.app.util.EncryptedPrefsFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * [T-code-mode-vm-migration] The user's sandbox server (minis-sandboxd on
 * their VM) and the password that authenticates to it.
 *
 * Password-only for now, by design: the password is sent as the bearer token
 * sandboxd already expects. This is a temporary single-user scheme — the
 * long-term design replaces it with real accounts/tokens (see
 * docs/code-mode-architecture.md). The password is only ever stored in
 * Keystore-backed encrypted prefs and is never logged.
 */
data class VmConnection(
    /** Normalized `host:port` (see [VmServerAddress.normalize]). */
    val server: String,
    val password: String,
)

/** Pure parsing/validation for the server field, so unit tests can reach it. */
object VmServerAddress {

    const val DEFAULT_PORT = 8787

    private val HOST = Regex("[A-Za-z0-9._-]+")

    /**
     * Normalize user input to `host:port`, or null if it is not a plausible
     * server address. Accepts an optional scheme (`http://`, `ws://`, …) and
     * an optional port (defaulting to sandboxd's [DEFAULT_PORT]). Paths,
     * credentials-in-URL and whitespace are rejected rather than guessed at:
     * silently connecting somewhere other than what was typed is worse than
     * asking again.
     */
    fun normalize(input: String): String? {
        var s = input.trim()
        if (s.isEmpty()) return null
        for (scheme in listOf("http://", "https://", "ws://", "wss://")) {
            if (s.startsWith(scheme, ignoreCase = true)) {
                s = s.substring(scheme.length)
                break
            }
        }
        s = s.trimEnd('/')
        if (s.isEmpty() || s.any { it.isWhitespace() || it == '/' || it == '@' || it == '?' || it == '#' }) {
            return null
        }
        // Bracketed IPv6, e.g. [fd7a::1] or [fd7a::1]:8787.
        if (s.startsWith("[")) {
            val close = s.indexOf(']')
            if (close < 0) return null
            val host = s.substring(0, close + 1)
            val rest = s.substring(close + 1)
            if (rest.isEmpty()) return "$host:$DEFAULT_PORT"
            if (!rest.startsWith(":")) return null
            val port = rest.substring(1).toIntOrNull() ?: return null
            return if (port in 1..65535) "$host:$port" else null
        }
        val colon = s.lastIndexOf(':')
        val host: String
        val port: Int
        if (colon >= 0) {
            host = s.substring(0, colon)
            port = s.substring(colon + 1).toIntOrNull() ?: return null
            if (port !in 1..65535) return null
        } else {
            host = s
            port = DEFAULT_PORT
        }
        if (!HOST.matches(host)) return null
        return "$host:$port"
    }
}

/**
 * Persists the [VmConnection] and keeps [SandboxBackends] pointed at it.
 *
 * [configured] drives the login gate in MainActivity: false until a server
 * and password are saved, so a fresh install asks on open, and disconnecting
 * in Settings returns to the login screen immediately.
 */
object VmConnectionStore {

    private const val TAG = "VmConnectionStore"
    private const val PREFS_FILE = "vm_connection"
    private const val KEY_SERVER = "server"
    private const val KEY_PASSWORD = "password"

    private val _configured = MutableStateFlow(false)
    val configured: StateFlow<Boolean> = _configured

    @Volatile
    private var cached: VmConnection? = null

    @Volatile
    private var loaded = false

    fun load(context: Context): VmConnection? {
        if (loaded) return cached
        val prefs = EncryptedPrefsFactory.safeCreate(context.applicationContext, PREFS_FILE)
        val server = prefs.getString(KEY_SERVER, null)
        val password = prefs.getString(KEY_PASSWORD, null)
        cached = if (!server.isNullOrBlank() && !password.isNullOrEmpty()) {
            VmConnection(server, password)
        } else {
            null
        }
        loaded = true
        _configured.value = cached != null
        return cached
    }

    /** Save and immediately select the remote backend. */
    fun save(context: Context, connection: VmConnection) {
        val prefs = EncryptedPrefsFactory.safeCreate(context.applicationContext, PREFS_FILE)
        prefs.edit()
            .putString(KEY_SERVER, connection.server)
            .putString(KEY_PASSWORD, connection.password)
            .apply()
        cached = connection
        loaded = true
        _configured.value = true
        SandboxBackends.select(RemoteSandboxBackend(connection.server, connection.password))
        // Server only — never the password.
        Log.i(TAG, "Sandbox server configured: ${connection.server}")
    }

    /** Forget the server/password and fall back to the local backend. */
    fun clear(context: Context) {
        val prefs = EncryptedPrefsFactory.safeCreate(context.applicationContext, PREFS_FILE)
        prefs.edit().remove(KEY_SERVER).remove(KEY_PASSWORD).apply()
        cached = null
        loaded = true
        _configured.value = false
        SandboxBackends.select(null)
        Log.i(TAG, "Sandbox server disconnected")
    }

    /**
     * Startup hook: if a connection is saved, select the remote backend so
     * shell/file tools route to the VM without waiting for the UI. Returns
     * whether a connection exists.
     */
    fun apply(context: Context): Boolean {
        val connection = load(context) ?: return false
        SandboxBackends.select(RemoteSandboxBackend(connection.server, connection.password))
        return true
    }
}
