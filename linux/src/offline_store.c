#include "offline_store.h"

#include <errno.h>
#include <fcntl.h>
#include <glib/gstdio.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>
#include <zstd.h>

/* Updated URLs append a second index line; compact once there are enough
 * stale lines so the TSV cannot grow without bound. */
#define INDEX_COMPACT_APPENDS 256

/* Temp files older than this are leftovers from a crashed put, not a write
 * in progress, and are removed when the index is first loaded. */
#define STALE_TMP_SECONDS (60 * 60)

/* Trailing index column: how the payload file is encoded. 1 is the old
 * "legacy compressed" format (gzip, zlib or raw deflate) and stays readable;
 * 2 needs the trained dictionary. */
#define ENCODING_RAW    0
#define ENCODING_LEGACY 1
#define ENCODING_ZSTD   2

/* zstd level for the dictionary compression: the dictionary does most of the
 * work, 19 was the measured setting for the eLMS corpus. */
#define ZSTD_DICT_LEVEL 19

/* Environment override, then the paths the Linux packages install to:
 * make install (PREFIX=/usr or /usr/local), .deb (/usr) and Flatpak (/app). */
#define DICT_ENV "STI_ELMS_DICT"
static const gchar *const dict_paths[] = {
    "/usr/share/sti-elms/elms-dict.zstd",
    "/usr/local/share/sti-elms/elms-dict.zstd",
    "/app/share/sti-elms/elms-dict.zstd",
};

/* zstd frame magic, little endian (ZSTD_MAGICNUMBER). */
static const guchar ZSTD_MAGIC_BYTES[4] = {0x28, 0xb5, 0x2f, 0xfd};

typedef struct {
    gchar *file;
    gchar *mime;
    gint64 time;
    gint64 size; /* plain payload size; also the decompression bound */
    gint keep_class;
    gint encoding; /* ENCODING_*: how the file's bytes are stored */
} OfflineEntry;

struct OfflineStore {
    GMutex lock;
    gint ref_count; /* atomic: crawler workers may outlive the UI */
    gchar *dir;
    gchar *index_path;
    GHashTable *index; /* url -> OfflineEntry* */
    /* Payload files are content-addressed, so several URLs can reference the
     * same file: file name -> reference count. */
    GHashTable *file_refs;
    gint64 total_size;
    gint64 max_bytes;
    gboolean loaded;
    gint appends_since_compact;
    gint puts_in_flight; /* payload writes running outside the lock */
    /* Dictionary compression, loaded once at creation (NULL = gzip only).
     * CDict/DDict are immutable after creation and safe to share between
     * threads; each call reuses its thread's own CCtx/DCtx. */
    ZSTD_CDict *cdict;
    ZSTD_DDict *ddict;
};

static void offline_entry_free(OfflineEntry *entry) {
    if (entry == NULL) {
        return;
    }
    g_free(entry->file);
    g_free(entry->mime);
    g_free(entry);
}

static void offline_store_destroy(OfflineStore *store) {
    g_hash_table_destroy(store->index);
    g_hash_table_destroy(store->file_refs);
    ZSTD_freeCDict(store->cdict);
    ZSTD_freeDDict(store->ddict);
    g_mutex_clear(&store->lock);
    g_free(store->dir);
    g_free(store->index_path);
    g_free(store);
}

/* Payload files are content-addressed, so several index entries may share
 * one file. Caller holds the lock; the file is deleted with its last
 * reference. */
static void file_ref_locked(OfflineStore *store, const gchar *file) {
    gpointer value = g_hash_table_lookup(store->file_refs, file);
    gint refs = value != NULL ? GPOINTER_TO_INT(value) : 0;
    g_hash_table_insert(store->file_refs, g_strdup(file), GINT_TO_POINTER(refs + 1));
}

/* Caller holds the lock. */
static void file_unref_locked(OfflineStore *store, const gchar *file) {
    gpointer value = g_hash_table_lookup(store->file_refs, file);
    gint refs = value != NULL ? GPOINTER_TO_INT(value) : 0;
    if (refs > 1) {
        g_hash_table_insert(store->file_refs, g_strdup(file), GINT_TO_POINTER(refs - 1));
        return;
    }
    g_hash_table_remove(store->file_refs, file);
    if (refs == 1) {
        gchar *path = g_build_filename(store->dir, file, NULL);
        g_unlink(path);
        g_free(path);
    }
}

/* Textual payloads are worth compressing; images, video, audio, PDFs and
 * archives are already compressed. */
static gboolean mime_is_textual(const gchar *mime) {
    if (mime == NULL || *mime == '\0') {
        return FALSE;
    }
    gchar *lower = g_ascii_strdown(mime, -1);
    gboolean textual = g_str_has_prefix(lower, "text/")
                       || strstr(lower, "html") != NULL
                       || strstr(lower, "xml") != NULL
                       || strstr(lower, "json") != NULL
                       || strstr(lower, "javascript") != NULL
                       || strstr(lower, "css") != NULL
                       || strstr(lower, "svg") != NULL;
    g_free(lower);
    return textual;
}

/* gzip (RFC 1952) via zlib. FALSE when the payload cannot be deflated in one
 * pass (huge input) or zlib fails; the caller then stores the plain bytes. */
