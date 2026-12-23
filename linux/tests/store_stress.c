/*
 * STI eLMS Cache - Linux
 *
 * Stress test for OfflineStore: put / update / evict / reload / clear with
 * an in-memory model of what should be on disk after every operation.
 * Not part of the main build; compile and run manually:
 *
 *   cc -O1 -g -I src tests/store_stress.c src/offline_store.c \
 *      $(pkg-config --cflags --libs glib-2.0) -o store_stress
 *   ./store_stress <seed> <ops> <rounds>
 *
 * With ASan/UBSan:
 *   cc -O1 -g -fsanitize=address,undefined -fno-omit-frame-pointer -I src \
 *      tests/store_stress.c src/offline_store.c \
 *      $(pkg-config --cflags --libs glib-2.0) -o store_stress_asan
 */
#include "offline_store.h"

#include <glib/gstdio.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <zlib.h>

#define POOL 160

typedef struct {
    gboolean live; /* believed to be in the store (index + file) */
    gint64 size;
    guint64 hash;
    gchar *mime;
} Model;

static Model model[POOL];
static guint64 rng_state;
static gint failures;

static guint64 rnd64(void) {
    guint64 x = rng_state;
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    rng_state = x;
    return x;
}

static guint rnd(guint n) {
    return n == 0 ? 0 : (guint)(rnd64() % n);
}

static guint64 hash_bytes(const gchar *data, gsize length) {
    guint64 hash = G_GUINT64_CONSTANT(0xcbf29ce484222325);
    for (gsize i = 0; i < length; i++) {
        hash ^= (guchar)data[i];
        hash *= G_GUINT64_CONSTANT(0x100000001b3);
    }
    return hash;
}

/* Deflate helper: window_bits 15 + 16 wraps in gzip, 15 in zlib, -15 is raw
 * deflate. Legacy code-1 payloads may be any of the three. */
static gchar *deflate_bytes(const gchar *data, gsize length, gint window_bits,
                            gsize *out_length) {
    z_stream stream;
    memset(&stream, 0, sizeof stream);
    if (length == 0
        || deflateInit2(&stream, Z_DEFAULT_COMPRESSION, Z_DEFLATED, window_bits, 8,
                        Z_DEFAULT_STRATEGY) != Z_OK) {
        return NULL;
    }
    uLong bound = deflateBound(&stream, (uLong)length);
    gchar *buffer = g_malloc(bound > 0 ? bound : 1);
    stream.next_in = (Bytef *)data;
    stream.avail_in = (uInt)length;
    stream.next_out = (Bytef *)buffer;
    stream.avail_out = (uInt)bound;
    gboolean ok = deflate(&stream, Z_FINISH) == Z_STREAM_END;
    gsize written = (gsize)stream.total_out;
    deflateEnd(&stream);
    if (!ok) {
        g_free(buffer);
        return NULL;
    }
    *out_length = written;
    return buffer;
}

/* RFC 1952 gzip stream, as old versions of the store wrote it (code 1). */
static gchar *gzip_bytes(const gchar *data, gsize length, gsize *out_length) {
    return deflate_bytes(data, length, 15 + 16, out_length);
}

/* RFC 1950 zlib-wrapped deflate (code 1, as the Apple stores write it). */
static gchar *zlib_bytes(const gchar *data, gsize length, gsize *out_length) {
    return deflate_bytes(data, length, 15, out_length);
}

/* RFC 1951 raw deflate (code 1, headerless). */
static gchar *raw_deflate_bytes(const gchar *data, gsize length, gsize *out_length) {
    return deflate_bytes(data, length, -15, out_length);
}

static gchar *url_for(guint slot) {
    return g_strdup_printf("https://elms.sti.edu/course/%u/page?section_id=%u",
                          slot, slot % 7);
}

#define CHECK(condition, ...)                                       \
    do {                                                            \
        if (!(condition)) {                                         \
            failures++;                                            \
            fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__);    \
            fprintf(stderr, __VA_ARGS__);                            \
            fprintf(stderr, "\n");                                  \
            if (failures > 20) {                                    \
                exit(2);                                            \
            }                                                       \
        }                                                           \
    } while (0)

static void model_clear_all(void) {
    for (guint i = 0; i < POOL; i++) {
        g_free(model[i].mime);
        model[i].mime = NULL;
        model[i].live = FALSE;
        model[i].size = 0;
        model[i].hash = 0;
    }
}

/* Single put that keeps the model in sync on success. */
static gboolean do_put(OfflineStore *store, guint slot, const gchar *mime,
                       const gchar *payload, gsize length, gint keep_class) {
    GBytes *data = g_bytes_new(payload, length);
    gchar *url = url_for(slot);
    gboolean ok = offline_store_put(store, url, mime, data, keep_class);
    g_bytes_unref(data);
    g_free(url);
    if (ok) {
        g_free(model[slot].mime);
        model[slot].mime = g_strdup(mime != NULL ? mime : "application/octet-stream");
        model[slot].size = (gint64)length;
        model[slot].hash = hash_bytes(payload, length);
        model[slot].live = TRUE;
    }
    return ok;
}

static void put_random(OfflineStore *store, guint slot, gint keep_class) {
    gsize length;
    guint choice = rnd(100);
    if (choice < 3) {
        length = 0;
    } else if (choice < 90) {
        length = 1 + rnd(8 * 1024);
    } else if (choice < 98) {
        length = 8 * 1024 + rnd(200 * 1024);
    } else {
        length = 900 * 1024 + rnd(400 * 1024); /* often over the limit */
    }
    gchar *payload = g_malloc(length > 0 ? length : 1);
    for (gsize i = 0; i < length; i++) {
        payload[i] = (gchar)(rnd64() & 0xff);
    }
    static const gchar *mimes[] = {"text/html", "image/png", "text/css",
                                  "application/javascript", NULL};
    do_put(store, slot, mimes[rnd(G_N_ELEMENTS(mimes))], payload, length, keep_class);
    g_free(payload);
}

