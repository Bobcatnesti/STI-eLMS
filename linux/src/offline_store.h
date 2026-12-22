/*
 * STI eLMS Cache - Linux
 *
 * Disk store for crawled pages/assets plus a small TSV index:
 *   url \t file \t mime \t time \t size \t keepClass [\t gz]
 * The trailing gz column (missing on old indexes = 0) marks payloads stored
 * gzipped; read() always returns the plain bytes. File names are the SHA1 of
 * the stored bytes, so identical content is stored once and shared.
 * Thread-safe: the crawler writes from worker threads while the UI reads.
 */
#ifndef STI_OFFLINE_STORE_H
#define STI_OFFLINE_STORE_H

#include <glib.h>

typedef struct OfflineStore OfflineStore;

OfflineStore *offline_store_new(const gchar *base_dir, gint64 limit_bytes);
OfflineStore *offline_store_ref(OfflineStore *store);
/* Drops one reference; the store is destroyed with the last one. */
void offline_store_free(OfflineStore *store);

gint64 offline_store_limit(OfflineStore *store);
void offline_store_set_limit(OfflineStore *store, gint64 limit_bytes);

gboolean offline_store_has(OfflineStore *store, const gchar *url);
gint offline_store_count(OfflineStore *store);
gint64 offline_store_bytes(OfflineStore *store);
gchar *offline_store_mime_of(OfflineStore *store, const gchar *url);
GBytes *offline_store_read(OfflineStore *store, const gchar *url);
gboolean offline_store_put(OfflineStore *store, const gchar *url, const gchar *mime,
                           GBytes *data, gint keep_class);
/* Lowers every entry's keep class (e.g. -1 after an account switch) so the
 * old user's pages are evicted before anything the new user caches. Only
 * metadata changes: nothing is deleted here. */
void offline_store_demote_all(OfflineStore *store, gint keep_class);
void offline_store_clear(OfflineStore *store);

#endif
