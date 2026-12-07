#include "output_recording.h"
#include "video_texture.h"
#include <jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaMuxer.h>
#include <gst/video/gstvideoaffinetransformationmeta.h>
#include <android/log.h>
#include <android/native_window.h>
#include <sys/stat.h>
#include <unistd.h>
#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <mutex>
#include <sstream>
#include <stdexcept>
#include <thread>
#include <vector>

namespace {
constexpr int AUDIO_RATE = 48000, CHANNELS = 2, AAC_FRAMES = 1024;
constexpr int64_t NS = 1000000000LL, AUDIO_LAG_NS = 200000000LL;
constexpr size_t MAX_PENDING_BYTES = 2 * 1024 * 1024;
int64_t now_ns() { return g_get_monotonic_time() * 1000; }
void require(bool value, const char* message) { if (!value) throw std::runtime_error(message); }
void media_ok(media_status_t status, const char* message) { require(status == AMEDIA_OK, message); }
#ifdef PLAYBACK_DIAGNOSTICS
void test_gl_object_finalized(gpointer label, GObject*) {
    __android_log_print(ANDROID_LOG_INFO, "PlaybackRecordTest", "event=gl_object_finalized kind=%s", static_cast<const char*>(label));
}
#endif
using CreateSync = PFNEGLCREATESYNCKHRPROC;
using WaitSync = PFNEGLCLIENTWAITSYNCKHRPROC;
using DestroySync = PFNEGLDESTROYSYNCKHRPROC;
CreateSync create_sync() { return reinterpret_cast<CreateSync>(eglGetProcAddress("eglCreateSyncKHR")); }
WaitSync wait_sync() { return reinterpret_cast<WaitSync>(eglGetProcAddress("eglClientWaitSyncKHR")); }
DestroySync destroy_sync() { return reinterpret_cast<DestroySync>(eglGetProcAddress("eglDestroySyncKHR")); }
struct Video {
    GstSample* sample = nullptr;
    GstGLContext* owner = nullptr;
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSyncKHR sync = EGL_NO_SYNC_KHR;
    int64_t time = 0;
    int orientation = 0;
    uint64_t graphicsGeneration = 0;
    ~Video() {
        if (sync != EGL_NO_SYNC_KHR) destroy_sync()(display, sync);
        if (sample) gst_sample_unref(sample);
        if (owner) gst_object_unref(owner);
    }
};
struct Audio {
    int64_t time;
    int rate, channels;
    std::vector<int16_t> pcm;
};
struct Packet { bool video; AMediaCodecBufferInfo info; std::vector<uint8_t> bytes; };
GLuint shader(GLenum type, const char* source) {
    const GLuint id = glCreateShader(type);
    glShaderSource(id, 1, &source, nullptr); glCompileShader(id);
    GLint ok = 0; glGetShaderiv(id, GL_COMPILE_STATUS, &ok);
    if (!ok) { glDeleteShader(id); throw std::runtime_error("recording shader compilation failed"); }
    return id;
}
GLuint program() {
    const char* vertex = "attribute vec2 p; attribute vec2 t; varying vec2 uv; void main(){gl_Position=vec4(p,0.,1.);uv=t;}";
    const char* fragment = "precision mediump float; varying vec2 uv; uniform sampler2D image; void main(){gl_FragColor=texture2D(image,uv);}";
    GLuint v = shader(GL_VERTEX_SHADER, vertex), f = shader(GL_FRAGMENT_SHADER, fragment), p = glCreateProgram();
    glAttachShader(p, v); glAttachShader(p, f); glBindAttribLocation(p, 0, "p"); glBindAttribLocation(p, 1, "t");
    glLinkProgram(p); glDeleteShader(v); glDeleteShader(f);
    GLint ok = 0; glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) { glDeleteProgram(p); throw std::runtime_error("recording shader link failed"); }
    return p;
}
void quad(const float* vertices, GLuint texture) {
    glBindTexture(GL_TEXTURE_2D, texture);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), vertices);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), vertices + 2);
    glEnableVertexAttribArray(0); glEnableVertexAttribArray(1);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}
} // namespace

