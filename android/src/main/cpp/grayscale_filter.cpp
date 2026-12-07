#include "grayscale_filter.h"
#include <gst/gl/gl.h>
#include <gst/gl/gstglfuncs.h>
#include <android/log.h>

typedef struct {
    GstGLFilter parent;
    GstGLShader* shader;
    gint enabled; // Atomic control-thread parameter; sampled once per rendered frame.
    gboolean same_caps;
    GMutex mutex;
    guint64 processed;
} PlaybackGrayscale;
typedef struct { GstGLFilterClass parent; } PlaybackGrayscaleClass;
G_DEFINE_TYPE(PlaybackGrayscale, playback_grayscale, GST_TYPE_GL_FILTER)
enum { PROP_0, PROP_ENABLED };

// Only 2D frames enter the grayscale shader. Original OES frames bypass it.
// This is an SDR display effect, not a replacement for HDR transfer/tone mapping.
static const char* FRAGMENT =
    "#ifdef GL_ES\nprecision mediump float;\n#endif\n"
    "varying vec2 v_texcoord;\n"
    "uniform sampler2D tex;\n"
    "uniform float grayscale;\n"
    "void main() {\n"
    "  vec4 rgba = texture2D(tex, v_texcoord);\n"
    "  float gray = dot(rgba.rgb, vec3(0.299, 0.587, 0.114));\n"
    "  gl_FragColor = vec4(mix(rgba.rgb, vec3(gray), grayscale), rgba.a);\n"
    "}\n";

static gboolean gl_start(GstGLBaseFilter* base) {
    if (!GST_GL_BASE_FILTER_CLASS(playback_grayscale_parent_class)->gl_start(base)) return FALSE;
    auto* self = reinterpret_cast<PlaybackGrayscale*>(base);
    GError* error = nullptr;
    // The stages are transferred to the shader. Compile once per GL context, never per frame.
    self->shader = gst_gl_shader_new_link_with_stages(base->context, &error,
        gst_glsl_stage_new_default_vertex(base->context),
        gst_glsl_stage_new_with_string(base->context, GL_FRAGMENT_SHADER,
            GST_GLSL_VERSION_NONE, GST_GLSL_PROFILE_ES, FRAGMENT), nullptr);
    if (!self->shader) {
        GST_ELEMENT_ERROR(self, RESOURCE, FAILED, ("GPU grayscale shader compilation failed"),
            ("%s", error ? error->message : "unknown shader error"));
        g_clear_error(&error);
        return FALSE;
    }
#ifdef PLAYBACK_DIAGNOSTICS
    __android_log_print(ANDROID_LOG_INFO, "PlaybackVideo",
        "event=shader_ready effect=grayscale backend=gles memory=GLMemory texture=2D cpu_readback=false");
#endif
    return TRUE;
}

static void gl_stop(GstGLBaseFilter* base) {
    auto* self = reinterpret_cast<PlaybackGrayscale*>(base);
    // Both compilation and destruction happen with the owning GL context current.
    gst_clear_object(&self->shader);
    GST_GL_BASE_FILTER_CLASS(playback_grayscale_parent_class)->gl_stop(base);
}

static GstCaps* transform_caps(GstBaseTransform* transform, GstPadDirection, GstCaps* caps, GstCaps* filter) {
    auto* self = reinterpret_cast<PlaybackGrayscale*>(transform);
    GstCaps* result = gst_caps_ref(caps);
    if (g_atomic_int_get(&self->enabled)) {
        GstCaps* rgba2d = gst_caps_from_string("video/x-raw(memory:GLMemory),format=RGBA,texture-target=2D");
        gst_caps_unref(result);
        result = gst_caps_intersect_full(caps, rgba2d, GST_CAPS_INTERSECT_FIRST);
        gst_caps_unref(rgba2d);
    }
    if (!filter) return result;
    GstCaps* filtered = gst_caps_intersect_full(filter, result, GST_CAPS_INTERSECT_FIRST);
    gst_caps_unref(result);
    return filtered;
}

static gboolean set_caps(GstGLFilter* filter, GstCaps* input, GstCaps* output) {
    auto* self = reinterpret_cast<PlaybackGrayscale*>(filter);
    self->same_caps = gst_caps_is_equal(input, output);
    const gchar* target = gst_structure_get_string(gst_caps_get_structure(input, 0), "texture-target");
    const bool external = g_strcmp0(target, "external-oes") == 0;
    if (!self->same_caps) return FALSE;
    // OES textures belong to the MediaCodec SurfaceTexture. Pass allocation and
    // sync metadata through without creating a writable OES output pool.
    gst_base_transform_set_passthrough(GST_BASE_TRANSFORM(filter), external);
#ifdef PLAYBACK_DIAGNOSTICS
    gchar* in = gst_caps_to_string(input);
    gchar* out = gst_caps_to_string(output);
    __android_log_print(ANDROID_LOG_INFO, "PlaybackVideo",
        "event=filter_caps input=%s output=%s", in, out);
    g_free(in);
    g_free(out);
#endif
    return TRUE;
}

static GstFlowReturn prepare_output_buffer(GstBaseTransform* transform, GstBuffer* input, GstBuffer** output) {
    auto* self = reinterpret_cast<PlaybackGrayscale*>(transform);
    if (self->same_caps && !g_atomic_int_get(&self->enabled)) {
        // The base transform transfers ownership when input and output are identical.
        *output = input;
        return GST_FLOW_OK;
    }
    return GST_BASE_TRANSFORM_CLASS(playback_grayscale_parent_class)->prepare_output_buffer(transform, input, output);
}

static GstFlowReturn transform_buffer(GstBaseTransform* transform, GstBuffer* input, GstBuffer* output) {
    if (input == output) return GST_FLOW_OK;
    return GST_BASE_TRANSFORM_CLASS(playback_grayscale_parent_class)->transform(transform, input, output);
}

