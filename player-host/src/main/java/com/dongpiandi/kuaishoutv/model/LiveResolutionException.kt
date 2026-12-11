package com.dongpiandi.kuaishoutv.model

import java.io.IOException

enum class LiveFailureKind { NO_CANDIDATES, OFFLINE, NETWORK, PLAYBACK }

class LiveResolutionException(
    val kind: LiveFailureKind,
    val httpCode: Int? = null,
    val roomRefreshFailed: Boolean = false,
    cause: Throwable? = null,
) : IOException(kind.name, cause)
