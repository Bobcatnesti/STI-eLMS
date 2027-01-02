/*
 * STI eLMS Cache - Linux wrapper (GTK3 + WebKitGTK 4.1)
 *
 * Thin WebView around https://elms.sti.edu/ with a persistent profile, an
 * offline crawler/store and the same cache controls as the Android/Windows
 * apps. Offline serving is best-effort: on a failed main-frame load the
 * cached copy is written to a temp file and shown via file://.
 */
#include <gtk/gtk.h>
#include <webkit2/webkit2.h>
#include <libsoup/soup.h>

#include <stdarg.h>
#include <string.h>

#include "debug_log.h"
#include "offline_store.h"
#include "settings.h"
#include "site_crawler.h"
#include "update_checker.h"

static const gchar *HOME_URL = "https://elms.sti.edu/";

/* Hosts that stay inside the app (Entra ID login redirects included). */
static const gchar *INTERNAL_SUFFIXES[] = {
    "sti.edu", "neolms.com",
    "microsoftonline.com", "microsoftonline-p.com", "microsoft.com",
    "live.com", "office.com", "msauth.net", "msftauth.net", "windows.net",
    NULL
};

typedef struct {
    const gchar *key;
    const gchar *label;
} CacheItem;

static const CacheItem CACHE_ITEMS[] = {
    {"cache_enrolled", "Enrolled course"},
    {"cache_finished", "Finished course"},
    {"cache_messages", "Messages"},
    {"cache_notifications", "Notifications"},
    {"cache_todo", "To-do"},
    {"cache_calendar", "Calendar"},
    {"cache_files", "Files and uploads"},
    {"cache_other_pages", "Other pages"},
    {"cache_images", "Images"},
    {"cache_styles", "Styles"},
    {"cache_scripts", "Scripts"},
    {"cache_docs", "Documents"},
    {"cache_pdf", "PDF"},
    {"cache_video", "Video"},
    {"cache_audio", "Audio"},
    {"cache_large_files", "Large files (over 10 MB)"},
};

#define CACHE_ITEM_COUNT G_N_ELEMENTS(CACHE_ITEMS)

typedef struct {
    GtkWidget *window;
    GtkWidget *offline_bar;
    GtkWidget *status_label;
    GtkWidget *toolbar;
    GtkCssProvider *chrome_css;
    gchar *page_theme; /* last applied page theme: "dark" or "light" */
    GtkWidget *menu;
    GtkWidget *menu_button;
    GtkWidget *stop_item;
    GtkCheckMenuItem *check_cache_first;
    GtkCheckMenuItem *check_data_saver;
    GtkCheckMenuItem *check_auto_crawl;
    GtkCheckMenuItem *check_wifi_only;
    GtkCheckMenuItem *check_debug;
    GtkCheckMenuItem *check_cache_items[CACHE_ITEM_COUNT];
    WebKitWebView *web_view;
    WebKitWebView *popup;
    WebKitWebContext *context;
    WebKitWebsiteDataManager *data_manager;
    OfflineStore *store;
    SiteCrawler *crawler;
    gboolean auto_crawl_started;
    gboolean syncing_menu;
    gboolean popup_folding;
    gchar *offline_fallback_uri;
    gchar *offline_render_dir;
    gchar *last_sti_uri;
    GList *cookies; /* SoupCookie* snapshot; guarded by cookie_lock */
    GMutex cookie_lock;
    gint pending_crawl_starts;
    gboolean pending_crawl_wifi;
    /* Bumped for every crawl start: callbacks of a previous crawler that is
     * still winding down are dropped instead of overwriting the new status. */
    gint crawl_generation;
    /* Bumped when the window is destroyed: an in-flight theme probe of the
     * old WebView must not recolor a later window. */
    gint theme_generation;
    gint64 last_cookie_us;
} AppState;

static AppState app;

/* ------------------------------------------------------------------ misc */

static void set_status(const gchar *format, ...) G_GNUC_PRINTF(1, 2);

static void set_status(const gchar *format, ...) {
    va_list args;
    va_start(args, format);
    gchar *text = g_strdup_vprintf(format, args);
    va_end(args);
    if (app.status_label != NULL) {
        gtk_label_set_text(GTK_LABEL(app.status_label), text);
    }
    g_free(text);
}

static gchar *format_mb(gint mb) {
    if (mb >= 1000) {
        return g_strdup_printf("%.1f GB", mb / 1000.0);
    }
    return g_strdup_printf("%d MB", mb);
}

/* Human-readable size for menu labels and the status bar: KB under a MB,
 * one decimal MB above (locale-independent, like the Android app). */
static gchar *format_size(gint64 bytes) {
    if (bytes >= 1024 * 1024) {
        gint64 tenths = (bytes * 10 + (1024 * 1024) / 2) / (1024 * 1024);
        return g_strdup_printf("%" G_GINT64_FORMAT ".%" G_GINT64_FORMAT " MB",
                               tenths / 10, tenths % 10);
    }
    gint64 kb = bytes / 1024;
    if (kb < 1) {
        kb = 1;
    }
    return g_strdup_printf("%" G_GINT64_FORMAT " KB", kb);
}

/* Allowlist: about:blank or http(s) on internal domains; else external. */
static gboolean is_internal_uri(const gchar *uri_text) {
    if (uri_text == NULL) {
        return TRUE; /* nothing to hand to an external handler */
    }
    if (g_strcmp0(uri_text, "about:blank") == 0) {
        return TRUE; /* popup host page: keep it in the web view */
    }
    GUri *uri = g_uri_parse(uri_text, G_URI_FLAGS_NONE, NULL);
    if (uri == NULL) {
        return FALSE; /* unparseable: treat as external, do not load it */
    }
    const gchar *scheme = g_uri_get_scheme(uri);
    gboolean internal;
    if (g_strcmp0(scheme, "http") != 0 && g_strcmp0(scheme, "https") != 0) {
        internal = FALSE; /* mailto:, intent:, ... go to the system handler */
    } else {
        internal = FALSE;
        const gchar *host = g_uri_get_host(uri);
        if (host != NULL) {
            gchar *down = g_ascii_strdown(host, -1);
            for (int i = 0; INTERNAL_SUFFIXES[i] != NULL && !internal; i++) {
                const gchar *suffix = INTERNAL_SUFFIXES[i];
                gchar *dot = g_strconcat(".", suffix, NULL);
                internal = g_strcmp0(down, suffix) == 0 || g_str_has_suffix(down, dot);
                g_free(dot);
            }
            g_free(down);
        }
    }
    g_uri_unref(uri);
    return internal;
}

/* Schemes the page may hand to the system handler. Anything else (file:,
 * javascript:, ...) is ignored: page content must not launch local files or
 * arbitrary handlers. */
static gboolean is_safe_external_scheme(const gchar *uri_text) {
    if (uri_text == NULL) {
        return FALSE;
    }
    GUri *uri = g_uri_parse(uri_text, G_URI_FLAGS_PARSE_RELAXED, NULL);
    if (uri == NULL) {
        return FALSE;
    }
    const gchar *scheme = g_uri_get_scheme(uri);
    gboolean safe = g_strcmp0(scheme, "http") == 0 || g_strcmp0(scheme, "https") == 0
                    || g_strcmp0(scheme, "mailto") == 0 || g_strcmp0(scheme, "tel") == 0
                    || g_strcmp0(scheme, "sms") == 0;
    g_uri_unref(uri);
    return safe;
}

/* http(s): the only scheme the in-app fallback may load (a normal WebView
 * navigation, so nothing else - file:, javascript: - can sneak in). */
static gboolean is_web_uri(const gchar *uri_text) {
    if (uri_text == NULL) {
        return FALSE;
    }
    GUri *uri = g_uri_parse(uri_text, G_URI_FLAGS_PARSE_RELAXED, NULL);
    if (uri == NULL) {
        return FALSE;
    }
    const gchar *scheme = g_uri_get_scheme(uri);
    gboolean web = g_strcmp0(scheme, "http") == 0 || g_strcmp0(scheme, "https") == 0;
    g_uri_unref(uri);
    return web;
}

typedef struct {
    gchar *uri;
    gchar *reason;
} OpenFailure;

/* One failure dialog at a time: gtk_dialog_run spins a nested main loop that
 * could otherwise dispatch the next queued failure and stack dialogs. */
static gboolean open_failure_active;

/* Runs from an idle, not from the WebKit policy callback that reported the
 * failure: a modal dialog must not run a nested main loop while the policy
 * decision is still pending. */
static gboolean on_open_failure_idle(gpointer data) {
    OpenFailure *failure = data;
    if (!open_failure_active && app.window != NULL) {
        open_failure_active = TRUE;
        /* The dialog is destroyed together with its parent window, so a
         * response that arrives after that must not touch the dialog or the
         * (already NULL) web view again. */
        GtkWidget *parent = app.window;
        GtkWidget *dialog = gtk_message_dialog_new(GTK_WINDOW(parent),
            GTK_DIALOG_MODAL | GTK_DIALOG_DESTROY_WITH_PARENT,
            GTK_MESSAGE_WARNING, GTK_BUTTONS_NONE,
            "Could not open the link in another application");
        gtk_message_dialog_format_secondary_text(GTK_MESSAGE_DIALOG(dialog),
            "%s\n\n%s", failure->uri,
            failure->reason != NULL ? failure->reason
                                    : "No application is registered for this link.");
        gtk_dialog_add_button(GTK_DIALOG(dialog), "_Close", GTK_RESPONSE_CLOSE);
        gtk_dialog_add_button(GTK_DIALOG(dialog), "_Copy link", GTK_RESPONSE_APPLY);
        gboolean can_open_inside = app.web_view != NULL && is_web_uri(failure->uri);
        if (can_open_inside) {
            gtk_dialog_add_button(GTK_DIALOG(dialog), "Open inside the app",
                                  GTK_RESPONSE_ACCEPT);
        }
        gint response = gtk_dialog_run(GTK_DIALOG(dialog));
        if (app.window == parent) {
            gtk_widget_destroy(dialog);
            if (response == GTK_RESPONSE_APPLY) {
                GtkClipboard *clipboard = gtk_clipboard_get(GDK_SELECTION_CLIPBOARD);
                if (clipboard != NULL) {
                    gtk_clipboard_set_text(clipboard, failure->uri, -1);
                    set_status("Link copied: %s", failure->uri);
                }
            } else if (response == GTK_RESPONSE_ACCEPT && can_open_inside
                       && app.web_view != NULL) {
                /* Only after the user chose it: an external link is never
                 * redirected into the app silently. */
                webkit_web_view_load_uri(app.web_view, failure->uri);
                set_status("Opening %s inside the app", failure->uri);
            }
        }
        open_failure_active = FALSE;
    }
    g_free(failure->reason);
    g_free(failure->uri);
    g_free(failure);
    return G_SOURCE_REMOVE;
}

/* Hands a link to the system handler. When there is none, the user gets the
 * URL back (copy it, or for http/https load it in our own view) instead of a
 * click that does nothing. */
