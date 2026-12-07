#include "smb_input.h"

#include <algorithm>
#include <atomic>
#include <array>
#include <cerrno>
#include <chrono>
#include <climits>
#include <condition_variable>
#include <cstring>
#include <map>
#include <mutex>
#include <thread>
#include <vector>
#include <android/log.h>
#include <gst/base/gstbasesrc.h>

namespace {
std::mutex registryMutex;
std::map<std::string, std::shared_ptr<SmbTarget>> registry;
std::atomic<uint64_t> nextId{1};
std::atomic<uint64_t> nextSourceId{1};
constexpr const char* PREFIX = "playbacksmb://";
constexpr uint32_t PROBE_READ_BYTES = 64 * 1024;
constexpr uint32_t PARALLEL_BLOCK_BYTES = 4 * 1024 * 1024;
constexpr uint32_t PARALLEL_CONNECTIONS = 2;
constexpr uint32_t PARALLEL_BYTES_PER_CONNECTION = PARALLEL_BLOCK_BYTES / PARALLEL_CONNECTIONS;
constexpr auto READ_STARVATION = std::chrono::milliseconds(350);
constexpr uint32_t RESUME_BYTES = 512 * 1024;

struct ParallelWindow {
    struct Lane {
        uint32_t ready = 0;
        int error = 0;
        gint64 finishedUs = 0;
        SmbReadTiming timing;
    };

    uint64_t start;
    uint64_t miss;
    bool prefetched;
    bool deliveryLogged = false;
    gint64 startedUs = g_get_monotonic_time();
    std::vector<uint8_t> bytes;
    std::mutex mutex;
    std::condition_variable changed;
    std::array<Lane, PARALLEL_CONNECTIONS> lanes{};
    std::array<std::thread, PARALLEL_CONNECTIONS> workers;
    std::array<std::shared_ptr<SmbClient>, PARALLEL_CONNECTIONS> clients;

    ParallelWindow(uint64_t offset, uint32_t size, uint64_t index, bool ahead,
                   const std::vector<std::shared_ptr<SmbClient>>& connections)
        : start(offset), miss(index), prefetched(ahead), bytes(size),
          clients{connections[0], connections[1]} {}

    ~ParallelWindow() { join(); }

    void join() {
        for (auto& worker : workers) if (worker.joinable()) worker.join();
    }

    uint32_t laneSize(uint32_t index) const {
        const auto begin = std::min<size_t>(index * PARALLEL_BYTES_PER_CONNECTION, bytes.size());
        return std::min<size_t>(PARALLEL_BYTES_PER_CONNECTION, bytes.size() - begin);
    }

    // Call with mutex held. A gap in lane zero hides the later lane's data.
    uint32_t contiguous() const {
        return lanes[0].ready + (lanes[0].ready == laneSize(0) ? lanes[1].ready : 0);
    }

    int error() const { return lanes[0].error ? lanes[0].error : lanes[1].error; }

    bool finished() const { return lanes[0].finishedUs && lanes[1].finishedUs; }

