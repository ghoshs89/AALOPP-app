package com.puzzlequest.app.sync

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import com.puzzlequest.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.net.ssl.HttpsURLConnection

sealed interface AuthState {
    data object SignedOut : AuthState
    data object SigningIn : AuthState
    data class SignedIn(val email: String) : AuthState
    data class Error(val message: String) : AuthState
}

class SupabaseAuthManager(
    private val tokenStore: TokenStore,
    private val supabaseUrl: String = BuildConfig.SUPABASE_URL.trimEnd('/'),
    private val supabaseKey: String = BuildConfig.SUPABASE_PUBLISHABLE_KEY,
    private val clockEpochSec: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val refreshMutex = Mutex()

    private val _authState = MutableStateFlow(initialState())
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private fun initialState(): AuthState {
        val existing = tokenStore.loadSession() ?: return AuthState.SignedOut
        return AuthState.SignedIn(existing.userEmail ?: "Family account")
    }

    fun isSignedIn(): Boolean = tokenStore.loadSession() != null

    fun currentEmail(): String? = tokenStore.loadSession()?.userEmail

    fun startGoogleSignIn(context: Context): Result<Unit> = runCatching {
        val verifier = generateCodeVerifier()
        val challenge = pkceChallenge(verifier)
        tokenStore.savePendingPkce(PendingPkce(verifier, System.currentTimeMillis()))
        _authState.value = AuthState.SigningIn

        val encodedRedirect = URLEncoder.encode(REDIRECT_URI, Charsets.UTF_8.name())
        val authUrl = "$supabaseUrl/auth/v1/authorize" +
            "?provider=google" +
            "&redirect_to=$encodedRedirect" +
            "&code_challenge=$challenge" +
            "&code_challenge_method=s256" +
            "&access_type=offline" +
            "&prompt=select_account"

        val parsed = Uri.parse(authUrl)
        val launched = runCatching {
            val customTabs = CustomTabsIntent.Builder().build()
            if (context !is Activity) {
                customTabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            customTabs.launchUrl(context, parsed)
        }.isSuccess
        if (!launched) {
            val fallback = Intent(Intent.ACTION_VIEW, parsed).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
        }
    }.onFailure { err ->
        tokenStore.savePendingPkce(null)
        _authState.value = AuthState.Error(err.message ?: "Could not open sign-in browser.")
    }

    suspend fun handleRedirectUri(uri: Uri): Result<AuthSession> = withContext(Dispatchers.IO) {
        runCatching {
            val oauthError = uri.getQueryParameter("error_description") ?: uri.getQueryParameter("error")
            if (!oauthError.isNullOrBlank()) {
                tokenStore.savePendingPkce(null)
                error(oauthError)
            }
            val code = uri.getQueryParameter("code")
                ?.takeIf { it.isNotBlank() }
                ?: error("Sign-in did not return an authorization code.")
            val pending = tokenStore.loadPendingPkce()
                ?: error("Sign-in session expired. Tap Sign in with Google again.")
            tokenStore.savePendingPkce(null)

            val payload = buildJsonObject {
                put("auth_code", code)
                put("code_verifier", pending.codeVerifier)
            }
            val session = postTokenRequest("pkce", payload)
            tokenStore.saveSession(session)
            _authState.value = AuthState.SignedIn(session.userEmail ?: "Family account")
            session
        }.onFailure { err ->
            val msg = err.message ?: "Google sign-in failed."
            _authState.value = AuthState.Error(msg)
        }
    }

    suspend fun validAccessToken(forceRefresh: Boolean = false): String? = refreshMutex.withLock {
        val current = tokenStore.loadSession() ?: return@withLock null
        val now = clockEpochSec()
        if (!forceRefresh && current.expiresAtEpochSec > now + EXPIRY_LEEWAY_SEC) {
            return@withLock current.accessToken
        }
        return@withLock withContext(Dispatchers.IO) {
            try {
                val payload = buildJsonObject {
                    put("refresh_token", current.refreshToken)
                }
                val refreshed = postTokenRequest("refresh_token", payload, fallbackEmail = current.userEmail)
                tokenStore.saveSession(refreshed)
                _authState.value = AuthState.SignedIn(refreshed.userEmail ?: "Family account")
                refreshed.accessToken
            } catch (e: AuthRejectedException) {
                tokenStore.saveSession(null)
                _authState.value = AuthState.Error("Sign-in expired. Please sign in again.")
                null
            } catch (_: Exception) {
                // Network hiccup: return existing token if not strictly expired, otherwise keep refresh token for retry.
                if (current.expiresAtEpochSec > now) current.accessToken else null
            }
        }
    }

    suspend fun signOut() {
        val existing = tokenStore.loadSession()
        tokenStore.saveSession(null)
        tokenStore.savePendingPkce(null)
        _authState.value = AuthState.SignedOut
        if (existing != null) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val conn = (URL("$supabaseUrl/auth/v1/logout").openConnection() as HttpsURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 10_000
                        readTimeout = 10_000
                        setRequestProperty("apikey", supabaseKey)
                        setRequestProperty("Authorization", "Bearer ${existing.accessToken}")
                        setRequestProperty("User-Agent", "PuzzleQuest-Android/${BuildConfig.VERSION_NAME}")
                    }
                    try {
                        conn.responseCode
                    } finally {
                        conn.disconnect()
                    }
                }
            }
        }
    }

    private fun postTokenRequest(
        grantType: String,
        bodyJson: JsonObject,
        fallbackEmail: String? = null,
    ): AuthSession {
        val conn = (URL("$supabaseUrl/auth/v1/token?grant_type=$grantType").openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("apikey", supabaseKey)
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "PuzzleQuest-Android/${BuildConfig.VERSION_NAME}")
        }
        return try {
            conn.outputStream.use { it.write(bodyJson.toString().toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val raw = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                val parsedErr = runCatching {
                    val obj = json.parseToJsonElement(raw).jsonObject
                    obj["error_description"]?.jsonPrimitive?.content
                        ?: obj["msg"]?.jsonPrimitive?.content
                        ?: obj["error"]?.jsonPrimitive?.content
                }.getOrNull() ?: "Auth error HTTP $status"
                if (status == 400 || status == 401 || status == 403) {
                    throw AuthRejectedException(parsedErr)
                }
                error(parsedErr)
            }
            val obj = json.parseToJsonElement(raw).jsonObject
            val accessToken = obj["access_token"]?.jsonPrimitive?.content
                ?: error("Missing access_token in auth response")
            val refreshToken = obj["refresh_token"]?.jsonPrimitive?.content
                ?: error("Missing refresh_token in auth response")
            val expiresAt = obj["expires_at"]?.jsonPrimitive?.longOrNull
                ?: (clockEpochSec() + (obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L))
            val email = obj["user"]?.jsonObject?.get("email")?.jsonPrimitive?.content
                ?: decodeEmailFromJwt(accessToken)
                ?: fallbackEmail
            AuthSession(
                accessToken = accessToken,
                refreshToken = refreshToken,
                expiresAtEpochSec = expiresAt,
                userEmail = email,
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun decodeEmailFromJwt(jwt: String): String? {
        val parts = jwt.split('.')
        if (parts.size < 2) return null
        return runCatching {
            val payloadBytes = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            val obj = json.parseToJsonElement(String(payloadBytes, Charsets.UTF_8)).jsonObject
            obj["email"]?.jsonPrimitive?.content
        }.getOrNull()
    }

    private fun generateCodeVerifier(): String {
        val bytes = ByteArray(48)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun pkceChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private class AuthRejectedException(message: String) : IllegalStateException(message)

    companion object {
        const val REDIRECT_URI = "puzzlequest://auth/callback"
        private const val EXPIRY_LEEWAY_SEC = 90L

        fun isAuthCallback(uri: Uri?): Boolean =
            uri != null &&
                uri.scheme.equals("puzzlequest", ignoreCase = true) &&
                uri.host.equals("auth", ignoreCase = true) &&
                uri.path?.startsWith("/callback") == true
    }
}
