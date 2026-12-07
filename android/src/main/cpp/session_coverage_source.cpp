#include "session_coverage_source.h"

SessionCoverageSignal::SessionCoverageSignal(GMainContext* context) : context_(g_main_context_ref(context)) {}
SessionCoverageSignal::~SessionCoverageSignal() { g_main_context_unref(context_); }
void SessionCoverageSignal::notify() noexcept {
    if (!pending_.exchange(true)) g_main_context_wakeup(context_);
}

namespace {
struct CoverageSource { GSource source; SessionCoverageSignal* signal; };
gboolean prepare(GSource* source, gint* timeout) {
    *timeout = -1;
    return reinterpret_cast<CoverageSource*>(source)->signal->pending();
}
gboolean check(GSource* source) { return reinterpret_cast<CoverageSource*>(source)->signal->pending(); }
gboolean dispatch(GSource* source, GSourceFunc callback, gpointer data) {
    reinterpret_cast<CoverageSource*>(source)->signal->consume();
    return callback ? callback(data) : G_SOURCE_REMOVE;
}
GSourceFuncs funcs = {prepare, check, dispatch, nullptr, nullptr, nullptr};
}

GSource* playback_coverage_source(SessionCoverageSignal* signal, GMainContext* context,
                                  GSourceFunc callback, gpointer data) {
    if (!signal || !context || !callback) return nullptr;
    auto* source = reinterpret_cast<CoverageSource*>(g_source_new(&funcs, sizeof(CoverageSource)));
    if (!source) return nullptr;
    source->signal = signal;
    g_source_set_callback(&source->source, callback, data, nullptr);
    if (!g_source_attach(&source->source, context)) { g_source_unref(&source->source); return nullptr; }
    return &source->source;
}
