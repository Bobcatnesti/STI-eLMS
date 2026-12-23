/*
 * STI eLMS Cache - Linux
 *
 * Disk store for crawled pages/assets plus a small TSV index:
 *   url \t file \t mime \t time \t size \t keepClass [\t encoding]
 * size is the plain (uncompressed) payload length. The trailing encoding
 * column (missing on old indexes = 0) is 0 for raw bytes, 1 for legacy
 * compressed payloads (gzip, zlib or raw deflate, all still readable) and 2
 * for zstd compressed with the trained eLMS dictionary; read() always
 * returns the plain bytes. The dictionary is looked up once per store from
 * $STI_ELMS_DICT or the installed path (/usr/share/sti-elms/elms-dict.zstd);
 * an explicitly empty $STI_ELMS_DICT disables it. Without it textual payloads
 * fall back to gzip. File names are the SHA1 of the stored bytes, so identical
 * content is stored once and shared.
 * Thread-safe: the crawler writes from worker threads while the UI reads.
 */
#ifndef STI_OFFLINE_STORE_H
#define STI_OFFLINE_STORE_H

#include <glib.h>

typedef struct OfflineStore OfflineStore;

/* Entries older than this are evicted first when space is needed. Nothing is
 * ever deleted on a timer: the TTL only reorders eviction. */
#define OFFLINE_STORE_TTL_MS (G_GINT64_CONSTANT(30) * 24 * 60 * 60 * 1000)

OfflineStore *offline_store_new(const gchar *base_dir, gint64 limit_bytes);
OfflineStore *offline_store_ref(OfflineStore *store);
/* Drops one reference; the store is destroyed with the last one. */
void offline_store_free(OfflineStore *store);

gint64 offline_store_limit(OfflineStore *store);
void offline_store_set_limit(OfflineStore *store, gint64 limit_bytes);

gboolean offline_store_has(OfflineStore *store, const gchar *url);
/* TRUE when zstd with the eLMS dictionary is active (dictionary found and
 * loaded); FALSE means textual payloads fall back to gzip. Fixed at creation. */
gboolean offline_store_has_dictionary(OfflineStore *store);
gint offline_store_count(OfflineStore *store);
gint64 offline_store_bytes(OfflineStore *store);
gchar *offline_store_mime_of(OfflineStore *store, const gchar *url);
GBytes *offline_store_read(OfflineStore *store, const gchar *url);
/* TRUE when the entry is in the store afterwards. FALSE means the payload was
 * rejected (too big, write error) or was evicted again immediately by its own
 * eviction pass: the two cases are not distinguished. */
gboolean offline_store_put(OfflineStore *store, const gchar *url, const gchar *mime,
                           GBytes *data, gint keep_class);

/* Read-only walk over every stored entry. The callback runs with the store
 * locked, so it must be quick and must not call back into the store. */
typedef void (*OfflineStoreVisitFunc)(const gchar *url, const gchar *mime,
                                     gint64 size, gpointer user_data);
void offline_store_visit_entries(OfflineStore *store, OfflineStoreVisitFunc visit,
                                 gpointer user_data);

/* Removes every entry the filter accepts. A payload file is deleted only
 * when no remaining entry references it (identical content is shared), the
 * index is compacted and the number of bytes freed is returned. The filter
 * runs with the store locked: it must not call back into the store. */
typedef gboolean (*OfflineStoreFilterFunc)(const gchar *url, const gchar *mime,
                                           gpointer user_data);
gint64 offline_store_remove_matching(OfflineStore *store,
                                     OfflineStoreFilterFunc filter,
                                     gpointer user_data);

/* Lowers every entry's keep class (e.g. -1 after an account switch) so the
 * old user's pages are evicted before anything the new user caches. Only
 * metadata changes: nothing is deleted here. */
void offline_store_demote_all(OfflineStore *store, gint keep_class);
void offline_store_clear(OfflineStore *store);

#endif
