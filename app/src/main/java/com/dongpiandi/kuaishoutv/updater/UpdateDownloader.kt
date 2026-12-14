package com.dongpiandi.kuaishoutv.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** 下载 APK 并做完整性/签名校验。 */
object UpdateDownloader {

    const val MAX_APK_BYTES = 300L * 1024 * 1024

    private val client = OkHttpClient.Builder()
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .connectTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun directory(context: Context) = File(context.cacheDir, "app-updates")

    fun cleanup(context: Context) {
        directory(context).listFiles()?.filter { it.isFile }?.forEach { it.delete() }
    }

    suspend fun download(
        context: Context,
        release: AvailableRelease,
        progress: (Long, Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        cleanup(context)
        val dir = directory(context).apply { if (!mkdirs() && !isDirectory) throw IOException("无法创建下载目录") }
        coroutineContext.ensureActive()
        val file = File(dir, "update-${UUID.randomUUID()}.apk")
        try {
            var lastError: Exception? = null
            var done = false
            for (candidate in UpdateEndpoints.candidates(release.apkUrl)) {
                coroutineContext.ensureActive()
                try {
                    downloadFrom(candidate, release, file, progress)
                    done = true
                    break
                } catch (error: Exception) {
                    lastError = error
                    file.delete()
                }
            }
            if (!done) throw lastError ?: IOException("下载失败")
            verify(context, file, release)
            file
        } catch (error: Exception) {
            file.delete()
            throw if (error is IOException) error else IOException("下载安装包失败", error)
        }
    }

    private fun downloadFrom(url: String, release: AvailableRelease, file: File, progress: (Long, Long) -> Unit) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "KuaishouTV-Updater")
            .build()
        val response = client.newCall(request).execute()
        response.use {
            if (!it.isSuccessful) throw IOException("下载失败（HTTP ${it.code}）")
            val body = it.body ?: throw IOException("下载内容为空")
            val total = if (release.size > 0) release.size else body.contentLength()
            progress(0, total)
            body.byteStream().use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var written = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        written += count
                        if (written > MAX_APK_BYTES) throw IOException("安装包过大")
                        output.write(buffer, 0, count)
                        progress(written, total)
                    }
                }
            }
        }
    }

    fun verify(context: Context, file: File, release: AvailableRelease) {
        if (!file.isFile || file.length() != release.size || file.length() > MAX_APK_BYTES) {
            throw IOException("安装包大小不匹配")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        if (!hash.equals(release.sha256, true)) throw IOException("安装包校验失败")

        val manager = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        @Suppress("DEPRECATION")
        val archive = manager.getPackageArchiveInfo(file.absolutePath, flags) ?: throw IOException("安装包无法识别")
        @Suppress("DEPRECATION")
        val installed = manager.getPackageInfo(context.packageName, flags)
        if (archive.packageName != context.packageName ||
            archive.versionCodeLong() != release.versionCode ||
            archive.versionCodeLong() <= installed.versionCodeLong() ||
            archive.applicationInfo?.minSdkVersion?.let { it > Build.VERSION.SDK_INT } == true ||
            signerHashes(archive).isEmpty() || signerHashes(archive) != signerHashes(installed)
        ) throw IOException("安装包与当前应用不匹配")
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.versionCodeLong() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun signerHashes(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return signatures.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}