static gboolean gzip_compress(const gchar *data, gsize length,
                              gchar **out, gsize *out_length) {
    *out = NULL;
    *out_length = 0;
    if (length == 0 || length > G_MAXUINT) {
        return FALSE;
    }
    z_stream stream;
    memset(&stream, 0, sizeof stream);
    if (deflateInit2(&stream, Z_DEFAULT_COMPRESSION, Z_DEFLATED, 15 + 16, 8,
                     Z_DEFAULT_STRATEGY) != Z_OK) {
        return FALSE;
    }
    uLong bound = deflateBound(&stream, (uLong)length);
    if (bound > G_MAXUINT) {
        deflateEnd(&stream);
        return FALSE;
    }
    gchar *buffer = g_malloc(bound > 0 ? bound : 1);
    stream.next_in = (Bytef *)data;
    stream.avail_in = (uInt)length;
    stream.next_out = (Bytef *)buffer;
    stream.avail_out = (uInt)bound;
    gboolean ok = deflate(&stream, Z_FINISH) == Z_STREAM_END;
    if (ok) {
        *out = buffer;
        *out_length = (gsize)stream.total_out;
    } else {
        g_free(buffer);
    }
    deflateEnd(&stream);
    return ok;
}

/* Legacy payload header sniffing: gzip (RFC 1952) and zlib-wrapped deflate
 * (RFC 1950) start with a recognizable header, raw deflate (RFC 1951) does
 * not. */
static gboolean has_gzip_header(const gchar *data, gsize length) {
    return length >= 2 && (guchar)data[0] == 0x1f && (guchar)data[1] == 0x8b;
}

static gboolean has_zlib_header(const gchar *data, gsize length) {
    if (length < 2) {
        return FALSE;
    }
    guint first = (guchar)data[0];
    guint second = (guchar)data[1];
    return (first & 0x0f) == 8 && ((first << 8) | second) % 31 == 0;
}

/* Inflates with the given window bits, giving up when the result would
 * exceed max_length (the plain size recorded in the index): a corrupt or
 * truncated file must not balloon into unbounded memory. */
static GBytes *inflate_payload(const gchar *data, gsize length, gsize max_length,
                               gint window_bits) {
    z_stream stream;
    memset(&stream, 0, sizeof stream);
    if (inflateInit2(&stream, window_bits) != Z_OK) {
        return NULL;
    }
    GByteArray *out = g_byte_array_new();
    const gchar *input = data;
    gsize remaining = length;
    guint8 chunk[65536];
    gboolean ok = TRUE;
    for (;;) {
        if (stream.avail_in == 0 && remaining > 0) {
            gsize take = MIN(remaining, (gsize)G_MAXUINT);
            stream.next_in = (Bytef *)input;
            stream.avail_in = (uInt)take;
            input += take;
            remaining -= take;
        }
        stream.next_out = chunk;
        stream.avail_out = sizeof chunk;
        gint status = inflate(&stream, Z_NO_FLUSH);
        gsize produced = sizeof chunk - stream.avail_out;
        if (produced > 0) {
            if ((gsize)out->len + produced > max_length) {
                ok = FALSE;
                break;
            }
            g_byte_array_append(out, chunk, (guint)produced);
        }
        if (status == Z_STREAM_END) {
            break;
        }
        if (status != Z_OK || (stream.avail_in == 0 && remaining == 0 && produced == 0)) {
            ok = FALSE;
            break;
        }
    }
    inflateEnd(&stream);
    if (!ok) {
        g_byte_array_free(out, TRUE);
        return NULL;
    }
    return g_byte_array_free_to_bytes(out);
}

/* Encoding 1 is "legacy compressed": gzip (RFC 1952), zlib-wrapped deflate
 * (RFC 1950) or raw deflate (RFC 1951), whatever the writer used. gzip and
 * zlib carry a header that can be sniffed; raw deflate has none, and its
 * first bytes may coincidentally look like one of those headers, so a failed
 * wrapped attempt is retried headerless. A false zlib/gzip success is
 * practically impossible: both wrappers end in a checksum. */
static GBytes *legacy_decompress(const gchar *data, gsize length, gsize max_length) {
    gint sniffed = has_gzip_header(data, length) ? 15 + 16
                   : has_zlib_header(data, length) ? 15 : 0;
    if (sniffed != 0) {
        GBytes *bytes = inflate_payload(data, length, max_length, sniffed);
        if (bytes != NULL) {
            return bytes;
        }
    }
    return inflate_payload(data, length, max_length, -15);
}

/* Locates the trained eLMS dictionary: $STI_ELMS_DICT wins, then the paths
 * the Linux packages install it to. An explicitly empty $STI_ELMS_DICT
 * disables it (that is how make check runs the gzip-fallback test even on a
 * machine with the app installed). NULL when none exists. */
static gchar *find_dictionary_path(void) {
    const gchar *env = g_getenv(DICT_ENV);
    if (env != NULL) {
        if (*env == '\0') {
            return NULL; /* explicitly disabled */
        }
        if (g_file_test(env, G_FILE_TEST_IS_REGULAR)) {
            return g_strdup(env);
        }
        g_warning("offline store: %s=%s is not a readable file", DICT_ENV, env);
    }
    for (guint i = 0; i < G_N_ELEMENTS(dict_paths); i++) {
        if (g_file_test(dict_paths[i], G_FILE_TEST_IS_REGULAR)) {
            return g_strdup(dict_paths[i]);
        }
    }
    return NULL;
}

/* Loads the dictionary once per store. Both the compression and the
 * decompression dictionary must exist, otherwise the store could write
 * entries it cannot read back: keep gzip in that case. */
static void load_dictionary(OfflineStore *store) {
    gchar *path = find_dictionary_path();
    if (path == NULL) {
        return;
    }
    gchar *data = NULL;
    gsize length = 0;
    if (g_file_get_contents(path, &data, &length, NULL) && length > 0) {
        store->cdict = ZSTD_createCDict(data, length, ZSTD_DICT_LEVEL);
        store->ddict = ZSTD_createDDict(data, length);
    }
    if (store->cdict == NULL || store->ddict == NULL) {
        ZSTD_freeCDict(store->cdict);
        ZSTD_freeDDict(store->ddict);
        store->cdict = NULL;
        store->ddict = NULL;
    }
    g_free(data);
    g_free(path);
}

