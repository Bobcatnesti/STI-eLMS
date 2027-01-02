#include "site_crawler.h"

#include <gio/gio.h>
#include <libsoup/soup.h>
#include <stdlib.h>
#include <string.h>

#include "debug_log.h"
#include "settings.h"

#define CRAWL_DELAY_MS 750
#define CRAWL_BACKOFF_MS 30000
#define CRAWL_MAX_RETRIES 3
#define CRAWL_PAUSE_POLL_MS 5000
#define CRAWL_MAX_PAGES 20000
#define CRAWL_MAX_SEEN 100000
#define CRAWL_LARGE_FILE_BYTES (10 * G_GINT64_CONSTANT(1024) * 1024)
/* Read caps: markup is parsed and kept in memory as text, so it gets the
 * small cap; media may use the larger one only when large files are on. */
#define CRAWL_MAX_MARKUP_BYTES (32 * G_GINT64_CONSTANT(1024) * 1024)
#define CRAWL_MAX_MEDIA_BYTES (64 * G_GINT64_CONSTANT(1024) * 1024)
#define CRAWL_POLL_MS 500

enum {
    CAT_ENROLLED = 0,
    CAT_MESSAGES,
    CAT_NOTIFICATIONS,
    CAT_TODO,
    CAT_CALENDAR,
    CAT_FILES,
    CAT_FINISHED,
    CAT_OTHER
};

typedef struct {
    gboolean enrolled, finished, messages, notifications, todo, calendar, files,
        other_pages;
    gboolean images, styles, scripts, docs, pdf, video, audio, large_files;
} CrawlConfig;

typedef struct {
    gchar *url;
    gint priority;
    guint64 seq;
    guint attempts; /* rate-limit retries so far */
} CrawlTask;

typedef struct {
    CrawlTask *items;
    gsize size;
    gsize capacity;
} TaskHeap;

struct SiteCrawler {
    OfflineStore *store;
    gchar *start_url;
    gchar *user_agent;
    SiteCookieProvider cookie_provider;
    gpointer cookie_data;
    gboolean require_wifi;
    SiteCrawlerListener listener;

    gint ref_count;

    GMutex lock;
    GCond cond;
    TaskHeap queue;
    GHashTable *seen;          /* guint64* keys, set semantics */
    GHashTable *completed_ids; /* gchar* ids, set semantics */
    guint64 sequence;
    gint cached;
    gint in_flight;
    gint processed;
    gboolean running;
    /* Tasks with seq <= prune_seq were queued before the last "What to
     * cache" change and are re-checked when a worker pops them. New tasks
     * have a higher seq, so the check stops once the old queue is drained
     * instead of running for every pop until the crawl ends. */
    guint64 prune_seq;
    gchar *stop_reason;
    gint workers_left;
    gint worker_count;

    gint64 last_report_us;
    gint last_report_cached;
    gboolean last_report_paused;

    GRegex *link_pattern;
    GRegex *css_url_pattern;
    GRegex *completed_course_id;
    GRegex *url_id;
};

/* ------------------------------------------------------------- task heap */

static gboolean task_before(const CrawlTask *a, const CrawlTask *b) {
    if (a->priority != b->priority) {
        return a->priority < b->priority;
    }
    return a->seq < b->seq;
}

/* Binary heap push (sift-up). */
static void task_heap_push(TaskHeap *heap, CrawlTask task) {
    if (heap->size == heap->capacity) {
        heap->capacity = heap->capacity > 0 ? heap->capacity * 2 : 64;
        heap->items = g_realloc(heap->items, heap->capacity * sizeof(CrawlTask));
    }
    gsize index = heap->size++;
    heap->items[index] = task;
    while (index > 0) {
        gsize parent = (index - 1) / 2;
        if (!task_before(&heap->items[index], &heap->items[parent])) {
            break;
        }
        CrawlTask swap = heap->items[parent];
        heap->items[parent] = heap->items[index];
        heap->items[index] = swap;
        index = parent;
    }
}

/* Binary heap pop (sift-down); FALSE if empty. */
static gboolean task_heap_pop(TaskHeap *heap, CrawlTask *out) {
    if (heap->size == 0) {
        return FALSE;
    }
    *out = heap->items[0];
    heap->size--;
    if (heap->size > 0) {
        heap->items[0] = heap->items[heap->size];
        gsize index = 0;
        for (;;) {
            gsize left = index * 2 + 1;
            gsize right = left + 1;
            gsize smallest = index;
            if (left < heap->size && task_before(&heap->items[left], &heap->items[smallest])) {
                smallest = left;
            }
            if (right < heap->size && task_before(&heap->items[right], &heap->items[smallest])) {
                smallest = right;
            }
            if (smallest == index) {
                break;
            }
            CrawlTask swap = heap->items[index];
            heap->items[index] = heap->items[smallest];
            heap->items[smallest] = swap;
            index = smallest;
        }
    }
    return TRUE;
}

/* ------------------------------------------------------------ URL policy */

/* Only the eLMS family is ever fetched or given the session cookies:
 * elms.sti.edu and anything below sti.edu. */
static gboolean host_allowed(const gchar *host) {
    if (host == NULL) {
        return FALSE;
    }
    gchar *down = g_ascii_strdown(host, -1);
    gboolean allowed = g_strcmp0(down, "sti.edu") == 0
                       || g_str_has_suffix(down, ".sti.edu");
    g_free(down);
    return allowed;
}

gboolean site_crawler_url_allowed(const gchar *url) {
    if (url == NULL) {
        return FALSE;
    }
    GUri *uri = g_uri_parse(url, G_URI_FLAGS_PARSE_RELAXED, NULL);
    if (uri == NULL) {
        return FALSE;
    }
    gboolean allowed = host_allowed(g_uri_get_host(uri));
    g_uri_unref(uri);
    return allowed;
}

/* ------------------------------------------------------------ small utils */

static guint64 hash64(const gchar *value) {
    guint64 hash = G_GUINT64_CONSTANT(0xcbf29ce484222325);
    for (const guchar *p = (const guchar *)value; *p != '\0'; p++) {
        hash ^= *p;
        hash *= G_GUINT64_CONSTANT(0x100000001b3);
    }
    return hash;
}