struct PlaybackOutputRecording::Impl {
    const int fd, width, height;
    const std::string encoder;
    mutable std::mutex mutex;
    std::condition_variable wake;
    std::thread worker;
    std::atomic<int> phase{0}; // preparing, recording, finishing, complete, cancelled, failed
    std::atomic<bool> cancelled{false};
    int64_t start = 0, end = 0;
    bool stopReady = false; // final PCM has been published and the audio tap detached
    std::string error;
    std::shared_ptr<Video> latest;
    PlaybackVideoTexture videoTexture;
    std::deque<Audio> audioQueue;
    size_t audioBytes = 0;
    bool crop = false;
    bool holdFrames = false, framesHeld = false;
    unsigned videoInFlight = 0;
    uint64_t frameGeneration = 0;
#ifdef PLAYBACK_DIAGNOSTICS
    bool hasPcmState = false, silentPcm = true;
    int64_t silentSince = -1, silentUntil = -1;
    // Opt-in synthetic-device diagnostics only. Never copy PCM or log every slice.
    const bool traceAudioTimeline = std::getenv("PLAYBACK_TEST_AUDIO_TIMELINE") != nullptr;
    int64_t previousPcmEnd = -1, timelineReport = 0, minPcmDelta = 0, maxPcmDelta = 0;
    unsigned pcmSlices = 0, pcmGaps = 0, pcmOverlaps = 0;
#endif
    double viewportAspect = 0;
    int overlayWidth = 0, overlayHeight = 0;
    unsigned overlayVersion = 0;
    std::vector<uint8_t> overlay;
    std::atomic<uint64_t> frames{0};
    AMediaCodec *videoCodec = nullptr, *audioCodec = nullptr;
    AMediaMuxer* muxer = nullptr;
    ANativeWindow* window = nullptr;
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface surface = EGL_NO_SURFACE;
    GLuint glProgram = 0, overlayTexture = 0;
    bool muxerStarted = false, videoEos = false, audioEos = false;
    int videoTrack = -1, audioTrack = -1;
    std::vector<Packet> packets;
    size_t packetBytes = 0;
    int64_t audioCursor = 0, videoTime = -1;

