#include "debug_log.h"

#include <stdarg.h>

#define DEBUG_LOG_MAX_LINES 300

static GMutex debug_lock;
static GQueue *debug_lines; /* gchar* */
static gint debug_enabled;  /* atomic */

void debug_log_set_enabled(gboolean enabled) {
    gboolean was_enabled = debug_log_is_enabled();
    g_atomic_int_set(&debug_enabled, enabled ? 1 : 0);
    /* Disabling drops the old lines so the debug dialog does not keep
     * showing entries from a previous session. Re-enabling keeps them. */
    if (was_enabled && !enabled) {
        debug_log_clear();
    }
}

gboolean debug_log_is_enabled(void) {
    return g_atomic_int_get(&debug_enabled) != 0;
}

/* Bounded ring buffer + stderr mirror; no-op when disabled. */
static void debug_add(const gchar *level, const gchar *message) {
    if (!debug_log_is_enabled()) {
        return;
    }
    GDateTime *now = g_date_time_new_now_local();
    gchar *stamp = g_date_time_format(now, "%H:%M:%S");
    gchar *line = g_strdup_printf("%s %s %s", stamp, level, message);
    g_mutex_lock(&debug_lock);
    if (debug_lines == NULL) {
        debug_lines = g_queue_new();
    }
    g_queue_push_tail(debug_lines, line);
    while (g_queue_get_length(debug_lines) > DEBUG_LOG_MAX_LINES) {
        g_free(g_queue_pop_head(debug_lines));
    }
    g_mutex_unlock(&debug_lock);
    g_printerr("[STIeLMS] %s %s\n", level, message);
    g_free(stamp);
    g_date_time_unref(now);
}

static void debug_add_v(const gchar *level, const gchar *format, va_list args) {
    if (!debug_log_is_enabled()) {
        return; /* do not even format the message */
    }
    gchar *message = g_strdup_vprintf(format, args);
    debug_add(level, message);
    g_free(message);
}

void debug_log_d(const gchar *format, ...) {
    va_list args;
    va_start(args, format);
    debug_add_v("D", format, args);
    va_end(args);
}

void debug_log_w(const gchar *format, ...) {
    va_list args;
    va_start(args, format);
    debug_add_v("W", format, args);
    va_end(args);
}

void debug_log_e(const gchar *format, ...) {
    va_list args;
    va_start(args, format);
    debug_add_v("E", format, args);
    va_end(args);
}

gchar *debug_log_dump(void) {
    g_mutex_lock(&debug_lock);
    GString *out = g_string_new(NULL);
    if (debug_lines != NULL) {
        for (GList *item = debug_lines->head; item != NULL; item = item->next) {
            g_string_append(out, (const gchar *)item->data);
            g_string_append_c(out, '\n');
        }
    }
    g_mutex_unlock(&debug_lock);
    return g_string_free(out, FALSE);
}

void debug_log_clear(void) {
    g_mutex_lock(&debug_lock);
    if (debug_lines != NULL) {
        g_queue_free_full(debug_lines, g_free);
        debug_lines = NULL;
    }
    g_mutex_unlock(&debug_lock);
}
