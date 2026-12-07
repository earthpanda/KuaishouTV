#include "input_uri.h"
#include <gst/base/gstbasesrc.h>
#include <cerrno>
#include <climits>
#include <sys/stat.h>
#include <unistd.h>

// A provider can grant an fd without granting permission to reopen its path,
// including /proc/self/fd. GstBaseSrc supplies byte-range pull scheduling while
// pread uses the existing authorization and leaves the caller's file offset alone.
typedef struct {
    GstBaseSrc parent;
    gint fd;
    gint flushing;
} GstPlaybackFdSource;
typedef struct { GstBaseSrcClass parent; } GstPlaybackFdSourceClass;

static void uri_interface_init(gpointer interface, gpointer);
G_DEFINE_TYPE_WITH_CODE(GstPlaybackFdSource, gst_playback_fd_source, GST_TYPE_BASE_SRC,
    G_IMPLEMENT_INTERFACE(GST_TYPE_URI_HANDLER, uri_interface_init))

static gboolean source_start(GstBaseSrc* base) {
    auto* source = reinterpret_cast<GstPlaybackFdSource*>(base);
    struct stat info{};
    if (source->fd < 0 || fstat(source->fd, &info) != 0 || !S_ISREG(info.st_mode) || info.st_size < 0) {
        GST_ELEMENT_ERROR(source, RESOURCE, OPEN_READ,
            ("Authorized input is not an available regular file"), (nullptr));
        return FALSE;
    }
    g_atomic_int_set(&source->flushing, 0);
    return TRUE;
}

static gboolean source_size(GstBaseSrc* base, guint64* size) {
    auto* source = reinterpret_cast<GstPlaybackFdSource*>(base);
    struct stat info{};
    if (source->fd < 0 || fstat(source->fd, &info) != 0 || info.st_size < 0) return FALSE;
    *size = static_cast<guint64>(info.st_size);
    return TRUE;
}

static GstFlowReturn source_fill(GstBaseSrc* base, guint64 offset, guint length, GstBuffer* buffer) {
    auto* source = reinterpret_cast<GstPlaybackFdSource*>(base);
    if (offset > G_MAXINT64 || length > static_cast<guint64>(G_MAXINT64) - offset) {
        GST_ELEMENT_ERROR(source, RESOURCE, READ, ("Input byte range is too large"), (nullptr));
        return GST_FLOW_ERROR;
    }
    GstMapInfo mapped{};
    if (!gst_buffer_map(buffer, &mapped, GST_MAP_WRITE)) return GST_FLOW_ERROR;
    if (mapped.size < length) {
        gst_buffer_unmap(buffer, &mapped);
        GST_ELEMENT_ERROR(source, RESOURCE, READ, ("Input allocation is smaller than its requested range"), (nullptr));
        return GST_FLOW_ERROR;
    }
    gsize total = 0;
    gint error = 0;
    while (total < length && !g_atomic_int_get(&source->flushing)) {
        const auto count = pread(source->fd, mapped.data + total, length - total,
            static_cast<off_t>(offset + total));
        if (count < 0) {
            if (errno == EINTR) continue;
            error = errno;
            break;
        }
        if (count == 0) break;
        total += static_cast<gsize>(count);
    }
    gst_buffer_unmap(buffer, &mapped);
    if (g_atomic_int_get(&source->flushing)) return GST_FLOW_FLUSHING;
    if (error) {
        GST_ELEMENT_ERROR(source, RESOURCE, READ,
            ("Could not read authorized input descriptor"), ("errno=%d", error));
        return GST_FLOW_ERROR;
    }
    if (total == 0 && length != 0) return GST_FLOW_EOS;
    gst_buffer_resize(buffer, 0, total);
    GST_BUFFER_OFFSET(buffer) = offset;
    GST_BUFFER_OFFSET_END(buffer) = offset + total;
    return GST_FLOW_OK;
}