/* Cross-check the store against the model. Every URL ever put is in the
 * model, so the index size must equal the number of live entries and the
 * byte total must match exactly (no entry may outlive its file or vice
 * versa). */
static void check_stats(OfflineStore *store, const gchar *where) {
    gint has_count = 0;
    gint64 has_bytes = 0;
    for (guint i = 0; i < POOL; i++) {
        gchar *url = url_for(i);
        gboolean present = offline_store_has(store, url);
        if (present) {
            CHECK(model[i].live, "%s: url %u has() but model says evicted", where, i);
            has_count++;
            has_bytes += model[i].size;
        } else if (model[i].live) {
            /* Evicted behind our back: only legal if a put/set_limit ran. */
            model[i].live = FALSE;
            g_free(model[i].mime);
            model[i].mime = NULL;
        }
        g_free(url);
    }
    gint count = offline_store_count(store);
    gint64 bytes = offline_store_bytes(store);
    CHECK(count == has_count, "%s: count %d != present %d", where, count, has_count);
    CHECK(bytes == has_bytes, "%s: bytes %" G_GINT64_FORMAT " != present %"
          G_GINT64_FORMAT, where, bytes, has_bytes);
}

static void check_read(OfflineStore *store, guint slot, const gchar *where) {
    gchar *url = url_for(slot);
    if (offline_store_has(store, url)) {
        GBytes *data = offline_store_read(store, url);
        CHECK(data != NULL, "%s: has() but read() NULL for %u", where, slot);
        if (data != NULL) {
            gsize length = 0;
            const gchar *bytes = g_bytes_get_data(data, &length);
            CHECK((gint64)length == model[slot].size,
                  "%s: read size %" G_GSIZE_FORMAT " != model %" G_GINT64_FORMAT
                  " for %u", where, length, model[slot].size, slot);
            CHECK(hash_bytes(bytes, length) == model[slot].hash,
                  "%s: read content mismatch for %u", where, slot);
            g_bytes_unref(data);
        }
        gchar *mime = offline_store_mime_of(store, url);
        CHECK(g_strcmp0(mime, model[slot].mime) == 0,
              "%s: mime '%s' != model '%s' for %u", where,
              mime != NULL ? mime : "(null)",
              model[slot].mime != NULL ? model[slot].mime : "(null)", slot);
        g_free(mime);
    }
    g_free(url);
}

/* Callbacks for the visit/remove API tests. */
static gboolean match_url_contains(const gchar *url, const gchar *mime,
                                   gpointer user_data) {
    return strstr(url, (const gchar *)user_data) != NULL;
}

static gboolean match_mime_prefix(const gchar *url, const gchar *mime,
                                  gpointer user_data) {
    return g_str_has_prefix(mime != NULL ? mime : "", (const gchar *)user_data);
}

static void sum_size_visit(const gchar *url, const gchar *mime, gint64 size,
                           gpointer user_data) {
    *(gint64 *)user_data += size;
}

/* Free + reopen on the same directory: reload must reproduce count/bytes
 * and every surviving entry's content exactly. */
static OfflineStore *reload_store(OfflineStore *store, const gchar *base_dir,
                                  gint64 limit) {
    check_stats(store, "before reload");
    gint count_before = offline_store_count(store);
    gint64 bytes_before = offline_store_bytes(store);
    guint64 hashes[POOL];
    gint64 sizes[POOL];
    for (guint i = 0; i < POOL; i++) {
        gchar *url = url_for(i);
        hashes[i] = 0;
        sizes[i] = -1;
        if (offline_store_has(store, url)) {
            sizes[i] = model[i].size;
            GBytes *data = offline_store_read(store, url);
            if (data != NULL) {
                gsize length = 0;
                const gchar *bytes = g_bytes_get_data(data, &length);
                hashes[i] = hash_bytes(bytes, length);
                g_bytes_unref(data);
            }
        }
        g_free(url);
    }
    offline_store_free(store);
    OfflineStore *fresh = offline_store_new(base_dir, limit);
    CHECK(offline_store_count(fresh) == count_before,
          "reload: count %d != %d", offline_store_count(fresh), count_before);
    CHECK(offline_store_bytes(fresh) == bytes_before,
          "reload: bytes %" G_GINT64_FORMAT " != %" G_GINT64_FORMAT,
          offline_store_bytes(fresh), bytes_before);
    for (guint i = 0; i < POOL; i++) {
        gchar *url = url_for(i);
        gboolean present = offline_store_has(fresh, url);
        CHECK(present == (sizes[i] >= 0), "reload: presence changed for %u", i);
        if (present && sizes[i] >= 0) {
            GBytes *data = offline_store_read(fresh, url);
            CHECK(data != NULL, "reload: read NULL for %u", i);
            if (data != NULL) {
                gsize length = 0;
                const gchar *bytes = g_bytes_get_data(data, &length);
                CHECK((gint64)length == sizes[i], "reload: size changed for %u", i);
                CHECK(hash_bytes(bytes, length) == hashes[i],
                      "reload: content changed for %u", i);
                g_bytes_unref(data);
            }
            gchar *mime = offline_store_mime_of(fresh, url);
            CHECK(g_strcmp0(mime, model[i].mime) == 0, "reload: mime changed for %u", i);
            g_free(mime);
        }
        g_free(url);
    }
    return fresh;
}

/* Counts payload files in the cache directory (everything but index.tsv). */
static guint count_payload_files(const gchar *dir_path) {
    GDir *dir = g_dir_open(dir_path, 0, NULL);
    if (dir == NULL) {
        return 0;
    }
    guint count = 0;
    const gchar *name;
    while ((name = g_dir_read_name(dir)) != NULL) {
        if (strcmp(name, "index.tsv") == 0) {
            continue;
        }
        gchar *path = g_build_filename(dir_path, name, NULL);
        GStatBuf st;
        if (g_stat(path, &st) == 0 && S_ISREG(st.st_mode)) {
            count++;
        }
        g_free(path);
    }
    g_dir_close(dir);
    return count;
}