static gchar *strip_fragment(const gchar *url) {
    const gchar *hash = strchr(url, '#');
    return hash != NULL ? g_strndup(url, (gsize)(hash - url)) : g_strdup(url);
}

static gchar *path_of_url(const gchar *url) {
    GUri *uri = g_uri_parse(url, G_URI_FLAGS_PARSE_RELAXED, NULL);
    if (uri == NULL) {
        return g_ascii_strdown(url, -1);
    }
    const gchar *path = g_uri_get_path(uri);
    gchar *result = g_ascii_strdown(path != NULL ? path : "", -1);
    g_uri_unref(uri);
    return result;
}

/* Dedup key: drops cosmetic / per-section query variants. uri is the
 * caller's already-parsed copy of url, so the hot link path parses once. */
static gchar *canonicalize_uri(const gchar *url, GUri *uri) {
    if (g_uri_get_query(uri) == NULL) {
        return g_strdup(url);
    }
    gchar **parts = g_strsplit(g_uri_get_query(uri), "&", -1);
    GString *kept = g_string_new(NULL);
    for (gchar **part = parts; *part != NULL; part++) {
        if ((*part)[0] == '\0') {
            continue;
        }
        const gchar *equals = strchr(*part, '=');
        gchar *name = equals != NULL ? g_strndup(*part, (gsize)(equals - *part))
                                     : g_strdup(*part);
        gchar *name_lower = g_ascii_strdown(name, -1);
        gboolean skip = g_strcmp0(name_lower, "section_id") == 0
                        || g_strcmp0(name_lower, "excalibur-click") == 0;
        g_free(name_lower);
        g_free(name);
        if (skip) {
            continue;
        }
        if (kept->len > 0) {
            g_string_append_c(kept, '&');
        }
        g_string_append(kept, *part);
    }
    g_strfreev(parts);
    GUri *canonical = g_uri_build(G_URI_FLAGS_NONE,
                                 g_uri_get_scheme(uri), g_uri_get_userinfo(uri),
                                 g_uri_get_host(uri), g_uri_get_port(uri),
                                 g_uri_get_path(uri), kept->len > 0 ? kept->str : NULL,
                                 NULL);
    gchar *result = g_uri_to_string(canonical);
    g_uri_unref(canonical);
    g_string_free(kept, TRUE);
    return result;
}

/* Case-insensitive literal replace (GLib has no g_strreplace). */
static gchar *replace_ci(const gchar *text, const gchar *needle, const gchar *replacement) {
    GString *out = g_string_new(NULL);
    gsize needle_length = strlen(needle);
    for (const gchar *p = text; *p != '\0';) {
        if (g_ascii_strncasecmp(p, needle, needle_length) == 0) {
            g_string_append(out, replacement);
            p += needle_length;
        } else {
            g_string_append_c(out, *p);
            p++;
        }
    }
    return g_string_free(out, FALSE);
}

/* Decodes the basic HTML entities found in href/src attribute values, like the
 * other platforms' crawlers. &amp; is decoded last so &amp;quot; decodes once,
 * not twice. */
static gchar *unescape_html(const gchar *value) {
    if (strchr(value, '&') == NULL) {
        return g_strdup(value);
    }
    static const gchar *const entities[][2] = {
        {"&#38;", "&"}, {"&#x26;", "&"}, {"&#34;", "\""}, {"&#x22;", "\""},
        {"&#39;", "'"}, {"&#x27;", "'"}, {"&quot;", "\""}, {"&apos;", "'"},
        {"&lt;", "<"}, {"&gt;", ">"}, {"&nbsp;", " "}, {"&amp;", "&"},
    };
    gchar *text = g_strdup(value);
    for (guint i = 0; i < G_N_ELEMENTS(entities); i++) {
        gchar *replaced = replace_ci(text, entities[i][0], entities[i][1]);
        g_free(text);
        text = replaced;
    }
    return text;
}

static gchar *resolve_url(const gchar *base, const gchar *reference) {
    gchar *trimmed = unescape_html(reference);
    g_strstrip(trimmed);
    GError *error = NULL;
    gchar *resolved = g_uri_resolve_relative(base, trimmed, G_URI_FLAGS_PARSE_RELAXED,
                                             &error);
    if (error != NULL) {
        g_error_free(error);
        resolved = NULL;
    }
    g_free(trimmed);
    return resolved;
}

static gchar *guess_mime(const gchar *url) {
    const gchar *query = strchr(url, '?');
    gchar *path = query != NULL ? g_strndup(url, (gsize)(query - url)) : g_strdup(url);
    const gchar *slash = strrchr(path, '/');
    const gchar *dot = strrchr(path, '.');
    const gchar *mime = "application/octet-stream";
    if (dot != NULL && (slash == NULL || dot > slash)) {
        gchar *ext = g_ascii_strdown(dot + 1, -1);
        if (strcmp(ext, "css") == 0) {
            mime = "text/css";
        } else if (strcmp(ext, "js") == 0) {
            mime = "application/javascript";
        } else if (strcmp(ext, "json") == 0) {
            mime = "application/json";
        } else if (strcmp(ext, "html") == 0 || strcmp(ext, "htm") == 0) {
            mime = "text/html";
        } else if (strcmp(ext, "xml") == 0) {
            mime = "application/xml";
        } else if (strcmp(ext, "png") == 0) {
            mime = "image/png";
        } else if (strcmp(ext, "jpg") == 0 || strcmp(ext, "jpeg") == 0) {
            mime = "image/jpeg";
        } else if (strcmp(ext, "gif") == 0) {
            mime = "image/gif";
        } else if (strcmp(ext, "svg") == 0) {
            mime = "image/svg+xml";
        } else if (strcmp(ext, "webp") == 0) {
            mime = "image/webp";
        } else if (strcmp(ext, "pdf") == 0) {
            mime = "application/pdf";
        } else if (strcmp(ext, "mp4") == 0) {
            mime = "video/mp4";
        } else if (strcmp(ext, "mp3") == 0) {
            mime = "audio/mpeg";
        }
        g_free(ext);
    }
    g_free(path);
    return g_strdup(mime);
}

static gboolean is_markup(const gchar *mime) {
    return mime != NULL && (strstr(mime, "html") != NULL || strstr(mime, "xml") != NULL);
}

