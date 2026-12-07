#include "../../main/cpp/session_gst_cache_binding.h"
#include "../../main/cpp/session_gst_sparse_proxy.h"
#include "../../main/cpp/session_http_source_bridge.h"
#include "../../main/cpp/session_cache_recovery.h"
#include "../../main/cpp/session_media_index.h"

#include <jni.h>
#include <algorithm>
#include <cerrno>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <unistd.h>
#include <thread>
#include <vector>

extern "C" GType playback_probe_download_buffer_get_type(void);
extern "C" gboolean playback_probe_segment_open(GstElement*, guint64, guint64);
extern "C" gint playback_probe_segment_run(GstElement*, GstBuffer*, guint64*);
extern "C" void playback_probe_segment_advance(GstElement*, guint64);
extern "C" void playback_probe_segment_interrupt(GstElement*, gboolean, guint64);
extern "C" void playback_probe_segment_close(GstElement*);
extern "C" gboolean playback_probe_pad_open(GstElement*, guint64, guint64);
extern "C" gint playback_probe_pad_chain(GstElement*, GstBuffer*, guint64*);
extern "C" GstBuffer* playback_probe_pad_read(GstElement*, guint64, guint);
extern "C" gboolean playback_probe_pad_stop(GstElement*);
extern "C" gboolean playback_probe_pad_flush(GstElement*);
extern "C" gboolean playback_probe_pad_downstream_flush(GstElement*, gboolean);
extern "C" void playback_probe_pad_close(GstElement*);