    Impl(int output, int w, int h, std::string name) : fd(output), width(w), height(h), encoder(std::move(name)) {}
    void fail(const std::string& message) {
        std::lock_guard<std::mutex> lock(mutex);
        if (error.empty()) error = message;
        cancelled = true;
        wake.notify_one();
    }
    void initializeGraphics(const Video& first) {
        display = first.display; // borrowed from GStreamer; NEVER eglTerminate this display
        require(display != EGL_NO_DISPLAY && first.context != EGL_NO_CONTEXT, "recording requires EGL texture output");
        const EGLint attributes[] = {EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, 0x3142, EGL_TRUE, EGL_NONE};
        EGLConfig config; EGLint count = 0;
        require(eglChooseConfig(display, attributes, &config, 1, &count) && count, "recordable EGL config unavailable");
        const EGLint contextAttributes[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
        context = eglCreateContext(display, config, first.context, contextAttributes);
        require(context != EGL_NO_CONTEXT, "shared recording EGL context unavailable");
        surface = eglCreateWindowSurface(display, config, window, nullptr);
        require(surface != EGL_NO_SURFACE && eglMakeCurrent(display, surface, surface, context), "recording EGL surface unavailable");
        require(create_sync() && wait_sync() && destroy_sync() && eglGetProcAddress("eglPresentationTimeANDROID"),
            "recording EGL synchronization unavailable");
        glProgram = program(); glUseProgram(glProgram); glUniform1i(glGetUniformLocation(glProgram, "image"), 0);
        glGenTextures(1, &overlayTexture); glBindTexture(GL_TEXTURE_2D, overlayTexture);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        uploadedOverlay = ~0u; hasOverlay = false;
    }
    void destroyGraphics() {
        if (display != EGL_NO_DISPLAY && context != EGL_NO_CONTEXT) {
            if (glProgram) glDeleteProgram(glProgram);
            if (overlayTexture) glDeleteTextures(1, &overlayTexture);
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (surface != EGL_NO_SURFACE) eglDestroySurface(display, surface);
            eglDestroyContext(display, context);
        }
        glProgram = overlayTexture = 0;
        surface = EGL_NO_SURFACE; context = EGL_NO_CONTEXT; display = EGL_NO_DISPLAY;
    }
    void initialize(const Video& first) {
        videoCodec = AMediaCodec_createCodecByName(encoder.c_str());
        require(videoCodec, "hardware H264 encoder unavailable");
        AMediaFormat* format = AMediaFormat_new();
        AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, "video/avc");
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, width);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, height);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_FORMAT, 0x7f000789);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_BIT_RATE, std::clamp(width * height * 5, 1000000, 12000000));
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_FRAME_RATE, 30);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 1);
        AMediaFormat_setInt32(format, "color-standard", 1); // SDR BT709, limited range
        AMediaFormat_setInt32(format, "color-range", 2);
        AMediaFormat_setInt32(format, "color-transfer", 3);
        const auto configured = AMediaCodec_configure(videoCodec, format, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
        AMediaFormat_delete(format); media_ok(configured, "video encoder configuration failed");
        media_ok(AMediaCodec_createInputSurface(videoCodec, &window), "encoder Surface unavailable");
        media_ok(AMediaCodec_start(videoCodec), "video encoder start failed");
        audioCodec = AMediaCodec_createEncoderByType("audio/mp4a-latm");
        require(audioCodec, "AAC encoder unavailable");
        format = AMediaFormat_new();
        AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, "audio/mp4a-latm");
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_SAMPLE_RATE, AUDIO_RATE);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_CHANNEL_COUNT, CHANNELS);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_BIT_RATE, 128000);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_AAC_PROFILE, 2);
        const auto aconfigured = AMediaCodec_configure(audioCodec, format, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
        AMediaFormat_delete(format); media_ok(aconfigured, "AAC configuration failed");
        media_ok(AMediaCodec_start(audioCodec), "AAC start failed");
        muxer = AMediaMuxer_new(fd, AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4);
        require(muxer, "MP4 muxer unavailable");
        initializeGraphics(first);
        // Arm after codecs/EGL are ready. This lead-in lets the final PCM tap observe samples
        // already buffered by AAudio; it does not flush or otherwise change playback.
        std::lock_guard<std::mutex> lock(mutex);
        start = now_ns() + AUDIO_LAG_NS;
    }
    void drain(AMediaCodec* codec, bool video) {
        for (int n = 0; n < 16; ++n) {
            AMediaCodecBufferInfo info{};
            const auto index = AMediaCodec_dequeueOutputBuffer(codec, &info, 0);
            if (index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                AMediaFormat* format = AMediaCodec_getOutputFormat(codec);
                const auto track = AMediaMuxer_addTrack(muxer, format); AMediaFormat_delete(format);
                require(track >= 0, "MP4 track creation failed");
                (video ? videoTrack : audioTrack) = static_cast<int>(track);
            } else if (index >= 0) {
                size_t capacity = 0;
                const auto* data = AMediaCodec_getOutputBuffer(codec, index, &capacity);
                if (info.size > 0 && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG)) {
                    require(data && info.offset >= 0 && size_t(info.offset) + info.size <= capacity, "invalid encoded packet");
                    Packet packet{video, info, std::vector<uint8_t>(data + info.offset, data + info.offset + info.size)};
                    packet.info.offset = 0;
                    if (muxerStarted) media_ok(AMediaMuxer_writeSampleData(muxer, video ? videoTrack : audioTrack,
                        packet.bytes.data(), &packet.info), "MP4 packet write failed");
                    else {
                        packetBytes += packet.bytes.size();
                        require(packetBytes <= MAX_PENDING_BYTES, "MP4 format negotiation exceeded recording budget");
                        packets.push_back(std::move(packet));
                    }
                }
                if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) (video ? videoEos : audioEos) = true;
                media_ok(AMediaCodec_releaseOutputBuffer(codec, index, false), "encoder buffer release failed");
            } else break;
            if (!muxerStarted && videoTrack >= 0 && audioTrack >= 0) {
                media_ok(AMediaMuxer_start(muxer), "MP4 start failed"); muxerStarted = true;
                for (auto& packet : packets) media_ok(AMediaMuxer_writeSampleData(muxer,
                    packet.video ? videoTrack : audioTrack, packet.bytes.data(), &packet.info), "MP4 initial packet write failed");
                packets.clear(); packetBytes = 0;
            }
        }
    }
    void draw(const Video& frame, int64_t time) {
        require(frame.display == display && frame.context != EGL_NO_CONTEXT, "playback EGL context changed");
        require(wait_sync()(display, frame.sync, 0, 50000000) == EGL_CONDITION_SATISFIED_KHR, "GPU input fence timed out");
        auto* buffer = gst_sample_get_buffer(frame.sample);
        GstVideoInfo info;
        require(gst_video_info_from_caps(&info, gst_sample_get_caps(frame.sample)), "recording video caps unavailable");
        auto* mem = GST_GL_MEMORY_CAST(gst_buffer_peek_memory(buffer, 0));
        float m[16]; gst_gl_get_affine_transformation_meta_as_ndc(gst_buffer_get_video_affine_transformation_meta(buffer), m);
        require(m[3] == 0 && m[7] == 0 && m[15] == 1, "perspective recording is unsupported");
        const bool swapped = frame.orientation == 1 || frame.orientation == 3 || frame.orientation == 6 || frame.orientation == 7;
        const double sourceAspect = double(info.width) * info.par_n / (info.height * double(info.par_d));
        const double aspect = swapped ? 1 / sourceAspect : sourceAspect;
        const double canvas = double(width) / height;
        bool fill; unsigned version; int ow, oh; double viewport; std::vector<uint8_t> pixels;
        {
            std::lock_guard<std::mutex> lock(mutex);
            fill = crop; version = overlayVersion; ow = overlayWidth; oh = overlayHeight;
            viewport = viewportAspect > 0 ? viewportAspect : canvas;
            if (version != uploadedOverlay) pixels = overlay;
        }
        const float vx = std::min(1., viewport/canvas), vy = std::min(1., canvas/viewport);
        const float sx = vx * (fill ? std::max(1., aspect / viewport) : std::min(1., aspect / viewport));
        const float sy = vy * (fill ? std::max(1., viewport / aspect) : std::min(1., viewport / aspect));
        const float base[] = {-1, -1, 0, 1, 1, -1, 1, 1, -1, 1, 0, 0, 1, 1, 1, 0};
        float vertices[16];
        for (int i = 0; i < 4; ++i) {
            const float x = base[i*4], y = base[i*4+1];
            const float ax = m[0]*x + m[4]*y + m[12], ay = m[1]*x + m[5]*y + m[13];
            float rx = ax, ry = ay;
            switch (frame.orientation) {
                case 1: rx=ay; ry=-ax; break; case 2: rx=-ax; ry=-ay; break;
                case 3: rx=-ay; ry=ax; break; case 4: rx=-ax; break; case 5: ry=-ay; break;
                case 6: rx=-ay; ry=-ax; break; case 7: rx=ay; ry=ax; break;
            }
            vertices[i*4] = rx*sx; vertices[i*4+1] = ry*sy;
            vertices[i*4+2] = base[i*4+2]*info.width / mem->tex_width;
            vertices[i*4+3] = base[i*4+3]*info.height / gst_gl_memory_get_texture_height(mem);
        }
        glViewport(0, 0, width, height); glDisable(GL_BLEND); glClearColor(0, 0, 0, 1); glClear(GL_COLOR_BUFFER_BIT);
        glEnable(GL_SCISSOR_TEST);
        glScissor(std::lround(width*(1-vx)/2), std::lround(height*(1-vy)/2), std::lround(width*vx), std::lround(height*vy));
        quad(vertices, gst_gl_memory_get_texture_id(mem));
        if (version != uploadedOverlay) {
            glBindTexture(GL_TEXTURE_2D, overlayTexture);
            if (!pixels.empty()) glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, ow, oh, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
            uploadedOverlay = version; hasOverlay = !pixels.empty();
        }
        if (hasOverlay) {
            glEnable(GL_BLEND); glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA); // Android Bitmap is premultiplied
            float over[16]; std::copy(base,base+16,over);
            for (int i=0;i<4;++i) { over[i*4]*=vx; over[i*4+1]*=vy; }
            quad(over, overlayTexture); glDisable(GL_BLEND);
        }
        glDisable(GL_SCISSOR_TEST);
        require(glGetError() == GL_NO_ERROR, "recording GPU composition failed");
        auto presentation = reinterpret_cast<PFNEGLPRESENTATIONTIMEANDROIDPROC>(eglGetProcAddress("eglPresentationTimeANDROID"));
        require(presentation(display, surface, time) && eglSwapBuffers(display, surface), "recording Surface submission failed");
        // Release pooled input only after the GPU has finished reading it. A finite fence wait,
        // on this worker only, replaces global glFinish and never blocks the display callback.
        const auto fence = create_sync()(display, EGL_SYNC_FENCE_KHR, nullptr); glFlush();
        const auto waited = wait_sync()(display, fence, EGL_SYNC_FLUSH_COMMANDS_BIT_KHR, 50000000);
        destroy_sync()(display, fence);
        require(waited == EGL_CONDITION_SATISFIED_KHR, "recording GPU output fence timed out");
        ++frames; videoTime = time;
    }
    unsigned uploadedOverlay = 0;
    bool hasOverlay = false;
    bool encode_audio(int count, const std::deque<Audio>& chunks, bool eos = false) {
        const auto input = AMediaCodec_dequeueInputBuffer(audioCodec, 0);
        if (input < 0) return false;
        size_t size = 0; auto* data = AMediaCodec_getInputBuffer(audioCodec, input, &size);
        require(data && size >= size_t(count * CHANNELS * 2), "AAC input buffer too small");
        auto* pcm = reinterpret_cast<int16_t*>(data); std::fill(pcm, pcm + count * CHANNELS, 0);
        for (const auto& chunk : chunks) {
            const int64_t offset = llround(double(chunk.time - start) * AUDIO_RATE / NS);
            const int64_t length = int64_t(chunk.pcm.size() / chunk.channels) * AUDIO_RATE / chunk.rate;
            const int64_t a = std::max(audioCursor, offset), b = std::min(audioCursor + count, offset + length);
            for (int64_t frame = a; frame < b; ++frame) {
                const double pos = double(frame - offset) * chunk.rate / AUDIO_RATE;
                const auto n = static_cast<size_t>(pos); const float fraction = pos - n;
                const auto last = chunk.pcm.size() / chunk.channels - 1;
                for (int channel = 0; channel < CHANNELS; ++channel) {
                    const auto c = std::min(channel, chunk.channels - 1);
                    const int first = chunk.pcm[std::min(n, last) * chunk.channels + c];
                    const int next = chunk.pcm[std::min(n+1, last) * chunk.channels + c];
                    pcm[(frame-audioCursor)*CHANNELS+channel] = static_cast<int16_t>(first+(next-first)*fraction);
                }
            }
        }
        const int64_t pts = audioCursor * 1000000 / AUDIO_RATE;
        media_ok(AMediaCodec_queueInputBuffer(audioCodec, input, 0, count*CHANNELS*2, pts,
            eos ? AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM : 0), "AAC input submission failed");
        audioCursor += count; return true;
    }
    void cleanup() {
        // Close admission before releasing resources; an in-flight display/audio callback
        // must not repopulate a queue after the worker's final cleanup.
        { std::lock_guard<std::mutex> lock(mutex); phase = 2; }
        destroyGraphics();
        if (videoCodec) { AMediaCodec_stop(videoCodec); AMediaCodec_delete(videoCodec); }
        if (audioCodec) { AMediaCodec_stop(audioCodec); AMediaCodec_delete(audioCodec); }
        if (window) ANativeWindow_release(window);
        if (muxer) AMediaMuxer_delete(muxer);
        ::close(fd);
        std::shared_ptr<Video> retired;
        {
            std::lock_guard<std::mutex> lock(mutex);
            retired.swap(latest); audioQueue.clear(); overlay.clear();
        } // GstSample release can dispatch to a GL thread; never do it under our queue lock.
    }
    void run() {
        try {
            std::shared_ptr<Video> frame;
            {
                std::unique_lock<std::mutex> lock(mutex);
                require(wake.wait_for(lock, std::chrono::seconds(4), [&]{ return latest || cancelled || end; }), "no displayed frame for recording");
                require(!cancelled && !end, "recording cancelled before start"); frame = latest;
            }
            initialize(*frame);
            uint64_t graphicsGeneration = frame->graphicsGeneration;
            std::deque<Audio> chunks;
            bool signalled = false, audioEnd = false;
            int64_t finishDeadline = 0, lastFrameTime = -1;
            while (!cancelled) {
                int64_t stopTime, now;
                bool ready;
                std::shared_ptr<Video> next;
                bool holdFrames = false;
                std::shared_ptr<Video> retired;
                {
                    std::unique_lock<std::mutex> lock(mutex);
                    wake.wait_for(lock, std::chrono::milliseconds(5));
                    holdFrames = this->holdFrames;
                    if (holdFrames) retired.swap(latest);
                    else next = latest;
                    while (!audioQueue.empty()) { chunks.push_back(std::move(audioQueue.front())); audioQueue.pop_front(); }
                    audioBytes = 0; stopTime = end; ready = stopReady; now = now_ns();
                }
                if (holdFrames) {
                    frame.reset(); retired.reset();
                    std::lock_guard<std::mutex> lock(mutex);
                    if (!videoInFlight) framesHeld = true;
                }
                if (next) {
                    if (next->graphicsGeneration != graphicsGeneration) {
                        destroyGraphics();
                        initializeGraphics(*next);
                        graphicsGeneration = next->graphicsGeneration;
#ifdef PLAYBACK_DIAGNOSTICS
                        __android_log_print(ANDROID_LOG_INFO, "PlaybackRecordTest", "event=gl_context_rebound generation=%llu", static_cast<unsigned long long>(graphicsGeneration));
#endif
                    }
                    frame = std::move(next); // May release GL resources, outside the lock.
                }
                if (now < start) continue;
                int preparing = 0;
                if (phase.compare_exchange_strong(preparing, 1)) {
#ifdef PLAYBACK_DIAGNOSTICS
                    __android_log_print(ANDROID_LOG_INFO,"PlaybackRecord","event=started id=%p origin_ns=%lld",
                        this,static_cast<long long>(start));
#endif
                }
                const int64_t elapsed = std::max<int64_t>(0, (stopTime ? stopTime : now) - start);
                // Present new output samples at their actual display times. Repeated frames
                // preserve pause/buffer time instead of collapsing it into a source-PTS jump.
                const auto t = frame ? std::max<int64_t>(0, frame->time-start) : 0;
                if (frame && !signalled && (!frames || (t > videoTime && frame->time != lastFrameTime) ||
                    (!stopTime && elapsed-videoTime >= 100000000))) {
                    const auto present = frames ? (frame->time == lastFrameTime ? elapsed : t) : 0;
                    if (present > videoTime && present <= elapsed) { draw(*frame, present); lastFrameTime = frame->time; }
                }
                drain(videoCodec, true); drain(audioCodec, false);
                const int64_t limit = std::max<int64_t>(0, elapsed - (ready ? 0 : AUDIO_LAG_NS)) * AUDIO_RATE / NS;
                int submitted = 0;
                while (!audioEnd && audioCursor < limit && submitted++ < 8) {
                    const auto available = limit-audioCursor;
                    if (!ready && available < AAC_FRAMES) break;
                    if (!encode_audio(static_cast<int>(std::min<int64_t>(AAC_FRAMES, available)), chunks)) break;
                }
                while (!chunks.empty() && chunks.front().time + int64_t(chunks.front().pcm.size()/chunks.front().channels)*NS/chunks.front().rate
                    < start+audioCursor*NS/AUDIO_RATE) chunks.pop_front();
                require(chunks.size() < 256, "recording audio backlog exceeded budget");
                require(chunks.empty() || chunks.back().time-chunks.front().time <= NS, "recording audio backlog exceeded one second");
                if (stopTime && ready && !signalled) {
                    require(frames && elapsed > 0, "empty playback recording");
                    if (frame && elapsed-videoTime > 1000000) draw(*frame, elapsed-1);
                    media_ok(AMediaCodec_signalEndOfInputStream(videoCodec), "video EOS failed");
                    signalled = true; finishDeadline = now + 5*NS;
                }
                if (signalled && audioCursor >= limit && !audioEnd) audioEnd = encode_audio(0, chunks, true);
                if (videoEos && audioEos) {
                    require(muxerStarted, "recording tracks incomplete");
                    media_ok(AMediaMuxer_stop(muxer), "MP4 finalization failed"); muxerStarted = false;
                    break;
                }
                require(!signalled || now < finishDeadline, "recording encoder EOS timed out");
                require(elapsed < 60LL*60*NS, "recording maximum duration exceeded");
            }
        } catch (const std::exception& exception) {
            std::lock_guard<std::mutex> lock(mutex);
            if (!cancelled && error.empty()) error = exception.what();
        }
        cleanup();
        {
            std::lock_guard<std::mutex> lock(mutex);
            phase = !error.empty() ? 5 : cancelled ? 4 : 3;
        }
#ifdef PLAYBACK_DIAGNOSTICS
        __android_log_print(ANDROID_LOG_INFO, "PlaybackRecord", "event=finished phase=%d frames=%llu error=%s",
            phase.load(), static_cast<unsigned long long>(frames), error.c_str());
#endif
    }
};