/* zstd contexts are kept per thread and reused: creating one allocates the
 * match workspace (multi-MB at level 19), which would otherwise be allocated
 * and freed for every cached page. The dictionary is passed per call, so a
 * context is not tied to a store; the destructor frees it at thread exit. */
static void free_cctx(gpointer context) {
    ZSTD_freeCCtx(context);
}

static void free_dctx(gpointer context) {
    ZSTD_freeDCtx(context);
}

static GPrivate zstd_cctx_key = G_PRIVATE_INIT(free_cctx);
static GPrivate zstd_dctx_key = G_PRIVATE_INIT(free_dctx);

static ZSTD_CCtx *thread_cctx(void) {
    ZSTD_CCtx *context = g_private_get(&zstd_cctx_key);
    if (context == NULL) {
        context = ZSTD_createCCtx();
        if (context != NULL) {
            g_private_set(&zstd_cctx_key, context);
        }
    }
    return context;
}

static ZSTD_DCtx *thread_dctx(void) {
    ZSTD_DCtx *context = g_private_get(&zstd_dctx_key);
    if (context == NULL) {
        context = ZSTD_createDCtx();
        if (context != NULL) {
            g_private_set(&zstd_dctx_key, context);
        }
    }
    return context;
}

/* zstd with the eLMS dictionary. FALSE when no dictionary is loaded or the
 * payload cannot be compressed in one pass; the caller then stores plain
 * bytes (or falls back to gzip). */
static gboolean zstd_compress(OfflineStore *store, const gchar *data, gsize length,
                              gchar **out, gsize *out_length) {
    *out = NULL;
    *out_length = 0;
    if (store->cdict == NULL || length == 0) {
        return FALSE;
    }
    size_t bound = ZSTD_compressBound(length);
    if (bound == 0) {
        return FALSE;
    }
    ZSTD_CCtx *context = thread_cctx();
    if (context == NULL) {
        return FALSE;
    }
    gchar *buffer = g_malloc(bound);
    size_t written = ZSTD_compress_usingCDict(context, buffer, bound, data, length,
                                             store->cdict);
    if (ZSTD_isError(written)) {
        g_free(buffer);
        return FALSE;
    }
    *out = buffer;
    *out_length = written;
    return TRUE;
}

/* Decompresses a dictionary-zstd payload, giving up unless the result is
 * exactly max_length (the plain size recorded in the index): a corrupt or
 * truncated file must not balloon into unbounded memory. */
static GBytes *zstd_decompress(OfflineStore *store, const gchar *data, gsize length,
                               gsize max_length) {
    if (store->ddict == NULL || length == 0) {
        return NULL;
    }
    /* The frame header records the plain size: it must agree with the index,
     * so a corrupt index cannot request a huge allocation either. */
    unsigned long long frame_size = ZSTD_getFrameContentSize(data, length);
    if (frame_size == ZSTD_CONTENTSIZE_ERROR || frame_size == ZSTD_CONTENTSIZE_UNKNOWN
        || frame_size != max_length) {
        return NULL;
    }
    ZSTD_DCtx *context = thread_dctx();
    if (context == NULL) {
        return NULL;
    }
    gchar *buffer = g_malloc(max_length > 0 ? max_length : 1);
    size_t written = ZSTD_decompress_usingDDict(context, buffer, max_length, data,
                                               length, store->ddict);
    if (ZSTD_isError(written) || written != max_length) {
        g_free(buffer);
        return NULL;
    }
    return g_bytes_new_take(buffer, written);
}

OfflineStore *offline_store_new(const gchar *base_dir, gint64 limit_bytes) {
    OfflineStore *store = g_new0(OfflineStore, 1);
    g_mutex_init(&store->lock);
    g_atomic_ref_count_init(&store->ref_count);
    store->dir = g_build_filename(base_dir, "offline-cache", NULL);
    if (g_mkdir_with_parents(store->dir, 0700) != 0) {
        /* Not fatal: every later write fails with its own warning, but one
         * clear message here points at the real cause (bad data directory). */
        g_warning("offline store: could not create %s: %s", store->dir,
                  g_strerror(errno));
    }
    store->index_path = g_build_filename(store->dir, "index.tsv", NULL);
    store->index = g_hash_table_new_full(g_str_hash, g_str_equal, g_free,
                                        (GDestroyNotify)offline_entry_free);
    store->file_refs = g_hash_table_new_full(g_str_hash, g_str_equal, g_free, NULL);
    store->max_bytes = limit_bytes > 0 ? limit_bytes : 500 * 1024 * 1024;
    load_dictionary(store);
    /* Nothing else touches the directory here: the first ensure_loaded_locked
     * (always before any put is in flight) parses the index and sweeps stale
     * temp and orphan files, so startup does not scan a large cache. */
    return store;
}

gboolean offline_store_has_dictionary(OfflineStore *store) {
    /* cdict is set once in offline_store_new and never changes: no lock. */
    return store != NULL && store->cdict != NULL;
}

OfflineStore *offline_store_ref(OfflineStore *store) {
    if (store != NULL) {
        g_atomic_ref_count_inc(&store->ref_count);
    }
    return store;
}

void offline_store_free(OfflineStore *store) {
    if (store != NULL && g_atomic_ref_count_dec(&store->ref_count)) {
        offline_store_destroy(store);
    }
}

/* Caller holds the lock. Rewrites index.tsv from the in-memory index. */
static void compact_index_locked(OfflineStore *store);

