#include "session_media_index.h"
#include "session_qtdemux_index.h"
#include "session_avc_access_unit.h"
#include "session_access_index.h"
#include "session_cached_avc_scanner.h"
#include "session_aac_config.h"
#include <algorithm>
#include <limits>
#include <new>
#include <pthread.h>
#include <cstdlib>

namespace {
using Owner = std::shared_ptr<SessionMediaIndex>;
constexpr size_t kMaxIndexSamples = 400000;
constexpr size_t kMaxPendingAccess = 512;
constexpr size_t kMaxAccessUnitBytes = 2 * 1024 * 1024;
// The indexed MP4 path is pull-based. qtdemux_activate_segment backs up two
// packets for non-raw AAC before sending the requested sample to the decoder.
constexpr size_t kAacLeadInPackets = 2;
void releaseOwner(gpointer data) { delete static_cast<Owner*>(data); }
void releaseClosure(gpointer data, GClosure*) { releaseOwner(data); }
}

struct SessionMediaIndex::AvcProbe {
    Owner owner;
    GstSegment segment;
    bool hasSegment = false;
    GstCaps* caps = nullptr;
    explicit AvcProbe(Owner self) : owner(std::move(self)) { gst_segment_init(&segment, GST_FORMAT_TIME); }
    ~AvcProbe() { if (caps) gst_caps_unref(caps); }
};
struct SessionMediaIndex::IndexBuilder {
    std::vector<SessionTimelineMap::Sample> video;
    std::vector<SessionTimelineMap::Sample> audio;
};
struct SessionMediaIndex::AudioProbe {
    Owner owner;
    GstCaps* caps = nullptr;
    explicit AudioProbe(Owner self) : owner(std::move(self)) {}
    ~AudioProbe() { if (caps) gst_caps_unref(caps); }
};

void SessionMediaIndex::releaseAvcProbe(gpointer data) { delete static_cast<AvcProbe*>(data); }
void SessionMediaIndex::releaseAudioProbe(gpointer data) { delete static_cast<AudioProbe*>(data); }

SessionMediaIndex::SessionMediaIndex()
    : writes_(
#ifdef PLAYBACK_DIAGNOSTICS
              std::getenv("PLAYBACK_TEST_INDEX_OVERFLOW") ? 128 * 1024 :
#endif
              4 * 1024 * 1024,
              1024, 64 * 1024) {}

void SessionMediaIndex::attach(GstElement* demux) {
    auto* owner = new (std::nothrow) Owner(shared_from_this());
    if (!owner) { std::lock_guard<std::mutex> lock(mutex_); status_ = Status::Unsupported; return; }
    g_signal_connect_data(demux, "pad-added", G_CALLBACK(padAdded), owner, releaseClosure,
                          static_cast<GConnectFlags>(0));
}

void SessionMediaIndex::onCacheWrite(uint64_t offset, const void* data, size_t size) noexcept {
    if (!data || !size || !acceptingWrites_ || configInvalidated_) return;
    if (writes_.push(offset, data, size) != SessionCacheWriteQueue::Result::Stored) return;
    try {
        std::lock_guard<std::mutex> lock(mutex_);
        if (stopping_ || configInvalidated_) return;
        requested_ = true;
        wake_.notify_one();
    } catch (...) { /* The periodic request may still consume queued bytes. */ }
}

void SessionMediaIndex::invalidateConfig() {
    configInvalidated_ = true;
    // Unsupported or changed formats cannot publish this index. Release any
    // queued source copies immediately even if no worker was ever started.
    writes_.close();
    {
        std::lock_guard<std::mutex> lock(mutex_);
        requested_ = true;
    }
    wake_.notify_one();
}

void SessionMediaIndex::droppedWrites(uint64_t& count, uint64_t& bytes, uint64_t& oversized,
                                      uint64_t& full, uint64_t& allocation) const noexcept {
    const auto stats = writes_.stats();
    count = stats.count; bytes = stats.bytes; oversized = stats.oversized;
    full = stats.full; allocation = stats.allocation;
}

