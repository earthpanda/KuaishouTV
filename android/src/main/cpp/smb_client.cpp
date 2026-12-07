#include "smb_client.h"

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <fcntl.h>
#include <mutex>
#include <poll.h>
#include <utility>
#include <smb2/smb2.h>
#include <smb2/libsmb2.h>
#include <smb2/libsmb2-raw.h>
#include <smb2/libsmb2-dcerpc.h>
#include <smb2/libsmb2-dcerpc-srvsvc.h>

namespace {
// The pinned library maintains a process-global list when contexts are created
// or destroyed. Client operations themselves remain owned by one thread.
std::mutex contextLifecycle;
}

struct SmbClient::Result {
    bool done = false;
    int status = 0;
    void* data = nullptr;
};

SmbClient::SmbClient(SmbTarget target) : target_(std::move(target)) {}
SmbClient::~SmbClient() { reset(); }

void SmbClient::reset() {
    if (context_) {
        std::lock_guard<std::mutex> lock(contextLifecycle);
        smb2_destroy_context(context_);
    }
    context_ = nullptr;
    file_ = nullptr;
}

void SmbClient::complete(smb2_context*, int status, void* data, void* opaque) {
    auto& result = *static_cast<Result*>(opaque);
    result.status = status;
    result.data = data;
    result.done = true;
}

int SmbClient::failure(int result) {
    if (context_) {
        lastNtStatus_.store(static_cast<uint32_t>(smb2_get_nterror(context_)), std::memory_order_release);
    }
    reset(); // Aborts callbacks before their stack-owned Result leaves scope.
    return result;
}

int SmbClient::wait(Result& result, SmbReadTiming* timing) {
    using namespace std::chrono;
    return wait(result, steady_clock::now() + seconds(15), timing);
}

int SmbClient::wait(Result& result, std::chrono::steady_clock::time_point deadline, SmbReadTiming* timing) {
    using namespace std::chrono;
    std::vector<pollfd> addressFds;
    while (!result.done) {
        if (cancelled_.load(std::memory_order_acquire)) return failure(-ECANCELED);
        if (steady_clock::now() >= deadline) return failure(-ETIMEDOUT);
        size_t count = 0;
        int nextConnectionMs = -1;
        const auto* fds = smb2_get_fds(context_, &count, &nextConnectionMs);
        pollfd connectedFd{};
        auto* pollFds = &connectedFd;
        if (count > 1) {
            addressFds.resize(count);
            pollFds = addressFds.data();
        }
        const auto events = static_cast<short>(smb2_which_events(context_));
        for (size_t i = 0; i < count; ++i) pollFds[i] = {fds[i], events, 0};
        const int timeout = nextConnectionMs < 0 ? 250 : std::min(250, nextConnectionMs);
        const auto pollStarted = timing ? steady_clock::now() : steady_clock::time_point{};
        const int ready = poll(pollFds, count, timeout);
        const int pollError = errno;
        if (timing) {
            timing->pollUs += duration_cast<microseconds>(steady_clock::now() - pollStarted).count();
            ++timing->pollCalls;
        }
        if (ready < 0 && pollError == EINTR) continue;
        if (ready < 0) return failure(-pollError);
        if (ready == 0) {
            const bool nextAddressDue = nextConnectionMs >= 0 && nextConnectionMs <= timeout;
            const auto serviceStarted = timing ? steady_clock::now() : steady_clock::time_point{};
            const int rc = nextAddressDue ? smb2_service_fd(context_, -1, 0) : smb2_service(context_, 0);
            if (timing) timing->serviceUs += duration_cast<microseconds>(steady_clock::now() - serviceStarted).count();
            if (rc < 0) return failure(-EIO);
        } else {
            for (size_t i = 0; i < count; ++i) {
                const auto& fd = pollFds[i];
                if (fd.revents) {
                    const auto serviceStarted = timing ? steady_clock::now() : steady_clock::time_point{};
                    const int rc = smb2_service_fd(context_, fd.fd, fd.revents);
                    if (timing) timing->serviceUs += duration_cast<microseconds>(steady_clock::now() - serviceStarted).count();
                    if (rc < 0) return failure(-EIO);
                }
                if (result.done) break;
            }
        }
    }
    return result.status;
}

int SmbClient::connect() {
    if (context_ || cancelled_.load(std::memory_order_acquire)) return -EINVAL;
    lastNtStatus_.store(0, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lock(contextLifecycle);
        context_ = smb2_init_context();
    }
    if (!context_) return -ENOMEM;
    smb2_set_version(context_, SMB2_VERSION_ANY);
    smb2_set_security_mode(context_, SMB2_NEGOTIATE_SIGNING_ENABLED);
    smb2_set_timeout(context_, 15);
    smb2_set_user(context_, target_.user.c_str());
    // libsmb2 distinguishes anonymous authentication from an empty password.
    const bool anonymous = target_.user.empty() && target_.password.empty();
    smb2_set_password(context_, anonymous ? nullptr : target_.password.c_str());
    if (!target_.domain.empty()) smb2_set_domain(context_, target_.domain.c_str());
    Result result;
    int rc = smb2_connect_share_async(context_, target_.host.c_str(), target_.share.c_str(),
                                     nullptr, complete, &result);
    if (rc < 0) return failure(rc);
    rc = wait(result);
    return rc < 0 ? failure(rc) : 0;
}

