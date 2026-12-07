#include "session_cache_recovery.h"

#include <cmath>
#include <limits>

SessionCacheRecovery::SessionCacheRecovery(GstElement* player, GstBus* bus)
    : player_(player ? GST_ELEMENT(gst_object_ref(player)) : nullptr),
      bus_(bus ? GST_BUS(gst_object_ref(bus)) : nullptr) {}

SessionCacheRecovery::~SessionCacheRecovery() {
    restoreBus();
    if (bus_) gst_object_unref(bus_);
    if (player_) gst_object_unref(player_);
}

void SessionCacheRecovery::restoreBus() {
    if (bus_ && busFlushing_) gst_bus_set_flushing(bus_, FALSE);
    busFlushing_ = false;
}

bool SessionCacheRecovery::fail() {
    restoreBus();
    phase_ = Phase::Failed;
    return false;
}

bool SessionCacheRecovery::reached(GstState target) const {
    GstState current = GST_STATE_VOID_PENDING, pending = GST_STATE_VOID_PENDING;
    const auto result = gst_element_get_state(player_, &current, &pending, 0);
    return result != GST_STATE_CHANGE_FAILURE && current == target && pending == GST_STATE_VOID_PENDING;
}

bool SessionCacheRecovery::prepareForReset() {
    if (phase_ != Phase::Idle || !player_ || !bus_) return false;
    if (!busFlushing_) { gst_bus_set_flushing(bus_, TRUE); busFlushing_ = true; }
    return true;
}

bool SessionCacheRecovery::begin(bool wasPrepared) {
    if (!prepareForReset()) return false;
    resetState_ = wasPrepared ? GST_STATE_READY : GST_STATE_NULL;
    // The new graph's messages are enabled before its state changes so its
    // errors remain observable.
    if (gst_element_set_state(player_, resetState_) == GST_STATE_CHANGE_FAILURE) return fail();
    phase_ = Phase::Stopping;
    return true;
}

bool SessionCacheRecovery::startOrdinaryBuffering() {
    if (phase_ != Phase::Stopping || !reached(resetState_)) return false;
    restoreBus();
    guint flags = 0;
    g_object_get(player_, "flags", &flags, nullptr);
    g_object_set(player_, "flags", flags & ~(1u << 7), nullptr); // GstPlayFlags DOWNLOAD
    if (gst_element_set_state(player_, GST_STATE_PAUSED) == GST_STATE_CHANGE_FAILURE) return fail();
    phase_ = Phase::Preparing;
    return true;
}

bool SessionCacheRecovery::seek(gint64 positionMs, double rate, guint32 sequence) {
    if ((phase_ != Phase::Preparing && phase_ != Phase::Seeking) ||
        (phase_ == Phase::Preparing && !reached(GST_STATE_PAUSED))) return false;
    if (positionMs < 0 || positionMs > std::numeric_limits<gint64>::max() / GST_MSECOND ||
        !std::isfinite(rate) || rate <= 0) return fail();
    const auto flags = static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE);
    // Clear any stop left by an earlier segment seek, just as ordinary seek does.
    bool accepted;
    if (sequence == GST_SEQNUM_INVALID) {
        accepted = gst_element_seek(player_, rate, GST_FORMAT_TIME, flags,
            GST_SEEK_TYPE_SET, positionMs * GST_MSECOND, GST_SEEK_TYPE_SET, GST_CLOCK_TIME_NONE);
    } else {
        GstEvent* event = gst_event_new_seek(rate, GST_FORMAT_TIME, flags,
            GST_SEEK_TYPE_SET, positionMs * GST_MSECOND, GST_SEEK_TYPE_SET, GST_CLOCK_TIME_NONE);
        gst_event_set_seqnum(event, sequence);
        accepted = gst_element_send_event(player_, event);
    }
    if (!accepted) return fail();
    phase_ = Phase::Seeking;
    return true;
}

bool SessionCacheRecovery::complete() {
    if (phase_ != Phase::Seeking || !reached(GST_STATE_PAUSED)) return false;
    phase_ = Phase::Complete;
    return true;
}

bool SessionCacheRecovery::externalSeekStarted() {
    if ((phase_ != Phase::Preparing && phase_ != Phase::Seeking) ||
        (phase_ == Phase::Preparing && !reached(GST_STATE_PAUSED))) return false;
    phase_ = Phase::Seeking;
    return true;
}

bool SessionCacheRecovery::handoffToScrub() {
    if (phase_ != Phase::Seeking && (phase_ != Phase::Preparing || !reached(GST_STATE_PAUSED))) return false;
    phase_ = Phase::Complete;
    return true;
}
