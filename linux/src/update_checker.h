#ifndef STI_ELMS_UPDATE_CHECKER_H
#define STI_ELMS_UPDATE_CHECKER_H

#include <gio/gio.h>

void update_checker_register(GApplication *application);
void update_checker_shutdown(void);

#endif
