/*
 * STI eLMS Cache - Linux wrapper (GTK3 + WebKitGTK 4.1)
 *
 * Keeps a persistent WebKit profile (HTTP cache + cookies) for
 * https://elms.sti.edu/ so repeat visits download as little as possible.
 */
#include <gtk/gtk.h>
#include <webkit2/webkit2.h>

static const gchar *HOME_URL = "https://elms.sti.edu/";

static WebKitWebView *web_view;
static GtkWidget *offline_bar;
static GtkToggleButton *cache_first_button;

/* Hosts that stay inside the app (Entra ID login redirects included). */
static const gchar *INTERNAL_SUFFIXES[] = {
    "sti.edu", "neolms.com",
    "microsoftonline.com", "microsoftonline-p.com", "microsoft.com",
    "live.com", "office.com", "msauth.net", "msftauth.net", "windows.net",
    NULL
};

static gboolean is_internal_uri(const gchar *uri_text) {
    if (uri_text == NULL) {
        return TRUE;
    }
    GUri *uri = g_uri_parse(uri_text, G_URI_FLAGS_NONE, NULL);
    if (uri == NULL) {
        return TRUE;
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

static void open_external(const gchar *uri) {
    g_app_info_launch_default_for_uri(uri, NULL, NULL);
}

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

    if (is_internal_uri(uri)) {
        return FALSE; /* default handling: load in this view */
    }
    open_external(uri);
    webkit_policy_decision_ignore(decision);
    return TRUE;
}

/* target="_blank" / window.open(): keep the flow in the same view so the
 * session stays in one cookie jar. */
static GtkWidget *on_create(WebKitWebView *view, WebKitNavigationAction *action,
                            gpointer user_data) {
    WebKitURIRequest *request = webkit_navigation_action_get_request(action);
    const gchar *uri = webkit_uri_request_get_uri(request);
    if (uri != NULL && g_strcmp0(uri, "about:blank") != 0) {
        webkit_web_view_load_uri(view, uri);
    }
    return NULL;
}

static gboolean on_load_failed(WebKitWebView *view, WebKitLoadEvent load_event,
                               gchar *failing_uri, GError *error, gpointer user_data) {
    gtk_widget_show_all(offline_bar);
    return TRUE; /* suppress the default error page */
}

static void on_retry_clicked(GtkButton *button, gpointer user_data) {
    gtk_widget_hide(offline_bar);
    webkit_web_view_reload(web_view);
}

static void on_bar_response(GtkInfoBar *bar, gint response_id, gpointer user_data) {
    gtk_widget_hide(GTK_WIDGET(bar));
}

static gboolean on_decide_destination(WebKitDownload *download,
                                      const gchar *suggested_filename,
                                      gpointer user_data) {
    const gchar *downloads = g_get_user_special_dir(G_USER_DIRECTORY_DOWNLOADS);
    gchar *dest = g_build_filename(downloads ? downloads : g_get_home_dir(),
                                  suggested_filename, NULL);
    webkit_download_set_destination(download, dest);
    g_free(dest);
    return TRUE;
}

static void on_download_started(WebKitWebContext *context, WebKitDownload *download,
                                gpointer user_data) {
    webkit_download_set_allow_overwrite(download, TRUE);
    g_signal_connect(download, "decide-destination",
                     G_CALLBACK(on_decide_destination), NULL);
}

static void on_cache_first_toggled(GtkToggleButton *button, gpointer user_data) {
    WebKitWebContext *context = WEBKIT_WEB_CONTEXT(user_data);
    /* DOCUMENT_VIEWER = use the cache as much as possible; WEB_BROWSER =
     * network first with cache fallback (default, dashboard-friendly). */
    webkit_web_context_set_cache_model(context,
        gtk_toggle_button_get_active(button)
            ? WEBKIT_CACHE_MODEL_DOCUMENT_VIEWER
            : WEBKIT_CACHE_MODEL_WEB_BROWSER);
}

static void on_activate(GtkApplication *app, gpointer user_data) {
    /* Light UI: no toolkit animations. */
    g_object_set(gtk_settings_get_default(), "gtk-enable-animations", FALSE, NULL);

    /* Persistent profile: cache, cookies and local storage survive restarts. */
    gchar *data_dir = g_build_filename(g_get_user_data_dir(), "STIeLMSCache", NULL);
    gchar *cache_dir = g_build_filename(g_get_user_cache_dir(), "STIeLMSCache", NULL);
    g_mkdir_with_parents(data_dir, 0700);
    g_mkdir_with_parents(cache_dir, 0700);

    WebKitWebsiteDataManager *data_manager = webkit_website_data_manager_new(
        "base-data-directory", data_dir,
        "base-cache-directory", cache_dir,
        NULL);
    WebKitWebContext *context =
        webkit_web_context_new_with_website_data_manager(data_manager);
    webkit_web_context_set_cache_model(context, WEBKIT_CACHE_MODEL_WEB_BROWSER);
    g_signal_connect(context, "download-started",
                     G_CALLBACK(on_download_started), NULL);

    WebKitWebViewConfiguration *config = webkit_web_view_configuration_new(context);
    WebKitSettings *settings = webkit_settings_new();
    webkit_settings_set_enable_javascript(settings, TRUE);
    webkit_settings_set_enable_html5_local_storage(settings, TRUE);
    webkit_settings_set_enable_html5_database(settings, TRUE);
    /* Back/forward page cache: revisiting a page does not hit the network. */
    webkit_settings_set_enable_page_cache(settings, TRUE);
    /* Less main-thread work on low-end devices. */
    webkit_settings_set_enable_smooth_scrolling(settings, FALSE);
    webkit_settings_set_media_playback_requires_user_gesture(settings, TRUE);
    webkit_web_view_configuration_set_settings(config, settings);
    g_object_unref(settings);

    web_view = WEBKIT_WEB_VIEW(webkit_web_view_new_with_configuration(config));
    g_object_unref(config);
    g_object_unref(data_manager);
    g_object_unref(context);

    g_signal_connect(web_view, "decide-policy", G_CALLBACK(on_decide_policy), NULL);
    g_signal_connect(web_view, "create", G_CALLBACK(on_create), NULL);
    g_signal_connect(web_view, "load-failed", G_CALLBACK(on_load_failed), NULL);

    GtkWidget *window = gtk_application_window_new(app);
    gtk_window_set_title(GTK_WINDOW(window), "STI eLMS Cache");
    gtk_window_set_default_size(GTK_WINDOW(window), 900, 800);

    GtkWidget *vbox = gtk_box_new(GTK_ORIENTATION_VERTICAL, 0);
    gtk_container_add(GTK_CONTAINER(window), vbox);

    /* Toolbar */
    GtkWidget *toolbar = gtk_button_box_new(GTK_ORIENTATION_HORIZONTAL);
    gtk_button_box_set_layout(GTK_BUTTON_BOX(toolbar), GTK_BUTTONBOX_START);
    gtk_widget_set_halign(toolbar, GTK_ALIGN_FILL);

    GtkWidget *back_button = gtk_button_new_with_label("Back");
    g_signal_connect_swapped(back_button, "clicked",
        G_CALLBACK(webkit_web_view_go_back), web_view);
    gtk_container_add(GTK_CONTAINER(toolbar), back_button);

    GtkWidget *refresh_button = gtk_button_new_with_label("Refresh");
    g_signal_connect_swapped(refresh_button, "clicked",
        G_CALLBACK(webkit_web_view_reload), web_view);
    gtk_container_add(GTK_CONTAINER(toolbar), refresh_button);

    cache_first_button = GTK_TOGGLE_BUTTON(gtk_toggle_button_new_with_label("Cache-first"));
    g_signal_connect(cache_first_button, "toggled",
                     G_CALLBACK(on_cache_first_toggled), context);
    gtk_container_add(GTK_CONTAINER(toolbar), GTK_WIDGET(cache_first_button));

    gtk_box_pack_start(GTK_BOX(vbox), toolbar, FALSE, FALSE, 4);

    /* Offline info bar */
    offline_bar = gtk_info_bar_new();
    gtk_info_bar_set_message_type(GTK_INFO_BAR(offline_bar), GTK_MESSAGE_WARNING);
    GtkWidget *bar_content = gtk_info_bar_get_content_area(GTK_INFO_BAR(offline_bar));
    GtkWidget *label = gtk_label_new(
        "You're offline and this page isn't cached yet. Pages you already visited "
        "can still be shown from the cache.");
    gtk_container_add(GTK_CONTAINER(bar_content), label);
    GtkWidget *retry = gtk_button_new_with_label("Retry");
    g_signal_connect(retry, "clicked", G_CALLBACK(on_retry_clicked), NULL);
    gtk_container_add(GTK_CONTAINER(bar_content), retry);
    gtk_info_bar_add_button(GTK_INFO_BAR(offline_bar), "Dismiss", GTK_RESPONSE_CLOSE);
    g_signal_connect(offline_bar, "response", G_CALLBACK(on_bar_response), NULL);
    gtk_box_pack_start(GTK_BOX(vbox), offline_bar, FALSE, FALSE, 0);

    gtk_box_pack_start(GTK_BOX(vbox), GTK_WIDGET(web_view), TRUE, TRUE, 0);

    gtk_widget_show_all(window);
    gtk_widget_hide(offline_bar);

    webkit_web_view_load_uri(web_view, HOME_URL);

    g_free(data_dir);
    g_free(cache_dir);
}

int main(int argc, char *argv[]) {
    GtkApplication *app = gtk_application_new("ph.sti.elmscache",
                                             G_APPLICATION_DEFAULT_FLAGS);
    g_signal_connect(app, "activate", G_CALLBACK(on_activate), NULL);
    int status = g_application_run(G_APPLICATION(app), argc, argv);
    g_object_unref(app);
    return status;
}
