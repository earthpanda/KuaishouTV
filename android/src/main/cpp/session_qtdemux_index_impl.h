/* Included after the pinned qtdemux.c so its private index stays owned by the
 * demuxer. The caller supplies PLAYBACK_QT_INDEX_SYMBOL for production/test. */

#include "session_wide_time.h"

gboolean
PLAYBACK_QT_INDEX_SYMBOL(GstElement *element, PlaybackSessionIndexSampleFn callback, gpointer context)
{
  GstQTDemux *demux;
  guint video_count = 0, audio_count = 0, i;
  if (!element || !callback || !GST_IS_QTDEMUX(element)) return FALSE;
  demux = GST_QTDEMUX(element);
  if (demux->fragmented || !demux->pullbased) return FALSE;
  for (i = 0; i < QTDEMUX_N_STREAMS(demux); ++i) {
    QtDemuxStream *track = QTDEMUX_NTH_STREAM(demux, i);
    if (track->subtype != FOURCC_vide && track->subtype != FOURCC_soun) continue;
    if (track->protected || track->stsd_entries_length != 1 || !track->timescale || !track->n_samples || track->n_samples > 1000000 ||
        track->n_segments != 1 || !track->segments || QTSEGMENT_IS_EMPTY(&track->segments[0]) ||
        track->segments[0].rate != 1.0 || !GST_CLOCK_TIME_IS_VALID(track->segments[0].time)) return FALSE;
    if (track->subtype == FOURCC_vide) ++video_count; else ++audio_count;
  }
  if (video_count != 1 || audio_count != 1 || !qtdemux_ensure_index(demux)) return FALSE;
  for (i = 0; i < QTDEMUX_N_STREAMS(demux); ++i) {
    QtDemuxStream *track = QTDEMUX_NTH_STREAM(demux, i);
    QtDemuxSegment *segment;
    guint j;
    if (track->subtype != FOURCC_vide && track->subtype != FOURCC_soun) continue;
    segment = &track->segments[0];
    for (j = 0; j < track->n_samples; ++j) {
      QtDemuxSample *sample = &track->samples[j];
      PlaybackSessionWideInt pts = (PlaybackSessionWideInt) sample->timestamp + track->cslg_shift + sample->pts_offset;
      PlaybackSessionWideInt start_ns, end_ns;
      if (pts < 0 || pts > G_MAXUINT64 || sample->duration > G_MAXUINT64 - pts) return FALSE;
      /* Preserve edit-list ticks until after subtraction to avoid a 1 ns shift. */
      start_ns = playback_session_floor_scale(pts - segment->trak_media_start, track->timescale) + segment->time;
      end_ns = playback_session_floor_scale(pts + sample->duration - segment->trak_media_start, track->timescale) + segment->time;
      if (start_ns < G_MININT64 || start_ns > G_MAXINT64 || end_ns < G_MININT64 || end_ns > G_MAXINT64)
        return FALSE;
      if (!callback(context, track->subtype == FOURCC_vide ? 'V' : 'A', sample->offset,
          sample->size, (gint64) start_ns, (gint64) end_ns, QTSAMPLE_KEYFRAME(track, sample))) return FALSE;
    }
  }
  return TRUE;
}
