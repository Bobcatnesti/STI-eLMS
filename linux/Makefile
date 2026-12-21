CC      ?= cc
PKGS    := gtk+-3.0 webkit2gtk-4.1 libsoup-3.0
CFLAGS  += $(shell pkg-config --cflags $(PKGS)) -O3 -flto -DNDEBUG -Wall -Wextra -Wno-unused-parameter -fdata-sections -ffunction-sections
LDFLAGS += -flto -Wl,--gc-sections -Wl,-O1 -Wl,--as-needed -Wl,-s
LDLIBS  += $(shell pkg-config --libs $(PKGS))
PREFIX  ?= /usr/local

SRC := src/main.c src/settings.c src/debug_log.c src/offline_store.c src/site_crawler.c
HDR := src/settings.h src/debug_log.h src/offline_store.h src/site_crawler.h

all: sti-elms

sti-elms: $(SRC) $(HDR)
	$(CC) $(CFLAGS) -o $@ $(SRC) $(LDFLAGS) $(LDLIBS)

clean:
	rm -f sti-elms

install: sti-elms
	install -Dm755 sti-elms $(DESTDIR)$(PREFIX)/bin/sti-elms
	install -Dm644 data/ph.sti.elmscache.desktop $(DESTDIR)$(PREFIX)/share/applications/ph.sti.elmscache.desktop
	install -Dm644 data/sti-elms.png $(DESTDIR)$(PREFIX)/share/icons/hicolor/256x256/apps/sti-elms.png

.PHONY: all clean install
