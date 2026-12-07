#include <stdint.h>
#include <stdio.h>
typedef uint32_t guint32;
#define GST_SECOND UINT64_C(1000000000)
#include "../../main/cpp/session_wide_time.h"

static int check(PlaybackSessionWideInt ticks, guint32 scale, uint64_t high, uint64_t low) {
  PlaybackSessionWideInt result = playback_session_floor_scale(ticks, scale);
  if ((uint64_t)(result >> 64) != high || (uint64_t)result != low) {
    puts("FAIL wide timestamp scaling");
    return 1;
  }
  return 0;
}

int main(void) {
  PlaybackSessionWideInt max_u64 = UINT64_MAX;
  int failures = 0;
  failures += check(-1, 3, UINT64_MAX, UINT64_C(0xffffffffec21bcaa));
  failures += check(-2, 3, UINT64_MAX, UINT64_C(0xffffffffd8437955));
  failures += check(1, 3, 0, UINT64_C(0x13de4355));
  failures += check(2, 3, 0, UINT64_C(0x27bc86aa));
  failures += check(max_u64, 1, UINT64_C(0x3b9ac9ff), UINT64_C(0xffffffffc4653600));
  failures += check(-max_u64, 3, UINT64_C(0xffffffffec21bcaa), UINT64_C(0xaaaaaaaabe88ee00));
  failures += check(max_u64, UINT32_MAX, 0, UINT64_C(0x3b9aca003b9aca00));
  if (!failures) puts("PASS wide timestamp scaling");
  return failures ? 1 : 0;
}
