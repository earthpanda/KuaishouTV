#include "../../main/cpp/session_text_index.h"
#include <cstdio>
#include <cstdlib>
#include <limits>

namespace {
void check(bool value, const char* reason) {
    if (!value) { std::fprintf(stderr, "FAIL text index: %s\n", reason); std::exit(1); }
}
}
int main() {
    using Index = SessionTextIndex;
    Index index(7);
    Index::Sample result{99, 2, 0, 1, 99};
    check(index.find(7, "source/003", 10, result) == Index::Result::Unknown, "unsealed index hidden");
    check(index.append(3, "source/003", {100, 2, 0, 8, 3}) &&
          index.append(3, "source/003", {102, 12, 8, 600, 3}) &&
          index.append(4, "source/004", {200, 13, 8, 600, 4}) && index.seal(true), "seal valid index");
    check(index.find(7, "source/003", 5, result) == Index::Result::Found && result.offset == 100 && result.size == 2,
          "empty timed text sample is addressable");
    check(index.find(7, "source/003", 8, result) == Index::Result::Found && result.offset == 102,
          "half-open start selects next sample");
    check(index.find(7, "source/004", 220, result) == Index::Result::Found && result.offset == 200,
          "selected stream identifies its own sample");
    check(index.find(7, "source/004", 7, result) == Index::Result::Gap &&
          index.find(7, "source/004", 600, result) == Index::Result::Gap, "known gaps and end are empty");
    check(index.find(8, "source/003", 10, result) == Index::Result::Unknown &&
          index.find(7, "other/003", 10, result) == Index::Result::Unknown, "old source or unknown stream is never reused");
    Index interleaved(7);
    check(interleaved.append(3, "source/003", {100, 2, 0, 8, 3}) &&
          interleaved.append(4, "source/004", {200, 2, 0, 8, 4}) &&
          interleaved.append(3, "source/003", {102, 12, 8, 600, 3}) &&
          interleaved.append(4, "source/004", {202, 13, 8, 600, 4}) && interleaved.seal(true) &&
          interleaved.find(7, "source/003", 220, result) == Index::Result::Found && result.offset == 102 &&
          interleaved.find(7, "source/004", 220, result) == Index::Result::Found && result.offset == 202,
          "switching back to an earlier track preserves its sample order and identity");
    Index wrongId(7);
    check(wrongId.append(3, "source/003", {100, 2, 0, 8, 3}) &&
          !wrongId.append(4, "source/003", {102, 12, 8, 600, 4}) && !wrongId.seal(true),
          "cached track still rejects a different track identity");
    Index overlap(1);
    check(overlap.append(1, "one", {1, 3, 0, 10, 1}) &&
          !overlap.append(1, "one", {4, 3, 9, 20, 1}) && !overlap.seal(true) &&
          overlap.find(1, "one", 5, result) == Index::Result::Unknown, "overlap invalidates the whole index");
    Index duplicate(1);
    check(duplicate.append(1, "one", {1, 3, 0, 10, 1}) &&
          !duplicate.append(1, "other", {4, 3, 0, 10, 1}) && !duplicate.seal(true), "ambiguous track identity rejected");
    Index failed(1);
    check(failed.append(1, "one", {1, 3, 0, 10, 1}) && !failed.seal(false) &&
          failed.find(1, "one", 5, result) == Index::Result::Unknown, "partial extraction discarded");
    Index bounds(1);
    check(!bounds.append(1, "one", {std::numeric_limits<uint64_t>::max(), 3, 0, 10, 1}) &&
          !bounds.seal(true), "overflowing byte range rejected");
    std::puts("PASS session text index");
}