/* Appends one index line per evicted URL marking it gone (empty file field,
 * which every loader rejects: no regular payload has that name). Without it a
 * stale line whose payload is still alive - shared with another URL, or
 * re-created from identical content - would resurrect the evicted entry on the
 * next load, because the last line per URL wins. Batched: one write per
 * eviction pass. Caller holds the lock. */
static void append_tombstones_locked(OfflineStore *store, const GString *tombstones,
                                    gint count) {
    if (count <= 0) {
        return;
    }
    FILE *file = g_fopen(store->index_path, "a");
    if (file != NULL) {
        fwrite(tombstones->str, 1, tombstones->len, file);
        fclose(file);
    }
    store->appends_since_compact += count;
}

/* Caller holds the lock. Removes files the index does not reference: stale
 * .tmp-* files from interrupted writes and payloads orphaned by a crash.
 * tmp_max_age_seconds > 0 keeps fresh temp files (a put may still be writing
 * them); 0 removes every unreferenced file and is only used when no put is
 * in flight. */
static void sweep_dir_locked(OfflineStore *store, gint64 tmp_max_age_seconds) {
    if (store->puts_in_flight > 0) {
        return;
    }
    GDir *dir = g_dir_open(store->dir, 0, NULL);
    if (dir == NULL) {
        return;
    }
    GHashTable *referenced = g_hash_table_new(g_str_hash, g_str_equal);
    GHashTableIter iter;
    gpointer key, value;
    g_hash_table_iter_init(&iter, store->index);
    while (g_hash_table_iter_next(&iter, &key, &value)) {
        g_hash_table_add(referenced, ((OfflineEntry *)value)->file);
    }
    gchar *index_name = g_path_get_basename(store->index_path);
    gint64 now = g_get_real_time();
    const gchar *name;
    while ((name = g_dir_read_name(dir)) != NULL) {
        if (strcmp(name, index_name) == 0 || g_hash_table_contains(referenced, name)) {
            continue;
        }
        gchar *path = g_build_filename(store->dir, name, NULL);
        if (tmp_max_age_seconds > 0 && strstr(name, ".tmp-") != NULL) {
            GStatBuf st;
            gboolean fresh = g_stat(path, &st) == 0
                && now - (gint64)st.st_mtime * G_TIME_SPAN_SECOND
                       < tmp_max_age_seconds * G_TIME_SPAN_SECOND;
            if (fresh) {
                g_free(path);
                continue;
            }
        }
        g_unlink(path);
        g_free(path);
    }
    g_dir_close(dir);
    g_hash_table_destroy(referenced);
    g_free(index_name);
}

/* Parses the index on first use instead of at startup. Lines whose file is
 * gone or no longer has the indexed size (crash between rename and append)
 * are dropped - for compressed entries the size recorded is the plain one, so
 * only a plausible payload header is checked instead. Unreferenced leftovers
 * are swept. Caller holds the lock. */
static void ensure_loaded_locked(OfflineStore *store) {
    if (store->loaded) {
        return;
    }
    store->loaded = TRUE;
    gchar *contents = NULL;
    if (g_file_get_contents(store->index_path, &contents, NULL, NULL)) {
        gchar **lines = g_strsplit(contents, "\n", -1);
        for (gchar **line = lines; *line != NULL; line++) {
            /* Index files may arrive with CRLF line endings (written on
             * Windows or through a text-mode transfer): the \r belongs to
             * the line ending, not to the last field. */
            gsize line_length = strlen(*line);
            if (line_length > 0 && (*line)[line_length - 1] == '\r') {
                (*line)[line_length - 1] = '\0';
            }
            if ((*line)[0] == '\0') {
                continue;
            }
            gchar **parts = g_strsplit(*line, "\t", -1);
            guint count = g_strv_length(parts);
            if (count >= 5) {
                OfflineEntry *entry = g_new0(OfflineEntry, 1);
                entry->file = g_strdup(parts[1]);
                entry->mime = g_strdup(parts[2]);
                entry->time = g_ascii_strtoll(parts[3], NULL, 10);
                entry->size = g_ascii_strtoll(parts[4], NULL, 10);
                entry->keep_class = count >= 6 ? (gint)g_ascii_strtoll(parts[5], NULL, 10) : 0;
                /* Old index lines have no encoding column: plain bytes.
                 * 1 is legacy compressed, 2 is zstd with the dictionary. */
                entry->encoding = count >= 7
                    ? (gint)g_ascii_strtoll(parts[6], NULL, 10) : ENCODING_RAW;
                if (entry->file[0] == '\0') {
                    /* Tombstone written when the entry was evicted: no payload
                     * has an empty name. Drop the URL with its older line so a
                     * still-shared payload cannot resurrect the entry. */
                    OfflineEntry *old = g_hash_table_lookup(store->index, parts[0]);
                    if (old != NULL) {
                        store->total_size -= old->size;
                        g_hash_table_remove(store->index, parts[0]);
                    }
                    offline_entry_free(entry);
                } else if (entry->encoding < ENCODING_RAW || entry->encoding > ENCODING_ZSTD
                    || entry->size < 0 || entry->time < 0) {
                    /* Unknown encoding from a newer version, or a corrupt
                     * line: unreadable here, and it must not shadow an older
                     * readable line. A negative size would otherwise become a
                     * huge decompression bound. */
                    offline_entry_free(entry);
                } else {
                    OfflineEntry *old = g_hash_table_lookup(store->index, parts[0]);
                    if (old != NULL) {
                        store->total_size -= old->size;
                    }
                    g_hash_table_replace(store->index, g_strdup(parts[0]), entry);
                    store->total_size += entry->size;
                }
            }
            g_strfreev(parts);
        }
        g_strfreev(lines);
        g_free(contents);
    }

    /* Count file references only once the whole index is parsed: doing it
     * line by line could transiently drop a shared file to zero and delete
     * it although a later line still references it. */
    GHashTableIter iter;
    gpointer key, value;
    g_hash_table_iter_init(&iter, store->index);
    while (g_hash_table_iter_next(&iter, &key, &value)) {
        file_ref_locked(store, ((OfflineEntry *)value)->file);
    }

    /* Validate the final entry per URL (later lines win) against the file. */
    gboolean dropped = FALSE;
    g_hash_table_iter_init(&iter, store->index);
    while (g_hash_table_iter_next(&iter, &key, &value)) {
        OfflineEntry *entry = value;
        gchar *path = g_build_filename(store->dir, entry->file, NULL);
        GStatBuf st;
        gboolean exists = g_stat(path, &st) == 0 && S_ISREG(st.st_mode);
        gboolean valid = exists;
        if (exists && entry->encoding != ENCODING_RAW) {
            /* The index size is the plain one, so it cannot be compared to
             * the stored file: at least require a plausible header. gzip and
             * zlib have one, headerless raw deflate does not, so for encoding
             * 1 only a non-empty file can be checked here - read() validates
             * the stream itself. */
            guchar magic[4] = {0};
            FILE *file = g_fopen(path, "rb");
            gsize got = file != NULL ? fread(magic, 1, sizeof magic, file) : 0;
            if (file != NULL) {
                fclose(file);
            }
            if (entry->encoding == ENCODING_LEGACY) {
                valid = got > 0;
            } else {
                valid = got == sizeof magic
                        && memcmp(magic, ZSTD_MAGIC_BYTES, sizeof magic) == 0;
            }
        } else if (exists && (gint64)st.st_size != entry->size) {
            valid = FALSE;
        }
        if (!valid) {
            store->total_size -= entry->size;
            /* Shared with another entry? Only the last reference deletes. */
            file_unref_locked(store, entry->file);
            g_hash_table_iter_remove(&iter);
            dropped = TRUE;
        }
        g_free(path);
    }
    if (dropped) {
        compact_index_locked(store);
        store->appends_since_compact = 0;
    }
    sweep_dir_locked(store, STALE_TMP_SECONDS);
}