    void launch() {
        try {
            for (uint32_t i = 0; i < workers.size(); ++i) {
                workers[i] = std::thread([this, i] {
                    const uint32_t amount = laneSize(i);
                    const uint32_t begin = i * PARALLEL_BYTES_PER_CONNECTION;
                    uint32_t ready = 0;
                    int result = 0;
                    SmbReadTiming timing;
                    try {
                        while (ready < amount) {
                            result = clients[i]->readPipelined(start + begin + ready,
                                bytes.data() + begin + ready, amount - ready, &timing);
                            if (result <= 0) break;
                            ready += static_cast<uint32_t>(result);
                            {
                                std::lock_guard<std::mutex> lock(mutex);
                                lanes[i].ready = ready;
                            }
                            changed.notify_one();
                        }
                    } catch (...) { result = -ENOMEM; }
                    {
                        std::lock_guard<std::mutex> lock(mutex);
                        lanes[i].error = result < 0 ? result : (ready == amount ? 0 : -EIO);
                        lanes[i].finishedUs = g_get_monotonic_time();
                        lanes[i].timing = timing;
                    }
                    changed.notify_one();
                });
            }
        } catch (...) {
            for (auto& client : clients) client->cancel();
            join();
            throw;
        }
    }
};

struct SourceState {
    struct CacheBlock { uint64_t start = 0; uint64_t used = 0; std::vector<uint8_t> bytes; };
    std::mutex mutex;
    std::string uri;
    std::shared_ptr<SmbTarget> target;
    std::vector<std::shared_ptr<SmbClient>> clients;
    std::atomic<bool> flushing{false};
    uint64_t size = 0;
    // The demuxer can alternate between a small read in one region and a
    // video sample spanning two adjacent windows in another region.
    CacheBlock cache[3];
    // The streaming thread owns the current window. The shared reference lets unlock wake it.
    std::shared_ptr<ParallelWindow> window;
    uint64_t sequentialEnd = G_MAXUINT64;
    uint64_t cacheClock = 0;
    uint64_t delivered = 0;
    uint64_t fetched = 0;
    uint64_t misses = 0;
    uint64_t sourceId = 0;
    gint64 readUs = 0;
    gint64 maxBlockUs = 0;
    gint64 lastReadLogUs = 0;
    gint64 lastReadEndUs = 0;
    gint64 lastTimingLogUs = 0;
};

std::shared_ptr<SmbTarget> findTarget(const std::string& uri) {
    std::lock_guard<std::mutex> lock(registryMutex);
    const auto found = registry.find(uri);
    return found == registry.end() ? nullptr : found->second;
}

int openClient(SourceState& state) {
    const gint64 startedUs = g_get_monotonic_time();
    auto client = std::make_shared<SmbClient>(*state.target);
    {
        std::lock_guard<std::mutex> lock(state.mutex);
        if (state.flushing.load(std::memory_order_acquire)) return -ECANCELED;
        state.clients = {client};
    }
    int result = client->connect();
    const gint64 connectedUs = g_get_monotonic_time();
    uint64_t size = 0;
    if (!result) result = client->open(state.target->path, size);
    const gint64 openedUs = g_get_monotonic_time();
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSmb",
        "event=primary_open source=%" G_GUINT64_FORMAT " connect_ms=%" G_GINT64_FORMAT
        " open_ms=%" G_GINT64_FORMAT " bytes=%" G_GUINT64_FORMAT " dialect=%u result=%d",
        static_cast<guint64>(state.sourceId), (connectedUs - startedUs) / 1000,
        (openedUs - connectedUs) / 1000, static_cast<guint64>(size), static_cast<unsigned>(client->dialect()), result);
    if (result) return result;
    state.size = size;
    // Small files do not benefit enough to justify additional connections.
    if (size < 8 * 1024 * 1024) return 0;

    int secondaryResult = -ENOMEM;
    uint64_t secondarySize = 0;
    try {
        auto secondary = std::make_shared<SmbClient>(*state.target);
        {
            std::lock_guard<std::mutex> lock(state.mutex);
            if (state.flushing.load(std::memory_order_acquire)) return -ECANCELED;
            state.clients.push_back(secondary);
        }
        secondaryResult = secondary->connect();
        if (!secondaryResult) secondaryResult = secondary->open(state.target->path, secondarySize);
    } catch (...) { secondaryResult = -ENOMEM; }
    if (state.flushing.load(std::memory_order_acquire)) return -ECANCELED;
    const bool usable = !secondaryResult && secondarySize == size;
    if (!usable) {
        std::lock_guard<std::mutex> lock(state.mutex);
        state.clients.resize(1); // Keep the successful primary connection.
    }
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSmb",
        "event=read_connections source=%" G_GUINT64_FORMAT " connections=%d setup_ms=%" G_GINT64_FORMAT
        " secondary_result=%d size_match=%d",
        static_cast<guint64>(state.sourceId), usable ? static_cast<int>(PARALLEL_CONNECTIONS) : 1,
        (g_get_monotonic_time() - openedUs) / 1000, secondaryResult, secondarySize == size ? 1 : 0);
    return result;
}

int readRange(const std::shared_ptr<SmbClient>& client, uint64_t offset, uint8_t* data,
              uint32_t length, const std::atomic<bool>& flushing, bool pipelined = false,
              SmbReadTiming* timing = nullptr) {
    uint32_t received = 0;
    while (received < length && !flushing.load(std::memory_order_acquire)) {
        int count = pipelined
            ? client->readPipelined(offset + received, data + received, length - received, timing)
            : client->read(offset + received, data + received, length - received, timing);
        if (count < 0) return count;
        if (!count) break;
        received += static_cast<uint32_t>(count);
    }
    return static_cast<int>(received);
}

