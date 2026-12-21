#include "offline_store.h"

#include <errno.h>
#include <glib/gstdio.h>
#include <stdio.h>

/* Updated URLs append a second index line; compact once there are enough
 * stale lines so the TSV cannot grow without bound. */
#define INDEX_COMPACT_APPENDS 256

typedef struct {
    gchar *file;
    gchar *mime;
    gint64 time;
    gint64 size;
    gint keep_class;
} OfflineEntry;

struct OfflineStore {
    GMutex lock;
    gint ref_count; /* atomic: crawler workers may outlive the UI */
    gchar *dir;
    gchar *index_path;
    GHashTable *index; /* url -> OfflineEntry* */
    gint64 total_size;
    gint64 max_bytes;
    gboolean loaded;
    gint appends_since_compact;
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
    g_mutex_clear(&store->lock);
    g_free(store->dir);
    g_free(store->index_path);
    g_free(store);
}

OfflineStore *offline_store_new(const gchar *base_dir, gint64 limit_bytes) {
    OfflineStore *store = g_new0(OfflineStore, 1);
    g_mutex_init(&store->lock);
    g_atomic_ref_count_init(&store->ref_count);
    store->dir = g_build_filename(base_dir, "offline-cache", NULL);
    g_mkdir_with_parents(store->dir, 0700);
    store->index_path = g_build_filename(store->dir, "index.tsv", NULL);
    store->index = g_hash_table_new_full(g_str_hash, g_str_equal, g_free,
                                        (GDestroyNotify)offline_entry_free);
    store->max_bytes = limit_bytes > 0 ? limit_bytes : 500 * 1024 * 1024;
    return store;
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

/* Parses the index on first use instead of at startup. Caller holds the lock. */
static void ensure_loaded_locked(OfflineStore *store) {
    if (store->loaded) {
        return;
    }
    store->loaded = TRUE;
    gchar *contents = NULL;
    if (!g_file_get_contents(store->index_path, &contents, NULL, NULL)) {
        return;
    }
    gchar **lines = g_strsplit(contents, "\n", -1);
    for (gchar **line = lines; *line != NULL; line++) {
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
            OfflineEntry *old = g_hash_table_lookup(store->index, parts[0]);
            if (old != NULL) {
                store->total_size -= old->size;
            }
            g_hash_table_replace(store->index, g_strdup(parts[0]), entry);
            store->total_size += entry->size;
        }
        g_strfreev(parts);
    }
    g_strfreev(lines);
    g_free(contents);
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

GBytes *offline_store_read(OfflineStore *store, const gchar *url) {
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    OfflineEntry *entry = g_hash_table_lookup(store->index, url);
    GBytes *bytes = NULL;
    if (entry != NULL) {
        gchar *path = g_build_filename(store->dir, entry->file, NULL);
        gchar *contents = NULL;
        gsize length = 0;
        if (g_file_get_contents(path, &contents, &length, NULL)) {
            bytes = g_bytes_new_take(contents, length);
        }
        g_free(path);
    }
    g_mutex_unlock(&store->lock);
    return bytes;
}

static gint compare_entry_ptrs(gconstpointer a, gconstpointer b, gpointer user_data) {
    OfflineStore *store = user_data;
    const gchar *url_a = *(const gchar *const *)a;
    const gchar *url_b = *(const gchar *const *)b;
    const OfflineEntry *entry_a = g_hash_table_lookup(store->index, url_a);
    const OfflineEntry *entry_b = g_hash_table_lookup(store->index, url_b);
    if (entry_a->keep_class != entry_b->keep_class) {
        return entry_a->keep_class < entry_b->keep_class ? -1 : 1;
    }
    if (entry_a->time != entry_b->time) {
        return entry_a->time < entry_b->time ? -1 : 1;
    }
    /* g_ptr_array_sort is not stable: break ties on the URL so equal
     * keep-class + timestamp evicts deterministically. */
    return g_strcmp0(url_a, url_b);
}

/* Importance-weighted eviction: lowest keepClass first, oldest first within
 * a class. Caller holds the lock. Returns TRUE when something was evicted. */
static gboolean evict_if_needed_locked(OfflineStore *store) {
    if (store->total_size <= store->max_bytes) {
        return FALSE;
    }
    gboolean evicted = FALSE;
    while (store->total_size > store->max_bytes && g_hash_table_size(store->index) > 0) {
        GPtrArray *candidates = g_ptr_array_new();
        GHashTableIter iter;
        gpointer key, value;
        g_hash_table_iter_init(&iter, store->index);
        while (g_hash_table_iter_next(&iter, &key, &value)) {
            g_ptr_array_add(candidates, key);
        }
        g_ptr_array_sort_with_data(candidates, compare_entry_ptrs, store);
        for (guint i = 0; i < candidates->len && store->total_size > store->max_bytes; i++) {
            const gchar *url = g_ptr_array_index(candidates, i);
            OfflineEntry *entry = g_hash_table_lookup(store->index, url);
            if (entry == NULL) {
                continue;
            }
            gchar *path = g_build_filename(store->dir, entry->file, NULL);
            g_unlink(path);
            g_free(path);
            store->total_size -= entry->size;
            g_hash_table_remove(store->index, url);
            evicted = TRUE;
        }
        g_ptr_array_free(candidates, TRUE);
    }
    return evicted;
}

/* Caller holds the lock. */
static void append_index_locked(OfflineStore *store, const gchar *url,
                                const OfflineEntry *entry) {
    FILE *file = g_fopen(store->index_path, "a");
    if (file == NULL) {
        return;
    }
    g_fprintf(file, "%s\t%s\t%s\t%" G_GINT64_FORMAT "\t%" G_GINT64_FORMAT "\t%d\n",
              url, entry->file, entry->mime, entry->time, entry->size, entry->keep_class);
    fclose(file);
}

/* Caller holds the lock. */
static void compact_index_locked(OfflineStore *store) {
    FILE *file = g_fopen(store->index_path, "w");
    if (file == NULL) {
        return;
    }
    GHashTableIter iter;
    gpointer key, value;
    g_hash_table_iter_init(&iter, store->index);
    while (g_hash_table_iter_next(&iter, &key, &value)) {
        OfflineEntry *entry = value;
        g_fprintf(file, "%s\t%s\t%s\t%" G_GINT64_FORMAT "\t%" G_GINT64_FORMAT "\t%d\n",
                  (const gchar *)key, entry->file, entry->mime, entry->time,
                  entry->size, entry->keep_class);
    }
    fclose(file);
}

gboolean offline_store_put(OfflineStore *store, const gchar *url, const gchar *mime,
                           GBytes *data, gint keep_class) {
    gsize length = g_bytes_get_size(data);

    /* The payload write (possibly several MB) happens outside the lock so
     * main-thread readers are not blocked behind a crawler write. */
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    if ((gint64)length > store->max_bytes) {
        g_mutex_unlock(&store->lock);
        return FALSE;
    }
    g_mutex_unlock(&store->lock);

    gchar *name = g_compute_checksum_for_string(G_CHECKSUM_SHA1, url, -1);
    gchar *path = g_build_filename(store->dir, name, NULL);
    gchar *uuid = g_uuid_string_random();
    gchar *temp_path = g_strdup_printf("%s.tmp-%s", path, uuid);
    g_free(uuid);
    const gchar *bytes = length > 0 ? g_bytes_get_data(data, NULL) : "";
    GError *error = NULL;
    if (!g_file_set_contents(temp_path, bytes, (gssize)length, &error)) {
        g_warning("offline store: could not write %s: %s", temp_path, error->message);
        g_error_free(error);
        g_free(temp_path);
        g_free(path);
        g_free(name);
        return FALSE;
    }

    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    /* Rename under the lock: readers either see the old file with the old
     * index entry or the new file with the new one. */
    if (g_rename(temp_path, path) != 0) {
        g_warning("offline store: could not rename %s: %s", temp_path, g_strerror(errno));
        g_unlink(temp_path);
        g_mutex_unlock(&store->lock);
        g_free(temp_path);
        g_free(path);
        g_free(name);
        return FALSE;
    }
    g_free(temp_path);
    g_free(path);

    OfflineEntry *old = g_hash_table_lookup(store->index, url);
    if (old != NULL) {
        store->total_size -= old->size;
    }
    OfflineEntry *entry = g_new0(OfflineEntry, 1);
    entry->file = name; /* ownership moves into the entry */
    entry->mime = g_strdup(mime != NULL && *mime != '\0' ? mime : "application/octet-stream");
    entry->time = g_get_real_time() / 1000;
    entry->size = (gint64)length;
    entry->keep_class = keep_class;
    g_hash_table_replace(store->index, g_strdup(url), entry);
    store->total_size += entry->size;

    /* Append while entry is still owned by the index: eviction below may
     * drop (and free) the entry that was just inserted. */
    append_index_locked(store, url, entry);
    store->appends_since_compact++;
    gboolean evicted = evict_if_needed_locked(store);
    if (evicted || store->appends_since_compact >= INDEX_COMPACT_APPENDS) {
        compact_index_locked(store);
        store->appends_since_compact = 0;
    }
    /* The entry can be evicted by its own eviction pass: report that. */
    gboolean kept = g_hash_table_contains(store->index, url);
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

void offline_store_clear(OfflineStore *store) {
    g_mutex_lock(&store->lock);
    ensure_loaded_locked(store);
    GHashTableIter iter;
    gpointer key, value;
    g_hash_table_iter_init(&iter, store->index);
    while (g_hash_table_iter_next(&iter, &key, &value)) {
        OfflineEntry *entry = value;
        gchar *path = g_build_filename(store->dir, entry->file, NULL);
        g_unlink(path);
        g_free(path);
    }
    g_hash_table_remove_all(store->index);
    store->total_size = 0;
    store->appends_since_compact = 0;
    /* Only indexed payloads are removed: a concurrent put's temp file is
     * renamed into place (and indexed) after we release the lock. */
    g_unlink(store->index_path);
    g_mutex_unlock(&store->lock);
}