int SmbClient::list(std::string path, std::vector<SmbEntry>& entries) {
    if (!context_) return -ENOTCONN;
    Result result;
    int rc = smb2_opendir_async(context_, path.c_str(), complete, &result);
    if (rc < 0) return rc;
    rc = wait(result);
    if (rc < 0) return rc;
    auto* directory = static_cast<smb2dir*>(result.data);
    if (!directory) return -EIO;
    while (auto* entry = smb2_readdir(context_, directory)) {
        if (!entry->name || std::string(entry->name) == "." || std::string(entry->name) == "..") continue;
        if (entry->st.smb2_type != SMB2_TYPE_DIRECTORY && entry->st.smb2_type != SMB2_TYPE_FILE) continue;
        entries.push_back({entry->name, entry->st.smb2_type == SMB2_TYPE_DIRECTORY,
                           entry->st.smb2_size, entry->st.smb2_mtime});
    }
    smb2_closedir(context_, directory);
    return 0;
}

int SmbClient::shares(std::vector<SmbEntry>& entries) {
    if (!context_) return -ENOTCONN;
    Result result;
    int rc = smb2_share_enum_async(context_, SHARE_INFO_1, complete, &result);
    if (rc < 0) return rc;
    rc = wait(result);
    if (rc < 0) return rc;
    auto* reply = static_cast<srvsvc_NetrShareEnum_rep*>(result.data);
    if (!reply) return -EIO;
    if (reply->status) {
        const int error = reply->status == 5 ? -EACCES : -EIO;
        smb2_free_data(context_, reply);
        return error;
    }
    const auto& list = reply->ses.ShareInfo.Level1;
    if (list.Buffer) {
        for (uint32_t i = 0; i < list.EntriesRead && i < list.Buffer->max_count; ++i) {
            const auto& share = list.Buffer->share_info_1[i];
            if ((share.type & 3u) == SHARE_TYPE_DISKTREE && !(share.type & SHARE_TYPE_HIDDEN) && share.netname.utf8)
                entries.push_back({share.netname.utf8, true, 0, 0});
        }
    }
    smb2_free_data(context_, reply);
    return 0;
}

int SmbClient::open(std::string path, uint64_t& size) {
    if (!context_ || file_) return -EINVAL;
    Result result;
    int rc = smb2_open_async(context_, path.c_str(), O_RDONLY, complete, &result);
    if (rc < 0) return rc;
    rc = wait(result);
    if (rc < 0) return rc;
    file_ = static_cast<smb2fh*>(result.data);
    if (!file_) return -EIO;
    smb2_stat_64 stat{};
    Result statResult;
    rc = smb2_fstat_async(context_, file_, &stat, complete, &statResult);
    if (rc < 0) return rc;
    rc = wait(statResult);
    if (rc < 0) return rc;
    size = stat.smb2_size;
    openedSize_ = size;
    return 0;
}

int SmbClient::read(uint64_t offset, uint8_t* data, uint32_t length, SmbReadTiming* timing) {
    if (!context_ || !file_ || (!data && length)) return -EINVAL;
    if (!length) return 0;
    const auto maxRead = smb2_get_max_read_size(context_);
    if (!maxRead) return -EIO;
    length = std::min(length, maxRead);
    Result result;
    const auto started = timing ? std::chrono::steady_clock::now() : std::chrono::steady_clock::time_point{};
    int rc = smb2_pread_async(context_, file_, data, length, offset, complete, &result);
    if (timing) {
        timing->submitUs += std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now() - started).count();
        if (rc >= 0) ++timing->requests;
    }
    if (rc < 0) return rc;
    return wait(result, timing);
}

int SmbClient::readPipelined(uint64_t offset, uint8_t* data, uint32_t length, SmbReadTiming* timing) {
    if (!context_ || !file_ || (!data && length)) return -EINVAL;
    if (!length) return 0;
    const uint32_t maxRead = smb2_get_max_read_size(context_);
    if (!maxRead) return -EIO;
    if (offset >= openedSize_ || length > openedSize_ - offset) return read(offset, data, length, timing);
    constexpr uint32_t maxRequests = 16;
    const uint32_t chunkSize = std::min<uint32_t>(maxRead, 64 * 1024);
    length = std::min(length, chunkSize * maxRequests);
    if (length <= chunkSize) return read(offset, data, length, timing);

    Result results[maxRequests];
    uint32_t sizes[maxRequests] = {};
    uint32_t count = 0;
    uint32_t issued = 0;
    while (issued < length) {
        sizes[count] = std::min(chunkSize, length - issued);
        const auto started = timing ? std::chrono::steady_clock::now() : std::chrono::steady_clock::time_point{};
        const int rc = smb2_pread_async(context_, file_, data + issued, sizes[count], offset + issued,
                                        complete, &results[count]);
        if (timing) {
            timing->submitUs += std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now() - started).count();
            if (rc >= 0) ++timing->requests;
        }
        if (rc < 0) return failure(rc);
        issued += sizes[count];
        ++count;
    }
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(15);
    uint32_t contiguous = 0;
    bool shortRead = false;
    for (uint32_t i = 0; i < count; ++i) {
        const int rc = wait(results[i], deadline, timing);
        if (rc < 0 || static_cast<uint32_t>(rc) > sizes[i]) return failure(rc < 0 ? rc : -EIO);
        if (!shortRead) {
            contiguous += static_cast<uint32_t>(rc);
            shortRead = static_cast<uint32_t>(rc) < sizes[i];
        }
    }
    return static_cast<int>(contiguous);
}

uint16_t SmbClient::dialect() const { return context_ ? smb2_get_dialect(context_) : 0; }
