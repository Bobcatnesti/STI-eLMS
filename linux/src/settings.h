/*
 * STI eLMS Cache - Linux
 *
 * Tiny key=value preference store (same keys as the Android/Windows apps),
 * persisted in <data dir>/settings.conf.
 */
#ifndef STI_SETTINGS_H
#define STI_SETTINGS_H

#include <glib.h>

void settings_init(const gchar *data_dir);
const gchar *settings_file_path(void);

gboolean settings_get_bool(const gchar *key, gboolean fallback);
void settings_set_bool(const gchar *key, gboolean value);
gint settings_get_int(const gchar *key, gint fallback);
void settings_set_int(const gchar *key, gint value);
/* Returns a newly allocated copy (or the fallback), never a pointer into the
 * shared table: the value can be replaced from another thread. */
gchar *settings_get_string(const gchar *key, const gchar *fallback);
void settings_set_string(const gchar *key, const gchar *value);

#endif
