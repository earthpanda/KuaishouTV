"""Read-only source/input checks; no compiler, Gradle, unit tests or device access."""
import ast
from pathlib import Path
import re
import xml.etree.ElementTree as ET

from upstream_sources import verify_sources

ROOT = Path(__file__).resolve().parents[1]
for path in (ROOT / 'tools').glob('*.py'):
    ast.parse(path.read_text(encoding='utf-8'), filename=str(path))
ET.parse(ROOT / 'android/src/main/AndroidManifest.xml')
lock = verify_sources()
assert re.fullmatch('[0-9a-f]{64}', lock['android_archive']['sha256'])
mk = (ROOT / 'android/src/main/cpp/Android.mk').read_text()
plugin_block = re.search(r'GSTREAMER_PLUGINS := (.*?)\nGSTREAMER_EXTRA_DEPS', mk, re.S).group(1)
plugins = ' '.join(line.partition('#')[0] for line in plugin_block.replace('\\\n', ' ').splitlines()).split()
assert 'opensles' not in plugins, 'This profile uses the source-built AAudio sink, without an OpenSL fallback.'
assert 'aaudio_sink.cpp' in mk and '-laaudio' in mk
missing = [f'{abi}/{name}' for abi in ('arm64', 'armv7') for name in plugins
           if not (ROOT / '.upstream/android' / abi / 'lib/gstreamer-1.0' / ('libgst' + name + '.a')).is_file()]
if missing:
    raise RuntimeError('Selected static plugins missing: ' + ', '.join(missing))
kt = (ROOT / 'android/src/main/java/com/ai/playback/internal/NativeSession.kt').read_text()
cpp = (ROOT / 'android/src/main/cpp/playback_native.cpp').read_text()
assert 'playback_register_aaudio_sink()' in cpp and '"playbackaaudiosink"' in cpp
gray = (ROOT / 'android/src/main/cpp/grayscale_filter.cpp').read_text()
assert 'gstreamer-gl-1.0' in mk and 'GST_TYPE_GL_FILTER' in gray
assert 'video/x-raw(memory:GLMemory),format=RGBA,texture-target=2D' in gray
assert 'gl->gl_start = gl_start' in gray and 'gl->gl_stop = gl_stop' in gray
assert 'filter->filter_texture = filter_texture' in gray and 'gst_gl_filter_render_to_target(' in gray
for forbidden in ('GST_VIDEO_FRAME_PLANE_DATA', 'gst_video_frame_map', 'gst_buffer_map',
                  'glReadPixels', 'ReadPixels(', 'gldownload', 'glFinish', 'Finish('):
    assert forbidden not in gray, f'CPU readback/blocking path in GPU filter: {forbidden}'
assert 'glupload ! glcolorconvert ! ' in cpp
assert 'g_object_set(s->pipeline, "video-filter"' not in cpp
assert 'videoconvert ! playbackgrayscale' not in cpp
rate = (ROOT / 'android/src/main/cpp/audio_rate_filter.cpp').read_text()
assert 'soundtouch' in plugins and 'audio_rate_filter.cpp' in mk
assert 'playback_create_audio_output(s->audioSink)' in cpp and '"audio-filter"' not in cpp
assert 'gst_element_link_many(convertIn, pitch, convertOut, resample, sink, nullptr)' in rate
assert 'gst_element_factory_make("queue"' not in rate
assert 'GST_SEEK_FLAG_INSTANT_RATE_CHANGE' in rate
assert 'GST_SEEK_FLAG_FLUSH' not in rate and 'GST_SEEK_TYPE_SET' not in rate
assert rate.count('GST_SEEK_TYPE_NONE') == 2
rate_case = cpp.split('case RATE: {', 1)[1].split('case VOLUME:', 1)[0]
rate_apply = cpp.split('RateAttempt attempt_pending_rate(', 1)[1].split('gboolean poll_pending_rate(', 1)[0]
assert 'attempt_pending_rate(s)' in rate_case and 'playback_request_instant_rate' in rate_apply
for rate_path in (rate_case, rate_apply):
    assert 'seek(s,' not in rate_path and 'gst_element_set_state' not in rate_path