namespace {
void check(bool ok, const char* message) {
    if (!ok) { std::fprintf(stderr, "FAIL GST cache binding: %s\n", message); std::exit(1); }
}
int temporary() {
    char path[] = "/data/local/tmp/playback-gst-binding-XXXXXX";
    const int fd = mkstemp(path);
    if (fd >= 0) unlink(path);
    return fd;
}

void testSegmentedWriter(int mode, bool viaPad) {
    constexpr size_t block = SessionSparseCache::kBlockBytes;
    auto owner = std::make_shared<SessionCacheCoordinator>(1024 * 1024);
    check(owner->attachTemporaryFile("/data/local/tmp"), "create segmented pipeline session");
    const auto request = owner->beginRequest();
    const SessionOriginGuard::Response response{200, 0, 0, 0, 0, "\"fixture\"", ""};
    check(owner->beginResponse(request, response).result == SessionCacheCoordinator::Result::Ok,
          "admit segmented pipeline source");
    std::vector<unsigned char> seed(block, 0x41), source(2 * block, 0x63), actual(block);
    std::fill(source.begin() + block, source.end(), 0x97);
    for (size_t i = 0; i < 3; ++i)
        check(owner->writeFromSourceChunk(request, i * block, true, i * block,
                  seed.data(), seed.size()) == SessionCacheCoordinator::Result::Ok, "seed segmented pipeline blocks");
    check(owner->tryProtectRanges({{0, 2 * block}}, 1) == SessionByteCache::ProtectResult::Protected,
          "protect a playback block in segmented pipeline");
    GstElement* element = GST_ELEMENT(g_object_new(playback_probe_download_buffer_get_type(), nullptr));
    check(element && playback_session_cache_bind(element, owner) &&
          (viaPad ? playback_probe_pad_open(element, 3 * block, 3 * block)
                  : playback_probe_segment_open(element, 3 * block, 3 * block)),
          "open bound downloadbuffer segment probe");
    const size_t firstSize = mode == 6 ? block : source.size();
    GstBuffer* buffer = gst_buffer_new_allocate(nullptr, firstSize, nullptr);
    check(buffer && gst_buffer_fill(buffer, 0, source.data(), firstSize) == firstSize &&
          playback_session_cache_tag_buffer(buffer, request), "prepare source buffer with request identity");
    GST_BUFFER_OFFSET(buffer) = 3 * block;
    if (mode == 6) {
        guint64 firstPosition = 0;
        const gint firstResult = viaPad ? playback_probe_pad_chain(element, buffer, &firstPosition)
                                         : playback_probe_segment_run(element, buffer, &firstPosition);
        check(firstResult == 0 && firstPosition == 4 * block, "publish first separate source buffer");
        gst_buffer_unref(buffer);
        buffer = gst_buffer_new_allocate(nullptr, block, nullptr);
        check(buffer && gst_buffer_fill(buffer, 0, source.data() + block, block) == block &&
              playback_session_cache_tag_buffer(buffer, request), "prepare the next separate source buffer");
        GST_BUFFER_OFFSET(buffer) = 4 * block;
    }
    auto progress = owner->progress();
    check(progress != nullptr, "acquire segment writer progress");
    uint64_t pendingDemand = 0;
    std::shared_ptr<SessionCacheDemandTicket> demandTicket;
    if (mode >= 8)
        check(owner->tryBeginDemand(pendingDemand, &demandTicket) == SessionCacheCoordinator::DemandResult::Ok,
              "gate the actual writer before index dependencies are ready");
    std::atomic<bool> done{false};
    gint result = -1;
    guint64 position = 0;
    std::thread writer([&] {
        result = viaPad ? playback_probe_pad_chain(element, buffer, &position)
                        : playback_probe_segment_run(element, buffer, &position);
        done.store(true, std::memory_order_release);
    });
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!progress->waiterActiveForTest() && !done.load(std::memory_order_acquire) &&
           std::chrono::steady_clock::now() < deadline) std::this_thread::yield();
    check(progress->waiterActiveForTest() && !done.load(std::memory_order_acquire),
          "writer actually waits after publishing its first segment");
    if (mode >= 8) {
        auto resolve = [&](uint64_t token, std::vector<SessionByteCache::Range> ranges, size_t spare) {
            auto status = SessionCacheCoordinator::DemandResult::Busy;
            const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
            while (status == SessionCacheCoordinator::DemandResult::Busy &&
                   std::chrono::steady_clock::now() < deadline) {
                status = owner->tryResolveDemand(token, ranges, spare);
                if (status == SessionCacheCoordinator::DemandResult::Busy) std::this_thread::yield();
            }
            return status;
        };
        check(owner->read(3 * block, actual.data(), 1) == SessionCacheCoordinator::Result::Missing,
              "an unresolved demand prevents even the first source segment from entering cache");
        if (mode > 8 && mode < 13) {
            if (mode == 9) check(playback_probe_pad_stop(element), "stop while demand gates the active writer");
            else if (mode == 10) check(playback_probe_pad_flush(element), "flush while demand gates the active writer");
            else if (mode == 11) check(owner->beginRequest() > request, "replace the gated HTTP request");
            else owner->cancel();
            writer.join();
            const auto expectedFlow = mode == 11 ? GST_FLOW_OK : GST_FLOW_FLUSHING;
            const auto expectedRead = mode == 12 ? SessionCacheCoordinator::Result::Rejected :
                                                  SessionCacheCoordinator::Result::Missing;
            check(result == expectedFlow && owner->failure() == SessionCacheCoordinator::Failure::None &&
                  owner->read(3 * block, actual.data(), 1) == expectedRead,
                  "gated writer exits without storing old data on stop, flush, request replacement or cancel");
            if (mode != 12)
                check(owner->tryAbortDemand(pendingDemand) == SessionCacheCoordinator::DemandResult::Ok,
                      "release the unresolved demand after its source is interrupted");
            playback_probe_pad_close(element);
            gst_buffer_unref(buffer);
            gst_object_unref(element);
            owner->cancel();
            std::printf("SEGMENTED_WRITER mode=%d via_pad=%d result=PASS\n", mode, viaPad);
            return;
        }
        if (mode == 13) {
            uint64_t replacement = 0;
            check(owner->tryBeginDemand(replacement) == SessionCacheCoordinator::DemandResult::Ok &&
                  resolve(pendingDemand, {{0, block}}, 1) ==
                      SessionCacheCoordinator::DemandResult::Stale,
                  "a replaced seek cannot release the active writer gate");
            check(!done.load(std::memory_order_acquire) &&
                  owner->read(3 * block, actual.data(), 1) == SessionCacheCoordinator::Result::Missing,
                  "the writer remains gated until the latest seek is resolved");
            pendingDemand = replacement;
        }
        if (mode == 15 || mode == 16) {
            uint64_t tentative = 0;
            std::shared_ptr<SessionCacheDemandTicket> nextTicket;
            check(owner->tryBeginTentativeDemand(tentative, &nextTicket) == SessionCacheCoordinator::DemandResult::Ok &&
                  nextTicket && tentative > pendingDemand,
                  "install an independent tentative gate while the actual writer waits");
            auto decideTentative = [&]() {
                auto status = SessionCacheCoordinator::DemandResult::Busy;
                const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
                while (status == SessionCacheCoordinator::DemandResult::Busy &&
                       std::chrono::steady_clock::now() < deadline) {
                    status = owner->tryResolveTentativeDemand(tentative, {{3 * block, 4 * block}}, 0);
                    if (status == SessionCacheCoordinator::DemandResult::Busy) std::this_thread::yield();
                }
                return status;
            };
            if (mode == 15) {
                check(nextTicket->cancel() == SessionCacheDemandTicket::CancelResult::Cancelled,
                      "cancel the tentative gate before rejecting the operation");
                const auto rejected = decideTentative();
                check((rejected == SessionCacheCoordinator::DemandResult::Cancelled ||
                       rejected == SessionCacheCoordinator::DemandResult::Stale) &&
                      !done.load(std::memory_order_acquire),
                      "rejecting the tentative gate leaves the old gate holding the actual writer");
            } else {
                check(decideTentative() == SessionCacheCoordinator::DemandResult::Ok &&
                      !done.load(std::memory_order_acquire),
                      "accepting the tentative gate retains the old gate until its owner releases it");
                auto aborted = SessionCacheCoordinator::DemandResult::Busy;
                const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
                while (aborted == SessionCacheCoordinator::DemandResult::Busy &&
                       std::chrono::steady_clock::now() < deadline) {
                    aborted = owner->tryAbortDemand(pendingDemand);
                    if (aborted == SessionCacheCoordinator::DemandResult::Busy) std::this_thread::yield();
                }
                check(aborted == SessionCacheCoordinator::DemandResult::Ok, "release old gate after accepted handoff");
            }
        }
        if (mode == 14) {
            check(demandTicket && demandTicket->cancel() == SessionCacheDemandTicket::CancelResult::Cancelled,
                  "cancel the held demand without waiting for the coordinator lock");
        } else if (mode != 16) {
            check(resolve(pendingDemand, {{3 * block, 4 * block}}, 1) ==
                      SessionCacheCoordinator::DemandResult::TooLarge &&
                  !done.load(std::memory_order_acquire) &&
                  owner->read(0, actual.data(), 1) == SessionCacheCoordinator::Result::Ok,
                  "an over-budget handoff preserves old protection and keeps the real writer gated");
            // This fixture deliberately allows zero spare slots so it can exercise
            // the subsequent handoff. It is not a production prefetch policy.
            const auto resolved = resolve(pendingDemand, {{3 * block, 4 * block}}, 0);
            if (resolved != SessionCacheCoordinator::DemandResult::Ok)
                std::fprintf(stderr, "handoff_resolve mode=%d status=%d\n", mode, static_cast<int>(resolved));
            check(resolved == SessionCacheCoordinator::DemandResult::Ok,
                  "resolve the controlled zero-spare-slot handoff and wake the source writer");
        }
        const auto resumedDeadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
        while (owner->read(3 * block, actual.data(), actual.size()) != SessionCacheCoordinator::Result::Ok &&
               !done.load(std::memory_order_acquire) && std::chrono::steady_clock::now() < resumedDeadline)
            std::this_thread::yield();
    }
    check(owner->read(3 * block, actual.data(), actual.size()) == SessionCacheCoordinator::Result::Ok &&
          std::memcmp(actual.data(), source.data(), block) == 0,
          "pending first segment remains available while writer waits");
    if (mode == 8 || mode == 13 || mode == 15 || mode == 16) {
        check(owner->read(0, actual.data(), 1) == SessionCacheCoordinator::Result::Ok,
              "old playback data remains available before handoff");
        auto handoff = SessionByteCache::ProtectResult::Busy;
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
        while (handoff == SessionByteCache::ProtectResult::Busy && std::chrono::steady_clock::now() < deadline)
            handoff = owner->tryProtectRanges({{3 * block, 4 * block}}, 0);
        check(handoff == SessionByteCache::ProtectResult::Protected,
              "both demands survive until the test explicitly confirms the handoff");
    }
    if (mode == 7) {
        check(viaPad && playback_probe_pad_downstream_flush(element, TRUE), "start downstream-only flush");
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
        check(!done.load(std::memory_order_acquire), "downstream flush must not stop the upstream writer");
        check(playback_probe_pad_downstream_flush(element, FALSE), "finish downstream-only flush");
    }
    if ((mode == 0 || mode == 6 || mode == 7 || mode == 8 || mode == 13 || mode == 14 || mode == 15 || mode == 16) && viaPad) {
        GstBuffer* read = playback_probe_pad_read(element, 3 * block, block);
        check(read && gst_buffer_extract(read, 0, actual.data(), block) == block &&
              std::memcmp(actual.data(), source.data(), block) == 0,
              "actual pull pad reads the pending first segment");
        gst_buffer_unref(read);
    } else if (mode == 0 || mode == 6 || mode == 8 || mode == 13) playback_probe_segment_advance(element, 4 * block);
    else if (mode == 1) playback_probe_segment_interrupt(element, TRUE, 9 * block);
    else if (mode == 2 && viaPad) check(playback_probe_pad_stop(element), "stop the active sink pad");
    else if (mode == 2) playback_probe_segment_interrupt(element, FALSE, 0);
    else if (mode == 3) check(owner->beginRequest() > request, "new request interrupts the old segmented writer");
    else if (mode == 4 && viaPad) check(playback_probe_pad_flush(element), "flush the active sink pad");
    else if (mode == 4) playback_probe_segment_interrupt(element, FALSE, 0);
    else owner->cancel();
    writer.join();
    if (mode == 0 || mode == 6 || mode == 7 || mode == 8 || mode == 13 || mode == 14 || mode == 15 || mode == 16) {
        check(result == 0 && position == 5 * block &&
              owner->read(4 * block, actual.data(), actual.size()) == SessionCacheCoordinator::Result::Ok &&
              std::memcmp(actual.data(), source.data() + block, block) == 0,
              "reader progress resumes the exact next segment");
    } else {
        const bool cancelled = mode == 2 || mode == 4 || mode == 5;
        const gint expected = viaPad ? (cancelled ? GST_FLOW_FLUSHING : GST_FLOW_OK) : (cancelled ? 2 : 1);
        const auto read = owner->read(4 * block, actual.data(), 1);
        check(result == expected && owner->failure() == SessionCacheCoordinator::Failure::None &&
              read == (mode == 5 ? SessionCacheCoordinator::Result::Rejected : SessionCacheCoordinator::Result::Missing),
              "seek, flush or a new request cancels the old segment without writing its tail");
    }
    if (viaPad) playback_probe_pad_close(element);
    else playback_probe_segment_close(element);
    gst_buffer_unref(buffer);
    gst_object_unref(element);
    owner->cancel();
    std::printf("SEGMENTED_WRITER mode=%d via_pad=%d result=PASS\n", mode, viaPad);
}

