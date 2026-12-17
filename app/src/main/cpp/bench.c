// Storage and memory benchmark core.
// Storage uses O_DIRECT so the page cache never serves reads; memory uses buffers far larger than the SoC caches.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#define MAX_THREADS 64

static volatile uint64_t g_sink;

static double now_sec(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec + ts.tv_nsec * 1e-9;
}

static jdouble throw_errno(JNIEnv *env, const char *what, int err) {
    char msg[256];
    snprintf(msg, sizeof msg, "%s: %s (errno %d)", what, strerror(err), err);
    (*env)->ThrowNew(env, (*env)->FindClass(env, "java/io/IOException"), msg);
    return 0;
}

static uint64_t xorshift(uint64_t *s) {
    uint64_t x = *s;
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    return *s = x;
}

static void fill_random(void *buf, size_t n, uint64_t seed) {
    uint64_t *p = buf;
    for (size_t i = 0; i < n / 8; i++) p[i] = xorshift(&seed);
}

static void *alloc_aligned(size_t n) {
    void *p = NULL;
    return posix_memalign(&p, 4096, n) == 0 ? p : NULL;
}

// Returns fd, or -errno.
static int open_path(JNIEnv *env, jstring jpath, int flags) {
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    int fd = open(path, flags | O_CLOEXEC, 0600);
    int err = errno;
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return fd < 0 ? -err : fd;
}

static int io_err(ssize_t n) { return n < 0 ? errno : EIO; }

// f2fs silently turns O_DIRECT into buffered I/O on some devices (e.g. encryption without inline crypto);
// dropping the file's clean pages keeps reads from being served by the page cache there. Best effort.
static void drop_cache(int fd) { posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED); }

// ---- Storage ----

JNIEXPORT jdouble JNICALL
Java_jp_androplus_bench_NativeBench_seqWrite(JNIEnv *env, jclass cls, jstring jpath, jlong size, jint block) {
    (void) cls;
    int fd = open_path(env, jpath, O_WRONLY | O_CREAT | O_TRUNC | O_DIRECT);
    if (fd < 0) return throw_errno(env, "open", -fd);
    uint8_t *buf = alloc_aligned(block);
    if (!buf) {
        close(fd);
        return throw_errno(env, "alloc", ENOMEM);
    }
    fill_random(buf, block, 0x2545F4914F6CDD1Dull);
    int err = 0;
    double t0 = now_sec();
    for (jlong off = 0; off < size && !err; off += block) {
        *(uint64_t *) buf = (uint64_t) off;  // every block differs
        ssize_t n = pwrite(fd, buf, block, off);
        if (n != block) err = io_err(n);
    }
    if (!err && fsync(fd) != 0) err = errno;
    double t = now_sec() - t0;
    free(buf);
    close(fd);
    return err ? throw_errno(env, "sequential write", err) : size / t;
}

JNIEXPORT jdouble JNICALL
Java_jp_androplus_bench_NativeBench_seqRead(JNIEnv *env, jclass cls, jstring jpath, jlong size, jint block) {
    (void) cls;
    int fd = open_path(env, jpath, O_RDONLY | O_DIRECT);
    if (fd < 0) return throw_errno(env, "open", -fd);
    drop_cache(fd);
    uint8_t *buf = alloc_aligned(block);
    if (!buf) {
        close(fd);
        return throw_errno(env, "alloc", ENOMEM);
    }
    int err = 0;
    double t0 = now_sec();
    for (jlong off = 0; off < size && !err; off += block) {
        ssize_t n = pread(fd, buf, block, off);
        if (n != block) err = io_err(n);
    }
    double t = now_sec() - t0;
    free(buf);
    close(fd);
    return err ? throw_errno(env, "sequential read", err) : size / t;
}

typedef struct {
    int fd, block, write;
    uint64_t blocks, seed, ops;
    atomic_int *stop;
    int err;
} rand_arg;

static void *rand_worker(void *p) {
    rand_arg *a = p;
    uint8_t *buf = alloc_aligned(a->block);
    if (!buf) {
        a->err = ENOMEM;
        return NULL;
    }
    fill_random(buf, a->block, a->seed);
    while (!atomic_load_explicit(a->stop, memory_order_relaxed)) {
        off_t off = (off_t) (xorshift(&a->seed) % a->blocks) * a->block;
        ssize_t n = a->write ? pwrite(a->fd, buf, a->block, off) : pread(a->fd, buf, a->block, off);
        if (n != a->block) {
            a->err = io_err(n);
            break;
        }
        a->ops++;
    }
    free(buf);
    return NULL;
}