static void remove_tree(const gchar *path) {
    GDir *dir = g_dir_open(path, 0, NULL);
    if (dir != NULL) {
        const gchar *name;
        while ((name = g_dir_read_name(dir)) != NULL) {
            gchar *child = g_build_filename(path, name, NULL);
            if (g_file_test(child, G_FILE_TEST_IS_DIR)) {
                remove_tree(child);
            } else {
                g_remove(child);
            }
            g_free(child);
        }
        g_dir_close(dir);
    }
    g_rmdir(path);
}

/* Deliberate worst case for eviction: an empty store is filled with
 * high-keep entries and then one big low-keep entry pushes it over the
 * limit, so eviction has to drop the entry that was just inserted. */
static void trigger_evict_new_entry(OfflineStore *store) {
    offline_store_clear(store);
    model_clear_all();
    gint64 limit = offline_store_limit(store);
    gsize fill_length = (gsize)(limit / 8) + 1;
    gchar *fill = g_malloc(fill_length);
    memset(fill, 0x5a, fill_length);
    for (guint i = 0; i < 4; i++) {
        do_put(store, POOL - 1 - i, "text/html", fill, fill_length, 7);
    }
    g_free(fill);

    gsize big_length = (gsize)(limit / 2) + 1024;
    gchar *big = g_malloc(big_length);
    memset(big, 0xa5, big_length);
    gboolean stored = do_put(store, 0, "text/html", big, big_length, 0);
    g_free(big);

    /* The just-inserted lowest-keep entry must be the first victim, and put
     * must report that it did not stay in the store. */
    CHECK(!stored, "evict-new: put reported success although its entry was evicted");
    gchar *url = url_for(0);
    CHECK(!offline_store_has(store, url), "evict-new: lowest-keep entry survived");
    g_free(url);
    for (guint i = 0; i < 4; i++) {
        url = url_for(POOL - 1 - i);
        CHECK(offline_store_has(store, url),
              "evict-new: high-keep entry %u was evicted instead", POOL - 1 - i);
        g_free(url);
    }
}

/* Keep-class order: shrinking the limit must evict low-keep entries first,
 * and a high-keep put must evict lower classes rather than itself. */
static void check_eviction_policy(OfflineStore *store) {
    offline_store_clear(store);
    model_clear_all();
    gint64 original = offline_store_limit(store);
    offline_store_set_limit(store, 8 * 1024 * 1024);
    gsize length = 1024 * 1024;
    gchar *payload = g_malloc(length);
    memset(payload, 0x11, length);

    for (guint i = 0; i < 4; i++) {
        CHECK(do_put(store, i, "text/html", payload, length, 1),
              "evict-policy: fill put %u failed", i);
        g_usleep(2000); /* distinct timestamps, oldest-first is observable */
    }
    offline_store_set_limit(store, 2 * 1024 * 1024);
    gchar *urls[4];
    for (guint i = 0; i < 4; i++) {
        urls[i] = url_for(i);
    }
    CHECK(!offline_store_has(store, urls[0]), "evict-policy: oldest entry survived");
    CHECK(!offline_store_has(store, urls[1]), "evict-policy: second oldest survived");
    CHECK(offline_store_has(store, urls[2]), "evict-policy: newer entry evicted");
    CHECK(offline_store_has(store, urls[3]), "evict-policy: newest entry evicted");

    /* keep class 7 beats keep class 1, even though it is newer. */
    CHECK(do_put(store, 10, "text/html", payload, length, 7),
          "evict-policy: high-keep put failed");
    gchar *u10 = url_for(10);
    CHECK(offline_store_has(store, u10), "evict-policy: high-keep entry evicted by itself");
    g_free(u10);
    CHECK(!offline_store_has(store, urls[2]), "evict-policy: low-keep not evicted first");
    CHECK(offline_store_has(store, urls[3]), "evict-policy: low-keep eviction took the wrong one");

    CHECK(do_put(store, 11, "text/html", payload, length, 7),
          "evict-policy: second high-keep put failed");
    CHECK(!offline_store_has(store, urls[3]), "evict-policy: last low-keep survived");
    for (guint i = 0; i < 4; i++) {
        g_free(urls[i]);
    }
    g_free(payload);
    offline_store_set_limit(store, original);
    check_stats(store, "evict-policy");
}

/* remove_matching: only matching entries go, a payload file shared by
 * identical content survives until its last reference, the index is
 * compacted and the freed byte count is exact. */
static OfflineStore *check_remove_matching(OfflineStore *store, const gchar *base_dir) {
    offline_store_clear(store);
    model_clear_all();
    gint64 original = offline_store_limit(store);
    offline_store_set_limit(store, 4 * 1024 * 1024);

    gchar image[2048];
    for (gsize i = 0; i < sizeof image; i++) {
        image[i] = (gchar)(i * 31 + 7);
    }
    const gchar *html = "<html><body><div class=\"course\">page</div></body></html>";
    for (guint slot = 0; slot < 3; slot++) {
        CHECK(do_put(store, slot, "image/png", image, sizeof image, 2),
              "remove: image put %u failed", slot);
    }
    CHECK(do_put(store, 3, "text/html", html, strlen(html), 5),
          "remove: html put failed");

    gint64 visited = 0;
    offline_store_visit_entries(store, sum_size_visit, &visited);
    CHECK(visited == offline_store_bytes(store),
          "visit: summed %" G_GINT64_FORMAT " != store %" G_GINT64_FORMAT,
          visited, offline_store_bytes(store));

    gchar *dir_path = g_build_filename(base_dir, "offline-cache", NULL);
    CHECK(count_payload_files(dir_path) == 2,
          "remove: expected 2 payload files (shared image + html)");

    gint64 freed = offline_store_remove_matching(store, match_url_contains, "/course/0/");
    CHECK(freed == (gint64)sizeof image,
          "remove: freed %" G_GINT64_FORMAT ", expected %" G_GSIZE_FORMAT,
          freed, sizeof image);
    CHECK(offline_store_count(store) == 3, "remove: count %d after one removal",
          offline_store_count(store));
    CHECK(count_payload_files(dir_path) == 2,
          "remove: shared file deleted with its first reference");
    check_read(store, 1, "remove shared survivor");
    check_read(store, 2, "remove shared survivor");

    freed = offline_store_remove_matching(store, match_url_contains, "/course/1/");
    CHECK(freed == (gint64)sizeof image, "remove: second shared entry freed wrong");
    CHECK(count_payload_files(dir_path) == 2,
          "remove: shared file deleted before its last reference");
    check_read(store, 2, "remove last shared survivor");

    freed = offline_store_remove_matching(store, match_mime_prefix, "image/");
    CHECK(freed == (gint64)sizeof image, "remove: last image freed wrong");
    CHECK(offline_store_count(store) == 1, "remove: count %d after image purge",
          offline_store_count(store));
    CHECK(count_payload_files(dir_path) == 1,
          "remove: last reference did not delete the image file");
    check_read(store, 3, "remove html survivor");

    freed = offline_store_remove_matching(store, match_mime_prefix, "image/");
    CHECK(freed == 0, "remove: nothing matched but %" G_GINT64_FORMAT " freed", freed);

    store = reload_store(store, base_dir, offline_store_limit(store));
    check_read(store, 3, "remove after reload");
    g_free(dir_path);
    offline_store_set_limit(store, original);
    offline_store_clear(store);
    model_clear_all();
    return store;
}

