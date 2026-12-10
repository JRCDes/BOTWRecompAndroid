// RomFS Sheikah Slate map tiles, item icons, and actor display names for ThorPresentation.
#include "thor_assets.h"

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "botw_formats.h"
#include "paths.h"
#include "platform.h"
#include "romfs_build.h"
#include "rt.h"
#include "settings.h"

#define BCDEC_STATIC
#define BCDEC_IMPLEMENTATION
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wunused-function"
#include "nvn/bcdec.h"  // (Unlicense; also used by nvn/vulkan/textures.c)
#pragma GCC diagnostic pop

// services/fs.c: a file of the game's own RomFS read from the player's files, from any thread.
uint8_t *fs_romfs_original(const char *path, size_t *size);

static pthread_mutex_t g_rom_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_names_lock = PTHREAD_MUTEX_INITIALIZER;

static uint16_t rd16le(const uint8_t *p) { return (uint16_t)p[0] | ((uint16_t)p[1] << 8); }
static uint32_t rd32le(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}
static uint64_t rd64le(const uint8_t *p) { return (uint64_t)rd32le(p) | ((uint64_t)rd32le(p + 4) << 32); }

static bool safe_actor_id(const char *s) {
    if (!s || !s[0]) return false;
    size_t i = 0;
    for (; s[i]; i++) {
        char c = s[i];
        if (i >= 63 || !((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_'))
            return false;
    }
    return i > 0;
}

// ------------------------------------------------------------------ RomFS index (thread-safe, works pre-boot & in-game)
typedef struct {
    char *path;
    uint64_t off, size;
} ThorRomEntry;

static struct {
    bool ready;
    bool is_dir;
    char source_path[1200];
    ThorRomEntry *entries;
    int count, cap;
} g_rom;

static bool want_rom_path(const char *p) {
    return !strncmp(p, "UI/MapTex/MainField/MapTex1_", 28) ||
           !strncmp(p, "UI/StockItem/", 13) ||
           !strncmp(p, "Pack/Bootup_", 12) ||
           !strcmp(p, "Actor/ActorInfo.product.sbyml") ||
           !strcmp(p, "Map/MainField/Static.smubin") ||
           !strcmp(p, "Pack/Bootup.pack");
}

static void add_rom_entry(void *ud, const char *path, uint64_t off, uint64_t size) {
    (void)ud;
    if (!want_rom_path(path)) return;
    if (g_rom.count == g_rom.cap) {
        int ncap = g_rom.cap ? g_rom.cap * 2 : 1024;
        ThorRomEntry *n = (ThorRomEntry *)realloc(g_rom.entries, (size_t)ncap * sizeof(*n));
        if (!n) return;
        g_rom.entries = n;
        g_rom.cap = ncap;
    }
    char *cp = strdup(path);
    if (!cp) return;
    g_rom.entries[g_rom.count].path = cp;
    g_rom.entries[g_rom.count].off = off;
    g_rom.entries[g_rom.count].size = size;
    g_rom.count++;
}

static int rom_entry_cmp(const void *a, const void *b) {
    return strcmp(((const ThorRomEntry *)a)->path, ((const ThorRomEntry *)b)->path);
}

// Does this candidate hold the whole game (not just the movies a romfs.bin setup keeps beside it in romfs/)?
static bool source_has_game(const char *path, bool is_dir) {
    struct stat sb;
    if (is_dir) {
        char p[1400];
        snprintf(p, sizeof p, "%s/Pack/Bootup.pack", path);
        return stat(p, &sb) == 0 && S_ISREG(sb.st_mode);
    }
    return stat(path, &sb) == 0 && S_ISREG(sb.st_mode) && sb.st_size > (64ll << 20);
}

static bool try_source(const char *path, char *out, size_t cap, bool *is_dir) {
    struct stat sb;
    if (!path || !path[0] || stat(path, &sb) != 0) return false;
    bool dir = S_ISDIR(sb.st_mode);
    if (!dir && !S_ISREG(sb.st_mode)) return false;
    if (!source_has_game(path, dir)) return false;
    snprintf(out, cap, "%s", path);
    *is_dir = dir;
    return true;
}

// Same order the game's file service uses (services/fs.c open_romfs_storage): the player's own romfs/ folder or
// romfs.bin named by romfs.link, else <version>/extracted/romfs.bin. A romfs/ folder next to a romfs.bin holds only
// the movies, so it is used only when it really has the game's packs.
static void find_romfs_source(char *out, size_t cap, bool *is_dir) {
    out[0] = 0;
    *is_dir = false;
    char p[1200];
    if (try_source(g_romfs_link, out, cap, is_dir)) return;
    if (g_romfs_dir) {
        snprintf(p, sizeof p, "%s.bin", g_romfs_dir);
        if (try_source(p, out, cap, is_dir)) return;
        if (try_source(g_romfs_dir, out, cap, is_dir)) return;
    }
    static const int k_vers[] = {190, 182, 160, 100};
    for (int i = 0; i < 4; i++) {
        char root[1024];
        if (!rt_version_root(k_vers[i], root, sizeof root)) continue;
        char linkp[1100], target[1100] = "";
        snprintf(linkp, sizeof linkp, "%s/romfs.link", root);
        FILE *f = fopen(linkp, "rb");
        if (f) {
            size_t n = fread(target, 1, sizeof target - 1, f);
            fclose(f);
            target[n] = 0;
            while (n && (target[n - 1] == '\n' || target[n - 1] == '\r')) target[--n] = 0;
            if (n && try_source(target, out, cap, is_dir)) return;
        }
        snprintf(p, sizeof p, "%s/romfs.bin", root);
        if (try_source(p, out, cap, is_dir)) return;
        snprintf(p, sizeof p, "%s/romfs", root);
        if (try_source(p, out, cap, is_dir)) return;
    }
    out[0] = 0;
}

static const char *g_rom_seen_link, *g_rom_seen_dir;
static int g_rom_gen;  // bumped whenever the source is re-picked: tables built from the old one are rebuilt

static void rom_index_clear_locked(void) {
    for (int i = 0; i < g_rom.count; i++) free(g_rom.entries[i].path);
    g_rom.count = 0;
    g_rom.ready = false;
    g_rom.source_path[0] = 0;
    g_rom_gen++;
}

static bool ensure_rom_index_locked(void) {
    // Re-pick the source once the game boots (main.c sets g_romfs_link / g_romfs_dir then).
    if (g_rom.ready && (g_rom_seen_link != g_romfs_link || g_rom_seen_dir != g_romfs_dir)) rom_index_clear_locked();
    if (g_rom.ready && g_rom.source_path[0]) return true;
    g_rom_seen_link = g_romfs_link;
    g_rom_seen_dir = g_romfs_dir;
    find_romfs_source(g_rom.source_path, sizeof g_rom.source_path, &g_rom.is_dir);
    if (!g_rom.source_path[0]) return false;
    g_rom.ready = true;
    if (g_rom.is_dir) {
        LOG("[thor] game files for the companion: %s (folder)\n", g_rom.source_path);
        return true;
    }
    int fd = open(g_rom.source_path, O_RDONLY);
    if (fd < 0) {
        g_rom.source_path[0] = 0;
        g_rom.ready = false;
        return false;
    }
    char why[256];
    if (!romfs_image_files(fd, add_rom_entry, NULL, why, sizeof why)) {
        close(fd);
        rom_index_clear_locked();
        return false;
    }
    close(fd);
    if (g_rom.count > 1) qsort(g_rom.entries, (size_t)g_rom.count, sizeof(*g_rom.entries), rom_entry_cmp);
    LOG("[thor] game files for the companion: %s (%d indexed)\n", g_rom.source_path, g_rom.count);
    return true;
}

void thor_rom_source(char *out, size_t cap) {
    if (!out || !cap) return;
    pthread_mutex_lock(&g_rom_lock);
    if (ensure_rom_index_locked()) {
        const char *s = g_rom.source_path;
        const char *tail = s + strlen(s);
        int slashes = 0;
        while (tail > s && slashes < 2) {  // last two path parts only: no full paths on screen
            tail--;
            if (*tail == '/') slashes++;
        }
        snprintf(out, cap, "%s%s", tail == s ? "" : "...", tail);
    } else {
        snprintf(out, cap, "no game files found");
    }
    pthread_mutex_unlock(&g_rom_lock);
}

static uint8_t *read_rom_file(const char *rel, size_t *out_size) {
    *out_size = 0;
    char source[1200] = "";
    bool is_dir = false;
    uint64_t off = 0, sz = 0;
    bool found = false;

    pthread_mutex_lock(&g_rom_lock);
    if (ensure_rom_index_locked()) {
        snprintf(source, sizeof source, "%s", g_rom.source_path);
        is_dir = g_rom.is_dir;
        if (!is_dir && g_rom.count > 0) {
            ThorRomEntry key = {.path = (char *)rel};
            ThorRomEntry *e = (ThorRomEntry *)bsearch(&key, g_rom.entries, (size_t)g_rom.count, sizeof(key), rom_entry_cmp);
            if (e) { off = e->off; sz = e->size; found = true; }
        }
    }
    pthread_mutex_unlock(&g_rom_lock);

    if (!source[0]) return fs_romfs_original(rel, out_size);
    if (is_dir) {
        char p[1400];
        snprintf(p, sizeof p, "%s/%s", source, rel);
        FILE *f = fopen(p, "rb");
        if (!f) return fs_romfs_original(rel, out_size);
        struct stat sb;
        if (fstat(fileno(f), &sb) != 0 || sb.st_size <= 0 || (uint64_t)sb.st_size > (64u << 20)) {
            fclose(f);
            return NULL;
        }
        sz = (uint64_t)sb.st_size;
        uint8_t *buf = (uint8_t *)malloc((size_t)sz);
        if (!buf || fread(buf, 1, (size_t)sz, f) != (size_t)sz) {
            free(buf);
            fclose(f);
            return NULL;
        }
        fclose(f);
        *out_size = (size_t)sz;
        return buf;
    }

    if (!found) return fs_romfs_original(rel, out_size);
    if (sz == 0 || sz > (64u << 20)) return NULL;
    int fd = open(source, O_RDONLY);
    if (fd < 0) return NULL;
    uint8_t *buf = (uint8_t *)malloc((size_t)sz);
    if (!buf) { close(fd); return NULL; }
    for (uint64_t got = 0; got < sz;) {
        ssize_t r = pread(fd, buf + got, (size_t)(sz - got), (off_t)(off + got));
        if (r <= 0) { free(buf); close(fd); return NULL; }
        got += (uint64_t)r;
    }
    close(fd);
    *out_size = (size_t)sz;
    return buf;
}

// ------------------------------------------------------------------ Disk pixel cache
static void cache_dir(char *out, size_t cap) {
    const char *root = rt_data_root();
    if (!root || !root[0]) { out[0] = 0; return; }
    snprintf(out, cap, "%s/thor_cache", root);
    mkdir(out, 0755);
}

#define CACHE_MAGIC 0x54484F52u  // 'THOR'

static bool cache_read_argb(const char *file, int *w, int *h, uint32_t **argb) {
    char dir[1024], path[1200];
    cache_dir(dir, sizeof dir);
    if (!dir[0]) return false;
    snprintf(path, sizeof path, "%s/%s", dir, file);
    FILE *f = fopen(path, "rb");
    if (!f) return false;
    uint32_t hdr[3];
    if (fread(hdr, sizeof(uint32_t), 3, f) != 3 || hdr[0] != CACHE_MAGIC ||
        hdr[1] == 0 || hdr[1] > 1024 || hdr[2] == 0 || hdr[2] > 1024) {
        fclose(f);
        return false;
    }
    size_t npx = (size_t)hdr[1] * hdr[2];
    uint32_t *px = (uint32_t *)malloc(npx * 4);
    if (!px || fread(px, 4, npx, f) != npx) {
        free(px);
        fclose(f);
        return false;
    }
    fclose(f);
    *w = (int)hdr[1];
    *h = (int)hdr[2];
    *argb = px;
    return true;
}

static void cache_write_argb(const char *file, int w, int h, const uint32_t *argb) {
    char dir[1024], path[1200], tmp[1220];
    cache_dir(dir, sizeof dir);
    if (!dir[0] || w <= 0 || h <= 0) return;
    snprintf(path, sizeof path, "%s/%s", dir, file);
    snprintf(tmp, sizeof tmp, "%s.tmp", path);
    FILE *f = fopen(tmp, "wb");
    if (!f) return;
    uint32_t hdr[3] = {CACHE_MAGIC, (uint32_t)w, (uint32_t)h};
    size_t npx = (size_t)w * (size_t)h;
    bool ok = fwrite(hdr, sizeof(uint32_t), 3, f) == 3 && fwrite(argb, 4, npx, f) == npx;
    fclose(f);
    if (ok) rename(tmp, path);
    else unlink(tmp);
}

// ------------------------------------------------------------------ BNTX (Tegra block-linear RGBA8 & DXT1/BC1)
static uint64_t gob_addr(uint32_t x, uint32_t y, uint32_t wg, uint32_t bh) {
    uint32_t gy = y >> 3;
    return ((uint64_t)(gy >> bh) * wg + (x >> 6)) * (512u << bh) +
           (uint64_t)(gy & ((1u << bh) - 1u)) * 512u +
           ((x & 63u) >> 5) * 256u +
           ((y & 7u) >> 1) * 64u +
           (((x & 63u) >> 4) & 1u) * 32u +
           (y & 1u) * 16u +
           (x & 15u);
}

static uint32_t rgb565_to_argb(uint16_t c) {
    uint32_t r = ((c >> 11) & 31u);
    uint32_t g = ((c >> 5) & 63u);
    uint32_t b = (c & 31u);
    r = (r << 3) | (r >> 2);
    g = (g << 2) | (g >> 4);
    b = (b << 3) | (b >> 2);
    return 0xFF000000u | (r << 16) | (g << 8) | b;
}

static uint32_t lerp_argb(uint32_t c0, uint32_t c1, int w0, int w1, int div) {
    uint32_t r = ((((c0 >> 16) & 0xFFu) * (uint32_t)w0 + ((c1 >> 16) & 0xFFu) * (uint32_t)w1) / (uint32_t)div);
    uint32_t g = ((((c0 >> 8) & 0xFFu) * (uint32_t)w0 + ((c1 >> 8) & 0xFFu) * (uint32_t)w1) / (uint32_t)div);
    uint32_t b = (((c0 & 0xFFu) * (uint32_t)w0 + (c1 & 0xFFu) * (uint32_t)w1) / (uint32_t)div);
    return 0xFF000000u | (r << 16) | (g << 8) | b;
}

static bool bntx_decode_argb(const uint8_t *f, size_t n, int *out_w, int *out_h, uint32_t **out_argb) {
    size_t base = 0;
    while (base + 8 <= n && memcmp(f + base, "BNTX\0\0\0\0", 8)) base++;
    if (base + 0x30 > n) return false;
    uint64_t table = rd64le(f + base + 0x28);
    if (table > n - base - 8) return false;
    uint64_t ti = rd64le(f + base + table);
    if (!ti || ti > n - base - 0x78 || memcmp(f + base + ti, "BRTI", 4)) return false;

    uint32_t fmt = rd32le(f + base + ti + 0x1C);
    uint32_t w = rd32le(f + base + ti + 0x24);
    uint32_t h = rd32le(f + base + ti + 0x28);
    uint32_t bh = rd32le(f + base + ti + 0x34);
    uint64_t levels = rd64le(f + base + ti + 0x70);
    if (levels > n - base - 8 || !w || !h || w > 2048 || h > 2048 || bh > 5) return false;
    uint64_t payload = rd64le(f + base + levels);
    if (payload >= n - base) return false;

    uint32_t *argb = (uint32_t *)malloc((size_t)w * h * 4);
    if (!argb) return false;

    uint32_t type = fmt >> 8;
    if (type == 0x0B) {  // R8G8B8A8
        uint32_t pitch = w * 4u, wg = (pitch + 63u) / 64u;
        for (uint32_t y = 0; y < h; y++) {
            for (uint32_t x = 0; x < w; x++) {
                uint64_t a = gob_addr(x * 4u, y, wg, bh);
                if (base + payload + a + 4 > n) { free(argb); return false; }
                const uint8_t *p = f + base + payload + a;
                argb[(size_t)y * w + x] = ((uint32_t)p[3] << 24) | ((uint32_t)p[0] << 16) | ((uint32_t)p[1] << 8) | p[2];
            }
        }
    } else if (type == 0x1A) {  // BC1 / DXT1
        uint32_t wb = (w + 3u) / 4u, hb = (h + 3u) / 4u;
        uint32_t row_bytes = wb * 8u, wg = (row_bytes + 63u) / 64u;
        for (uint32_t by = 0; by < hb; by++) {
            for (uint32_t bx = 0; bx < wb; bx++) {
                uint64_t a = gob_addr(bx * 8u, by, wg, bh);
                if (base + payload + a + 8 > n) { free(argb); return false; }
                const uint8_t *blk = f + base + payload + a;
                uint16_t c0 = rd16le(blk), c1 = rd16le(blk + 2);
                uint32_t bits = rd32le(blk + 4);
                uint32_t pal[4];
                pal[0] = rgb565_to_argb(c0);
                pal[1] = rgb565_to_argb(c1);
                if (c0 > c1) {
                    pal[2] = lerp_argb(pal[0], pal[1], 2, 1, 3);
                    pal[3] = lerp_argb(pal[0], pal[1], 1, 2, 3);
                } else {
                    pal[2] = lerp_argb(pal[0], pal[1], 1, 1, 2);
                    pal[3] = 0x00000000u;
                }
                for (uint32_t py = 0; py < 4 && by * 4u + py < h; py++) {
                    for (uint32_t px = 0; px < 4 && bx * 4u + px < w; px++) {
                        uint32_t idx = (bits >> (2u * (py * 4u + px))) & 3u;
                        argb[(size_t)(by * 4u + py) * w + (bx * 4u + px)] = pal[idx];
                    }
                }
            }
        }
    } else if (type == 0x1B || type == 0x1C || type == 0x1D || type == 0x20) {  // BC2, BC3, BC4, BC7
        uint32_t blk_bytes = (type == 0x1D) ? 8u : 16u;
        uint32_t wb = (w + 3u) / 4u, hb = (h + 3u) / 4u;
        uint32_t row_bytes = wb * blk_bytes, wg = (row_bytes + 63u) / 64u;
        uint8_t px[4 * 4 * 4];
        for (uint32_t by = 0; by < hb; by++) {
            for (uint32_t bx = 0; bx < wb; bx++) {
                uint64_t a = gob_addr(bx * blk_bytes, by, wg, bh);
                if (base + payload + a + blk_bytes > n) { free(argb); return false; }
                const uint8_t *blk = f + base + payload + a;
                if (type == 0x1D) {
                    uint8_t r[16];
                    bcdec_bc4(blk, r, 4);
                    for (int i = 0; i < 16; i++) px[i * 4] = px[i * 4 + 1] = px[i * 4 + 2] = r[i], px[i * 4 + 3] = 0xFF;
                } else if (type == 0x1B) {
                    bcdec_bc2(blk, px, 16);
                } else if (type == 0x1C) {
                    bcdec_bc3(blk, px, 16);
                } else {
                    bcdec_bc7(blk, px, 16);
                }
                for (uint32_t py = 0; py < 4 && by * 4u + py < h; py++) {
                    for (uint32_t pxx = 0; pxx < 4 && bx * 4u + pxx < w; pxx++) {
                        const uint8_t *q = px + (py * 4u + pxx) * 4u;
                        argb[(size_t)(by * 4u + py) * w + (bx * 4u + pxx)] =
                            ((uint32_t)q[3] << 24) | ((uint32_t)q[0] << 16) | ((uint32_t)q[1] << 8) | q[2];
                    }
                }
            }
        }
    } else {
        LOG("[thor] texture format 0x%x not supported\n", fmt);
        free(argb);
        return false;
    }

    *out_w = (int)w;
    *out_h = (int)h;
    *out_argb = argb;
    return true;
}

static bool downsample_to_max(int max_dim, int *w, int *h, uint32_t **argb) {
    if (max_dim <= 0) return true;
    while ((*w > max_dim || *h > max_dim) && *w >= 2 && *h >= 2) {
        int nw = *w / 2, nh = *h / 2;
        uint32_t *dst = (uint32_t *)malloc((size_t)nw * nh * 4);
        if (!dst) return false;
        const uint32_t *src = *argb;
        for (int y = 0; y < nh; y++) {
            for (int x = 0; x < nw; x++) {
                uint32_t p0 = src[(size_t)(y * 2) * *w + (x * 2)];
                uint32_t p1 = src[(size_t)(y * 2) * *w + (x * 2 + 1)];
                uint32_t p2 = src[(size_t)(y * 2 + 1) * *w + (x * 2)];
                uint32_t p3 = src[(size_t)(y * 2 + 1) * *w + (x * 2 + 1)];
                uint32_t a = (((p0 >> 24) & 0xFFu) + ((p1 >> 24) & 0xFFu) + ((p2 >> 24) & 0xFFu) + ((p3 >> 24) & 0xFFu)) >> 2;
                uint32_t r = (((p0 >> 16) & 0xFFu) + ((p1 >> 16) & 0xFFu) + ((p2 >> 16) & 0xFFu) + ((p3 >> 16) & 0xFFu)) >> 2;
                uint32_t g = (((p0 >> 8) & 0xFFu) + ((p1 >> 8) & 0xFFu) + ((p2 >> 8) & 0xFFu) + ((p3 >> 8) & 0xFFu)) >> 2;
                uint32_t b = ((p0 & 0xFFu) + (p1 & 0xFFu) + (p2 & 0xFFu) + (p3 & 0xFFu)) >> 2;
                dst[(size_t)y * nw + x] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
        free(*argb);
        *argb = dst;
        *w = nw;
        *h = nh;
    }
    return true;
}

static bool decode_romfs_bntx(const char *rel, int max_dim, int *out_w, int *out_h, uint32_t **out_argb) {
    size_t raw_n = 0;
    uint8_t *raw = read_rom_file(rel, &raw_n);
    if (!raw) return false;
    uint8_t *dec = NULL;
    size_t dec_n = 0;
    if (raw_n >= 4 && !memcmp(raw, "Yaz0", 4)) {
        dec = yaz0_decompress(raw, raw_n, &dec_n);
        free(raw);
    } else {
        dec = raw;
        dec_n = raw_n;
    }
    if (!dec) return false;
    bool ok = bntx_decode_argb(dec, dec_n, out_w, out_h, out_argb);
    free(dec);
    if (ok && !downsample_to_max(max_dim, out_w, out_h, out_argb)) {
        free(*out_argb);
        *out_argb = NULL;
        return false;
    }
    return ok;
}

bool thor_decode_map_tile(int col, int row, int max_dim, int *out_w, int *out_h, uint32_t **out_argb) {
    if (col < 0 || col > 9 || row < 0 || row > 9 || !out_w || !out_h || !out_argb) return false;
    *out_w = *out_h = 0;
    *out_argb = NULL;
    char key[64];
    snprintf(key, sizeof key, "map_%d_%d_%d.bin", max_dim, col, row);
    if (cache_read_argb(key, out_w, out_h, out_argb)) return true;

    char rel[96];
    snprintf(rel, sizeof rel, "UI/MapTex/MainField/MapTex1_%c-%d.sbmaptex", 'A' + col, row);
    if (!decode_romfs_bntx(rel, max_dim, out_w, out_h, out_argb)) return false;
    cache_write_argb(key, *out_w, *out_h, *out_argb);
    return true;
}

bool thor_decode_item_icon(const char *actor, int *out_w, int *out_h, uint32_t **out_argb) {
    if (!safe_actor_id(actor) || !out_w || !out_h || !out_argb) return false;
    *out_w = *out_h = 0;
    *out_argb = NULL;
    char key[96];
    snprintf(key, sizeof key, "ico2_%s.bin", actor);
    if (cache_read_argb(key, out_w, out_h, out_argb)) return true;

    char rel[128];
    snprintf(rel, sizeof rel, "UI/StockItem/%s.sbitemico", actor);
    if (!decode_romfs_bntx(rel, 144, out_w, out_h, out_argb)) return false;
    cache_write_argb(key, *out_w, *out_h, *out_argb);
    return true;
}

static bool beco_lookup_row_x(const uint8_t *d, size_t b0, size_t b1, int x_target, int row_len, uint16_t *out_val) {
    if (b1 <= b0 || row_len <= 0) return false;
    if (x_target < 0) x_target = 0;
    if (x_target >= row_len) x_target = row_len - 1;
    int acc = 0;
    for (size_t p = b0; p + 4 <= b1; p += 4) {
        uint16_t v = rd16le(d + p);
        uint16_t l = rd16le(d + p + 2);
        acc += (int)l;
        if (acc > x_target) { *out_val = v; return true; }
    }
    return false;
}

static int *parse_map_tower_beco(const uint8_t *d, size_t n, int dim) {
    if (!d || n < 16 || dim <= 0 || dim > 512) return NULL;
    if (rd32le(d) != 0x00112233u) return NULL;
    uint32_t num_rows = rd32le(d + 4);
    uint32_t divisor = rd32le(d + 8);
    if (num_rows < 2 || num_rows > 20000 || divisor < 1 || divisor > 1000) return NULL;
    size_t rows_off = 0x10u + (size_t)num_rows * 4u;
    if (rows_off >= n) return NULL;

    uint16_t min_id = 0xFFFFu, max_id = 0;
    for (uint32_t r = 0; r + 1 < num_rows; r++) {
        uint32_t o0 = rd32le(d + 0x10u + (size_t)r * 4u);
        uint32_t o1 = rd32le(d + 0x10u + (size_t)(r + 1u) * 4u);
        if (o1 <= o0) continue;
        size_t b0 = rows_off + (size_t)o0 * 2u;
        size_t b1 = rows_off + (size_t)o1 * 2u;
        if (b0 >= n) continue;
        if (b1 > n) b1 = n;
        for (size_t p = b0; p + 4 <= b1; p += 4) {
            uint16_t v = rd16le(d + p);
            if (v <= 32u) {
                if (v < min_id) min_id = v;
                if (v > max_id) max_id = v;
            }
        }
    }
    if (max_id < min_id) return NULL;
    // BOTW MapTower.beco uses 1..15 for MapTower_01..15 (with 0 or >15 outside/border), or 0..14 in 0-indexed variants.
    uint16_t shift = (max_id == 15u) ? 1u : 0u;
    LOG("[thor] MapTower.beco: rows=%u div=%u min=%u max=%u shift=%u\n", num_rows, divisor, min_id, max_id, shift);

    int *row_lens = (int *)calloc((size_t)(num_rows - 1u), sizeof(int));
    int *grid = (int *)malloc((size_t)dim * (size_t)dim * sizeof(int));
    if (!row_lens || !grid) { free(row_lens); free(grid); return NULL; }
    for (uint32_t r = 0; r + 1 < num_rows; r++) {
        uint32_t o0 = rd32le(d + 0x10u + (size_t)r * 4u);
        uint32_t o1 = rd32le(d + 0x10u + (size_t)(r + 1u) * 4u);
        if (o1 <= o0) continue;
        size_t b0 = rows_off + (size_t)o0 * 2u;
        size_t b1 = rows_off + (size_t)o1 * 2u;
        if (b0 >= n) continue;
        if (b1 > n) b1 = n;
        int len = 0;
        for (size_t p = b0; p + 4 <= b1; p += 4) len += (int)rd16le(d + p + 2);
        row_lens[r] = len;
    }

    for (int iz = 0; iz < dim; iz++) {
        float pos_z = -5000.0f + (((float)iz + 0.5f) / (float)dim) * 10000.0f;
        float cz = pos_z < -4000.0f ? -4000.0f : pos_z > 4000.0f ? 4000.0f : pos_z;
        int zi = (int)(cz + 4000.0f + 0.5f) / (int)divisor;
        uint32_t r = zi < 0 ? 0u : zi > (int)(num_rows - 2u) ? (num_rows - 2u) : (uint32_t)zi;
        int rl = row_lens[r];
        uint32_t o0 = rd32le(d + 0x10u + (size_t)r * 4u);
        uint32_t o1 = rd32le(d + 0x10u + (size_t)(r + 1u) * 4u);
        size_t b0 = rows_off + (size_t)o0 * 2u;
        size_t b1 = rows_off + (size_t)o1 * 2u;
        if (b1 > n) b1 = n;
        for (int ix = 0; ix < dim; ix++) {
            float pos_x = -5000.0f + (((float)ix + 0.5f) / (float)dim) * 10000.0f;
            int out_id = -1;
            if (rl > 0 && b0 < b1) {
                int x_tgt = (int)(((pos_x + 5000.0f) / 10000.0f) * (float)rl);
                uint16_t raw = 0xFFFFu;
                if (beco_lookup_row_x(d, b0, b1, x_tgt, rl, &raw) && raw >= shift && (raw - shift) < 15u)
                    out_id = (int)(raw - shift);
            }
            grid[(size_t)iz * (size_t)dim + (size_t)ix] = out_id;
        }
    }
    free(row_lens);
    return grid;
}

bool thor_decode_tower_regions(int dim, int **out_grid) {
    if (dim <= 0 || dim > 512 || !out_grid) return false;
    *out_grid = NULL;
    char key[64];
    snprintf(key, sizeof key, "tower_reg2_%d.bin", dim);
    int cw = 0, ch = 0;
    uint32_t *cached = NULL;
    if (cache_read_argb(key, &cw, &ch, &cached)) {
        if (cw == dim && ch == dim) { *out_grid = (int *)cached; return true; }
        free(cached);
    }

    size_t pack_sz = 0;
    uint8_t *pack_buf = read_rom_file("Pack/Bootup.pack", &pack_sz);
    if (!pack_buf) return false;

    size_t dec_pack_n = 0;
    uint8_t *dec_pack = (pack_sz >= 16 && !memcmp(pack_buf, "Yaz0", 4))
                            ? yaz0_decompress(pack_buf, pack_sz, &dec_pack_n) : NULL;
    const uint8_t *sbuf = dec_pack ? dec_pack : pack_buf;
    size_t ssz = dec_pack ? dec_pack_n : pack_sz;

    int *grid = NULL;
    SarcArchive bootup;
    if (sarc_read(sbuf, ssz, false, &bootup)) {
        const SarcFile *tf = NULL;
        for (int i = 0; i < bootup.count; i++) {
            if (!strcmp(bootup.files[i].name, "Ecosystem/MapTower.beco")) {
                tf = &bootup.files[i];
                break;
            }
        }
        if (tf && tf->data && tf->size >= 16) {
            size_t dec_b_n = 0;
            uint8_t *dec_b = !memcmp(tf->data, "Yaz0", 4) ? yaz0_decompress(tf->data, tf->size, &dec_b_n) : NULL;
            grid = parse_map_tower_beco(dec_b ? dec_b : tf->data, dec_b ? dec_b_n : tf->size, dim);
            free(dec_b);
        }
        sarc_free(&bootup);
    }
    free(dec_pack);
    free(pack_buf);
    if (!grid) {
        LOG("[thor] tower regions: MapTower.beco not read (towers can't be told lit/unlit on the map)\n");
        return false;
    }
    cache_write_argb(key, dim, dim, (const uint32_t *)grid);
    *out_grid = grid;
    return true;
}

// ------------------------------------------------------------------ Map reveal variants (the game's own fog art)
// Besides MapTex1_<C>-<R>.sbmaptex (fully revealed), the romfs carries MapTex1_<C>-<R>_<bits>.sbmaptex
// variants, one per subset of the tower regions that touch that tile. <bits> is the subset of the 15-bit
// tower mask that is revealed. The union of every variant's bits is the tile's own mask.
#include <dirent.h>

#define MAPTEX_PREFIX "UI/MapTex/MainField/MapTex1_"

static struct {
    bool built;
    int gen;
    bool have_variants;
    uint16_t mask[10][10];  // col A..J, row 0..9
} g_reveal;

static void note_maptex_name(const char *name) {
    // name: "<C>-<R>_<bits>.sbmaptex" (after the MapTex1_ prefix)
    if (!name || name[0] < 'A' || name[0] > 'J' || name[1] != '-' || name[2] < '0' || name[2] > '9' || name[3] != '_')
        return;
    char *end = NULL;
    unsigned long bits = strtoul(name + 4, &end, 10);
    if (!end || end == name + 4 || bits > 0x7FFFul) return;
    if (*end != '.' && *end != '-') return;
    g_reveal.mask[name[0] - 'A'][name[2] - '0'] |= (uint16_t)bits;
    g_reveal.have_variants = true;
}

static void build_reveal_table_locked(void) {
    if (!ensure_rom_index_locked()) return;
    if (g_reveal.built && g_reveal.gen == g_rom_gen) return;
    g_reveal.built = true;
    g_reveal.gen = g_rom_gen;
    g_reveal.have_variants = false;
    memset(g_reveal.mask, 0, sizeof g_reveal.mask);
    if (g_rom.is_dir) {
        char dir[1400];
        snprintf(dir, sizeof dir, "%s/UI/MapTex/MainField", g_rom.source_path);
        DIR *d = opendir(dir);
        if (!d) return;
        struct dirent *e;
        while ((e = readdir(d)) != NULL) {
            if (!strncmp(e->d_name, "MapTex1_", 8)) note_maptex_name(e->d_name + 8);
        }
        closedir(d);
    } else {
        size_t plen = strlen(MAPTEX_PREFIX);
        for (int i = 0; i < g_rom.count; i++) {
            if (!strncmp(g_rom.entries[i].path, MAPTEX_PREFIX, plen)) note_maptex_name(g_rom.entries[i].path + plen);
        }
    }
    int tiles = 0;
    for (int c = 0; c < 10; c++)
        for (int r = 0; r < 10; r++)
            if (g_reveal.mask[c][r]) tiles++;
    LOG("[thor] map reveal variants: %s (%d tiles with tower masks)\n", g_reveal.have_variants ? "yes" : "no", tiles);
}

int thor_map_tile_mask(int col, int row) {
    if (col < 0 || col > 9 || row < 0 || row > 9) return -1;
    pthread_mutex_lock(&g_rom_lock);
    build_reveal_table_locked();
    int m = g_reveal.have_variants ? (int)g_reveal.mask[col][row] : -1;
    pthread_mutex_unlock(&g_rom_lock);
    return m;
}

bool thor_map_has_reveal_variants(void) {
    pthread_mutex_lock(&g_rom_lock);
    build_reveal_table_locked();
    bool v = g_reveal.have_variants;
    pthread_mutex_unlock(&g_rom_lock);
    return v;
}

bool thor_decode_map_tile_reveal(int col, int row, int max_dim, int reveal, int *out_w, int *out_h, uint32_t **out_argb) {
    if (col < 0 || col > 9 || row < 0 || row > 9 || !out_w || !out_h || !out_argb) return false;
    int tmask = thor_map_tile_mask(col, row);
    if (reveal < 0 || tmask <= 0) return thor_decode_map_tile(col, row, max_dim, out_w, out_h, out_argb);
    int bits = reveal & tmask;
    if (bits == tmask) return thor_decode_map_tile(col, row, max_dim, out_w, out_h, out_argb);
    if (bits == 0) {
        // None of this tile's tower regions is revealed: the game shows nothing there (it has no _0 variant), so
        // hand back an empty tile instead of failing over to the fully revealed art.
        *out_argb = (uint32_t *)calloc(1, sizeof(uint32_t));
        if (!*out_argb) return false;
        *out_w = *out_h = 1;
        return true;
    }

    *out_w = *out_h = 0;
    *out_argb = NULL;
    char key[80];
    snprintf(key, sizeof key, "mapr_%d_%d_%d_%d.bin", max_dim, col, row, bits);
    if (cache_read_argb(key, out_w, out_h, out_argb)) return true;
    char rel[112];
    snprintf(rel, sizeof rel, MAPTEX_PREFIX "%c-%d_%d.sbmaptex", 'A' + col, row, bits);
    if (!decode_romfs_bntx(rel, max_dim, out_w, out_h, out_argb)) return false;
    cache_write_argb(key, *out_w, *out_h, *out_argb);
    return true;
}

// ------------------------------------------------------------------ MSBT text tables (from Bootup_*.pack)
// g_names: actor id -> display name (ActorType/*.msbt "<actor>_Name" labels)
// g_places: label -> text (StaticMsg/Dungeon.msbt shrine names, StaticMsg/LocationMarker.msbt places)
typedef struct {
    char *key;
    char *text;
} ThorNameEntry;

typedef struct {
    ThorNameEntry *entries;
    int count, cap;
} ThorTable;

static struct {
    bool loaded;
    uint64_t last_try_ms;
    int tries;
    int msbt_files;
    char pack[64];
    char why[96];
    ThorTable names, places;
} g_msg;

static int name_entry_cmp(const void *a, const void *b) {
    return strcmp(((const ThorNameEntry *)a)->key, ((const ThorNameEntry *)b)->key);
}

static void table_add(ThorTable *t, const char *key, const char *text) {
    if (!key || !key[0] || !text || !text[0]) return;
    if (t->count == t->cap) {
        int ncap = t->cap ? t->cap * 2 : 512;
        ThorNameEntry *n = (ThorNameEntry *)realloc(t->entries, (size_t)ncap * sizeof(*n));
        if (!n) return;
        t->entries = n;
        t->cap = ncap;
    }
    char *k = strdup(key), *v = strdup(text);
    if (!k || !v) { free(k); free(v); return; }
    t->entries[t->count].key = k;
    t->entries[t->count].text = v;
    t->count++;
}

static void table_free(ThorTable *t) {
    for (int i = 0; i < t->count; i++) {
        free(t->entries[i].key);
        free(t->entries[i].text);
    }
    free(t->entries);
    memset(t, 0, sizeof *t);
}

static const char *table_find(const ThorTable *t, const char *key) {
    if (!t->count || !key || !key[0]) return NULL;
    ThorNameEntry k = {.key = (char *)key};
    ThorNameEntry *e = (ThorNameEntry *)bsearch(&k, t->entries, (size_t)t->count, sizeof(k), name_entry_cmp);
    return e ? e->text : NULL;
}

static void put_utf8(char *out, size_t *o, size_t cap, uint32_t cp) {
    if (cp < 0x80u) {
        if (*o + 1 < cap) out[(*o)++] = (char)cp;
    } else if (cp < 0x800u) {
        if (*o + 2 < cap) {
            out[(*o)++] = (char)(0xC0u | (cp >> 6));
            out[(*o)++] = (char)(0x80u | (cp & 0x3Fu));
        }
    } else if (cp < 0x10000u) {
        if (*o + 3 < cap) {
            out[(*o)++] = (char)(0xE0u | (cp >> 12));
            out[(*o)++] = (char)(0x80u | ((cp >> 6) & 0x3Fu));
            out[(*o)++] = (char)(0x80u | (cp & 0x3Fu));
        }
    } else if (*o + 4 < cap) {
        out[(*o)++] = (char)(0xF0u | (cp >> 18));
        out[(*o)++] = (char)(0x80u | ((cp >> 12) & 0x3Fu));
        out[(*o)++] = (char)(0x80u | ((cp >> 6) & 0x3Fu));
        out[(*o)++] = (char)(0x80u | (cp & 0x3Fu));
    }
}

// MSBT text (UTF-16LE) -> clean single-line UTF-8. Tags are dropped, and so is everything a phone font
// draws as an empty box: control codes, the game's private-use button glyphs, lone surrogates,
// U+FFFD and BOMs. Runs of spaces collapse; leading/trailing spaces are trimmed.
static void utf16le_to_utf8_clean(const uint8_t *p, size_t max_bytes, char *out, size_t cap) {
    size_t i = 0, o = 0;
    bool last_space = true;
    if (!cap) return;
    while (i + 2 <= max_bytes && o + 1 < cap) {
        uint32_t ch = rd16le(p + i);
        i += 2;
        if (ch == 0) break;
        if (ch == 0x000Eu) {  // inline tag: u16 group, u16 type, u16 param bytes, params
            if (i + 6 > max_bytes) break;
            uint16_t param_len = rd16le(p + i + 4);
            i += 6 + param_len;
            continue;
        }
        if (ch == 0x000Fu) {  // closing tag: u16 group, u16 type
            if (i + 4 > max_bytes) break;
            i += 4;
            continue;
        }
        if (ch >= 0xD800u && ch <= 0xDBFFu) {
            if (i + 2 > max_bytes) break;
            uint16_t lo = rd16le(p + i);
            if (lo < 0xDC00u || lo > 0xDFFFu) continue;
            i += 2;
            ch = 0x10000u + (((ch - 0xD800u) << 10) | (lo - 0xDC00u));
            if (ch >= 0xF0000u) continue;  // supplementary private use
        } else if (ch >= 0xDC00u && ch <= 0xDFFFu) {
            continue;
        }
        if (ch == '\n' || ch == '\r' || ch == '\t' || ch == 0x3000u || ch == 0x00A0u) ch = ' ';
        if (ch < 0x20u || (ch >= 0x7Fu && ch < 0xA0u) || (ch >= 0xE000u && ch <= 0xF8FFu) ||
            ch == 0xFFFDu || ch == 0xFEFFu || ch == 0xFFFFu || ch == 0xFFFEu || (ch >= 0x200Bu && ch <= 0x200Fu))
            continue;
        if (ch == ' ') {
            if (last_space) continue;
            last_space = true;
        } else {
            last_space = false;
        }
        put_utf8(out, &o, cap, ch);
    }
    while (o > 0 && out[o - 1] == ' ') o--;
    out[o] = 0;
}

// Calls each(label, text) for every label of one MSBT file.
static int parse_msbt(const uint8_t *d, size_t n, void (*each)(void *ud, const char *label, const char *text), void *ud) {
    if (!d || n < 0x20 || memcmp(d, "MsgStdBn", 8)) return 0;
    if (rd16le(d + 8) != 0xFEFFu) return 0;  // UTF-16LE on Switch
    if (d[0x0C] != 1) return 0;               // encoding byte: 1 = UTF-16
    uint16_t nsec = rd16le(d + 0x0E);
    const uint8_t *lbl1 = NULL, *txt2 = NULL;
    size_t lbl1_sz = 0, txt2_sz = 0;
    size_t pos = 0x20;
    for (uint16_t s = 0; s < nsec && pos + 0x10 <= n; s++) {
        uint32_t ssz = rd32le(d + pos + 4);
        size_t body = pos + 0x10;
        if (body + ssz > n) break;
        if (!memcmp(d + pos, "LBL1", 4)) { lbl1 = d + body; lbl1_sz = ssz; }
        else if (!memcmp(d + pos, "TXT2", 4)) { txt2 = d + body; txt2_sz = ssz; }
        pos = body + ((ssz + 15u) & ~15u);
    }
    if (!lbl1 || !txt2 || lbl1_sz < 4 || txt2_sz < 4) return 0;
    uint32_t ngroups = rd32le(lbl1);
    uint32_t nmsgs = rd32le(txt2);
    if (4u + (size_t)ngroups * 8u > lbl1_sz || 4u + (size_t)nmsgs * 4u > txt2_sz) return 0;

    int got = 0;
    for (uint32_t g = 0; g < ngroups; g++) {
        uint32_t cnt = rd32le(lbl1 + 4 + (size_t)g * 8);
        size_t off = rd32le(lbl1 + 8 + (size_t)g * 8);
        for (uint32_t k = 0; k < cnt && off + 1 <= lbl1_sz; k++) {
            uint8_t l = lbl1[off++];
            if (off + l + 4 > lbl1_sz) break;
            uint32_t idx = rd32le(lbl1 + off + l);
            if (l > 0 && idx < nmsgs) {
                uint32_t toff = rd32le(txt2 + 4 + (size_t)idx * 4);
                uint32_t tend = idx + 1 < nmsgs ? rd32le(txt2 + 4 + (size_t)(idx + 1) * 4) : (uint32_t)txt2_sz;
                if (toff < txt2_sz) {
                    if (tend > txt2_sz || tend < toff) tend = (uint32_t)txt2_sz;
                    char label[260], clean[200];
                    memcpy(label, lbl1 + off, l);
                    label[l] = 0;
                    utf16le_to_utf8_clean(txt2 + toff, tend - toff, clean, sizeof clean);
                    if (clean[0]) {
                        each(ud, label, clean);
                        got++;
                    }
                }
            }
            off += (size_t)l + 4;
        }
    }
    return got;
}

static void each_actor_name(void *ud, const char *label, const char *text) {
    (void)ud;
    size_t l = strlen(label);
    if (l > 5 && !strcmp(label + l - 5, "_Name")) {
        char actor[256];
        memcpy(actor, label, l - 5);
        actor[l - 5] = 0;
        table_add(&g_msg.names, actor, text);
    }
}

static void each_place(void *ud, const char *label, const char *text) {
    (void)ud;
    table_add(&g_msg.places, label, text);
}

static const char *preferred_bootup_pack(void) {
    const char *lang = settings_language();
    if (!lang) return NULL;
    static const struct { const char *code, *pack; } map[] = {
        {"en-US", "Pack/Bootup_USen.pack"},
        {"en", "Pack/Bootup_USen.pack"},
        {"en-GB", "Pack/Bootup_EUen.pack"},
        {"ja", "Pack/Bootup_JPja.pack"},
        {"es", "Pack/Bootup_EUes.pack"},
        {"es-419", "Pack/Bootup_USes.pack"},
        {"fr", "Pack/Bootup_EUfr.pack"},
        {"fr-CA", "Pack/Bootup_USfr.pack"},
        {"de", "Pack/Bootup_EUde.pack"},
        {"it", "Pack/Bootup_EUit.pack"},
        {"nl", "Pack/Bootup_EUnl.pack"},
        {"ru", "Pack/Bootup_EUru.pack"},
        {"ko", "Pack/Bootup_KRko.pack"},
        {"zh-Hans", "Pack/Bootup_CNzh.pack"},
        {"zh-Hant", "Pack/Bootup_TWzh.pack"},
        {"pt-BR", "Pack/Bootup_USpt.pack"},
    };
    for (size_t i = 0; i < sizeof map / sizeof *map; i++)
        if (!strcmp(lang, map[i].code)) return map[i].pack;
    return NULL;
}

// Opens one Bootup_XXxx.pack and fills the tables from its Message/Msg_XXxx.product.ssarc.
static bool load_messages_from_pack(const char *pack_path) {
    size_t pack_sz = 0;
    uint8_t *pack_buf = read_rom_file(pack_path, &pack_sz);
    if (!pack_buf) return false;

    size_t dec_pack_n = 0;
    uint8_t *dec_pack = (pack_sz >= 16 && !memcmp(pack_buf, "Yaz0", 4))
                            ? yaz0_decompress(pack_buf, pack_sz, &dec_pack_n) : NULL;
    const uint8_t *pbuf = dec_pack ? dec_pack : pack_buf;
    size_t psz = dec_pack ? dec_pack_n : pack_sz;

    bool ok = false;
    SarcArchive bootup;
    if (!sarc_read(pbuf, psz, false, &bootup)) {
        snprintf(g_msg.why, sizeof g_msg.why, "%s is not a SARC", pack_path);
        free(dec_pack);
        free(pack_buf);
        return false;
    }
    SarcFile *msg_ssarc = NULL;
    for (int i = 0; i < bootup.count; i++) {
        const char *nm = bootup.files[i].name;
        size_t len = strlen(nm);
        if (strstr(nm, "Msg_") && len > 6 && !strcmp(nm + len - 6, ".ssarc")) {
            msg_ssarc = &bootup.files[i];
            break;
        }
    }
    if (!msg_ssarc || !msg_ssarc->data || msg_ssarc->size < 16) {
        snprintf(g_msg.why, sizeof g_msg.why, "no Msg_*.ssarc in %s", pack_path);
    } else {
        size_t dec_n = 0;
        uint8_t *dec = !memcmp(msg_ssarc->data, "Yaz0", 4) ? yaz0_decompress(msg_ssarc->data, msg_ssarc->size, &dec_n) : NULL;
        const uint8_t *sbuf = dec ? dec : msg_ssarc->data;
        size_t ssz = dec ? dec_n : msg_ssarc->size;
        SarcArchive msgs;
        if (sarc_read(sbuf, ssz, false, &msgs)) {
            int files = 0;
            for (int i = 0; i < msgs.count; i++) {
                const char *nm = msgs.files[i].name;
                size_t len = strlen(nm);
                if (len < 6 || strcmp(nm + len - 5, ".msbt")) continue;
                if (strstr(nm, "ActorType/") || strstr(nm, "ActorMsg/")) {
                    parse_msbt(msgs.files[i].data, msgs.files[i].size, each_actor_name, NULL);
                    files++;
                } else if (strstr(nm, "StaticMsg/Dungeon.msbt") || strstr(nm, "StaticMsg/LocationMarker.msbt")) {
                    parse_msbt(msgs.files[i].data, msgs.files[i].size, each_place, NULL);
                    files++;
                }
            }
            if (g_msg.names.count == 0) {
                // Unusual archive layout: take "_Name" labels from every message file.
                for (int i = 0; i < msgs.count; i++) {
                    const char *nm = msgs.files[i].name;
                    size_t len = strlen(nm);
                    if (len >= 6 && !strcmp(nm + len - 5, ".msbt")) {
                        parse_msbt(msgs.files[i].data, msgs.files[i].size, each_actor_name, NULL);
                        files++;
                    }
                }
            }
            g_msg.msbt_files = files;
            sarc_free(&msgs);
            ok = g_msg.names.count > 0;
            if (!ok) snprintf(g_msg.why, sizeof g_msg.why, "%d msbt files, 0 names", files);
        } else {
            snprintf(g_msg.why, sizeof g_msg.why, "message archive unreadable (%zu bytes)", ssz);
        }
        free(dec);
    }
    sarc_free(&bootup);
    free(dec_pack);
    free(pack_buf);
    if (ok) snprintf(g_msg.pack, sizeof g_msg.pack, "%s", pack_path);
    return ok;
}

static void ensure_names_loaded_locked(void) {
    if (g_msg.loaded) return;
    uint64_t now_ms = plat_now_ns() / 1000000ull;
    if (g_msg.tries > 0 && now_ms - g_msg.last_try_ms < 15000ull) return;
    g_msg.last_try_ms = now_ms;
    g_msg.tries++;

    static const char *const k_packs[] = {
        "Pack/Bootup_USen.pack", "Pack/Bootup_EUen.pack",
        "Pack/Bootup_USes.pack", "Pack/Bootup_EUes.pack",
        "Pack/Bootup_USfr.pack", "Pack/Bootup_EUfr.pack",
        "Pack/Bootup_EUde.pack", "Pack/Bootup_EUit.pack",
        "Pack/Bootup_EUnl.pack", "Pack/Bootup_EUru.pack",
        "Pack/Bootup_JPja.pack", "Pack/Bootup_CNzh.pack",
        "Pack/Bootup_TWzh.pack", "Pack/Bootup_KRko.pack",
        "Pack/Bootup_USpt.pack",
    };
    snprintf(g_msg.why, sizeof g_msg.why, "no Bootup_*.pack found in game files");
    const char *pref = preferred_bootup_pack();
    bool ok = pref && load_messages_from_pack(pref);
    for (size_t i = 0; !ok && i < sizeof(k_packs) / sizeof(k_packs[0]); i++) {
        if (pref && !strcmp(pref, k_packs[i])) continue;
        table_free(&g_msg.names);
        table_free(&g_msg.places);
        ok = load_messages_from_pack(k_packs[i]);
    }
    if (!ok) {
        table_free(&g_msg.names);
        table_free(&g_msg.places);
        LOG("[thor] item names unavailable (try %d): %s\n", g_msg.tries, g_msg.why);
        return;
    }
    if (g_msg.names.count > 1)
        qsort(g_msg.names.entries, (size_t)g_msg.names.count, sizeof(*g_msg.names.entries), name_entry_cmp);
    if (g_msg.places.count > 1)
        qsort(g_msg.places.entries, (size_t)g_msg.places.count, sizeof(*g_msg.places.entries), name_entry_cmp);
    g_msg.loaded = true;
    g_msg.why[0] = 0;
    LOG("[thor] loaded %d item names, %d place names from %s (%d msbt files)\n",
        g_msg.names.count, g_msg.places.count, g_msg.pack, g_msg.msbt_files);
}

static void format_fallback_name(const char *actor, char *out, size_t cap) {
    size_t o = 0;
    for (size_t i = 0; actor[i] && o + 2 < cap; i++) {
        char c = actor[i];
        if (c == '_') {
            if (o > 0 && out[o - 1] != ' ') out[o++] = ' ';
        } else {
            out[o++] = c;
        }
    }
    out[o] = 0;
}

const char *thor_lookup_item_name(const char *actor, char *out, size_t out_cap) {
    if (!out || !out_cap) return "";
    out[0] = 0;
    if (!actor || !actor[0]) return out;
    pthread_mutex_lock(&g_names_lock);
    ensure_names_loaded_locked();
    const char *found = table_find(&g_msg.names, actor);
    if (found && found[0]) snprintf(out, out_cap, "%s", found);
    pthread_mutex_unlock(&g_names_lock);
    if (!out[0]) format_fallback_name(actor, out, out_cap);
    return out;
}

bool thor_lookup_place_name(const char *label, char *out, size_t out_cap) {
    if (!out || !out_cap) return false;
    out[0] = 0;
    if (!label || !label[0]) return false;
    pthread_mutex_lock(&g_names_lock);
    ensure_names_loaded_locked();
    const char *found = table_find(&g_msg.places, label);
    if (found && found[0]) snprintf(out, out_cap, "%s", found);
    pthread_mutex_unlock(&g_names_lock);
    return out[0] != 0;
}

void thor_names_status(char *out, size_t cap) {
    if (!out || !cap) return;
    pthread_mutex_lock(&g_names_lock);
    if (g_msg.loaded)
        snprintf(out, cap, "%d names, %d places (%s)", g_msg.names.count, g_msg.places.count, g_msg.pack);
    else
        snprintf(out, cap, "names not loaded: %s", g_msg.tries ? g_msg.why : "not tried yet");
    pthread_mutex_unlock(&g_names_lock);
}

// ------------------------------------------------------------------ Max durability (Actor/ActorInfo.product.sbyml)
// ActorInfo lists every actor with its generalLife: a weapon's, bow's or shield's durability when new.
typedef struct {
    char *actor;
    int life;
} ThorLifeEntry;

static struct {
    bool loaded;
    int gen;
    uint64_t last_try_ms;
    ThorLifeEntry *e;
    int n;
} g_life;
static pthread_mutex_t g_life_lock = PTHREAD_MUTEX_INITIALIZER;

static int life_cmp(const void *a, const void *b) {
    return strcmp(((const ThorLifeEntry *)a)->actor, ((const ThorLifeEntry *)b)->actor);
}

static void load_life_table_locked(void) {
    uint64_t now_ms = plat_now_ns() / 1000000ull;
    if (g_life.loaded) return;
    if (g_life.last_try_ms && now_ms - g_life.last_try_ms < 15000ull) return;
    g_life.last_try_ms = now_ms;
    size_t raw_n = 0;
    uint8_t *raw = read_rom_file("Actor/ActorInfo.product.sbyml", &raw_n);
    if (!raw) return;
    size_t dn = 0;
    uint8_t *dec = (raw_n >= 16 && !memcmp(raw, "Yaz0", 4)) ? yaz0_decompress(raw, raw_n, &dn) : NULL;
    Byml b;
    bool ok = byml_read(dec ? dec : raw, dec ? dn : raw_n, &b);
    free(dec);
    free(raw);
    if (!ok) return;
    BymlNode *actors = byml_hash_get(&b.root, "Actors");
    if (actors && actors->type == BYML_ARRAY) {
        g_life.e = (ThorLifeEntry *)calloc((size_t)actors->v.arr.n + 1, sizeof(ThorLifeEntry));
        for (int i = 0; g_life.e && i < actors->v.arr.n; i++) {
            BymlNode *a = byml_arr_at(actors, i);
            BymlNode *nm = a ? byml_hash_get(a, "name") : NULL;
            BymlNode *lf = a ? byml_hash_get(a, "generalLife") : NULL;
            if (!nm || nm->type != BYML_STRING || !lf) continue;
            int life = lf->type == BYML_INT ? lf->v.i : lf->type == BYML_UINT ? (int)lf->v.u :
                       lf->type == BYML_FLOAT ? (int)lf->v.f : 0;
            if (life <= 0 || life > 100000) continue;
            g_life.e[g_life.n].actor = strdup(nm->v.str);
            g_life.e[g_life.n].life = life;
            if (g_life.e[g_life.n].actor) g_life.n++;
        }
        if (g_life.n > 1) qsort(g_life.e, (size_t)g_life.n, sizeof(*g_life.e), life_cmp);
    }
    byml_free(&b);
    g_life.loaded = g_life.n > 0;
    LOG("[thor] durability table: %d actors\n", g_life.n);
}

int thor_item_max_life(const char *actor) {
    if (!safe_actor_id(actor)) return -1;
    pthread_mutex_lock(&g_life_lock);
    load_life_table_locked();
    int r = -1;
    if (g_life.n) {
        ThorLifeEntry k = {.actor = (char *)actor};
        ThorLifeEntry *e = (ThorLifeEntry *)bsearch(&k, g_life.e, (size_t)g_life.n, sizeof(k), life_cmp);
        if (e) r = e->life;
    }
    pthread_mutex_unlock(&g_life_lock);
    return r;
}


// ------------------------------------------------------------------ Map markers (Map/MainField/Static.smubin)
// The world map's place markers: LocationMarker entries (Icon, MessageID, SaveFlag, Translate). Kinds: 1 shrine,
// 2 stable, 3 shop / inn, 4 town / village, 5 other. The discovered flag is SaveFlag's game-data bool; a shrine's
// completed flag is "Clear_<MessageID>". Names come from the place tables (thor_lookup_place_name).
static ThorMarker *g_mk;
static int g_mk_n;
static bool g_mk_loaded;
static uint64_t g_mk_try_ms;
static pthread_mutex_t g_mk_lock = PTHREAD_MUTEX_INITIALIZER;

static int marker_kind(const char *icon) {
    if (!icon) return 5;
    if (strstr(icon, "Dungeon")) return 1;
    if (strstr(icon, "Hatago") || strstr(icon, "Stable")) return 2;
    if (!strncmp(icon, "Shop", 4) || strstr(icon, "Yadoya") || strstr(icon, "Inn")) return 3;
    if (strstr(icon, "Village") || strstr(icon, "Town") || strstr(icon, "City")) return 4;
    return 5;
}

static const char *byml_str(BymlNode *h, const char *key) {
    BymlNode *n = h ? byml_hash_get(h, key) : NULL;
    return n && n->type == BYML_STRING ? n->v.str : NULL;
}

static float byml_num(BymlNode *n) {
    if (!n) return NAN;
    return n->type == BYML_FLOAT ? n->v.f : n->type == BYML_INT ? (float)n->v.i : n->type == BYML_DOUBLE ? (float)n->v.d : NAN;
}

static void load_markers_locked(void) {
    if (g_mk_loaded) return;
    uint64_t now_ms = plat_now_ns() / 1000000ull;
    if (g_mk_try_ms && now_ms - g_mk_try_ms < 15000ull) return;
    g_mk_try_ms = now_ms;
    size_t raw_n = 0;
    uint8_t *raw = read_rom_file("Map/MainField/Static.smubin", &raw_n);
    if (!raw) return;
    size_t dn = 0;
    uint8_t *dec = (raw_n >= 16 && !memcmp(raw, "Yaz0", 4)) ? yaz0_decompress(raw, raw_n, &dn) : NULL;
    Byml b;
    bool ok = byml_read(dec ? dec : raw, dec ? dn : raw_n, &b);
    free(dec);
    free(raw);
    if (!ok) return;
    BymlNode *arr = byml_hash_get(&b.root, "LocationMarker");
    int kinds[6] = {0};
    char icons_seen[400] = "";
    if (arr && arr->type == BYML_ARRAY) {
        g_mk = (ThorMarker *)calloc((size_t)arr->v.arr.n + 1, sizeof(ThorMarker));
        for (int i = 0; g_mk && i < arr->v.arr.n; i++) {
            BymlNode *e = byml_arr_at(arr, i);
            BymlNode *tr = e ? byml_hash_get(e, "Translate") : NULL;
            float x = tr ? byml_num(byml_hash_get(tr, "X")) : NAN, z = tr ? byml_num(byml_hash_get(tr, "Z")) : NAN;
            if (!isfinite(x) || !isfinite(z)) continue;
            const char *icon = byml_str(e, "Icon"), *msg = byml_str(e, "MessageID"), *flag = byml_str(e, "SaveFlag");
            ThorMarker *m = &g_mk[g_mk_n];
            m->x = x, m->z = z, m->kind = marker_kind(icon);
            snprintf(m->msg, sizeof m->msg, "%s", msg ? msg : "");
            snprintf(m->icon, sizeof m->icon, "%s", icon ? icon : "");
            m->flag_hash = flag && flag[0] ? botw_name_hash(flag) : 0;
            if (m->kind == 1 && msg && msg[0]) {
                char clr[96];
                snprintf(clr, sizeof clr, "Clear_%s", msg);
                m->clear_hash = botw_name_hash(clr);
            }
            kinds[m->kind]++;
            if (icon && !strstr(icons_seen, icon) && strlen(icons_seen) + strlen(icon) + 2 < sizeof icons_seen) {
                strcat(icons_seen, icon);
                strcat(icons_seen, " ");
            }
            g_mk_n++;
        }
    }
    byml_free(&b);
    g_mk_loaded = g_mk_n > 0;
    LOG("[thor] map markers: %d (shrines %d, stables %d, shops %d, towns %d, other %d); icons: %s\n", g_mk_n, kinds[1],
        kinds[2], kinds[3], kinds[4], kinds[5], icons_seen);
}

int thor_map_markers(const ThorMarker **out) {
    pthread_mutex_lock(&g_mk_lock);
    load_markers_locked();
    int n = g_mk_n;
    pthread_mutex_unlock(&g_mk_lock);
    *out = g_mk;  // (filled once, never freed: safe to read after the lock)
    return n;
}