SourceState::CacheBlock& oldestBlock(SourceState& state) {
    return *std::min_element(std::begin(state.cache), std::end(state.cache),
        [](const auto& left, const auto& right) {
            return (left.bytes.empty() ? 0 : left.used) < (right.bytes.empty() ? 0 : right.used);
        });
}

std::shared_ptr<ParallelWindow> startWindow(SourceState& state, uint64_t start, bool ahead,
                                          const std::vector<std::shared_ptr<SmbClient>>& clients) {
    const auto size = static_cast<uint32_t>(std::min<uint64_t>(PARALLEL_BLOCK_BYTES, state.size - start));
    auto window = std::make_shared<ParallelWindow>(start, size, ++state.misses, ahead, clients);
    {
        std::lock_guard<std::mutex> lock(state.mutex);
        if (state.flushing.load(std::memory_order_acquire)) return {};
        state.window = window;
    }
    window->launch();
    return window;
}

int finishWindow(SourceState& state, const std::shared_ptr<ParallelWindow>& window) {
    window->join();
    {
        std::lock_guard<std::mutex> lock(state.mutex);
        state.window.reset();
    }
    if (state.flushing.load(std::memory_order_acquire)) return -ECANCELED;
    const int error = window->error();
    const auto finishedUs = std::max(window->lanes[0].finishedUs, window->lanes[1].finishedUs);
    const auto elapsedUs = finishedUs - window->startedUs;
    const auto received = window->lanes[0].ready + window->lanes[1].ready;
    const auto gapUs = state.lastReadEndUs ? window->startedUs - state.lastReadEndUs : 0;
    state.lastReadEndUs = finishedUs;
    state.readUs += elapsedUs;
    state.maxBlockUs = std::max(state.maxBlockUs, elapsedUs);
    state.fetched += received;
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSmb",
        "event=read_window source=%" G_GUINT64_FORMAT " miss=%" G_GUINT64_FORMAT
        " mode=%s offset=%" G_GUINT64_FORMAT " window=%zu bytes=%u read_ms=%" G_GINT64_FORMAT
        " result=%d start_us=%" G_GINT64_FORMAT " end_us=%" G_GINT64_FORMAT
        " gap_us=%" G_GINT64_FORMAT " total_fetched=%" G_GUINT64_FORMAT
        " total_delivered=%" G_GUINT64_FORMAT,
        state.sourceId, window->miss, window->prefetched ? "prefetch" : "parallel",
        window->start, window->bytes.size(), received, elapsedUs / 1000, error,
        window->startedUs, finishedUs, gapUs, state.fetched, state.delivered);
    for (uint32_t i = 0; i < window->lanes.size(); ++i) {
        const auto& lane = window->lanes[i];
        __android_log_print(ANDROID_LOG_INFO, "PlaybackSmb",
            "event=read_worker source=%" G_GUINT64_FORMAT " miss=%" G_GUINT64_FORMAT
            " worker=%u finish_before_window_us=%" G_GINT64_FORMAT " submit_us=%" G_GUINT64_FORMAT
            " poll_us=%" G_GUINT64_FORMAT " service_us=%" G_GUINT64_FORMAT " requests=%u result=%d",
            state.sourceId, window->miss, i, finishedUs - lane.finishedUs,
            lane.timing.submitUs, lane.timing.pollUs, lane.timing.serviceUs, lane.timing.requests, lane.error);
    }
    if (!error) {
        auto& block = oldestBlock(state);
        block = {window->start, ++state.cacheClock, std::move(window->bytes)};
    }
    return error;
}

void postBuffering(GstBaseSrc* base, SourceState& state, const ParallelWindow& window,
                   int percent, uint32_t ready) {
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSmb",
        "event=read_buffer source=%" G_GUINT64_FORMAT " miss=%" G_GUINT64_FORMAT
        " at_us=%" G_GINT64_FORMAT " percent=%d contiguous_bytes=%u total_delivered=%" G_GUINT64_FORMAT,
        state.sourceId, window.miss, g_get_monotonic_time(), percent, ready, state.delivered);
    gst_element_post_message(GST_ELEMENT(base), gst_message_new_buffering(GST_OBJECT(base), percent));
}