/* TTL: an entry older than 30 days is evicted before fresh entries even when
 * its keep class is higher. Loading alone never deletes: the TTL only
 * reorders eviction, there is no timer. */
static void check_ttl_eviction(const gchar *base_dir) {
    gchar *dir_path = g_strdup_printf("%s-ttl", base_dir);
    gchar *cache_dir = g_build_filename(dir_path, "offline-cache", NULL);
    g_mkdir_with_parents(cache_dir, 0700);
    gint64 now = g_get_real_time() / 1000;
    const gchar *urls[] = {
        "https://elms.sti.edu/ttl/expired",
        "https://elms.sti.edu/ttl/fresh-old",
        "https://elms.sti.edu/ttl/fresh-new",
    };
    /* The expired entry has the highest keep class, the fresh ones the
     * lowest: without the TTL the expired one would survive. */
    gint64 times[] = {now - OFFLINE_STORE_TTL_MS - 1000, now - 2000, now - 1000};
    gint keep[] = {7, 0, 0};
    GString *index = g_string_new(NULL);
    for (guint i = 0; i < G_N_ELEMENTS(urls); i++) {
        gchar *name = g_compute_checksum_for_string(G_CHECKSUM_SHA1, urls[i], -1);
        gchar *path = g_build_filename(cache_dir, name, NULL);
        gchar *payload = g_malloc0(1024);
        g_file_set_contents(path, payload, 1024, NULL);
        g_free(payload);
        g_string_append_printf(index,
            "%s\t%s\ttext/html\t%" G_GINT64_FORMAT "\t1024\t%d\t0\n",
            urls[i], name, times[i], keep[i]);
        g_free(path);
        g_free(name);
    }
    gchar *index_path = g_build_filename(cache_dir, "index.tsv", NULL);
    g_file_set_contents(index_path, index->str, (gssize)index->len, NULL);
    g_string_free(index, TRUE);

    OfflineStore *store = offline_store_new(dir_path, 3 * 1024);
    CHECK(offline_store_count(store) == 3,
          "ttl: loading without pressure dropped %d entries",
          3 - offline_store_count(store));
    offline_store_set_limit(store, 2 * 1024);
    CHECK(!offline_store_has(store, urls[0]),
          "ttl: expired high-keep entry survived a fresh low-keep one");
    CHECK(offline_store_has(store, urls[1]), "ttl: fresh entry evicted");
    CHECK(offline_store_has(store, urls[2]), "ttl: fresh entry evicted");
    offline_store_free(store);

    g_free(index_path);
    g_free(cache_dir);
    remove_tree(dir_path);
    g_free(dir_path);
}

/* Reload after a put-driven eviction: the evicted URL's last index line points
 * at a payload file still shared with a live URL, so a loader that only trusts
 * "last line wins + file exists" would resurrect it. The eviction tombstone
 * must keep it gone while the live shared entry stays readable. */
static void check_reload_after_eviction(const gchar *base_dir) {
    gchar *dir_path = g_strdup_printf("%s-reload-evict", base_dir);
    OfflineStore *store = offline_store_new(dir_path, 4096);
    gchar payload[2048];
    memset(payload, 0x42, sizeof payload);
    gchar other[2048];
    memset(other, 0x24, sizeof other);
    const gchar *url_a = "https://elms.sti.edu/evict/A";
    const gchar *url_b = "https://elms.sti.edu/evict/B";
    const gchar *url_c = "https://elms.sti.edu/evict/C";

    GBytes *bytes_a = g_bytes_new(payload, sizeof payload);
    CHECK(offline_store_put(store, url_a, "image/png", bytes_a, 5), "reload-evict: put A");
    g_usleep(2000); /* distinct timestamps: A is unambiguously the oldest */
    GBytes *bytes_b = g_bytes_new(payload, sizeof payload); /* same file as A */
    CHECK(offline_store_put(store, url_b, "image/png", bytes_b, 5), "reload-evict: put B");
    g_usleep(2000);
    GBytes *bytes_c = g_bytes_new(other, sizeof other);
    CHECK(offline_store_put(store, url_c, "image/png", bytes_c, 7), "reload-evict: put C");
    g_bytes_unref(bytes_a);
    g_bytes_unref(bytes_b);
    g_bytes_unref(bytes_c);

    CHECK(!offline_store_has(store, url_a), "reload-evict: A was not evicted");
    CHECK(offline_store_has(store, url_b), "reload-evict: B lost before reload");
    offline_store_free(store);

    store = offline_store_new(dir_path, 4096);
    CHECK(!offline_store_has(store, url_a), "reload-evict: evicted A resurrected");
    CHECK(offline_store_has(store, url_b), "reload-evict: live shared B lost");
    GBytes *read = offline_store_read(store, url_b);
    gsize read_length = 0;
    const gchar *read_data = read != NULL ? g_bytes_get_data(read, &read_length) : NULL;
    CHECK(read != NULL && read_length == sizeof payload
          && memcmp(read_data, payload, sizeof payload) == 0,
          "reload-evict: B content changed");
    if (read != NULL) {
        g_bytes_unref(read);
    }
    offline_store_free(store);
    remove_tree(dir_path);
    g_free(dir_path);
}