SessionMediaIndex::~SessionMediaIndex() {
    acceptingWrites_ = false;
    stopRequested_ = true;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        stopping_ = true;
        wake_.notify_one();
    }
    if (worker_.joinable()) worker_.join();
}

void SessionMediaIndex::requestProjection(const std::shared_ptr<SessionCacheCoordinator>& cache) {
    if (!cache) return;
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock() || status_ != Status::Ready || stopping_ || configInvalidated_ || !audioSupported_) return;
    cache_ = cache;
    if (!worker_.joinable()) worker_ = std::thread(&SessionMediaIndex::project, this);
    requested_ = true;
    wake_.notify_one();
}

bool SessionMediaIndex::projection(Projection& result) const {
    if (configInvalidated_ || !audioSupported_) return false;
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock() || !hasProjection_ || configInvalidated_ || !audioSupported_) return false;
    result = projection_;
    return true;
}

void SessionMediaIndex::project() {
    pthread_setname_np(pthread_self(), "playback-index");
    std::unique_ptr<SessionAccessIndex> candidates;
    std::unique_ptr<SessionCachedAvcScanner> scanner;
    std::vector<uint8_t> backfillScanned;
    size_t backfillCursor = 0;
    for (;;) {
        std::shared_ptr<SessionCacheCoordinator> cache;
        std::vector<AccessObservation> observed;
        std::deque<SessionCacheWriteQueue::Block> writes;
        unsigned width = 0;
        uint64_t candidateToken = 0;
        int64_t candidatePosition = 0;
        size_t candidateSlot = candidates_.size();
        {
            std::unique_lock<std::mutex> lock(mutex_);
            wake_.wait(lock, [this] { return stopping_ || requested_ || configInvalidated_; });
            if (stopping_ || configInvalidated_) {
                writes_.close();
                return;
            }
            requested_ = false;
            cache = cache_;
            observed.swap(pendingAccess_);
            width = nalWidth_;
            for (size_t i = 0; i < candidates_.size(); ++i) {
                auto& slot = candidates_[i];
                if (slot.queued && slot.active.load(std::memory_order_acquire) != slot.token)
                    slot.queued = false;
                if (slot.queued && (candidateSlot == candidates_.size() || slot.token < candidateToken)) {
                    candidateSlot = i;
                    candidateToken = slot.token;
                    candidatePosition = slot.position;
                }
            }
            if (candidateSlot != candidates_.size()) {
                candidates_[candidateSlot].queued = false;
                for (const auto& slot : candidates_) if (slot.queued) requested_ = true;
#ifdef PLAYBACK_DIAGNOSTICS
                if (testCandidateHold_) {
                    testCandidateHeld_ = true;
                    wake_.wait(lock, [this] { return stopping_ || configInvalidated_ || !testCandidateHold_; });
                    testCandidateHeld_ = false;
                    if (stopping_ || configInvalidated_) return;
                }
#endif
            }
            if (width) {
                writes_.drain(writes);
            }
#ifdef PLAYBACK_DIAGNOSTICS
            if (std::getenv("PLAYBACK_TEST_PROJECTION_HOLD") && !projectionHoldReleased_) {
                projectionHeld_ = true;
                wake_.wait(lock, [this] { return stopping_ || configInvalidated_ || projectionHoldReleased_; });
                projectionHeld_ = false;
                if (stopping_ || configInvalidated_) return;
            }
#endif
        }
        if (candidateToken) {
            SessionTimelineMap::Candidate candidate;
            bool available = false;
            try {
                if (!stopRequested_ && !configInvalidated_ &&
                    candidates_[candidateSlot].active.load(std::memory_order_acquire) == candidateToken)
                    available = SessionTimelineMap::candidateDependencies(video_, &audio_,
                        kAacLeadInPackets, candidatePosition, candidate);
            } catch (...) { available = false; }
            std::lock_guard<std::mutex> lock(mutex_);
            auto& slot = candidates_[candidateSlot];
            if (!stopping_ && !configInvalidated_ &&
                slot.active.load(std::memory_order_acquire) == candidateToken && candidateToken == slot.token) {
                slot.result = available ? std::move(candidate) : SessionTimelineMap::Candidate{};
                slot.status = available ? CandidateStatus::Ready : CandidateStatus::Unavailable;
            }
        }
        try {
            if (configInvalidated_) continue;
            if (!candidates) candidates = std::make_unique<SessionAccessIndex>(video_);
            std::vector<size_t> cachedIdrs;
            if (width && !scanner)
                scanner = std::make_unique<SessionCachedAvcScanner>(video_, audio_, width, kMaxAccessUnitBytes);
            if (scanner && scanner->valid())
                for (const auto& block : writes)
                    scanner->consume(block.offset, block.bytes.data(), block.bytes.size(), cachedIdrs);
            if (!observed.empty() || !cachedIdrs.empty()) {
                std::lock_guard<std::mutex> lock(mutex_);
                for (const size_t index : cachedIdrs) {
                    if (index < confirmedAccess_.size() && !confirmedAccess_[index] &&
                        accessRevision_ != std::numeric_limits<uint64_t>::max()) {
                        confirmedAccess_[index] = 1;
                        ++accessRevision_;
                    }
                }
                for (const auto& item : observed) {
                    size_t index = 0;
                    if (!candidates->uniqueSync(item.startNs, item.size, index)) continue;
                    if (!confirmedAccess_[index] && accessRevision_ != std::numeric_limits<uint64_t>::max()) {
                        confirmedAccess_[index] = 1;
                        ++accessRevision_;
                    }
                }
            }
            Projection next;
            if (!cache || !cache->trySnapshot(next.bytes) || next.bytes.ranges.size() > 4096) continue;
            std::vector<uint8_t> confirmed;
            const bool needsBackfill = writes_.stats().count != 0;
            {
                std::lock_guard<std::mutex> lock(mutex_);
                next.accessRevision = accessRevision_;
                if (!needsBackfill && hasProjection_ && projection_.bytes.revision == next.bytes.revision &&
                    projection_.accessRevision == next.accessRevision) continue;
                confirmed = confirmedAccess_;
            }
            // Observations can be dropped under backpressure or arrive before
            // the media index. Revisit a bounded number of fully cached sync
            // samples without waiting for disk or for cache locks. Unsupported
            // or cold reads stay unknown; a later tick may observe them.
            bool backfillEnabled = true;
#ifdef PLAYBACK_DIAGNOSTICS
            backfillEnabled = !std::getenv("PLAYBACK_TEST_BACKFILL_DISABLED");
#endif
            if (needsBackfill && scanner && scanner->valid() && backfillEnabled) {
                const auto& access = scanner->candidates();
                if (backfillScanned.empty()) backfillScanned.resize(confirmed.size());
                size_t examined = 0, attempted = 0;
                while (!access.empty() && examined < std::min<size_t>(access.size(), 128) && attempted < 2 &&
                       !stopRequested_ && !configInvalidated_) {
                    const auto& item = access[backfillCursor];
                    backfillCursor = (backfillCursor + 1) % access.size();
                    ++examined;
                    if (item.index >= confirmed.size() || confirmed[item.index] || backfillScanned[item.index]) continue;
                    const auto after = std::upper_bound(next.bytes.ranges.begin(), next.bytes.ranges.end(), item.start,
                        [](uint64_t position, const SessionByteCache::Range& range) { return position < range.start; });
                    if (after == next.bytes.ranges.begin()) continue;
                    const auto& resident = *std::prev(after);
                    if (resident.start > item.start || resident.end < item.end) continue;
                    ++attempted;
                    std::vector<uint8_t> sample(static_cast<size_t>(item.end - item.start));
                    size_t done = 0;
                    while (done < sample.size() && !stopRequested_ && !configInvalidated_) {
                        const size_t count = std::min<size_t>(64 * 1024, sample.size() - done);
                        if (!cache->tryReadResident(item.start + done, sample.data() + done, count)) break;
                        done += count;
                    }
                    if (done == sample.size()) {
                        backfillScanned[item.index] = 1;
                        if (SessionAvcAccessUnit::classify(sample.data(), sample.size(), width) !=
                            SessionAvcAccessUnit::Result::Idr) continue;
                        std::lock_guard<std::mutex> lock(mutex_);
                        if (!stopping_ && !configInvalidated_ && !confirmedAccess_[item.index] &&
                            accessRevision_ != std::numeric_limits<uint64_t>::max()) {
                            confirmedAccess_[item.index] = confirmed[item.index] = 1;
                            ++accessRevision_;
                        }
                    }
                }
            }
            {
                std::lock_guard<std::mutex> lock(mutex_);
                next.accessRevision = accessRevision_;
                if (hasProjection_ && projection_.bytes.revision == next.bytes.revision &&
                    projection_.accessRevision == next.accessRevision) continue;
            }
            std::vector<SessionTimelineMap::ByteRange> ranges;
            ranges.reserve(next.bytes.ranges.size());
            for (const auto& range : next.bytes.ranges) ranges.push_back({range.start, range.end});
            auto evidence = std::make_shared<std::vector<SessionTimelineMap::Evidence>>();
            next.ranges = SessionTimelineMap::calculate(video_, &audio_, kAacLeadInPackets, ranges, &confirmed,
                                                       &next.initialPlaybackRanges, &next.continuationPlaybackRanges,
                                                       evidence.get());
            next.rangeEvidence = std::move(evidence);
            if (next.ranges.size() > 256 || next.initialPlaybackRanges.size() > 256 ||
                next.continuationPlaybackRanges.size() > 256) continue;
            // A writer may evict part of this snapshot during calculation. The
            // playback gate still checks the complete snapshot before use;
            // public ranges independently revalidate their byte evidence.
            std::lock_guard<std::mutex> lock(mutex_);
            if (!stopping_ && !configInvalidated_ && cache_ == cache) {
                projection_ = std::move(next);
                hasProjection_ = true;
            }
        } catch (...) {
            std::lock_guard<std::mutex> lock(mutex_);
            hasProjection_ = false;
        }
    }
}

