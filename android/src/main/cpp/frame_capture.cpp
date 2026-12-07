#include "frame_capture.h"
#include "video_texture.h"
#include <gst/video/videooverlay.h>
#include <gst/gl/gl.h>
#include <gst/gl/gstglfuncs.h>
#include <gst/video/gstvideoaffinetransformationmeta.h>
#include <sstream>
#include <new>
#include <memory>
#include <mutex>

namespace {
constexpr gsize MAX_RGBA_BYTES = 32 * 1024 * 1024;
struct Readback {
    GstBuffer* buffer;
    GstGLMemory* memory;
    const PlaybackCaptureRequest* request;
    PlaybackCapturedFrame* result;
    bool ok = false;
};

void read_pixels(GstGLContext* context, gpointer data) {
    auto& task = *static_cast<Readback*>(data);
    if (task.request->cancelled) return;
    auto* gl = context->gl_vtable;
    auto* sync = gst_buffer_get_gl_sync_meta(task.buffer);
    if (sync) gst_gl_sync_meta_wait(sync, context);
    if (task.request->cancelled) return;
    // This is a one-shot exception, isolated from the normal GPU filter. Do not map pooled
    // GLMemory to CPU: that would retain a CPU shadow allocation on every captured pool slot.
    const bool es3 = gst_gl_context_check_gl_version(context, GST_GL_API_GLES2, 3, 0);
    GLint draw = 0, read = 0, alignment = 0, rowLength = 0, skipRows = 0, skipPixels = 0, pack = 0;
    gl->GetIntegerv(GL_FRAMEBUFFER_BINDING, &draw);
    gl->GetIntegerv(GL_PACK_ALIGNMENT, &alignment);
    if (es3) {
        gl->GetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &read);
        gl->GetIntegerv(GL_PACK_ROW_LENGTH, &rowLength);
        gl->GetIntegerv(GL_PACK_SKIP_ROWS, &skipRows);
        gl->GetIntegerv(GL_PACK_SKIP_PIXELS, &skipPixels);
        gl->GetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &pack);
        gl->BindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        gl->PixelStorei(GL_PACK_ROW_LENGTH, 0);
        gl->PixelStorei(GL_PACK_SKIP_ROWS, 0);
        gl->PixelStorei(GL_PACK_SKIP_PIXELS, 0);
    }
    gl->PixelStorei(GL_PACK_ALIGNMENT, 1);
    GLuint fbo = 0;
    gl->GenFramebuffers(1, &fbo);
    gl->BindFramebuffer(GL_FRAMEBUFFER, fbo);
    gl->FramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
        gst_gl_memory_get_texture_id(task.memory), 0);
    if (gl->CheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
        gl->ReadPixels(0, 0, task.result->width, task.result->height,
            GL_RGBA, GL_UNSIGNED_BYTE, task.result->rgba.data());
        task.ok = gl->GetError() == GL_NO_ERROR;
    }
    gl->BindFramebuffer(GL_FRAMEBUFFER, draw);
    if (es3) {
        gl->BindFramebuffer(GL_READ_FRAMEBUFFER, read);
        gl->BindBuffer(GL_PIXEL_PACK_BUFFER, pack);
        gl->PixelStorei(GL_PACK_ROW_LENGTH, rowLength);
        gl->PixelStorei(GL_PACK_SKIP_ROWS, skipRows);
        gl->PixelStorei(GL_PACK_SKIP_PIXELS, skipPixels);
    }
    gl->PixelStorei(GL_PACK_ALIGNMENT, alignment);
    if (fbo) gl->DeleteFramebuffers(1, &fbo);
}
PlaybackCapturedFrame capture_sample(GstElement* video, GstSample* sample, const PlaybackCaptureRequest& request) {
    PlaybackCapturedFrame out;
    out.detail = "NO_FRAME";
    if (request.cancelled) return out;
    auto* buffer = gst_sample_get_buffer(sample);
    auto* caps = gst_sample_get_caps(sample);
    auto* segment = gst_sample_get_segment(sample);
    GstVideoInfo info;
    if (!buffer || !caps || !gst_video_info_from_caps(&info, caps) ||
        !segment || segment->format != GST_FORMAT_TIME || !GST_BUFFER_PTS_IS_VALID(buffer)) return out;
    const auto position = gst_segment_to_stream_time(segment, GST_FORMAT_TIME, GST_BUFFER_PTS(buffer));
    if (!GST_CLOCK_TIME_IS_VALID(position) || position > G_MAXINT64) return out;
    out.positionNs = static_cast<gint64>(position);
    out.width = GST_VIDEO_INFO_WIDTH(&info); out.height = GST_VIDEO_INFO_HEIGHT(&info);
    const guint64 bytes = static_cast<guint64>(out.width) * out.height * 4;
    if (out.width <= 0 || out.height <= 0 || bytes > MAX_RGBA_BYTES) { out.detail = "TOO_LARGE"; return out; }
    if (GST_VIDEO_INFO_FORMAT(&info) != GST_VIDEO_FORMAT_RGBA || gst_buffer_n_memory(buffer) != 1) {
        out.detail = "UNSUPPORTED_FORMAT"; return out;
    }
    auto* memory = gst_buffer_peek_memory(buffer, 0);
    if (!gst_is_gl_memory(memory)) { out.detail = "UNSUPPORTED_FORMAT"; return out; }
    auto* texture = GST_GL_MEMORY_CAST(memory);
    if (texture->tex_target != GST_GL_TEXTURE_TARGET_2D ||
        texture->tex_width < static_cast<guint>(out.width) || texture->valign.padding_left || texture->valign.padding_top) {
        out.detail = "UNSUPPORTED_FORMAT"; return out;
    }
    gint orientation = 0;
    g_object_get(video, "rotate-method", &orientation, nullptr); // Actual method, including automatic tag resolution.
    if (orientation < 0 || orientation > 7) { out.detail = "UNSUPPORTED_FORMAT"; return out; }
    gfloat matrix[16];
    gst_gl_get_affine_transformation_meta_as_ndc(gst_buffer_get_video_affine_transformation_meta(buffer), matrix);
    // The output uses 2D affine placement, just like glimagesink; reject perspective/3D rather than guess.
    if (matrix[3] != 0 || matrix[7] != 0 || matrix[15] != 1) { out.detail = "UNSUPPORTED_FORMAT"; return out; }
    std::ostringstream metadata;
    metadata.imbue(std::locale::classic());
    metadata << info.par_n << '\t' << info.par_d << '\t' << orientation << '\t'
        << matrix[0] << '\t' << matrix[1] << '\t' << matrix[4] << '\t' << matrix[5] << '\t'
        << matrix[12] << '\t' << matrix[13];
    try { out.rgba.resize(bytes); }
    catch (const std::bad_alloc&) { out.detail = "ALLOCATION_FAILED"; return out; }
    Readback task{buffer, texture, &request, &out};
    gst_gl_context_thread_add(texture->mem.context, read_pixels, &task);
    if (!task.ok || request.cancelled) {
        out.rgba.clear(); out.detail = request.cancelled ? "CANCELLED" : "READBACK_FAILED";
    } else out.detail = metadata.str();
    return out;
}