/* Re-putting the same URL appends index lines; periodic compaction must keep
 * index.tsv bounded and the entry readable after an actual reload. */
static OfflineStore *check_index_compaction(OfflineStore *store, const gchar *base_dir) {
    offline_store_clear(store);
    model_clear_all();
    gchar payload[512];
    memset(payload, 0x7e, sizeof payload);
    for (guint i = 0; i < 600; i++) {
        CHECK(do_put(store, 0, "text/html", payload, sizeof payload, 3),
              "compaction: put %u failed", i);
    }
    gchar *index_path = g_build_filename(base_dir, "offline-cache", "index.tsv", NULL);
    gchar *contents = NULL;
    CHECK(g_file_get_contents(index_path, &contents, NULL, NULL),
          "compaction: index.tsv missing");
    guint lines = 0;
    if (contents != NULL) {
        for (gchar *line = contents; *line != '\0';) {
            gchar *newline = strchr(line, '\n');
            if (newline == NULL) {
                break;
            }
            lines++;
            line = newline + 1;
        }
    }
    g_free(contents);
    g_free(index_path);
    CHECK(lines < 350, "compaction: index.tsv still has %u lines", lines);
    /* The comment above only holds if the compacted index loads back. */
    store = reload_store(store, base_dir, offline_store_limit(store));
    check_read(store, 0, "compaction after reload");
    return store;
}

/* Account switch: demote_all(-1) must lower every entry's keep class and
 * persist it, so a reload keeps the demoted order. */
static OfflineStore *check_demote_all(OfflineStore *store, const gchar *base_dir) {
    offline_store_clear(store);
    model_clear_all();
    gchar payload[256];
    memset(payload, 0x31, sizeof payload);
    CHECK(do_put(store, 0, "text/html", payload, sizeof payload, 7),
          "demote: high-keep put failed");
    CHECK(do_put(store, 1, "text/html", payload, sizeof payload, 3),
          "demote: low-keep put failed");
    offline_store_demote_all(store, -1);
    store = reload_store(store, base_dir, offline_store_limit(store));
    gchar *index_path = g_build_filename(base_dir, "offline-cache", "index.tsv", NULL);
    gchar *contents = NULL;
    CHECK(g_file_get_contents(index_path, &contents, NULL, NULL),
          "demote: index.tsv missing");
    guint lines = 0;
    guint demoted = 0;
    if (contents != NULL) {
        gchar **split = g_strsplit(contents, "\n", -1);
        for (gchar **line = split; *line != NULL; line++) {
            if ((*line)[0] == '\0') {
                continue;
            }
            lines++;
            gchar **fields = g_strsplit(*line, "\t", -1);
            if (g_strv_length(fields) >= 6 && g_strcmp0(fields[5], "-1") == 0) {
                demoted++;
            }
            g_strfreev(fields);
        }
        g_strfreev(split);
    }
    g_free(contents);
    g_free(index_path);
    CHECK(lines == 2, "demote: index has %u lines, expected 2", lines);
    CHECK(demoted == lines, "demote: only %u of %u entries demoted", demoted, lines);
    return store;
}

/* An index written by an older version (6 columns, opaque file name) must
 * keep loading: the trailing encoding column defaults to 0 (raw bytes). */
static void check_legacy_index(const gchar *base_dir) {
    gchar *dir_path = g_strdup_printf("%s-legacy", base_dir);
    gchar *cache_dir = g_build_filename(dir_path, "offline-cache", NULL);
    g_mkdir_with_parents(cache_dir, 0700);
    const gchar *url = "https://elms.sti.edu/course/0/legacy-page";
    gchar *name = g_compute_checksum_for_string(G_CHECKSUM_SHA1, url, -1);
    gchar *path = g_build_filename(cache_dir, name, NULL);
    const gchar *payload = "<html><body>legacy page</body></html>";
    gsize length = strlen(payload);
    g_file_set_contents(path, payload, (gssize)length, NULL);
    gchar *index_path = g_build_filename(cache_dir, "index.tsv", NULL);
    gchar *line = g_strdup_printf("%s\t%s\ttext/html\t1234\t%" G_GSIZE_FORMAT "\t3\n",
                                 url, name, length);
    g_file_set_contents(index_path, line, -1, NULL);

    OfflineStore *store = offline_store_new(dir_path, 1024 * 1024);
    CHECK(offline_store_has(store, url), "legacy: entry not loaded");
    GBytes *data = offline_store_read(store, url);
    gsize read_length = 0;
    const gchar *bytes = data != NULL ? g_bytes_get_data(data, &read_length) : NULL;
    CHECK(data != NULL && read_length == length && memcmp(bytes, payload, length) == 0,
          "legacy: payload mismatch");
    if (data != NULL) {
        g_bytes_unref(data);
    }
    offline_store_free(store);

    g_free(line);
    g_free(index_path);
    g_free(path);
    g_free(name);
    g_free(cache_dir);
    remove_tree(dir_path);
    g_free(dir_path);
}

/* An index with a legacy compressed payload (encoding 1) must stay readable
 * whatever wrapper the writer used - gzip, zlib or raw deflate - whether or
 * not the zstd dictionary is installed: zlib is kept for legacy entries. The
 * index line carries the plain length, like every platform now writes. */