void testCandidateWorker() {
    using Map = SessionTimelineMap;
    using Index = SessionMediaIndex;
    using Demand = SessionCacheCoordinator::DemandResult;
    constexpr size_t block = SessionSparseCache::kBlockBytes;
    const std::vector<Map::Sample> video{{0, 8, 30, 40, true}, {8, 8, 40, 50, false},
                                          {2 * block, 8, 50, 60, true}};
    const std::vector<Map::Sample> audio{{block, 8, 10, 20, true}, {block + 8, 8, 20, 30, true},
        {block + 16, 8, 30, 40, true}, {block + 24, 8, 40, 50, true}, {block + 32, 8, 50, 60, true}};
    auto owner = std::make_shared<SessionCacheCoordinator>(1024 * 1024);
    check(owner->attachTemporaryFile("/data/local/tmp"), "attach candidate worker session");
    const auto request = owner->beginRequest();
    const SessionOriginGuard::Response response{200, 0, 0, 0, 0, "\"fixture\"", ""};
    check(owner->beginResponse(request, response).result == SessionCacheCoordinator::Result::Ok,
          "admit candidate worker source");
    auto index = std::make_shared<Index>();
    uint64_t notReady = 0;
    check(index->prepareCandidate(35, notReady) == Index::CandidateStatus::NotReady && !notReady,
          "an index still being prepared is not classified as unavailable");
    check(index->prepareCandidate(-1, notReady) == Index::CandidateStatus::Unavailable && !notReady,
          "an invalid target is not treated as a pending index");
    auto unsupportedIndex = std::make_shared<Index>();
    unsupportedIndex->invalidateForTest();
    check(unsupportedIndex->prepareCandidate(35, notReady) == Index::CandidateStatus::Unavailable && !notReady,
          "an invalidated index remains unavailable even before preparation completes");
    unsupportedIndex.reset();
    check(index->setIndexForTest(video, audio), "prepare candidate worker index");
    index->holdCandidateForTest();
    uint64_t old = 0, latest = 0, oldCandidate = 0, latestCandidate = 0;
    check(owner->tryBeginDemand(old) == Demand::Ok &&
          index->prepareCandidate(35, oldCandidate) == Index::CandidateStatus::Pending,
          "queue the first candidate on the index worker");
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!index->candidateHeldForTest() && std::chrono::steady_clock::now() < deadline)
        std::this_thread::yield();
    check(index->candidateHeldForTest(), "hold the older worker calculation at a deterministic boundary");
    std::vector<unsigned char> data(block, 0x6a), actual(block);
    check(owner->writeFromSourceChunk(request, 0, true, 0, data.data(), data.size()) ==
              SessionCacheCoordinator::Result::WouldBlock,
          "source writes cannot outrun unresolved indexed demand");
    check(owner->tryBeginDemand(latest) == Demand::Ok && latest > old &&
          index->prepareCandidate(55, latestCandidate) == Index::CandidateStatus::Pending && latestCandidate > oldCandidate,
          "replace the queued target while the old worker is held");
    check(index->cancelCandidate(oldCandidate) == Index::CancelCandidateResult::Cancelled,
          "retire the old candidate only after the replacement gate is accepted");
    index->releaseCandidateForTest();
    Map::Candidate candidate;
    auto state = Index::CandidateStatus::Pending;
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (std::chrono::steady_clock::now() < deadline) {
        state = index->pollCandidate(latestCandidate, candidate);
        if (state != Index::CandidateStatus::Pending && state != Index::CandidateStatus::Busy) break;
        std::this_thread::yield();
    }
    check(state == Index::CandidateStatus::Ready && candidate.time.startNs == 50 && candidate.time.endNs == 60,
          "worker publishes only the latest indexed target");
    Map::Candidate ignored;
    auto oldIndex = Index::CandidateStatus::Busy;
    auto oldDemand = Demand::Busy;
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (oldIndex == Index::CandidateStatus::Busy && std::chrono::steady_clock::now() < deadline)
        oldIndex = index->pollCandidate(oldCandidate, ignored);
    while (oldDemand == Demand::Busy && std::chrono::steady_clock::now() < deadline)
        oldDemand = owner->tryResolveDemand(old, {{0, 8}}, 1);
    check(oldIndex == Index::CandidateStatus::Stale && oldDemand == Demand::Stale,
          "older worker results cannot replace or release the latest demand");
    std::vector<SessionByteCache::Range> bytes;
    for (const auto& part : candidate.bytes) bytes.push_back({part.start, part.end});
    check(owner->tryResolveDemand(latest, std::move(bytes), 1) == Demand::Ok,
          "the session owner applies the current worker result");
    check(owner->writeFromSourceChunk(request, block, true, block, data.data(), data.size()) == SessionCacheCoordinator::Result::Ok &&
          owner->writeFromSourceChunk(request, 2 * block, true, 2 * block, data.data(), data.size()) == SessionCacheCoordinator::Result::Ok,
          "selected audio and video dependencies can arrive after reservation");
    for (size_t i = 3; i < 6; ++i)
        check(owner->writeFromSourceChunk(request, i * block, true, i * block, data.data(), data.size()) ==
                  SessionCacheCoordinator::Result::Ok, "recycle unrelated data after candidate resolution");
    check(owner->read(block, actual.data(), actual.size()) == SessionCacheCoordinator::Result::Ok &&
          owner->read(2 * block, actual.data(), actual.size()) == SessionCacheCoordinator::Result::Ok,
          "latest candidate's audio and video blocks survive eviction");
    uint64_t unsupported = 0, unsupportedCandidate = 0;
    check(owner->tryBeginDemand(unsupported) == Demand::Ok, "gate a target outside the indexed range");
    auto queued = Index::CandidateStatus::Busy;
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (queued == Index::CandidateStatus::Busy && std::chrono::steady_clock::now() < deadline)
        queued = index->prepareCandidate(9999, unsupportedCandidate);
    check(queued == Index::CandidateStatus::Pending, "queue an unsupported target without blocking the caller");
    state = Index::CandidateStatus::Pending;
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (std::chrono::steady_clock::now() < deadline) {
        state = index->pollCandidate(unsupportedCandidate, ignored);
        if (state != Index::CandidateStatus::Pending && state != Index::CandidateStatus::Busy) break;
        std::this_thread::yield();
    }
    check(state == Index::CandidateStatus::Unavailable &&
          owner->writeFromSourceChunk(request, 6 * block, true, 6 * block, data.data(), data.size()) ==
              SessionCacheCoordinator::Result::WouldBlock,
          "an unsupported target remains gated until its owner explicitly handles fallback");
    check(owner->tryAbortDemand(unsupported) == Demand::Ok &&
          owner->writeFromSourceChunk(request, 6 * block, true, 6 * block, data.data(), data.size()) ==
              SessionCacheCoordinator::Result::Ok &&
          owner->read(block, actual.data(), actual.size()) == SessionCacheCoordinator::Result::Ok,
          "aborting unsupported demand wakes the writer and preserves the last accepted protection");
    index.reset();
    owner->cancel();

    auto invalidated = std::make_shared<Index>();
    check(invalidated->setIndexForTest(video, audio), "prepare invalidation worker index");
    invalidated->holdCandidateForTest();
    uint64_t invalidatedCandidate = 0;
    check(invalidated->prepareCandidate(35, invalidatedCandidate) == Index::CandidateStatus::Pending,
          "queue candidate before index invalidation");
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!invalidated->candidateHeldForTest() && std::chrono::steady_clock::now() < deadline)
        std::this_thread::yield();
    check(invalidated->candidateHeldForTest(), "hold candidate before invalidating its index");
    invalidated->invalidateForTest();
    auto invalidatedState = Index::CandidateStatus::Busy;
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (invalidatedState == Index::CandidateStatus::Busy && std::chrono::steady_clock::now() < deadline)
        invalidatedState = invalidated->pollCandidate(invalidatedCandidate, ignored);
    check(invalidatedState == Index::CandidateStatus::Unavailable,
          "invalidated index cannot return a pending candidate");
    invalidated.reset();
    auto stopped = std::make_shared<Index>();
    check(stopped->setIndexForTest(video, audio), "prepare worker shutdown index");
    stopped->holdCandidateForTest();
    uint64_t stoppedCandidate = 0;
    check(stopped->prepareCandidate(35, stoppedCandidate) == Index::CandidateStatus::Pending,
          "queue candidate before worker shutdown");
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!stopped->candidateHeldForTest() && std::chrono::steady_clock::now() < deadline)
        std::this_thread::yield();
    check(stopped->candidateHeldForTest(), "hold candidate before destroying its owner");
    const auto shutdownStart = std::chrono::steady_clock::now();
    stopped.reset();
    check(std::chrono::steady_clock::now() - shutdownStart < std::chrono::seconds(3),
          "destroying a held index wakes and joins its worker");
    std::puts("PASS candidate index worker replacement and invalidation");
}

