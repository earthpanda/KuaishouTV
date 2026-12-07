// Compile the pinned, locally patched LGPL pitch implementation from source.
// Give it a separate GType/export name so the official prebuilt plugin may
// remain registered without symbol interposition or private-layout casts.
#define GstPitch GstPlaybackPitch
#define GstPitchClass GstPlaybackPitchClass
#define GstPitchPrivate GstPlaybackPitchPrivate
#define gst_pitch_get_type playback_pitch_get_type
#define gst_element_register_pitch playback_element_register_pitch
#include "../../../../third_party/gstreamer/subprojects/gst-plugins-bad/ext/soundtouch/gstpitch.cc"