static void open_external(const gchar *uri) {
    if (!is_safe_external_scheme(uri)) {
        debug_log_w("ignoring external uri %s", uri != NULL ? uri : "(null)");
        return;
    }
    GError *error = NULL;
    if (g_app_info_launch_default_for_uri(uri, NULL, &error)) {
        return;
    }
    debug_log_w("could not open %s: %s", uri,
                error != NULL ? error->message : "no handler");
    OpenFailure *failure = g_new0(OpenFailure, 1);
    failure->uri = g_strdup(uri);
    failure->reason = error != NULL ? g_strdup(error->message) : NULL;
    g_clear_error(&error);
    g_idle_add(on_open_failure_idle, failure);
}

static gboolean is_offline_render_uri(const gchar *uri_text) {
    if (app.offline_render_dir == NULL || uri_text == NULL) {
        return FALSE;
    }
    /* Compare the resolved path, not a URI prefix: a prefix would also accept
     * file:///.../offline-render/../../anything. The app only ever loads its
     * own offline-page.html from that directory. */
    gchar *path = g_filename_from_uri(uri_text, NULL, NULL);
    if (path == NULL) {
        return FALSE;
    }
    gchar *expected = g_build_filename(app.offline_render_dir, "offline-page.html", NULL);
    gboolean matches = g_strcmp0(path, expected) == 0;
    g_free(expected);
    g_free(path);
    return matches;
}

static void apply_web_settings(void) {
    gboolean cache_first = settings_get_bool("cache_first", FALSE);
    webkit_web_context_set_cache_model(app.context,
        cache_first ? WEBKIT_CACHE_MODEL_DOCUMENT_VIEWER
                    : WEBKIT_CACHE_MODEL_WEB_BROWSER);
    gboolean block_images = settings_get_bool("block_images", FALSE);
    WebKitSettings *settings = webkit_web_view_get_settings(app.web_view);
    webkit_settings_set_auto_load_images(settings, !block_images);
}

/* ----------------------------------------------------------------- menus */

/* Which "What to cache" bucket an entry belongs to, ported from the Android
 * app's cacheKeyFor: page-like payloads are classified by URL path, assets by
 * mime type. The returned keys are the CACHE_ITEMS ones (static strings). */
static const gchar *cache_key_for(const gchar *url, const gchar *mime) {
    gchar *m = g_ascii_strdown(mime != NULL ? mime : "", -1);
    const gchar *key;
    if (strstr(m, "html") != NULL || strstr(m, "xml") != NULL
        || strstr(m, "json") != NULL) {
        gchar *path = NULL;
        GUri *uri = g_uri_parse(url, G_URI_FLAGS_PARSE_RELAXED, NULL);
        if (uri != NULL) {
            const gchar *raw_path = g_uri_get_path(uri);
            if (raw_path != NULL) {
                path = g_ascii_strdown(raw_path, -1);
            }
            g_uri_unref(uri);
        }
        if (path == NULL) {
            path = g_ascii_strdown(url, -1);
        }
        if (strstr(path, "/inbox") != NULL || strstr(path, "/message") != NULL) {
            key = "cache_messages";
        } else if (strstr(path, "/notification") != NULL) {
            key = "cache_notifications";
        } else if (strstr(path, "to_do") != NULL || strstr(path, "todo") != NULL) {
            key = "cache_todo";
        } else if (strstr(path, "calendar") != NULL) {
            key = "cache_calendar";
        } else if (strstr(path, "/files/") != NULL || strstr(path, "/uploads/") != NULL
                   || strstr(path, "/download") != NULL
                   || strstr(path, "/documents/") != NULL) {
            key = "cache_files";
        } else if (strstr(path, "/student_") != NULL || strstr(path, "/course") != NULL
                   || strstr(path, "dashboard") != NULL) {
            key = "cache_enrolled";
        } else {
            key = "cache_other_pages";
        }
        g_free(path);
    } else if (g_str_has_prefix(m, "image/")) {
        key = "cache_images";
    } else if (strstr(m, "css") != NULL || strstr(m, "font") != NULL
               || strstr(m, "woff") != NULL) {
        key = "cache_styles";
    } else if (strstr(m, "javascript") != NULL) {
        key = "cache_scripts";
    } else if (g_str_has_prefix(m, "video/")) {
        key = "cache_video";
    } else if (g_str_has_prefix(m, "audio/")) {
        key = "cache_audio";
    } else if (strstr(m, "pdf") != NULL) {
        key = "cache_pdf";
    } else {
        key = "cache_docs";
    }
    g_free(m);
    return key;
}

/* Accumulates stored sizes per cache key: one pass over the index. */
static void cache_usage_visit(const gchar *url, const gchar *mime, gint64 size,
                              gpointer user_data) {
    GHashTable *usage = user_data;
    const gchar *key = cache_key_for(url, mime);
    gint64 *total = g_hash_table_lookup(usage, key);
    if (total == NULL) {
        total = g_new0(gint64, 1);
        g_hash_table_insert(usage, (gpointer)key, total);
    }
    *total += size;
}

static gint64 cache_usage_of(GHashTable *usage, const gchar *key) {
    gint64 *total = usage != NULL ? g_hash_table_lookup(usage, key) : NULL;
    return total != NULL ? *total : 0;
}

typedef struct {
    const gchar *key;
    gint64 total;
} CacheKeySum;

static void cache_key_sum_visit(const gchar *url, const gchar *mime, gint64 size,
                                gpointer user_data) {
    CacheKeySum *sum = user_data;
    if (g_strcmp0(cache_key_for(url, mime), sum->key) == 0) {
        sum->total += size;
    }
}

static gint64 stored_bytes_for_key(const gchar *key) {
    if (app.store == NULL) {
        return 0;
    }
    CacheKeySum sum = {key, 0};
    offline_store_visit_entries(app.store, cache_key_sum_visit, &sum);
    return sum.total;
}

/* Auto-crawl is opt-in: its default lives in site_crawler_default_for so the
 * menu, the debug dump and the dashboard auto-start all agree. */
static gboolean auto_crawl_enabled(void) {
    return settings_get_bool("auto_crawl", site_crawler_default_for("auto_crawl"));
}

static void sync_menu_checks(void) {
    app.syncing_menu = TRUE;
    gtk_check_menu_item_set_active(app.check_cache_first,
                                   settings_get_bool("cache_first", FALSE));
    gtk_check_menu_item_set_active(app.check_data_saver,
                                   settings_get_bool("block_images", FALSE));
    gtk_check_menu_item_set_active(app.check_auto_crawl,
                                   auto_crawl_enabled());
    gtk_check_menu_item_set_active(app.check_wifi_only,
                                   settings_get_bool("wifi_only", TRUE));
    gtk_check_menu_item_set_active(app.check_debug,
                                   settings_get_bool("debug_log", FALSE));
    GHashTable *usage = app.store != NULL
        ? g_hash_table_new_full(g_str_hash, g_str_equal, NULL, g_free) : NULL;
    if (usage != NULL) {
        offline_store_visit_entries(app.store, cache_usage_visit, usage);
    }
    for (guint i = 0; i < CACHE_ITEM_COUNT; i++) {
        const gchar *key = CACHE_ITEMS[i].key;
        gtk_check_menu_item_set_active(app.check_cache_items[i],
            settings_get_bool(key, site_crawler_default_for(key)));
        /* Append what this type already uses: "Video (312.4 MB)". */
        gint64 stored = cache_usage_of(usage, key);
        gchar *label;
        if (stored > 0) {
            gchar *size = format_size(stored);
            label = g_strdup_printf("%s (%s)", CACHE_ITEMS[i].label, size);
            g_free(size);
        } else {
            label = g_strdup(CACHE_ITEMS[i].label);
        }
        gtk_menu_item_set_label(GTK_MENU_ITEM(app.check_cache_items[i]), label);
        g_free(label);
    }
    if (usage != NULL) {
        g_hash_table_destroy(usage);
    }
    if (app.stop_item != NULL) {
        gtk_widget_set_sensitive(app.stop_item, site_crawler_is_running(app.crawler));
    }
    app.syncing_menu = FALSE;
}

static void on_menu_show(GtkWidget *widget, gpointer data) {
    sync_menu_checks();
}

/* ---------------------------------------------------------------- cookies */

static void start_crawl_now(gboolean require_wifi);

/* Cookie domain match for a request host: ".sti.edu" covers every subdomain,
 * "elms.sti.edu" only itself. */
static gboolean cookie_matches_host(SoupCookie *cookie, const gchar *host) {
    if (host == NULL) {
        return FALSE;
    }
    const gchar *domain = soup_cookie_get_domain(cookie);
    if (domain == NULL || *domain == '\0') {
        return TRUE; /* host-only cookie without a recorded domain */
    }
    gchar *down_host = g_ascii_strdown(host, -1);
    gchar *down_domain = g_ascii_strdown(domain, -1);
    const gchar *suffix = down_domain[0] == '.' ? down_domain + 1 : down_domain;
    gchar *dot_suffix = g_strconcat(".", suffix, NULL);
    gboolean matches = g_strcmp0(down_host, suffix) == 0
                       || g_str_has_suffix(down_host, dot_suffix);
    g_free(dot_suffix);
    g_free(down_domain);
    g_free(down_host);
    return matches;
}

/* A session needs a plausible session cookie, not just any preference jar. */
static gboolean cookies_have_session(GList *cookies) {
    for (GList *item = cookies; item != NULL; item = item->next) {
        const gchar *name = soup_cookie_get_name(item->data);
        if (name == NULL) {
            continue;
        }
        gchar *lower = g_ascii_strdown(name, -1);
        gboolean plausible = strstr(lower, "sess") != NULL
                             || strstr(lower, "auth") != NULL
                             || strstr(lower, "token") != NULL
                             || strstr(lower, "login") != NULL
                             || strcmp(lower, "jwt") == 0
                             || strcmp(lower, "sid") == 0;
        g_free(lower);
        if (plausible) {
            return TRUE;
        }
    }
    return FALSE;
}

/* Async cookie-jar snapshot; launches pending crawl if a session exists. */
static void on_cookies_fetched(GObject *source, GAsyncResult *result,
                               gpointer user_data) {
    GError *error = NULL;
    GList *cookies = webkit_cookie_manager_get_cookies_finish(
        WEBKIT_COOKIE_MANAGER(source), result, &error);
    /* Keep the cookies, not a flattened header: the crawler filters them per
     * request host. */
    gboolean have_session;
    if (error != NULL) {
        /* A failed fetch says nothing about the jar: keep the last good
         * snapshot instead of replacing it with an empty one. */
        debug_log_w("cookie snapshot failed: %s", error->message);
        g_error_free(error);
        g_list_free_full(cookies, (GDestroyNotify)soup_cookie_free);
        g_mutex_lock(&app.cookie_lock);
        have_session = cookies_have_session(app.cookies);
        g_mutex_unlock(&app.cookie_lock);
    } else {
        GList *snapshot = NULL;
        gint count = 0;
        gint bytes = 0;
        for (GList *item = cookies; item != NULL; item = item->next) {
            SoupCookie *cookie = item->data;
            const gchar *name = soup_cookie_get_name(cookie);
            const gchar *value = soup_cookie_get_value(cookie);
            bytes += (gint)(strlen(name != NULL ? name : "")
                            + strlen(value != NULL ? value : "") + 2);
            snapshot = g_list_prepend(snapshot, soup_cookie_copy(cookie));
            count++;
        }
        snapshot = g_list_reverse(snapshot);
        g_list_free_full(cookies, (GDestroyNotify)soup_cookie_free);
        g_mutex_lock(&app.cookie_lock);
        GList *old = app.cookies;
        app.cookies = snapshot;
        have_session = cookies_have_session(app.cookies);
        g_mutex_unlock(&app.cookie_lock);
        g_list_free_full(old, (GDestroyNotify)soup_cookie_free);
        debug_log_d("cookie snapshot: %d cookies, %d bytes", count, bytes);
    }

    if (app.pending_crawl_starts > 0) {
        app.pending_crawl_starts--;
        if (app.pending_crawl_starts == 0 && app.window != NULL && app.web_view != NULL
            && app.context != NULL) {
            if (have_session) {
                start_crawl_now(app.pending_crawl_wifi);
            } else {
                set_status("No session cookie - log in to eLMS first");
            }
        }
    }
}

