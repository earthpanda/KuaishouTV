LOCAL_PATH := $(call my-dir)
PLAYBACK_NATIVE_PATH := $(LOCAL_PATH)
PLAYBACK_SMB2_ROOT := $(PLAYBACK_NATIVE_PATH)/../../../../third_party/libsmb2-6.3.2
ifeq ($(TARGET_ARCH_ABI),arm64-v8a)
GSTREAMER_ROOT := $(GSTREAMER_ROOT_ANDROID)/arm64
else ifeq ($(TARGET_ARCH_ABI),armeabi-v7a)
GSTREAMER_ROOT := $(GSTREAMER_ROOT_ANDROID)/armv7
else
$(error Unsupported SDK ABI $(TARGET_ARCH_ABI))
endif
ifeq ($(PLAYBACK_SMB_ENABLED),1)
include $(CLEAR_VARS)
LOCAL_MODULE := playback_smb2
LOCAL_SRC_FILES := $(patsubst $(LOCAL_PATH)/%,%,$(filter-out %/krb5-wrapper.c,$(wildcard $(PLAYBACK_SMB2_ROOT)/lib/*.c)))
LOCAL_C_INCLUDES := $(PLAYBACK_SMB2_ROOT)/include $(PLAYBACK_SMB2_ROOT)/include/smb2 $(PLAYBACK_NATIVE_PATH)/smb2config
# The SMB signing and encryption code processes video data continuously.
LOCAL_CFLAGS := -DHAVE_CONFIG_H -D_FILE_OFFSET_BITS=64 -O2
LOCAL_LDFLAGS := -Wl,-z,max-page-size=16384
include $(BUILD_SHARED_LIBRARY)
endif
ifeq ($(TARGET_ARCH_ABI),armeabi-v7a)
# OpenSSL 3.5.0's official armv7 archive omits the AES round-constant address
# in this object. Generate the upstream linux32 assembly and replace this one
# archive member; all TLS policy and the 64-bit library remain unchanged.
include $(CLEAR_VARS)
LOCAL_MODULE := playback_openssl_aesv8_patch
LOCAL_SRC_FILES := openssl_aesv8_arm32.S
LOCAL_C_INCLUDES := $(PLAYBACK_NATIVE_PATH)/../../../../third_party/openssl-3.5.0/crypto
LOCAL_ARM_MODE := thumb
include $(BUILD_STATIC_LIBRARY)
PLAYBACK_OPENSSL_AESV8_PATCH := $(LOCAL_BUILT_MODULE)
endif
include $(CLEAR_VARS)
LOCAL_MODULE := playback_gstbase_patch
LOCAL_SRC_FILES := base_sink.c
LOCAL_C_INCLUDES := $(PLAYBACK_NATIVE_PATH)/../../../../third_party/gstreamer/subprojects/gstreamer \
    $(GSTREAMER_ROOT)/include $(GSTREAMER_ROOT)/include/gstreamer-1.0 \
    $(GSTREAMER_ROOT)/include/glib-2.0 $(GSTREAMER_ROOT)/lib/glib-2.0/include
include $(BUILD_STATIC_LIBRARY)
PLAYBACK_GSTBASE_PATCH := $(LOCAL_BUILT_MODULE)

include $(CLEAR_VARS)
LOCAL_MODULE := playback_amcaudio_patch
LOCAL_SRC_FILES := amc_audio_decoder.c
ifeq ($(NDK_DEBUG),1)
LOCAL_CFLAGS += -DPLAYBACK_DIAGNOSTICS=1
endif
LOCAL_C_INCLUDES := $(GSTREAMER_ROOT)/include \
    $(GSTREAMER_ROOT)/include/gstreamer-1.0 \
    $(GSTREAMER_ROOT)/include/glib-2.0 $(GSTREAMER_ROOT)/lib/glib-2.0/include
include $(BUILD_STATIC_LIBRARY)
PLAYBACK_AMCAUDIO_PATCH := $(LOCAL_BUILT_MODULE)

include $(CLEAR_VARS)
LOCAL_MODULE := playback_amcvideo_patch
LOCAL_SRC_FILES := amc_video_decoder.c
ifeq ($(NDK_DEBUG),1)
LOCAL_CFLAGS += -DPLAYBACK_DIAGNOSTICS=1
endif
LOCAL_C_INCLUDES := $(GSTREAMER_ROOT)/include \
    $(GSTREAMER_ROOT)/include/gstreamer-1.0 \
    $(GSTREAMER_ROOT)/lib/gstreamer-1.0/include \
    $(GSTREAMER_ROOT)/include/glib-2.0 $(GSTREAMER_ROOT)/lib/glib-2.0/include
include $(BUILD_STATIC_LIBRARY)
PLAYBACK_AMCVIDEO_PATCH := $(LOCAL_BUILT_MODULE)

include $(CLEAR_VARS)
LOCAL_MODULE := playback_inputselector_patch
LOCAL_SRC_FILES := input_selector.c
ifeq ($(NDK_DEBUG),1)
LOCAL_CFLAGS += -DPLAYBACK_DIAGNOSTICS=1
endif
LOCAL_C_INCLUDES := $(GSTREAMER_ROOT)/include \
    $(GSTREAMER_ROOT)/include/gstreamer-1.0 \
    $(GSTREAMER_ROOT)/include/glib-2.0 $(GSTREAMER_ROOT)/lib/glib-2.0/include
include $(BUILD_STATIC_LIBRARY)
PLAYBACK_INPUTSELECTOR_PATCH := $(LOCAL_BUILT_MODULE)

include $(CLEAR_VARS)
LOCAL_MODULE := playback_downloadbuffer_patch
LOCAL_SRC_FILES := session_download_buffer.c
ifeq ($(NDK_DEBUG),1)
LOCAL_CFLAGS += -DPLAYBACK_DIAGNOSTICS=1
endif
LOCAL_C_INCLUDES := $(PLAYBACK_NATIVE_PATH)/../../../../third_party/gstreamer/subprojects/gstreamer \
    $(GSTREAMER_ROOT)/include \
    $(GSTREAMER_ROOT)/include/gstreamer-1.0 \
    $(GSTREAMER_ROOT)/include/glib-2.0 $(GSTREAMER_ROOT)/lib/glib-2.0/include \
    $(GSTREAMER_ROOT)/lib/gstreamer-1.0/include
include $(BUILD_STATIC_LIBRARY)
PLAYBACK_DOWNLOADBUFFER_PATCH := $(LOCAL_BUILT_MODULE)

include $(CLEAR_VARS)
LOCAL_MODULE := playback_eventqueue_patch
LOCAL_SRC_FILES := event_queue.c
LOCAL_C_INCLUDES := $(PLAYBACK_NATIVE_PATH)/../../../../third_party/gstreamer/subprojects/gstreamer \
    $(GSTREAMER_ROOT)/include \
    $(GSTREAMER_ROOT)/include/gstreamer-1.0 \
    $(GSTREAMER_ROOT)/include/glib-2.0 $(GSTREAMER_ROOT)/lib/glib-2.0/include \
    $(GSTREAMER_ROOT)/lib/gstreamer-1.0/include
include $(BUILD_STATIC_LIBRARY)
PLAYBACK_EVENTQUEUE_PATCH := $(LOCAL_BUILT_MODULE)

include $(CLEAR_VARS)
LOCAL_MODULE := playback_mp4demux_patch
LOCAL_SRC_FILES := mp4_demuxer.c
ifeq ($(NDK_DEBUG),1)
LOCAL_CFLAGS += -DPLAYBACK_DIAGNOSTICS=1
endif
LOCAL_C_INCLUDES := $(PLAYBACK_NATIVE_PATH)/../../../../third_party/gstreamer/subprojects/gst-plugins-good/gst/isomp4 \
    $(GSTREAMER_ROOT)/include \
    $(GSTREAMER_ROOT)/include/gstreamer-1.0 \
    $(GSTREAMER_ROOT)/include/glib-2.0 $(GSTREAMER_ROOT)/lib/glib-2.0/include
include $(BUILD_STATIC_LIBRARY)
PLAYBACK_MP4DEMUX_PATCH := $(LOCAL_BUILT_MODULE)

include $(CLEAR_VARS)
LOCAL_MODULE := playback_httpsrc_patch
LOCAL_SRC_FILES := http_source.c
ifeq ($(NDK_DEBUG),1)
LOCAL_CFLAGS += -DPLAYBACK_DIAGNOSTICS=1
endif
LOCAL_C_INCLUDES := $(PLAYBACK_NATIVE_PATH)/../../../../third_party/gstreamer/subprojects/gstreamer \
    $(GSTREAMER_ROOT)/include \
    $(GSTREAMER_ROOT)/include/libsoup-3.0 \
    $(GSTREAMER_ROOT)/include/gstreamer-1.0 \
    $(GSTREAMER_ROOT)/include/glib-2.0 $(GSTREAMER_ROOT)/lib/glib-2.0/include
include $(BUILD_STATIC_LIBRARY)
PLAYBACK_HTTPSRC_PATCH := $(LOCAL_BUILT_MODULE)

include $(CLEAR_VARS)
LOCAL_MODULE := playback_bitmap_subtitle_bridge
LOCAL_SRC_FILES := bitmap_subtitle_decode.c
LOCAL_C_INCLUDES := $(GSTREAMER_ROOT)/include $(GSTREAMER_ROOT)/include/gstreamer-1.0 \
    $(GSTREAMER_ROOT)/include/glib-2.0 $(GSTREAMER_ROOT)/lib/glib-2.0/include
include $(BUILD_STATIC_LIBRARY)
PLAYBACK_BITMAP_SUBTITLE_BRIDGE := $(LOCAL_BUILT_MODULE)

include $(CLEAR_VARS)
LOCAL_MODULE := playback_native
LOCAL_SRC_FILES := playback_native.cpp grayscale_filter.cpp playback_diagnostics.cpp aaudio_sink.cpp audio_rate_filter.cpp pitch_element.cpp input_uri.cpp media_info.cpp segment_loop.cpp frame_step.cpp video_scrub.cpp buffered_timeline.cpp audio_tracks.cpp audio_cutover.cpp subtitles.cpp external_subtitles.cpp frame_capture.cpp output_recording.cpp
LOCAL_SRC_FILES += video_texture.cpp
ifeq ($(PLAYBACK_SMB_ENABLED),1)
LOCAL_SRC_FILES += smb_client.cpp smb_input.cpp smb_browser_jni.cpp
endif
LOCAL_SRC_FILES += session_byte_cache.cpp session_sparse_cache.cpp session_cache_budget.cpp \
    session_origin_guard.cpp session_http_response.cpp session_cache_progress.cpp session_cache_coordinator.cpp \
    session_gst_cache_binding.cpp session_cache_recovery.cpp session_resume_position.cpp session_timeline_map.cpp session_media_index.cpp session_coverage_source.cpp session_avc_access_unit.cpp session_cached_avc_scanner.cpp session_aac_config.cpp session_audio_evidence.cpp
LOCAL_C_INCLUDES += $(GSTREAMER_ROOT)/include/soundtouch
LOCAL_C_INCLUDES += $(PLAYBACK_SMB2_ROOT)/include
LOCAL_CPPFLAGS := -std=c++17 -Wall -Wextra -Werror=return-type
ifeq ($(PLAYBACK_SMB_ENABLED),1)
LOCAL_CPPFLAGS += -DPLAYBACK_SMB_ENABLED=1
endif
LOCAL_CPP_FEATURES := exceptions
ifeq ($(NDK_DEBUG),1)
LOCAL_CPPFLAGS += -DPLAYBACK_DIAGNOSTICS=1
LOCAL_CPPFLAGS += -DPLAYBACK_CACHE_TRACE_ANDROID=1
endif
LOCAL_SRC_FILES += session_text_index.cpp session_text_range_fetch.cpp session_text_index_capture.cpp \
    session_text_fetch_worker.cpp session_text_fetch_transport.cpp session_subtitle_recovery.cpp bitmap_subtitles.cpp
LOCAL_LDLIBS := -llog -landroid -laaudio -lmediandk -lEGL -lGLESv2
LOCAL_LDFLAGS := -Wl,-z,max-page-size=16384
LOCAL_LDFLAGS += $(GSTREAMER_ROOT)/lib/libSoundTouch.a
LOCAL_SHARED_LIBRARIES := gstreamer_android
ifeq ($(PLAYBACK_SMB_ENABLED),1)
LOCAL_SHARED_LIBRARIES += playback_smb2
endif
include $(BUILD_SHARED_LIBRARY)

GSTREAMER_NDK_BUILD_PATH := $(GSTREAMER_ROOT)/share/gst-android/ndk-build
include $(GSTREAMER_NDK_BUILD_PATH)/plugins.mk
# Explicit profile: common containers, H.264/AAC, Android codecs, OpenGL, HTTPS and test sources.
# FFmpeg libav is the software decoder provider. No x264/GPL encoder is selected here.
GSTREAMER_PLUGINS := coreelements playback typefindfunctions app autodetect androidmedia opengl \
    isomp4 matroska avi ogg theora vorbis flv id3demux mpg123 mpegtsdemux hls dash \
    videoparsersbad audioparsers libav openh264 \
    videoconvertscale audioconvert audioresample audiofx soundtouch volume \
    videotestsrc audiotestsrc soup tcp subparse
# The statically selected GIO TLS module also needs its OpenSSL libraries linked explicitly.
GSTREAMER_EXTRA_DEPS := gstreamer-video-1.0 gstreamer-audio-1.0 gstreamer-app-1.0 gstreamer-gl-1.0 openssl
G_IO_MODULES := openssl
GSTREAMER_INCLUDE_FONTS := no
GSTREAMER_INCLUDE_CA_CERTIFICATES := yes
include $(GSTREAMER_NDK_BUILD_PATH)/gstreamer-1.0.mk
# libav is private to the aggregate. Keep its existing copy and export only our decoder bridge.
buildsharedlibrary_$(TARGET_ARCH_ABI): $(PLAYBACK_BITMAP_SUBTITLE_BRIDGE)
GSTREAMER_ANDROID_CMD += -Wl,--whole-archive $(PLAYBACK_BITMAP_SUBTITLE_BRIDGE) -Wl,--no-whole-archive
# The upstream aggregate SO is written as a side effect of buildsharedlibrary.
# Make the NDK's copied prebuilt depend on that actual build target too: when a
# new symbol is added, its previously copied SO must be refreshed before the
# playback_native link, even if make cached the aggregate file's old timestamp.
$(call module-get-built,gstreamer_android): buildsharedlibrary_$(TARGET_ARCH_ABI)
PLAYBACK_GSTBASE_ORIGINAL := $(GSTREAMER_ROOT)/lib/libgstbase-1.0.a
PLAYBACK_GSTBASE_DERIVED := $(GSTREAMER_BUILD_DIR)/libgstbase-playback.a
PLAYBACK_GSTBASE_SCRIPT := $(PLAYBACK_NATIVE_PATH)/../../../../tools/derive_gstbase.py
$(PLAYBACK_GSTBASE_DERIVED): PRIVATE_PATCH := $(PLAYBACK_GSTBASE_PATCH)
$(PLAYBACK_GSTBASE_DERIVED): PRIVATE_ORIGINAL := $(PLAYBACK_GSTBASE_ORIGINAL)
$(PLAYBACK_GSTBASE_DERIVED): PRIVATE_SCRIPT := $(PLAYBACK_GSTBASE_SCRIPT)
$(PLAYBACK_GSTBASE_DERIVED): PRIVATE_AR := $(TARGET_AR)
$(PLAYBACK_GSTBASE_DERIVED): $(PLAYBACK_GSTBASE_PATCH) $(PLAYBACK_GSTBASE_ORIGINAL) $(PLAYBACK_GSTBASE_SCRIPT)
	python "$(PRIVATE_SCRIPT)" --ar "$(PRIVATE_AR)" --original "$(PRIVATE_ORIGINAL)" --replacement "$(PRIVATE_PATCH)" --output "$@"
buildsharedlibrary_$(TARGET_ARCH_ABI): $(PLAYBACK_GSTBASE_DERIVED)
ifeq ($(findstring $(PLAYBACK_GSTBASE_ORIGINAL),$(GSTREAMER_ANDROID_CMD)),)
$(error Expected gstbase archive missing from aggregate link command; review upstream make integration)
endif
GSTREAMER_ANDROID_CMD := $(subst $(PLAYBACK_GSTBASE_ORIGINAL),$(PLAYBACK_GSTBASE_DERIVED),$(GSTREAMER_ANDROID_CMD))
PLAYBACK_AMCAUDIO_ORIGINAL := $(GSTREAMER_ROOT)/lib/gstreamer-1.0/libgstandroidmedia.a
PLAYBACK_AMCAUDIO_DERIVED := $(GSTREAMER_BUILD_DIR)/libgstandroidmedia-playback-audio.a
$(PLAYBACK_AMCAUDIO_DERIVED): PRIVATE_PATCH := $(PLAYBACK_AMCAUDIO_PATCH)
$(PLAYBACK_AMCAUDIO_DERIVED): PRIVATE_ORIGINAL := $(PLAYBACK_AMCAUDIO_ORIGINAL)
$(PLAYBACK_AMCAUDIO_DERIVED): PRIVATE_SCRIPT := $(PLAYBACK_GSTBASE_SCRIPT)
$(PLAYBACK_AMCAUDIO_DERIVED): PRIVATE_AR := $(TARGET_AR)
$(PLAYBACK_AMCAUDIO_DERIVED): $(PLAYBACK_AMCAUDIO_PATCH) $(PLAYBACK_AMCAUDIO_ORIGINAL) $(PLAYBACK_GSTBASE_SCRIPT)
	python "$(PRIVATE_SCRIPT)" --ar "$(PRIVATE_AR)" --original "$(PRIVATE_ORIGINAL)" --replacement "$(PRIVATE_PATCH)" --output "$@" --member gstamcaudiodec.c.o
buildsharedlibrary_$(TARGET_ARCH_ABI): $(PLAYBACK_AMCAUDIO_DERIVED)
ifeq ($(findstring $(PLAYBACK_AMCAUDIO_ORIGINAL),$(GSTREAMER_ANDROID_CMD)),)
$(error Expected androidmedia archive missing from aggregate link command; review upstream make integration)
endif
PLAYBACK_AMCVIDEO_DERIVED := $(GSTREAMER_BUILD_DIR)/libgstandroidmedia-playback.a
$(PLAYBACK_AMCVIDEO_DERIVED): PRIVATE_PATCH := $(PLAYBACK_AMCVIDEO_PATCH)
$(PLAYBACK_AMCVIDEO_DERIVED): PRIVATE_ORIGINAL := $(PLAYBACK_AMCAUDIO_DERIVED)
$(PLAYBACK_AMCVIDEO_DERIVED): PRIVATE_SCRIPT := $(PLAYBACK_GSTBASE_SCRIPT)
$(PLAYBACK_AMCVIDEO_DERIVED): PRIVATE_AR := $(TARGET_AR)
$(PLAYBACK_AMCVIDEO_DERIVED): $(PLAYBACK_AMCVIDEO_PATCH) $(PLAYBACK_AMCAUDIO_DERIVED) $(PLAYBACK_GSTBASE_SCRIPT)
	python "$(PRIVATE_SCRIPT)" --ar "$(PRIVATE_AR)" --original "$(PRIVATE_ORIGINAL)" --replacement "$(PRIVATE_PATCH)" --output "$@" --member gstamcvideodec.c.o
buildsharedlibrary_$(TARGET_ARCH_ABI): $(PLAYBACK_AMCVIDEO_DERIVED)
GSTREAMER_ANDROID_CMD := $(subst $(PLAYBACK_AMCAUDIO_ORIGINAL),$(PLAYBACK_AMCVIDEO_DERIVED),$(GSTREAMER_ANDROID_CMD))
PLAYBACK_INPUTSELECTOR_ORIGINAL := $(GSTREAMER_ROOT)/lib/gstreamer-1.0/libgstcoreelements.a
PLAYBACK_INPUTSELECTOR_DERIVED := $(GSTREAMER_BUILD_DIR)/libgstcoreelements-playback.a
$(PLAYBACK_INPUTSELECTOR_DERIVED): PRIVATE_PATCH := $(PLAYBACK_INPUTSELECTOR_PATCH)
$(PLAYBACK_INPUTSELECTOR_DERIVED): PRIVATE_ORIGINAL := $(PLAYBACK_INPUTSELECTOR_ORIGINAL)
$(PLAYBACK_INPUTSELECTOR_DERIVED): PRIVATE_SCRIPT := $(PLAYBACK_GSTBASE_SCRIPT)
$(PLAYBACK_INPUTSELECTOR_DERIVED): PRIVATE_AR := $(TARGET_AR)
$(PLAYBACK_INPUTSELECTOR_DERIVED): $(PLAYBACK_INPUTSELECTOR_PATCH) $(PLAYBACK_INPUTSELECTOR_ORIGINAL) $(PLAYBACK_GSTBASE_SCRIPT)
	python "$(PRIVATE_SCRIPT)" --ar "$(PRIVATE_AR)" --original "$(PRIVATE_ORIGINAL)" --replacement "$(PRIVATE_PATCH)" --output "$@" --member gstinputselector.c.o
buildsharedlibrary_$(TARGET_ARCH_ABI): $(PLAYBACK_INPUTSELECTOR_DERIVED)
ifeq ($(findstring $(PLAYBACK_INPUTSELECTOR_ORIGINAL),$(GSTREAMER_ANDROID_CMD)),)
$(error Expected coreelements archive missing from aggregate link command; review upstream make integration)
endif
GSTREAMER_ANDROID_CMD := $(subst $(PLAYBACK_INPUTSELECTOR_ORIGINAL),$(PLAYBACK_INPUTSELECTOR_DERIVED),$(GSTREAMER_ANDROID_CMD))
PLAYBACK_DOWNLOADBUFFER_DERIVED := $(GSTREAMER_BUILD_DIR)/libgstcoreelements-playback-session.a
$(PLAYBACK_DOWNLOADBUFFER_DERIVED): PRIVATE_PATCH := $(PLAYBACK_DOWNLOADBUFFER_PATCH)
$(PLAYBACK_DOWNLOADBUFFER_DERIVED): PRIVATE_ORIGINAL := $(PLAYBACK_INPUTSELECTOR_DERIVED)
$(PLAYBACK_DOWNLOADBUFFER_DERIVED): PRIVATE_SCRIPT := $(PLAYBACK_GSTBASE_SCRIPT)
$(PLAYBACK_DOWNLOADBUFFER_DERIVED): PRIVATE_AR := $(TARGET_AR)
$(PLAYBACK_DOWNLOADBUFFER_DERIVED): $(PLAYBACK_DOWNLOADBUFFER_PATCH) $(PLAYBACK_INPUTSELECTOR_DERIVED) $(PLAYBACK_GSTBASE_SCRIPT)
	python "$(PRIVATE_SCRIPT)" --ar "$(PRIVATE_AR)" --original "$(PRIVATE_ORIGINAL)" --replacement "$(PRIVATE_PATCH)" --output "$@" --member gstdownloadbuffer.c.o
buildsharedlibrary_$(TARGET_ARCH_ABI): $(PLAYBACK_DOWNLOADBUFFER_DERIVED)
ifeq ($(findstring $(PLAYBACK_INPUTSELECTOR_DERIVED),$(GSTREAMER_ANDROID_CMD)),)
$(error Expected derived coreelements archive missing; review downloadbuffer integration)
endif
GSTREAMER_ANDROID_CMD := $(subst $(PLAYBACK_INPUTSELECTOR_DERIVED),$(PLAYBACK_DOWNLOADBUFFER_DERIVED),$(GSTREAMER_ANDROID_CMD))
PLAYBACK_EVENTQUEUE_DERIVED := $(GSTREAMER_BUILD_DIR)/libgstcoreelements-playback-queue.a
$(PLAYBACK_EVENTQUEUE_DERIVED): PRIVATE_PATCH := $(PLAYBACK_EVENTQUEUE_PATCH)
$(PLAYBACK_EVENTQUEUE_DERIVED): PRIVATE_ORIGINAL := $(PLAYBACK_DOWNLOADBUFFER_DERIVED)
$(PLAYBACK_EVENTQUEUE_DERIVED): PRIVATE_SCRIPT := $(PLAYBACK_GSTBASE_SCRIPT)
$(PLAYBACK_EVENTQUEUE_DERIVED): PRIVATE_AR := $(TARGET_AR)
$(PLAYBACK_EVENTQUEUE_DERIVED): $(PLAYBACK_EVENTQUEUE_PATCH) $(PLAYBACK_DOWNLOADBUFFER_DERIVED) $(PLAYBACK_GSTBASE_SCRIPT)
	python "$(PRIVATE_SCRIPT)" --ar "$(PRIVATE_AR)" --original "$(PRIVATE_ORIGINAL)" --replacement "$(PRIVATE_PATCH)" --output "$@" --member gstqueue.c.o
buildsharedlibrary_$(TARGET_ARCH_ABI): $(PLAYBACK_EVENTQUEUE_DERIVED)
ifeq ($(findstring $(PLAYBACK_DOWNLOADBUFFER_DERIVED),$(GSTREAMER_ANDROID_CMD)),)
$(error Expected derived coreelements archive missing; review queue integration)
endif
GSTREAMER_ANDROID_CMD := $(subst $(PLAYBACK_DOWNLOADBUFFER_DERIVED),$(PLAYBACK_EVENTQUEUE_DERIVED),$(GSTREAMER_ANDROID_CMD))
PLAYBACK_MP4DEMUX_ORIGINAL := $(GSTREAMER_ROOT)/lib/gstreamer-1.0/libgstisomp4.a
PLAYBACK_MP4DEMUX_DERIVED := $(GSTREAMER_BUILD_DIR)/libgstisomp4-playback.a
$(PLAYBACK_MP4DEMUX_DERIVED): PRIVATE_PATCH := $(PLAYBACK_MP4DEMUX_PATCH)
$(PLAYBACK_MP4DEMUX_DERIVED): PRIVATE_ORIGINAL := $(PLAYBACK_MP4DEMUX_ORIGINAL)
$(PLAYBACK_MP4DEMUX_DERIVED): PRIVATE_SCRIPT := $(PLAYBACK_GSTBASE_SCRIPT)
$(PLAYBACK_MP4DEMUX_DERIVED): PRIVATE_AR := $(TARGET_AR)
$(PLAYBACK_MP4DEMUX_DERIVED): $(PLAYBACK_MP4DEMUX_PATCH) $(PLAYBACK_MP4DEMUX_ORIGINAL) $(PLAYBACK_GSTBASE_SCRIPT)
	python "$(PRIVATE_SCRIPT)" --ar "$(PRIVATE_AR)" --original "$(PRIVATE_ORIGINAL)" --replacement "$(PRIVATE_PATCH)" --output "$@" --member qtdemux.c.o
buildsharedlibrary_$(TARGET_ARCH_ABI): $(PLAYBACK_MP4DEMUX_DERIVED)
ifeq ($(findstring $(PLAYBACK_MP4DEMUX_ORIGINAL),$(GSTREAMER_ANDROID_CMD)),)
$(error Expected isomp4 archive missing from aggregate link command; review upstream make integration)
endif
GSTREAMER_ANDROID_CMD := $(subst $(PLAYBACK_MP4DEMUX_ORIGINAL),$(PLAYBACK_MP4DEMUX_DERIVED),$(GSTREAMER_ANDROID_CMD))
PLAYBACK_HTTPSRC_ORIGINAL := $(GSTREAMER_ROOT)/lib/gstreamer-1.0/libgstsoup.a
PLAYBACK_HTTPSRC_DERIVED := $(GSTREAMER_BUILD_DIR)/libgstsoup-playback.a
$(PLAYBACK_HTTPSRC_DERIVED): PRIVATE_PATCH := $(PLAYBACK_HTTPSRC_PATCH)
$(PLAYBACK_HTTPSRC_DERIVED): PRIVATE_ORIGINAL := $(PLAYBACK_HTTPSRC_ORIGINAL)
$(PLAYBACK_HTTPSRC_DERIVED): PRIVATE_SCRIPT := $(PLAYBACK_GSTBASE_SCRIPT)
$(PLAYBACK_HTTPSRC_DERIVED): PRIVATE_AR := $(TARGET_AR)
$(PLAYBACK_HTTPSRC_DERIVED): $(PLAYBACK_HTTPSRC_PATCH) $(PLAYBACK_HTTPSRC_ORIGINAL) $(PLAYBACK_GSTBASE_SCRIPT)
	python "$(PRIVATE_SCRIPT)" --ar "$(PRIVATE_AR)" --original "$(PRIVATE_ORIGINAL)" --replacement "$(PRIVATE_PATCH)" --output "$@" --member gstsouphttpsrc.c.o
buildsharedlibrary_$(TARGET_ARCH_ABI): $(PLAYBACK_HTTPSRC_DERIVED)
ifeq ($(findstring $(PLAYBACK_HTTPSRC_ORIGINAL),$(GSTREAMER_ANDROID_CMD)),)
$(error Expected soup archive missing from aggregate link command; review upstream make integration)
endif
GSTREAMER_ANDROID_CMD := $(subst $(PLAYBACK_HTTPSRC_ORIGINAL),$(PLAYBACK_HTTPSRC_DERIVED),$(GSTREAMER_ANDROID_CMD))
ifeq ($(TARGET_ARCH_ABI),armeabi-v7a)
PLAYBACK_CRYPTO_ORIGINAL := $(GSTREAMER_ROOT)/lib/libcrypto.a
PLAYBACK_CRYPTO_DERIVED := $(GSTREAMER_BUILD_DIR)/libcrypto-playback.a
$(PLAYBACK_CRYPTO_DERIVED): PRIVATE_PATCH := $(PLAYBACK_OPENSSL_AESV8_PATCH)
$(PLAYBACK_CRYPTO_DERIVED): PRIVATE_ORIGINAL := $(PLAYBACK_CRYPTO_ORIGINAL)
$(PLAYBACK_CRYPTO_DERIVED): PRIVATE_SCRIPT := $(PLAYBACK_GSTBASE_SCRIPT)
$(PLAYBACK_CRYPTO_DERIVED): PRIVATE_AR := $(TARGET_AR)
$(PLAYBACK_CRYPTO_DERIVED): $(PLAYBACK_OPENSSL_AESV8_PATCH) $(PLAYBACK_CRYPTO_ORIGINAL) $(PLAYBACK_GSTBASE_SCRIPT)
	python "$(PRIVATE_SCRIPT)" --ar "$(PRIVATE_AR)" --original "$(PRIVATE_ORIGINAL)" --replacement "$(PRIVATE_PATCH)" --output "$@" --member libcrypto-lib-aesv8-armx.o --original-sha256 1cbcc42be5193ad7d093cf3c0726d70cb6b6ec2960d64ba53f4baed46b7b9784
buildsharedlibrary_$(TARGET_ARCH_ABI): $(PLAYBACK_CRYPTO_DERIVED)
ifeq ($(findstring $(PLAYBACK_CRYPTO_ORIGINAL),$(GSTREAMER_ANDROID_CMD)),)
$(error Expected OpenSSL crypto archive missing from aggregate link command; review upstream make integration)
endif
GSTREAMER_ANDROID_CMD := $(subst $(PLAYBACK_CRYPTO_ORIGINAL),$(PLAYBACK_CRYPTO_DERIVED),$(GSTREAMER_ANDROID_CMD))
endif
# Also align the aggregate upstream shared object for Android 16 KiB pages.
GSTREAMER_ANDROID_CMD += -Wl,-z,max-page-size=16384
# Upstream captures its link command with := on this target during include.
# Update that captured recipe as well, otherwise it still links the old archive.
buildsharedlibrary_$(TARGET_ARCH_ABI): PRIV_CMD := $(GSTREAMER_ANDROID_CMD)