void testCandidateBeforeWriteGate() {
    using Map = SessionTimelineMap;
    using Index = SessionMediaIndex;
    using Cache = SessionCacheCoordinator;
    constexpr size_t block = SessionSparseCache::kBlockBytes;
    const std::vector<Map::Sample> video{{0, 8, 30, 40, true}, {8, 8, 40, 50, false},
                                          {2 * block, 8, 50, 60, true}};
    const std::vector<Map::Sample> audio{{block, 8, 10, 20, true}, {block + 8, 8, 20, 30, true},
        {block + 16, 8, 30, 40, true}, {block + 24, 8, 40, 50, true}, {block + 32, 8, 50, 60, true}};
    auto owner = std::make_shared<Cache>(1024 * 1024);
    check(owner->attachTemporaryFile("/data/local/tmp"), "attach pre-gate preparation session");
    const auto request = owner->beginRequest();
    const SessionOriginGuard::Response response{200, 0, 0, 0, 0, "\"fixture\"", ""};
    check(owner->beginResponse(request, response).result == Cache::Result::Ok, "admit preparation source");
    auto index = std::make_shared<Index>();
    uint64_t candidate = 999;
    check(index->prepareCandidate(35, candidate) == Index::CandidateStatus::NotReady && candidate == 999,
          "unready index leaves the candidate identity untouched");
    std::vector<unsigned char> data(block, 0x52);
    check(owner->writeFromSourceChunk(request, 0, true, 0, data.data(), data.size()) == Cache::Result::Ok,
          "index preparation does not gate incoming source data");
    check(index->setIndexForTest(video, audio), "prepare pre-gate index");
    index->holdCandidateForTest();
    check(index->prepareCandidate(35, candidate) == Index::CandidateStatus::Pending && candidate == 1,
          "allocate an independent candidate identity");
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!index->candidateHeldForTest() && std::chrono::steady_clock::now() < deadline)
        std::this_thread::yield();
    check(index->candidateHeldForTest(), "hold candidate calculation before cache gate");
    uint64_t rejected = 777;
    check(index->prepareCandidate(-1, rejected) == Index::CandidateStatus::Unavailable && rejected == 777,
          "an invalid new candidate cannot replace or consume the held request");
    Map::Candidate stillPending;
    check(index->pollCandidate(candidate, stillPending) == Index::CandidateStatus::Pending,
          "the held candidate remains valid after an invalid replacement");
    check(owner->writeFromSourceChunk(request, block, true, block, data.data(), data.size()) == Cache::Result::Ok,
          "source can continue writing while candidate calculation is held");
    GstElement* element = GST_ELEMENT(g_object_new(playback_probe_download_buffer_get_type(), nullptr));
    check(element && playback_session_cache_bind(element, owner) &&
          playback_probe_pad_open(element, 2 * block, 2 * block),
          "open the real bound writer while candidate calculation is held");
    GstBuffer* buffer = gst_buffer_new_allocate(nullptr, block, nullptr);
    check(buffer && gst_buffer_fill(buffer, 0, data.data(), data.size()) == data.size() &&
          playback_session_cache_tag_buffer(buffer, request), "prepare a bound source buffer");
    GST_BUFFER_OFFSET(buffer) = 2 * block;
    std::atomic<bool> writerDone{false};
    guint64 writtenPosition = 0;
    gint writerResult = -1;
    std::thread writer([&] {
        writerResult = playback_probe_pad_chain(element, buffer, &writtenPosition);
        writerDone.store(true, std::memory_order_release);
    });
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!writerDone.load(std::memory_order_acquire) && std::chrono::steady_clock::now() < deadline)
        std::this_thread::yield();
    check(writerDone.load(std::memory_order_acquire),
          "the actual downloadbuffer writer does not wait for candidate preparation");
    writer.join();
    check(writerResult == GST_FLOW_OK && writtenPosition == 3 * block,
          "the actual writer completes its source buffer before a gate is installed");
    playback_probe_pad_close(element);
    gst_buffer_unref(buffer);
    gst_object_unref(element);
    uint64_t tentative = 0;
    check(index->prepareCandidate(55, tentative) == Index::CandidateStatus::Pending && tentative > candidate,
          "prepare a tentative candidate without replacing the held calculation");
    uint64_t overflow = 888;
    check(index->prepareCandidate(55, overflow) == Index::CandidateStatus::Busy && overflow == 888,
          "the bounded candidate queue leaves a third request unconsumed");
    check(index->pollCandidate(candidate, stillPending) == Index::CandidateStatus::Pending &&
          index->cancelCandidate(tentative) == Index::CancelCandidateResult::Cancelled &&
          index->pollCandidate(candidate, stillPending) == Index::CandidateStatus::Pending,
          "rejecting the tentative candidate preserves the old pending calculation");
    uint64_t latest = 0;
    check(index->prepareCandidate(55, latest) == Index::CandidateStatus::Pending && latest > tentative,
          "prepare a new tentative candidate after rejection");
    check(index->cancelCandidate(candidate) == Index::CancelCandidateResult::Cancelled &&
          index->cancelCandidate(candidate) == Index::CancelCandidateResult::Stale,
          "accepting the new candidate retires only the old identity");
    index->releaseCandidateForTest();
    Map::Candidate result;
    auto state = Index::CandidateStatus::Pending;
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (std::chrono::steady_clock::now() < deadline) {
        state = index->pollCandidate(latest, result);
        if (state != Index::CandidateStatus::Pending && state != Index::CandidateStatus::Busy) break;
        std::this_thread::yield();
    }
    check(state == Index::CandidateStatus::Ready && result.time.startNs == 50 && result.time.endNs == 60,
          "only the newest pre-gate candidate is delivered");
    Map::Candidate stale;
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    do { state = index->pollCandidate(candidate, stale); }
    while (state == Index::CandidateStatus::Busy && std::chrono::steady_clock::now() < deadline);
    check(state == Index::CandidateStatus::Stale, "earlier pre-gate results cannot be used");
    uint64_t demand = 0;
    check(owner->tryBeginDemand(demand) == Cache::DemandResult::Ok && demand != latest,
          "cache gate identity is independent of candidate identity");
    std::vector<SessionByteCache::Range> bytes;
    for (const auto& part : result.bytes) bytes.push_back({part.start, part.end});
    check(owner->tryResolveDemand(demand, std::move(bytes), 1) == Cache::DemandResult::Ok,
          "the latest candidate can be committed using the separate gate identity");
    owner->cancel();
    std::puts("PASS candidate preparation before write gate");
}