static void refresh_cookies(const gchar *uri) {
    WebKitCookieManager *manager = webkit_web_context_get_cookie_manager(app.context);
    webkit_cookie_manager_get_cookies(manager, uri, NULL, on_cookies_fetched, NULL);
}

/* Never crawl the anonymous portal: require an eLMS session first. */
typedef struct {
    gboolean require_wifi;
} LoginGate;

/* TRUE for an eLMS page (*.sti.edu) that is not a login page. NeoLMS is kept
 * in-app for navigation, but the crawler only caches *.sti.edu, so the gate
 * must not treat a NeoLMS page as logged in. */
static gboolean uri_is_logged_in_elms(const gchar *uri_text) {
    if (uri_text == NULL) {
        return FALSE;
    }
    GUri *uri = g_uri_parse(uri_text, G_URI_FLAGS_PARSE_RELAXED, NULL);
    if (uri == NULL) {
        return FALSE;
    }
    const gchar *host = g_uri_get_host(uri);
    const gchar *path = g_uri_get_path(uri);
    gboolean ok = FALSE;
    if (host != NULL) {
        gchar *down = g_ascii_strdown(host, -1);
        gboolean elms = g_strcmp0(down, "sti.edu") == 0
                        || g_str_has_suffix(down, ".sti.edu");
        gboolean login = strstr(down, "login") != NULL
                         || strstr(down, "microsoftonline") != NULL;
        if (path != NULL && (strstr(path, "/log_in") != NULL
                             || strstr(path, "/login") != NULL)) {
            login = TRUE;
        }
        ok = elms && !login;
        g_free(down);
    }
    g_uri_unref(uri);
    return ok;
}

/* Fail-closed auth gate ahead of crawl start. */
static void on_login_checked(GObject *source, GAsyncResult *result, gpointer user_data) {
    LoginGate *gate = user_data;
    GError *error = NULL;
    JSCValue *value = webkit_web_view_evaluate_javascript_finish(WEBKIT_WEB_VIEW(source),
                                                                 result, &error);
    /* Fail closed: only start when the check succeeded, said "logged in" and
     * the page in the view is actually an eLMS page (not a login page). */
    gboolean start = FALSE;
    if (error != NULL) {
        debug_log_w("login check failed: %s", error->message);
        g_error_free(error);
        set_status("Login check failed - not caching");
    } else if (value == NULL) {
        set_status("Login check failed - not caching");
    } else {
        gchar *answer = jsc_value_to_string(value);
        gboolean logged_out = answer != NULL && strstr(answer, "loggedout") != NULL;
        g_free(answer);
        const gchar *uri = app.web_view != NULL ? webkit_web_view_get_uri(app.web_view) : NULL;
        if (logged_out) {
            set_status("Log in to eLMS first - caching only runs while logged in");
        } else if (!uri_is_logged_in_elms(uri)) {
            set_status("Open an eLMS page first - caching only runs there");
        } else {
            start = TRUE;
        }
    }
    if (value != NULL) {
        g_object_unref(value);
    }
    if (start && app.web_view != NULL && app.context != NULL) {
        app.pending_crawl_starts++;
        app.pending_crawl_wifi = gate->require_wifi;
        refresh_cookies(HOME_URL);
    }
    g_free(gate);
}

static void request_cookies_then_start_crawl(gboolean require_wifi) {
    if (app.web_view == NULL) {
        return;
    }
    LoginGate *gate = g_new0(LoginGate, 1);
    gate->require_wifi = require_wifi;
    webkit_web_view_evaluate_javascript(app.web_view,
        "document.querySelector('a[href=\"/log_in/form\"]') ? 'loggedout' : 'loggedin'",
        -1, NULL, NULL, NULL, on_login_checked, gate);
}

/* --------------------------------------------------------- account switch */

/* Another account on this install? The old user's store entries are demoted,
 * never deleted (same choice as the Android/Windows apps): the new user's
 * crawl evicts them first, but they stay readable until then. */
static void on_account_id_checked(GObject *source, GAsyncResult *result,
                                  gpointer user_data) {
    GError *error = NULL;
    JSCValue *value = webkit_web_view_evaluate_javascript_finish(
        WEBKIT_WEB_VIEW(source), result, &error);
    if (error != NULL) {
        debug_log_w("account check failed: %s", error->message);
        g_error_free(error);
    } else if (value != NULL) {
        gchar *id = jsc_value_to_string(value);
        if (id != NULL && *id != '\0') {
            gchar *last = settings_get_string("last_user_id", "");
            if (g_strcmp0(last, id) != 0) {
                if (last != NULL && *last != '\0' && app.store != NULL) {
                    offline_store_demote_all(app.store, -1);
                    set_status("New account - old cached pages will be replaced");
                    debug_log_w("new account - old cached pages demoted");
                }
                /* Only write when it changed: every dashboard load would
                 * otherwise rewrite settings.conf. */
                settings_set_string("last_user_id", id);
            }
            g_free(last);
        }
        g_free(id);
    }
    if (value != NULL) {
        g_object_unref(value);
    }
}

static void check_account_switch(void) {
    if (app.web_view == NULL) {
        return;
    }
    webkit_web_view_evaluate_javascript(app.web_view,
        "(function(){var m=document.documentElement.innerHTML.match("
        "/\\/user\\/(?:show|information|enrolled|completed)\\/(\\d+)/);"
        "return m?m[1]:''})()",
        -1, NULL, NULL, NULL, on_account_id_checked, NULL);
}

/* The crawler runs on worker threads, so the snapshot is filtered against the
 * request host under the lock instead of handing every cookie to every host. */
static gchar *crawler_cookie_provider(const gchar *url, gpointer user_data) {
    GUri *uri = url != NULL ? g_uri_parse(url, G_URI_FLAGS_PARSE_RELAXED, NULL) : NULL;
    const gchar *host = uri != NULL ? g_uri_get_host(uri) : NULL;
    GString *header = g_string_new(NULL);
    g_mutex_lock(&app.cookie_lock);
    for (GList *item = app.cookies; item != NULL; item = item->next) {
        SoupCookie *cookie = item->data;
        if (!cookie_matches_host(cookie, host)) {
            continue;
        }
        if (header->len > 0) {
            g_string_append(header, "; ");
        }
        g_string_append_printf(header, "%s=%s", soup_cookie_get_name(cookie),
                               soup_cookie_get_value(cookie));
    }
    g_mutex_unlock(&app.cookie_lock);
    if (uri != NULL) {
        g_uri_unref(uri);
    }
    if (header->len == 0) {
        g_string_free(header, TRUE);
        return NULL;
    }
    return g_string_free(header, FALSE);
}

/* --------------------------------------------------------------- crawling */

typedef struct {
    gint cached;
    gint queued;
    gboolean paused;
    gchar *note;
    gint generation;
} ProgressInfo;

typedef struct {
    gchar *reason;
    gint cached;
    gint generation;
} FinishedInfo;

static gboolean on_progress_idle(gpointer data) {
    ProgressInfo *info = data;
    if (info->generation == app.crawl_generation) {
        if (info->paused) {
            set_status("%s", info->note != NULL ? info->note : "Paused");
        } else {
            set_status("Caching: %d cached, %d queued", info->cached, info->queued);
        }
    }
    g_free(info->note);
    g_free(info);
    return G_SOURCE_REMOVE;
}

static void crawler_progress(gint cached, gint queued, gboolean paused,
                             const gchar *note, gpointer user_data) {
    ProgressInfo *info = g_new0(ProgressInfo, 1);
    info->cached = cached;
    info->queued = queued;
    info->paused = paused;
    info->note = g_strdup(note);
    info->generation = GPOINTER_TO_INT(user_data);
    g_idle_add(on_progress_idle, info);
}

static gboolean on_finished_idle(gpointer data) {
    FinishedInfo *info = data;
    if (info->generation == app.crawl_generation) {
        set_status("%s - %d pages cached", info->reason, info->cached);
    }
    g_free(info->reason);
    g_free(info);
    return G_SOURCE_REMOVE;
}

static void crawler_finished(const gchar *reason, gint cached, gpointer user_data) {
    FinishedInfo *info = g_new0(FinishedInfo, 1);
    info->reason = g_strdup(reason);
    info->cached = cached;
    info->generation = GPOINTER_TO_INT(user_data);
    g_idle_add(on_finished_idle, info);
}

/* Preflight, seed-URL selection, fresh SiteCrawler spawn. */
static void start_crawl_now(gboolean require_wifi) {
    if (site_crawler_is_running(app.crawler)) {
        set_status("Caching is already running");
        return;
    }
    if (!site_has_internet()) {
        set_status("No internet connection");
        return;
    }
    if (app.crawler != NULL) {
        site_crawler_unref(app.crawler);
        app.crawler = NULL;
    }
    /* The crawler rejects non-STI seeds: on an external page fall back to the
     * last STI page (or the home page) instead of silently crawling nothing. */
    const gchar *current = app.web_view != NULL ? webkit_web_view_get_uri(app.web_view) : NULL;
    gchar *start_url;
    if (site_crawler_url_allowed(current)) {
        start_url = g_strdup(current);
    } else if (site_crawler_url_allowed(app.last_sti_uri)) {
        start_url = g_strdup(app.last_sti_uri);
    } else {
        start_url = g_strdup(HOME_URL);
    }
    WebKitSettings *web_settings = webkit_web_view_get_settings(app.web_view);
    const gchar *user_agent = webkit_settings_get_user_agent(web_settings);

    debug_log_d("begin crawl seed=%s (current %s) requireWifi=%d", start_url,
                current != NULL ? current : "(none)", require_wifi);
    debug_log_d("settings: cache-first=%d data-saver=%d wifi-only=%d auto-crawl=%d limit=%dMB",
                settings_get_bool("cache_first", FALSE),
                settings_get_bool("block_images", FALSE),
                settings_get_bool("wifi_only", TRUE),
                auto_crawl_enabled(),
                settings_get_int("cache_limit_mb", 500));
    debug_log_d("store before crawl: %d entries, %" G_GINT64_FORMAT " MB",
                offline_store_count(app.store),
                offline_store_bytes(app.store) / (1024 * 1024));

    app.crawl_generation++;
    SiteCrawlerListener listener = {
        .on_progress = crawler_progress,
        .on_finished = crawler_finished,
        .user_data = GINT_TO_POINTER(app.crawl_generation),
    };
    app.crawler = site_crawler_new(app.store, start_url, user_agent != NULL ? user_agent : "",
                                   crawler_cookie_provider, NULL, require_wifi, &listener);
    g_free(start_url);
    site_crawler_start(app.crawler);
    set_status("Caching site...");
}

