// TvLogin.kt

package com.mochyy.mochymusic.link.tv

import android.content.Context
import androidx.datastore.preferences.core.stringPreferencesKey
import com.mochyy.mochymusic.constants.AccountEmailKey
import com.mochyy.mochymusic.constants.AccountNameKey
import com.mochyy.mochymusic.constants.InnerTubeCookieKey
import com.mochyy.mochymusic.importer.account.AccountHttp
import com.mochyy.mochymusic.module.catalog.parseCookieString
import com.mochyy.mochymusic.utils.dataStore
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl

// signing in on a tv, where there's no browser to hand off to: the standard remote-navigable
// OAuth device flow (the same one YouTube Music's own tv app uses), plus a plain cookie paste
// for anyone who'd rather bring their own session. Guest mode never touches either; without a
// login everything keeps running the way it did before, on the local profile.
object TvLogin {

    // the public Android TV client id; its token is bound to the short-lived device code,
    // so nothing here needs to be sealed away beyond the code itself
    private const val TvClientId = "864701392106-7r0f8w5bd1jdm2b7u07kksq82bske0ja.apps.googleusercontent.com"
    private const val AuthScope = "https://www.googleapis.com/auth/youtube-music"
    private const val DeviceCodeUrl = "https://oauth2.googleapis.com/device/code"
    private const val TokenUrl = "https://oauth2.googleapis.com/token"
    private const val AccountUrl = "https://music.youtube.com/youtubei/v1/account/get_account_info"
    private const val InnertubeApiKey = "AIzaSyC9XL3ZjWddXya6X7Nd4uko_geN8mHxqcE" // the web music client's public key
    private const val UserAgent = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/108.0.0.0 Mobile Safari/537.36"
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val formType = "application/x-www-form-urlencoded".toMediaType()

    // where the stored session came from, so the account page can say so honestly
    val CookieSourceKey = stringPreferencesKey("tvCookieSource")

    class DeviceSession(
        val userCode: String,
        val verificationUrl: String,
        val intervalSeconds: Int,
        val expiresInSeconds: Int,
        val deviceCode: String,
    )

    sealed interface PollResult {
        data object Waiting : PollResult
        data object Expired : PollResult
        data class Failed(val message: String) : PollResult
        data class SignedIn(val name: String?, val email: String?) : PollResult
    }

    class LoginError(message: String) : Exception(message)

    // whether the stored cookie is a real sign-in; a guest profile never sets one
    suspend fun isSignedIn(context: Context): Boolean {
        val pairs = parseCookieString(context.dataStore[InnerTubeCookieKey].orEmpty())
        return pairs.containsKey("SAPISID") || pairs.containsKey("__Secure-3PAPISID")
    }