loop = (ROOT / 'android/src/main/cpp/segment_loop.cpp').read_text()
assert 'segment_loop.cpp' in mk and 'GST_SEEK_FLAG_SEGMENT' in loop
assert 'segmentRate, false' in loop
assert 'instantMultiplier' in rate and 'GST_EVENT_FLUSH_STOP' in rate
base_sink = (ROOT / 'third_party/gstreamer/subprojects/gstreamer/libs/gst/base/gstbasesink.c').read_text()
assert 'upstream_duration / basesink->priv->instant_rate_multiplier' in base_sink
assert 'base_sink.c' in mk and 'derive_gstbase.py' in mk and 'PLAYBACK_GSTBASE_DERIVED' in mk
assert 'buildsharedlibrary_$(TARGET_ARCH_ABI): PRIV_CMD := $(GSTREAMER_ANDROID_CMD)' in mk
assert 'amc_video_decoder.c' in mk and '--member gstamcvideodec.c.o' in mk
assert '$(PLAYBACK_AMCVIDEO_DERIVED),$(GSTREAMER_ANDROID_CMD)' in mk
queue_wrapper = (ROOT / 'android/src/main/cpp/event_queue.c').read_text()
assert 'subprojects/gstreamer/plugins/elements/gstqueue.c' in queue_wrapper
assert 'event_queue.c' in mk and '--member gstqueue.c.o' in mk
assert '$(PLAYBACK_EVENTQUEUE_DERIVED),$(GSTREAMER_ANDROID_CMD)' in mk
assert 'GST_SEEK_FLAG_ACCURATE' in loop and 'gst_message_get_seqnum(message) != sequence' in loop
assert 'GST_MESSAGE_SEGMENT_DONE' in cpp and 's->interval.onDone' in cpp
step = (ROOT / 'android/src/main/cpp/frame_step.cpp').read_text()
assert 'frame_step.cpp' in mk and 'gst_event_new_step(GST_FORMAT_BUFFERS, 1, 1.0, TRUE, FALSE)' in step
assert 'gst_message_get_seqnum(message) != sequence' in step and 'gst_segment_to_stream_time' in step
for forbidden in ('gst_element_seek', 'gst_buffer_map', 'glReadPixels', 'std::thread'):
    assert forbidden not in step, 'Frame step must use actual output preroll, not seek/readback/new clock'
methods = re.findall(r'external fun (native\w+)\(', kt)
scrub = (ROOT / 'android/src/main/cpp/video_scrub.cpp').read_text()
assert 'video_scrub.cpp' in mk and 'bufferSequence' in scrub and 'gst_event_get_seqnum' in scrub
assert 'GST_SEEK_FLAG_ACCURATE' in scrub and 'GST_SEEK_FLAG_KEY_UNIT' in scrub
for forbidden in ('gst_buffer_map', 'glReadPixels', 'std::thread', 'gst_element_factory_make'):
    assert forbidden not in scrub, 'Scrub must reuse the output pipeline and keep pixels native'
for method in methods:
    assert 'Java_com_ai_playback_internal_NativeSession_' + method + '(' in cpp, method
assert '(JIJJLjava/lang/String;)V' in cpp
assert (ROOT / '.upstream/java/org/freedesktop/gstreamer/GStreamer.java').is_file()
assert (ROOT / '.upstream/assets/ssl/certs/ca-certificates.crt').is_file()
print(f'Static source/input checks passed: {len(plugins)} plugin archives for each of 2 ABIs, {len(methods)} JNI entry names.')
print('GPU filter GLMemory/callback/readback guards passed (finite text checks only).')
capture = (ROOT / 'android/src/main/cpp/frame_capture.cpp').read_text()
assert 'frame_capture.cpp' in mk and 'MAX_RGBA_BYTES = 32 * 1024 * 1024' in capture
assert '"last-sample"' in capture and 'gst_segment_to_stream_time' in capture
assert 'gst_gl_context_thread_add' in capture and 'gst_gl_sync_meta_wait' in capture
assert 'onNativeCapture' in cpp and '(JJJIILjava/lang/String;[B)V' in cpp
for forbidden in ('gst_buffer_map', 'gst_video_frame_map', 'std::thread', 'gst_element_seek', 'gst_element_set_state'):
    assert forbidden not in capture, 'Screenshot must use a bounded existing GPU sample without altering playback'
print('On-demand capture budget/ownership entry guards passed (finite text checks only).')
print('Rate command instant/no-position/no-flush guards passed (finite text checks only).')
print('This does not establish compilation, native ABI correctness or playback behavior.')