static void on_menu_cache_site(GtkMenuItem *item, gpointer data) {
    request_cookies_then_start_crawl(settings_get_bool("wifi_only", TRUE));
}

static void on_menu_stop_caching(GtkMenuItem *item, gpointer data) {
    if (app.crawler != NULL && site_crawler_is_running(app.crawler)) {
        site_crawler_stop(app.crawler);
        set_status("Stopping...");
    } else {
        set_status("Caching is not running");
    }
}

static void on_menu_refresh(GtkMenuItem *item, gpointer data) {
    if (app.web_view != NULL) {
        webkit_web_view_reload(app.web_view);
    }
}

/* ------------------------------------------------------------ check items */

static void on_menu_cache_first(GtkCheckMenuItem *item, gpointer data) {
    if (app.syncing_menu) {
        return;
    }
    gboolean value = gtk_check_menu_item_get_active(item);
    settings_set_bool("cache_first", value);
    apply_web_settings();
    set_status(value ? "Cache-first mode" : "Network-first mode");
}

static void on_menu_data_saver(GtkCheckMenuItem *item, gpointer data) {
    if (app.syncing_menu) {
        return;
    }
    gboolean value = gtk_check_menu_item_get_active(item);
    settings_set_bool("block_images", value);
    apply_web_settings();
    webkit_web_view_reload(app.web_view);
    set_status(value ? "Data saver on - images blocked" : "Data saver off");
}

static void on_menu_auto_crawl(GtkCheckMenuItem *item, gpointer data) {
    if (app.syncing_menu) {
        return;
    }
    gboolean value = gtk_check_menu_item_get_active(item);
    settings_set_bool("auto_crawl", value);
    set_status(value ? "Auto-crawl enabled" : "Auto-crawl disabled");
    if (value && !site_crawler_is_running(app.crawler)) {
        /* Turning it on means "start caching now", not "next launch". */
        request_cookies_then_start_crawl(settings_get_bool("wifi_only", TRUE));
    }
}

static void on_menu_wifi_only(GtkCheckMenuItem *item, gpointer data) {
    if (app.syncing_menu) {
        return;
    }
    gboolean value = gtk_check_menu_item_get_active(item);
    settings_set_bool("wifi_only", value);
    set_status(value ? "Caching only on Wi-Fi" : "Caching on any connection");
}

typedef struct {
    OfflineStore *store;
    gchar *key;
} DeleteJob;

typedef struct {
    gint64 freed;
} DeleteResult;

static gboolean match_cache_key(const gchar *url, const gchar *mime, gpointer user_data) {
    return g_strcmp0(cache_key_for(url, mime), (const gchar *)user_data) == 0;
}

static gboolean report_delete_result(gpointer data) {
    DeleteResult *result = data;
    gchar *size = format_size(result->freed);
    set_status("Freed %s", size);
    g_free(size);
    g_free(result);
    return G_SOURCE_REMOVE;
}

/* Runs off the main thread: scanning the index and unlinking payloads must
 * not freeze the UI. */
static gpointer delete_matching_worker(gpointer data) {
    DeleteJob *job = data;
    gint64 freed = offline_store_remove_matching(job->store, match_cache_key, job->key);
    DeleteResult *result = g_new0(DeleteResult, 1);
    result->freed = freed;
    g_idle_add(report_delete_result, result);
    offline_store_free(job->store);
    g_free(job->key);
    g_free(job);
    return NULL;
}

static void delete_cached_key(const gchar *key) {
    if (app.store == NULL) {
        return;
    }
    /* The worker holds its own store reference: the window may close first. */
    DeleteJob *job = g_new0(DeleteJob, 1);
    job->store = offline_store_ref(app.store);
    job->key = g_strdup(key);
    g_thread_unref(g_thread_new("cache-delete", delete_matching_worker, job));
}

static void on_menu_cache_item(GtkCheckMenuItem *item, gpointer data) {
    if (app.syncing_menu) {
        return;
    }
    const CacheItem *cache_item = data;
    gboolean value = gtk_check_menu_item_get_active(item);
    settings_set_bool(cache_item->key, value);
    if (app.crawler != NULL) {
        site_crawler_prune_queue(app.crawler); /* drop queued URLs of a disabled type */
    }
    if (!value) {
        gint64 stored = stored_bytes_for_key(cache_item->key);
        if (stored > 0) {
            gchar *size = format_size(stored);
            GtkWidget *dialog = gtk_message_dialog_new(GTK_WINDOW(app.window),
                GTK_DIALOG_MODAL | GTK_DIALOG_DESTROY_WITH_PARENT,
                GTK_MESSAGE_QUESTION, GTK_BUTTONS_NONE,
                "Delete the cached %s (%s) now?", cache_item->label, size);
            gtk_window_set_title(GTK_WINDOW(dialog), cache_item->label);
            gtk_dialog_add_button(GTK_DIALOG(dialog), "_Keep", GTK_RESPONSE_CANCEL);
            gtk_dialog_add_button(GTK_DIALOG(dialog), "_Delete", GTK_RESPONSE_ACCEPT);
            gint response = gtk_dialog_run(GTK_DIALOG(dialog));
            gtk_widget_destroy(dialog);
            g_free(size);
            if (response == GTK_RESPONSE_ACCEPT) {
                delete_cached_key(cache_item->key);
                return; /* the worker reports the freed size */
            }
        }
    }
    set_status("%s: %s", cache_item->label, value ? "cached" : "skipped");
}

static void on_menu_debug_logging(GtkCheckMenuItem *item, gpointer data) {
    if (app.syncing_menu) {
        return;
    }
    gboolean value = gtk_check_menu_item_get_active(item);
    settings_set_bool("debug_log", value);
    debug_log_set_enabled(value);
    debug_log_d("debug logging %s", value ? "enabled" : "disabled");
}

/* ---------------------------------------------------------------- dialogs */

static void on_cache_limit_changed(GtkRange *range, gpointer data) {
    GtkLabel *label = GTK_LABEL(data);
    gchar *text = format_mb((gint)gtk_range_get_value(range));
    gtk_label_set_text(label, text);
    g_free(text);
}

static void show_cache_limit_dialog(void) {
    GtkWidget *dialog = gtk_dialog_new_with_buttons("Cache limit", GTK_WINDOW(app.window),
        GTK_DIALOG_MODAL | GTK_DIALOG_DESTROY_WITH_PARENT,
        "_Cancel", GTK_RESPONSE_CANCEL, "_OK", GTK_RESPONSE_OK, NULL);
    GtkWidget *content = gtk_dialog_get_content_area(GTK_DIALOG(dialog));

    gint current_mb = CLAMP(settings_get_int("cache_limit_mb", 500), 100, 8000);
    gchar *label_text = format_mb(current_mb);
    GtkWidget *label = gtk_label_new(label_text);
    g_free(label_text);
    gtk_widget_set_halign(label, GTK_ALIGN_START);

    GtkWidget *scale = gtk_scale_new_with_range(GTK_ORIENTATION_HORIZONTAL, 100, 8000, 100);
    gtk_scale_set_draw_value(GTK_SCALE(scale), FALSE);
    gtk_range_set_value(GTK_RANGE(scale), current_mb);
    gtk_widget_set_size_request(scale, 340, -1);
    g_signal_connect(scale, "value-changed", G_CALLBACK(on_cache_limit_changed), label);

    gtk_box_pack_start(GTK_BOX(content), label, FALSE, FALSE, 10);
    gtk_box_pack_start(GTK_BOX(content), scale, FALSE, FALSE, 10);
    gtk_widget_show_all(dialog);
    if (gtk_dialog_run(GTK_DIALOG(dialog)) == GTK_RESPONSE_OK) {
        gint mb = (gint)gtk_range_get_value(GTK_RANGE(scale));
        settings_set_int("cache_limit_mb", mb);
        offline_store_set_limit(app.store, (gint64)mb * 1024 * 1024);
        set_status("Cache limit: %d MB", mb);
    }
    gtk_widget_destroy(dialog);
}

static void on_menu_cache_limit(GtkMenuItem *item, gpointer data) {
    show_cache_limit_dialog();
}

typedef struct {
    OfflineStore *store;
} ClearJob;

static gboolean report_clear_done(gpointer data) {
    set_status("Cache cleared");
    return G_SOURCE_REMOVE;
}

/* Runs off the main thread: unlinking every payload must not freeze the UI
 * (same reason as delete_matching_worker). */
static gpointer clear_store_worker(gpointer data) {
    ClearJob *job = data;
    offline_store_clear(job->store);
    g_idle_add(report_clear_done, NULL);
    offline_store_free(job->store);
    g_free(job);
    return NULL;
}

static void on_menu_clear_cache(GtkMenuItem *item, gpointer data) {
    if (app.store != NULL) {
        ClearJob *job = g_new0(ClearJob, 1);
        job->store = offline_store_ref(app.store);
        g_thread_unref(g_thread_new("cache-clear", clear_store_worker, job));
        set_status("Clearing cache...");
    }
    if (app.context != NULL) {
        webkit_web_context_clear_cache(app.context);
    }
    if (app.data_manager != NULL) {
        webkit_website_data_manager_clear(app.data_manager,
            WEBKIT_WEBSITE_DATA_DISK_CACHE | WEBKIT_WEBSITE_DATA_MEMORY_CACHE,
            0, NULL, NULL, NULL);
    }
    if (app.web_view != NULL) {
        webkit_web_view_reload(app.web_view);
    }
}

static gchar *build_debug_text(void) {
    GString *out = g_string_new(NULL);
    gchar *dump = debug_log_dump();
    if (*dump == '\0') {
        g_string_append(out, "(no log entries yet)\n");
    } else {
        g_string_append(out, dump);
    }
    g_free(dump);
    g_string_append(out, "\n--- state ---\n");
    g_string_append_printf(out, "offline entries: %d\n", offline_store_count(app.store));
    g_string_append_printf(out, "offline bytes: %" G_GINT64_FORMAT "\n",
                           offline_store_bytes(app.store));
    g_string_append_printf(out, "offline limit: %" G_GINT64_FORMAT " MB\n",
                           offline_store_limit(app.store) / (1024 * 1024));
    g_string_append_printf(out, "crawler running: %s\n",
                           site_crawler_is_running(app.crawler) ? "true" : "false");
    g_string_append_printf(out, "debug logging: %s\n",
                           debug_log_is_enabled() ? "true" : "false");
    g_string_append(out, "\n--- settings ---\n");
    g_string_append_printf(out, "cache-first: %s\n",
                           settings_get_bool("cache_first", FALSE) ? "true" : "false");
    g_string_append_printf(out, "data saver: %s\n",
                           settings_get_bool("block_images", FALSE) ? "true" : "false");
    g_string_append_printf(out, "wifi only: %s\n",
                           settings_get_bool("wifi_only", TRUE) ? "true" : "false");
    g_string_append_printf(out, "auto-crawl: %s\n",
                           auto_crawl_enabled() ? "true" : "false");
    g_string_append_printf(out, "cache limit: %d MB\n",
                           settings_get_int("cache_limit_mb", 500));
    for (guint i = 0; i < CACHE_ITEM_COUNT; i++) {
        const gchar *key = CACHE_ITEMS[i].key;
        g_string_append_printf(out, "%s: %s\n", CACHE_ITEMS[i].label,
            settings_get_bool(key, site_crawler_default_for(key)) ? "true" : "false");
    }
    g_string_append_printf(out, "settings file: %s\n", settings_file_path());
    return g_string_free(out, FALSE);
}

