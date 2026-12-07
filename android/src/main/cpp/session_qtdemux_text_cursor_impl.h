/* Included after qtdemux.c and session_qtdemux_index_impl.h. Cursor state is
 * caller-owned and never retains demux pointers across streaming callbacks. */
PlaybackSessionTextCursorResult
PLAYBACK_QT_TEXT_CURSOR_SYMBOL (GstElement *element,
    PlaybackSessionTextCursor *cursor, guint budget,
    PlaybackSessionTextIndexFn callback, gpointer context)
{
  GstQTDemux *demux;
  guint i, remaining;
  if (!element || !GST_IS_QTDEMUX (element) || !cursor || !callback ||
      budget == 0 || budget > 4096 || cursor->finished)
    return PLAYBACK_TEXT_CURSOR_ERROR;
  demux = GST_QTDEMUX (element);
  if (demux->fragmented) return PLAYBACK_TEXT_CURSOR_ERROR;
  if (QTDEMUX_N_STREAMS (demux) > 128) return PLAYBACK_TEXT_CURSOR_ERROR;
  if (!cursor->started) {
    guint64 total = 0;
    guint tracks = 0;
    for (i = 0; i < QTDEMUX_N_STREAMS (demux); ++i) {
      QtDemuxStream *track = QTDEMUX_NTH_STREAM (demux, i);
      if (track->subtype != FOURCC_text && track->subtype != FOURCC_sbtl) continue;
      if (!track->pad) return PLAYBACK_TEXT_CURSOR_NOT_READY;
      if (track->protected || track->stsd_entries_length != 1 ||
          CUR_STREAM (track)->fourcc != FOURCC_tx3g || !track->timescale ||
          !track->n_samples || !track->samples || track->n_segments != 1 ||
          !track->segments || tracks >= 64 || track->n_samples > 100000 || total > 100000 - track->n_samples)
        return PLAYBACK_TEXT_CURSOR_ERROR;
      total += track->n_samples;
      cursor->text_track_ids[tracks] = track->track_id;
      cursor->text_track_samples[tracks] = track->n_samples;
      ++tracks;
    }
    if (!tracks) return PLAYBACK_TEXT_CURSOR_NOT_READY;
    cursor->stream_count = QTDEMUX_N_STREAMS (demux);
    cursor->total_samples = total;
    cursor->text_track_count = tracks;
    cursor->previous_end = G_MININT64;
    cursor->started = TRUE;
  }
  if (cursor->stream_count != QTDEMUX_N_STREAMS (demux)) return PLAYBACK_TEXT_CURSOR_ERROR;
  {
    guint track_number = 0;
    for (i = 0; i < cursor->stream_count; ++i) {
      QtDemuxStream *track = QTDEMUX_NTH_STREAM (demux, i);
      if (track->subtype != FOURCC_text && track->subtype != FOURCC_sbtl) continue;
      if (track_number >= cursor->text_track_count ||
          cursor->text_track_ids[track_number] != track->track_id ||
          cursor->text_track_samples[track_number] != track->n_samples)
        return PLAYBACK_TEXT_CURSOR_ERROR;
      ++track_number;
    }
    if (track_number != cursor->text_track_count) return PLAYBACK_TEXT_CURSOR_ERROR;
  }
  remaining = budget;
  while (cursor->stream_index < cursor->stream_count && remaining) {
    QtDemuxStream *track = QTDEMUX_NTH_STREAM (demux, cursor->stream_index);
    QtDemuxSegment *segment;
    gchar *stream_id;
    guint end_index, j;
    if (track->subtype != FOURCC_text && track->subtype != FOURCC_sbtl) {
      ++cursor->stream_index;
      continue;
    }
    if (track->protected || track->stsd_entries_length != 1 ||
        CUR_STREAM (track)->fourcc != FOURCC_tx3g || !track->timescale ||
        !track->n_samples || !track->samples || track->n_segments != 1 ||
        !track->segments || !track->pad || track->n_samples > 100000)
      return PLAYBACK_TEXT_CURSOR_ERROR;
    if (!cursor->sample_index) {
      cursor->track_id = track->track_id;
      cursor->track_samples = track->n_samples;
      cursor->previous_end = G_MININT64;
    } else if (cursor->track_id != track->track_id || cursor->track_samples != track->n_samples) {
      return PLAYBACK_TEXT_CURSOR_ERROR;
    }
    segment = &track->segments[0];
    if (QTSEGMENT_IS_EMPTY (segment) || segment->rate != 1.0 ||
        !GST_CLOCK_TIME_IS_VALID (segment->time) || cursor->sample_index >= track->n_samples)
      return PLAYBACK_TEXT_CURSOR_ERROR;
    end_index = cursor->sample_index + MIN (remaining, track->n_samples - cursor->sample_index);
    if (!qtdemux_parse_samples (demux, track, end_index - 1)) return PLAYBACK_TEXT_CURSOR_ERROR;
    stream_id = gst_pad_get_stream_id (track->pad);
    if (!stream_id || !*stream_id) { g_free (stream_id); return PLAYBACK_TEXT_CURSOR_ERROR; }
    for (j = cursor->sample_index; j < end_index; ++j) {
      QtDemuxSample *sample = &track->samples[j];
      PlaybackSessionWideInt pts = (PlaybackSessionWideInt) sample->timestamp + track->cslg_shift + sample->pts_offset;
      PlaybackSessionWideInt start, end;
      if (pts < 0 || pts > G_MAXUINT64 || sample->duration > G_MAXUINT64 - pts ||
          sample->size < 2 || sample->size > 32768 || sample->offset > G_MAXUINT64 - sample->size) {
        g_free (stream_id); return PLAYBACK_TEXT_CURSOR_ERROR;
      }
      if (!sample->duration) continue;
      start = playback_session_floor_scale (pts - segment->trak_media_start, track->timescale) + segment->time;
      end = playback_session_floor_scale (pts + sample->duration - segment->trak_media_start, track->timescale) + segment->time;
      if (start < G_MININT64 || start > G_MAXINT64 || end < G_MININT64 || end > G_MAXINT64 ||
          end <= start || start < cursor->previous_end) {
        g_free (stream_id); return PLAYBACK_TEXT_CURSOR_ERROR;
      }
      cursor->previous_end = (gint64) end;
      if (end <= segment->time || (GST_CLOCK_TIME_IS_VALID (segment->stop_time) && start >= segment->stop_time)) continue;
      if (start < segment->time) start = segment->time;
      if (GST_CLOCK_TIME_IS_VALID (segment->stop_time) && end > segment->stop_time) end = segment->stop_time;
      if (!callback (context, track->track_id, stream_id, sample->offset,
          sample->size, (gint64) start, (gint64) end)) {
        g_free (stream_id); return PLAYBACK_TEXT_CURSOR_ERROR;
      }
    }
    g_free (stream_id);
    remaining -= end_index - cursor->sample_index;
    cursor->sample_index = end_index;
    if (cursor->sample_index == track->n_samples) {
      ++cursor->completed_tracks;
      ++cursor->stream_index;
      cursor->sample_index = 0;
    }
  }
  if (cursor->stream_index == cursor->stream_count) {
    cursor->finished = TRUE;
    return cursor->completed_tracks ? PLAYBACK_TEXT_CURSOR_COMPLETE : PLAYBACK_TEXT_CURSOR_ERROR;
  }
  return PLAYBACK_TEXT_CURSOR_MORE;
}
