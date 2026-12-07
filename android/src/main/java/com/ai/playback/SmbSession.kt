package com.ai.playback

import android.content.Context
import com.ai.playback.internal.NativeRuntime
import com.ai.playback.internal.SmbNative
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Credentials stay out of URL and logs. Empty username requests the server's guest/anonymous path. */
class SmbCredentials(val username: String = "", val password: String = "", val domain: String = "") {
    override fun toString(): String = "SmbCredentials(redacted)"
}

/** Relative path inside one share, with credentials held separately from its identity. */
class SmbMediaSource(val host: String, val share: String, val path: String, val credentials: SmbCredentials) {
    override fun toString(): String = "SmbMediaSource(redacted)"
}

data class SmbEntry(val name: String, val directory: Boolean, val sizeBytes: Long, val modifiedEpochSeconds: Long)
class SmbException @JvmOverloads constructor(val code: Int, val ntStatus: Long? = null) :
    IOException("SMB request failed: $code")

/** Owns one share connection. All calls are serialized; cancellation invalidates the session. */
class SmbSession private constructor(handle: Long) : Closeable {
    private val handle = AtomicLong(handle)
    private val mutex = Mutex()

    companion object {
        private val executor = ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS, ArrayBlockingQueue(16),
            { task -> Thread(task, "PlaybackSmb").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())

        suspend fun create(context: Context, host: String, share: String, credentials: SmbCredentials): SmbSession {
            check(BuildConfig.SMB_ENABLED) { "SMB support is not enabled in this SDK build" }
            require(host.isNotBlank() && share.isNotBlank())
            require('\u0000' !in host && '\u0000' !in share && '\u0000' !in credentials.username &&
                '\u0000' !in credentials.password && '\u0000' !in credentials.domain)
            NativeRuntime.initialize(context)
            val id = SmbNative.create(host.utf8(), share.utf8(), credentials.username.utf8(),
                credentials.password.utf8(), credentials.domain.utf8())
            if (id == 0L) throw IOException("Unable to create SMB session")
            return SmbSession(id)
        }
        private fun String.utf8() = toByteArray(Charsets.UTF_8)
    }

    suspend fun connect(): Int = mutex.withLock {
        perform { id ->
            val status = SmbNative.connect(id)
            if (status < 0) throw SmbException(status, SmbNative.lastNtStatus(id).takeIf { it != 0L })
            SmbNative.dialect(id)
        }
    }

    suspend fun list(path: String = ""): List<SmbEntry> = mutex.withLock {
        require('\u0000' !in path)
        perform { id -> parse(SmbNative.list(id, path.utf8(), false)) }
    }

    /** Connect this session to IPC$ before enumerating shares. */
    suspend fun shares(): List<SmbEntry> = mutex.withLock {
        perform { id -> parse(SmbNative.list(id, byteArrayOf(), true)) }
    }

    private fun parse(values: Array<ByteArray>): List<SmbEntry> {
        val status = values.firstOrNull()?.toString(Charsets.UTF_8)?.toIntOrNull()
            ?: throw IOException("Invalid SMB response")
        if (status < 0) throw SmbException(status)
        if ((values.size - 1) % 4 != 0) throw IOException("Invalid SMB response")
        return (1 until values.size step 4).map { index ->
            SmbEntry(values[index].toString(Charsets.UTF_8), values[index + 1].toString(Charsets.UTF_8) == "1",
                values[index + 2].toString(Charsets.UTF_8).toLong(),
                values[index + 3].toString(Charsets.UTF_8).toLong())
        }
    }

    private suspend fun <T> perform(block: (Long) -> T): T = suspendCancellableCoroutine { continuation ->
        val id = handle.get()
        if (id == 0L) {
            continuation.resumeWithException(IOException("SMB session closed"))
            return@suspendCancellableCoroutine
        }
        continuation.invokeOnCancellation { SmbNative.cancel(id) }
        try {
            executor.execute {
                try { continuation.resume(block(id)) }
                catch (error: Exception) { continuation.resumeWithException(error) }
            }
        } catch (error: Exception) { continuation.resumeWithException(error) }
    }

    override fun close() {
        val id = handle.getAndSet(0)
        if (id != 0L) SmbNative.close(id)
    }
}
