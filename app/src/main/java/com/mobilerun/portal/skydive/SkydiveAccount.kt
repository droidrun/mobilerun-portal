package com.mobilerun.portal.skydive

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.security.Key
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArraySet
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

/** "Sign in with ChatGPT" (public-client PKCE, like the Codex CLI). Tokens are encrypted with a keystore key. */
object SkydiveAccount {
    sealed class State {
        object SignedOut : State()
        object Waiting : State()
        object Finishing : State()
        data class SignedIn(val email: String?) : State()
        data class Failed(val reason: Reason) : State()
    }

    enum class Reason { CANCELLED, EXPIRED, PORT_BUSY, EXCHANGE, NETWORK }

    const val RETURN_URI = "com.mobilerun.portal.skydive://signed-in"
    private const val TAG = "SkydiveAccount"
    private const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
    private const val ISSUER = "https://auth.openai.com"
    private const val PORT = 1455
    private const val CALLBACK = "http://127.0.0.1:$PORT/auth/callback"
    private const val KEY_ALIAS = "portal.skydive.login"
    private const val PREFS = "mobilerun_skydive_account"
    private const val LISTEN_MS = 300_000

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(State) -> Unit>()
    private lateinit var prefs: SharedPreferences
    @Volatile private var attempt: Attempt? = null
    @Volatile var state: State = State.SignedOut
        private set