void SessionMediaIndex::padAdded(GstElement*, GstPad* pad, gpointer data) {
    auto* owner = new (std::nothrow) Owner(*static_cast<Owner*>(data));
    if (!owner) return;
    if (!gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_BUFFER, buffer, owner, releaseOwner)) releaseOwner(owner);
    auto* avc = new (std::nothrow) AvcProbe(*static_cast<Owner*>(data));
    if (!avc) return;
    if (!gst_pad_add_probe(pad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER |
            GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM), observeAvc, avc, releaseAvcProbe)) releaseAvcProbe(avc);
    auto* audio = new (std::nothrow) AudioProbe(*static_cast<Owner*>(data));
    if (!audio) return;
    if (!gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM, observeAudio, audio, releaseAudioProbe)) releaseAudioProbe(audio);
}

GstPadProbeReturn SessionMediaIndex::observeAudio(GstPad*, GstPadProbeInfo* info, gpointer data) {
    auto& probe = *static_cast<AudioProbe*>(data);
    GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
    if (!event || GST_EVENT_TYPE(event) != GST_EVENT_CAPS) return GST_PAD_PROBE_OK;
    GstCaps* caps = nullptr;
    gst_event_parse_caps(event, &caps);
    const GstStructure* structure = caps && !gst_caps_is_empty(caps) ? gst_caps_get_structure(caps, 0) : nullptr;
    if (!structure) return GST_PAD_PROBE_OK;
    const char* name = gst_structure_get_name(structure);
    if (!g_str_has_prefix(name, "audio/")) return GST_PAD_PROBE_REMOVE;
    if (probe.caps) {
        if (!gst_caps_is_equal(probe.caps, caps)) probe.owner->invalidateConfig();
        return GST_PAD_PROBE_OK;
    }
    probe.caps = gst_caps_ref(caps);
    int mpegVersion = 0, rate = 0, capsChannels = 0;
    const char* format = gst_structure_get_string(structure, "stream-format");
    const GValue* value = gst_structure_get_value(structure, "codec_data");
    GstBuffer* config = value && GST_VALUE_HOLDS_BUFFER(value) ? gst_value_get_buffer(value) : nullptr;
    GstMapInfo map{};
    unsigned channels = 0;
    bool supported = false;
    if (gst_structure_has_name(structure, "audio/mpeg") &&
        gst_structure_get_int(structure, "mpegversion", &mpegVersion) && mpegVersion == 4 &&
        gst_structure_get_int(structure, "rate", &rate) && rate == 48000 &&
        gst_structure_get_int(structure, "channels", &capsChannels) &&
        format && g_str_equal(format, "raw") && config && gst_buffer_map(config, &map, GST_MAP_READ)) {
        supported = SessionAacConfig::supported(map.data, map.size, channels) &&
                    channels == static_cast<unsigned>(capsChannels);
        gst_buffer_unmap(config, &map);
    }
    if (supported) probe.owner->audioSupported_ = true;
    else probe.owner->invalidateConfig();
    return GST_PAD_PROBE_OK;
}