static void save_debug_log(GtkTextBuffer *buffer) {
    GtkWidget *chooser = gtk_file_chooser_dialog_new("Save debug log",
        GTK_WINDOW(app.window), GTK_FILE_CHOOSER_ACTION_SAVE,
        "_Cancel", GTK_RESPONSE_CANCEL, "_Save", GTK_RESPONSE_ACCEPT, NULL);
    gtk_file_chooser_set_do_overwrite_confirmation(GTK_FILE_CHOOSER(chooser), TRUE);
    gtk_file_chooser_set_current_name(GTK_FILE_CHOOSER(chooser), "debug-log.txt");
    const gchar *downloads = g_get_user_special_dir(G_USER_DIRECTORY_DOWNLOAD);
    gtk_file_chooser_set_current_folder(GTK_FILE_CHOOSER(chooser),
                                       downloads != NULL ? downloads : g_get_home_dir());
    if (gtk_dialog_run(GTK_DIALOG(chooser)) == GTK_RESPONSE_ACCEPT) {
        gchar *filename = gtk_file_chooser_get_filename(GTK_FILE_CHOOSER(chooser));
        GtkTextIter start, end;
        gtk_text_buffer_get_bounds(buffer, &start, &end);
        gchar *text = gtk_text_buffer_get_text(buffer, &start, &end, FALSE);
        GError *error = NULL;
        if (filename == NULL) {
            set_status("Save failed: no file selected");
        } else if (g_file_set_contents(filename, text, -1, &error)) {
            set_status("Saved: %s", filename);
        } else {
            set_status("Save failed: %s", error->message);
            g_error_free(error);
        }
        g_free(text);
        g_free(filename);
    }
    gtk_widget_destroy(chooser);
}

static void show_debug_log_dialog(void) {
    GtkWidget *dialog = gtk_dialog_new_with_buttons("Debug log", GTK_WINDOW(app.window),
        GTK_DIALOG_MODAL | GTK_DIALOG_DESTROY_WITH_PARENT,
        "_Close", GTK_RESPONSE_CLOSE, "_Save", GTK_RESPONSE_ACCEPT, NULL);
    gtk_window_set_default_size(GTK_WINDOW(dialog), 760, 560);
    GtkWidget *content = gtk_dialog_get_content_area(GTK_DIALOG(dialog));
    GtkWidget *scrolled = gtk_scrolled_window_new(NULL, NULL);
    GtkWidget *view = gtk_text_view_new();
    gtk_text_view_set_editable(GTK_TEXT_VIEW(view), FALSE);
    gtk_text_view_set_monospace(GTK_TEXT_VIEW(view), TRUE);
    gtk_text_view_set_wrap_mode(GTK_TEXT_VIEW(view), GTK_WRAP_NONE);
    gchar *text = build_debug_text();
    gtk_text_buffer_set_text(gtk_text_view_get_buffer(GTK_TEXT_VIEW(view)), text, -1);
    g_free(text);
    gtk_container_add(GTK_CONTAINER(scrolled), view);
    gtk_box_pack_start(GTK_BOX(content), scrolled, TRUE, TRUE, 0);
    gtk_widget_show_all(dialog);
    for (;;) {
        gint response = gtk_dialog_run(GTK_DIALOG(dialog));
        if (response != GTK_RESPONSE_ACCEPT) {
            break;
        }
        save_debug_log(gtk_text_view_get_buffer(GTK_TEXT_VIEW(view)));
    }
    gtk_widget_destroy(dialog);
}

static void on_menu_debug_log(GtkMenuItem *item, gpointer data) {
    show_debug_log_dialog();
}

/* ------------------------------------------------------------------ menu */

static GtkWidget *add_menu_item(GtkWidget *menu, const gchar *label,
                                GCallback callback) {
    GtkWidget *item = gtk_menu_item_new_with_label(label);
    if (callback != NULL) {
        g_signal_connect(item, "activate", callback, NULL);
    }
    gtk_menu_shell_append(GTK_MENU_SHELL(menu), item);
    return item;
}

static GtkWidget *add_check_item(GtkWidget *menu, const gchar *label,
                                 gboolean active, GCallback callback,
                                 gpointer data) {
    GtkWidget *item = gtk_check_menu_item_new_with_label(label);
    gtk_check_menu_item_set_active(GTK_CHECK_MENU_ITEM(item), active);
    if (callback != NULL) {
        g_signal_connect(item, "toggled", callback, data);
    }
    gtk_menu_shell_append(GTK_MENU_SHELL(menu), item);
    return item;
}

static void build_menu(void) {
    app.menu = gtk_menu_new();

    add_menu_item(app.menu, "Refresh", G_CALLBACK(on_menu_refresh));
    gtk_menu_shell_append(GTK_MENU_SHELL(app.menu), gtk_separator_menu_item_new());
    add_menu_item(app.menu, "Cache site", G_CALLBACK(on_menu_cache_site));
    app.stop_item = add_menu_item(app.menu, "Stop caching",
                                  G_CALLBACK(on_menu_stop_caching));
    gtk_menu_shell_append(GTK_MENU_SHELL(app.menu), gtk_separator_menu_item_new());

    app.check_cache_first = GTK_CHECK_MENU_ITEM(add_check_item(app.menu,
        "Cache-first", settings_get_bool("cache_first", FALSE),
        G_CALLBACK(on_menu_cache_first), NULL));
    app.check_data_saver = GTK_CHECK_MENU_ITEM(add_check_item(app.menu,
        "Data saver", settings_get_bool("block_images", FALSE),
        G_CALLBACK(on_menu_data_saver), NULL));
    app.check_auto_crawl = GTK_CHECK_MENU_ITEM(add_check_item(app.menu,
        "Auto-crawl", auto_crawl_enabled(),
        G_CALLBACK(on_menu_auto_crawl), NULL));
    app.check_wifi_only = GTK_CHECK_MENU_ITEM(add_check_item(app.menu,
        "Wi-Fi Cache only", settings_get_bool("wifi_only", TRUE),
        G_CALLBACK(on_menu_wifi_only), NULL));

    GtkWidget *cache_root = gtk_menu_item_new_with_label("What to cache");
    GtkWidget *cache_menu = gtk_menu_new();
    for (guint i = 0; i < CACHE_ITEM_COUNT; i++) {
        const gchar *key = CACHE_ITEMS[i].key;
        app.check_cache_items[i] = GTK_CHECK_MENU_ITEM(add_check_item(cache_menu,
            CACHE_ITEMS[i].label,
            settings_get_bool(key, site_crawler_default_for(key)),
            G_CALLBACK(on_menu_cache_item), (gpointer)&CACHE_ITEMS[i]));
    }
    gtk_menu_item_set_submenu(GTK_MENU_ITEM(cache_root), cache_menu);
    gtk_menu_shell_append(GTK_MENU_SHELL(app.menu), cache_root);

    gtk_menu_shell_append(GTK_MENU_SHELL(app.menu), gtk_separator_menu_item_new());
    add_menu_item(app.menu, "Cache limit...", G_CALLBACK(on_menu_cache_limit));
    add_menu_item(app.menu, "Clear cache", G_CALLBACK(on_menu_clear_cache));
    gtk_menu_shell_append(GTK_MENU_SHELL(app.menu), gtk_separator_menu_item_new());
    app.check_debug = GTK_CHECK_MENU_ITEM(add_check_item(app.menu,
        "Debug logging", settings_get_bool("debug_log", FALSE),
        G_CALLBACK(on_menu_debug_logging), NULL));
    add_menu_item(app.menu, "Debug log...", G_CALLBACK(on_menu_debug_log));

    g_signal_connect(app.menu, "show", G_CALLBACK(on_menu_show), NULL);
    gtk_widget_show_all(app.menu);
}

/* --------------------------------------------------------------- webview */

/* Internal/offline navigations stay in view; external -> system handler. */
static gboolean on_decide_policy(WebKitWebView *view, WebKitPolicyDecision *decision,
                                 WebKitPolicyDecisionType type, gpointer user_data) {
    if (type != WEBKIT_POLICY_DECISION_TYPE_NAVIGATION_ACTION &&
        type != WEBKIT_POLICY_DECISION_TYPE_NEW_WINDOW_ACTION) {
        return FALSE;
    }
    WebKitNavigationPolicyDecision *nav = WEBKIT_NAVIGATION_POLICY_DECISION(decision);
    WebKitNavigationAction *action =
        webkit_navigation_policy_decision_get_navigation_action(nav);
    WebKitURIRequest *request = webkit_navigation_action_get_request(action);
    const gchar *uri = webkit_uri_request_get_uri(request);

    if (is_offline_render_uri(uri)) {
        return FALSE; /* our own offline copy: load it in this view */
    }
    if (is_internal_uri(uri)) {
        return FALSE; /* default handling: load in this view */
    }
    open_external(uri);
    webkit_policy_decision_ignore(decision);
    return TRUE;
}

/* target="_blank" / window.open(): keep the flow in the same view so the
 * session stays in one cookie jar. WebKit wants a real WebKitWebView for the
 * popup (about:blank included), so a hidden related view is returned and
 * folded into the main view as soon as it navigates. */
static void destroy_popup(void) {
    if (app.popup == NULL) {
        return;
    }
    WebKitWebView *popup = app.popup;
    app.popup = NULL;
    GtkWidget *toplevel = gtk_widget_get_toplevel(GTK_WIDGET(popup));
    if (toplevel != NULL && GTK_IS_WINDOW(toplevel)) {
        gtk_widget_destroy(toplevel);
    } else {
        gtk_widget_destroy(GTK_WIDGET(popup));
    }
}

static gboolean destroy_popup_idle(gpointer data) {
    destroy_popup();
    return G_SOURCE_REMOVE;
}

static void fold_popup_uri(const gchar *uri) {
    if (app.popup == NULL || uri == NULL || g_strcmp0(uri, "about:blank") == 0) {
        return;
    }
    app.popup_folding = TRUE;
    if (app.web_view != NULL) {
        if (is_internal_uri(uri)) {
            webkit_web_view_load_uri(app.web_view, uri);
        } else {
            open_external(uri);
        }
    }
    g_idle_add(destroy_popup_idle, NULL);
}