static gboolean source_unlock(GstBaseSrc* base) {
    g_atomic_int_set(&reinterpret_cast<GstPlaybackFdSource*>(base)->flushing, 1);
    return TRUE;
}
static gboolean source_unlock_stop(GstBaseSrc* base) {
    g_atomic_int_set(&reinterpret_cast<GstPlaybackFdSource*>(base)->flushing, 0);
    return TRUE;
}

static void gst_playback_fd_source_class_init(GstPlaybackFdSourceClass* klass) {
    auto* element = GST_ELEMENT_CLASS(klass);
    auto* base = GST_BASE_SRC_CLASS(klass);
    gst_element_class_set_static_metadata(element, "Authorized descriptor source", "Source/File",
        "Random-access reads from a session-owned descriptor", "PlaybackSDK");
    static GstStaticPadTemplate pad = GST_STATIC_PAD_TEMPLATE("src", GST_PAD_SRC, GST_PAD_ALWAYS, GST_STATIC_CAPS_ANY);
    gst_element_class_add_static_pad_template(element, &pad);
    base->start = source_start;
    base->get_size = source_size;
    base->is_seekable = [](GstBaseSrc*) -> gboolean { return TRUE; };
    base->fill = source_fill;
    base->unlock = source_unlock;
    base->unlock_stop = source_unlock_stop;
}

static void gst_playback_fd_source_init(GstPlaybackFdSource* source) {
    source->fd = -1;
    g_atomic_int_set(&source->flushing, 0);
    gst_base_src_set_format(GST_BASE_SRC(source), GST_FORMAT_BYTES);
    gst_base_src_set_dynamic_size(GST_BASE_SRC(source), TRUE);
}

static GstURIType uri_type(GType) { return GST_URI_SRC; }
static const gchar* const* uri_protocols(GType) {
    static const gchar* protocols[] = {"playbackfd", nullptr};
    return protocols;
}
static gchar* uri_get(GstURIHandler* handler) {
    return g_strdup_printf("playbackfd://%d", reinterpret_cast<GstPlaybackFdSource*>(handler)->fd);
}
static gboolean uri_set(GstURIHandler* handler, const gchar* uri, GError** error) {
    gchar* end = nullptr;
    errno = 0;
    const gchar* number = uri && g_str_has_prefix(uri, "playbackfd://") ? uri + 13 : nullptr;
    const auto fd = number ? g_ascii_strtoll(number, &end, 10) : -1;
    if (!number || number == end || *end || errno || fd < 0 || fd > INT_MAX) {
        g_set_error_literal(error, GST_URI_ERROR, GST_URI_ERROR_BAD_URI, "Invalid descriptor URI");
        return FALSE;
    }
    reinterpret_cast<GstPlaybackFdSource*>(handler)->fd = static_cast<gint>(fd);
    return TRUE;
}
static void uri_interface_init(gpointer interface, gpointer) {
    auto* uri = static_cast<GstURIHandlerInterface*>(interface);
    uri->get_type = uri_type;
    uri->get_protocols = uri_protocols;
    uri->get_uri = uri_get;
    uri->set_uri = uri_set;
}

std::string playback_uri_for_fd(int fd) {
    struct stat info{};
    // fdsrc is a PushSrc. Its byte seeks do not give qtdemux the same segment
    // accounting as pull scheduling, and can produce an invalid base at EOF.
    if (fd >= 0 && fstat(fd, &info) == 0 && S_ISREG(info.st_mode)) {
        static gsize registered = 0;
        if (g_once_init_enter(&registered)) {
            // Native test modules may also link this source; reuse the process registry.
            GstElementFactory* existing = gst_element_factory_find("playbackfdsrc");
            const gboolean success = existing || gst_element_register(nullptr, "playbackfdsrc", GST_RANK_PRIMARY,
                gst_playback_fd_source_get_type());
            if (existing) gst_object_unref(existing);
            g_once_init_leave(&registered, success ? 1 : 2);
        }
        return registered == 1 ? "playbackfd://" + std::to_string(fd) : std::string{};
    }
    return "fd://" + std::to_string(fd);
}