PlaybackOutputRecording::PlaybackOutputRecording(std::unique_ptr<Impl> state) : impl(std::move(state)) {}
std::shared_ptr<PlaybackOutputRecording> PlaybackOutputRecording::create(int fd, int w, int h, const std::string& encoder) {
    struct stat info{};
    if (fstat(fd, &info) || !S_ISREG(info.st_mode) || info.st_size || w < 16 || h < 16 || w > 1920 || h > 1920 || w%2 || h%2) return {};
    const auto copy = dup(fd); if (copy < 0) return {};
    try {
        auto result = std::shared_ptr<PlaybackOutputRecording>(new PlaybackOutputRecording(std::make_unique<Impl>(copy,w,h,encoder)));
        result->impl->worker = std::thread([result]{ result->impl->run(); });
        return result;
    } catch (...) { ::close(copy); throw; }
}
PlaybackOutputRecording::~PlaybackOutputRecording() {
    stop(true);
    if (impl->worker.joinable()) {
        if (impl->worker.get_id() == std::this_thread::get_id()) impl->worker.detach(); else impl->worker.join();
    }
}
void PlaybackOutputRecording::video(GstElement* sink, GstGLContext* context, GstSample* sample) {
    if (impl->phase >= 2 || impl->cancelled) return;
    {
        std::lock_guard<std::mutex> lock(impl->mutex);
        if (impl->holdFrames || impl->phase >= 2 || impl->cancelled) return;
        ++impl->videoInFlight;
    }
    struct VideoGuard {
        Impl* impl;
        ~VideoGuard() {
            std::lock_guard<std::mutex> lock(impl->mutex);
            --impl->videoInFlight;
            if (impl->holdFrames && !impl->videoInFlight) impl->wake.notify_one();
        }
    } videoGuard{impl.get()};
#ifdef PLAYBACK_DIAGNOSTICS
    if (std::getenv("PLAYBACK_TEST_RECORDING_CONTEXT_TRACE")) {
        static std::atomic<bool> traced{false};
        bool expected = false;
        if (traced.compare_exchange_strong(expected, true)) {
            g_object_weak_ref(G_OBJECT(context), test_gl_object_finalized, const_cast<char*>("context"));
            auto* window = gst_gl_context_get_window(context);
            if (window) {
                g_object_weak_ref(G_OBJECT(window), test_gl_object_finalized, const_cast<char*>("window"));
                gst_object_unref(window);
            }
            __android_log_print(ANDROID_LOG_INFO, "PlaybackRecordTest", "event=gl_object_trace_started has_window=%d", window != nullptr);
        }
    }
#endif
    if (!create_sync() || !wait_sync() || !destroy_sync()) { impl->fail("EGL fences unavailable"); return; }
    auto* buffer = gst_sample_get_buffer(sample);
#ifdef PLAYBACK_DIAGNOSTICS
    static const bool tracePresentation = std::getenv("PLAYBACK_TEST_PRESENTATION_TRACE") != nullptr;
    if (tracePresentation && buffer) {
        const auto* segment = gst_sample_get_segment(sample);
        auto* clock = gst_element_get_clock(sink);
        const auto running = clock ? gst_clock_get_time(clock)-gst_element_get_base_time(sink) : GST_CLOCK_TIME_NONE;
        if (clock) gst_object_unref(clock);
        __android_log_print(ANDROID_LOG_INFO,"PlaybackRecord",
            "event=video_time now_ns=%lld pts=%llu duration=%llu start=%llu base=%llu rate=%.4f sample_running=%llu clock_running=%llu",
            static_cast<long long>(now_ns()), static_cast<unsigned long long>(GST_BUFFER_PTS(buffer)),
            static_cast<unsigned long long>(GST_BUFFER_DURATION(buffer)),static_cast<unsigned long long>(segment->start),
            static_cast<unsigned long long>(segment->base),segment->rate,
            static_cast<unsigned long long>(gst_segment_to_running_time(segment,GST_FORMAT_TIME,GST_BUFFER_PTS(buffer))),
            static_cast<unsigned long long>(running));
    }
#endif
    auto video = std::make_shared<Video>();
    video->sample = impl->videoTexture.retain2D(context, sample);
    if (!video->sample) { impl->fail("recording could not obtain final GLMemory/2D output"); return; }
    video->owner = GST_GL_CONTEXT(gst_object_ref(context));
    video->display = eglGetCurrentDisplay(); video->context = eglGetCurrentContext();
    video->time = now_ns();
    g_object_get(sink, "rotate-method", &video->orientation, nullptr);
    video->sync = create_sync()(video->display, EGL_SYNC_FENCE_KHR, nullptr);
    if (video->sync == EGL_NO_SYNC_KHR) { impl->fail("recording input fence unavailable"); return; }
    glFlush();
    {
        std::lock_guard<std::mutex> lock(impl->mutex);
        if (impl->phase >= 2 || impl->cancelled || impl->end || impl->holdFrames) return;
        video->graphicsGeneration = impl->frameGeneration;
        impl->latest.swap(video); // one pending sample; release the retired sample outside lock
        impl->wake.notify_one();
    }
}
void PlaybackOutputRecording::audio(const int16_t* pcm, int frames, int rate, int channels, int64_t time) {
    try {
    if (impl->phase >= 2 || impl->cancelled || frames <= 0) return;
    std::lock_guard<std::mutex> lock(impl->mutex);
    if (impl->phase >= 2 || impl->cancelled) return;
    // Detachment can wait for the audio device. Keep only samples belonging to
    // the frozen output interval while the sink publishes its confirmed PCM.
    if (impl->end) {
        if (time >= impl->end) return;
        const auto remaining = impl->end - time;
        if (remaining < int64_t(frames) * NS / rate)
            frames = static_cast<int>((remaining * rate + NS - 1) / NS);
        if (frames <= 0) return;
    }
#ifdef PLAYBACK_DIAGNOSTICS
    if (impl->traceAudioTimeline) {
        if (impl->previousPcmEnd >= 0) {
            const auto delta = time - impl->previousPcmEnd;
            impl->minPcmDelta = std::min(impl->minPcmDelta, delta);
            impl->maxPcmDelta = std::max(impl->maxPcmDelta, delta);
            impl->pcmGaps += delta > 1000000;
            impl->pcmOverlaps += delta < -1000000;
        }
        impl->previousPcmEnd = time + int64_t(frames)*NS/rate;
        ++impl->pcmSlices;
        const auto now = now_ns();
        if (now - impl->timelineReport >= NS) {
            __android_log_print(ANDROID_LOG_INFO, "PlaybackRecord",
                "event=pcm_timeline id=%p time_ns=%lld slices=%u gaps=%u overlaps=%u min_delta_us=%lld max_delta_us=%lld",
                impl.get(), static_cast<long long>(time), impl->pcmSlices, impl->pcmGaps, impl->pcmOverlaps,
                static_cast<long long>(impl->minPcmDelta/1000), static_cast<long long>(impl->maxPcmDelta/1000));
            impl->timelineReport = now;
            impl->pcmSlices = impl->pcmGaps = impl->pcmOverlaps = 0;
            impl->minPcmDelta = impl->maxPcmDelta = 0;
        }
    }
    // S16 conversion can dither a muted input to -1/0/+1. Device-input probes
    // confirmed this quantization floor; strict zero misses real mute boundaries.
    // One LSB is at most -90.3 dBFS, well below the unchanged decoded-audio check.
    // This classification is diagnostic only: never modify the recorded samples.
    const bool silent = std::none_of(pcm,pcm+size_t(frames)*channels,
        [](int16_t value){return value < -1 || value > 1;});
    if (silent) {
        // Device-consumption slices can contain just a few zero-crossing samples.
        // Confirm 20ms of contiguous silence before reporting a state transition;
        // retain its actual first-sample time instead of the later confirmation time.
        if (impl->silentSince < 0 || time > impl->silentUntil + 2 * 1000000 || time < impl->silentSince)
            impl->silentSince = time;
        impl->silentUntil = time + int64_t(frames) * NS / rate;
    } else { impl->silentSince = impl->silentUntil = -1; }
    const bool confirmed = !silent || impl->silentUntil-impl->silentSince >= 20 * 1000000;
    if (confirmed && (!impl->hasPcmState || impl->silentPcm != silent)) {
        impl->hasPcmState = true; impl->silentPcm = silent;
        __android_log_print(ANDROID_LOG_INFO,"PlaybackRecord","event=pcm_state id=%p time_ns=%lld silent=%d frames=%d",
            impl.get(),static_cast<long long>(silent ? impl->silentSince : time),silent,frames);
    }
#endif
    const size_t bytes = size_t(frames)*channels*2;
    if (impl->audioBytes+bytes > 48000*2*2 || impl->audioQueue.size() >= 128) {
        impl->error = "recording PCM queue exceeded one second"; impl->cancelled = true;
    } else {
        impl->audioQueue.push_back({time,rate,channels,std::vector<int16_t>(pcm,pcm+frames*channels)}); impl->audioBytes += bytes;
    }
    impl->wake.notify_one();
    } catch (const std::exception&) { impl->fail("recording PCM allocation failed"); }
}
void PlaybackOutputRecording::composition(bool crop, const uint8_t* rgba, int width, int height, double aspect) {
    std::lock_guard<std::mutex> lock(impl->mutex);
    impl->crop = crop;
    if (std::isfinite(aspect) && aspect > 0) impl->viewportAspect = aspect;
    if (width < 0 || height < 0) return; // crop-only update
    impl->overlayWidth = width; impl->overlayHeight = height;
    impl->overlay.clear(); if (rgba) impl->overlay.assign(rgba,rgba+size_t(width)*height*4);
    ++impl->overlayVersion;
}
void PlaybackOutputRecording::beginStop() {
    std::lock_guard<std::mutex> lock(impl->mutex);
    if (impl->phase >= 3 || impl->end) return;
    impl->end = now_ns();
    impl->wake.notify_one();
}
void PlaybackOutputRecording::stop(bool cancel) {
#ifdef PLAYBACK_DIAGNOSTICS
    const gint64 testEnterNs = std::getenv("PLAYBACK_TEST_RECORDING_STOP_TRACE") ? now_ns() : 0;
#endif
    std::lock_guard<std::mutex> lock(impl->mutex);
    if (impl->phase >= 3) return;
    if (!impl->end) impl->end = now_ns();
#ifdef PLAYBACK_DIAGNOSTICS
    if (testEnterNs) __android_log_print(ANDROID_LOG_INFO, "PlaybackRecord",
        "event=test_stop enter_ns=%lld end_ns=%lld cancel=%d", static_cast<long long>(testEnterNs),
        static_cast<long long>(impl->end), cancel);
#endif
    if (cancel) impl->cancelled = true;
    impl->stopReady = true;
    impl->phase = 2; impl->wake.notify_one();
}
bool PlaybackOutputRecording::done() const { return impl->phase >= 3; }
bool PlaybackOutputRecording::holdPlaybackFrames() {
    std::lock_guard<std::mutex> lock(impl->mutex);
    if (impl->phase != 1 || impl->cancelled) return false;
    if (!impl->holdFrames) {
        impl->holdFrames = true;
        ++impl->frameGeneration;
    }
    impl->wake.notify_one();
    return impl->framesHeld;
}
bool PlaybackOutputRecording::resumePlaybackFrames() {
    std::lock_guard<std::mutex> lock(impl->mutex);
    if (impl->phase != 1 || impl->cancelled || !impl->framesHeld) return false;
    impl->holdFrames = false;
    impl->framesHeld = false;
    impl->wake.notify_one();
    return true;
}
void PlaybackOutputRecording::abort(const char* reason) { impl->fail(reason); }
std::string PlaybackOutputRecording::status() const {
    std::lock_guard<std::mutex> lock(impl->mutex);
    std::ostringstream result;
    const auto elapsed = impl->start ? std::max<int64_t>(0,(impl->end ? impl->end : now_ns())-impl->start)/1000000 : 0;
    result << impl->phase.load() << '\t' << elapsed << '\t' << impl->width << '\t' << impl->height << '\t' << impl->frames.load() << '\t' << impl->error;
    return result.str();
}

