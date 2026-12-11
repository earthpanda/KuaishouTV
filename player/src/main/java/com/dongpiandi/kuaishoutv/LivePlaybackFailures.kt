package com.dongpiandi.kuaishoutv

import com.dongpiandi.kuaishoutv.model.LiveFailureKind

internal class LivePlaybackFailures {
    private var consecutive = 0
    private var consecutiveRefreshFailures = 0

    fun record(kind: LiveFailureKind, roomRefreshFailed: Boolean): State {
        consecutive++
        consecutiveRefreshFailures = if (roomRefreshFailed) consecutiveRefreshFailures + 1 else 0
        return State(
            kind = if (consecutiveRefreshFailures >= 3) LiveFailureKind.NETWORK else kind,
            consecutive = consecutive,
        )
    }

    fun onFrame() {
        consecutive = 0
        consecutiveRefreshFailures = 0
    }

    data class State(val kind: LiveFailureKind, val consecutive: Int) {
        val categoryUnavailable: Boolean get() = consecutive >= 3
    }
}
