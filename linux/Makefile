CC      ?= cc
PKGS    := gtk+-3.0 webkit2gtk-4.1
CFLAGS  += $(shell pkg-config --cflags $(PKGS)) -O3 -flto -DNDEBUG -Wall -Wextra -Wno-unused-parameter -fdata-sections -ffunction-sections
LDFLAGS += -flto -Wl,--gc-sections -Wl,-O1 -Wl,--as-needed -Wl,-s
LDLIBS  += $(shell pkg-config --libs $(PKGS))
PREFIX  ?= /usr/local

all: sti-elms-cache

sti-elms-cache: src/main.c
	$(CC) $(CFLAGS) -o $@ $< $(LDFLAGS) $(LDLIBS)

clean:
	rm -f sti-elms-cache

install: sti-elms-cache
	install -Dm755 sti-elms-cache $(DESTDIR)$(PREFIX)/bin/sti-elms-cache
	install -Dm644 data/ph.sti.elmscache.desktop $(DESTDIR)$(PREFIX)/share/applications/ph.sti.elmscache.desktop

.PHONY: all clean install