static gboolean draw(GstGLFilter* filter, GstGLMemory* input, gpointer data) {
    auto* self = reinterpret_cast<PlaybackGrayscale*>(filter);
    auto* gl = GST_GL_BASE_FILTER(filter)->context->gl_vtable;
    gst_gl_shader_use(self->shader);
    gl->ActiveTexture(GL_TEXTURE0);
    gl->BindTexture(GL_TEXTURE_2D, gst_gl_memory_get_texture_id(input));
    gst_gl_shader_set_uniform_1i(self->shader, "tex", 0);
    gst_gl_shader_set_uniform_1f(self->shader, "grayscale", *static_cast<const gboolean*>(data) ? 1.f : 0.f);
    gst_gl_filter_draw_fullscreen_quad(filter);
    return TRUE;
}

static gboolean filter_texture(GstGLFilter* filter, GstGLMemory* input, GstGLMemory* output) {
    auto* self = reinterpret_cast<PlaybackGrayscale*>(filter);
    if (!self->shader) return FALSE;
    if (filter->default_shader != self->shader) filter->valid_attributes = FALSE;
    filter->default_shader = self->shader; // Base quad helper resolves attributes from this shader.
    gboolean enabled = g_atomic_int_get(&self->enabled);
    if (!gst_gl_filter_render_to_target(filter, input, output, draw, &enabled)) return FALSE;
    if (enabled) {
        g_mutex_lock(&self->mutex);
        ++self->processed;
        g_mutex_unlock(&self->mutex);
    }
    return TRUE;
}

static void set_property(GObject* object, guint property, const GValue* value, GParamSpec* spec) {
    if (property == PROP_ENABLED) {
        auto* self = reinterpret_cast<PlaybackGrayscale*>(object);
        const gboolean enabled = g_value_get_boolean(value);
        if (g_atomic_int_exchange(&self->enabled, enabled) != enabled)
            gst_base_transform_reconfigure_sink(GST_BASE_TRANSFORM(self));
    } else G_OBJECT_WARN_INVALID_PROPERTY_ID(object, property, spec);
}

static void get_property(GObject* object, guint property, GValue* value, GParamSpec* spec) {
    if (property == PROP_ENABLED) {
        g_value_set_boolean(value, g_atomic_int_get(&reinterpret_cast<PlaybackGrayscale*>(object)->enabled));
    } else G_OBJECT_WARN_INVALID_PROPERTY_ID(object, property, spec);
}

static void finalize(GObject* object) {
    g_mutex_clear(&reinterpret_cast<PlaybackGrayscale*>(object)->mutex);
    G_OBJECT_CLASS(playback_grayscale_parent_class)->finalize(object);
}

static void playback_grayscale_class_init(PlaybackGrayscaleClass* klass) {
    auto* element = GST_ELEMENT_CLASS(klass);
    auto* transform = GST_BASE_TRANSFORM_CLASS(klass);
    auto* filter = GST_GL_FILTER_CLASS(klass);
    auto* gl = GST_GL_BASE_FILTER_CLASS(klass);
    gst_element_class_set_static_metadata(element, "Playback GPU grayscale", "Filter/Effect/Video",
        "GLES grayscale texture pass without CPU pixel mapping", "PlaybackSDK");
    GstCaps* caps = gst_caps_from_string("video/x-raw(memory:GLMemory),format=RGBA,texture-target=(string){2D,external-oes}");
    gst_element_class_add_pad_template(element, gst_pad_template_new("sink", GST_PAD_SINK, GST_PAD_ALWAYS, caps));
    gst_element_class_add_pad_template(element, gst_pad_template_new("src", GST_PAD_SRC, GST_PAD_ALWAYS, caps));
    gst_caps_unref(caps);
    gl->supported_gl_api = GST_GL_API_GLES2;
    gl->gl_start = gl_start;
    gl->gl_stop = gl_stop;
    // Keep allocation negotiated so the next effect frame can use the shader immediately.
    transform->transform_caps = transform_caps;
    transform->prepare_output_buffer = prepare_output_buffer;
    transform->transform = transform_buffer;
    filter->set_caps = set_caps;
    filter->filter_texture = filter_texture;
    G_OBJECT_CLASS(klass)->finalize = finalize;
    G_OBJECT_CLASS(klass)->set_property = set_property;
    G_OBJECT_CLASS(klass)->get_property = get_property;
    g_object_class_install_property(G_OBJECT_CLASS(klass), PROP_ENABLED,
        g_param_spec_boolean("enabled", "Grayscale enabled", "Selects the 2D grayscale shader on the running pipeline",
            FALSE, static_cast<GParamFlags>(G_PARAM_READWRITE | G_PARAM_STATIC_STRINGS | GST_PARAM_MUTABLE_PLAYING)));
}

static void playback_grayscale_init(PlaybackGrayscale* self) {
    g_mutex_init(&self->mutex);
    self->shader = nullptr;
    self->enabled = FALSE;
    self->same_caps = FALSE;
    self->processed = 0;
    // Input and output are different GPU textures; never sample the FBO's own attachment.
    gst_base_transform_set_in_place(GST_BASE_TRANSFORM(self), FALSE);
}

gboolean playback_register_grayscale() {
    return gst_element_register(nullptr, "playbackgrayscale", GST_RANK_NONE, playback_grayscale_get_type());
}

guint64 playback_grayscale_frames(GstElement* element) {
    auto* self = reinterpret_cast<PlaybackGrayscale*>(element);
    g_mutex_lock(&self->mutex);
    const auto count = self->processed;
    g_mutex_unlock(&self->mutex);
    return count;
}
