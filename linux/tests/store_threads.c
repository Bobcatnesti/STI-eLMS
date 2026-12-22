/*
 * STI eLMS Cache - Linux
 *
 * Threaded stress test for OfflineStore: several threads put / read / has /
 * set_limit / clear concurrently while a barrier periodically cross-checks
 * the store against a per-thread model. Most URLs belong to exactly one
 * thread, so a successful read must always return that thread's latest
 * payload - a torn write or a lock held over the wrong section shows up as
 * a size/content mismatch. A few shared URLs are written by every thread;
 * their payloads carry a magic/length/checksum header so a torn or mixed
 * write is detected without a per-thread model.
 *
 * Not part of the main build:
 *
 *   cc -O1 -g -fsanitize=address,undefined -fno-omit-frame-pointer -I src \
 *      tests/store_threads.c src/offline_store.c \
 *      $(pkg-config --cflags --libs glib-2.0) -o store_threads_asan
 *   ./store_threads_asan <threads> <ops> <seed>
 *
 * ThreadSanitizer cannot see GLib's futex-based GMutex (it reports races
 * even for correctly locked counters), so TSan only helps with a
 * TSan-instrumented GLib; ASan/UBSan is the usable default here.
 */
#include "offline_store.h"

#include <glib/gstdio.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>

#define MAX_THREADS 8
#define SLOTS 12
/* URLs every thread writes to, exercising concurrent puts to one URL. */
#define SHARED_SLOTS 3
#define BARRIER_EVERY 64
#define SHARED_MAGIC G_GUINT64_CONSTANT(0x5348415245443031) /* "SHARED01" */
#define SHARED_HEADER 24

typedef struct {
    gboolean live;
    gint64 size;
    guint64 hash;
    gchar *mime;
} Model;

typedef struct {
    GMutex lock;
    GCond cond;
    gint count;
    gint generation;
    gint total;
} Barrier;

typedef struct Worker Worker;

struct Worker {
    OfflineStore *store;
    guint index;
    guint thread_count;
    guint ops;
    guint64 rng;
    Model model[SLOTS];
    Barrier *barrier;
    Worker *peers;
    gint failures;
};

static void fail(Worker *worker, const char *format, ...) {
    va_list args;
    worker->failures++;
    fprintf(stderr, "FAIL thread %u: ", worker->index);
    va_start(args, format);
    vfprintf(stderr, format, args);
    va_end(args);
    fprintf(stderr, "\n");
}

#define CHECK(worker, condition, ...)          \
    do {                                       \
        if (!(condition)) {                    \
            fail((worker), __VA_ARGS__);        \
        }                                      \
    } while (0)

static void barrier_wait(Barrier *barrier) {
    g_mutex_lock(&barrier->lock);
    gint generation = barrier->generation;
    barrier->count++;
    if (barrier->count == barrier->total) {
        barrier->count = 0;
        barrier->generation++;
        g_cond_broadcast(&barrier->cond);
    } else {
        while (generation == barrier->generation) {
            g_cond_wait(&barrier->cond, &barrier->lock);
        }
    }
    g_mutex_unlock(&barrier->lock);
}

static guint64 rnd64(Worker *worker) {
    guint64 x = worker->rng;
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    worker->rng = x;
    return x;
}

static guint rnd(Worker *worker, guint n) {
    return n == 0 ? 0 : (guint)(rnd64(worker) % n);
}

static guint64 hash_bytes(const gchar *data, gsize length) {
    guint64 hash = G_GUINT64_CONSTANT(0xcbf29ce484222325);
    for (gsize i = 0; i < length; i++) {
        hash ^= (guchar)data[i];
        hash *= G_GUINT64_CONSTANT(0x100000001b3);
    }
    return hash;
}

static gchar *url_for(guint thread, guint slot) {
    return g_strdup_printf("https://elms.sti.edu/thread/%u/page/%u", thread, slot);
}

static gchar *shared_url_for(guint slot) {
    return g_strdup_printf("https://elms.sti.edu/shared/page/%u", slot);
}

/* Self-describing payload for shared URLs: magic, body length, checksum. */
static gchar *make_shared_payload(Worker *worker, gsize *out_length) {
    gsize body = rnd(worker, 32 * 1024);
    *out_length = SHARED_HEADER + body;
    gchar *payload = g_malloc(*out_length);
    for (gsize i = 0; i < body; i++) {
        payload[SHARED_HEADER + i] = (gchar)(rnd64(worker) & 0xff);
    }
    guint64 magic = SHARED_MAGIC;
    guint64 length = body;
    guint64 checksum = hash_bytes(payload + SHARED_HEADER, body);
    memcpy(payload, &magic, sizeof magic);
    memcpy(payload + 8, &length, sizeof length);
    memcpy(payload + 16, &checksum, sizeof checksum);
    return payload;
}