static gboolean on_popup_decide_policy(WebKitWebView *popup, WebKitPolicyDecision *decision,
                                       WebKitPolicyDecisionType type, gpointer user_data) {
    if (type != WEBKIT_POLICY_DECISION_TYPE_NAVIGATION_ACTION
        && type != WEBKIT_POLICY_DECISION_TYPE_NEW_WINDOW_ACTION) {
        return FALSE;
    }
    WebKitNavigationPolicyDecision *nav = WEBKIT_NAVIGATION_POLICY_DECISION(decision);
    WebKitNavigationAction *action =
        webkit_navigation_policy_decision_get_navigation_action(nav);
    const gchar *uri = webkit_uri_request_get_uri(
        webkit_navigation_action_get_request(action));
    if (uri == NULL || g_strcmp0(uri, "about:blank") == 0) {
        return FALSE;
    }
    fold_popup_uri(uri);
    webkit_policy_decision_ignore(decision);
    return TRUE;
}

static void on_popup_load_changed(WebKitWebView *popup, WebKitLoadEvent event,
                                  gpointer user_data) {
    if (app.popup_folding) {
        return;
    }
    if (event == WEBKIT_LOAD_COMMITTED || event == WEBKIT_LOAD_FINISHED) {
        fold_popup_uri(webkit_web_view_get_uri(popup));
    }
}

static void on_popup_map(GtkWidget *widget, gpointer user_data) {
    /* The popup only exists to keep window.open() alive; never show it. */
    GtkWidget *toplevel = gtk_widget_get_toplevel(widget);
    if (toplevel != NULL && GTK_IS_WINDOW(toplevel)) {
        gtk_widget_hide(toplevel);
    }
}

static void on_popup_destroy(GtkWidget *widget, gpointer user_data) {
    if (app.popup == WEBKIT_WEB_VIEW(widget)) {
        app.popup = NULL;
    }
}

static GtkWidget *on_create(WebKitWebView *view, WebKitNavigationAction *action,
                            gpointer user_data) {
    destroy_popup();
    app.popup_folding = FALSE;
    WebKitWebView *popup = WEBKIT_WEB_VIEW(webkit_web_view_new_with_related_view(view));
    if (popup == NULL) {
        /* Returning NULL cancels the new window instead of crashing. */
        debug_log_w("could not create the popup web view");
        return NULL;
    }
    app.popup = popup;
    g_signal_connect(popup, "decide-policy", G_CALLBACK(on_popup_decide_policy), NULL);
    g_signal_connect(popup, "load-changed", G_CALLBACK(on_popup_load_changed), NULL);
    g_signal_connect(popup, "map", G_CALLBACK(on_popup_map), NULL);
    g_signal_connect(popup, "destroy", G_CALLBACK(on_popup_destroy), NULL);
    return GTK_WIDGET(popup);
}

/* Best-effort offline serving: WebKitGTK 4.1 cannot intercept arbitrary
 * requests, so a failed main-frame load falls back to the cached copy
 * rendered through a temp file:// document. */
static gboolean try_offline_fallback(const gchar *failing_uri) {
    if (failing_uri == NULL || app.store == NULL || app.offline_render_dir == NULL) {
        return FALSE;
    }
    if (!g_str_has_prefix(failing_uri, "http://")
        && !g_str_has_prefix(failing_uri, "https://")) {
        return FALSE;
    }
    if (g_strcmp0(app.offline_fallback_uri, failing_uri) == 0) {
        return FALSE; /* already tried this one */
    }
    gchar *mime = offline_store_mime_of(app.store, failing_uri);
    gboolean usable = mime != NULL
                      && (strstr(mime, "html") != NULL || strstr(mime, "xml") != NULL);
    g_free(mime);
    if (!usable) {
        return FALSE;
    }
    GBytes *data = offline_store_read(app.store, failing_uri);
    if (data == NULL) {
        return FALSE;
    }
    gsize length = 0;
    const gchar *bytes = g_bytes_get_data(data, &length);
    g_mkdir_with_parents(app.offline_render_dir, 0700);
    gchar *path = g_build_filename(app.offline_render_dir, "offline-page.html", NULL);
    GError *error = NULL;
    gboolean written = g_file_set_contents(path, bytes != NULL ? bytes : "",
                                          (gssize)length, &error);
    if (!written) {
        if (error != NULL) {
            debug_log_w("offline render failed: %s", error->message);
            g_error_free(error);
        }
        g_bytes_unref(data);
        g_free(path);
        return FALSE;
    }
    g_bytes_unref(data);
    gchar *file_uri = g_filename_to_uri(path, NULL, NULL);
    g_free(path);
    if (file_uri == NULL) {
        return FALSE;
    }
    g_free(app.offline_fallback_uri);
    app.offline_fallback_uri = g_strdup(failing_uri);
    debug_log_d("offline fallback for %s", failing_uri);
    webkit_web_view_load_uri(app.web_view, file_uri);
    g_free(file_uri);
    return TRUE;
}

static gboolean is_cancelled_error(const GError *error) {
    if (error == NULL) {
        return FALSE;
    }
    if (error->domain == WEBKIT_NETWORK_ERROR
        && error->code == WEBKIT_NETWORK_ERROR_CANCELLED) {
        return TRUE;
    }
    return g_error_matches(error, G_IO_ERROR, G_IO_ERROR_CANCELLED);
}

/* Load failure -> cached copy, else offline bar. */
static gboolean on_load_failed(WebKitWebView *view, WebKitLoadEvent load_event,
                               gchar *failing_uri, GError *error, gpointer user_data) {
    debug_log_w("load failed: %s (%s)", failing_uri != NULL ? failing_uri : "",
                error != NULL ? error->message : "?");
    if (is_cancelled_error(error)) {
        /* A cancelled load is not an offline situation: no fallback, no bar. */
        return FALSE;
    }
    if (try_offline_fallback(failing_uri)) {
        if (app.offline_bar != NULL) {
            gtk_widget_hide(app.offline_bar);
        }
        return TRUE;
    }
    if (app.offline_bar != NULL) {
        gtk_widget_show_all(app.offline_bar);
    }
    return TRUE; /* suppress the default error page */
}

/* ------------------------------------------------------ page theme follow */

/* eLMS pages come in light and dark variants. The page background is sampled
 * in the WebView (after every main-frame load and whenever the page reports a
 * change) and the GTK chrome follows it: the toolkit dark theme plus explicit
 * toolbar/status colors. The same probe keeps the document scrollbars in the
 * matching theme (style element 'stielms-scrollbar', identical CSS to the
 * Windows app) so a theme switch does not leave light scrollbars behind.
 * The last applied value is cached so an unchanged theme does not touch GTK
 * again. */
static const gchar PAGE_THEME_SCRIPT[] =
    "(function(){var el=document.body||document.documentElement;"
    "if(!el)return 'light';"
    "var c=getComputedStyle(el).backgroundColor;var m=c.match(/\\d+/g);"
    "var theme='light';"
    "if(m){var lum=(0.299*m[0]+0.587*m[1]+0.114*m[2])/255;theme=lum<0.5?'dark':'light';}"
    "var id='stielms-scrollbar',s=document.getElementById(id);"
    "if(theme==='dark'){"
    "if(!s){s=document.createElement('style');s.id=id;"
    "(document.head||document.documentElement).appendChild(s);}"
    "var css='::-webkit-scrollbar{width:12px!important;height:12px!important}'"
    "+'::-webkit-scrollbar-track{background:#0f0f11!important}'"
    "+'::-webkit-scrollbar-thumb{background:#3c3c42!important;border-radius:6px;"
    "border:2px solid #0f0f11!important}'"
    "+'::-webkit-scrollbar-thumb:hover{background:#55555c!important}'"
    "+'::-webkit-scrollbar-corner{background:#0f0f11!important}';"
    "if(s.textContent!==css)s.textContent=css;"
    "}else if(s){s.parentNode.removeChild(s);}"
    "return theme;})()";

/* Runs in every top-level document at document-start (see on_activate). eLMS
 * flips its theme with JavaScript (`javascript:void(0)`), so no navigation
 * fires and the load-finished probe alone would miss it. The observer attaches
 * to `document` itself because documentElement can still be NULL at
 * document-start; it debounces 150 ms, computes the same background luminance
 * and only posts to the native side when the result changed. The host then
 * runs PAGE_THEME_SCRIPT, so chrome and scrollbar logic stay in one place. */
static const gchar THEME_WATCH_SCRIPT[] =
    "(function(){if(window.__stielmsThemeWatch)return;window.__stielmsThemeWatch=true;"
    "var last=null,pending=false;"
    "function check(){pending=false;"
    "var el=document.body||document.documentElement;if(!el)return;"
    "var m=getComputedStyle(el).backgroundColor.match(/\\d+/g);"
    "var theme='light';"
    "if(m){var lum=(0.299*m[0]+0.587*m[1]+0.114*m[2])/255;theme=lum<0.5?'dark':'light';}"
    "if(theme===last)return;last=theme;"
    "try{window.webkit.messageHandlers.stielmsTheme.postMessage(theme);}catch(e){}}"
    "function schedule(){if(pending)return;pending=true;setTimeout(check,150);}"
    "try{new MutationObserver(schedule).observe(document,"
    "{subtree:true,childList:true,attributes:true,characterData:true});}catch(e){}"
    "if(document.readyState==='loading'){"
    "document.addEventListener('DOMContentLoaded',schedule);}else{schedule();}})()";

static void apply_chrome_theme(const gchar *theme) {
    if (app.window == NULL || app.chrome_css == NULL || app.toolbar == NULL) {
        return; /* window already destroyed: nothing to recolor */
    }
    gboolean dark = g_strcmp0(theme, "dark") == 0;
    const gchar *name = dark ? "dark" : "light";
    if (g_strcmp0(app.page_theme, name) == 0) {
        return; /* already applied */
    }
    g_free(app.page_theme);
    app.page_theme = g_strdup(name);
    g_object_set(gtk_settings_get_default(),
                 "gtk-application-prefer-dark-theme", dark, NULL);
    const gchar *css = dark
        ? "#elms-toolbar { background-color: #2b2b2b; }"
          "#elms-toolbar * { background-image: none; background-color: #2b2b2b;"
          " color: #f0f0f0; }"
          "#elms-toolbar button { background-image: none; background-color: #3d3d3d;"
          " border-color: #5a5a5a; outline-color: #5a5a5a; box-shadow: none; }"
          "#elms-toolbar button * { background-image: none; background-color: #3d3d3d;"
          " border-color: #5a5a5a; outline-color: #5a5a5a; box-shadow: none; }"
          "#elms-toolbar button:hover * { background-color: #4a4a4a; }"
          "#elms-status { background-color: #2b2b2b; color: #e6e6e6; }"
        : "#elms-toolbar { background-color: #ececec; }"
          "#elms-toolbar * { background-image: none; background-color: #ececec;"
          " color: #202020; }"
          "#elms-toolbar button { background-image: none; background-color: #e0e0e0;"
          " border-color: #b8b8b8; outline-color: #b8b8b8; box-shadow: none; }"
          "#elms-toolbar button * { background-image: none; background-color: #e0e0e0;"
          " border-color: #b8b8b8; outline-color: #b8b8b8; box-shadow: none; }"
          "#elms-toolbar button:hover * { background-color: #d6d6d6; }"
          "#elms-status { background-color: #ececec; color: #202020; }";
    gtk_css_provider_load_from_data(app.chrome_css, css, -1, NULL);
    debug_log_d("page theme: %s", name);
}

