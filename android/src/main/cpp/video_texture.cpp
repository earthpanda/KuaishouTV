#include "video_texture.h"
#include <gst/gl/gstglfuncs.h>
#include <gst/video/gstvideoaffinetransformationmeta.h>
#include <cstring>

PlaybackVideoTexture::~PlaybackVideoTexture() {
    gst_clear_object(&converter_);
}

GstSample* PlaybackVideoTexture::retain2D(GstGLContext* context, GstSample* sample) {
    GstBuffer* buffer = gst_sample_get_buffer(sample);
    GstCaps* caps = gst_sample_get_caps(sample);
    if (!buffer || !caps || gst_buffer_n_memory(buffer) != 1) return nullptr;
    auto* memory = gst_buffer_peek_memory(buffer, 0);
    if (!gst_is_gl_memory(memory)) return nullptr;
    const auto target = GST_GL_MEMORY_CAST(memory)->tex_target;
    if (target == GST_GL_TEXTURE_TARGET_2D) return gst_sample_ref(sample);
    if (target != GST_GL_TEXTURE_TARGET_EXTERNAL_OES) return nullptr;

    if (converter_ && converter_->context != context) gst_clear_object(&converter_);
    if (!converter_) converter_ = gst_gl_color_convert_new(context);
    GstCaps* output = gst_caps_copy(caps);
    gst_caps_set_simple(output, "texture-target", G_TYPE_STRING, "2D", nullptr);
    GstBuffer* converted = nullptr;
    if (gst_gl_color_convert_set_caps(converter_, caps, output)) {
        auto* gl = context->gl_vtable;
        const bool es3 = gst_gl_context_check_gl_version(context, GST_GL_API_GLES2, 3, 0);
        GLint viewport[4], draw = 0, read = 0;
        gl->GetIntegerv(GL_VIEWPORT, viewport);
        gl->GetIntegerv(GL_FRAMEBUFFER_BINDING, &draw);
        if (es3) gl->GetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &read);
        converted = gst_gl_color_convert_perform(converter_, buffer);
        gl->BindFramebuffer(GL_FRAMEBUFFER, draw);
        if (es3) gl->BindFramebuffer(GL_READ_FRAMEBUFFER, read);
        gl->Viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
    }
    GstSample* result = nullptr;
    if (converted) {
        gst_buffer_copy_into(converted, buffer, GST_BUFFER_COPY_TIMESTAMPS, 0, -1);
        if (auto* affine = gst_buffer_get_video_affine_transformation_meta(buffer)) {
            auto* copy = gst_buffer_add_video_affine_transformation_meta(converted);
            std::memcpy(copy->matrix, affine->matrix, sizeof(copy->matrix));
        }
        result = gst_sample_new(converted, output, gst_sample_get_segment(sample), nullptr);
        gst_buffer_unref(converted);
    }
    gst_caps_unref(output);
    return result;
}