    private class Attempt(val state: String, val verifier: String, val server: ServerSocket) {
        @Volatile var code: String? = null
    }

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        state = if (prefs.contains("session")) State.SignedIn(prefs.getString("email", null)) else State.SignedOut
    }

    val signedIn get() = state is State.SignedIn || (::prefs.isInitialized && prefs.contains("session"))

    fun addListener(listener: (State) -> Unit) { listeners.add(listener) }
    fun removeListener(listener: (State) -> Unit) { listeners.remove(listener) }

    private fun publish(next: State) {
        state = next
        main.post { listeners.forEach { it(next) } }
    }

    private fun encode(bytes: ByteArray) =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun random() = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })

    /** Starts the loopback listener and returns the authorize URL to open in the browser. */
    fun beginSignIn(switching: Boolean): Uri? {
        cancel()
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("127.0.0.1", PORT))
                soTimeout = LISTEN_MS
            }
        } catch (e: IOException) {
            Log.w(TAG, "Sign-in port busy")
            publish(State.Failed(Reason.PORT_BUSY))
            return null
        }
        val next = Attempt(random(), random(), server)
        attempt = next
        val challenge = encode(MessageDigest.getInstance("SHA-256").digest(next.verifier.toByteArray()))
        val url = Uri.parse("$ISSUER/oauth/authorize").buildUpon()
        if (switching) url.appendQueryParameter("prompt", "select_account")
        mapOf(
            "response_type" to "code", "client_id" to CLIENT_ID, "redirect_uri" to CALLBACK,
            "scope" to "openid profile email offline_access", "state" to next.state,
            "code_challenge" to challenge, "code_challenge_method" to "S256",
            "id_token_add_organizations" to "true", "codex_cli_simplified_flow" to "true",
            "originator" to "mobilerun_portal",
        ).forEach { (k, v) -> url.appendQueryParameter(k, v) }
        publish(State.Waiting)
        Thread({ listen(next) }, "Skydive-sign-in").start()
        return url.build()
    }

    fun cancel() {
        val current = attempt ?: return
        attempt = null
        runCatching { current.server.close() }
        if (state == State.Waiting || state == State.Finishing) publish(if (signedIn) State.SignedIn(prefs.getString("email", null)) else State.SignedOut)
    }

    private fun listen(current: Attempt) {
        val deadline = android.os.SystemClock.elapsedRealtime() + LISTEN_MS
        try {
            current.server.use { server ->
                while (attempt === current && android.os.SystemClock.elapsedRealtime() < deadline) {
                    server.soTimeout = (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1).toInt()
                    server.accept().use request@{ socket ->
                        socket.soTimeout = 3000
                        val line = runCatching { readLine(socket.getInputStream()) }.getOrNull() ?: return@request
                        if (!line.startsWith("GET /auth/callback?")) return@request
                        val uri = Uri.parse(line.split(" ")[1])
                        if (uri.getQueryParameter("state") != current.state) return@request
                        val code = uri.getQueryParameter("code")?.takeIf {
                            it.isNotBlank() && uri.getQueryParameter("error") == null
                        }
                        runCatching { respond(socket.getOutputStream(), code != null) }
                        if (code == null) {
                            finishAttempt(current, State.Failed(Reason.CANCELLED))
                            return
                        }
                        current.code = code
                        exchangeCode(current)
                        return
                    }
                }
                if (attempt === current) finishAttempt(current, State.Failed(Reason.EXPIRED))
            }
        } catch (_: SocketTimeoutException) {
            if (attempt === current) finishAttempt(current, State.Failed(Reason.EXPIRED))
        } catch (e: IOException) {
            // Closed by cancel() or a newer attempt.
        }
    }

    private fun readLine(input: InputStream): String = buildString {
        val buffered = input.buffered()
        while (length < 16384) {
            val c = buffered.read()
            if (c < 0 || c == '\n'.code) break
            append(c.toChar())
        }
    }.trimEnd('\r')

    // The page only offers a way back to Portal. Never forward the callback parameters.
    private fun respond(output: java.io.OutputStream, ok: Boolean) {
        val message = if (ok) "Signed in. Return to Mobilerun Portal to continue."
            else "Sign-in didn't complete. Return to Mobilerun Portal to try again."
        val body = ("<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>" +
            "<title>Mobilerun Portal</title><body style='font-family:sans-serif;padding:32px;text-align:center'>" +
            "<p>$message</p><p><a href='$RETURN_URI' style='font-size:18px'>Open Mobilerun Portal</a></p>" +
            (if (ok) "<script>location.href='$RETURN_URI'</script>" else "") + "</body>").toByteArray()
        output.write(("HTTP/1.1 200 OK\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
            "Content-Type: text/html; charset=utf-8\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n").toByteArray())
        output.write(body)
        output.flush()
    }

    private fun finishAttempt(current: Attempt, next: State) {
        if (attempt !== current) return
        attempt = null
        publish(next)
    }

    /** Retries a code that could not be exchanged while the browser was in front. */
    fun onPortalVisible() {
        val current = attempt ?: return
        if (current.code != null && state !is State.Finishing) Thread({ exchangeCode(current) }, "Skydive-sign-in").start()
    }

    @Synchronized
    private fun exchangeCode(current: Attempt) {
        val code = current.code ?: return
        if (attempt !== current) return
        publish(State.Finishing)
        try {
            exchange(mapOf("grant_type" to "authorization_code", "code" to code,
                "redirect_uri" to CALLBACK, "code_verifier" to current.verifier))
            finishAttempt(current, State.SignedIn(prefs.getString("email", null)))
        } catch (e: ExchangeFailed) {
            Log.w(TAG, "Token exchange failed: HTTP ${e.status}")
            finishAttempt(current, State.Failed(Reason.EXCHANGE))
        } catch (e: IOException) {
            // Android can block the network while the browser is in front. Keep the code until Portal returns.
            Log.w(TAG, "Token exchange deferred: ${e.javaClass.simpleName}")
            publish(State.Waiting)
        }
    }

    fun signOut() {
        cancel()
        if (::prefs.isInitialized) prefs.edit().clear().apply()
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS) }
        publish(State.SignedOut)
    }

    class ExchangeFailed(val status: Int) : IOException("HTTP $status")

    /** Returns a current access token, refreshing it when it is close to expiry. Blocking. */
    @Synchronized
    fun accessToken(refresh: Boolean): String {
        val stored = prefs.getString("session", null) ?: throw IOException("Signed out")
        val data = Base64.decode(stored, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
        val auth = JSONObject(String(cipher.doFinal(data, 12, data.size - 12)))
        if (!refresh && auth.getLong("expires") > System.currentTimeMillis() + 60_000) return auth.getString("access_token")
        return try {
            exchange(mapOf("grant_type" to "refresh_token", "refresh_token" to auth.getString("refresh_token")))
        } catch (e: ExchangeFailed) {
            if (e.status == 400 || e.status == 401) signOut()
            throw e
        }
    }

    private fun key(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(KEY_ALIAS, null) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun exchange(fields: Map<String, String>): String {
        val request = URL("$ISSUER/oauth/token").openConnection() as HttpsURLConnection
        try {
            request.instanceFollowRedirects = false
            request.connectTimeout = 10_000
            request.readTimeout = 15_000
            request.requestMethod = "POST"
            request.doOutput = true
            request.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val body = (fields + ("client_id" to CLIENT_ID)).entries.joinToString("&") { (k, v) -> "$k=${Uri.encode(v)}" }
            request.outputStream.use { it.write(body.toByteArray()) }
            val status = request.responseCode
            if (status != 200) throw ExchangeFailed(status)
            val result = JSONObject(request.inputStream.use { readLimited(it, 131_072) })
            val access = result.getString("access_token")
            val auth = JSONObject().put("access_token", access)
                .put("refresh_token", result.optString("refresh_token").ifEmpty { fields["refresh_token"] })
                .put("expires", System.currentTimeMillis() + result.optLong("expires_in", 3600) * 1000)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val bytes = cipher.iv + cipher.doFinal(auth.toString().toByteArray())
            val edit = prefs.edit().putString("session", Base64.encodeToString(bytes, Base64.NO_WRAP))
            emailFrom(result.optString("id_token"))?.let { edit.putString("email", it) }
            check(edit.commit())
            return access
        } finally {
            request.disconnect()
        }
    }

    internal fun emailFrom(idToken: String): String? {
        val payload = idToken.split('.').getOrNull(1) ?: return null
        return runCatching {
            val json = JSONObject(String(Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)))
            json.optString("email").takeIf { it.contains('@') }
        }.getOrNull()
    }
}