GstPadProbeReturn SessionMediaIndex::observeAvc(GstPad* pad, GstPadProbeInfo* info, gpointer data) {
    auto& probe = *static_cast<AvcProbe*>(data);
    if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM) {
        GstEvent* event = GST_PAD_PROBE_INFO_EVENT(info);
        if (GST_EVENT_TYPE(event) == GST_EVENT_SEGMENT) {
            const GstSegment* segment = nullptr;
            gst_event_parse_segment(event, &segment);
            probe.hasSegment = segment && segment->format == GST_FORMAT_TIME;
            if (probe.hasSegment) gst_segment_copy_into(segment, &probe.segment);
        } else if (GST_EVENT_TYPE(event) == GST_EVENT_CAPS) {
            GstCaps* caps = nullptr;
            gst_event_parse_caps(event, &caps);
            const GstStructure* structure = caps && !gst_caps_is_empty(caps) ? gst_caps_get_structure(caps, 0) : nullptr;
            if (structure && gst_structure_has_name(structure, "video/x-h264")) {
                if (probe.caps && !gst_caps_is_equal(probe.caps, caps)) {
                    probe.owner->invalidateConfig();
                }
                if (!probe.caps) probe.caps = gst_caps_ref(caps);
            } else if (probe.caps) {
                probe.owner->invalidateConfig();
            }
        }
        return GST_PAD_PROBE_OK;
    }
    GstBuffer* buffer = GST_PAD_PROBE_INFO_BUFFER(info);
    if (!buffer || GST_BUFFER_FLAG_IS_SET(buffer, GST_BUFFER_FLAG_DELTA_UNIT)) return GST_PAD_PROBE_OK;
    GstCaps* caps = gst_pad_get_current_caps(pad);
    if (!caps || gst_caps_is_empty(caps)) { if (caps) gst_caps_unref(caps); return GST_PAD_PROBE_OK; }
    const GstStructure* structure = gst_caps_get_structure(caps, 0);
    if (!structure || !gst_structure_has_name(structure, "video/x-h264")) {
        gst_caps_unref(caps); return GST_PAD_PROBE_REMOVE;
    }
    const char* format = gst_structure_get_string(structure, "stream-format");
    const GValue* value = gst_structure_get_value(structure, "codec_data");
    GstBuffer* config = value && GST_VALUE_HOLDS_BUFFER(value) ? gst_value_get_buffer(value) : nullptr;
    GstMapInfo configMap{};
    unsigned width = 0;
    if (format && g_str_equal(format, "avc") && config && gst_buffer_map(config, &configMap, GST_MAP_READ)) {
        width = SessionAvcAccessUnit::nalLengthBytes(configMap.data, configMap.size);
        gst_buffer_unmap(config, &configMap);
    }
    gst_caps_unref(caps);
    if (width) {
        auto& self = *probe.owner;
        std::unique_lock<std::mutex> lock(self.mutex_, std::try_to_lock);
        if (lock.owns_lock() && !self.stopping_ && !self.configInvalidated_) {
            if (self.nalWidth_ && self.nalWidth_ != width) {
                self.configInvalidated_ = true; self.requested_ = true; self.wake_.notify_one();
            }
            else if (!self.nalWidth_) { self.nalWidth_ = width; self.requested_ = true; self.wake_.notify_one(); }
        }
    }
    // Isolated test mode proves cached-source observation independently of
    // access units that have already passed through the demuxer.
