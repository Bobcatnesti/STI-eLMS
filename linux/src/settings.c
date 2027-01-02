#include "settings.h"

#include <string.h>

static GMutex settings_lock;
static GHashTable *settings_values; /* key -> value, both owned */
static gchar *settings_path;

/* Idempotent init: loads key=value settings.conf into a hash table. */
void settings_init(const gchar *data_dir) {
    static gboolean initialized = FALSE;
    if (initialized) {
        return; /* idempotent: activation can happen more than once */
    }
    initialized = TRUE;
    g_mutex_init(&settings_lock);
    settings_values = g_hash_table_new_full(g_str_hash, g_str_equal, g_free, g_free);
    settings_path = g_build_filename(data_dir, "settings.conf", NULL);

    gchar *contents = NULL;
    if (!g_file_get_contents(settings_path, &contents, NULL, NULL)) {
        return;
    }
    gchar **lines = g_strsplit(contents, "\n", -1);
    for (gchar **line = lines; *line != NULL; line++) {
        gchar *equals = strchr(*line, '=');
        if (equals == NULL || equals == *line) {
            continue;
        }
        *equals = '\0';
        gchar *key = g_strstrip(*line);
        gchar *value = g_strstrip(equals + 1);
        g_hash_table_replace(settings_values, g_strdup(key), g_strdup(value));
    }
    g_strfreev(lines);
    g_free(contents);
}

const gchar *settings_file_path(void) {
    return settings_path;
}

/* Caller holds settings_lock. Rewrites the whole file, like the Windows app. */
static void settings_save_locked(void) {
    if (settings_path == NULL) {
        return;
    }
    GString *out = g_string_new(NULL);
    GHashTableIter iter;
    gpointer key, value;
    g_hash_table_iter_init(&iter, settings_values);
    while (g_hash_table_iter_next(&iter, &key, &value)) {
        g_string_append_printf(out, "%s=%s\n", (const gchar *)key, (const gchar *)value);
    }
    GError *error = NULL;
    if (!g_file_set_contents(settings_path, out->str, (gssize)out->len, &error)) {
        g_warning("settings: could not save %s: %s", settings_path, error->message);
        g_error_free(error);
    }
    g_string_free(out, TRUE);
}

gboolean settings_get_bool(const gchar *key, gboolean fallback) {
    g_mutex_lock(&settings_lock);
    const gchar *value = g_hash_table_lookup(settings_values, key);
    gboolean result = value != NULL ? strcmp(value, "true") == 0 : fallback;
    g_mutex_unlock(&settings_lock);
    return result;
}

void settings_set_bool(const gchar *key, gboolean value) {
    g_mutex_lock(&settings_lock);
    g_hash_table_replace(settings_values, g_strdup(key), g_strdup(value ? "true" : "false"));
    settings_save_locked();
    g_mutex_unlock(&settings_lock);
}

gint settings_get_int(const gchar *key, gint fallback) {
    g_mutex_lock(&settings_lock);
    const gchar *value = g_hash_table_lookup(settings_values, key);
    gint result = fallback;
    if (value != NULL) {
        gchar *end = NULL;
        gint64 parsed = g_ascii_strtoll(value, &end, 10);
        if (end != value && *end == '\0') {
            /* A hand-edited out-of-range value must not wrap into a negative
             * int (that would turn cache_limit_mb into a 1 MB limit). */
            result = (gint)CLAMP(parsed, G_MININT, G_MAXINT);
        }
    }
    g_mutex_unlock(&settings_lock);
    return result;
}

void settings_set_int(const gchar *key, gint value) {
    g_mutex_lock(&settings_lock);
    gchar *text = g_strdup_printf("%d", value);
    g_hash_table_replace(settings_values, g_strdup(key), text);
    settings_save_locked();
    g_mutex_unlock(&settings_lock);
}

gchar *settings_get_string(const gchar *key, const gchar *fallback) {
    g_mutex_lock(&settings_lock);
    const gchar *value = g_hash_table_lookup(settings_values, key);
    gchar *result = g_strdup(value != NULL ? value : fallback);
    g_mutex_unlock(&settings_lock);
    return result;
}

void settings_set_string(const gchar *key, const gchar *value) {
    g_mutex_lock(&settings_lock);
    g_hash_table_replace(settings_values, g_strdup(key),
                         g_strdup(value != NULL ? value : ""));
    settings_save_locked();
    g_mutex_unlock(&settings_lock);
}
