package com.dongpiandi.kuaishoutv.network

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.util.Log
import com.dongpiandi.kuaishoutv.model.UserProfile
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal enum class KuaishouLoginSite(val sid: String, val origin: String) {
    WEB("kuaishou.server.webday7", "https://www.kuaishou.com"),
    LIVE("kuaishou.live.web", "https://live.kuaishou.com"),
    WEB_COMPAT("kuaishou.web.cp.api", "https://www.kuaishou.com"),
}

internal data class QrSession(
    val pngBytes: ByteArray,
    val token: String,
    val signature: String,
    val expireAt: Long,
    val sid: String = KuaishouLoginSite.WEB.sid,
    val origin: String = KuaishouLoginSite.WEB.origin,
)

internal class KuaishouQrExpiredException(message: String) : IOException(message)

internal class KuaishouLogin(context: Context) {
    private val preferences = context.getSharedPreferences("kuaishou_session", Context.MODE_PRIVATE)
    private var verifiedProfile = false
    private val cookies by lazy { CookieManager.getInstance() }
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            if (request.url.queryParameter("authToken") != null && !isOfficialStsUrl(request.url)) {
                throw IOException("快手 SSO 跳转地址不受支持")
            }
            val url = request.url.toString()
            val cookie = cookies.getCookie(url)
            val response = chain.proceed(
                if (cookie.isNullOrBlank()) request else request.newBuilder().header("Cookie", cookie).build(),
            )
            response.headers("Set-Cookie").forEach { cookies.setCookie(url, it) }
            response
        }
        .build()

    suspend fun startQr(site: KuaishouLoginSite = KuaishouLoginSite.WEB): QrSession {
        verifiedProfile = false
        val sid = if (site == KuaishouLoginSite.WEB) {
            post(
                site.origin + "/rest/v/system/startup",
                site.origin,
                "{}".toRequestBody("application/json".toMediaType()),
                mapOf("kpn" to "KUAISHOU_VISION", "kpf" to "PC_WEB"),
            ).field("sid")?.takeIf(String::isNotBlank) ?: site.sid
        } else {
            site.sid
        }
        val result = post("$QR_BASE/start", site.origin, form("sid" to sid))
        val expiry = result.required("expireTime").toLong()
        val image = result.required("imageData").substringAfter(',').filterNot(Char::isWhitespace)
        val png = Base64.getDecoder().decode(image)
        require(png.take(8) == listOf<Byte>(-119, 80, 78, 71, 13, 10, 26, 10)) { "快手二维码不是 PNG" }
        return QrSession(
            png, result.required("qrLoginToken"), result.required("qrLoginSignature"),
            if (expiry < 100_000_000_000L) expiry * 1000 else expiry, sid, site.origin,
        )
    }

    /**
     * 等待手机扫码。只有响应里带 user 才算真的扫了；
     * 空响应/无 user 的 result=1 一律当作还在等，持续轮询到二维码过期。
     */
    suspend fun awaitScan(qr: QrSession): JsonObject {
        var loggedWaiting = false
        while (true) {
            val remaining = qr.expireAt - System.currentTimeMillis()
            if (remaining <= 0) throw KuaishouQrExpiredException("登录二维码已过期，请重新出图")
            val answer = try {
                post("$QR_BASE/scanResult", qr.origin, qrForm(qr), timeoutMs = minOf(remaining, 12_000L))
            } catch (error: RetryableLoginException) {
                null
            }
            val user = answer?.get("user")
            if (user is JsonObject) {
                Log.i(TAG, "scanResult result=1 userObject=true fields=${user.keys}")
                return user
            }
            if (!loggedWaiting) {
                Log.i(TAG, "scanResult waiting (timeout, empty body or no user object)")
                loggedWaiting = true
            }
            delay(800L)
        }
    }

    suspend fun exchangeSession(qr: QrSession): JsonObject {
        val accepted = awaitQrResult(
            "$QR_BASE/acceptResult", qr,
            form("qrLoginToken" to qr.token, "qrLoginSignature" to qr.signature, "sid" to qr.sid),
        )
        Log.i(TAG, "acceptResult result=1 qrToken=true")
        val result = post(
            "$IDENTITY/pass/kuaishou/login/qr/callback", qr.origin,
            form("qrToken" to accepted.required("qrToken"), "sid" to qr.sid),
        )
        Log.i(TAG, "callback result=1 identityCookies=${KuaishouSession.cookiesAt(IDENTITY).keys} wwwCookies=${KuaishouSession.wwwCookies().keys}")
        return result
    }

    suspend fun completeSso(qr: QrSession, handshake: JsonObject, scannedUser: JsonObject): Boolean {
        // The QR callback already succeeded. Keep the device-confirmed identity for read-only display.
        rememberProfileId(profileIdFrom(scannedUser), accountUidHint(), replace = true)
        val pass = ssoGet(PASS_TOKEN, qr)
        val token = pass?.takeIf(SsoReply::accepted)?.token ?: findSsoToken(handshake, qr.sid)
        if (token == null) {
            Log.i(TAG, "sts skipped reason=no-request-token")
        } else {
            val ticketName = "${qr.sid}_st"
            retryWwwSts {
                val previousTicket = KuaishouSession.wwwCookies()[ticketName]
                val reply = ssoGet(WWW_STS, qr, token)
                val issuedTicket = KuaishouSession.wwwCookies()[ticketName]
                reply?.accepted == true || (issuedTicket != null && issuedTicket != previousTicket)
            }
        }
        val verified = verifySession() || run {
            ssoGet(IDENTITY_STS, qr, token, followUrl = KUAISHOU_ORIGIN)
            verifySession()
        }
        Log.i(TAG, "sso wwwLogin=${KuaishouSession.hasWwwLogin(qr.sid)} feed=false profile=$verified")
        withContext(Dispatchers.IO) { cookies.flush() }
        return verified
    }

    private suspend fun ssoGet(
        endpoint: String,
        qr: QrSession,
        token: String? = null,
        followUrl: String? = null,
    ): SsoReply? {
        val url = endpoint.toHttpUrl().newBuilder().addQueryParameter("sid", qr.sid).apply {
            if (token != null) addQueryParameter("authToken", token)
            if (followUrl != null) addQueryParameter("followUrl", followUrl)
        }.build()
        val request = Request.Builder().url(url)
            .header("User-Agent", KUAISHOU_UA)
            .header("Referer", "${qr.origin.trimEnd('/')}/")
            .header("Accept", "application/json,text/html,*/*")
            .build()
        val step = url.pathSegments.last()
        return try {
            execute(request, 10_000L) { response ->
                val decoded = decodeProfileJson(response.body?.string())
                val json = decoded.value as? JsonObject
                val reply = readSsoReply(response.code, json, qr.sid)
                Log.i(TAG, "$step authToken=${token != null} HTTP=${reply.http} result=${reply.result} " +
                    "responseAuthToken=${reply.token != null} accepted=${reply.accepted} host=${url.host} " +
                    "finalHost=${response.request.url.host} json=${decoded.status} " +
                    "keys=${profileJsonKeys(json).take(32)} wwwTicket=${"${qr.sid}_st" in KuaishouSession.wwwCookies()} " +
                    "liveTicket=${KuaishouSession.hasLiveLogin()}")
                if (reply.http == 401) {
                    Log.w(TAG, "$step rejected HTTP=401 reason=unauthorized knownSid=${KuaishouLoginSite.entries.any { it.sid == qr.sid }} " +
                        "requestTicket=${token != null} followUrl=${followUrl != null} " +
                        "redirects=${generateSequence(response.priorResponse) { it.priorResponse }.count()}")
                }
                reply
            }
        } catch (error: IOException) {
            Log.w(TAG, "$step request failed host=${url.host} type=${error.javaClass.simpleName}")
            null
        }
    }

    fun hasSession(): Boolean = cachedWwwProfile() != null || (verifiedProfile && KuaishouSession.hasLiveLogin())

    suspend fun saveWwwProfile(profile: PublicProfile, sessionKey: String): Boolean {
        if (!profile.hasCompleteDetails || sessionKey != wwwProfileSessionKey(KuaishouSession.wwwCookies())) return false
        val record = buildJsonObject {
            put("nickname", JsonPrimitive(profile.nickname))
            put("avatar", JsonPrimitive(profile.avatarUrl))
            profile.id?.let { put("id", JsonPrimitive(it)) }
        }
        return withContext(Dispatchers.IO) {
            preferences.edit().putString(WWW_PROFILE, record.toString()).putString(WWW_PROFILE_SESSION, sessionKey).commit()
        }
    }

    private fun cachedWwwProfile(): PublicProfile? {
        val saved = preferences.getString(WWW_PROFILE, null) ?: return null
        val session = wwwProfileSessionKey(KuaishouSession.wwwCookies()) ?: return null
        if (session != preferences.getString(WWW_PROFILE_SESSION, null)) return null
        val record = decodeProfileJson(saved).value as? JsonObject ?: return null
        return readPublicProfile(record).takeIf { it.hasCompleteDetails && webProfileNickname(it.nickname) != null }
    }

    fun accountUidHint(): String? =
        liveUidHint() ?: KuaishouSession.wwwCookies()["userId"]?.takeUnless { it == "0" }

    fun accountDisplayHint(): String? =
        cachedWwwProfile()?.id ?: displayProfileId(preferences.getString(PROFILE_ID, null)) ?: displayProfileId(accountUidHint())

    fun hasSessionHints(): Boolean =
        KuaishouSession.hasLiveLogin() || KuaishouSession.hasWwwLogin() || accountUidHint() != null

    private fun liveUidHint(): String? =
        KuaishouSession.cookiesAt("${KuaishouLoginSite.LIVE.origin}/")["userId"]?.takeUnless { it == "0" }

    suspend fun verifySession(): Boolean = verifiedOwnerFields().containsKey("uid")

    private suspend fun verifiedOwnerFields(): Map<String, String> {
        val fields = if (KuaishouSession.hasLiveLogin()) fetchLiveProfile(liveUidHint()) else emptyMap()
        verifiedProfile = fields.containsKey("uid")
        if (verifiedProfile) rememberProfileId(fields["publicId"] ?: fields["uid"], accountUidHint())
        Log.i(TAG, "ASSERT wwwLogin=${KuaishouSession.hasWwwLogin()} feed=false profile=$verifiedProfile")
        return fields
    }

    private fun rememberProfileId(id: String?, alias: String?, replace: Boolean = false) {
        val confirmed = accountProfileId(id) ?: accountProfileId(alias)
        if (confirmed == null) {
            if (replace) preferences.edit().remove(PROFILE_ID).remove(PROFILE_ALIAS).apply()
            return
        }
        val current = preferences.getString(PROFILE_ID, null)
        val previousAlias = preferences.getString(PROFILE_ALIAS, null)
        val preferred = displayProfileId(confirmed)
            ?: displayProfileId(current).takeIf { !replace && (confirmed == previousAlias || alias != null && alias == previousAlias) }
            ?: confirmed
        preferences.edit().putString(PROFILE_ID, preferred).putString(PROFILE_ALIAS, accountProfileId(alias)).apply()
    }

    suspend fun clear(preservePublicIdentity: Boolean = false) {
        verifiedProfile = false
        suspendCancellableCoroutine<Unit> { continuation ->
            cookies.removeAllCookies { if (continuation.isActive) continuation.resume(Unit) }
        }
        WebStorage.getInstance().deleteAllData()
        withContext(Dispatchers.IO) {
            cookies.flush()
            val edit = preferences.edit()
            if (preservePublicIdentity) edit.remove(WWW_PROFILE).remove(WWW_PROFILE_SESSION) else edit.clear()
            check(edit.commit()) { "快手账号资料清除失败" }
        }
        Log.i(TAG, "logout wwwLogin=${KuaishouSession.hasWwwLogin()} feed=false profile=false")
    }

    suspend fun profile(): UserProfile {
        cachedWwwProfile()?.let { cached ->
            // The WWW profile renders immediately. Live account verification remains independent.
            return cached.toUserProfile(cached.id.orEmpty())
        }
        val direct = verifiedOwnerFields()
        val remembered = preferences.getString(PROFILE_ID, null)
        val cookieId = accountProfileId(accountUidHint())
        val storedAlias = preferences.getString(PROFILE_ALIAS, null)
        val sameAccount = storedAlias == null || cookieId == null || storedAlias == cookieId ||
            direct["uid"] == storedAlias || direct["publicId"] == remembered
        val accountIds = listOfNotNull(
            direct["publicId"], accountProfileId(direct["uid"]), remembered.takeIf { sameAccount }, cookieId,
            storedAlias.takeIf { sameAccount },
        )
            .distinct().sortedBy { displayProfileId(it) == null }
        val profile = PublicProfile(
            direct["publicId"] ?: displayProfileId(direct["uid"]),
            direct["nickname"],
            direct["avatar"],
        ).let { if (it.hasCompleteDetails && it.id != null || accountIds.isEmpty()) it else fetchPublicProfile(accountIds, it) }
        if (!profile.hasDetails && !verifiedProfile) throw ContentSessionExpiredException()
        val uid = (profile.id ?: accountIds.firstNotNullOfOrNull(::displayProfileId)).orEmpty()
        return profile.toUserProfile(uid)
    }

    private fun PublicProfile.toUserProfile(uid: String) =
        UserProfile(
            nickname = nickname.orEmpty(), uniqueId = uid, secUid = uid,
            avatarUrl = avatarUrl, followerCount = 0, followingCount = 0, totalFavorited = 0,
            likingCount = 0, signature = "", uid = uid,
        )

    private suspend fun fetchPublicProfile(accountIds: List<String>, initial: PublicProfile): PublicProfile {
        var profile = initial
        val matchingIds = accountIds.toSet()
        val accountId = accountIds.first()
        for (origin in listOf(KUAISHOU_LIVE_ORIGIN, KUAISHOU_ORIGIN)) {
            val url = publicProfileUrl(origin, accountId)
            profile = profile.fillMissing(publicProfileRequest(url, origin, "text/html") {
                readPublicProfilePage(it, matchingIds)
            })
            if (profile.hasCompleteDetails && profile.id != null) return profile
        }
        if (profile.hasCompleteDetails) return profile
        val url = "${KUAISHOU_LIVE_ORIGIN}live_api/home/list".toHttpUrl().newBuilder()
            .addQueryParameter("page", "1").addQueryParameter("pageSize", "20").build()
        return profile.fillMissing(publicProfileRequest(url, KUAISHOU_LIVE_ORIGIN, "application/json") {
            readPublicListing(decodeProfileJson(it).value as? JsonObject, matchingIds)
        })
    }

    private suspend fun publicProfileRequest(
        url: HttpUrl,
        referer: String,
        accept: String,
        read: (String) -> PublicProfile,
    ): PublicProfile {
        val request = Request.Builder().url(url)
            .header("User-Agent", KUAISHOU_UA).header("Referer", referer).header("Accept", accept).build()
        var status: Int? = null
        return try {
            execute(request, 4_000L, followRedirects = false) { response ->
                status = response.code
                val result = if (response.isSuccessful) read(response.body?.string().orEmpty()) else PublicProfile()
                Log.i(TAG, "public profile host=${url.host} HTTP=$status nickname=${result.nickname != null} avatar=${result.avatarUrl != null}")
                result
            }
        } catch (error: Exception) {
            if (error !is IOException && error !is IllegalArgumentException) throw error
            Log.w(TAG, "public profile host=${url.host} HTTP=$status error=${error.javaClass.simpleName}")
            PublicProfile()
        }
    }

    private suspend fun fetchLiveProfile(expectedUserId: String?): Map<String, String> {
        val origin = KuaishouLoginSite.LIVE.origin
        if (!hasSessionHints()) return emptyMap()
        val request = Request.Builder().url("$origin/live_api/baseuser/userinfo")
            .header("User-Agent", KUAISHOU_UA)
            .header("Referer", "$origin/")
            .header("Origin", origin)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            execute(request, 4_000L) { response ->
                val decoded = decodeProfileJson(response.body?.string())
                val owner = readLiveOwner(decoded.value, expectedUserId)
                val values = if (response.isSuccessful) owner.fields else emptyMap()
                logProfileKeys("live profile HTTP=${response.code} wwwLogin=${KuaishouSession.hasWwwLogin()} " +
                    "profile=${"uid" in values} ownerFields=${values.keys}", decoded.value as? JsonObject)
                Log.i(TAG, "live profile parse json=${decoded.status} owner=${owner.diagnostic}")
                if (values.isNotEmpty() && owner.publicId != null) values + ("publicId" to owner.publicId) else values
            }
        } catch (error: IOException) {
            Log.w(TAG, "live profile request failed type=${error.javaClass.simpleName}")
            emptyMap()
        }
    }

    private fun logProfileKeys(summary: String, json: JsonObject?) {
        val parts = profileJsonKeys(json).chunked(12).ifEmpty { listOf(emptyList()) }
        for ((index, keys) in parts.withIndex()) {
            Log.i(TAG, "$summary jsonKeysPart=${index + 1}/${parts.size} jsonKeys=$keys")
        }
    }

    private suspend fun awaitQrResult(url: String, qr: QrSession, body: FormBody): JsonObject {
        while (true) {
            val remaining = qr.expireAt - System.currentTimeMillis()
            if (remaining <= 0) throw KuaishouQrExpiredException("登录二维码已过期，请重新出图")
            try {
                return post(url, qr.origin, body, timeoutMs = minOf(remaining, 45_000L))
            } catch (error: RetryableLoginException) {
                delay(minOf(1_000L, remaining))
            }
        }
    }

    private suspend fun post(
        url: String,
        origin: String,
        body: RequestBody,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 20_000L,
    ): JsonObject {
        val builder = Request.Builder().url(url).post(body)
            .header("User-Agent", KUAISHOU_UA)
            .header("Origin", origin)
            .header("Referer", "$origin/")
        headers.forEach { (name, value) -> builder.header(name, value) }
        return execute(builder.build(), timeoutMs, parse = ::parseResponse)
    }

    private val publicClient by lazy { client.newBuilder().followRedirects(false).build() }

    private suspend fun <T> execute(
        request: Request,
        timeoutMs: Long,
        followRedirects: Boolean = true,
        parse: (Response) -> T,
    ): T =
        suspendCancellableCoroutine { continuation ->
            val call = (if (followRedirects) client else publicClient).newCall(request)
            call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(RetryableLoginException("快手登录请求超时或连接失败", e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = response.use {
                        if (!continuation.isActive) return
                        runCatching { parse(it) }
                    }
                    continuation.resumeWith(result)
                }
            })
        }

    private fun parseResponse(response: Response): JsonObject {
        val status = response.code
        if (status == 408 || status == 429 || status >= 500) {
            throw RetryableLoginException("快手登录服务暂不可用（HTTP $status）")
        }
        if (!response.isSuccessful) throw IOException("快手登录请求失败（HTTP $status）")
        val body = response.body?.string().orEmpty()
        if (body.isBlank()) throw RetryableLoginException("快手登录返回空响应")
        val result = Json.parseToJsonElement(body) as? JsonObject
            ?: throw IOException("快手登录返回格式异常")
        val code = result.field("result")?.toIntOrNull()
        if (code != 1 || response.request.url.pathSegments.last() != "scanResult") {
            Log.i(TAG, "${response.request.url.pathSegments.last()} HTTP=$status result=$code")
        }
        when (code) {
            1 -> return result
            707 -> throw KuaishouQrExpiredException("登录二维码已过期，请重新出图")
            100110020 -> throw KuaishouQrExpiredException("扫码票据失效，请重新扫码")
            else -> throw IOException("快手登录失败（$code）${result.field("error_msg").orEmpty()}")
        }
    }

    private fun qrForm(qr: QrSession) = form("qrLoginToken" to qr.token, "qrLoginSignature" to qr.signature)

    private fun form(vararg fields: Pair<String, String>) =
        FormBody.Builder().apply { fields.forEach { (name, value) -> add(name, value) } }.build()

    private fun JsonObject.field(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.required(name: String) =
        field(name)?.takeIf(String::isNotBlank) ?: throw IOException("快手登录响应缺少 $name")

    private class RetryableLoginException(message: String, cause: IOException? = null) : IOException(message, cause)

    private companion object {
        const val TAG = "KuaishouLogin"
        const val IDENTITY = "https://id.kuaishou.com"
        const val QR_BASE = "$IDENTITY/rest/c/infra/ks/qr"
        const val PASS_TOKEN = "$IDENTITY/pass/kuaishou/login/passToken"
        const val IDENTITY_STS = "$IDENTITY/rest/infra/sts"
        const val WWW_STS = "${KUAISHOU_ORIGIN}rest/infra/sts"
        const val PROFILE_ID = "public_profile_id"
        const val PROFILE_ALIAS = "public_profile_alias"
        const val WWW_PROFILE = "www_display_profile"
        const val WWW_PROFILE_SESSION = "www_display_profile_session"
    }
}