#ifdef PLAYBACK_DIAGNOSTICS
    if (std::getenv("PLAYBACK_TEST_CACHE_ONLY_ACCESS")) return GST_PAD_PROBE_OK;
#endif
    const guint64 pts = GST_BUFFER_PTS(buffer);
    const guint64 streamTime = probe.hasSegment && pts != GST_CLOCK_TIME_NONE ?
        gst_segment_to_stream_time(&probe.segment, GST_FORMAT_TIME, pts) : GST_CLOCK_TIME_NONE;
    const size_t size = gst_buffer_get_size(buffer);
    if (!width || streamTime == GST_CLOCK_TIME_NONE || streamTime > G_MAXINT64 ||
        !size || size > kMaxAccessUnitBytes) return GST_PAD_PROBE_OK;
    GstMapInfo map{};
    if (!gst_buffer_map(buffer, &map, GST_MAP_READ)) return GST_PAD_PROBE_OK;
    const auto result = SessionAvcAccessUnit::classify(map.data, map.size, width);
    gst_buffer_unmap(buffer, &map);
    if (result != SessionAvcAccessUnit::Result::Idr) return GST_PAD_PROBE_OK;
    auto& self = *probe.owner;
    std::unique_lock<std::mutex> lock(self.mutex_, std::try_to_lock);
    if (!lock.owns_lock() || self.stopping_ || self.configInvalidated_ || self.status_ != Status::Ready ||
        self.pendingAccess_.size() >= kMaxPendingAccess) return GST_PAD_PROBE_OK;
    try {
        self.pendingAccess_.push_back({static_cast<int64_t>(streamTime), static_cast<uint32_t>(size)});
        self.requested_ = true;
        self.wake_.notify_one();
    } catch (...) { /* Missing evidence stays unknown. */ }
    return GST_PAD_PROBE_OK;
}