int copyWindow(GstBaseSrc* base, SourceState& state, ParallelWindow& window, uint64_t position,
               uint8_t* output, uint32_t requested) {
    const auto requestedUs = g_get_monotonic_time();
    const auto relative = static_cast<uint32_t>(position - window.start);
    const auto end = static_cast<uint32_t>(std::min<uint64_t>(window.bytes.size(),
        static_cast<uint64_t>(relative) + requested));
    const bool steady = state.sequentialEnd == position && state.delivered >= PARALLEL_BLOCK_BYTES;
    std::unique_lock<std::mutex> lock(window.mutex);
    bool buffering = false;
    auto ready = [&] {
        return window.contiguous() >= end || window.error() ||
            state.flushing.load(std::memory_order_acquire);
    };
    if (steady && !window.changed.wait_for(lock, READ_STARVATION, ready)) {
        buffering = true;
        auto available = window.contiguous();
        lock.unlock();
        postBuffering(base, state, window, 0, available);
        lock.lock();
        const auto resume = static_cast<uint32_t>(std::min<uint64_t>(window.bytes.size(),
            std::max<uint64_t>(end, static_cast<uint64_t>(relative) + RESUME_BYTES)));
        window.changed.wait(lock, [&] { return window.contiguous() >= resume || window.error() ||
            state.flushing.load(std::memory_order_acquire); });
    } else {
        window.changed.wait(lock, ready);
    }
    const auto available = window.contiguous();
    const auto count = end - relative;
    int result = state.flushing.load(std::memory_order_acquire) ? -ECANCELED : window.error();
    if (!result || (result != -ECANCELED && available >= end)) {
        std::memcpy(output, window.bytes.data() + relative, count);
        result = static_cast<int>(count);
    }
    lock.unlock();
    if (result > 0 && !window.deliveryLogged) {
        window.deliveryLogged = true;
        const auto deliveredUs = g_get_monotonic_time();
        __android_log_print(ANDROID_LOG_INFO, "PlaybackSmb",
            "event=read_delivery source=%" G_GUINT64_FORMAT " miss=%" G_GUINT64_FORMAT
            " at_us=%" G_GINT64_FORMAT " wait_us=%" G_GINT64_FORMAT
            " bytes=%d contiguous_bytes=%u window=%zu",
            state.sourceId, window.miss, deliveredUs, deliveredUs - requestedUs,
            result, available, window.bytes.size());
    }
    if (buffering) postBuffering(base, state, window, 100, available);
    return result;
}

void cancelReads(SourceState& state) {
    state.flushing.store(true, std::memory_order_release);
    std::shared_ptr<ParallelWindow> window;
    {
        std::lock_guard<std::mutex> lock(state.mutex);
        for (auto& client : state.clients) client->cancel();
        window = state.window;
    }
    if (window) {
        std::lock_guard<std::mutex> lock(window->mutex);
        window->changed.notify_one();
    }
}

void clearReads(SourceState& state) {
    std::shared_ptr<ParallelWindow> window;
    std::vector<std::shared_ptr<SmbClient>> clients;
    {
        std::lock_guard<std::mutex> lock(state.mutex);
        window = std::move(state.window);
        clients = std::move(state.clients);
    }
    for (auto& client : clients) client->cancel();
    if (window) window->join();
    for (auto& block : state.cache) block.bytes.clear();
    state.sequentialEnd = G_MAXUINT64;
}

}

typedef struct { GstBaseSrc parent; SourceState* state; } GstPlaybackSmbSource;
typedef struct { GstBaseSrcClass parent; } GstPlaybackSmbSourceClass;
static void smb_uri_interface_init(gpointer interface, gpointer);
G_DEFINE_TYPE_WITH_CODE(GstPlaybackSmbSource, gst_playback_smb_source, GST_TYPE_BASE_SRC,
    G_IMPLEMENT_INTERFACE(GST_TYPE_URI_HANDLER, smb_uri_interface_init))

