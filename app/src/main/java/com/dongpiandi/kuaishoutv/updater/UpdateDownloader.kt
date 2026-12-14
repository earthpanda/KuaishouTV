package com.dongpiandi.kuaishoutv.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
            val urls = UpdateEndpoints.downloadCandidates(release.apkUrl)
            val size = release.size
            // 分块并行下载：国内镜像单连接带宽很低，多连接能明显提速
            val parts = if (size >= 4L * 1024 * 1024) 4 else 1
            val chunk = (size + parts - 1) / parts
            val written = java.util.concurrent.atomic.AtomicLong(0)
            val raf = java.io.RandomAccessFile(file, "rw")
            raf.setLength(size)
            try {
                coroutineScope {
                    (0 until parts).map { index ->
                        async(Dispatchers.IO) {
                            val from = index * chunk
                            val to = minOf(from + chunk, size) - 1
                            if (from > to) return@async
                            var attempt = 0
                            var lastError: Exception? = null
                            while (attempt < urls.size) {
                                val url = urls[attempt % urls.size]
                                try {
                                    fetchRange(url, file, raf, from, to, release.size) { delta ->
                                        val now = written.addAndGet(delta)
                                        progress(now, release.size)
                                    }
                                    return@async
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    lastError = error
                                    attempt++
                                }
                            }
                            throw lastError ?: IOException("分块下载失败")
                        }
                    }.awaitAll()
                }
            } finally {
                raf.close()
            }
            verify(context, file, release)
            file
        } catch (error: Exception) {
            file.delete()
            throw if (error is IOException) error else IOException("下载安装包失败", error)
        }
    }

    /** 下载单个区间并写入指定偏移；服务端不支持 Range 时回退整包下载。 */
    private fun fetchRange(
        url: String,
        file: File,
        raf: java.io.RandomAccessFile,
        from: Long,
        to: Long,
        total: Long,
        onBytes: (Long) -> Unit,
    ) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "KuaishouTV-Updater")
            .header("Range", "bytes=$from-$to")
            .build()
        val response = client.newCall(request).execute()
        response.use {
            if (it.code != 206) {
                // 不支持分块：整包下载后直接返回（由外层校验）
                if (it.code == 200) {
                    it.body?.byteStream()?.use { input ->
                        file.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                    }
                    return
                }
                throw IOException("HTTP ${it.code}")
            }
            val body = it.body ?: throw IOException("empty body")
            val buffer = ByteArray(64 * 1024)
            var position = from
            body.byteStream().use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    synchronized(raf) {
                        raf.seek(position)
                        raf.write(buffer, 0, count)
                    }
                    position += count
                    onBytes(count.toLong())
                }
            }
            if (position != to + 1) throw IOException("分块长度不匹配")
        }
    }

    private fun downloadFrom(url: String, release: AvailableRelease, file: File, progress: (Long, Long) -> Unit) {
        val startedAt = System.currentTimeMillis()
        var received = 0L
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
                        received += count
                        if (written > MAX_APK_BYTES) throw IOException("安装包过大")
                        output.write(buffer, 0, count)
                        progress(written, total)
                        // 低速自动切换：跑了 6 秒仍低于 120 KB/s 就换下一个线路
                        val elapsed = System.currentTimeMillis() - startedAt
                        if (elapsed > 6_000 && received * 1000 / elapsed < 120 * 1024 &&
                            written < total - 512 * 1024
                        ) {
                            throw IOException("当前线路过慢，切换下一个")
                        }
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