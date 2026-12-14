package com.dongpiandi.kuaishoutv.updater

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 一个可用的新版本（对应 update.json 内容）。 */
data class AvailableRelease(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val size: Long,
)

/**
 * 读取 GitHub Release 里随包发布的 update.json。
 * 约定地址：https://github.com/{repository}/releases/latest/download/update.json
 */
object ReleaseSource {

    const val REPOSITORY = "earthpanda/KuaishouTV"

    private const val MAX_MANIFEST_BYTES = 32 * 1024
    private val repositoryPattern = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}/[A-Za-z0-9][A-Za-z0-9_.-]{0,99}")
    private val client = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()

    suspend fun check(repository: String = REPOSITORY, currentCode: Long): AvailableRelease? {
        require(repositoryPattern.matches(repository)) { "仓库配置无效" }
        val manifestUrl = "https://github.com/$repository/releases/latest/download/update.json"
        var lastError: Exception? = null
        for (candidate in UpdateEndpoints.candidates(manifestUrl)) {
            try {
                val raw = fetch(candidate, repository) ?: return null
                return parse(repository, currentCode, JSONObject(raw))
            } catch (error: Exception) {
                lastError = error
            }
        }
        throw lastError ?: IOException("更新信息获取失败")
    }

    private suspend fun fetch(url: String, repository: String): String? =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder().url(url).header("User-Agent", "KuaishouTV-Updater").build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: okhttp3.Response) {
                    try {
                        val body = response.use {
                            if (it.code == 404) return@use null
                            if (!it.isSuccessful) throw IOException("更新信息请求失败（HTTP ${it.code}）")
                            val payload = it.body ?: throw IOException("更新信息为空")
                            if (payload.contentLength() > MAX_MANIFEST_BYTES) throw IOException("更新信息过大")
                            payload.string()
                        }
                        if (continuation.isActive) continuation.resume(body)
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            })
        }

    internal fun parse(repository: String, currentCode: Long, manifest: JSONObject): AvailableRelease? {
        require(repositoryPattern.matches(repository)) { "仓库配置无效" }
        if (manifest.optInt("schemaVersion", 0) != 1) throw IOException("更新信息版本不受支持")
        val versionCode = manifest.optLong("versionCode", 0)
        if (versionCode <= 0) throw IOException("更新版本号无效")
        if (versionCode <= currentCode) return null
        val versionName = manifest.optString("versionName", "").trim()
        if (versionName.isEmpty() || versionName.length > 64) throw IOException("更新版本名称无效")
        val url = manifest.optString("apkUrl", "").toHttpUrlOrNull() ?: throw IOException("安装包地址无效")
        val pieces = url.pathSegments
        val repo = repository.split('/')
        if (url.scheme != "https" || url.host != "github.com" || pieces.size != 6 ||
            !pieces[0].equals(repo[0], true) || !pieces[1].equals(repo[1], true) ||
            pieces[2] != "releases" || pieces[3] != "download" ||
            !pieces[5].endsWith(".apk", ignoreCase = true) || url.query != null || url.fragment != null
        ) throw IOException("安装包地址无效")
        val hash = manifest.optString("sha256", "")
        if (!hash.matches(Regex("[0-9a-fA-F]{64}"))) throw IOException("安装包校验值无效")
        val size = manifest.optLong("size", 0)
        if (size !in 1..UpdateDownloader.MAX_APK_BYTES) throw IOException("安装包大小无效")
        return AvailableRelease(versionCode, versionName, url.toString(), hash.lowercase(), size)
    }
}