// Random I/O for `millis` ms, one worker per file (threads ≈ queue depth). Separate files keep f2fs's
// per-inode write lock from serializing the workers. Every file must hold `size` bytes. Returns IOPS.
JNIEXPORT jdouble JNICALL
Java_jp_androplus_bench_NativeBench_randomIo(JNIEnv *env, jclass cls, jobjectArray jpaths, jlong size, jint block,
                                            jboolean write, jint millis) {
    (void) cls;
    int threads = (*env)->GetArrayLength(env, jpaths);
    if (threads > MAX_THREADS) threads = MAX_THREADS;
    int fds[MAX_THREADS];
    for (int i = 0; i < threads; i++) {
        jstring jpath = (*env)->GetObjectArrayElement(env, jpaths, i);
        fds[i] = open_path(env, jpath, (write ? O_WRONLY : O_RDONLY) | O_DIRECT);
        (*env)->DeleteLocalRef(env, jpath);
        if (fds[i] < 0) {
            int err = -fds[i];
            while (i-- > 0) close(fds[i]);
            return throw_errno(env, "open", err);
        }
        if (!write) drop_cache(fds[i]);
    }
    atomic_int stop = 0;
    rand_arg args[MAX_THREADS];
    pthread_t tids[MAX_THREADS];
    int started = 0, err = 0;
    double t0 = now_sec();
    for (int i = 0; i < threads; i++) {
        args[i] = (rand_arg) {fds[i], block, write, (uint64_t) (size / block), 0x9E3779B97F4A7C15ull * (i + 1), 0, &stop, 0};
        if ((err = pthread_create(&tids[i], NULL, rand_worker, &args[i])) != 0) break;
        started++;
    }
    if (!err) {
        struct timespec ts = {millis / 1000, (millis % 1000) * 1000000L};
        nanosleep(&ts, NULL);
    }
    atomic_store(&stop, 1);
    uint64_t ops = 0;
    for (int i = 0; i < started; i++) {
        pthread_join(tids[i], NULL);
        ops += args[i].ops;
        if (!err) err = args[i].err;
    }
    for (int i = 0; i < threads; i++)  // count the flush, like fio's end_fsync
        if (!err && write && fdatasync(fds[i]) != 0) err = errno;
    double t = now_sec() - t0;
    for (int i = 0; i < threads; i++) close(fds[i]);
    return err ? throw_errno(env, write ? "random write" : "random read", err) : ops / t;
}

// ---- Memory ----

enum { MEM_READ, MEM_WRITE, MEM_COPY };

typedef struct {
    uint8_t *src, *dst;
    size_t len;
    int mode;
    long iters;
    atomic_int *go;
    uint64_t sink;
} mem_arg;

static uint64_t sum_read(const uint64_t *p, size_t n) {
    uint64_t a = 0, b = 0, c = 0, d = 0;
    for (size_t i = 0; i + 4 <= n; i += 4) {
        a += p[i];
        b += p[i + 1];
        c += p[i + 2];
        d += p[i + 3];
    }
    return a + b + c + d;
}

static void *mem_worker(void *p) {
    mem_arg *a = p;
    while (!atomic_load(a->go)) sched_yield();
    for (long i = 0; i < a->iters; i++) {
        switch (a->mode) {
            case MEM_READ: a->sink += sum_read((const uint64_t *) a->src, a->len / 8); break;
            case MEM_WRITE: memset(a->dst, (int) i, a->len); break;
            default: memcpy(a->dst, a->src, a->len); break;
        }
        __asm__ volatile("" ::: "memory");  // keep repeated identical passes from being merged
    }
    return NULL;
}

// One timed pass of all threads. Returns seconds, or -errno.
static double mem_pass(uint8_t *src, uint8_t *dst, size_t chunk, int mode, int threads, long iters) {
    atomic_int go = 0;
    mem_arg args[MAX_THREADS];
    pthread_t tids[MAX_THREADS];
    int started = 0, err = 0;
    for (int i = 0; i < threads; i++) {
        args[i] = (mem_arg) {src + i * chunk, dst + i * chunk, chunk, mode, iters, &go, 0};
        if ((err = pthread_create(&tids[i], NULL, mem_worker, &args[i])) != 0) break;
        started++;
    }
    double t0 = now_sec();
    atomic_store(&go, 1);
    for (int i = 0; i < started; i++) {
        pthread_join(tids[i], NULL);
        g_sink += args[i].sink;
    }
    double t = now_sec() - t0;
    return err ? -err : t;
}