static gboolean check_shared_payload(const gchar *data, gsize length) {
    if (data == NULL || length < SHARED_HEADER) {
        return FALSE;
    }
    guint64 magic, body_length, checksum;
    memcpy(&magic, data, sizeof magic);
    memcpy(&body_length, data + 8, sizeof body_length);
    memcpy(&checksum, data + 16, sizeof checksum);
    if (magic != SHARED_MAGIC || body_length != length - SHARED_HEADER) {
        return FALSE;
    }
    return hash_bytes(data + SHARED_HEADER, body_length) == checksum;
}

static void worker_op(Worker *worker) {
    guint slot = rnd(worker, SLOTS + SHARED_SLOTS);
    gboolean shared = slot >= SLOTS;
    guint roll = rnd(worker, 100);
    gchar *url = shared ? shared_url_for(slot - SLOTS)
                        : url_for(worker->index, slot);
    Model *model = shared ? NULL : &worker->model[slot];

    if (roll < 70) {
        static const gchar *mimes[] = {"text/html", "image/png", "text/css",
                                       "application/javascript"};
        const gchar *mime = mimes[rnd(worker, G_N_ELEMENTS(mimes))];
        if (shared) {
            gsize length;
            gchar *payload = make_shared_payload(worker, &length);
            GBytes *data = g_bytes_new(payload, length);
            offline_store_put(worker->store, url, mime, data,
                              (gint)rnd(worker, 8));
            g_bytes_unref(data);
            g_free(payload);
        } else {
            gsize length = rnd(worker, 64 * 1024);
            if (rnd(worker, 100) < 3) {
                length = 0;
            }
            gchar *payload = g_malloc(length > 0 ? length : 1);
            for (gsize i = 0; i < length; i++) {
                payload[i] = (gchar)(rnd64(worker) & 0xff);
            }
            GBytes *data = g_bytes_new(payload, length);
            gboolean stored = offline_store_put(worker->store, url, mime, data,
                                                (gint)rnd(worker, 8));
            g_bytes_unref(data);
            if (stored) {
                g_free(model->mime);
                model->mime = g_strdup(mime);
                model->size = (gint64)length;
                model->hash = hash_bytes(payload, length);
                model->live = TRUE;
            }
            g_free(payload);
        }
    } else if (roll < 90) {
        GBytes *data = offline_store_read(worker->store, url);
        if (data != NULL) {
            gsize length = 0;
            const gchar *bytes = g_bytes_get_data(data, &length);
            if (shared) {
                CHECK(worker, check_shared_payload(bytes, length),
                      "shared payload corrupt for %s", url);
            } else {
                CHECK(worker, model->live, "read returned data for a non-live slot");
                CHECK(worker, (gint64)length == model->size,
                      "read size %" G_GSIZE_FORMAT " != model %" G_GINT64_FORMAT,
                      length, model->size);
                CHECK(worker, hash_bytes(bytes, length) == model->hash,
                      "read content mismatch");
            }
            g_bytes_unref(data);
        } else if (!shared) {
            model->live = FALSE; /* evicted or cleared by another thread */
        }
        if (!shared) {
            gchar *mime = offline_store_mime_of(worker->store, url);
            if (mime != NULL) {
                CHECK(worker, model->live && g_strcmp0(mime, model->mime) == 0,
                      "mime '%s' != model '%s'", mime,
                      model->mime != NULL ? model->mime : "(null)");
                g_free(mime);
            }
        }
    } else if (roll < 95) {
        if (!offline_store_has(worker->store, url) && !shared) {
            model->live = FALSE;
        }
    } else if (roll < 97) {
        offline_store_count(worker->store);
        offline_store_bytes(worker->store);
    } else if (roll < 98) {
        offline_store_set_limit(worker->store,
                                64 * 1024 + (gint64)rnd(worker, 512 * 1024));
    } else if (rnd(worker, 4) == 0) {
        offline_store_clear(worker->store);
    }
    g_free(url);
}

/* Runs with every thread parked at the barrier, so the store and all models
 * are quiescent: count/bytes must match exactly and every live entry must
 * still hold its owner's latest payload. */