/* Valid UTF-8 view of a payload for the regexes: when the bytes already are
 * valid UTF-8 the pointer aliases the GBytes data (which must stay alive) and
 * nothing is copied; only invalid input is repaired into a new string, stored
 * in *repaired for the caller to free. */
static const gchar *bytes_utf8_view(GBytes *bytes, gsize *length, gchar **repaired) {
    *repaired = NULL;
    const gchar *data = g_bytes_get_data(bytes, length);
    if (*length == 0 || data == NULL) {
        *length = 0;
        return "";
    }
    if (g_utf8_validate(data, (gssize)*length, NULL)) {
        return data;
    }
    *repaired = g_utf8_make_valid(data, (gssize)*length);
    /* The replacement characters change the byte count: the regexes must be
     * given the repaired string's own length, not the original one. */
    *length = strlen(*repaired);
    return *repaired;
}

/* ---------------------------------------------------------------- config */

gboolean site_crawler_default_for(const gchar *key) {
    if (g_strcmp0(key, "auto_crawl") == 0) {
        return FALSE; /* opt-in: a fresh install must not start caching by itself */
    }
    return !(g_strcmp0(key, "cache_finished") == 0 || g_strcmp0(key, "cache_video") == 0);
}

/* One key with the same default the menu uses (site_crawler_default_for), so
 * the crawler and the "What to cache" checks cannot drift apart. */
static gboolean crawl_setting(const gchar *key) {
    return settings_get_bool(key, site_crawler_default_for(key));
}

static void crawl_config_from_settings(CrawlConfig *config) {
    config->enrolled = crawl_setting("cache_enrolled");
    config->finished = crawl_setting("cache_finished");
    config->messages = crawl_setting("cache_messages");
    config->notifications = crawl_setting("cache_notifications");
    config->todo = crawl_setting("cache_todo");
    config->calendar = crawl_setting("cache_calendar");
    config->files = crawl_setting("cache_files");
    config->other_pages = crawl_setting("cache_other_pages");
    config->images = crawl_setting("cache_images");
    config->styles = crawl_setting("cache_styles");
    config->scripts = crawl_setting("cache_scripts");
    config->docs = crawl_setting("cache_docs");
    config->pdf = crawl_setting("cache_pdf");
    config->video = crawl_setting("cache_video");
    config->audio = crawl_setting("cache_audio");
    config->large_files = crawl_setting("cache_large_files");
}

/* --------------------------------------------------------------- network */

gboolean site_has_internet(void) {
    GNetworkMonitor *monitor = g_network_monitor_get_default();
    if (g_network_monitor_get_connectivity(monitor) == G_NETWORK_CONNECTIVITY_FULL) {
        return TRUE;
    }
    return g_network_monitor_get_network_available(monitor);
}

/* Wi-Fi (or wired) - the desktop equivalent of "not mobile data". */
gboolean site_has_wifi_or_wired(void) {
    GDir *dir = g_dir_open("/sys/class/net", 0, NULL);
    if (dir == NULL) {
        return TRUE; /* not Linux sysfs: don't block caching */
    }
    gboolean found = FALSE;
    const gchar *name;
    while (!found && (name = g_dir_read_name(dir)) != NULL) {
        if (strcmp(name, "lo") == 0) {
            continue;
        }
        gchar *operstate_path = g_build_filename("/sys/class/net", name, "operstate", NULL);
        gchar *operstate = NULL;
        gboolean up = FALSE;
        if (g_file_get_contents(operstate_path, &operstate, NULL, NULL)) {
            up = g_str_has_prefix(operstate, "up");
            g_free(operstate);
        }
        g_free(operstate_path);
        if (!up) {
            continue;
        }
        gchar *wireless_path = g_build_filename("/sys/class/net", name, "wireless", NULL);
        gchar *phy_path = g_build_filename("/sys/class/net", name, "phy80211", NULL);
        found = g_file_test(wireless_path, G_FILE_TEST_EXISTS)
                || g_file_test(phy_path, G_FILE_TEST_EXISTS);
        g_free(wireless_path);
        g_free(phy_path);
        if (found) {
            break;
        }
        gchar *type_path = g_build_filename("/sys/class/net", name, "type", NULL);
        gchar *type = NULL;
        if (g_file_get_contents(type_path, &type, NULL, NULL)) {
            found = atoi(type) == 1; /* ARPHRD_ETHER: wired ethernet */
            g_free(type);
        }
        g_free(type_path);
    }
    g_dir_close(dir);
    return found;
}

/* ------------------------------------------------------------ crawler API */

static void crawler_free(SiteCrawler *crawler) {
    if (crawler == NULL) {
        return;
    }
    for (gsize i = 0; i < crawler->queue.size; i++) {
        g_free(crawler->queue.items[i].url);
    }
    g_free(crawler->queue.items);
    g_hash_table_destroy(crawler->seen);
    g_hash_table_destroy(crawler->completed_ids);
    g_regex_unref(crawler->link_pattern);
    g_regex_unref(crawler->css_url_pattern);
    g_regex_unref(crawler->completed_course_id);
    g_regex_unref(crawler->url_id);
    g_free(crawler->start_url);
    g_free(crawler->user_agent);
    g_free(crawler->stop_reason);
    offline_store_free(crawler->store);
    g_cond_clear(&crawler->cond);
    g_mutex_clear(&crawler->lock);
    g_free(crawler);
}