static void check_legacy_compressed_index(const gchar *base_dir, const gchar *tag,
                                          gchar *(*encode)(const gchar *, gsize,
                                                           gsize *)) {
    gchar *dir_path = g_strdup_printf("%s-legacy-%s", base_dir, tag);
    gchar *cache_dir = g_build_filename(dir_path, "offline-cache", NULL);
    g_mkdir_with_parents(cache_dir, 0700);
    gchar *url = g_strdup_printf("https://elms.sti.edu/course/0/legacy-%s-page", tag);
    const gchar *payload = "<html><body><div class=\"course\">legacy compressed page"
                           "</div></body></html>";
    gsize length = strlen(payload);
    gsize encoded_length = 0;
    gchar *encoded = encode(payload, length, &encoded_length);
    CHECK(encoded != NULL, "legacy-%s: compression helper failed", tag);
    if (encoded != NULL) {
        gchar *name = g_compute_checksum_for_data(G_CHECKSUM_SHA1,
                                                 (const guchar *)encoded, encoded_length);
        gchar *path = g_build_filename(cache_dir, name, NULL);
        g_file_set_contents(path, encoded, (gssize)encoded_length, NULL);
        gchar *index_path = g_build_filename(cache_dir, "index.tsv", NULL);
        gchar *line = g_strdup_printf("%s\t%s\ttext/html\t1234\t%" G_GSIZE_FORMAT
                                     "\t3\t1\n", url, name, length);
        g_file_set_contents(index_path, line, -1, NULL);

        OfflineStore *store = offline_store_new(dir_path, 1024 * 1024);
        CHECK(offline_store_has(store, url), "legacy-%s: entry not loaded", tag);
        GBytes *data = offline_store_read(store, url);
        gsize read_length = 0;
        const gchar *bytes = data != NULL ? g_bytes_get_data(data, &read_length) : NULL;
        CHECK(data != NULL && read_length == length
              && memcmp(bytes, payload, length) == 0,
              "legacy-%s: payload mismatch", tag);
        if (data != NULL) {
            g_bytes_unref(data);
        }
        offline_store_free(store);

        g_free(line);
        g_free(index_path);
        g_free(path);
        g_free(name);
        g_free(encoded);
    }
    g_free(url);
    g_free(cache_dir);
    remove_tree(dir_path);
    g_free(dir_path);
}

static void check_legacy_gzip_index(const gchar *base_dir) {
    check_legacy_compressed_index(base_dir, "gz", gzip_bytes);
}

static void check_legacy_zlib_index(const gchar *base_dir) {
    check_legacy_compressed_index(base_dir, "zlib", zlib_bytes);
}

static void check_legacy_raw_deflate_index(const gchar *base_dir) {
    check_legacy_compressed_index(base_dir, "raw", raw_deflate_bytes);
}

/* A raw deflate stream can begin with bytes that look like a zlib header:
 * the stored-block header 0x78 is a valid zlib CMF byte and 0x9c its FCHECK.
 * The reader must retry headerless instead of dropping the entry. */
static void check_zlib_lookalike_raw_index(const gchar *base_dir) {
    gsize body = 156; /* LEN is fixed by the header bytes: 0x9c 0x00 */
    gchar *payload = g_malloc(body);
    for (gsize i = 0; i < body; i++) {
        payload[i] = (gchar)('a' + (gint)(i % 26));
    }
    gsize stream_length = 5 + body + 5;
    gchar *stream = g_malloc(stream_length);
    stream[0] = (gchar)0x78; /* BFINAL=0, BTYPE=stored, padding */
    stream[1] = (gchar)0x9c; /* LEN low byte; also the zlib FCHECK */
    stream[2] = (gchar)0x00; /* LEN high byte */
    stream[3] = (gchar)0x63; /* NLEN = one's complement of 0x009c */
    stream[4] = (gchar)0xff;
    memcpy(stream + 5, payload, body);
    stream[5 + body] = (gchar)0x01; /* final empty stored block */
    stream[6 + body] = (gchar)0x00;
    stream[7 + body] = (gchar)0x00;
    stream[8 + body] = (gchar)0xff;
    stream[9 + body] = (gchar)0xff;

    gchar *dir_path = g_strdup_printf("%s-raw-zlib-like", base_dir);
    gchar *cache_dir = g_build_filename(dir_path, "offline-cache", NULL);
    g_mkdir_with_parents(cache_dir, 0700);
    const gchar *url = "https://elms.sti.edu/course/0/raw-zlib-lookalike";
    gchar *name = g_compute_checksum_for_data(G_CHECKSUM_SHA1,
                                             (const guchar *)stream, stream_length);
    gchar *path = g_build_filename(cache_dir, name, NULL);
    g_file_set_contents(path, stream, (gssize)stream_length, NULL);
    gchar *index_path = g_build_filename(cache_dir, "index.tsv", NULL);
    gchar *line = g_strdup_printf("%s\t%s\ttext/html\t1234\t%" G_GSIZE_FORMAT
                                 "\t3\t1\n", url, name, body);
    g_file_set_contents(index_path, line, -1, NULL);

    OfflineStore *store = offline_store_new(dir_path, 1024 * 1024);
    CHECK(offline_store_has(store, url), "raw-zlib-like: entry not loaded");
    GBytes *data = offline_store_read(store, url);
    gsize read_length = 0;
    const gchar *bytes = data != NULL ? g_bytes_get_data(data, &read_length) : NULL;
    CHECK(data != NULL && read_length == body && memcmp(bytes, payload, body) == 0,
          "raw-zlib-like: payload mismatch");
    if (data != NULL) {
        g_bytes_unref(data);
    }
    offline_store_free(store);

    g_free(line);
    g_free(index_path);
    g_free(path);
    g_free(name);
    g_free(cache_dir);
    remove_tree(dir_path);
    g_free(dir_path);
    g_free(stream);
    g_free(payload);
}

/* An index with CRLF line endings (saved on Windows, copied over a text-mode
 * channel) must parse: the trailing \r belongs to the line ending, not to the
 * last field. */