internal data class SsoReply(val http: Int, val result: Int?, val token: String?) {
    val accepted: Boolean get() = http in 200..299 && result == 1
}

internal fun readSsoReply(http: Int, body: JsonObject?, sid: String): SsoReply = SsoReply(
    http = http,
    result = (body?.get("result") as? JsonPrimitive)?.contentOrNull?.toIntOrNull(),
    token = body?.let { findSsoToken(it, sid) },
)

private fun findSsoToken(body: JsonObject, sid: String): String? {
    val containers = listOfNotNull(body, body["data"] as? JsonObject)
    val names = listOf("$sid.at", "${sid}_at", "authToken")
    return containers.firstNotNullOfOrNull { container ->
        names.firstNotNullOfOrNull { (container[it] as? JsonPrimitive)?.profileString() }
    }
}

internal fun isOfficialStsUrl(url: HttpUrl): Boolean =
    url.isHttps && url.port == 443 && url.host in setOf("id.kuaishou.com", "www.kuaishou.com") &&
        url.encodedPath == "/rest/infra/sts"

internal suspend fun retryWwwSts(attempt: suspend () -> Boolean) {
    repeat(3) { index ->
        if (index > 0) delay(500)
        if (attempt()) return
    }
}

internal data class ProfileJson(val value: JsonElement?, val status: String)

