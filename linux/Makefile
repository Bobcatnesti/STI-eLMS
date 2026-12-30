CC         ?= cc
PKGS       := gtk+-3.0 webkit2gtk-4.1 libsoup-3.0
# Minimum versions required by the API used in the sources.
WEBKIT_MIN := 2.40
GLIB_MIN   := 2.74
# SoupMessage::restarted (3.4) re-scopes the Cookie header after redirects;
# older libsoup silently leaks the session cookie to redirect targets.
SOUP_MIN   := 3.4
CFLAGS     += $(shell pkg-config --cflags $(PKGS)) -O3 -flto -DNDEBUG -Wall -Wextra -Wno-unused-parameter -fdata-sections -ffunction-sections
LDFLAGS    += -flto -Wl,--gc-sections -Wl,-O1 -Wl,--as-needed -Wl,-s
LDLIBS     += $(shell pkg-config --libs $(PKGS)) -lz -lzstd
PREFIX     ?= /usr/local
APP_VERSION ?= 0.0.0-dev
CFLAGS     += -DSTI_ELMS_VERSION=\\\"$(APP_VERSION)\\\"
# Trained zstd dictionary for the offline store. realpath is empty when the
# file is absent: the store then falls back to gzip.
ELMS_DICT  := $(realpath ../assets/elms-dict.zstd)

SRC := src/main.c src/settings.c src/debug_log.c src/offline_store.c src/site_crawler.c src/update_checker.c
HDR := src/settings.h src/debug_log.h src/offline_store.h src/site_crawler.h src/update_checker.h

# make check: store stress over a few seeds, the threaded store test and the
# GUI smoke test. Override the seeds/ops from the command line if needed.
CHECK_DIR        := tests/.check
CHECK_FIRST_SEED ?= 1
CHECK_LAST_SEED  ?= 3
CHECK_OPS        ?= 2000
CHECK_ROUNDS     ?= 2
CHECK_THREADS    ?= 4
# Same warning policy as the app build, so the tests stay warning-clean too.
CHECK_CFLAGS     ?= -O1 -g -Wall -Wextra -Wno-unused-parameter
GLIB_CFLAGS      := $(shell pkg-config --cflags glib-2.0)
GLIB_LIBS        := $(shell pkg-config --libs glib-2.0)

all: sti-elms

check-deps:
	@pkg-config --atleast-version=$(WEBKIT_MIN) webkit2gtk-4.1 || \
		{ echo "webkit2gtk-4.1 >= $(WEBKIT_MIN) is required (webkit_web_view_evaluate_javascript)"; exit 1; }
	@pkg-config --atleast-version=$(GLIB_MIN) glib-2.0 || \
		{ echo "glib-2.0 >= $(GLIB_MIN) is required (G_APPLICATION_DEFAULT_FLAGS)"; exit 1; }
	@pkg-config --atleast-version=$(SOUP_MIN) libsoup-3.0 || \
		{ echo "libsoup-3.0 >= $(SOUP_MIN) is required (SoupMessage::restarted re-scopes cookies after redirects; older versions leak them)"; exit 1; }
	@pkg-config --exists libzstd || \
		{ echo "libzstd development files are required (zstd.h, -lzstd)"; exit 1; }

# check-deps is phony: keep it order-only so it still runs first but does not
# force a full LTO relink on every make invocation.
sti-elms: $(SRC) $(HDR) | check-deps
	$(CC) $(CFLAGS) -o $@ $(SRC) $(LDFLAGS) $(LDLIBS)

check: sti-elms
	mkdir -p $(CHECK_DIR)
	$(CC) $(CHECK_CFLAGS) -I src tests/store_stress.c src/offline_store.c \
		$(GLIB_CFLAGS) $(GLIB_LIBS) -lz -lzstd -o $(CHECK_DIR)/store_stress
	$(CC) $(CHECK_CFLAGS) -I src tests/store_threads.c src/offline_store.c \
		$(GLIB_CFLAGS) $(GLIB_LIBS) -lz -lzstd -o $(CHECK_DIR)/store_threads
	STI_ELMS_DICT=$(ELMS_DICT) bash tests/run_stress.sh $(CHECK_DIR)/store_stress \
		$(CHECK_FIRST_SEED) $(CHECK_LAST_SEED) $(CHECK_OPS) $(CHECK_ROUNDS) \
		$(CHECK_DIR)/stress.log
	# One run without the dictionary: gzip is still written when zstd is absent.
	STI_ELMS_DICT= $(CHECK_DIR)/store_stress $(CHECK_FIRST_SEED) $(CHECK_OPS) 1
	STI_ELMS_DICT=$(ELMS_DICT) $(CHECK_DIR)/store_threads $(CHECK_THREADS) $(CHECK_OPS) 1
	bash tests/gui_smoke.sh

clean:
	rm -f sti-elms
	rm -rf $(CHECK_DIR)

install: sti-elms
	install -Dm755 sti-elms $(DESTDIR)$(PREFIX)/bin/sti-elms
	install -Dm644 data/ph.sti.elmscache.desktop $(DESTDIR)$(PREFIX)/share/applications/ph.sti.elmscache.desktop
	install -Dm644 data/sti-elms.png $(DESTDIR)$(PREFIX)/share/icons/hicolor/256x256/apps/sti-elms.png
	install -Dm644 ../assets/elms-dict.zstd $(DESTDIR)$(PREFIX)/share/sti-elms/elms-dict.zstd

.PHONY: all check check-deps clean install
