#include "update_checker.h"

#include <libsoup/soup.h>
#include <string.h>

#ifndef STI_ELMS_VERSION
#define STI_ELMS_VERSION "0.0.0-dev"
#endif

#define UPDATE_REPOSITORY "Bobcatnesti/STI-eLMS"
#define UPDATE_ENDPOINT "https://api.github.com/repos/" UPDATE_REPOSITORY "/releases/latest"
#define UPDATE_RELEASES "https://github.com/" UPDATE_REPOSITORY "/releases"
#define UPDATE_INTERVAL_SECONDS (12 * 60 * 60)

static GApplication *update_application;
static SoupSession *update_session;
static guint update_timer;
static gchar *last_notified_path;

/* Numeric segment-wise version compare; non-digits ignored. */
static gint compare_versions(const gchar *left, const gchar *right) {
    const gchar *a = left != NULL ? left : "";
    const gchar *b = right != NULL ? right : "";
    while (*a != '\0' || *b != '\0') {
        while (*a != '\0' && !g_ascii_isdigit(*a)) a++;
        while (*b != '\0' && !g_ascii_isdigit(*b)) b++;
        guint64 av = 0, bv = 0;
        if (*a != '\0') {
            gchar *end = NULL;
            av = g_ascii_strtoull(a, &end, 10);
            a = end != NULL ? end : a + 1;
        }
        if (*b != '\0') {
            gchar *end = NULL;
            bv = g_ascii_strtoull(b, &end, 10);
            b = end != NULL ? end : b + 1;
        }
        if (av != bv) return av < bv ? -1 : 1;
    }
    return 0;
}

/* The response fields used here contain ordinary JSON strings. */
static gchar *json_string(const gchar *body, const gchar *key) {
    gchar *pattern = g_strdup_printf("\"%s\"[[:space:]]*:[[:space:]]*\"([^\"\\\\]*(?:\\\\.[^\"\\\\]*)*)\"",
                                     key);
    GRegex *regex = g_regex_new(pattern, G_REGEX_OPTIMIZE, 0, NULL);
    g_free(pattern);
    if (regex == NULL) return NULL;
    GMatchInfo *match = NULL;
    gchar *value = NULL;
    if (g_regex_match(regex, body, 0, &match)) {
        gchar *captured = g_match_info_fetch(match, 1);
        value = captured != NULL ? g_strcompress(captured) : NULL;
        g_free(captured);
    }
    if (match != NULL) g_match_info_free(match);
    g_regex_unref(regex);
    return value;
}

static void on_open_release(GSimpleAction *action, GVariant *parameter, gpointer data) {
    const gchar *url = parameter != NULL ? g_variant_get_string(parameter, NULL) : UPDATE_RELEASES;
    GError *error = NULL;
    if (!g_app_info_launch_default_for_uri(url, NULL, &error)) {
        g_warning("could not open GitHub release page: %s",
                  error != NULL ? error->message : "unknown error");
        g_clear_error(&error);
    }
}

static void show_update(const gchar *tag, const gchar *name, const gchar *url) {
    GNotification *notification = g_notification_new("STI eLMS update available");
    gchar *body = g_strdup_printf("%s (%s) is ready. Open GitHub to read the release notes and download the right build.",
                                  name != NULL && *name != '\0' ? name : tag, tag);
    g_notification_set_body(notification, body);
    g_notification_set_default_action_and_target(notification, "app.open-release", "s",
                                                  url != NULL && *url != '\0' ? url : UPDATE_RELEASES);
    g_application_send_notification(update_application, "github-release-update", notification);
    g_object_unref(notification);
    g_free(body);
}

/* Release JSON callback: notify once per newer tag, persist it. */
static void on_release_response(GObject *source, GAsyncResult *result, gpointer user_data) {
    GError *error = NULL;
    GBytes *bytes = soup_session_send_and_read_finish(SOUP_SESSION(source), result, &error);
    if (bytes == NULL) {
        if (error != NULL) {
            g_debug("GitHub release check unavailable: %s", error->message);
            g_error_free(error);
        }
        return;
    }

    gsize length = 0;
    const gchar *data = g_bytes_get_data(bytes, &length);
    gchar *body = g_strndup(data, length);
    gchar *tag = json_string(body, "tag_name");
    gchar *url = json_string(body, "html_url");
    gchar *name = json_string(body, "name");
    if (tag != NULL && *tag != '\0' && compare_versions(tag, STI_ELMS_VERSION) > 0) {
        gchar *previous = NULL;
        g_file_get_contents(last_notified_path, &previous, NULL, NULL);
        if (g_strcmp0(previous, tag) != 0) {
            show_update(tag, name, url);
            gchar *directory = g_path_get_dirname(last_notified_path);
            g_mkdir_with_parents(directory, 0700);
            g_file_set_contents(last_notified_path, tag, -1, NULL);
            g_free(directory);
        }
        g_free(previous);
    }
    g_free(tag);
    g_free(url);
    g_free(name);
    g_free(body);
    g_bytes_unref(bytes);
}

static gboolean check_release(gpointer data) {
    if (update_session == NULL) return G_SOURCE_REMOVE;
    SoupMessage *message = soup_message_new("GET", UPDATE_ENDPOINT);
    if (message == NULL) return G_SOURCE_CONTINUE;
    soup_message_headers_append(soup_message_get_request_headers(message),
                                "Accept", "application/vnd.github+json");
    soup_message_headers_append(soup_message_get_request_headers(message),
                                "User-Agent", "STI-eLMS-UpdateChecker");
    soup_session_send_and_read_async(update_session, message, G_PRIORITY_DEFAULT,
                                     NULL, on_release_response, NULL);
    g_object_unref(message);
    return G_SOURCE_CONTINUE;
}

void update_checker_register(GApplication *application) {
    if (update_application != NULL) return;
    update_application = application;
    GSimpleAction *action = g_simple_action_new("open-release", G_VARIANT_TYPE_STRING);
    g_signal_connect(action, "activate", G_CALLBACK(on_open_release), NULL);
    g_action_map_add_action(G_ACTION_MAP(application), G_ACTION(action));
    g_object_unref(action);

    update_session = soup_session_new();
    last_notified_path = g_build_filename(g_get_user_config_dir(), "STIeLMSCache",
                                          "last-update-notified", NULL);
    check_release(NULL);
    update_timer = g_timeout_add_seconds(UPDATE_INTERVAL_SECONDS, check_release, NULL);
}

void update_checker_shutdown(void) {
    if (update_timer != 0) {
        g_source_remove(update_timer);
        update_timer = 0;
    }
    if (update_session != NULL) {
        soup_session_abort(update_session);
        g_clear_object(&update_session);
    }
    update_application = NULL;
    g_clear_pointer(&last_notified_path, g_free);
}