static gboolean source_start(GstBaseSrc* base) {
    auto* source = reinterpret_cast<GstPlaybackSmbSource*>(base);
    auto& state = *source->state;
    state.sourceId = nextSourceId.fetch_add(1, std::memory_order_relaxed);
    state.delivered = state.fetched = state.misses = 0;
    state.readUs = state.maxBlockUs = state.lastReadLogUs = state.lastReadEndUs = state.lastTimingLogUs = 0;
    state.flushing.store(false, std::memory_order_release);
    state.target = findTarget(state.uri);
    if (!state.target || openClient(state) != 0) {
        if (!state.flushing.load(std::memory_order_acquire))
            GST_ELEMENT_ERROR(source, RESOURCE, OPEN_READ, ("Unable to open SMB input"), (nullptr));
        return FALSE;
    }
    return TRUE;
}

static gboolean source_stop(GstBaseSrc* base) {
    auto& state = *reinterpret_cast<GstPlaybackSmbSource*>(base)->state;
    cancelReads(state);
    clearReads(state);
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSmb",
        "event=source_stop source=%" G_GUINT64_FORMAT " delivered=%" G_GUINT64_FORMAT
        " fetched=%" G_GUINT64_FORMAT " misses=%" G_GUINT64_FORMAT " read_ms=%" G_GINT64_FORMAT
        " max_block_ms=%" G_GINT64_FORMAT,
        static_cast<guint64>(state.sourceId), static_cast<guint64>(state.delivered),
        static_cast<guint64>(state.fetched), static_cast<guint64>(state.misses),
        state.readUs / 1000, state.maxBlockUs / 1000);
    state.target.reset();
    return TRUE;
}

static gboolean source_size(GstBaseSrc* base, guint64* size) {
    auto& state = *reinterpret_cast<GstPlaybackSmbSource*>(base)->state;
    if (!state.target) return FALSE;
    *size = state.size;
    return TRUE;
}

