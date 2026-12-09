// RomFS Sheikah Slate map tiles, item icons, and actor display names for ThorPresentation.
#include "thor_assets.h"

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "botw_formats.h"
#include "paths.h"
#include "romfs_build.h"
#include "rt.h"
#include "settings.h"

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

static void find_romfs_source(char *out, size_t cap, bool *is_dir) {
    out[0] = 0;
    *is_dir = false;
    struct stat sb;
    if (g_romfs_link) {
        if (stat(g_romfs_link, &sb) == 0 && S_ISDIR(sb.st_mode)) {
            snprintf(out, cap, "%s", g_romfs_link);
            *is_dir = true;
            return;
        }
        if (stat(g_romfs_link, &sb) == 0 && S_ISREG(sb.st_mode)) {
            snprintf(out, cap, "%s", g_romfs_link);
            return;
        }
    }
    if (g_romfs_dir) {
        if (stat(g_romfs_dir, &sb) == 0 && S_ISDIR(sb.st_mode)) {
            snprintf(out, cap, "%s", g_romfs_dir);
            *is_dir = true;
            return;
        }
        snprintf(out, cap, "%s.bin", g_romfs_dir);
        if (stat(out, &sb) == 0 && S_ISREG(sb.st_mode)) return;
        out[0] = 0;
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
            while (n && (target[n - 1] == '\n' || target[n - 1] == '\r')) target[--n] = 0;
            if (n && stat(target, &sb) == 0) {
                snprintf(out, cap, "%s", target);
                *is_dir = S_ISDIR(sb.st_mode);
                return;
            }
        }
        snprintf(out, cap, "%s/romfs", root);
        if (stat(out, &sb) == 0 && S_ISDIR(sb.st_mode)) {
            *is_dir = true;
            return;
        }
        snprintf(out, cap, "%s/romfs.bin", root);
        if (stat(out, &sb) == 0 && S_ISREG(sb.st_mode)) return;
        out[0] = 0;
    }
}

