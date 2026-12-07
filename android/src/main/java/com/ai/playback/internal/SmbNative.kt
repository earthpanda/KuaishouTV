package com.ai.playback.internal

internal object SmbNative {
    external fun create(host: ByteArray, share: ByteArray, user: ByteArray, password: ByteArray, domain: ByteArray): Long
    external fun connect(handle: Long): Int
    external fun dialect(handle: Long): Int
    external fun lastNtStatus(handle: Long): Long
    external fun list(handle: Long, path: ByteArray, shares: Boolean): Array<ByteArray>
    external fun cancel(handle: Long)
    external fun close(handle: Long)
}