static void global_check(Worker *workers, guint thread_count, OfflineStore *store) {
    Worker *reporter = &workers[0];
    gint present = 0;
    gint64 bytes = 0;
    for (guint thread = 0; thread < thread_count; thread++) {
        for (guint slot = 0; slot < SLOTS; slot++) {
            Model *model = &workers[thread].model[slot];
            gchar *url = url_for(thread, slot);
            if (offline_store_has(store, url)) {
                present++;
                bytes += model->size;
                CHECK(reporter, model->live, "has() but model says evicted: %s", url);
                if (model->live) {
                    GBytes *data = offline_store_read(store, url);
                    CHECK(reporter, data != NULL, "has() but read() NULL: %s", url);
                    if (data != NULL) {
                        gsize length = 0;
                        const gchar *raw = g_bytes_get_data(data, &length);
                        CHECK(reporter, (gint64)length == model->size,
                              "checkpoint size mismatch for %s", url);
                        CHECK(reporter, hash_bytes(raw, length) == model->hash,
                              "checkpoint content mismatch for %s", url);
                        g_bytes_unref(data);
                    }
                    gchar *mime = offline_store_mime_of(store, url);
                    CHECK(reporter, g_strcmp0(mime, model->mime) == 0,
                          "checkpoint mime mismatch for %s", url);
                    g_free(mime);
                }
            } else if (model->live) {
                model->live = FALSE; /* evicted behind the model's back */
            }
            g_free(url);
        }
    }
    /* Shared URLs have no per-thread model; validate their payload instead. */
    for (guint slot = 0; slot < SHARED_SLOTS; slot++) {
        gchar *url = shared_url_for(slot);
        if (offline_store_has(store, url)) {
            present++;
            GBytes *data = offline_store_read(store, url);
            CHECK(reporter, data != NULL, "shared has() but read() NULL: %s", url);
            if (data != NULL) {
                gsize length = 0;
                const gchar *raw = g_bytes_get_data(data, &length);
                CHECK(reporter, check_shared_payload(raw, length),
                      "checkpoint shared payload corrupt for %s", url);
                bytes += (gint64)length;
                g_bytes_unref(data);
            }
        }
        g_free(url);
    }
    gint count = offline_store_count(store);
    gint64 total = offline_store_bytes(store);
    CHECK(reporter, count == present, "checkpoint count %d != present %d", count, present);
    CHECK(reporter, total == bytes,
          "checkpoint bytes %" G_GINT64_FORMAT " != present %" G_GINT64_FORMAT,
          total, bytes);
}

static gpointer worker_main(gpointer data) {
    Worker *worker = data;
    for (guint op = 0; op < worker->ops; op++) {
        worker_op(worker);
        if ((op + 1) % BARRIER_EVERY == 0) {
            barrier_wait(worker->barrier);
            if (worker->index == 0) {
                global_check(worker->peers, worker->thread_count, worker->store);
            }
            barrier_wait(worker->barrier);
        }
    }
    return NULL;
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

int main(int argc, char **argv) {
    guint thread_count = argc > 1 ? (guint)g_ascii_strtoull(argv[1], NULL, 10) : 4;
    guint ops = argc > 2 ? (guint)g_ascii_strtoull(argv[2], NULL, 10) : 2000;
    guint seed = argc > 3 ? (guint)g_ascii_strtoull(argv[3], NULL, 10) : 1;
    thread_count = CLAMP(thread_count, 1, MAX_THREADS);
    if (ops < BARRIER_EVERY) {
        ops = BARRIER_EVERY;
    }

    /* Unique per run: same-seed runs (parallel CI jobs) must not share files. */
    GError *error = NULL;
    gchar *base_dir = g_dir_make_tmp("sti-store-threads-XXXXXX", &error);
    if (base_dir == NULL) {
        fprintf(stderr, "cannot create temp dir: %s\n",
                error != NULL ? error->message : "?");
        g_clear_error(&error);
        return 2;
    }
    /* Deliberately small: every few puts triggers eviction. */
    OfflineStore *store = offline_store_new(base_dir, 256 * 1024);

    Barrier barrier;
    memset(&barrier, 0, sizeof barrier);
    g_mutex_init(&barrier.lock);
    g_cond_init(&barrier.cond);
    barrier.total = (gint)thread_count;

    Worker workers[MAX_THREADS];
    memset(workers, 0, sizeof workers);
    for (guint thread = 0; thread < thread_count; thread++) {
        workers[thread].store = store;
        workers[thread].index = thread;
        workers[thread].thread_count = thread_count;
        workers[thread].ops = ops;
        workers[thread].barrier = &barrier;
        workers[thread].peers = workers;
        workers[thread].rng = (guint64)seed * G_GUINT64_CONSTANT(2654435761)
                              + thread * G_GUINT64_CONSTANT(97) + 1;
    }

    GThread *threads[MAX_THREADS];
    for (guint thread = 0; thread < thread_count; thread++) {
        threads[thread] = g_thread_new("store-thread", worker_main, &workers[thread]);
    }
    for (guint thread = 0; thread < thread_count; thread++) {
        g_thread_join(threads[thread]);
    }

    global_check(workers, thread_count, store);

    gint failures = 0;
    for (guint thread = 0; thread < thread_count; thread++) {
        failures += workers[thread].failures;
        for (guint slot = 0; slot < SLOTS; slot++) {
            g_free(workers[thread].model[slot].mime);
        }
    }

    offline_store_free(store);
    remove_tree(base_dir);
    g_free(base_dir);
    g_mutex_clear(&barrier.lock);
    g_cond_clear(&barrier.cond);

    if (failures != 0) {
        fprintf(stderr, "seed %u: %d failure(s)\n", seed, failures);
        return 1;
    }
    printf("seed %u: ok (%u threads x %u ops)\n", seed, thread_count, ops);
    return 0;
}