void testIndependentCandidates() {
    using Map = SessionTimelineMap;
    using Index = SessionMediaIndex;
    const std::vector<Map::Sample> video{{0, 8, 30, 40, true}, {8, 8, 40, 50, true}};
    const std::vector<Map::Sample> audio{{100, 8, 10, 20, true}, {108, 8, 20, 30, true},
                                         {116, 8, 30, 40, true}, {124, 8, 40, 50, true}};
    auto index = std::make_shared<Index>();
    check(index->setIndexForTest(video, audio), "prepare independent candidate index");
    index->holdCandidateForTest();
    uint64_t first = 0, second = 0, third = 999;
    check(index->prepareCandidate(35, first) == Index::CandidateStatus::Pending,
          "start first independent candidate");
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!index->candidateHeldForTest() && std::chrono::steady_clock::now() < deadline)
        std::this_thread::yield();
    check(index->candidateHeldForTest(), "hold first independent candidate");
    check(index->prepareCandidate(45, second) == Index::CandidateStatus::Pending && second > first &&
          index->prepareCandidate(45, third) == Index::CandidateStatus::Busy && third == 999,
          "retain two candidates and bound a third without consuming its token");
    index->releaseCandidateForTest();
    Map::Candidate firstResult, secondResult;
    auto firstState = Index::CandidateStatus::Pending, secondState = Index::CandidateStatus::Pending;
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (std::chrono::steady_clock::now() < deadline) {
        firstState = index->pollCandidate(first, firstResult);
        secondState = index->pollCandidate(second, secondResult);
        if (firstState == Index::CandidateStatus::Ready && secondState == Index::CandidateStatus::Ready) break;
        std::this_thread::yield();
    }
    check(firstState == Index::CandidateStatus::Ready && firstResult.time.startNs == 30 &&
          secondState == Index::CandidateStatus::Ready && secondResult.time.startNs == 40,
          "both candidate results remain independently available");
    check(index->cancelCandidate(first) == Index::CancelCandidateResult::Cancelled,
          "discard the first completed candidate");
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    do { secondState = index->pollCandidate(second, secondResult); }
    while (secondState == Index::CandidateStatus::Busy && std::chrono::steady_clock::now() < deadline);
    check(secondState == Index::CandidateStatus::Ready,
          "discarding one candidate preserves the other completed result");
    third = 0;
    auto thirdState = Index::CandidateStatus::Busy;
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (thirdState == Index::CandidateStatus::Busy && std::chrono::steady_clock::now() < deadline)
        thirdState = index->prepareCandidate(35, third);
    check(thirdState == Index::CandidateStatus::Pending && third > second &&
          index->cancelCandidate(first) == Index::CancelCandidateResult::Stale,
          "the freed slot can be reused without reviving the old identity");
    index->cancelCandidate(second);
    index->cancelCandidate(third);
    std::puts("PASS independent bounded candidates");
}

void testCandidateCancellation() {
    using Map = SessionTimelineMap;
    using Index = SessionMediaIndex;
    const std::vector<Map::Sample> video{{0, 8, 30, 40, true}, {8, 8, 40, 50, true}};
    const std::vector<Map::Sample> audio{{100, 8, 10, 20, true}, {108, 8, 20, 30, true},
                                         {116, 8, 30, 40, true}, {124, 8, 40, 50, true}};
    auto index = std::make_shared<Index>();
    check(index->setIndexForTest(video, audio), "prepare cancellable index");
    index->holdCandidateForTest();
    uint64_t old = 0;
    check(index->prepareCandidate(35, old) == Index::CandidateStatus::Pending,
          "start candidate before cancellation");
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!index->candidateHeldForTest() && std::chrono::steady_clock::now() < deadline)
        std::this_thread::yield();
    check(index->candidateHeldForTest(), "hold the candidate worker before cancellation");
    std::atomic<bool> locked{false}, release{false};
    std::thread lockHolder([&] { index->holdLockForTest(locked, release); });
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!locked.load(std::memory_order_acquire) && std::chrono::steady_clock::now() < deadline)
        std::this_thread::yield();
    check(locked.load(std::memory_order_acquire), "hold index lock from another thread");
    Map::Candidate ignored;
    check(index->pollCandidate(old, ignored) == Index::CandidateStatus::Busy,
          "polling observes the held index lock");
    check(index->cancelCandidate(old) == Index::CancelCandidateResult::Cancelled &&
          index->cancelCandidate(old) == Index::CancelCandidateResult::Stale,
          "cancellation succeeds without the held index lock and only once");
    release.store(true, std::memory_order_release);
    lockHolder.join();
    uint64_t latest = 0;
    check(index->prepareCandidate(45, latest) == Index::CandidateStatus::Pending && latest > old,
          "prepare a replacement after cancellation");
    check(index->cancelCandidate(old) == Index::CancelCandidateResult::Stale,
          "late cancellation of an old candidate cannot cancel a replacement");
    index->releaseCandidateForTest();
    auto status = Index::CandidateStatus::Pending;
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (std::chrono::steady_clock::now() < deadline) {
        status = index->pollCandidate(latest, ignored);
        if (status != Index::CandidateStatus::Busy && status != Index::CandidateStatus::Pending) break;
        std::this_thread::yield();
    }
    check(status == Index::CandidateStatus::Ready && ignored.time.startNs == 40,
          "cancelled worker completion cannot replace the latest candidate");
    locked.store(false, std::memory_order_release);
    release.store(false, std::memory_order_release);
    std::thread completedLockHolder([&] { index->holdLockForTest(locked, release); });
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!locked.load(std::memory_order_acquire) && std::chrono::steady_clock::now() < deadline)
        std::this_thread::yield();
    check(locked.load(std::memory_order_acquire), "hold index lock after candidate completion");
    check(index->cancelCandidate(latest) == Index::CancelCandidateResult::Cancelled &&
          index->pollCandidate(latest, ignored) == Index::CandidateStatus::Busy,
          "cancellation succeeds and nonblocking poll reports busy while the lock is held");
    release.store(true, std::memory_order_release);
    completedLockHolder.join();
    deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    do { status = index->pollCandidate(latest, ignored); }
    while (status == Index::CandidateStatus::Busy && std::chrono::steady_clock::now() < deadline);
    check(status == Index::CandidateStatus::Stale,
          "a completed candidate also becomes unobservable after cancellation");
    std::puts("PASS candidate cancellation without index lock");
}