static void on_page_theme_evaluated(GObject *source, GAsyncResult *result,
                                    gpointer user_data) {
    GError *error = NULL;
    JSCValue *value = webkit_web_view_evaluate_javascript_finish(
        WEBKIT_WEB_VIEW(source), result, &error);
    if (GPOINTER_TO_INT(user_data) != app.theme_generation) {
        /* The window was destroyed while the probe was in flight: drop it. */
        if (value != NULL) {
            g_object_unref(value);
        }
        if (error != NULL) {
            g_error_free(error);
        }
        return;
    }
    if (error != NULL) {
        debug_log_w("theme check failed: %s", error->message);
        g_error_free(error);
    } else if (value != NULL) {
        gchar *theme = jsc_value_to_string(value);
        if (theme != NULL) {
            g_strstrip(theme);
            if (g_strcmp0(theme, "dark") == 0 || g_strcmp0(theme, "light") == 0) {
                apply_chrome_theme(theme);
            }
            g_free(theme);
        }
    }
    if (value != NULL) {
        g_object_unref(value);
    }
}

/* One probe for both triggers: the load-finished fallback and the page's
 * theme-change message. The generation is captured so a result that arrives
 * after the window is gone is dropped in on_page_theme_evaluated. */
static void probe_page_theme(WebKitWebView *view) {
    if (view == NULL) {
        return;
    }
    webkit_web_view_evaluate_javascript(view, PAGE_THEME_SCRIPT, -1,
                                       NULL, NULL, NULL,
                                       on_page_theme_evaluated,
                                       GINT_TO_POINTER(app.theme_generation));
}

/* The injected watcher saw a luminance change: re-probe right away instead of
 * waiting for the next load. The window may already be gone when a queued
 * message arrives, so do nothing then (same guard as apply_chrome_theme). */
static void on_theme_message(WebKitUserContentManager *manager,
                             WebKitJavascriptResult *js_result, gpointer user_data) {
    if (app.web_view == NULL || app.window == NULL) {
        return;
    }
    JSCValue *value = webkit_javascript_result_get_js_value(js_result);
    if (value == NULL || !jsc_value_is_string(value)) {
        return;
    }
    gchar *theme = jsc_value_to_string(value);
    gboolean known = g_strcmp0(theme, "dark") == 0 || g_strcmp0(theme, "light") == 0;
    if (known) {
        debug_log_d("page theme changed: %s", theme);
    }
    g_free(theme);
    if (!known) {
        return;
    }
    probe_page_theme(app.web_view);
}

/* Post-load: logout/account-switch detection, auto-crawl, throttled cookie refresh, theme probe. */
static void on_load_changed(WebKitWebView *view, WebKitLoadEvent event,
                            gpointer user_data) {
    if (event != WEBKIT_LOAD_FINISHED) {
        return;
    }
    if (app.offline_bar != NULL) {
        gtk_widget_hide(app.offline_bar);
    }
    g_clear_pointer(&app.offline_fallback_uri, g_free);
    const gchar *uri = webkit_web_view_get_uri(view);
    if (site_crawler_url_allowed(uri)) {
        g_free(app.last_sti_uri);
        app.last_sti_uri = g_strdup(uri);
    }

    if (uri != NULL && (strstr(uri, "/log_in") != NULL
                        || strstr(uri, "login.microsoftonline") != NULL)) {
        /* Logged out by the user: the session is gone, caching makes no sense. */
        if (app.crawler != NULL) {
            site_crawler_stop(app.crawler);
        }
        /* A later login in this session may auto-crawl again. */
        app.auto_crawl_started = FALSE;
        set_status("Logged out - caching stopped");
    }
    if (uri != NULL && strstr(uri, "user_dashboard") != NULL) {
        /* Dashboard reached: check whether it is another account. */
        check_account_switch();
    }
    if (!app.auto_crawl_started && uri != NULL && strstr(uri, "user_dashboard") != NULL
        && auto_crawl_enabled()) {
        app.auto_crawl_started = TRUE;
        request_cookies_then_start_crawl(settings_get_bool("wifi_only", TRUE));
    }
    gint64 now = g_get_monotonic_time();
    if (now - app.last_cookie_us >= 30 * G_TIME_SPAN_SECOND) {
        app.last_cookie_us = now;
        refresh_cookies(HOME_URL);
    }
    /* Follow the page's own light/dark background on the app chrome. The
     * injected watcher normally reports changes earlier; this stays as the
     * fallback for documents where no mutation fires. */
    probe_page_theme(view);
}

static void on_retry_clicked(GtkButton *button, gpointer user_data) {
    gtk_widget_hide(app.offline_bar);
    webkit_web_view_reload(app.web_view);
}

static void on_bar_response(GtkInfoBar *bar, gint response_id, gpointer user_data) {
    gtk_widget_hide(GTK_WIDGET(bar));
}

/* -------------------------------------------------------------- downloads */

/* Never overwrite an existing file: "name.ext" -> "name (1).ext". */
static gchar *unique_download_path(const gchar *dir, const gchar *filename) {
    gchar *safe = filename != NULL ? g_path_get_basename(filename) : g_strdup("download");
    if (*safe == '\0' || g_strcmp0(safe, ".") == 0 || g_strcmp0(safe, "..") == 0) {
        g_free(safe);
        safe = g_strdup("download");
    }
    gchar *path = g_build_filename(dir, safe, NULL);
    if (!g_file_test(path, G_FILE_TEST_EXISTS)) {
        g_free(safe);
        return path;
    }
    const gchar *dot = strrchr(safe, '.');
    gboolean has_ext = dot != NULL && dot != safe;
    gchar *stem = has_ext ? g_strndup(safe, (gsize)(dot - safe)) : g_strdup(safe);
    const gchar *ext = has_ext ? dot : "";
    for (guint n = 1; n < 10000; n++) {
        g_free(path);
        gchar *candidate = g_strdup_printf("%s (%u)%s", stem, n, ext);
        path = g_build_filename(dir, candidate, NULL);
        g_free(candidate);
        if (!g_file_test(path, G_FILE_TEST_EXISTS)) {
            break;
        }
    }
    g_free(stem);
    g_free(safe);
    return path;
}

static gboolean on_decide_destination(WebKitDownload *download,
                                      const gchar *suggested_filename,
                                      gpointer user_data) {
    const gchar *downloads = g_get_user_special_dir(G_USER_DIRECTORY_DOWNLOAD);
    gchar *dest = unique_download_path(downloads != NULL ? downloads : g_get_home_dir(),
                                       suggested_filename);
    webkit_download_set_destination(download, dest);
    g_free(dest);
    return TRUE;
}

static void on_download_finished(WebKitDownload *download, gpointer user_data) {
    const gchar *dest = webkit_download_get_destination(download);
    set_status("Downloaded: %s", dest != NULL ? dest : "(unknown)");
}

static void on_download_failed(WebKitDownload *download, GError *error,
                               gpointer user_data) {
    set_status("Download failed: %s", error != NULL ? error->message : "unknown error");
}

static void on_download_started(WebKitWebContext *context, WebKitDownload *download,
                                gpointer user_data) {
    webkit_download_set_allow_overwrite(download, FALSE);
    g_signal_connect(download, "decide-destination",
                     G_CALLBACK(on_decide_destination), NULL);
    g_signal_connect(download, "finished", G_CALLBACK(on_download_finished), NULL);
    g_signal_connect(download, "failed", G_CALLBACK(on_download_failed), NULL);
}

/* The web engine runs in a separate WebKit web process that can crash or be
 * killed by the OOM killer. Report it with guidance and offer a reload (which
 * restarts the process) instead of leaving a silently dead view. */
static gboolean engine_dialog_active;

/* WebKit crash/OOM -> modal with reload option. */
static void on_web_process_terminated(WebKitWebView *view,
                                      WebKitWebProcessTerminationReason reason,
                                      gpointer user_data) {
    if (app.window == NULL || gtk_widget_in_destruction(app.window)
        || engine_dialog_active) {
        return;
    }
    const gchar *what = reason == WEBKIT_WEB_PROCESS_EXCEEDED_MEMORY_LIMIT
                            ? "ran out of memory" : "crashed";
    const gchar *hint = reason == WEBKIT_WEB_PROCESS_EXCEEDED_MEMORY_LIMIT
        ? "Close other applications to free memory, then Reload. The app never "
          "installs software itself."
        : "Reload restarts it. If this keeps happening, check that the WebKitGTK "
          "package (libwebkit2gtk-4.1-0) is correctly installed - the app never "
          "installs software itself.";
    debug_log_w("web process terminated: %s", what);
    engine_dialog_active = TRUE;
    GtkWidget *parent = app.window;
    GtkWidget *dialog = gtk_message_dialog_new(GTK_WINDOW(parent),
        GTK_DIALOG_MODAL | GTK_DIALOG_DESTROY_WITH_PARENT,
        GTK_MESSAGE_ERROR, GTK_BUTTONS_NONE,
        "The web engine stopped (%s)", what);
    gtk_message_dialog_format_secondary_text(GTK_MESSAGE_DIALOG(dialog), "%s", hint);
    gtk_dialog_add_button(GTK_DIALOG(dialog), "_Close", GTK_RESPONSE_CLOSE);
    gtk_dialog_add_button(GTK_DIALOG(dialog), "_Reload", GTK_RESPONSE_ACCEPT);
    gint response = gtk_dialog_run(GTK_DIALOG(dialog));
    if (app.window == parent) {
        gtk_widget_destroy(dialog);
        if (response == GTK_RESPONSE_ACCEPT && app.web_view != NULL) {
            webkit_web_view_reload(app.web_view);
        }
    }
    engine_dialog_active = FALSE;
}

/* --------------------------------------------------------------- activate */

static void on_window_destroy(GtkWidget *widget, gpointer data) {
    /* Widgets are gone: drop the pointers so pending idle callbacks and
     * async cookie fetches do not touch freed objects. */
    destroy_popup();
    app.window = NULL;
    app.web_view = NULL;
    app.status_label = NULL;
    app.offline_bar = NULL;
    app.toolbar = NULL;
    if (app.chrome_css != NULL) {
        gtk_style_context_remove_provider_for_screen(gdk_screen_get_default(),
            GTK_STYLE_PROVIDER(app.chrome_css));
        g_clear_object(&app.chrome_css);
    }
    g_clear_pointer(&app.page_theme, g_free);
    app.theme_generation++;
    app.menu = NULL;
    app.menu_button = NULL;
    app.stop_item = NULL;
    app.check_cache_first = NULL;
    app.check_data_saver = NULL;
    app.check_auto_crawl = NULL;
    app.check_wifi_only = NULL;
    app.check_debug = NULL;
    for (guint i = 0; i < CACHE_ITEM_COUNT; i++) {
        app.check_cache_items[i] = NULL;
    }
    if (app.crawler != NULL) {
        site_crawler_stop(app.crawler);
        site_crawler_unref(app.crawler);
        app.crawler = NULL;
    }
    /* The crawl workers hold their own store reference, so this only drops
     * the UI's reference; the store dies with the last worker. */
    if (app.store != NULL) {
        offline_store_free(app.store);
        app.store = NULL;
    }
    g_clear_pointer(&app.offline_render_dir, g_free);
    g_clear_pointer(&app.offline_fallback_uri, g_free);
    g_clear_pointer(&app.last_sti_uri, g_free);
    g_mutex_lock(&app.cookie_lock);
    g_list_free_full(app.cookies, (GDestroyNotify)soup_cookie_free);
    app.cookies = NULL;
    g_mutex_unlock(&app.cookie_lock);
    g_clear_object(&app.context);
    g_clear_object(&app.data_manager);
}