SiteCrawler *site_crawler_new(OfflineStore *store,
                             const gchar *start_url,
                             const gchar *user_agent,
                             SiteCookieProvider cookie_provider,
                             gpointer cookie_data,
                             gboolean require_wifi,
                             const SiteCrawlerListener *listener) {
    SiteCrawler *crawler = g_new0(SiteCrawler, 1);
    /* Workers can outlive the UI: keep the store alive with us. */
    crawler->store = offline_store_ref(store);
    crawler->start_url = g_strdup(start_url);
    crawler->user_agent = g_strdup(user_agent != NULL ? user_agent : "");
    crawler->cookie_provider = cookie_provider;
    crawler->cookie_data = cookie_data;
    crawler->require_wifi = require_wifi;
    if (listener != NULL) {
        crawler->listener = *listener;
    }
    g_atomic_ref_count_init(&crawler->ref_count);
    g_mutex_init(&crawler->lock);
    g_cond_init(&crawler->cond);
    crawler->seen = g_hash_table_new_full(g_int64_hash, g_int64_equal, g_free, NULL);
    crawler->completed_ids = g_hash_table_new_full(g_str_hash, g_str_equal, g_free, NULL);
    crawler->worker_count = g_get_num_processors() <= 2 ? 1 : 2;
    crawler->link_pattern = g_regex_new(
        "(?:href|src|action|data-src)\\s*=\\s*[\"']([^\"'#][^\"']*)[\"']",
        G_REGEX_CASELESS | G_REGEX_OPTIMIZE, 0, NULL);
    crawler->css_url_pattern = g_regex_new(
        "url\\(\\s*[\"']?([^\"')]+)[\"']?\\s*\\)", G_REGEX_CASELESS | G_REGEX_OPTIMIZE, 0,
        NULL);
    crawler->completed_course_id = g_regex_new(
        "href=\"[^\"]*(?:course|classes|lesson)[^\"]*?(\\d{5,})\"",
        G_REGEX_CASELESS | G_REGEX_OPTIMIZE, 0, NULL);
    crawler->url_id = g_regex_new("(\\d{5,})", G_REGEX_OPTIMIZE, 0, NULL);
    return crawler;
}

SiteCrawler *site_crawler_ref(SiteCrawler *crawler) {
    if (crawler != NULL) {
        g_atomic_ref_count_inc(&crawler->ref_count);
    }
    return crawler;
}

void site_crawler_unref(SiteCrawler *crawler) {
    if (crawler != NULL && g_atomic_ref_count_dec(&crawler->ref_count)) {
        crawler_free(crawler);
    }
}

static gboolean crawler_running(SiteCrawler *crawler) {
    g_mutex_lock(&crawler->lock);
    gboolean running = crawler->running;
    g_mutex_unlock(&crawler->lock);
    return running;
}

gboolean site_crawler_is_running(SiteCrawler *crawler) {
    return crawler != NULL && crawler_running(crawler);
}

void site_crawler_stop(SiteCrawler *crawler) {
    if (crawler == NULL) {
        return;
    }
    g_mutex_lock(&crawler->lock);
    if (crawler->running) {
        debug_log_d("crawl stop requested");
    }
    crawler->running = FALSE;
    g_cond_broadcast(&crawler->cond);
    g_mutex_unlock(&crawler->lock);
}

/* Sleep that wakes early when the crawl is stopped. Never called with the
 * crawler lock held. */
static void crawler_sleep(SiteCrawler *crawler, guint milliseconds) {
    g_mutex_lock(&crawler->lock);
    if (crawler->running) {
        gint64 deadline = g_get_monotonic_time()
                          + (gint64)milliseconds * G_TIME_SPAN_MILLISECOND;
        while (crawler->running) {
            if (!g_cond_wait_until(&crawler->cond, &crawler->lock, deadline)) {
                break;
            }
        }
    }
    g_mutex_unlock(&crawler->lock);
}

/* ------------------------------------------------------- category/priority */

/* Caller holds the lock. */
static gboolean is_finished_course_locked(SiteCrawler *crawler, const gchar *url) {
    if (g_hash_table_size(crawler->completed_ids) == 0) {
        return FALSE;
    }
    gboolean finished = FALSE;
    GMatchInfo *info = NULL;
    g_regex_match(crawler->url_id, url, 0, &info);
    while (!finished && g_match_info_matches(info)) {
        gchar *id = g_match_info_fetch(info, 1);
        finished = id != NULL && g_hash_table_contains(crawler->completed_ids, id);
        g_free(id);
        g_match_info_next(info, NULL);
    }
    g_match_info_free(info);
    return finished;
}

/* Caller holds the lock. */
static gint category_of_locked(SiteCrawler *crawler, const gchar *url) {
    gchar *path = path_of_url(url);
    gint category;
    if (strstr(path, "/inbox") != NULL || strstr(path, "/message") != NULL) {
        category = CAT_MESSAGES;
    } else if (strstr(path, "/notification") != NULL) {
        category = CAT_NOTIFICATIONS;
    } else if (strstr(path, "to_do") != NULL || strstr(path, "todo") != NULL) {
        category = CAT_TODO;
    } else if (strstr(path, "calendar") != NULL) {
        category = CAT_CALENDAR;
    } else if (strstr(path, "/files/") != NULL || strstr(path, "/uploads/") != NULL
               || strstr(path, "/download") != NULL || strstr(path, "/documents/") != NULL) {
        category = CAT_FILES;
    } else if (strstr(path, "/student_") != NULL || strstr(path, "/course") != NULL
               || strstr(path, "dashboard") != NULL) {
        category = is_finished_course_locked(crawler, url) ? CAT_FINISHED : CAT_ENROLLED;
    } else {
        category = CAT_OTHER;
    }
    g_free(path);
    return category;
}

static gint category_of(SiteCrawler *crawler, const gchar *url) {
    g_mutex_lock(&crawler->lock);
    gint category = category_of_locked(crawler, url);
    g_mutex_unlock(&crawler->lock);
    return category;
}

/* Eviction weight: lower values are deleted first when the store is full. */
static gint keep_class_of(gint category) {
    switch (category) {
    case CAT_ENROLLED:
        return 7;
    case CAT_MESSAGES:
        return 6;
    case CAT_NOTIFICATIONS:
        return 5;
    case CAT_TODO:
        return 4;
    case CAT_CALENDAR:
        return 3;
    case CAT_FILES:
        return 2;
    case CAT_FINISHED:
        return 0;
    default:
        return 1;
    }
}

/* MIME -> user toggle; HTML/XML/JSON gated by URL category. */
static gboolean should_cache_category(gint category, const gchar *mime,
                                      const CrawlConfig *config) {
    if (strstr(mime, "html") != NULL || strstr(mime, "xml") != NULL
        || strstr(mime, "json") != NULL) {
        switch (category) {
        case CAT_ENROLLED:
            return config->enrolled;
        case CAT_FINISHED:
            return config->finished;
        case CAT_MESSAGES:
            return config->messages;
        case CAT_NOTIFICATIONS:
            return config->notifications;
        case CAT_TODO:
            return config->todo;
        case CAT_CALENDAR:
            return config->calendar;
        case CAT_FILES:
            return config->files;
        default:
            return config->other_pages;
        }
    }
    if (g_str_has_prefix(mime, "image/")) {
        return config->images;
    }
    if (strstr(mime, "css") != NULL || strstr(mime, "font") != NULL
        || strstr(mime, "woff") != NULL) {
        return config->styles;
    }
    if (strstr(mime, "javascript") != NULL) {
        return config->scripts;
    }
    if (g_str_has_prefix(mime, "video/")) {
        return config->video;
    }
    if (strstr(mime, "pdf") != NULL) {
        return config->pdf;
    }
    if (g_str_has_prefix(mime, "audio/")) {
        return config->audio;
    }
    return config->docs;
}