static uint8_t *map_buf(size_t bytes) {
    void *p = mmap(NULL, bytes, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (p == MAP_FAILED) return NULL;
    madvise(p, bytes, MADV_HUGEPAGE);  // best effort; ignored where THP is off
    return p;
}

// Aggregate bandwidth of `threads` threads over `bytes` (per buffer). Returns bytes/s
// (for copy: bytes copied per second).
JNIEXPORT jdouble JNICALL
Java_jp_androplus_bench_NativeBench_memBandwidth(JNIEnv *env, jclass cls, jint mode, jlong bytes, jint threads) {
    (void) cls;
    if (threads > MAX_THREADS) threads = MAX_THREADS;
    if (threads < 1) threads = 1;
    uint8_t *src = map_buf(bytes), *dst = map_buf(bytes);
    if (!src || !dst) {
        if (src) munmap(src, bytes);
        if (dst) munmap(dst, bytes);
        return throw_errno(env, "mmap", ENOMEM);
    }
    memset(src, 1, bytes);  // fault every page in before timing
    memset(dst, 2, bytes);
    size_t chunk = ((size_t) bytes / threads) & ~(size_t) 4095;
    double result = 0;
    int err = 0;
    for (long iters = 1;; iters *= 2) {  // grow until one pass lasts long enough to time reliably
        double t = mem_pass(src, dst, chunk, mode, threads, iters);
        if (t < 0) {
            err = (int) -t;
            break;
        }
        if (t >= 0.5) {
            result = (double) chunk * threads * iters / t;
            break;
        }
    }
    munmap(src, bytes);
    munmap(dst, bytes);
    return err ? throw_errno(env, "pthread_create", err) : result;
}

// CPU with the highest max frequency (prime core); falls back to the last CPU if cpufreq is unreadable.
JNIEXPORT jint JNICALL
Java_jp_androplus_bench_NativeBench_fastestCpu(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    int n = (int) sysconf(_SC_NPROCESSORS_CONF), best = n - 1;
    long best_freq = -1;
    for (int i = 0; i < n; i++) {
        char path[96];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
        FILE *f = fopen(path, "r");
        if (!f) continue;
        long v;
        if (fscanf(f, "%ld", &v) == 1 && v >= best_freq) {
            best_freq = v;
            best = i;
        }
        fclose(f);
    }
    return best;
}

// Random pointer chase over `bytes`, pinned to `cpu`. Returns ns per load.
JNIEXPORT jdouble JNICALL
Java_jp_androplus_bench_NativeBench_memLatency(JNIEnv *env, jclass cls, jlong bytes, jlong loads, jint cpu) {
    (void) cls;
    const size_t line = 64;
    size_t n = (size_t) bytes / line;
    uint8_t *buf = map_buf(bytes);
    uint32_t *order = malloc(n * sizeof *order);
    if (!buf || !order) {
        if (buf) munmap(buf, bytes);
        free(order);
        return throw_errno(env, "alloc", ENOMEM);
    }
    uint64_t seed = 0xD1B54A32D192ED03ull;
    for (size_t i = 0; i < n; i++) order[i] = (uint32_t) i;
    for (size_t i = n - 1; i > 0; i--) {  // Fisher-Yates; linking in this order makes one cycle over every line
        size_t j = xorshift(&seed) % (i + 1);
        uint32_t t = order[i];
        order[i] = order[j];
        order[j] = t;
    }
    for (size_t i = 0; i < n; i++)
        *(void **) (buf + (size_t) order[i] * line) = buf + (size_t) order[(i + 1) % n] * line;
    free(order);

    // Fails when the app is in the background cpuset (little cores only); never report an unpinned result.
    cpu_set_t old, set;
    CPU_ZERO(&set);
    CPU_SET(cpu, &set);
    if (sched_getaffinity(0, sizeof old, &old) != 0 || sched_setaffinity(0, sizeof set, &set) != 0) {
        int err = errno;
        munmap(buf, bytes);
        return throw_errno(env, "pin to CPU", err);
    }

    void **p = (void **) buf;
    for (size_t i = 0; i < n; i++) p = *p;  // warm up TLB/page tables once
    int one_cycle = p == (void **) buf;     // n steps must return to the start, or the chain is broken
    double t0 = now_sec();
    for (jlong i = 0; i < loads; i++) p = *p;
    double t = now_sec() - t0;
    g_sink += (uintptr_t) p;

    sched_setaffinity(0, sizeof old, &old);
    munmap(buf, bytes);
    return one_cycle ? t * 1e9 / loads : throw_errno(env, "latency chain is not one cycle", EINVAL);
}