using RecordingLease = std::shared_ptr<PlaybackOutputRecording>;
extern "C" JNIEXPORT jstring JNICALL Java_com_ai_playback_PlaybackRecording_nativePoll(JNIEnv* env, jobject, jlong lease) {
    return env->NewStringUTF((*reinterpret_cast<RecordingLease*>(lease))->status().c_str());
}
extern "C" JNIEXPORT void JNICALL Java_com_ai_playback_PlaybackRecording_nativeStop(JNIEnv*, jobject, jlong lease, jboolean cancel) {
    (*reinterpret_cast<RecordingLease*>(lease))->stop(cancel);
}
extern "C" JNIEXPORT void JNICALL Java_com_ai_playback_PlaybackRecording_nativeDispose(JNIEnv*, jobject, jlong lease) {
    delete reinterpret_cast<RecordingLease*>(lease);
}
extern "C" JNIEXPORT void JNICALL Java_com_ai_playback_PlaybackRecording_nativeComposition(JNIEnv* env, jobject,
    jlong lease, jboolean crop, jobject rgba, jint width, jint height, jdouble aspect) {
    if (rgba && (width <= 0 || height <= 0 || width > 1920 || height > 1920 ||
        env->GetDirectBufferCapacity(rgba) < int64_t(width)*height*4)) return;
    const auto& recording = *reinterpret_cast<RecordingLease*>(lease);
    try {
        recording->composition(crop,
            rgba ? static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgba)) : nullptr, width, height, aspect);
    } catch (const std::exception&) { recording->abort("recording overlay allocation failed"); }
}