/* ----------------------------------------------------------- queue/seen */

/* Caller holds the lock. */
static void enqueue_locked(SiteCrawler *crawler, const gchar *raw_url) {
    gchar *url = strip_fragment(raw_url);
    /* https only: the session cookie must never go over plain http (the
     * site is https-only and plain http links are never crawled). */
    if (!g_str_has_prefix(url, "https://")) {
        g_free(url);
        return;
    }
    GUri *uri = g_uri_parse(url, G_URI_FLAGS_PARSE_RELAXED, NULL);
    if (uri == NULL) {
        g_free(url);
        return;
    }
    if (!host_allowed(g_uri_get_host(uri))) {
        g_uri_unref(uri);
        g_free(url);
        return;
    }
    const gchar *path = g_uri_get_path(uri);
    gchar *path_lower = g_ascii_strdown(path != NULL ? path : "", -1);
    gboolean blocked = strstr(path_lower, "log_out") != NULL
                       || strstr(path_lower, "logout") != NULL
                       || strstr(path_lower, "sign_out") != NULL
                       || strstr(path_lower, "/delete") != NULL
                       || strstr(path_lower, "/auth/") != NULL;
    g_free(path_lower);
    gchar *url_lower = g_ascii_strdown(url, -1);
    if (strstr(url_lower, "select_language") != NULL
        || strstr(url_lower, "/account/configure") != NULL) {
        blocked = TRUE;
    }
    g_free(url_lower);
    if (blocked) {
        g_uri_unref(uri);
        g_free(url);
        return;
    }
    if (g_hash_table_size(crawler->seen) >= CRAWL_MAX_SEEN) {
        g_uri_unref(uri);
        g_free(url);
        return;
    }
    gchar *canonical = canonicalize_uri(url, uri);
    g_uri_unref(uri);
    guint64 *key = g_new(guint64, 1);
    *key = hash64(canonical);
    g_free(canonical);
    if (!g_hash_table_add(crawler->seen, key)) {
        g_free(key);
        g_free(url);
        return;
    }
    CrawlTask task = {
        .url = url,
        .priority = category_of_locked(crawler, url),
        .seq = ++crawler->sequence,
    };
    task_heap_push(&crawler->queue, task);
    g_cond_broadcast(&crawler->cond);
}

/* ------------------------------------------------------------- extraction */

/* Regex match -> resolve against base -> enqueue. */
static void extract_links(SiteCrawler *crawler, GRegex *pattern, const gchar *text,
                          gsize text_length, const gchar *base) {
    GMatchInfo *info = NULL;
    g_regex_match_full(pattern, text, (gssize)text_length, 0, 0, &info, NULL);
    while (g_match_info_matches(info)) {
        gchar *reference = g_match_info_fetch(info, 1);
        if (reference != NULL) {
            gchar *resolved = resolve_url(base, reference);
            if (resolved != NULL) {
                g_mutex_lock(&crawler->lock);
                enqueue_locked(crawler, resolved);
                g_mutex_unlock(&crawler->lock);
                g_free(resolved);
            }
            g_free(reference);
        }
        g_match_info_next(info, NULL);
    }
    g_match_info_free(info);
}

/* Learns finished-course ids from the user's "Completed" page. */
static void learn_completed_courses(SiteCrawler *crawler, const gchar *url,
                                    const gchar *html, gsize html_length) {
    gchar *path = path_of_url(url);
    gboolean is_completed_page = strstr(path, "/user/completed/") != NULL;
    g_free(path);
    if (!is_completed_page) {
        return;
    }
    /* Match outside the lock: the page can be large. */
    GPtrArray *ids = g_ptr_array_new_with_free_func(g_free);
    GMatchInfo *info = NULL;
    g_regex_match_full(crawler->completed_course_id, html, (gssize)html_length, 0, 0,
                       &info, NULL);
    while (g_match_info_matches(info)) {
        gchar *id = g_match_info_fetch(info, 1);
        if (id != NULL) {
            g_ptr_array_add(ids, id);
        }
        g_match_info_next(info, NULL);
    }
    g_match_info_free(info);
    g_mutex_lock(&crawler->lock);
    gint before = (gint)g_hash_table_size(crawler->completed_ids);
    for (guint i = 0; i < ids->len; i++) {
        g_hash_table_add(crawler->completed_ids,
                         g_strdup(g_ptr_array_index(ids, i)));
    }
    gint after = (gint)g_hash_table_size(crawler->completed_ids);
    g_mutex_unlock(&crawler->lock);
    g_ptr_array_free(ids, TRUE);
    if (after != before) {
        debug_log_d("learned completed course ids: %d", after);
    }
}

/* --------------------------------------------------------------- fetching */

typedef struct {
    GBytes *data;
    gchar *mime;
    gchar *final_url;
    gboolean rate_limited;
    gchar *stop_reason;
} FetchResult;

/* The Cookie header is re-applied before every request on the wire (initial
 * request and each redirect), and only when the target is an https URL on an
 * allowed host. This keeps the session cookie from leaking to a cross-host
 * redirect target and from ever going over plain http. */
static void apply_cookie_header(SoupMessage *message, SiteCrawler *crawler) {
    SoupMessageHeaders *headers = soup_message_get_request_headers(message);
    soup_message_headers_remove(headers, "Cookie");
    GUri *uri = soup_message_get_uri(message);
    if (uri == NULL || crawler->cookie_provider == NULL
        || g_strcmp0(g_uri_get_scheme(uri), "https") != 0
        || !host_allowed(g_uri_get_host(uri))) {
        return;
    }
    gchar *url = g_uri_to_string(uri);
    gchar *cookie = crawler->cookie_provider(url, crawler->cookie_data);
    g_free(url);
    if (cookie != NULL && *cookie != '\0') {
        soup_message_headers_replace(headers, "Cookie", cookie);
    }
    g_free(cookie);
}