struct CaptureDraw {
    std::mutex mutex;
    const PlaybackCaptureRequest* request;
    PlaybackCapturedFrame result;
};

gboolean capture_draw(GstElement* video, GstGLContext* context, GstSample* sample, gpointer data) {
    auto& draw = **static_cast<std::shared_ptr<CaptureDraw>*>(data);
    std::lock_guard<std::mutex> lock(draw.mutex);
    if (!draw.request) return FALSE;
    PlaybackVideoTexture converter;
    auto frame = std::unique_ptr<GstSample, decltype(&gst_sample_unref)>(converter.retain2D(context, sample), gst_sample_unref);
    if (frame) draw.result = capture_sample(video, frame.get(), *draw.request);
    else draw.result.detail = "READBACK_FAILED";
    draw.request = nullptr;
    return FALSE;
}
}

PlaybackCapturedFrame playback_capture_frame(GstElement* video, const PlaybackCaptureRequest& request) {
    GstSample* sample = nullptr;
    if (video && !request.cancelled) g_object_get(video, "last-sample", &sample, nullptr);
    if (!sample) {
        PlaybackCapturedFrame result;
        result.detail = "NO_FRAME";
        return result;
    }
    auto sampleOwner = std::unique_ptr<GstSample, decltype(&gst_sample_unref)>(sample, gst_sample_unref);
    auto* buffer = gst_sample_get_buffer(sample);
    auto* memory = buffer && gst_buffer_n_memory(buffer) == 1 ? gst_buffer_peek_memory(buffer, 0) : nullptr;
    if (!memory || !gst_is_gl_memory(memory) || GST_GL_MEMORY_CAST(memory)->tex_target != GST_GL_TEXTURE_TARGET_EXTERNAL_OES)
        return capture_sample(video, sample, request);

    // OES is a shared, advancing texture. Read it during the sink's redraw,
    // including when paused, so the pixels belong to the sample being drawn.
    auto draw = std::make_shared<CaptureDraw>();
    draw->request = &request;
    draw->result.detail = "NO_FRAME";
    const gulong handler = g_signal_connect_data(video, "client-draw", G_CALLBACK(capture_draw),
        new std::shared_ptr<CaptureDraw>(draw), [](gpointer data, GClosure*) {
            delete static_cast<std::shared_ptr<CaptureDraw>*>(data);
        }, G_CONNECT_DEFAULT);
    gst_video_overlay_expose(GST_VIDEO_OVERLAY(video));
    g_signal_handler_disconnect(video, handler);
    std::lock_guard<std::mutex> lock(draw->mutex);
    draw->request = nullptr;
    return std::move(draw->result);
}