static GstFlowReturn source_fill(GstBaseSrc* base, guint64 offset, guint length, GstBuffer* buffer) {
    auto* source = reinterpret_cast<GstPlaybackSmbSource*>(base);
    auto& state = *source->state;
    if (offset > G_MAXINT64 || length > static_cast<guint64>(G_MAXINT64) - offset) return GST_FLOW_ERROR;
    if (state.flushing.load(std::memory_order_acquire)) return GST_FLOW_FLUSHING;
    std::vector<std::shared_ptr<SmbClient>> clients;
    {
        std::lock_guard<std::mutex> lock(state.mutex);
        clients = state.clients;
    }
    if (clients.empty()) {
        __android_log_print(ANDROID_LOG_INFO, "PlaybackSmb",
            "event=reopen source=%" G_GUINT64_FORMAT, static_cast<guint64>(state.sourceId));
        if (openClient(state) != 0) return state.flushing ? GST_FLOW_FLUSHING : GST_FLOW_ERROR;
        std::lock_guard<std::mutex> lock(state.mutex);
        clients = state.clients;
    }
    GstMapInfo mapped{};
    if (!gst_buffer_map(buffer, &mapped, GST_MAP_WRITE)) return GST_FLOW_ERROR;
    if (mapped.size < length) { gst_buffer_unmap(buffer, &mapped); return GST_FLOW_ERROR; }
    guint total = 0;
    int error = 0;
    const bool parallel = clients.size() == PARALLEL_CONNECTIONS;
    try {
        while (total < length && !state.flushing.load(std::memory_order_acquire)) {
            const uint64_t position = offset + total;
            if (position >= state.size) break;

            // Only this streaming thread starts or settles windows. Unlock takes
            // a shared copy under the state mutex to cancel and wake the reader.
            auto window = state.window;
            if (window) {
                bool finished;
                {
                    std::lock_guard<std::mutex> lock(window->mutex);
                    finished = window->finished();
                }
                if (finished) {
                    error = finishWindow(state, window);
                    if (error) break;
                    window.reset();
                }
            }

            SourceState::CacheBlock* block = nullptr;
            for (auto& candidate : state.cache) {
                if (position >= candidate.start && position - candidate.start < candidate.bytes.size()) {
                    block = &candidate;
                    break;
                }
            }
            if (block) {
                block->used = ++state.cacheClock;
                const auto within = static_cast<size_t>(position - block->start);
                const auto count = std::min<size_t>(length - total, block->bytes.size() - within);
                std::memcpy(mapped.data + total, block->bytes.data() + within, count);
                total += static_cast<guint>(count);
                const uint64_t next = block->start + block->bytes.size();
                // An isolated container probe must not trigger sequential prefetch.
                if (parallel && block->bytes.size() == PARALLEL_BLOCK_BYTES) {
                    if (!window && state.sequentialEnd == position && within + count >= RESUME_BYTES &&
                        next < state.size && std::none_of(std::begin(state.cache), std::end(state.cache),
                            [next](const auto& cached) {
                                return cached.start == next && !cached.bytes.empty();
                            })) {
                        startWindow(state, next, true, clients);
                    }
                    state.sequentialEnd = position + count;
                }
                continue;
            }
            if (window) {
                if (position >= window->start && position - window->start < window->bytes.size()) {
                    const int count = copyWindow(base, state, *window, position, mapped.data + total, length - total);
                    if (count < 0) { error = count; break; }
                    total += static_cast<guint>(count);
                    state.sequentialEnd = position + count;
                    continue;
                }
                error = finishWindow(state, window);
                if (error) break;
                continue;
            }

            const bool adjacent = std::any_of(std::begin(state.cache), std::end(state.cache),
                [position](const SourceState::CacheBlock& candidate) {
                    return !candidate.bytes.empty() && position >= candidate.start &&
                        position - candidate.start <= candidate.bytes.size() + PROBE_READ_BYTES;
                });
            // A TS duration scan near EOF can request close to 64 KiB at once.
            const bool probe = parallel && length - total <= PROBE_READ_BYTES && !adjacent;
            if (parallel && !probe) {
                const uint64_t start = position / PARALLEL_BLOCK_BYTES * PARALLEL_BLOCK_BYTES;
                if (!startWindow(state, start, false, clients)) break;
                continue;
            }

            const uint64_t desired = probe ? PROBE_READ_BYTES : std::min<uint64_t>(512 * 1024,
                std::max<uint64_t>(256 * 1024, length - total));
            const auto amount = static_cast<uint32_t>(std::min<uint64_t>(desired, state.size - position));
            auto& read = oldestBlock(state);
            read.bytes.resize(amount);
            read.start = position;
            const auto readStarted = g_get_monotonic_time();
            const int count = readRange(clients.front(), position, read.bytes.data(), amount,
                state.flushing, !probe && state.size >= 8 * 1024 * 1024);
            const auto readFinished = g_get_monotonic_time();
            const auto elapsed = readFinished - readStarted;
            const auto gap = state.lastReadEndUs ? readStarted - state.lastReadEndUs : 0;
            state.lastReadEndUs = readFinished;
            state.readUs += elapsed;
            state.maxBlockUs = std::max(state.maxBlockUs, elapsed);
            ++state.misses;
            state.fetched += std::max(0, count);
            if (count < 0 || state.misses <= 8 || readFinished - state.lastReadLogUs >= 2 * G_USEC_PER_SEC) {
                state.lastReadLogUs = readFinished;
                __android_log_print(ANDROID_LOG_INFO, "PlaybackSmb",
                    "event=read_window source=%" G_GUINT64_FORMAT " miss=%" G_GUINT64_FORMAT
                    " mode=%s offset=%" G_GUINT64_FORMAT " window=%u bytes=%d read_ms=%" G_GINT64_FORMAT
                    " result=%d start_us=%" G_GINT64_FORMAT " end_us=%" G_GINT64_FORMAT
                    " gap_us=%" G_GINT64_FORMAT " total_fetched=%" G_GUINT64_FORMAT
                    " total_delivered=%" G_GUINT64_FORMAT,
                    state.sourceId, state.misses, probe ? "probe" : "single", position, amount,
                    std::max(0, count), elapsed / 1000, std::min(0, count), readStarted, readFinished,
                    gap, state.fetched, state.delivered);
            }
            if (count <= 0) {
                read.bytes.clear();
                error = count;
                break;
            }
            read.bytes.resize(count);
        }
    } catch (...) { error = -ENOMEM; }
    gst_buffer_unmap(buffer, &mapped);
    if (state.flushing.load(std::memory_order_acquire)) return GST_FLOW_FLUSHING;
    if (error) {
        GST_ELEMENT_ERROR(source, RESOURCE, READ, ("Unable to read SMB input"), ("code=%d", error));
        return GST_FLOW_ERROR;
    }
    if (!total && length) return GST_FLOW_EOS;
    gst_buffer_resize(buffer, 0, total);
    state.delivered += total;
    GST_BUFFER_OFFSET(buffer) = offset;
    GST_BUFFER_OFFSET_END(buffer) = offset + total;
    return GST_FLOW_OK;
}