void testLongCandidateIndex() {
    using Map = SessionTimelineMap;
    using Index = SessionMediaIndex;
    constexpr int64_t count = 200000;
    std::vector<Map::Sample> video, audio;
    video.reserve(count);
    audio.reserve(count);
    for (int64_t i = 0; i < count; ++i) {
        video.push_back({static_cast<uint64_t>(i * 16), 8, i * 10, i * 10 + 10, true});
        audio.push_back({10000000 + static_cast<uint64_t>(i * 16), 8, i * 10, i * 10 + 10, true});
    }
    auto index = std::make_shared<Index>();
    check(index->setIndexForTest(std::move(video), std::move(audio)), "prepare long media index");
    const int64_t target = (count - 2) * 10 + 5;
    const auto start = std::chrono::steady_clock::now();
    uint64_t candidateToken = 0;
    check(index->prepareCandidate(target, candidateToken) == Index::CandidateStatus::Pending,
          "queue target near the end of a long index");
    Map::Candidate candidate;
    auto status = Index::CandidateStatus::Pending;
    const auto deadline = start + std::chrono::seconds(5);
    while (std::chrono::steady_clock::now() < deadline) {
        status = index->pollCandidate(candidateToken, candidate);
        if (status != Index::CandidateStatus::Pending && status != Index::CandidateStatus::Busy) break;
        std::this_thread::yield();
    }
    const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - start).count();
    check(status == Index::CandidateStatus::Ready && candidate.time.startNs == (count - 2) * 10 &&
          candidate.time.endNs == (count - 1) * 10 && !candidate.bytes.empty(),
          "long index returns the target GOP with its selected audio prerequisites");
    index.reset();
    std::printf("LONG_CANDIDATE_INDEX samples=%lld elapsed_ms=%lld result=PASS\n",
                static_cast<long long>(count * 2), static_cast<long long>(elapsed));
}
}

