#pragma once

/* ARMv7 Clang does not expose __int128, but supports a 128-bit C integer via
 * _BitInt. Keep the same width and signed arithmetic on both Android ABIs. */
#if defined(__SIZEOF_INT128__)
typedef __int128 PlaybackSessionWideInt;
#elif defined(__clang__) && defined(__BITINT_MAXWIDTH__) && __BITINT_MAXWIDTH__ >= 128
typedef signed _BitInt(128) PlaybackSessionWideInt;
#else
#error Playback session timestamp calculations require a signed 128-bit integer
#endif

static PlaybackSessionWideInt
playback_session_floor_scale(PlaybackSessionWideInt ticks, guint32 timescale)
{
  PlaybackSessionWideInt numerator = ticks * GST_SECOND;
  PlaybackSessionWideInt quotient = numerator / timescale;
  if (numerator % timescale < 0) --quotient;
  return quotient;
}