static void check_crlf_index(const gchar *base_dir) {
    gchar *dir_path = g_strdup_printf("%s-crlf", base_dir);
    gchar *cache_dir = g_build_filename(dir_path, "offline-cache", NULL);
    g_mkdir_with_parents(cache_dir, 0700);
    const gchar *url = "https://elms.sti.edu/course/0/crlf-page";
    const gchar *payload = "<html><body>crlf page</body></html>";
    gsize length = strlen(payload);
    gchar *name = g_compute_checksum_for_string(G_CHECKSUM_SHA1, url, -1);
    gchar *path = g_build_filename(cache_dir, name, NULL);
    g_file_set_contents(path, payload, (gssize)length, NULL);
    gchar *index_path = g_build_filename(cache_dir, "index.tsv", NULL);
    gchar *line = g_strdup_printf("%s\t%s\ttext/html\t1234\t%" G_GSIZE_FORMAT
                                 "\t3\t0\r\n", url, name, length);
    g_file_set_contents(index_path, line, -1, NULL);

    OfflineStore *store = offline_store_new(dir_path, 1024 * 1024);
    CHECK(offline_store_has(store, url), "crlf: entry not loaded");
    gchar *mime = offline_store_mime_of(store, url);
    CHECK(g_strcmp0(mime, "text/html") == 0, "crlf: mime '%s'",
          mime != NULL ? mime : "(null)");
    g_free(mime);
    GBytes *data = offline_store_read(store, url);
    gsize read_length = 0;
    const gchar *bytes = data != NULL ? g_bytes_get_data(data, &read_length) : NULL;
    CHECK(data != NULL && read_length == length
          && memcmp(bytes, payload, length) == 0,
          "crlf: payload mismatch");
    if (data != NULL) {
        g_bytes_unref(data);
    }
    offline_store_free(store);

    g_free(line);
    g_free(index_path);
    g_free(path);
    g_free(name);
    g_free(cache_dir);
    remove_tree(dir_path);
    g_free(dir_path);
}

/* Compression + dedupe: a text page must come back byte-identical after a
 * reload, two URLs with the same content must share one file, and evicting
 * one of them must not delete that shared file. */
static OfflineStore *check_compression_dedupe(OfflineStore *store, const gchar *base_dir) {
    offline_store_clear(store);
    model_clear_all();
    gint64 original = offline_store_limit(store);

    GString *page = g_string_new("<!DOCTYPE html><html><head><title>Course</title></head><body>");
    for (guint i = 0; i < 200; i++) {
        g_string_append_printf(
            page,
            "<div class=\"section\"><a href=\"https://elms.sti.edu/course/%u\">Lesson %u</a></div>\n",
            i, i);
    }
    g_string_append(page, "</body></html>");
    gsize page_length = page->len;
    CHECK(do_put(store, 0, "text/html", page->str, page_length, 7), "gz: put A failed");
    CHECK(do_put(store, 1, "text/html", page->str, page_length, 7), "gz: put B failed");
    gchar *url_a = url_for(0);
    gchar *url_b = url_for(1);

    gchar *dir_path = g_build_filename(base_dir, "offline-cache", NULL);
    guint files = count_payload_files(dir_path);
    CHECK(files == 1, "dedupe: %u files for two identical payloads", files);

    /* The stored file is compressed and smaller than the page; the index
     * says which encoder was used (2 = zstd+dictionary, 1 = gzip fallback). */
    gboolean has_dict = offline_store_has_dictionary(store);
    const gchar *expected_code = has_dict ? "2" : "1";
    gchar *index_path = g_build_filename(dir_path, "index.tsv", NULL);
    gchar *contents = NULL;
    CHECK(g_file_get_contents(index_path, &contents, NULL, NULL),
          "compression: index.tsv missing");
    if (contents != NULL) {
        gchar **lines = g_strsplit(contents, "\n", -1);
        gboolean saw_encoded = FALSE;
        gint64 stored_size = -1;
        for (gchar **line = lines; *line != NULL; line++) {
            gchar **fields = g_strsplit(*line, "\t", -1);
            if (g_strv_length(fields) >= 7 && g_strcmp0(fields[0], url_a) == 0
                && g_strcmp0(fields[6], expected_code) == 0) {
                saw_encoded = TRUE;
                gchar *file_path = g_build_filename(dir_path, fields[1], NULL);
                GStatBuf st;
                if (g_stat(file_path, &st) == 0) {
                    stored_size = (gint64)st.st_size;
                }
                g_free(file_path);
            }
            g_strfreev(fields);
        }
        g_strfreev(lines);
        CHECK(saw_encoded, "compression: text entry not marked encoding=%s",
              expected_code);
        CHECK(stored_size > 0 && (gsize)stored_size < page_length,
              "compression: stored %" G_GINT64_FORMAT "B for a %" G_GSIZE_FORMAT "B page",
              stored_size, page_length);
        gsize gzip_length = 0;
        gchar *gzip = gzip_bytes(page->str, page_length, &gzip_length);
        g_print("compression: text page %" G_GSIZE_FORMAT "B -> %" G_GINT64_FORMAT
                "B on disk (%s), gzip would be %" G_GSIZE_FORMAT
                "B, 2 urls share 1 file\n",
                page_length, stored_size, has_dict ? "zstd+dict" : "gzip",
                gzip_length);
        g_free(gzip);
    }
    g_free(contents);

    /* Byte-identical round-trip after a reload (read() checks the hash). */
    store = reload_store(store, base_dir, offline_store_limit(store));
    check_read(store, 0, "compression reload");
    check_read(store, 1, "compression reload");

    /* Evicting one URL must keep the shared file for the other one. */
    offline_store_set_limit(store, (gint64)page_length);
    gint live = (offline_store_has(store, url_a) ? 1 : 0)
                + (offline_store_has(store, url_b) ? 1 : 0);
    CHECK(live == 1, "dedupe: %d entries survived eviction of one", live);
    files = count_payload_files(dir_path);
    CHECK(files == 1, "dedupe: shared file deleted with the first entry");
    check_read(store, offline_store_has(store, url_a) ? 0 : 1, "dedupe after eviction");

    /* Index replay order: A was re-put before B got A's old content, so the
     * lines are A->F, A->G, B->F. Loading must not delete F when A's old line
     * is superseded, because B's later line still references it. */
    offline_store_clear(store);
    model_clear_all();
    gchar *other = g_strdup("<!DOCTYPE html><html><body>other page</body></html>");
    CHECK(do_put(store, 0, "text/html", page->str, page_length, 7), "replay: put A=F failed");
    CHECK(do_put(store, 0, "text/html", other, strlen(other), 7), "replay: put A=G failed");
    CHECK(do_put(store, 1, "text/html", page->str, page_length, 7), "replay: put B=F failed");
    store = reload_store(store, base_dir, offline_store_limit(store));
    CHECK(offline_store_has(store, url_b), "replay: B lost its shared file");
    check_read(store, 1, "replay");
    g_free(other);

    /* A tiny payload cannot beat the compressor's frame overhead: it must be
     * stored raw (code 0) instead of being expanded. */
    const gchar *tiny = "<p>hi</p>";
    gsize tiny_length = strlen(tiny);
    CHECK(do_put(store, 2, "text/html", tiny, tiny_length, 7), "raw: put failed");
    gchar *url_tiny = url_for(2);
    gboolean raw_seen = FALSE;
    gint64 tiny_stored = -1;
    if (g_file_get_contents(index_path, &contents, NULL, NULL)) {
        gchar **lines = g_strsplit(contents, "\n", -1);
        for (gchar **line = lines; *line != NULL; line++) {
            gchar **fields = g_strsplit(*line, "\t", -1);
            if (g_strv_length(fields) >= 7 && g_strcmp0(fields[0], url_tiny) == 0
                && g_strcmp0(fields[6], "0") == 0) {
                raw_seen = TRUE;
                gchar *file_path = g_build_filename(dir_path, fields[1], NULL);
                GStatBuf st;
                if (g_stat(file_path, &st) == 0) {
                    tiny_stored = (gint64)st.st_size;
                }
                g_free(file_path);
            }
            g_strfreev(fields);
        }
        g_strfreev(lines);
        g_free(contents);
    }
    CHECK(raw_seen, "raw: tiny text payload not stored with code 0");
    CHECK(tiny_stored == (gint64)tiny_length,
          "raw: stored %" G_GINT64_FORMAT "B for a %" G_GSIZE_FORMAT "B payload",
          tiny_stored, tiny_length);
    check_read(store, 2, "raw");
    g_free(url_tiny);
    g_free(index_path);

    g_free(url_a);
    g_free(url_b);
    g_free(dir_path);
    offline_store_set_limit(store, original);
    offline_store_clear(store);
    model_clear_all();
    g_string_free(page, TRUE);
    return store;
}

