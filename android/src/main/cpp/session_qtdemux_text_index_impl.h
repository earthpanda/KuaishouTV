/* Included after qtdemux.c and session_qtdemux_index_impl.h. The caller chooses
 * a symbol for this pinned demuxer's private sample tables. */
#ifdef PLAYBACK_TEXT_INDEX_TRACE
#define TEXT_INDEX_REJECT(reason) G_STMT_START { g_printerr ("TEXT_INDEX_REJECT track=%u reason=%s\n", track->track_id, reason); return FALSE; } G_STMT_END
#else
#define TEXT_INDEX_REJECT(reason) G_STMT_START { return FALSE; } G_STMT_END
#endif
gboolean
PLAYBACK_QT_TEXT_INDEX_SYMBOL (GstElement *element,
    PlaybackSessionTextIndexFn callback, gpointer context)
{
  GstQTDemux *demux;
  guint i, tracks = 0;
  guint64 total_samples = 0;
  if (!element || !GST_IS_QTDEMUX (element) || !callback) {
#ifdef PLAYBACK_TEXT_INDEX_TRACE
    static volatile gint invalid_trace_count = 0;
    if (g_atomic_int_add (&invalid_trace_count, 1) < 3)
      g_printerr ("TEXT_INDEX_INVALID element=%d type=%s qtdemux=%d callback=%d\n",
          element != NULL, element ? G_OBJECT_TYPE_NAME (element) : "none",
          element && GST_IS_QTDEMUX (element), callback != NULL);
#endif
    return FALSE;
  }
  demux = GST_QTDEMUX (element);
#ifdef PLAYBACK_TEXT_INDEX_TRACE
  {
    static volatile gint trace_count = 0;
    if (g_atomic_int_add (&trace_count, 1) < 3) {
      g_printerr ("TEXT_INDEX_DEMUX fragmented=%d streams=%u\n", demux->fragmented, QTDEMUX_N_STREAMS (demux));
      for (i = 0; i < QTDEMUX_N_STREAMS (demux); ++i) {
        QtDemuxStream *candidate = QTDEMUX_NTH_STREAM (demux, i);
        g_printerr ("TEXT_INDEX_STREAM track=%u subtype=%" GST_FOURCC_FORMAT "\n",
            candidate->track_id, GST_FOURCC_ARGS (candidate->subtype));
      }
    }
  }
#endif
  if (demux->fragmented) return FALSE;
  for (i = 0; i < QTDEMUX_N_STREAMS (demux); ++i) {
    QtDemuxStream *track = QTDEMUX_NTH_STREAM (demux, i);
    QtDemuxSegment *segment;
    gchar *stream_id;
    gint64 previous_end = G_MININT64;
    guint j;
    if (track->subtype != FOURCC_text && track->subtype != FOURCC_sbtl)
      continue;
    if (track->protected || track->stsd_entries_length != 1 ||
        CUR_STREAM (track)->fourcc != FOURCC_tx3g || !track->timescale ||
        !track->n_samples || !track->samples || track->n_segments != 1 ||
        !track->segments || !track->pad || track->n_samples > 100000 ||
        total_samples > 100000 - track->n_samples)
      TEXT_INDEX_REJECT ("track-metadata");
    total_samples += track->n_samples;
    segment = &track->segments[0];
    if (QTSEGMENT_IS_EMPTY (segment) || segment->rate != 1.0 ||
        !GST_CLOCK_TIME_IS_VALID (segment->time) ||
        !qtdemux_parse_samples (demux, track, track->n_samples - 1))
      TEXT_INDEX_REJECT ("segment-or-index");
    stream_id = gst_pad_get_stream_id (track->pad);
    if (!stream_id || !*stream_id) { g_free (stream_id); TEXT_INDEX_REJECT ("stream-id"); }
    for (j = 0; j < track->n_samples; ++j) {
      QtDemuxSample *sample = &track->samples[j];
      PlaybackSessionWideInt pts = (PlaybackSessionWideInt) sample->timestamp + track->cslg_shift + sample->pts_offset;
      PlaybackSessionWideInt start, end;
      if (pts < 0 || pts > G_MAXUINT64 || sample->duration > G_MAXUINT64 - pts ||
          sample->size < 2 || sample->size > 32768 || sample->offset > G_MAXUINT64 - sample->size) {
        g_free (stream_id); TEXT_INDEX_REJECT ("sample-metadata");
      }
      /* A zero-duration timed-text terminator has no visible interval. */
      if (!sample->duration) continue;
      start = playback_session_floor_scale (pts - segment->trak_media_start, track->timescale) + segment->time;
      end = playback_session_floor_scale (pts + sample->duration - segment->trak_media_start, track->timescale) + segment->time;
      if (start < G_MININT64 || start > G_MAXINT64 || end < G_MININT64 || end > G_MAXINT64 ||
          end <= start || start < previous_end) { g_free (stream_id); TEXT_INDEX_REJECT ("sample-time"); }
      previous_end = (gint64) end;
      /* Samples outside the edit do not describe the presented timeline. */
      if (end <= segment->time || (GST_CLOCK_TIME_IS_VALID (segment->stop_time) && start >= segment->stop_time))
        continue;
      if (start < segment->time) start = segment->time;
      if (GST_CLOCK_TIME_IS_VALID (segment->stop_time) && end > segment->stop_time) end = segment->stop_time;
      if (!callback (context, track->track_id, stream_id, sample->offset,
          sample->size, (gint64) start, (gint64) end)) { g_free (stream_id); return FALSE; }
    }
    g_free (stream_id);
    ++tracks;
  }
  return tracks > 0;
}
#undef TEXT_INDEX_REJECT