/* The engine comes from the package dependency: the app never installs it.
 * When it cannot be created at all, say what to do and quit instead of
 * dereferencing NULL later. No window exists yet, so the dialog has none. */
static void report_engine_unavailable(void) {
    GtkWidget *dialog = gtk_message_dialog_new(NULL, GTK_DIALOG_MODAL,
        GTK_MESSAGE_ERROR, GTK_BUTTONS_CLOSE,
        "The web engine (WebKitGTK) could not be created");
    gtk_message_dialog_format_secondary_text(GTK_MESSAGE_DIALOG(dialog),
        "Reinstall the WebKitGTK package (libwebkit2gtk-4.1-0) and start the "
        "app again. The app does not install software itself.");
    gtk_dialog_run(GTK_DIALOG(dialog));
    gtk_widget_destroy(dialog);
}

/* Startup failed before a window existed: drop everything on_activate created
 * (on_window_destroy never runs) and quit. */
static void abort_activation(GtkApplication *gtk_app) {
    if (app.store != NULL) {
        offline_store_free(app.store);
        app.store = NULL;
    }
    g_clear_pointer(&app.offline_render_dir, g_free);
    g_clear_object(&app.context);
    g_clear_object(&app.data_manager);
    g_application_quit(G_APPLICATION(gtk_app));
}

static void on_activate(GtkApplication *gtk_app, gpointer user_data) {
    if (app.window != NULL) {
        gtk_window_present(GTK_WINDOW(app.window));
        return;
    }
    /* Light UI: no toolkit animations. */
    g_object_set(gtk_settings_get_default(), "gtk-enable-animations", FALSE, NULL);

    /* One screen-level provider for the chrome colors: its selectors only
     * match the named toolbar/status widgets (see apply_chrome_theme). */
    if (app.chrome_css == NULL) {
        app.chrome_css = gtk_css_provider_new();
        gtk_style_context_add_provider_for_screen(gdk_screen_get_default(),
            GTK_STYLE_PROVIDER(app.chrome_css), GTK_STYLE_PROVIDER_PRIORITY_APPLICATION);
    }

    gchar *data_dir = g_build_filename(g_get_user_data_dir(), "STIeLMSCache", NULL);
    gchar *cache_dir = g_build_filename(g_get_user_cache_dir(), "STIeLMSCache", NULL);
    g_mkdir_with_parents(data_dir, 0700);
    g_mkdir_with_parents(cache_dir, 0700);

    settings_init(data_dir);
    debug_log_set_enabled(settings_get_bool("debug_log", FALSE));
    app.store = offline_store_new(data_dir,
        (gint64)MAX(1, settings_get_int("cache_limit_mb", 500)) * 1024 * 1024);
    app.offline_render_dir = g_build_filename(data_dir, "offline-render", NULL);

    /* Persistent profile: cache, cookies and local storage survive restarts. */
    app.data_manager = webkit_website_data_manager_new(
        "base-data-directory", data_dir,
        "base-cache-directory", cache_dir,
        NULL);
    app.context = app.data_manager != NULL
        ? webkit_web_context_new_with_website_data_manager(app.data_manager)
        : NULL;
    if (app.context == NULL) {
        report_engine_unavailable();
        abort_activation(gtk_app);
        g_free(data_dir);
        g_free(cache_dir);
        return;
    }
    g_signal_connect(app.context, "download-started",
                     G_CALLBACK(on_download_started), NULL);

    app.web_view = WEBKIT_WEB_VIEW(webkit_web_view_new_with_context(app.context));
    if (app.web_view == NULL) {
        /* g_object_new normally cannot fail, but a broken engine install must
         * end in a message with guidance, not in a NULL dereference below. */
        report_engine_unavailable();
        abort_activation(gtk_app);
        g_free(data_dir);
        g_free(cache_dir);
        return;
    }
    WebKitSettings *web_settings = webkit_web_view_get_settings(app.web_view);
    webkit_settings_set_enable_javascript(web_settings, TRUE);
    webkit_settings_set_enable_html5_local_storage(web_settings, TRUE);
    webkit_settings_set_enable_html5_database(web_settings, TRUE);
    /* Back/forward page cache: revisiting a page does not hit the network. */
    webkit_settings_set_enable_page_cache(web_settings, TRUE);
    /* Less main-thread work on low-end devices. */
    webkit_settings_set_enable_smooth_scrolling(web_settings, FALSE);
    webkit_settings_set_media_playback_requires_user_gesture(web_settings, TRUE);

    g_signal_connect(app.web_view, "decide-policy", G_CALLBACK(on_decide_policy), NULL);
    g_signal_connect(app.web_view, "create", G_CALLBACK(on_create), NULL);
    g_signal_connect(app.web_view, "load-failed", G_CALLBACK(on_load_failed), NULL);
    g_signal_connect(app.web_view, "load-changed", G_CALLBACK(on_load_changed), NULL);
    g_signal_connect(app.web_view, "web-process-terminated",
                     G_CALLBACK(on_web_process_terminated), NULL);

    /* Instant theme updates: the page-side watcher (THEME_WATCH_SCRIPT) posts
     * through window.webkit.messageHandlers.stielmsTheme when the background
     * luminance changes, even when the switch is pure JavaScript. Connect
     * before registering: WebKit documents that a handler registered first
     * could emit messages nobody is listening for yet. */
    WebKitUserContentManager *content_manager =
        webkit_web_view_get_user_content_manager(app.web_view);
    g_signal_connect(content_manager, "script-message-received::stielmsTheme",
                     G_CALLBACK(on_theme_message), NULL);
    if (!webkit_user_content_manager_register_script_message_handler(
            content_manager, "stielmsTheme")) {
        debug_log_w("theme message handler registration failed");
    }
    WebKitUserScript *theme_watch = webkit_user_script_new(THEME_WATCH_SCRIPT,
        WEBKIT_USER_CONTENT_INJECT_TOP_FRAME,
        WEBKIT_USER_SCRIPT_INJECT_AT_DOCUMENT_START, NULL, NULL);
    webkit_user_content_manager_add_script(content_manager, theme_watch);
    webkit_user_script_unref(theme_watch);

    app.window = gtk_application_window_new(gtk_app);
    gtk_window_set_title(GTK_WINDOW(app.window), "STI eLMS");
    gtk_window_set_default_size(GTK_WINDOW(app.window), 900, 800);
    g_signal_connect(app.window, "destroy", G_CALLBACK(on_window_destroy), NULL);

    GtkWidget *vbox = gtk_box_new(GTK_ORIENTATION_VERTICAL, 0);
    gtk_container_add(GTK_CONTAINER(app.window), vbox);

    /* Toolbar */
    GtkWidget *toolbar = gtk_button_box_new(GTK_ORIENTATION_HORIZONTAL);
    gtk_button_box_set_layout(GTK_BUTTON_BOX(toolbar), GTK_BUTTONBOX_START);
    gtk_widget_set_halign(toolbar, GTK_ALIGN_FILL);
    gtk_widget_set_name(toolbar, "elms-toolbar");
    app.toolbar = toolbar;

    GtkWidget *back_button = gtk_button_new_with_label("Back");
    g_signal_connect_swapped(back_button, "clicked",
        G_CALLBACK(webkit_web_view_go_back), app.web_view);
    gtk_container_add(GTK_CONTAINER(toolbar), back_button);

    GtkWidget *refresh_button = gtk_button_new_with_label("Refresh");
    g_signal_connect_swapped(refresh_button, "clicked",
        G_CALLBACK(webkit_web_view_reload), app.web_view);
    gtk_container_add(GTK_CONTAINER(toolbar), refresh_button);

    build_menu();
    app.menu_button = gtk_menu_button_new();
    gtk_button_set_label(GTK_BUTTON(app.menu_button), "Menu");
    gtk_menu_button_set_popup(GTK_MENU_BUTTON(app.menu_button), app.menu);
    gtk_container_add(GTK_CONTAINER(toolbar), app.menu_button);

    gtk_box_pack_start(GTK_BOX(vbox), toolbar, FALSE, FALSE, 4);

    /* Offline info bar */
    app.offline_bar = gtk_info_bar_new();
    gtk_info_bar_set_message_type(GTK_INFO_BAR(app.offline_bar), GTK_MESSAGE_WARNING);
    GtkWidget *bar_content = gtk_info_bar_get_content_area(GTK_INFO_BAR(app.offline_bar));
    GtkWidget *label = gtk_label_new(
        "You're offline and this page isn't cached yet. Pages you already visited "
        "can still be shown from the cache.");
    gtk_container_add(GTK_CONTAINER(bar_content), label);
    GtkWidget *retry = gtk_button_new_with_label("Retry");
    g_signal_connect(retry, "clicked", G_CALLBACK(on_retry_clicked), NULL);
    gtk_container_add(GTK_CONTAINER(bar_content), retry);
    gtk_info_bar_add_button(GTK_INFO_BAR(app.offline_bar), "Dismiss", GTK_RESPONSE_CLOSE);
    g_signal_connect(app.offline_bar, "response", G_CALLBACK(on_bar_response), NULL);
    gtk_box_pack_start(GTK_BOX(vbox), app.offline_bar, FALSE, FALSE, 0);

    gtk_box_pack_start(GTK_BOX(vbox), GTK_WIDGET(app.web_view), TRUE, TRUE, 0);

    /* Status line (crawl progress, cache limit, ...) */
    app.status_label = gtk_label_new("Ready");
    gtk_widget_set_name(app.status_label, "elms-status");
    gtk_widget_set_halign(app.status_label, GTK_ALIGN_START);
    gtk_label_set_ellipsize(GTK_LABEL(app.status_label), PANGO_ELLIPSIZE_END);
    gtk_widget_set_margin_start(app.status_label, 6);
    gtk_widget_set_margin_end(app.status_label, 6);
    gtk_widget_set_margin_top(app.status_label, 2);
    gtk_widget_set_margin_bottom(app.status_label, 2);
    gtk_box_pack_end(GTK_BOX(vbox), app.status_label, FALSE, FALSE, 0);

    gtk_widget_show_all(app.window);
    gtk_widget_hide(app.offline_bar);

    apply_web_settings();
    webkit_web_view_load_uri(app.web_view, HOME_URL);

    g_free(data_dir);
    g_free(cache_dir);
}

int main(int argc, char *argv[]) {
    g_mutex_init(&app.cookie_lock);
    GtkApplication *gtk_app = gtk_application_new("ph.sti.elmscache",
                                                 G_APPLICATION_DEFAULT_FLAGS);
    g_signal_connect(gtk_app, "activate", G_CALLBACK(on_activate), NULL);
    update_checker_register(G_APPLICATION(gtk_app));
    int status = g_application_run(G_APPLICATION(gtk_app), argc, argv);
    update_checker_shutdown();
    g_object_unref(gtk_app);
    return status;
}
