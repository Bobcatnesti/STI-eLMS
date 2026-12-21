/*
 * STI eLMS Cache - Linux
 *
 * 300-line in-app debug log. Disabled by default: every write is a no-op
 * until the user turns "Debug logging" on.
 */
#ifndef STI_DEBUG_LOG_H
#define STI_DEBUG_LOG_H

#include <glib.h>

void debug_log_set_enabled(gboolean enabled);
gboolean debug_log_is_enabled(void);

void debug_log_d(const gchar *format, ...) G_GNUC_PRINTF(1, 2);
void debug_log_w(const gchar *format, ...) G_GNUC_PRINTF(1, 2);
void debug_log_e(const gchar *format, ...) G_GNUC_PRINTF(1, 2);

gchar *debug_log_dump(void);
void debug_log_clear(void);

#endif