static void run_round(guint seed, guint round, guint ops) {
    gchar *base_dir = g_strdup_printf("%s/sti-store-stress-%u-%u",
                                     g_get_tmp_dir(), seed, round);
    remove_tree(base_dir);
    check_legacy_index(base_dir);
    check_legacy_gzip_index(base_dir);
    check_legacy_zlib_index(base_dir);
    check_legacy_raw_deflate_index(base_dir);
    check_zlib_lookalike_raw_index(base_dir);
    check_crlf_index(base_dir);
    gint64 limit = 128 * 1024 + (gint64)rnd(512 * 1024);
    OfflineStore *store = offline_store_new(base_dir, limit);
    if (round == 0) {
        g_print("dictionary: %s\n",
                offline_store_has_dictionary(store) ? "zstd+dict" : "absent (gzip)");
    }
    model_clear_all();
    store = check_index_compaction(store, base_dir);
    store = check_demote_all(store, base_dir);
    store = check_compression_dedupe(store, base_dir);
    check_ttl_eviction(base_dir);
    check_reload_after_eviction(base_dir);
    store = check_remove_matching(store, base_dir);

    for (guint op = 0; op < ops; op++) {
        guint roll = rnd(100);
        if (roll < 60) {
            put_random(store, rnd(POOL), (gint)rnd(8));
        } else if (roll < 72) {
            check_read(store, rnd(POOL), "read");
        } else if (roll < 80) {
            check_stats(store, "stats");
        } else if (roll < 86) {
            /* A previous put may have evicted entries behind the model's
             * back; resync first, then has()/read() must agree with it. */
            check_stats(store, "has");
            check_read(store, rnd(POOL), "has");
        } else if (roll < 90) {
            /* Shrink the limit: eviction from inside set_limit. */
            gint64 new_limit = 16 * 1024 + (gint64)rnd(64 * 1024);
            offline_store_set_limit(store, new_limit);
            check_stats(store, "set_limit");
        } else if (roll < 92) {
            offline_store_clear(store);
            model_clear_all();
            check_stats(store, "clear");
        } else if (roll < 94) {
            store = reload_store(store, base_dir, offline_store_limit(store));
        } else if (roll < 96) {
            trigger_evict_new_entry(store);
            check_stats(store, "evict-new");
        } else if (roll < 98) {
            check_eviction_policy(store);
        } else {
            put_random(store, rnd(POOL), (gint)rnd(8));
            check_read(store, rnd(POOL), "put+read");
        }
    }
    store = reload_store(store, base_dir, offline_store_limit(store));
    check_stats(store, "final");
    offline_store_free(store);
    remove_tree(base_dir);
    g_free(base_dir);
}

int main(int argc, char **argv) {
    guint seed = argc > 1 ? (guint)g_ascii_strtoull(argv[1], NULL, 10) : 1;
    guint ops = argc > 2 ? (guint)g_ascii_strtoull(argv[2], NULL, 10) : 3000;
    guint rounds = argc > 3 ? (guint)g_ascii_strtoull(argv[3], NULL, 10) : 3;
    rng_state = (guint64)seed * G_GUINT64_CONSTANT(2654435761) + 1;
    if (rng_state == 0) {
        rng_state = 1;
    }
    for (guint round = 0; round < rounds; round++) {
        run_round(seed, round, ops);
    }
    if (failures != 0) {
        fprintf(stderr, "seed %u: %d failure(s)\n", seed, failures);
        return 1;
    }
    printf("seed %u: ok (%u rounds x %u ops)\n", seed, rounds, ops);
    return 0;
}
