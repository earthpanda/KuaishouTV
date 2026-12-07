#pragma once

#include <gst/gst.h>
#include <atomic>
#include <array>
#include <cstddef>
#include <condition_variable>
#include <deque>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>
#include "session_cache_coordinator.h"
#include "session_cache_write_queue.h"
#include "session_timeline_map.h"

// Session owner. Signal/probe closures keep it alive until their
// demuxer is torn down; no streaming callback dereferences the player session.
class SessionMediaIndex : public SessionCacheWriteObserver, public std::enable_shared_from_this<SessionMediaIndex> {
public:
    enum class Status { Pending, Ready, Unsupported };
    SessionMediaIndex();
    struct Projection {
        SessionByteCache::Snapshot bytes;
        std::vector<SessionTimelineMap::TimeRange> ranges;
        // Shared immutable evidence keeps the frequent playback-gate snapshot
        // cheap even for media with thousands of independently seekable GOPs.
        std::shared_ptr<const std::vector<SessionTimelineMap::Evidence>> rangeEvidence;
        std::vector<SessionTimelineMap::TimeRange> initialPlaybackRanges;
        std::vector<SessionTimelineMap::TimeRange> continuationPlaybackRanges;
        uint64_t accessRevision = 0;
    };
    ~SessionMediaIndex();
    void attach(GstElement* demux);
    void onCacheWrite(uint64_t offset, const void* data, size_t size) noexcept override;
    Status status(size_t& video, size_t& audio) const;
    enum class CandidateStatus { Pending, Ready, NotReady, Unavailable, Stale, Busy };
    // Allocates an index-owned identity only after the index is ready. This
    // permits preparing a target before installing a cache write gate. On
    // Busy/NotReady/Unavailable the output token is left untouched. Up to two
    // active candidates may coexist so a tentative replacement can be
    // rejected without invalidating the old one. Owners must cancel a token
    // after using or discarding it; a full queue reports Busy.
    CandidateStatus prepareCandidate(int64_t positionNs, uint64_t& token);
    CandidateStatus pollCandidate(uint64_t token, SessionTimelineMap::Candidate& result) const;
    enum class CancelCandidateResult { Cancelled, Stale };
    // Cancellation does not acquire the index lock. A running calculation
    // may finish, but later polls cannot observe it as current. A caller
    // applying a result already returned concurrently must check its own
    // operation identity before committing any cache protection.
    CancelCandidateResult cancelCandidate(uint64_t token);
#ifdef PLAYBACK_DIAGNOSTICS
    bool projectionHeld() const;
    void continueTestProjection();
    // Deterministic fixtures and hold points for worker verification only.
    bool setIndexForTest(std::vector<SessionTimelineMap::Sample> video,
                         std::vector<SessionTimelineMap::Sample> audio);
    void holdCandidateForTest();
    bool candidateHeldForTest() const;
    void releaseCandidateForTest();
    void invalidateForTest();
    void holdLockForTest(std::atomic<bool>& entered, const std::atomic<bool>& release);
#endif
    void droppedWrites(uint64_t& count, uint64_t& bytes, uint64_t& oversized,
                       uint64_t& full, uint64_t& allocation) const noexcept;
    // Requests coalesce; no caller waits for disk or index calculation.
    void requestProjection(const std::shared_ptr<SessionCacheCoordinator>& cache);
    bool projection(Projection& result) const;

private:
    struct AvcProbe;
    struct AudioProbe;
    struct IndexBuilder;
    struct AccessObservation { int64_t startNs; uint32_t size; };
    struct CandidateSlot {
        std::atomic<uint64_t> active{0};
        uint64_t token = 0;
        int64_t position = 0;
        CandidateStatus status = CandidateStatus::Unavailable;
        SessionTimelineMap::Candidate result;
        bool queued = false;
    };
    static void padAdded(GstElement*, GstPad*, gpointer);
    static GstPadProbeReturn buffer(GstPad*, GstPadProbeInfo*, gpointer);
    static GstPadProbeReturn observeAvc(GstPad*, GstPadProbeInfo*, gpointer);
    static GstPadProbeReturn observeAudio(GstPad*, GstPadProbeInfo*, gpointer);
    static void releaseAvcProbe(gpointer);
    static void releaseAudioProbe(gpointer);
    void invalidateConfig();
    static gboolean sample(gpointer, gchar, guint64, guint32, gint64, gint64, gboolean);
    void project();
    std::atomic<bool> started_{false};
    std::atomic<bool> configInvalidated_{false};
    std::atomic<bool> audioSupported_{false};
    std::atomic<bool> acceptingWrites_{true};
    std::atomic<bool> stopRequested_{false};
    mutable std::mutex mutex_;
    Status status_ = Status::Pending;
    std::vector<SessionTimelineMap::Sample> video_;
    std::vector<SessionTimelineMap::Sample> audio_;
    std::vector<uint8_t> confirmedAccess_;
    std::vector<AccessObservation> pendingAccess_;
    SessionCacheWriteQueue writes_;
    unsigned nalWidth_ = 0;
    uint64_t accessRevision_ = 0;
    std::condition_variable wake_;
    std::thread worker_;
    std::shared_ptr<SessionCacheCoordinator> cache_;
    Projection projection_;
    bool stopping_ = false, requested_ = false, hasProjection_ = false;
    uint64_t nextCandidateToken_ = 0;
    static_assert(std::atomic<uint64_t>::is_always_lock_free, "candidate cancellation must not lock");
    std::array<CandidateSlot, 2> candidates_{};
#ifdef PLAYBACK_DIAGNOSTICS
    bool projectionHeld_ = false;
    bool projectionHoldReleased_ = false;
    bool testCandidateHold_ = false;
    bool testCandidateHeld_ = false;
#endif
};