static void on_message_starting(SoupMessage *message, gpointer user_data) {
    apply_cookie_header(message, user_data);
}

/* Size-capped GET; detects session expiry/rate limit; rejects off-site redirects. */
static FetchResult fetch_url(SiteCrawler *crawler, SoupSession *session,
                             const gchar *url) {
    FetchResult result = {0};
    SoupMessage *message = soup_message_new("GET", url);
    if (message == NULL) {
        debug_log_w("bad url %s", url);
        return result;
    }
    SoupMessageHeaders *request_headers = soup_message_get_request_headers(message);
    soup_message_headers_append(request_headers, "User-Agent", crawler->user_agent);
    g_signal_connect(message, "starting", G_CALLBACK(on_message_starting), crawler);
    if (g_signal_lookup("restarted", SOUP_TYPE_MESSAGE) != 0) {
        /* libsoup >= 3.4: emitted after a redirect with the new URI. */
        g_signal_connect(message, "restarted", G_CALLBACK(on_message_starting), crawler);
    } else {
        /* Unsupported runtime (check-deps and the .deb require 3.4): the
         * Cookie header cannot be re-scoped after a redirect. */
        debug_log_w("libsoup < 3.4: cookies are not re-scoped after redirects");
    }

    GError *error = NULL;
    GInputStream *stream = soup_session_send(session, message, NULL, &error);
    guint status = soup_message_get_status(message);
    GUri *final_uri = soup_message_get_uri(message);
    gchar *final_url = final_uri != NULL ? g_uri_to_string(final_uri) : g_strdup(url);

    if (final_url != NULL
        && (strstr(final_url, "login.microsoftonline") != NULL
            || strstr(final_url, "/log_in") != NULL)) {
        debug_log_w("session expired at %s", final_url);
        result.stop_reason = g_strdup("Session expired - log in again");
    } else if (error != NULL) {
        debug_log_w("fetch error %s: %s", url, error->message);
    } else if (status == 429 || status == SOUP_STATUS_SERVICE_UNAVAILABLE) {
        debug_log_w("rate limited (%u) %s", status, url);
        result.rate_limited = TRUE;
    } else if (status != SOUP_STATUS_OK) {
        debug_log_d("%u %s", status, url);
    } else if (stream != NULL) {
        if (!site_crawler_url_allowed(final_url)) {
            /* Redirected off-site (e.g. SSO): never store that response. */
            debug_log_w("off-site redirect, not caching: %s -> %s", url,
                        final_url != NULL ? final_url : "?");
        } else {
            SoupMessageHeaders *response_headers = soup_message_get_response_headers(message);
            const gchar *content_type =
                soup_message_headers_get_content_type(response_headers, NULL);
            gchar *mime = content_type != NULL ? g_ascii_strdown(content_type, -1)
                                              : guess_mime(final_url);
            CrawlConfig config;
            crawl_config_from_settings(&config);
            gint64 cap;
            if (is_markup(mime) || strstr(mime, "json") != NULL
                || strstr(mime, "css") != NULL || strstr(mime, "javascript") != NULL) {
                cap = CRAWL_MAX_MARKUP_BYTES;
            } else {
                /* Media gets the larger cap only when large files are on. */
                cap = config.large_files ? CRAWL_MAX_MEDIA_BYTES : CRAWL_LARGE_FILE_BYTES;
            }
            cap = MIN(cap, offline_store_limit(crawler->store));
            gint64 declared = soup_message_headers_get_content_length(response_headers);
            if (!should_cache_category(category_of(crawler, final_url), mime, &config)) {
                debug_log_d("skip type %s %s", mime, final_url);
                g_free(mime);
            } else if (declared > 0 && declared > cap) {
                debug_log_d("skip large (%" G_GINT64_FORMAT "B declared) %s", declared,
                            final_url);
                g_free(mime);
            } else {
                /* Stream with a hard cap instead of buffering the whole body
                 * before the MIME/size checks. */
                GByteArray *buffer = g_byte_array_sized_new(
                    declared > 0 ? (guint)MIN((gint64)G_MAXUINT, MIN(declared, cap))
                                 : 4096);
                GError *read_error = NULL;
                gboolean too_big = FALSE;
                guint8 chunk[65536];
                for (;;) {
                    gssize n = g_input_stream_read(stream, chunk, sizeof chunk, NULL,
                                                   &read_error);
                    if (n <= 0) {
                        break;
                    }
                    if ((gint64)buffer->len + (gint64)n > cap) {
                        too_big = TRUE;
                        break;
                    }
                    g_byte_array_append(buffer, chunk, (guint)n);
                }
                if (read_error != NULL) {
                    debug_log_w("read error %s: %s", final_url, read_error->message);
                    g_error_free(read_error);
                    g_byte_array_free(buffer, TRUE);
                    g_free(mime);
                } else if (too_big) {
                    debug_log_d("skip large (>%" G_GINT64_FORMAT "B) %s", cap, final_url);
                    g_byte_array_free(buffer, TRUE);
                    g_free(mime);
                } else {
                    result.data = g_byte_array_free_to_bytes(buffer);
                    result.mime = mime;
                    debug_log_d("200 %s %" G_GSIZE_FORMAT "B %s", mime,
                                g_bytes_get_size(result.data), final_url);
                }
            }
        }
    }

    if (stream != NULL) {
        g_input_stream_close(stream, NULL, NULL);
        g_object_unref(stream);
    }
    if (error != NULL) {
        g_error_free(error);
    }
    result.final_url = final_url;
    g_object_unref(message);
    return result;
}

/* --------------------------------------------------------------- workers */

static void report_progress(SiteCrawler *crawler, gboolean paused, const gchar *note) {
    if (crawler->listener.on_progress == NULL) {
        return;
    }
    gint64 now = g_get_monotonic_time();
    gint cached;
    gint queued;
    gboolean skip = FALSE;
    g_mutex_lock(&crawler->lock);
    cached = crawler->cached;
    queued = (gint)crawler->queue.size;
    if (!paused && !crawler->last_report_paused
        && now - crawler->last_report_us < G_TIME_SPAN_SECOND
        && cached - crawler->last_report_cached < 5) {
        skip = TRUE;
    }
    if (!skip) {
        crawler->last_report_us = now;
        crawler->last_report_cached = cached;
        crawler->last_report_paused = paused;
    }
    g_mutex_unlock(&crawler->lock);
    if (!skip) {
        crawler->listener.on_progress(cached, queued, paused, note,
                                      crawler->listener.user_data);
    }
}