internal fun decodeProfileJson(body: String?): ProfileJson {
    if (body.isNullOrBlank()) return ProfileJson(null, "empty-body")
    val root = try {
        Json.parseToJsonElement(body)
    } catch (_: IllegalArgumentException) {
        return ProfileJson(null, "invalid-json")
    }
    if (root !is JsonPrimitive || !root.isString) return ProfileJson(root, "decoded")
    return try {
        ProfileJson(Json.parseToJsonElement(root.content), "decoded-string")
    } catch (_: IllegalArgumentException) {
        ProfileJson(null, "invalid-json-string")
    }
}

internal data class LiveOwner(
    val fields: Map<String, String>,
    val diagnostic: String,
    val publicId: String? = null,
)

internal fun readLiveOwner(root: JsonElement?, cookieUid: String?): LiveOwner {
    if (root !is JsonObject) return LiveOwner(emptyMap(), "$=${root.profileType()}")
    val data = root["data"]
    if (data !is JsonObject) return LiveOwner(emptyMap(), "data=${data.profileType()}")
    val owner = data["ownerInfo"]
    if (owner !is JsonObject) return LiveOwner(emptyMap(), "data.ownerInfo=${owner.profileType()}")

    val id = owner["id"].ownerId()
    val originId = owner["originUserId"].ownerId()
    val name = owner["name"].profileString()
    val avatar = owner["avatar"]
    val avatarValue = avatar.profileString() ?: (avatar as? JsonObject)?.get("url").profileString()
    val avatarUrl = profileAvatarUrl(avatarValue)
    val fields = buildMap {
        (id ?: originId)?.let { put("uid", it) }
        name?.let { put("nickname", it) }
        avatarUrl?.let { put("avatar", it) }
    }
    // This is the authenticated self-profile response. The cookie ID may use a different representation.
    val cookieCheck = when (cookieUid) {
        null -> "missing"
        id -> "matches-id"
        originId -> "matches-originUserId"
        else -> "differs"
    }
    return LiveOwner(fields, "path=data.ownerInfo " +
        "id=${owner["id"].profileType()}/${id != null} originUserId=${owner["originUserId"].profileType()}/${originId != null} " +
        "name=${owner["name"].profileType()}/${name != null} avatar=${avatar.profileType()}/${avatarUrl != null} " +
        "cookieUid=$cookieCheck", displayProfileId(id) ?: displayProfileId(originId))
}

