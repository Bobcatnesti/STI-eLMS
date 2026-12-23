/*
 * STI eLMS Cache - Linux
 *
 * Breadth-first crawler that fills the OfflineStore using the logged-in
 * WebKit session cookies. Priority queue ordered by content category,
 * canonical-URL dedupe via a 64-bit FNV seen set, gentle rate limit.
 */
#ifndef STI_SITE_CRAWLER_H
#define STI_SITE_CRAWLER_H

#include <glib.h>

#include "offline_store.h"

typedef struct {
    void (*on_progress)(gint cached, gint queued, gboolean paused,
                        const gchar *note, gpointer user_data);
    void (*on_finished)(const gchar *reason, gint cached, gpointer user_data);
    gpointer user_data;
} SiteCrawlerListener;

/* Returns a newly allocated Cookie header value (or NULL). */
typedef gchar *(*SiteCookieProvider)(const gchar *url, gpointer user_data);

typedef struct SiteCrawler SiteCrawler;

/* Default for a crawler setting key: "What to cache" types are all on except
 * Finished course and Video; Auto-crawl is off until the user enables it. */
gboolean site_crawler_default_for(const gchar *key);

SiteCrawler *site_crawler_new(OfflineStore *store,
                             const gchar *start_url,
                             const gchar *user_agent,
                             SiteCookieProvider cookie_provider,
                             gpointer cookie_data,
                             gboolean require_wifi,
                             const SiteCrawlerListener *listener);
SiteCrawler *site_crawler_ref(SiteCrawler *crawler);
void site_crawler_unref(SiteCrawler *crawler);

void site_crawler_start(SiteCrawler *crawler);
gboolean site_crawler_is_running(SiteCrawler *crawler);
void site_crawler_stop(SiteCrawler *crawler);
void site_crawler_prune_queue(SiteCrawler *crawler);

/* TRUE when the URL's host is part of the eLMS family (elms.sti.edu /
 * *.sti.edu) and may therefore be fetched and crawled. */
gboolean site_crawler_url_allowed(const gchar *url);

gboolean site_has_internet(void);
gboolean site_has_wifi_or_wired(void);

#endif