/* Pops the best task. Increments in_flight under the same lock so two
 * workers cannot both decide the queue is drained while a fetch is pending. */
static gboolean take_task(SiteCrawler *crawler, CrawlTask *out) {
    g_mutex_lock(&crawler->lock);
    for (;;) {
        if (!crawler->running) {
            g_mutex_unlock(&crawler->lock);
            return FALSE;
        }
        if (crawler->queue.size > 0) {
            task_heap_pop(&crawler->queue, out);
            if (out->seq <= crawler->prune_seq) {
                /* "What to cache" changed: drop disabled types lazily here on
                 * the worker instead of walking the heap on the main thread. */
                CrawlConfig config;
                crawl_config_from_settings(&config);
                gchar *mime = guess_mime(out->url);
                gboolean keep = should_cache_category(
                    category_of_locked(crawler, out->url), mime, &config);
                g_free(mime);
                if (!keep) {
                    g_free(out->url);
                    continue;
                }
            }
            crawler->in_flight++;
            g_mutex_unlock(&crawler->lock);
            return TRUE;
        }
        if (crawler->in_flight == 0) {
            g_mutex_unlock(&crawler->lock);
            return FALSE;
        }
        gint64 deadline = g_get_monotonic_time() + CRAWL_POLL_MS * G_TIME_SPAN_MILLISECOND;
        g_cond_wait_until(&crawler->cond, &crawler->lock, deadline);
    }
}

static void finish_task(SiteCrawler *crawler) {
    g_mutex_lock(&crawler->lock);
    crawler->in_flight--;
    crawler->processed++;
    gboolean log_snapshot = crawler->processed % 25 == 0;
    gchar *next_url = NULL;
    gsize queue_size = crawler->queue.size;
    if (log_snapshot && queue_size > 0) {
        next_url = g_strdup(crawler->queue.items[0].url);
    }
    g_cond_broadcast(&crawler->cond);
    g_mutex_unlock(&crawler->lock);
    if (log_snapshot) {
        debug_log_d("queue %" G_GSIZE_FORMAT "%s%s", queue_size,
                    next_url != NULL ? " next=" : " (empty)",
                    next_url != NULL ? next_url : "");
    }
    g_free(next_url);
}

static void requeue_task(SiteCrawler *crawler, const CrawlTask *task, guint extra_attempts) {
    g_mutex_lock(&crawler->lock);
    CrawlTask copy = {.url = g_strdup(task->url), .priority = task->priority,
                      .seq = task->seq, .attempts = task->attempts + extra_attempts};
    task_heap_push(&crawler->queue, copy);
    g_cond_broadcast(&crawler->cond);
    g_mutex_unlock(&crawler->lock);
}

/* Re-parse cached markup/CSS so resumed crawls reach deeper links. */
static void walk_cached(SiteCrawler *crawler, const gchar *url) {
    gchar *mime = offline_store_mime_of(crawler->store, url);
    if (mime == NULL || (!is_markup(mime) && strstr(mime, "css") == NULL)) {
        g_free(mime);
        return;
    }
    GBytes *data = offline_store_read(crawler->store, url);
    if (data == NULL) {
        g_free(mime);
        return;
    }
    gsize text_length = 0;
    gchar *repaired = NULL;
    const gchar *text = bytes_utf8_view(data, &text_length, &repaired);
    if (is_markup(mime)) {
        learn_completed_courses(crawler, url, text, text_length);
        extract_links(crawler, crawler->link_pattern, text, text_length, url);
    }
    if (strstr(mime, "css") != NULL) {
        extract_links(crawler, crawler->css_url_pattern, text, text_length, url);
    }
    g_free(repaired);
    g_bytes_unref(data);
    g_free(mime);
}

/* Pipeline: page cap -> cache hit -> network gate -> fetch -> store -> extract. */
static void process_task(SiteCrawler *crawler, SoupSession *session,
                         const CrawlTask *task) {
    g_mutex_lock(&crawler->lock);
    gboolean page_limit = crawler->cached >= CRAWL_MAX_PAGES;
    if (page_limit) {
        crawler->running = FALSE;
        g_cond_broadcast(&crawler->cond);
    }
    g_mutex_unlock(&crawler->lock);
    if (page_limit) {
        return;
    }

    /* Already cached: still walk its links so a resumed crawl does not miss
     * pages reachable only through cached pages. */
    if (offline_store_has(crawler->store, task->url)) {
        walk_cached(crawler, task->url);
        return;
    }

    if (crawler->require_wifi && !site_has_wifi_or_wired()) {
        requeue_task(crawler, task, 0);
        report_progress(crawler, TRUE, "Paused - waiting for Wi-Fi");
        crawler_sleep(crawler, CRAWL_PAUSE_POLL_MS);
        return;
    }
    if (!site_has_internet()) {
        requeue_task(crawler, task, 0);
        report_progress(crawler, TRUE, "Paused - waiting for connection");
        crawler_sleep(crawler, CRAWL_PAUSE_POLL_MS);
        return;
    }
    report_progress(crawler, FALSE, NULL);

    FetchResult result = fetch_url(crawler, session, task->url);
    if (result.stop_reason != NULL) {
        g_mutex_lock(&crawler->lock);
        if (crawler->stop_reason == NULL) {
            crawler->stop_reason = g_strdup(result.stop_reason);
        }
        crawler->running = FALSE;
        g_cond_broadcast(&crawler->cond);
        g_mutex_unlock(&crawler->lock);
    } else if (result.rate_limited) {
        if (task->attempts >= CRAWL_MAX_RETRIES) {
            debug_log_w("giving up after %u rate-limit retries: %s", task->attempts,
                        task->url);
        } else {
            /* Back off before the task is visible to the other worker again,
             * or it retries the rate-limited URL immediately. */
            debug_log_w("backing off %ds after rate limit (%u/%d)", CRAWL_BACKOFF_MS / 1000,
                        task->attempts + 1, CRAWL_MAX_RETRIES);
            crawler_sleep(crawler, CRAWL_BACKOFF_MS);
            if (crawler_running(crawler)) {
                requeue_task(crawler, task, 1);
            }
        }
    } else {
        if (result.data != NULL) {
            /* Store under the final URL (after redirects) and resolve relative
             * links against it; the original URL would produce broken links. */
            const gchar *store_url = result.final_url != NULL ? result.final_url : task->url;
            if (offline_store_put(crawler->store, store_url, result.mime, result.data,
                                  keep_class_of(task->priority))) {
                g_mutex_lock(&crawler->lock);
                crawler->cached++;
                g_mutex_unlock(&crawler->lock);
                gsize text_length = 0;
                gchar *repaired = NULL;
                const gchar *text = bytes_utf8_view(result.data, &text_length, &repaired);
                if (is_markup(result.mime)) {
                    learn_completed_courses(crawler, store_url, text, text_length);
                    extract_links(crawler, crawler->link_pattern, text, text_length,
                                  store_url);
                } else if (strstr(result.mime, "css") != NULL) {
                    extract_links(crawler, crawler->css_url_pattern, text, text_length,
                                  store_url);
                }
                g_free(repaired);
            }
        }
        crawler_sleep(crawler, CRAWL_DELAY_MS);
    }
    /* Single cleanup path: every branch owns the same FetchResult fields. */
    g_free(result.stop_reason);
    if (result.data != NULL) {
        g_bytes_unref(result.data);
    }
    g_free(result.mime);
    g_free(result.final_url);
}