extern "C" JNIEXPORT jint JNICALL
Java_com_ai_playback_internal_SessionDownloadBufferProbe_nativeBindingTest(JNIEnv*, jclass) {
    gst_init(nullptr, nullptr);
    setenv("PLAYBACK_TEST_SEGMENTED_BACKPRESSURE", "1", 1);
    for (int mode = 0; mode < 7; ++mode) testSegmentedWriter(mode, false);
    for (int mode = 0; mode < 7; ++mode) testSegmentedWriter(mode, true);
    testSegmentedWriter(7, true);
    for (int mode = 8; mode <= 16; ++mode) testSegmentedWriter(mode, true);
    testCandidateWorker();
    testCandidateBeforeWriteGate();
    testIndependentCandidates();
    testCandidateCancellation();
    testLongCandidateIndex();
    unsetenv("PLAYBACK_TEST_SEGMENTED_BACKPRESSURE");
    GstElement* idlePlayer = gst_element_factory_make("playbin", "recovery-state-test");
    check(idlePlayer, "create player for recovery state test");
    GstBus* idleBus = gst_element_get_bus(idlePlayer);
    check(idleBus, "get recovery test bus");
    {
        SessionCacheRecovery recovery(idlePlayer, idleBus);
        check(!recovery.startOrdinaryBuffering() && !recovery.seek(0, 1.0) && !recovery.complete(),
              "recovery rejects operations before stopping the old graph");
        check(recovery.begin(false) && !recovery.begin(false) &&
              recovery.phase() == SessionCacheRecovery::Phase::Stopping,
              "recovery begins once and retains its state");
    }
    check(gst_bus_post(idleBus, gst_message_new_application(GST_OBJECT(idlePlayer),
          gst_structure_new_empty("recovery-test"))), "aborted recovery restores bus delivery");
    GstMessage* marker = gst_bus_pop_filtered(idleBus, GST_MESSAGE_APPLICATION);
    check(marker, "bus receives messages after recovery object destruction");
    gst_message_unref(marker);
    gst_object_unref(idleBus);
    gst_object_unref(idlePlayer);
    auto owner = std::make_shared<SessionCacheCoordinator>(1024 * 1024);
    check(owner->attachTemporaryFile("/data/local/tmp"), "create session-owned cache");
    const auto firstRequest = owner->beginRequest();
    const SessionOriginGuard::Response initial{200, 0, 0, 0, 0, "\"fixture\"", ""};
    check(owner->beginResponse(firstRequest, initial).result == SessionCacheCoordinator::Result::Ok,
          "accept initial source");
    GObject* element = G_OBJECT(g_object_new(G_TYPE_OBJECT, nullptr));
    check(playback_session_cache_bind(reinterpret_cast<GstElement*>(element), owner) &&
          !playback_session_cache_bind(reinterpret_cast<GstElement*>(element), owner),
          "bind exactly once to an element");
    auto* binding = static_cast<PlaybackSessionSparseBinding*>(g_object_get_qdata(element,
        g_quark_from_static_string("playback-session-sparse-binding-v1")));
    check(binding && binding->ops, "binding exposes an operations table");
    const auto* ops = binding->ops;
    gpointer file = ops->create(binding->owner);
    check(file, "create element-owned cache handle");
    const int placeholder = temporary();
    check(placeholder >= 0 && ops->set_fd(file, placeholder) && fcntl(placeholder, F_GETFD) == -1 && errno == EBADF,
          "reuse session file and close element placeholder");
    GstBuffer* firstBuffer = gst_buffer_new_allocate(nullptr, 32, nullptr);
    check(firstBuffer && playback_session_cache_tag_buffer(firstBuffer, firstRequest), "tag initial buffer");
    GstBuffer* copied = gst_buffer_copy(firstBuffer);
    GstBuffer* deepCopy = gst_buffer_copy_deep(firstBuffer);
    GstBuffer* region = gst_buffer_copy_region(firstBuffer, GST_BUFFER_COPY_ALL, 0, 16);
    check(copied && deepCopy && region, "copy tagged buffers");
    GST_BUFFER_OFFSET(firstBuffer) = 0;
    GST_BUFFER_OFFSET(copied) = 16;
    GST_BUFFER_OFFSET(deepCopy) = 32;
    GST_BUFFER_OFFSET(region) = 48;
    const char a[] = "first sample", b[] = "second sample";
    char actual[sizeof(b)]{};
    GError* error = nullptr;
    check(ops->write(file, firstBuffer, 0, a, sizeof(a), nullptr, &error) == sizeof(a) && !error,
          "write accepted source bytes");
    check(ops->write(file, copied, 16, a, sizeof(a), nullptr, &error) == sizeof(a) && !error &&
          ops->write(file, deepCopy, 32, a, sizeof(a), nullptr, &error) == sizeof(a) && !error &&
          ops->write(file, region, 48, a, sizeof(a), nullptr, &error) == sizeof(a) && !error,
          "copied buffers retain the accepted request identity");
    const unsigned char sourceBytes[32] = {
        0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
        16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31
    };
    GstBuffer* largeSource = gst_buffer_new_allocate(nullptr, sizeof(sourceBytes), nullptr);
    check(largeSource && gst_buffer_fill(largeSource, 0, sourceBytes, sizeof(sourceBytes)) == sizeof(sourceBytes) &&
          playback_session_cache_tag_buffer(largeSource, firstRequest), "create tagged source for slicing");
    GST_BUFFER_OFFSET(largeSource) = 64;
    GstBuffer* firstSlice = gst_buffer_copy_region(largeSource, GST_BUFFER_COPY_ALL, 0, 16);
    GstBuffer* lastSlice = gst_buffer_copy_region(largeSource, GST_BUFFER_COPY_ALL, 16, 16);
    check(firstSlice && lastSlice, "copy source slices");
    GST_BUFFER_OFFSET(firstSlice) = 64;
    GST_BUFFER_OFFSET(lastSlice) = 80;
    GstMapInfo firstMap{}, lastMap{};
    check(gst_buffer_map(firstSlice, &firstMap, GST_MAP_READ) && gst_buffer_map(lastSlice, &lastMap, GST_MAP_READ),
          "map sliced source bytes");
    check(ops->write(file, firstSlice, 64, firstMap.data, firstMap.size, nullptr, &error) == firstMap.size && !error &&
          ops->write(file, lastSlice, 80, lastMap.data, lastMap.size, nullptr, &error) == lastMap.size && !error,
          "source slices retain their identity and validated offsets");
    unsigned char reconstructed[sizeof(sourceBytes)]{};
    check(ops->read(file, 64, reconstructed, sizeof(reconstructed), nullptr, &error) == sizeof(reconstructed) &&
          !error && std::memcmp(reconstructed, sourceBytes, sizeof(sourceBytes)) == 0,
          "cached slices reconstruct the complete original source");
    ops->clear(file);
    check(ops->read(file, 0, actual, sizeof(a), nullptr, &error) == sizeof(a) && !error &&
          std::memcmp(actual, a, sizeof(a)) == 0, "seek flush retains the cached data");
    const auto secondRequest = owner->beginRequest();
    const SessionOriginGuard::Response next{206, 100, 100, 200, 1000, "\"fixture\"", ""};
    check(owner->beginResponse(secondRequest, next).result == SessionCacheCoordinator::Result::Ok,
          "accept later response");
    GST_BUFFER_OFFSET(firstBuffer) = 999; // A late response can also have a different position.
    check(ops->write(file, firstBuffer, 0, a, sizeof(a), nullptr, &error) == 0 && error &&
          error->domain == PLAYBACK_SESSION_STALE_WRITE_DOMAIN &&
          error->code == PLAYBACK_SESSION_STALE_WRITE_CODE && owner->failure() == SessionCacheCoordinator::Failure::None,
          "old buffer identity is rejected after a new request");
    g_clear_error(&error);
    check(ops->write(file, copied, 16, a, sizeof(a), nullptr, &error) == 0 && error,
          "copied old buffer identity is rejected after a new request");
    g_clear_error(&error);
    check(ops->write(file, lastSlice, 80, lastMap.data, lastMap.size, nullptr, &error) == 0 && error &&
          error->domain == PLAYBACK_SESSION_STALE_WRITE_DOMAIN && owner->failure() == SessionCacheCoordinator::Failure::None,
          "a remaining old source slice cannot enter the new request");
    g_clear_error(&error);
    GstBuffer* secondBuffer = gst_buffer_new();
    GST_BUFFER_OFFSET(secondBuffer) = 100;
    check(secondBuffer && playback_session_cache_tag_buffer(secondBuffer, secondRequest) &&
          ops->write(file, secondBuffer, 100, b, sizeof(b), nullptr, &error) == sizeof(b) && !error,
          "new request writes its own bytes");
    gst_buffer_unref(firstBuffer); gst_buffer_unref(copied); gst_buffer_unref(deepCopy);
    gst_buffer_unref(region); gst_buffer_unref(secondBuffer);
    gst_buffer_unmap(firstSlice, &firstMap); gst_buffer_unmap(lastSlice, &lastMap);
    gst_buffer_unref(firstSlice); gst_buffer_unref(lastSlice); gst_buffer_unref(largeSource);
    g_object_unref(element);
    check(ops->read(file, 100, actual, sizeof(b), nullptr, &error) == sizeof(b) && !error &&
          std::memcmp(actual, b, sizeof(b)) == 0, "file handle survives element teardown");
    ops->destroy(file);
    GObject* replacement = G_OBJECT(g_object_new(G_TYPE_OBJECT, nullptr));
    check(playback_session_cache_bind(reinterpret_cast<GstElement*>(replacement), owner),
          "bind replacement element to the same session");
    binding = static_cast<PlaybackSessionSparseBinding*>(g_object_get_qdata(replacement,
        g_quark_from_static_string("playback-session-sparse-binding-v1")));
    file = binding->ops->create(binding->owner);
    const int nextPlaceholder = temporary();
    check(file && nextPlaceholder >= 0 && binding->ops->set_fd(file, nextPlaceholder) &&
          binding->ops->read(file, 0, actual, sizeof(a), nullptr, &error) == sizeof(a) && !error &&
          std::memcmp(actual, a, sizeof(a)) == 0, "replacement element reuses the existing cache");
    GstBuffer* misplaced = gst_buffer_new();
    GST_BUFFER_OFFSET(misplaced) = 101;
    check(playback_session_cache_tag_buffer(misplaced, secondRequest) &&
          binding->ops->write(file, misplaced, 100, b, sizeof(b), nullptr, &error) == 0 && error,
          "mismatched source position is rejected instead of corrupting cached bytes");
    check(owner->failure() == SessionCacheCoordinator::Failure::OffsetMismatch,
          "mismatched source position is reported to the fallback owner");
    g_clear_error(&error);
    gst_buffer_unref(misplaced);
    owner->cancel();
    check(binding->ops->read(file, 0, actual, sizeof(a), nullptr, &error) == 0 && error,
          "cancel invalidates data held by replacement element");
    g_clear_error(&error);
    binding->ops->destroy(file);
    g_object_unref(replacement);
    auto httpOwner = std::make_shared<SessionCacheCoordinator>(1024 * 1024);
    check(httpOwner->attachTemporaryFile("/data/local/tmp"), "create HTTP session cache");
    GObject* source = G_OBJECT(g_object_new(G_TYPE_OBJECT, nullptr));
    GObject* message = G_OBJECT(g_object_new(G_TYPE_OBJECT, nullptr));
    GObject* oldMessage = G_OBJECT(g_object_new(G_TYPE_OBJECT, nullptr));
    check(playback_session_http_bind(reinterpret_cast<GstElement*>(source), httpOwner) &&
          !playback_session_http_bind(reinterpret_cast<GstElement*>(source), httpOwner),
          "bind HTTP source exactly once");
    auto* http = playback_http_source_binding(source);
    playback_http_source_begin(source, oldMessage);
    const auto oldRequest = playback_http_source_request(oldMessage);
    http->ops->response(http->owner, oldRequest, 404, nullptr, nullptr, nullptr, nullptr);
    check(httpOwner->failure() == SessionCacheCoordinator::Failure::None,
          "HTTP failure is left to the ordinary source error path");
    playback_http_source_begin(source, message);
    const auto currentRequest = playback_http_source_request(message);
    check(oldRequest && currentRequest > oldRequest, "each HTTP request has a unique identity");
    http->ops->response(http->owner, oldRequest, 206, "invalid", "invalid", nullptr, nullptr);
    http->ops->response(http->owner, currentRequest, 200, nullptr, nullptr, "\"fixture\"", nullptr);
    GstBuffer* httpBuffer = gst_buffer_new();
    GST_BUFFER_OFFSET(httpBuffer) = 0;
    http->ops->buffer(http->owner, currentRequest, httpBuffer);
    GObject* cacheElement = G_OBJECT(g_object_new(G_TYPE_OBJECT, nullptr));
    check(playback_session_cache_bind(reinterpret_cast<GstElement*>(cacheElement), httpOwner),
          "bind HTTP session to cache element");
    auto* httpCache = static_cast<PlaybackSessionSparseBinding*>(g_object_get_qdata(cacheElement,
        g_quark_from_static_string("playback-session-sparse-binding-v1")));
    gpointer httpFile = httpCache->ops->create(httpCache->owner);
    check(httpFile && httpCache->ops->write(httpFile, httpBuffer, 0, a, sizeof(a), nullptr, &error) == sizeof(a) &&
          !error, "late malformed response cannot invalidate the current request");
    playback_http_source_begin(source, message);
    const auto retry = playback_http_source_request(message);
    check(retry > currentRequest && httpCache->ops->write(httpFile, httpBuffer, 0, a, sizeof(a), nullptr, &error) == 0 &&
          error, "reused HTTP message gets a new identity and old body is rejected");
    g_clear_error(&error);
    http->ops->response(http->owner, retry, 206, "bytes=100-", "bytes 100-199/1000", "\"fixture\"", nullptr);
    GstBuffer* nextHttpBuffer = gst_buffer_new();
    GST_BUFFER_OFFSET(nextHttpBuffer) = 100;
    http->ops->buffer(http->owner, retry, nextHttpBuffer);
    check(httpCache->ops->write(httpFile, nextHttpBuffer, 100, b, sizeof(b), nullptr, &error) == sizeof(b) && !error,
          "current HTTP response and body are accepted together");
    playback_http_source_begin(source, message);
    const auto invalidRequest = playback_http_source_request(message);
    http->ops->response(http->owner, invalidRequest, 206, "bytes=100-", "invalid", "\"fixture\"", nullptr);
    check(httpCache->ops->read(httpFile, 0, actual, sizeof(a), nullptr, &error) == 0 && error,
          "malformed current response invalidates the existing cache");
    check(httpOwner->failure() == SessionCacheCoordinator::Failure::InvalidResponse,
          "invalid response is available for fallback diagnostics");
    g_clear_error(&error);
    gst_buffer_unref(httpBuffer); gst_buffer_unref(nextHttpBuffer);
    httpCache->ops->destroy(httpFile);
    g_object_unref(cacheElement); g_object_unref(source); g_object_unref(message); g_object_unref(oldMessage);
    {
        constexpr size_t block = SessionSparseCache::kBlockBytes;
        auto bounded = std::make_shared<SessionCacheCoordinator>(1024 * 1024);
        check(bounded->attachTemporaryFile("/data/local/tmp"), "create backpressure session");
        const auto request = bounded->beginRequest();
        check(bounded->beginResponse(request, initial).result == SessionCacheCoordinator::Result::Ok,
              "admit backpressure response");
        std::vector<unsigned char> bytes(block, 0x63);
        for (size_t i = 0; i < 3; ++i)
            check(bounded->writeFromSourceChunk(request, i * block, true, i * block,
                      bytes.data(), bytes.size()) == SessionCacheCoordinator::Result::Ok,
                  "seed backpressure cache");
        check(bounded->tryProtectRanges({{0, 2 * block}}, 1) == SessionByteCache::ProtectResult::Protected,
              "protect playback evidence");
        bounded->protectRead(2 * block);
        GObject* item = G_OBJECT(g_object_new(G_TYPE_OBJECT, nullptr));
        check(playback_session_cache_bind(reinterpret_cast<GstElement*>(item), bounded), "bind backpressure session");
        auto* binding = static_cast<PlaybackSessionSparseBinding*>(g_object_get_qdata(item,
            g_quark_from_static_string("playback-session-sparse-binding-v1")));
        gpointer file = binding->ops->create(binding->owner);
        const auto* pressure = binding->ops->backpressure;
        check(file && pressure, "bound session exposes segmented writer protocol");
        gpointer wait = pressure->acquire(file);
        check(wait && pressure->matches(file, wait), "wait handle retains the bound session identity");
        GstBuffer* chunk = gst_buffer_new();
        GST_BUFFER_OFFSET(chunk) = 3 * block;
        check(playback_session_cache_tag_buffer(chunk, request), "tag blocked segment");
        check(pressure->write_chunk(file, chunk, 3 * block, 0, 0, bytes.data(), bytes.size(), nullptr, &error) == 0 &&
              error && error->domain == PLAYBACK_SESSION_WAIT_WRITE_DOMAIN &&
              bounded->failure() == SessionCacheCoordinator::Failure::None,
              "protected capacity is an interruptible wait rather than a terminal error");
        g_clear_error(&error);
        const auto revision = pressure->revision(wait);
        check(bounded->tryClearProtection() && pressure->wait(wait, revision) == 0,
              "release wakes a writer even when it precedes the wait");
        check(pressure->write_chunk(file, chunk, 3 * block, 0, 0, bytes.data(), bytes.size(), nullptr, &error) == bytes.size() && !error,
              "same tagged segment is accepted after capacity returns");
        const auto next = bounded->beginRequest();
        check(next > request && pressure->write_chunk(file, chunk, 3 * block, 0, 0, bytes.data(), bytes.size(), nullptr, &error) == 0 &&
              error && error->domain == PLAYBACK_SESSION_STALE_WRITE_DOMAIN,
              "old tagged segment remains stale after a request change");
        g_clear_error(&error);
        bounded->cancel();
        pressure->release(wait);
        gst_buffer_unref(chunk);
        binding->ops->destroy(file);
        g_object_unref(item);
    }
    auto missingOwner = std::make_shared<SessionCacheCoordinator>(1024 * 1024);
    GObject* missingElement = G_OBJECT(g_object_new(G_TYPE_OBJECT, nullptr));
    check(playback_session_cache_bind(reinterpret_cast<GstElement*>(missingElement), missingOwner),
          "bind session for missing identity test");
    auto* missingBinding = static_cast<PlaybackSessionSparseBinding*>(g_object_get_qdata(missingElement,
        g_quark_from_static_string("playback-session-sparse-binding-v1")));
    gpointer missingFile = missingBinding->ops->create(missingBinding->owner);
    GstBuffer* untagged = gst_buffer_new();
    check(missingFile && untagged && missingBinding->ops->write(missingFile, untagged, 0, a, sizeof(a), nullptr, &error) == 0 &&
          error && missingOwner->failure() == SessionCacheCoordinator::Failure::MissingIdentity,
          "missing request identity is reported without caching bytes");
    g_clear_error(&error);
    gst_buffer_unref(untagged);
    missingBinding->ops->destroy(missingFile);
    g_object_unref(missingElement);
    std::puts("PASS GST cache binding: request identity, flush, element replacement and cancellation");
    std::fflush(stdout);
    return 0;
}