gint64 offline_store_limit(OfflineStore *store) {
    g_mutex_lock(&store->lock);
    gint64 limit = store->max_bytes;
    g_mutex_unlock(&store->lock);
    return limit;
}

gboolean offline_store_has(OfflineStore *store, const gchar *url) {
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    OfflineEntry *entry = g_hash_table_lookup(store->index, url);
    gboolean found = FALSE;
    if (entry != NULL) {
        gchar *path = g_build_filename(store->dir, entry->file, NULL);
        found = g_file_test(path, G_FILE_TEST_IS_REGULAR);
        g_free(path);
    }
    g_mutex_unlock(&store->lock);
    return found;
}

gint offline_store_count(OfflineStore *store) {
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    gint count = (gint)g_hash_table_size(store->index);
    g_mutex_unlock(&store->lock);
    return count;
}

gint64 offline_store_bytes(OfflineStore *store) {
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    gint64 bytes = store->total_size;
    g_mutex_unlock(&store->lock);
    return bytes;
}

gchar *offline_store_mime_of(OfflineStore *store, const gchar *url) {
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    OfflineEntry *entry = g_hash_table_lookup(store->index, url);
    gchar *mime = entry != NULL ? g_strdup(entry->mime) : NULL;
    g_mutex_unlock(&store->lock);
    return mime;
}

/* Reads a whole open file description. NULL on a read error. The size of a
 * regular file is known up front, so the buffer is allocated once instead of
 * growing by doubling and copying the data already read. */
static gchar *read_fd(gint fd, gsize *out_length) {
    gsize capacity = 64 * 1024;
    GStatBuf stat_buf;
    if (fstat(fd, &stat_buf) == 0 && S_ISREG(stat_buf.st_mode)) {
        /* The cast can wrap on 32-bit for a >4 GB file: only trust it when
         * the result is still positive. */
        gsize hint = (gsize)stat_buf.st_size;
        if (hint > 0) {
            capacity = hint;
        }
    }
    gsize size = 0;
    gchar *buffer = g_malloc(capacity);
    for (;;) {
        if (size == capacity) {
            capacity *= 2;
            buffer = g_realloc(buffer, capacity);
        }
        gssize n = read(fd, buffer + size, capacity - size);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            g_free(buffer);
            return NULL;
        }
        if (n == 0) {
            break;
        }
        size += (gsize)n;
    }
    *out_length = size;
    return buffer;
}

/* Plaintext payload for url, or NULL. */
GBytes *offline_store_read(OfflineStore *store, const gchar *url) {
    /* The file is opened under the lock but read and decompressed outside it:
     * a multi-MB page must not stall the UI or the other crawler worker. The
     * fd keeps the content alive even if an eviction or clear() unlinks the
     * name meanwhile - payload files are content-addressed and never modified
     * in place, so what was opened stays valid. */
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    OfflineEntry *entry = g_hash_table_lookup(store->index, url);
    gint fd = -1;
    gint encoding = ENCODING_RAW;
    gsize plain_size = 0;
    if (entry != NULL) {
        gchar *path = g_build_filename(store->dir, entry->file, NULL);
        fd = g_open(path, O_RDONLY, 0);
        g_free(path);
        encoding = entry->encoding;
        plain_size = (gsize)entry->size;
    }
    g_mutex_unlock(&store->lock);
    if (fd < 0) {
        return NULL;
    }
    gsize length = 0;
    gchar *contents = read_fd(fd, &length);
    close(fd);
    if (contents == NULL) {
        return NULL;
    }
    GBytes *bytes = NULL;
    if (encoding == ENCODING_LEGACY) {
        /* Compressed at rest only: callers always get plain bytes. */
        bytes = legacy_decompress(contents, length, plain_size);
        g_free(contents);
    } else if (encoding == ENCODING_ZSTD) {
        bytes = zstd_decompress(store, contents, length, plain_size);
        g_free(contents);
    } else {
        bytes = g_bytes_new_take(contents, length);
    }
    return bytes;
}

