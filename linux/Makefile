CC         ?= cc
PKGS       := gtk+-3.0 webkit2gtk-4.1 libsoup-3.0
# Minimum versions required by the API used in the sources.
WEBKIT_MIN := 2.40
GLIB_MIN   := 2.74
CFLAGS     += $(shell pkg-config --cflags $(PKGS)) -O3 -flto -DNDEBUG -Wall -Wextra -Wno-unused-parameter -fdata-sections -ffunction-sections
LDFLAGS    += -flto -Wl,--gc-sections -Wl,-O1 -Wl,--as-needed -Wl,-s
LDLIBS     += $(shell pkg-config --libs $(PKGS))
PREFIX     ?= /usr/local

SRC := src/main.c src/settings.c src/debug_log.c src/offline_store.c src/site_crawler.c
HDR := src/settings.h src/debug_log.h src/offline_store.h src/site_crawler.h

all: sti-elms

check-deps:
	@pkg-config --atleast-version=$(WEBKIT_MIN) webkit2gtk-4.1 || \
		{ echo "webkit2gtk-4.1 >= $(WEBKIT_MIN) is required (webkit_web_view_evaluate_javascript)"; exit 1; }
	@pkg-config --atleast-version=$(GLIB_MIN) glib-2.0 || \
		{ echo "glib-2.0 >= $(GLIB_MIN) is required (G_APPLICATION_DEFAULT_FLAGS)"; exit 1; }

sti-elms: check-deps $(SRC) $(HDR)
	$(CC) $(CFLAGS) -o $@ $(SRC) $(LDFLAGS) $(LDLIBS)

clean:
	rm -f sti-elms

install: sti-elms
	install -Dm755 sti-elms $(DESTDIR)$(PREFIX)/bin/sti-elms
	install -Dm644 data/ph.sti.elmscache.desktop $(DESTDIR)$(PREFIX)/share/applications/ph.sti.elmscache.desktop
	install -Dm644 data/sti-elms.png $(DESTDIR)$(PREFIX)/share/icons/hicolor/256x256/apps/sti-elms.png

.PHONY: all check-deps clean install