gboolean SessionMediaIndex::sample(gpointer data, gchar kind, guint64 offset, guint32 size,
                                    gint64 start, gint64 end, gboolean key) {
    auto* builder = static_cast<IndexBuilder*>(data);
    if (builder->video.size() + builder->audio.size() >= kMaxIndexSamples) return FALSE;
    try {
        auto& track = kind == 'V' ? builder->video : builder->audio;
        track.push_back({offset, size, start, end, key != FALSE});
        return TRUE;
    } catch (...) { return FALSE; }
}

GstPadProbeReturn SessionMediaIndex::buffer(GstPad* pad, GstPadProbeInfo*, gpointer data) {
    auto self = *static_cast<Owner*>(data);
    if (self->started_.exchange(true)) return GST_PAD_PROBE_REMOVE;
    auto* demux = gst_pad_get_parent_element(pad);
    IndexBuilder builder;
    const bool ok = demux && playback_session_qtdemux_index(demux, sample, &builder);
    if (demux) gst_object_unref(demux);
    std::vector<uint8_t> confirmed;
    bool allocated = false;
    if (ok) {
        try { confirmed.assign(builder.video.size(), 0); allocated = true; }
        catch (...) { /* Unsupported if the full index cannot be retained. */ }
    }
    std::lock_guard<std::mutex> lock(self->mutex_);
    if (self->stopping_) return GST_PAD_PROBE_REMOVE;
    if (ok && allocated) {
        self->video_ = std::move(builder.video);
        self->audio_ = std::move(builder.audio);
        self->confirmedAccess_ = std::move(confirmed);
        self->status_ = Status::Ready;
    }
    else {
        self->video_.clear(); self->audio_.clear();
        self->status_ = Status::Unsupported;
    }
    return GST_PAD_PROBE_REMOVE;
}

SessionMediaIndex::Status SessionMediaIndex::status(size_t& video, size_t& audio) const {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) { video = audio = 0; return Status::Pending; }
    video = video_.size(); audio = audio_.size();
    return status_;
}