static bool ensure_rom_index_locked(void) {
    if (g_rom.ready && g_rom.source_path[0]) return true;
    find_romfs_source(g_rom.source_path, sizeof g_rom.source_path, &g_rom.is_dir);
    if (!g_rom.source_path[0]) return false;
    g_rom.ready = true;
    if (g_rom.is_dir) return true;
    int fd = open(g_rom.source_path, O_RDONLY);
    if (fd < 0) {
        g_rom.source_path[0] = 0;
        return false;
    }
    char why[256];
    if (!romfs_image_files(fd, add_rom_entry, NULL, why, sizeof why)) {
        close(fd);
        g_rom.source_path[0] = 0;
        return false;
    }
    close(fd);
    if (g_rom.count > 1) qsort(g_rom.entries, (size_t)g_rom.count, sizeof(*g_rom.entries), rom_entry_cmp);
    return true;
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

    if (!source[0]) return NULL;
    if (is_dir) {
        char p[1400];
        snprintf(p, sizeof p, "%s/%s", source, rel);
        FILE *f = fopen(p, "rb");
        if (!f) return NULL;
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

    if (!found || sz == 0 || sz > (64u << 20)) return NULL;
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
    } else {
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
    if (!grid) return false;
    cache_write_argb(key, dim, dim, (const uint32_t *)grid);
    *out_grid = grid;
    return true;
}

// ------------------------------------------------------------------ MSBT actor display name table (from Bootup_*.pack)
typedef struct {
    char *actor;
    char *name;
} ThorNameEntry;

static struct {
    bool tried;
    ThorNameEntry *entries;
    int count, cap;
} g_names;

static int name_entry_cmp(const void *a, const void *b) {
    return strcmp(((const ThorNameEntry *)a)->actor, ((const ThorNameEntry *)b)->actor);
}

static void add_name_entry(const char *actor, const char *name) {
    if (!actor || !actor[0] || !name || !name[0]) return;
    if (g_names.count == g_names.cap) {
        int ncap = g_names.cap ? g_names.cap * 2 : 512;
        ThorNameEntry *n = (ThorNameEntry *)realloc(g_names.entries, (size_t)ncap * sizeof(*n));
        if (!n) return;
        g_names.entries = n;
        g_names.cap = ncap;
    }
    char *a = strdup(actor), *v = strdup(name);
    if (!a || !v) { free(a); free(v); return; }
    g_names.entries[g_names.count].actor = a;
    g_names.entries[g_names.count].name = v;
    g_names.count++;
}

static void utf16le_to_utf8_clean(const uint8_t *p, size_t max_bytes, char *out, size_t cap) {
    size_t i = 0, o = 0;
    while (i + 2 <= max_bytes && o + 4 < cap) {
        uint16_t ch = rd16le(p + i);
        i += 2;
        if (ch == 0) break;
        if (ch == 0x000Eu) {  // MSBT inline control tag: u16 group, u16 tag, u16 param_bytes
            if (i + 6 > max_bytes) break;
            uint16_t param_len = rd16le(p + i + 4);
            i += 6 + param_len;
            continue;
        }
        if (ch == 0x000Fu) {  // MSBT closing tag: u16 group, u16 tag
            if (i + 4 > max_bytes) break;
            i += 4;
            continue;
        }
        if (ch == '\n' || ch == '\r') ch = ' ';
        if (ch < 0x80u) {
            out[o++] = (char)ch;
        } else if (ch < 0x800u) {
            out[o++] = (char)(0xC0u | (ch >> 6));
            out[o++] = (char)(0x80u | (ch & 0x3Fu));
        } else if (ch >= 0xD800u && ch <= 0xDBFFu && i + 2 <= max_bytes) {
            uint16_t lo = rd16le(p + i);
            if (lo >= 0xDC00u && lo <= 0xDFFFu) {
                i += 2;
                uint32_t cp = 0x10000u + ((((uint32_t)ch - 0xD800u) << 10) | ((uint32_t)lo - 0xDC00u));
                if (o + 5 < cap) {
                    out[o++] = (char)(0xF0u | (cp >> 18));
                    out[o++] = (char)(0x80u | ((cp >> 12) & 0x3Fu));
                    out[o++] = (char)(0x80u | ((cp >> 6) & 0x3Fu));
                    out[o++] = (char)(0x80u | (cp & 0x3Fu));
                }
            }
        } else {
            out[o++] = (char)(0xE0u | (ch >> 12));
            out[o++] = (char)(0x80u | ((ch >> 6) & 0x3Fu));
            out[o++] = (char)(0x80u | (ch & 0x3Fu));
        }
    }
    out[o] = 0;
}

static void parse_msbt_actor_names(const uint8_t *d, size_t n) {
    if (!d || n < 0x20 || memcmp(d, "MsgStdBn", 8)) return;
    if (rd16le(d + 8) != 0xFEFFu) return;  // little-endian UTF-16LE (Switch)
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
    if (!lbl1 || !txt2 || lbl1_sz < 4 || txt2_sz < 4) return;
    uint32_t ngroups = rd32le(lbl1);
    uint32_t nmsgs = rd32le(txt2);
    if (4u + (size_t)ngroups * 8u > lbl1_sz || 4u + (size_t)nmsgs * 4u > txt2_sz) return;

    for (uint32_t g = 0; g < ngroups; g++) {
        uint32_t cnt = rd32le(lbl1 + 4 + g * 8);
        uint32_t off = rd32le(lbl1 + 8 + g * 8);
        for (uint32_t i = 0; i < cnt && off + 5 <= lbl1_sz; i++) {
            uint8_t l = lbl1[off++];
            if (off + l + 4 > lbl1_sz) break;
            if (l > 5 && l < 80 && !memcmp(lbl1 + off + l - 5, "_Name", 5)) {
                uint32_t idx = rd32le(lbl1 + off + l);
                if (idx < nmsgs) {
                    uint32_t toff = rd32le(txt2 + 4 + idx * 4);
                    if (toff < txt2_sz) {
                        char actor[80], clean[160];
                        memcpy(actor, lbl1 + off, l - 5);
                        actor[l - 5] = 0;
                        utf16le_to_utf8_clean(txt2 + toff, txt2_sz - toff, clean, sizeof clean);
                        add_name_entry(actor, clean);
                    }
                }
            }
            off += l + 4;
        }
    }
}

static const char *preferred_bootup_pack(void) {
    const char *lang = settings_language();
    if (!lang) return NULL;
    static const struct { const char *code, *pack; } map[] = {
        {"en-US", "Pack/Bootup_USen.pack"},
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

static void ensure_names_loaded_locked(void) {
    if (g_names.tried) return;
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
    uint8_t *pack_buf = NULL;
    size_t pack_sz = 0;
    const char *used_pack = NULL;
    const char *pref = preferred_bootup_pack();
    if (pref) {
        pack_buf = read_rom_file(pref, &pack_sz);
        if (pack_buf) used_pack = pref;
    }
    for (size_t i = 0; !pack_buf && i < sizeof(k_packs) / sizeof(k_packs[0]); i++) {
        if (pref && !strcmp(pref, k_packs[i])) continue;
        pack_buf = read_rom_file(k_packs[i], &pack_sz);
        if (pack_buf) used_pack = k_packs[i];
    }
    if (!pack_buf) return;
    g_names.tried = true;

    size_t dec_pack_n = 0;
    uint8_t *dec_pack = (pack_sz >= 16 && !memcmp(pack_buf, "Yaz0", 4))
                            ? yaz0_decompress(pack_buf, pack_sz, &dec_pack_n) : NULL;
    const uint8_t *pbuf = dec_pack ? dec_pack : pack_buf;
    size_t psz = dec_pack ? dec_pack_n : pack_sz;

    int msbt_files = 0;
    SarcArchive bootup;
    if (!sarc_read(pbuf, psz, false, &bootup)) { free(dec_pack); free(pack_buf); return; }
    SarcFile *msg_ssarc = NULL;
    for (int i = 0; i < bootup.count; i++) {
        if (!strncmp(bootup.files[i].name, "Message/Msg_", 12)) {
            msg_ssarc = &bootup.files[i];
            break;
        }
    }
    if (msg_ssarc && msg_ssarc->data && msg_ssarc->size >= 16) {
        size_t dec_n = 0;
        uint8_t *dec = !memcmp(msg_ssarc->data, "Yaz0", 4)
                           ? yaz0_decompress(msg_ssarc->data, msg_ssarc->size, &dec_n)
                           : NULL;
        const uint8_t *sbuf = dec ? dec : msg_ssarc->data;
        size_t ssz = dec ? dec_n : msg_ssarc->size;
        SarcArchive msgs;
        if (sarc_read(sbuf, ssz, false, &msgs)) {
            for (int i = 0; i < msgs.count; i++) {
                const char *nm = msgs.files[i].name;
                size_t len = strlen(nm);
                if ((!strncmp(nm, "ActorType/", 10) || !strncmp(nm, "ActorMsg/", 9)) &&
                    len > 5 && !strcmp(nm + len - 5, ".msbt")) {
                    parse_msbt_actor_names(msgs.files[i].data, msgs.files[i].size);
                    msbt_files++;
                }
            }
            sarc_free(&msgs);
        }
        free(dec);
    }
    sarc_free(&bootup);
    free(dec_pack);
    free(pack_buf);
    if (g_names.count > 1) qsort(g_names.entries, (size_t)g_names.count, sizeof(*g_names.entries), name_entry_cmp);
    LOG("[thor] loaded %d item names from %s (%d msbt files)\n", g_names.count, used_pack ? used_pack : "?", msbt_files);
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
    const char *found = NULL;
    if (g_names.count > 0) {
        ThorNameEntry key = {.actor = (char *)actor};
        ThorNameEntry *e = (ThorNameEntry *)bsearch(&key, g_names.entries, (size_t)g_names.count, sizeof(key), name_entry_cmp);
        if (e) found = e->name;
    }
    if (found && found[0]) snprintf(out, out_cap, "%s", found);
    pthread_mutex_unlock(&g_names_lock);
    if (!out[0]) format_fallback_name(actor, out, out_cap);
    return out;
}