static void finish_crawl(SiteCrawler *crawler) {
    g_mutex_lock(&crawler->lock);
    crawler->running = FALSE;
    gchar *reason;
    if (crawler->stop_reason != NULL) {
        reason = g_strdup(crawler->stop_reason);
    } else if (crawler->queue.size == 0 && crawler->in_flight == 0) {
        reason = g_strdup("Finished");
    } else if (crawler->cached >= CRAWL_MAX_PAGES) {
        reason = g_strdup("Page limit reached");
    } else {
        reason = g_strdup("Stopped");
    }
    gint total = crawler->cached;
    gsize queue_size = crawler->queue.size;
    gsize seen_size = g_hash_table_size(crawler->seen);
    g_mutex_unlock(&crawler->lock);
    debug_log_d("crawl end: %s cached=%d queue=%" G_GSIZE_FORMAT " seen=%" G_GSIZE_FORMAT,
                reason, total, queue_size, seen_size);
    if (crawler->listener.on_finished != NULL) {
        crawler->listener.on_finished(reason, total, crawler->listener.user_data);
    }
    g_free(reason);
}

static void worker_done(SiteCrawler *crawler) {
    g_mutex_lock(&crawler->lock);
    crawler->workers_left--;
    gboolean last = crawler->workers_left <= 0;
    if (last) {
        g_cond_broadcast(&crawler->cond);
    }
    g_mutex_unlock(&crawler->lock);
    if (last) {
        finish_crawl(crawler);
    }
    /* Every worker took its own reference in site_crawler_start: drop it
     * here. The last one may then free the crawler, so nothing below may
     * touch it. */
    site_crawler_unref(crawler);
}

/* Worker thread entry: private SoupSession, drains queue. */
static gpointer crawler_worker(gpointer data) {
    SiteCrawler *crawler = data;
    SoupSession *session = soup_session_new();
    soup_session_set_timeout(session, 30);
    /* The WebKit cookie header is added by hand; avoid a second jar. */
    soup_session_remove_feature_by_type(session, SOUP_TYPE_COOKIE_JAR);

    while (crawler_running(crawler)) {
        CrawlTask task;
        if (!take_task(crawler, &task)) {
            break;
        }
        process_task(crawler, session, &task);
        g_free(task.url);
        finish_task(crawler);
    }

    g_object_unref(session);
    worker_done(crawler);
    return NULL;
}

/* Seeds queue and spawns workers; no-op while a previous generation is alive. */
void site_crawler_start(SiteCrawler *crawler) {
    g_mutex_lock(&crawler->lock);
    if (crawler->running || crawler->workers_left > 0) {
        /* A previous run's workers may still be exiting: they decrement the
         * shared worker counter and the last one finishes the crawl. Starting
         * a second generation now would let both generations see "last
         * worker" and finish/unref twice. */
        if (!crawler->running) {
            debug_log_d("crawl start ignored: previous workers still exiting");
        }
        g_mutex_unlock(&crawler->lock);
        return;
    }
    crawler->running = TRUE;
    crawler->workers_left = crawler->worker_count;
    enqueue_locked(crawler, crawler->start_url);
    CrawlConfig config;
    crawl_config_from_settings(&config);
    debug_log_d("crawl start seed=%s workers=%d%s", crawler->start_url,
                crawler->worker_count, crawler->require_wifi ? " wifi-only" : "");
    debug_log_d("types: enrolled=%d finished=%d messages=%d notifications=%d todo=%d "
                "calendar=%d files=%d other=%d images=%d styles=%d scripts=%d docs=%d "
                "pdf=%d video=%d audio=%d large=%d",
                config.enrolled, config.finished, config.messages, config.notifications,
                config.todo, config.calendar, config.files, config.other_pages,
                config.images, config.styles, config.scripts, config.docs, config.pdf,
                config.video, config.audio, config.large_files);
    g_mutex_unlock(&crawler->lock);

    for (gint i = 0; i < crawler->worker_count; i++) {
        site_crawler_ref(crawler);
        GThread *thread = g_thread_new("site-crawler", crawler_worker, crawler);
        g_thread_unref(thread);
    }
}

void site_crawler_prune_queue(SiteCrawler *crawler) {
    if (crawler == NULL) {
        return;
    }
    /* The queue is filtered lazily by the workers when they pop a task, so
     * the GTK main thread never walks the heap while holding the lock. The
     * sequence marks exactly the tasks queued at this point: everything
     * enqueued later is left alone. */
    g_mutex_lock(&crawler->lock);
    crawler->prune_seq = crawler->sequence;
    g_cond_broadcast(&crawler->cond);
    g_mutex_unlock(&crawler->lock);
    debug_log_d("queue prune requested");
}
