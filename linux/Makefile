CC      ?= cc
PKGS    := gtk+-3.0 webkit2gtk-4.1
CFLAGS  += $(shell pkg-config --cflags $(PKGS)) -O3 -flto -DNDEBUG -Wall -Wextra -Wno-unused-parameter -fdata-sections -ffunction-sections
LDFLAGS += -flto -Wl,--gc-sections -Wl,-O1 -Wl,--as-needed -Wl,-s
LDLIBS  += $(shell pkg-config --libs $(PKGS))
PREFIX  ?= /usr/local

all: sti-elms

sti-elms: src/main.c
	$(CC) $(CFLAGS) -o $@ $< $(LDFLAGS) $(LDLIBS)

clean:
	rm -f sti-elms

install: sti-elms
	install -Dm755 sti-elms $(DESTDIR)$(PREFIX)/bin/sti-elms
	install -Dm644 data/ph.sti.elmscache.desktop $(DESTDIR)$(PREFIX)/share/applications/ph.sti.elmscache.desktop
	install -Dm644 data/sti-elms.png $(DESTDIR)$(PREFIX)/share/icons/hicolor/256x256/apps/sti-elms.png

.PHONY: all clean install