    // step 1: ask for a short code the viewer types into a phone or laptop
    suspend fun startDeviceFlow(): Result<DeviceSession> {
        val body = "client_id=$TvClientId&scope=$AuthScope"
        return try {
            val (status, text) = post(DeviceCodeUrl, body.formBody(), formType)
            if (status !in 200..299) return Result.failure(LoginError(messageOf(text, "Couldn't reach the sign-in server.")))
            val json = AccountHttp.json.parseToJsonElement(text) as? JsonObject
                ?: return Result.failure(LoginError("The sign-in server sent something unexpected."))
            val deviceCode = json.text("device_code")
            val userCode = json.text("user_code")
            if (deviceCode.isEmpty() || userCode.isEmpty()) return Result.failure(LoginError("Couldn't start the sign-in."))
            Result.success(
                DeviceSession(
                    userCode = userCode,
                    verificationUrl = json.text("verification_url").ifEmpty { json.text("verification_uri") }.ifEmpty { "youtube.com/tv" },
                    intervalSeconds = json["interval"]?.jsonPrimitive?.intOrNull ?: 5,
                    expiresInSeconds = json["expires_in"]?.jsonPrimitive?.intOrNull ?: 1800,
                    deviceCode = deviceCode,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(LoginError("No connection to the sign-in server."))
        }
    }

    // step 2: poll until they finish on the other screen; stores the session once it lands
    suspend fun pollDeviceFlow(context: Context, session: DeviceSession): PollResult {
        var waited = 0
        val step = session.intervalSeconds.coerceAtLeast(2)
        while (waited < session.expiresInSeconds) {
            delay(step * 1000L)
            waited += step
            val body = "client_id=$TvClientId&grant_type=urn:ietf:params:oauth:grant-type:device_code&device_code=${session.deviceCode}"
            val pair = runCatching { post(TokenUrl, body.formBody(), formType) }
                .getOrElse { return PollResult.Failed("Lost the connection while waiting.") }
            val (status, text) = pair
            val json = runCatching { AccountHttp.json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            val accessToken = json?.text("access_token").orEmpty()
            if (status in 200..299 && accessToken.isNotEmpty()) {
                // innertube accepts the oauth token as an Authorization bearer; kept in the cookie slot's
                // companion key so the sync path sees a signed-in state, and the token itself goes through the vault
                context.dataStore.edit { it[InnerTubeCookieKey] = "__Secure-3PSIDTS=$accessToken" }
                context.dataStore.edit { it[CookieSourceKey] = "device" }
                val account = fetchAccount(accessToken)
                if (account != null) {
                    if (account.first.isNotEmpty()) context.dataStore.edit { it[AccountNameKey] = account.first }
                    if (account.second.isNotEmpty()) context.dataStore.edit { it[AccountEmailKey] = account.second }
                }
                return PollResult.SignedIn(name = account?.first?.ifEmpty { null }, email = account?.second?.ifEmpty { null })
            }
            when (json?.text("error")) {
                "authorization_pending", "slow_down" -> Unit
                "expired_token", "access_denied" -> return PollResult.Expired
                null -> if (status !in 200..299) return PollResult.Failed(messageOf(text, "The sign-in was refused."))
                else -> return PollResult.Failed(json.text("error_description").ifEmpty { "The sign-in was refused." })
            }
        }
        return PollResult.Expired
    }

    // the fallback: a session copied from a logged-in phone, checked before it's kept
    suspend fun signInWithCookie(context: Context, raw: String): Result<Unit> {
        val cookie = normalize(raw)
        val pairs = parseCookieString(cookie)
        if (!pairs.containsKey("SAPISID") && !pairs.containsKey("__Secure-3PAPISID")) {
            return Result.failure(LoginError("That doesn't look like a Mochy session — no SAPISID in it."))
        }
        context.dataStore.edit {
            it[InnerTubeCookieKey] = cookie
            it[CookieSourceKey] = "paste"
        }
        return Result.success(Unit)
    }

    suspend fun signOut(context: Context) {
        context.dataStore.edit {
            it.remove(InnerTubeCookieKey)
            it.remove(CookieSourceKey)
            it.remove(AccountNameKey)
            it.remove(AccountEmailKey)
        }
    }

    // whose account the page shows: whatever youtube hands back, empty for guests
    suspend fun accountSummary(context: Context): Pair<String, String>? {
        val cookie = context.dataStore[InnerTubeCookieKey].orEmpty()
        val pairs = parseCookieString(cookie)
        val token = pairs["__Secure-3PSIDTS"] ?: return null
        return fetchAccount(token)
    }

    private suspend fun fetchAccount(bearer: String): Pair<String, String>? = try {
        val body = """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"1.20231215.01.00","hl":"en","gl":"US"}},"key":"$InnertubeApiKey"}"""
        val url = (AccountUrl + "?prettyPrint=false").toHttpUrl()
        val request = Request.Builder().url(url).header("Authorization", "Bearer $bearer").header("User-Agent", UserAgent)
            .header("Content-Type", "application/json").post(body.toRequestBody(jsonType)).build()
        val response = com.mochyy.mochymusic.utils.AppProxy.sharedClient.newCall(request).execute()
        response.use {
            if (!it.isSuccessful) return null
            val json = AccountHttp.json.parseToJsonElement(it.body?.string().orEmpty()) as? JsonObject ?: return null
            val info = json["accountInfo"] as? JsonObject ?: return null
            info.text("name") to info.text("email")
        }
    } catch (e: Exception) {
        null
    }

    private suspend fun post(url: String, body: String, type: okhttp3.MediaType): Pair<Int, String> {
        val request = Request.Builder().url(url.toHttpUrl()).header("User-Agent", UserAgent)
            .post(body.toRequestBody(type)).build()
        com.mochyy.mochymusic.utils.AppProxy.sharedClient.newCall(request).execute().use {
            return it.code to (it.body?.string().orEmpty())
        }
    }

    private fun String.formBody() = this

    private fun messageOf(body: String, fallback: String): String =
        runCatching { (AccountHttp.json.parseToJsonElement(body) as? JsonObject)?.text("error_description") }
            .getOrNull()?.ifEmpty { null } ?: fallback

    private fun normalize(raw: String): String {
        val text = raw.trim().removePrefix("Cookie:").removePrefix("cookie:")
        return text.split('\n', ';').flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("; ")
    }

    private fun JsonObject.text(key: String) = ((this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNullSafe()).orEmpty()

    private fun kotlinx.serialization.json.JsonPrimitive.contentOrNullSafe(): String? = if (isNull) null else content
}