static gboolean source_unlock(GstBaseSrc* base) {
    auto& state = *reinterpret_cast<GstPlaybackSmbSource*>(base)->state;
    __android_log_print(ANDROID_LOG_INFO, "PlaybackSmb",
        "event=cancel source=%" G_GUINT64_FORMAT, state.sourceId);
    cancelReads(state);
    return TRUE;
}

static gboolean source_unlock_stop(GstBaseSrc* base) {
    auto& state = *reinterpret_cast<GstPlaybackSmbSource*>(base)->state;
    clearReads(state);
    state.flushing.store(false, std::memory_order_release);
    return TRUE;
}

static void source_finalize(GObject* object) {
    auto* source = reinterpret_cast<GstPlaybackSmbSource*>(object);
    cancelReads(*source->state);
    clearReads(*source->state);
    delete source->state;
    G_OBJECT_CLASS(gst_playback_smb_source_parent_class)->finalize(object);
}

static void gst_playback_smb_source_class_init(GstPlaybackSmbSourceClass* klass) {
    auto* element = GST_ELEMENT_CLASS(klass);
    auto* base = GST_BASE_SRC_CLASS(klass);
    G_OBJECT_CLASS(klass)->finalize = source_finalize;
    gst_element_class_set_static_metadata(element, "SMB source", "Source/Network",
        "Random-access reads from a session-owned SMB target", "PlaybackSDK");
    static GstStaticPadTemplate pad = GST_STATIC_PAD_TEMPLATE("src", GST_PAD_SRC, GST_PAD_ALWAYS, GST_STATIC_CAPS_ANY);
    gst_element_class_add_static_pad_template(element, &pad);
    base->start = source_start;
    base->stop = source_stop;
    base->get_size = source_size;
    base->is_seekable = [](GstBaseSrc*) -> gboolean { return TRUE; };
    base->fill = source_fill;
    base->unlock = source_unlock;
    base->unlock_stop = source_unlock_stop;
}

static void gst_playback_smb_source_init(GstPlaybackSmbSource* source) {
    source->state = new SourceState();
    gst_base_src_set_format(GST_BASE_SRC(source), GST_FORMAT_BYTES);
}

static GstURIType uri_type(GType) { return GST_URI_SRC; }
static const gchar* const* uri_protocols(GType) {
    static const gchar* protocols[] = {"playbacksmb", nullptr};
    return protocols;
}
static gchar* uri_get(GstURIHandler* handler) {
    return g_strdup(reinterpret_cast<GstPlaybackSmbSource*>(handler)->state->uri.c_str());
}
static gboolean uri_set(GstURIHandler* handler, const gchar* uri, GError** error) {
    if (!uri || !g_str_has_prefix(uri, PREFIX) || !findTarget(uri)) {
        g_set_error_literal(error, GST_URI_ERROR, GST_URI_ERROR_BAD_URI, "Invalid SMB session URI");
        return FALSE;
    }
    reinterpret_cast<GstPlaybackSmbSource*>(handler)->state->uri = uri;
    return TRUE;
}
static void smb_uri_interface_init(gpointer interface, gpointer) {
    auto* uri = static_cast<GstURIHandlerInterface*>(interface);
    uri->get_type = uri_type;
    uri->get_protocols = uri_protocols;
    uri->get_uri = uri_get;
    uri->set_uri = uri_set;
}

std::string playback_smb_register(std::shared_ptr<SmbTarget> target) {
    static gsize registered = 0;
    if (g_once_init_enter(&registered)) {
        GstElementFactory* existing = gst_element_factory_find("playbacksmbsrc");
        const gboolean success = existing || gst_element_register(nullptr, "playbacksmbsrc", GST_RANK_PRIMARY,
            gst_playback_smb_source_get_type());
        if (existing) gst_object_unref(existing);
        g_once_init_leave(&registered, success ? 1 : 2);
    }
    if (registered != 1 || !target) return {};
    const std::string uri = std::string(PREFIX) + std::to_string(nextId.fetch_add(1));
    std::lock_guard<std::mutex> lock(registryMutex);
    registry.emplace(uri, std::move(target));
    return uri;
}

void playback_smb_unregister(const std::string& uri) {
    std::lock_guard<std::mutex> lock(registryMutex);
    registry.erase(uri);
}