private fun JsonElement?.ownerId(): String? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive === JsonNull) return null
    val value = primitive.content.trim()
    if (!primitive.isString && (value.isEmpty() || !value.all { it in '0'..'9' })) return null
    return value.takeIf { it.isNotEmpty() && it != "0" }
}

private fun JsonElement?.profileString(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf(String::isNotEmpty)

private fun JsonElement?.profileType(): String = when (this) {
    null -> "missing"
    JsonNull -> "null"
    is JsonObject -> "object"
    is JsonArray -> "array"
    is JsonPrimitive -> when {
        isString -> "string"
        content == "true" || content == "false" -> "boolean"
        else -> "number"
    }
}

private val profileKeyPattern = Regex("[A-Za-z_][A-Za-z0-9_-]{0,79}")

internal fun profileJsonKeys(value: JsonElement?): List<String> {
    val paths = sortedSetOf<String>()
    fun visit(element: JsonElement?, parent: String) {
        when (element) {
            is JsonObject -> element.forEach { (key, child) ->
                val safeKey = key.takeIf(profileKeyPattern::matches) ?: "<redacted-key>"
                val path = "$parent.$safeKey"
                paths += path
                visit(child, path)
            }
            is JsonArray -> element.forEach { visit(it, "$parent[]") }
            else -> Unit
        }
    }
    visit(value, "$")
    return paths.toList()
}