/* One index entry captured for the eviction sort: the comparator reads the
 * fields directly instead of hashing the URL twice per comparison. */
typedef struct {
    const gchar *url; /* owned by the index */
    OfflineEntry *entry;
} EvictCandidate;

/* Eviction order: an entry past its TTL goes first, whatever its keep class
 * (it is stale anyway); then lowest keepClass, oldest first within a class.
 * g_array_sort is not stable, so ties break on the URL and the order is total
 * and deterministic. One timestamp is passed in: reading the clock per
 * comparison is O(n log n) clock calls, and the comparator could flip an
 * entry's TTL verdict mid-sort. */
static gint candidate_compare(const EvictCandidate *candidate_a,
                              const EvictCandidate *candidate_b, gint64 now) {
    const OfflineEntry *entry_a = candidate_a->entry;
    const OfflineEntry *entry_b = candidate_b->entry;
    gboolean expired_a = now - entry_a->time > OFFLINE_STORE_TTL_MS;
    gboolean expired_b = now - entry_b->time > OFFLINE_STORE_TTL_MS;
    if (expired_a != expired_b) {
        return expired_a ? -1 : 1;
    }
    if (entry_a->keep_class != entry_b->keep_class) {
        return entry_a->keep_class < entry_b->keep_class ? -1 : 1;
    }
    if (entry_a->time != entry_b->time) {
        return entry_a->time < entry_b->time ? -1 : 1;
    }
    return g_strcmp0(candidate_a->url, candidate_b->url);
}

static gint compare_candidates(gconstpointer a, gconstpointer b, gpointer user_data) {
    return candidate_compare(a, b, *(const gint64 *)user_data);
}

/* Caller holds the lock. Drops one entry and records a tombstone for it. */
static void evict_candidate_locked(OfflineStore *store, const EvictCandidate *candidate,
                                  GString *tombstones, gint *tombstone_count) {
    OfflineEntry *entry = candidate->entry;
    /* The file may still be referenced by another URL with the same stored
     * bytes: only the last reference deletes it. */
    gchar *file = g_strdup(entry->file);
    store->total_size -= entry->size;
    g_string_append_printf(tombstones, "%s\t\t\t0\t0\t0\t0\n", candidate->url);
    (*tombstone_count)++;
    g_hash_table_remove(store->index, candidate->url);
    file_unref_locked(store, file);
    g_free(file);
}

/* Expired entries are evicted first (see compare_candidates), then lowest
 * keepClass, oldest first within a class. Caller holds the lock. Returns TRUE
 * when something was evicted. */
static gboolean evict_if_needed_locked(OfflineStore *store) {
    if (store->total_size <= store->max_bytes) {
        return FALSE;
    }
    gboolean evicted = FALSE;
    GString *tombstones = g_string_new(NULL);
    gint tombstone_count = 0;
    /* Fast path for the usual case (one put pushed the store just over the
     * limit): find the single best victim with a linear scan instead of
     * building and sorting a candidate array of the whole index. The order is
     * the same total order as the sort below, so the eviction sequence is
     * identical. */
    while (store->total_size > store->max_bytes && g_hash_table_size(store->index) > 0
           && tombstone_count < 4) {
        EvictCandidate best = {NULL, NULL};
        gint64 now = g_get_real_time() / 1000;
        GHashTableIter iter;
        gpointer key, value;
        g_hash_table_iter_init(&iter, store->index);
        while (g_hash_table_iter_next(&iter, &key, &value)) {
            EvictCandidate candidate = {key, value};
            if (best.url == NULL || candidate_compare(&candidate, &best, now) < 0) {
                best = candidate;
            }
        }
        if (best.url == NULL) {
            break;
        }
        evict_candidate_locked(store, &best, tombstones, &tombstone_count);
        evicted = TRUE;
    }
    /* Many evictions at once (limit shrink, oversized put): sort once. */
    while (store->total_size > store->max_bytes && g_hash_table_size(store->index) > 0) {
        GArray *candidates = g_array_sized_new(FALSE, FALSE, sizeof(EvictCandidate),
                                              g_hash_table_size(store->index));
        GHashTableIter iter;
        gpointer key, value;
        g_hash_table_iter_init(&iter, store->index);
        while (g_hash_table_iter_next(&iter, &key, &value)) {
            EvictCandidate candidate = {key, value};
            g_array_append_val(candidates, candidate);
        }
        gint64 now = g_get_real_time() / 1000;
        g_array_sort_with_data(candidates, compare_candidates, &now);
        for (guint i = 0; i < candidates->len && store->total_size > store->max_bytes; i++) {
            /* The entry pointer is still valid: the loop only removes the
             * candidate it is looking at, under the lock. */
            const EvictCandidate *candidate = &g_array_index(candidates, EvictCandidate, i);
            evict_candidate_locked(store, candidate, tombstones, &tombstone_count);
            evicted = TRUE;
        }
        g_array_free(candidates, TRUE);
    }
    /* The index is append-only between compactions: record the removals so a
     * reload cannot bring them back, and let the append threshold decide when
     * the file is rewritten instead of rewriting it on every eviction. */
    append_tombstones_locked(store, tombstones, tombstone_count);
    g_string_free(tombstones, TRUE);
    return evicted;
}

