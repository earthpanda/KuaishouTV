#include "../../main/cpp/session_cache_progress.h"

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <thread>

namespace {
void check(bool value, const char* message) {
    if (!value) { std::fprintf(stderr, "FAIL progress: %s\n", message); std::exit(1); }
}
void waitForWaiter(SessionCacheProgress& progress) {
    const auto until = std::chrono::steady_clock::now() + std::chrono::seconds(3);
    while (!progress.waiterActiveForTest() && std::chrono::steady_clock::now() < until)
        std::this_thread::yield();
    check(progress.waiterActiveForTest(), "writer reached the wait boundary");
}
}

int main() {
    SessionCacheProgress progress;
    check(progress.valid(), "create nonblocking wakeup");
    const auto old = progress.snapshot();
    check(progress.notify(), "signal progress before waiting");
    check(progress.waitAfter(old) == SessionCacheProgress::WaitResult::Changed,
          "progress occurring before wait is never missed");

    auto last = progress.snapshot();
    SessionCacheProgress::WaitResult first = SessionCacheProgress::WaitResult::Error;
    std::thread waiter([&] { first = progress.waitAfter(last); });
    waitForWaiter(progress);
    check(progress.waitAfter(last) == SessionCacheProgress::WaitResult::Busy,
          "a second writer cannot steal the first writer's notification");
    check(progress.notify(), "signal a waiting writer");
    waiter.join();
    check(first == SessionCacheProgress::WaitResult::Changed,
          "waiting writer wakes when the session advances");

    for (unsigned i = 0; i < 32; ++i) {
        last = progress.snapshot();
        first = SessionCacheProgress::WaitResult::Error;
        std::thread racing([&] { first = progress.waitAfter(last); });
        // Race notification with starting the wait; either order must wake.
        check(progress.notify(), "signal while waiter is starting");
        racing.join();
        check(first == SessionCacheProgress::WaitResult::Changed,
              "notification and wait startup cannot lose a wakeup");
    }
    {
        SessionCacheProgress failed;
        check(failed.valid(), "create failure test channel");
        auto outcome = SessionCacheProgress::WaitResult::Changed;
        std::thread waiting([&] { outcome = failed.waitAfter(failed.snapshot()); });
        waitForWaiter(failed);
        failed.failForTest();
        waiting.join();
        check(outcome == SessionCacheProgress::WaitResult::Error && !failed.notify(),
              "a broken notification channel cannot strand the writer");
    }
    std::puts("PASS session cache progress wakeup");
}