SessionMediaIndex::CandidateStatus SessionMediaIndex::prepareCandidate(int64_t positionNs, uint64_t& token) {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return CandidateStatus::Busy;
    if (positionNs < 0 || stopping_ || configInvalidated_ || status_ == Status::Unsupported)
        return CandidateStatus::Unavailable;
    if (status_ == Status::Pending || !audioSupported_) return CandidateStatus::NotReady;
    if (nextCandidateToken_ == std::numeric_limits<uint64_t>::max()) return CandidateStatus::Unavailable;
    CandidateSlot* available = nullptr;
    for (auto& slot : candidates_) {
        if (!slot.active.load(std::memory_order_acquire)) { available = &slot; break; }
    }
    if (!available) return CandidateStatus::Busy;
    // A failed worker creation must not consume the caller's token or leave a
    // request permanently pending. The new worker waits for this lock to drop.
    if (!worker_.joinable()) {
        try { worker_ = std::thread(&SessionMediaIndex::project, this); }
        catch (...) { return CandidateStatus::Unavailable; }
    }
    const uint64_t next = ++nextCandidateToken_;
    available->token = next;
    available->position = positionNs;
    available->status = CandidateStatus::Pending;
    available->result = {};
    available->queued = true;
    available->active.store(next, std::memory_order_release);
    requested_ = true;
    wake_.notify_one();
    token = next;
    return CandidateStatus::Pending;
}

SessionMediaIndex::CandidateStatus SessionMediaIndex::pollCandidate(
        uint64_t token, SessionTimelineMap::Candidate& result) const {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    if (!lock.owns_lock()) return CandidateStatus::Busy;
    if (!token) return CandidateStatus::Stale;
    for (const auto& slot : candidates_) {
        if (slot.token != token || slot.active.load(std::memory_order_acquire) != token) continue;
        if (stopping_ || configInvalidated_ || !audioSupported_) return CandidateStatus::Unavailable;
        if (slot.status == CandidateStatus::Ready) result = slot.result;
        return slot.status;
    }
    return CandidateStatus::Stale;
}

SessionMediaIndex::CancelCandidateResult SessionMediaIndex::cancelCandidate(uint64_t token) {
    if (!token) return CancelCandidateResult::Stale;
    for (auto& slot : candidates_) {
        auto expected = token;
        if (slot.active.compare_exchange_strong(expected, 0, std::memory_order_acq_rel,
                                                std::memory_order_acquire))
            return CancelCandidateResult::Cancelled;
    }
    return CancelCandidateResult::Stale;
}

#ifdef PLAYBACK_DIAGNOSTICS
void SessionMediaIndex::holdLockForTest(std::atomic<bool>& entered, const std::atomic<bool>& release) {
    std::lock_guard<std::mutex> lock(mutex_);
    entered.store(true, std::memory_order_release);
    while (!release.load(std::memory_order_acquire)) std::this_thread::yield();
}

bool SessionMediaIndex::setIndexForTest(std::vector<SessionTimelineMap::Sample> video,
                                        std::vector<SessionTimelineMap::Sample> audio) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (worker_.joinable() || started_ || stopping_ || video.empty() || audio.empty()) return false;
    video_ = std::move(video);
    audio_ = std::move(audio);
    confirmedAccess_.assign(video_.size(), 0);
    audioSupported_ = true;
    status_ = Status::Ready;
    started_ = true;
    return true;
}

void SessionMediaIndex::holdCandidateForTest() {
    std::lock_guard<std::mutex> lock(mutex_);
    testCandidateHold_ = true;
}

bool SessionMediaIndex::candidateHeldForTest() const {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    return lock.owns_lock() && testCandidateHeld_;
}

void SessionMediaIndex::releaseCandidateForTest() {
    std::lock_guard<std::mutex> lock(mutex_);
    testCandidateHold_ = false;
    wake_.notify_one();
}

void SessionMediaIndex::invalidateForTest() { invalidateConfig(); }

bool SessionMediaIndex::projectionHeld() const {
    std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
    return lock.owns_lock() && projectionHeld_;
}

void SessionMediaIndex::continueTestProjection() {
    std::lock_guard<std::mutex> lock(mutex_);
    projectionHoldReleased_ = true;
    wake_.notify_one();
}
#endif