/* Caller holds the lock. */
static void append_index_locked(OfflineStore *store, const gchar *url,
                                const OfflineEntry *entry) {
    FILE *file = g_fopen(store->index_path, "a");
    if (file == NULL) {
        return;
    }
    g_fprintf(file, "%s\t%s\t%s\t%" G_GINT64_FORMAT "\t%" G_GINT64_FORMAT "\t%d\t%d\n",
              url, entry->file, entry->mime, entry->time, entry->size, entry->keep_class,
              entry->encoding);
    fclose(file);
}

/* Caller holds the lock. Writes the in-memory index to a temp file and
 * renames it over index.tsv: a crash or a full disk never truncates the live
 * index, and the whole table goes out in one write instead of one fprintf
 * per entry. */
static void compact_index_locked(OfflineStore *store) {
    GString *out = g_string_new(NULL);
    GHashTableIter iter;
    gpointer key, value;
    g_hash_table_iter_init(&iter, store->index);
    while (g_hash_table_iter_next(&iter, &key, &value)) {
        OfflineEntry *entry = value;
        g_string_append_printf(out,
            "%s\t%s\t%s\t%" G_GINT64_FORMAT "\t%" G_GINT64_FORMAT "\t%d\t%d\n",
            (const gchar *)key, entry->file, entry->mime, entry->time,
            entry->size, entry->keep_class, entry->encoding);
    }
    gchar *uuid = g_uuid_string_random();
    gchar *temp_path = g_strdup_printf("%s.tmp-%s", store->index_path, uuid);
    g_free(uuid);
    GError *error = NULL;
    if (g_file_set_contents(temp_path, out->str, (gssize)out->len, &error)) {
        if (g_rename(temp_path, store->index_path) != 0) {
            g_warning("offline store: could not replace %s: %s", store->index_path,
                      g_strerror(errno));
            g_unlink(temp_path);
        }
    } else {
        g_warning("offline store: could not write %s: %s", temp_path, error->message);
        g_error_free(error);
    }
    g_free(temp_path);
    g_string_free(out, TRUE);
}

/* Caller holds the lock. Indexes an already-stored payload file, taking
 * ownership of file_name and mime. Returns whether the entry survived its own
 * eviction pass. */
static gboolean index_payload_locked(OfflineStore *store, const gchar *url,
                                     gchar *file_name, gchar *mime, gint64 size,
                                     gint keep_class, gint encoding) {
    OfflineEntry *old = g_hash_table_lookup(store->index, url);
    if (old != NULL) {
        store->total_size -= old->size;
    }
    /* Reference the new file before releasing the old one: re-putting the
     * same content must not drop the shared file's count to zero. */
    file_ref_locked(store, file_name);
    if (old != NULL) {
        file_unref_locked(store, old->file);
    }
    OfflineEntry *entry = g_new0(OfflineEntry, 1);
    entry->file = file_name; /* ownership moves into the entry */
    entry->mime = mime;      /* and so does the mime */
    entry->time = g_get_real_time() / 1000;
    entry->size = size;
    entry->keep_class = keep_class;
    entry->encoding = encoding;
    g_hash_table_replace(store->index, g_strdup(url), entry);
    store->total_size += entry->size;

    /* Append while entry is still owned by the index: eviction below may
     * drop (and free) the entry that was just inserted. */
    append_index_locked(store, url, entry);
    store->appends_since_compact++;
    evict_if_needed_locked(store);
    if (store->appends_since_compact >= INDEX_COMPACT_APPENDS) {
        compact_index_locked(store);
        store->appends_since_compact = 0;
    }
    /* The entry can be evicted by its own eviction pass: report that. */
    return g_hash_table_contains(store->index, url);
}

/* Compress-if-smaller -> content-addressed write (outside lock) -> index under lock. */
gboolean offline_store_put(OfflineStore *store, const gchar *url, const gchar *mime,
                           GBytes *data, gint keep_class) {
    gsize length = g_bytes_get_size(data);

    /* The payload write (possibly several MB) happens outside the lock so
     * main-thread readers are not blocked behind a crawler write. The
     * in-flight counter tells clear() that a temp file may still appear. */
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    if ((gint64)length > store->max_bytes) {
        g_mutex_unlock(&store->lock);
        return FALSE;
    }
    store->puts_in_flight++;
    g_mutex_unlock(&store->lock);

    const gchar *raw = length > 0 ? g_bytes_get_data(data, NULL) : "";
    gchar *normalized_mime = g_strdup(mime != NULL && *mime != '\0'
                                         ? mime : "application/octet-stream");
    /* Text pages, CSS, JS, JSON and SVG shrink a lot; keep the compressed
     * form only when it is actually smaller. With the dictionary loaded use
     * zstd, otherwise gzip (also what old indexes used). */
    gchar *compressed = NULL;
    gsize compressed_length = 0;
    gint encoding = ENCODING_RAW;
    if (mime_is_textual(normalized_mime)) {
        if (zstd_compress(store, raw, length, &compressed, &compressed_length)) {
            if (compressed_length < length) {
                encoding = ENCODING_ZSTD;
            }
        } else if (gzip_compress(raw, length, &compressed, &compressed_length)
                   && compressed_length < length) {
            encoding = ENCODING_LEGACY;
        }
    }
    const gchar *stored = encoding != ENCODING_RAW ? compressed : raw;
    gsize stored_length = encoding != ENCODING_RAW ? compressed_length : length;
    /* Content-addressed: identical stored bytes are written once and shared
     * by every URL that returns them. */
    gchar *name = g_compute_checksum_for_data(G_CHECKSUM_SHA1,
                                             (const guchar *)stored, stored_length);
    gchar *path = g_build_filename(store->dir, name, NULL);
    gchar *uuid = g_uuid_string_random();
    gchar *temp_path = g_strdup_printf("%s.tmp-%s", path, uuid);
    g_free(uuid);
    /* Identical content is already stored: reference that file instead of
     * writing the same bytes again. The check is repeated under the lock
     * because an eviction may unlink the file meanwhile; the file is
     * content-addressed, so an existing one always holds exactly these
     * bytes. */
    if (g_file_test(path, G_FILE_TEST_IS_REGULAR)) {
        g_mutex_lock(&store->lock);
        ensure_loaded_locked(store);
        if (g_file_test(path, G_FILE_TEST_IS_REGULAR)) {
            gboolean kept = index_payload_locked(store, url, name, normalized_mime,
                                                 (gint64)length, keep_class, encoding);
            store->puts_in_flight--;
            g_mutex_unlock(&store->lock);
            g_free(temp_path);
            g_free(path);
            g_free(compressed);
            return kept;
        }
        g_mutex_unlock(&store->lock);
    }
    GError *error = NULL;
    if (!g_file_set_contents(temp_path, stored, (gssize)stored_length, &error)) {
        g_warning("offline store: could not write %s: %s", temp_path, error->message);
        g_error_free(error);
        g_mutex_lock(&store->lock);
        store->puts_in_flight--;
        g_mutex_unlock(&store->lock);
        g_free(temp_path);
        g_free(path);
        g_free(name);
        g_free(normalized_mime);
        g_free(compressed);
        return FALSE;
    }
    g_free(compressed);

    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    /* Rename under the lock: readers either see the old file with the old
     * index entry or the new file with the new one. */
    if (g_rename(temp_path, path) != 0) {
        g_warning("offline store: could not rename %s: %s", temp_path, g_strerror(errno));
        g_unlink(temp_path);
        store->puts_in_flight--;
        g_mutex_unlock(&store->lock);
        g_free(temp_path);
        g_free(path);
        g_free(name);
        g_free(normalized_mime);
        return FALSE;
    }
    g_free(temp_path);
    g_free(path);

    gboolean kept = index_payload_locked(store, url, name, normalized_mime,
                                         (gint64)length, keep_class, encoding);
    store->puts_in_flight--;
    g_mutex_unlock(&store->lock);
    return kept;
}

void offline_store_set_limit(OfflineStore *store, gint64 limit_bytes) {
    g_mutex_lock(&store->lock);
    store->max_bytes = limit_bytes > 0 ? limit_bytes : 1;
    ensure_loaded_locked(store);
    if (evict_if_needed_locked(store)) {
        compact_index_locked(store);
        store->appends_since_compact = 0;
    }
    g_mutex_unlock(&store->lock);
}

/* Bulk keep_class reassign (account switch: old data evicts first). */
void offline_store_demote_all(OfflineStore *store, gint keep_class) {
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    GHashTableIter iter;
    gpointer key, value;
    g_hash_table_iter_init(&iter, store->index);
    while (g_hash_table_iter_next(&iter, &key, &value)) {
        ((OfflineEntry *)value)->keep_class = keep_class;
    }
    /* Persist the new classes: the in-memory index is authoritative, the
     * appended lines on disk still carry the old ones. */
    compact_index_locked(store);
    store->appends_since_compact = 0;
    g_mutex_unlock(&store->lock);
}

void offline_store_visit_entries(OfflineStore *store, OfflineStoreVisitFunc visit,
                                 gpointer user_data) {
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    GHashTableIter iter;
    gpointer key, value;
    g_hash_table_iter_init(&iter, store->index);
    while (g_hash_table_iter_next(&iter, &key, &value)) {
        OfflineEntry *entry = value;
        visit((const gchar *)key, entry->mime, entry->size, user_data);
    }
    g_mutex_unlock(&store->lock);
}

/* Predicate-based purge; returns bytes freed. */
gint64 offline_store_remove_matching(OfflineStore *store,
                                     OfflineStoreFilterFunc filter,
                                     gpointer user_data) {
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    gint64 freed = 0;
    GHashTableIter iter;
    gpointer key, value;
    g_hash_table_iter_init(&iter, store->index);
    while (g_hash_table_iter_next(&iter, &key, &value)) {
        OfflineEntry *entry = value;
        if (!filter((const gchar *)key, entry->mime, user_data)) {
            continue;
        }
        gchar *file = g_strdup(entry->file);
        freed += entry->size;
        store->total_size -= entry->size;
        g_hash_table_iter_remove(&iter);
        /* Files are shared by identical content: the last reference deletes. */
        file_unref_locked(store, file);
        g_free(file);
    }
    if (freed > 0) {
        compact_index_locked(store);
        store->appends_since_compact = 0;
    }
    g_mutex_unlock(&store->lock);
    return freed;
}

/* Wipes index, payloads and temp files. */
void offline_store_clear(OfflineStore *store) {
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    /* Entries may share a file: unlink each payload once through the
     * reference table, then drop index and references together. */
    GHashTableIter iter;
    gpointer key, value;
    g_hash_table_iter_init(&iter, store->file_refs);
    while (g_hash_table_iter_next(&iter, &key, &value)) {
        gchar *path = g_build_filename(store->dir, (const gchar *)key, NULL);
        g_unlink(path);
        g_free(path);
    }
    g_hash_table_remove_all(store->file_refs);
    g_hash_table_remove_all(store->index);
    store->total_size = 0;
    store->appends_since_compact = 0;
    g_unlink(store->index_path);
    /* Also drop unindexed payloads and temp files. A put in flight is left
     * alone: its temp file is renamed into place (and indexed) after we
     * release the lock, so sweeping now would delete a live write. */
    sweep_dir_locked(store, 0);
    g_mutex_unlock(&store->lock);
}
