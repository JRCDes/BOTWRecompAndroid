// Read-only telemetry for WatchMapServer (1.0.0 / 1.9.0) and ThorPresentation dual-screen companion.
// Offsets for 1.0.0 are verified against 2094f152836683a3632c6153fd84ab80;
// offsets for 1.9.0 are from runtime/coop.c, runtime/hle/gdt_runes.c, and runtime/hle/pouch.c.
// /proc/self/mem pread() fails safely across guest unload/reboot; worker threads never dereference guest pointers.
#ifdef __ANDROID__
#include <jni.h>
#include <fcntl.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include "cpu.h"
#include "hle.h"
#include "rt.h"
#include "platform.h"
#include "settings.h"
#include "thor_assets.h"
#include "ui/menu.h"

extern int g_start_screen;
extern const char *vk_gpu_desc(void);
extern double vk_frame_gpu_ms(void);
extern uint64_t renderer_present_count(void);
extern bool framepace_in_menu(void);
extern bool menu_input_captured(void);
extern uint64_t input_buttons_now(void);
extern int gdt_rune(uint32_t *owned);
extern bool touch_companion_select_rune(int rune, bool activate_after);
extern void touch_companion_activate_rune(void);
extern bool touch_companion_quick_wheel(int dir_kind, int steps);

static uint64_t epoch = 1, sequence;
static int memory_fd = -1;
static pthread_once_t memory_once = PTHREAD_ONCE_INIT;
static void open_memory(void) { memory_fd = open("/proc/self/mem", O_RDONLY | O_CLOEXEC); }

RT_ON_RESET(watch_map_reset) {
    __atomic_add_fetch(&epoch, 1, __ATOMIC_RELAXED);
    __atomic_store_n(&sequence, 0, __ATOMIC_RELAXED);
}

static bool read_guest(uint64_t address, void *out, size_t size) {
    if (!g_guest_lo || address < GUEST_LO || address > GUEST_HI - size) return false;
    pthread_once(&memory_once, open_memory);
    return memory_fd >= 0 && pread(memory_fd, out, size, (off_t)address) == (ssize_t)size;
}

static bool read_ptr(uint64_t address, uint64_t *out) {
    return read_guest(address, out, sizeof(*out)) && *out >= GUEST_LO && *out < GUEST_HI;
}

static bool supported_100(void) {
    static const uint32_t offsets[] = {0x7aefdc, 0x7af038, 0x69535c, 0xd596bc};
    static const uint32_t expected[] = {0xf81e0ff3, 0x91022273, 0xf9461508, 0x9000a976};
    for (unsigned i = 0; i < 4; i++) {
        uint32_t word;
        if (!read_guest(MAIN_BASE + offsets[i], &word, 4) || word != expected[i]) return false;
    }
    return true;
}

static bool supported_190(void) {
    if (g_game_version != 190) return false;
    static const uint32_t offsets[] = {0xd8aaa0, 0xd7b8e4, 0xd7b7a4, 0xd8ad10};
    static const uint32_t expected[] = {0xa9bd7bfd, 0xb9403c08, 0xb9403c08, 0xb9861009};
    for (unsigned i = 0; i < 4; i++) {
        uint32_t word;
        if (!read_guest(MAIN_BASE + offsets[i], &word, 4) || word != expected[i]) return false;
    }
    return true;
}

typedef struct { int32_t size, capacity; uint64_t data; } WatchArray;

// The live TriggerParam on 1.0.0 contains FlagProxy values; the backing Flag holds the name hash.
static bool flag_array_100(uint64_t param, unsigned offset, uint32_t hash, unsigned hash_offset, WatchArray *found) {
    WatchArray outer;
    if (!read_guest(param + offset, &outer, sizeof outer) || outer.size < 1 || outer.size > 64) return false;
    uint64_t arrays[64];
    if (!read_guest(outer.data, arrays, outer.size * 8)) return false;
    for (int i = 0; i < outer.size; i++) {
        WatchArray item;
        uint64_t proxy, backing;
        uint32_t name_hash;
        if (!read_guest(arrays[i], &item, sizeof item) || item.size < 1 || item.size > 200) continue;
        if (!read_ptr(item.data, &proxy) || !read_ptr(proxy + 8, &backing)) continue;
        if (read_guest(backing + hash_offset, &name_hash, 4) && name_hash == hash) {
            *found = item;
            return true;
        }
    }
    return false;
}

static bool valid_position(const float p[3]) {
    return isfinite(p[0]) && isfinite(p[1]) && isfinite(p[2]) &&
           fabsf(p[0]) <= 5000 && fabsf(p[2]) <= 5000 && fabsf(p[1]) < 10000;
}

static bool live_flags_100(uint64_t *live) {
    uint64_t manager, ref;
    return read_ptr(MAIN_BASE + 0x22df9e8, &manager) && read_ptr(manager + 0xbd8, &ref) && read_ptr(ref, live);
}

static bool live_flags_190(uint64_t *live) {
    uint64_t manager;
    return read_ptr(MAIN_BASE + 0x1e3b188, &manager) && read_ptr(manager + 0xc00, live);
}

// Scalar flags are sorted by unsigned CRC32 in 1.0.0.
static bool scalar_flag_100(uint64_t live, unsigned offset, uint32_t hash, unsigned hash_offset, uint64_t *result) {
    WatchArray a;
    if (!read_guest(live + offset, &a, sizeof a) || a.size < 1 || a.size > 65536 || a.capacity < a.size) return false;
    int lo = 0, hi = a.size - 1;
    while (lo <= hi) {
        int mid = lo + (hi - lo) / 2;
        uint64_t proxy, backing;
        uint32_t candidate;
        if (!read_ptr(a.data + mid * 8, &proxy) || !read_ptr(proxy + 8, &backing) ||
            !read_guest(backing + hash_offset, &candidate, 4)) return false;
        if (candidate == hash) { *result = proxy; return true; }
        if (candidate < hash) lo = mid + 1; else hi = mid - 1;
    }
    return false;
}

// Direct Flag* lookup on 1.9.0 (gdt_runes.c: s32 array +0x18, hash +0x1c, value +0x18).
static bool scalar_flag_direct(uint64_t live, unsigned offset, uint32_t hash, unsigned hash_offset, uint64_t *result) {
    int32_t n = 0;
    uint64_t p = 0;
    if (!read_guest(live + offset, &n, 4) || !read_ptr(live + offset + 8, &p)) return false;
    if (n <= 0 || n > 65536) return false;
    uint64_t ptrs[256];
    for (int base = 0; base < n; base += 256) {
        int chunk = n - base < 256 ? n - base : 256;
        if (!read_guest(p + (uint64_t)base * 8, ptrs, (size_t)chunk * 8)) return false;
        for (int i = 0; i < chunk; i++) {
            uint64_t f = ptrs[i];
            uint32_t cand = 0;
            if (f >= GUEST_LO && f < GUEST_HI && read_guest(f + hash_offset, &cand, 4) && cand == hash) {
                *result = f;
                return true;
            }
        }
    }
    return false;
}

static uint32_t name_hash(const char *name) {
    uint32_t crc = ~0u;
    for (; *name; name++) {
        crc ^= (unsigned char)*name;
        for (int bit = 0; bit < 8; bit++) crc = (crc >> 1) ^ (0xedb88320u & (0u - (crc & 1)));
    }
    return ~crc;
}

static int objectives_json_100(char *json, size_t capacity, bool *available) {
    uint64_t live, proxy, manager, quest, step, indicator;
    WatchArray quests, steps;
    int32_t selected, current;
    *available = false;
    json[0] = 0;
    if (!live_flags_100(&live) || !scalar_flag_100(live, 0x18, name_hash("QuestIndexSetPointGuide"), 0x1c, &proxy) ||
        !read_guest(proxy + 16, &selected, 4)) return 0;
    if (selected < 0) { *available = true; return 0; }
    if (!read_ptr(MAIN_BASE + 0x22ec060, &manager) || !read_guest(manager + 0xb8, &quests, sizeof quests) ||
        quests.size < 1 || quests.size > 1024 || selected >= quests.size ||
        !read_ptr(quests.data + selected * 8, &quest) || !read_guest(quest + 0x140, &current, 4) ||
        !read_guest(quest + 0xa0, &steps, sizeof steps) || steps.size < 1 || steps.size > 64 ||
        current < 0 || current >= steps.size || !read_ptr(steps.data + current * 8, &step)) return 0;
    if (!read_guest(step + 0x78, &indicator, 8)) return 0;
    if (!indicator) { *available = true; return 0; }
    int used = 0, count = 0;
    for (int group = 0; group < 2; group++) {
        WatchArray actors;
        if (!read_guest(indicator + 8 + group * 32, &actors, sizeof actors) || actors.size < 0 || actors.size > 32) return 0;
        for (int i = 0; i < actors.size; i++) {
            uint64_t actor, key;
            float pos[3];
            char off[128] = {0};
            if (!read_ptr(actors.data + i * 8, &actor) || !read_guest(actor + 0x28, pos, sizeof pos) ||
                !read_ptr(actor + 0x40, &key) || !read_guest(key, off, sizeof off) || !memchr(off, 0, sizeof off)) return 0;
            if (*off) {
                unsigned char done;
                if (!scalar_flag_100(live, 8, name_hash(off), 0xc, &proxy) || !read_guest(proxy + 16, &done, 1)) return 0;
                if (done & 1) continue;
            }
            if (!valid_position(pos) || count == 32) continue;
            int size = snprintf(json + used, capacity - used, "%s{\"id\":%d,\"x\":%.3f,\"z\":%.3f}",
                                count ? "," : "", group * 32 + i, pos[0], pos[2]);
            if (size < 0 || (size_t)size >= capacity - used) return 0;
            used += size; count++;
        }
    }
    int32_t selected_again, current_again;
    if (!scalar_flag_100(live, 0x18, name_hash("QuestIndexSetPointGuide"), 0x1c, &proxy) ||
        !read_guest(proxy + 16, &selected_again, 4) || selected_again != selected ||
        !read_guest(quest + 0x140, &current_again, 4) || current_again != current) return 0;
    *available = true;
    return used;
}

static int markers_json_100(char *json, size_t capacity, bool *available) {
    uint64_t live;
    WatchArray positions, types;
    *available = false;
    json[0] = 0;
    if (!live_flags_100(&live)) return 0;
    if (!flag_array_100(live, 0x108, 0xea9def3f, 0x3c, &positions) ||
        !flag_array_100(live, 0xa8, 0x9383490e, 0x1c, &types) || positions.size != types.size) return 0;
    uint64_t pos_ptrs[200], type_ptrs[200];
    if (!read_guest(positions.data, pos_ptrs, positions.size * 8) || !read_guest(types.data, type_ptrs, types.size * 8)) return 0;
    int used = 0, count = 0;
    for (int i = 0; i < positions.size; i++) {
        float pos[3];
        int32_t type;
        if (!read_guest(pos_ptrs[i] + 16, pos, sizeof pos) || !read_guest(type_ptrs[i] + 16, &type, 4)) return 0;
        if (type < 0 || type > 63 || !valid_position(pos)) continue;
        int size = snprintf(json + used, capacity - used, "%s{\"id\":%d,\"type\":%d,\"x\":%.3f,\"z\":%.3f}",
                            count ? "," : "", i, type, pos[0], pos[2]);
        if (size < 0 || (size_t)size >= capacity - used) return 0;
        used += size;
        count++;
    }
    *available = true;
    return used;
}

static bool safe_ascii_id(const char *s, size_t max_len) {
    if (!s || !s[0]) return false;
    for (size_t i = 0; i < max_len && s[i]; i++) {
        char c = s[i];
        if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_'))
            return false;
    }
    return true;
}

static void json_escape(const char *src, char *dst, size_t cap) {
    size_t j = 0;
    for (size_t i = 0; src && src[i] && j + 2 < cap; i++) {
        char c = src[i];
        if (c == '"' || c == '\\') {
            if (j + 3 >= cap) break;
            dst[j++] = '\\';
            dst[j++] = c;
        } else if ((unsigned char)c >= 0x20) {
            dst[j++] = c;
        }
    }
    dst[j] = 0;
}

static bool read_player_and_map(bool *is_190_out, float position[3], char heading[32],
                                char map_out[68], uint64_t *info_out, uint64_t *actor_out) {
    bool is_190 = supported_190();
    bool is_100 = !is_190 && supported_100();
    if (!is_190 && !is_100) return false;
    *is_190_out = is_190;

    uint64_t info = 0, actor = 0, text = 0;
    uint64_t pinfo_ref = is_190 ? (MAIN_BASE + 0x1e13ed0ull) : (MAIN_BASE + 0x22b2c10ull);
    uint64_t map_ref = is_190 ? (MAIN_BASE + 0x1dae3a0ull) : (MAIN_BASE + 0x22e4440ull);
    char map[33] = {0}, sub[33] = {0};
    if (!read_ptr(pinfo_ref, &info) || !read_ptr(info + 0x60, &actor) ||
        !read_guest(info + 0x88, position, sizeof(float) * 3) || !valid_position(position) ||
        !read_ptr(map_ref + 8, &text) || !read_guest(text, map, 32) || !safe_ascii_id(map, 32))
        return false;

    if (is_190 && strcmp(map, "MainField") != 0) {
        uint64_t sub_ptr = 0;
        if (read_ptr(MAIN_BASE + 0x1dae3d8ull + 8, &sub_ptr) && read_guest(sub_ptr, sub, 32) && safe_ascii_id(sub, 32))
            snprintf(map_out, 68, "%s/%s", map, sub);
        else
            snprintf(map_out, 68, "%s", map);
    } else {
        snprintf(map_out, 68, "%s", map);
    }

    snprintf(heading, 32, "null");
    float matrix[12];
    if (read_guest(actor + 0x398, matrix, sizeof matrix) &&
        fabsf(matrix[3] - position[0]) < .2f && fabsf(matrix[7] - position[1]) < .2f && fabsf(matrix[11] - position[2]) < .2f &&
        isfinite(matrix[2]) && isfinite(matrix[10]) && fabsf(matrix[2] * matrix[2] + matrix[10] * matrix[10] - 1) < .1f) {
        float angle = atan2f(matrix[2], -matrix[10]) * (180.f / 3.14159265359f);
        if (angle < 0) angle += 360;
        snprintf(heading, 32, "%.2f", angle);
    }
    *info_out = info;
    *actor_out = actor;
    return true;
}

static int read_selected_rune_safe(uint32_t *owned_out) {
    static const uint32_t k_rune_got[8] = {
        0x191bccf9u, 0x3e4a4bd5u, 0x795e7bbcu, 0x7504085du,
        0x5992b256u, 0xf7dd3e03u, 0xc9328299u, 0x89ebcae4u
    };
    if (owned_out) *owned_out = 0xFFu;
    if (g_game_version != 190) return -1;
    uint64_t live = 0, flag = 0;
    if (!live_flags_190(&live) || !scalar_flag_direct(live, 0x18, 0xa439d800u, 0x1c, &flag)) return -1;
    int32_t val = -1;
    if (!read_guest(flag + 0x18, &val, 4)) return -1;
    if (owned_out) {
        uint32_t mask = 0;
        bool all = true;
        for (int i = 0; i < 8; i++) {
            uint64_t bf = 0;
            uint8_t b = 0;
            if (!scalar_flag_direct(live, 0x08, k_rune_got[i], 0x0c, &bf) || !read_guest(bf + 0x0b, &b, 1)) {
                all = false;
                break;
            }
            if (b) mask |= (1u << i);
        }
        if (mask & 1u) mask |= 2u;
        if (all && mask) *owned_out = mask;
    }
    return (val >= 0 && val <= 7) ? val : -1;
}

static void read_equipped_safe(char out[4][64], int values[4]) {
    for (int i = 0; i < 4; i++) out[i][0] = 0, values[i] = -1;
    uint64_t ref = g_game_version == 160 ? 0x2ca6d50ull : g_game_version == 182 ? 0x1cb6cf8ull : g_game_version == 190 ? 0x1e18570ull : 0;
    if (!ref) return;
    uint64_t inst = 0;
    if (!read_ptr(MAIN_BASE + ref, &inst)) return;
    uint64_t head = inst + 0x68, lo = inst + 0x98, hi = lo + 420ull * 0x298ull;
    if (hi > GUEST_HI) return;
    int32_t node_off = 0;
    uint64_t node = 0;
    if (!read_guest(head + 0x14, &node_off, 4) || node_off != 8 || !read_ptr(head + 8, &node)) return;
    for (int n = 0; node != head && n <= 420; n++) {
        uint64_t item = node - 8;
        if (item < lo || item >= hi || (item - lo) % 0x298ull) break;
        int32_t type = -1;
        uint8_t equipped = 0;
        if (!read_guest(item + 0x18, &type, 4) || !read_guest(item + 0x24, &equipped, 1)) break;
        int slot = type == 0 ? 0 : type == 1 ? 1 : type == 3 ? 2 : type == 2 ? 3 : -1;
        if (equipped && slot >= 0) {
            char name[64] = {0};
            int32_t val = -1;
            if (read_guest(item + 0x3c, name, 63) && safe_ascii_id(name, 63)) {
                snprintf(out[slot], 64, "%s", name);
                if (read_guest(item + 0x20, &val, 4)) values[slot] = val;
            }
        }
        if (!read_ptr(node + 8, &node)) break;
    }
}

static int read_towers_safe(void) {
    static pthread_mutex_t t_lock = PTHREAD_MUTEX_INITIALIZER;
    static uint64_t cached_epoch;
    static uint64_t last_try_ms;
    static uint64_t cached_addrs[15];
    static bool cached_100;
    static bool have_cache;

    uint32_t want_hash[15];
    for (int i = 0; i < 15; i++) {
        char name[20];
        snprintf(name, sizeof name, "MapTower_%02d", i + 1);
        want_hash[i] = name_hash(name);
    }

    uint64_t cur_epoch = __atomic_load_n(&epoch, __ATOMIC_RELAXED);
    pthread_mutex_lock(&t_lock);
    if (have_cache && cached_epoch == cur_epoch) {
        int mask = 0;
        bool ok = true;
        for (int i = 0; i < 15; i++) {
            uint64_t addr = cached_addrs[i];
            if (!addr) { ok = false; break; }
            if (cached_100) {
                uint64_t backing = 0;
                uint32_t h = 0;
                uint8_t b = 0;
                if (!read_ptr(addr + 8, &backing) || !read_guest(backing + 0x0c, &h, 4) ||
                    h != want_hash[i] || !read_guest(addr + 16, &b, 1)) {
                    ok = false;
                    break;
                }
                if (b & 1u) mask |= (1 << i);
            } else {
                uint8_t hdr[16];
                uint32_t h = 0;
                if (!read_guest(addr, hdr, sizeof hdr)) { ok = false; break; }
                memcpy(&h, hdr + 0x0c, 4);
                if (h != want_hash[i]) { ok = false; break; }
                if (hdr[0x0b] != 0) mask |= (1 << i);
            }
        }
        if (ok) {
            pthread_mutex_unlock(&t_lock);
            return mask;
        }
        have_cache = false;
    }

    uint64_t now_ms = plat_now_ns() / 1000000ull;
    if (cached_epoch == cur_epoch && last_try_ms && now_ms >= last_try_ms && now_ms - last_try_ms < 1500ull) {
        pthread_mutex_unlock(&t_lock);
        return -1;
    }
    cached_epoch = cur_epoch;
    last_try_ms = now_ms;
    memset(cached_addrs, 0, sizeof cached_addrs);

    if (supported_100()) {
        uint64_t live = 0;
        if (live_flags_100(&live)) {
            int mask = 0, found = 0;
            for (int i = 0; i < 15; i++) {
                uint64_t proxy = 0;
                uint8_t b = 0;
                if (!scalar_flag_100(live, 8, want_hash[i], 0x0c, &proxy) || !read_guest(proxy + 16, &b, 1)) break;
                cached_addrs[i] = proxy;
                if (b & 1u) mask |= (1 << i);
                found++;
            }
            if (found == 15) {
                cached_100 = true;
                have_cache = true;
                pthread_mutex_unlock(&t_lock);
                return mask;
            }
        }
        pthread_mutex_unlock(&t_lock);
        return -1;
    }

    uint64_t ref = g_game_version == 160 ? 0x2cd1700ull : g_game_version == 182 ? 0x1cd9908ull :
                   g_game_version == 190 ? 0x1e3b188ull : 0;
    uint64_t inst = 0;
    if (!ref || !read_ptr(MAIN_BASE + ref, &inst)) {
        pthread_mutex_unlock(&t_lock);
        return -1;
    }

    int offs[51], noffs = 0;
    offs[noffs++] = 0xc00;  // 1.9.0 live TriggerParam
    for (int o = 0xb00; o < 0xd80; o += 8) if (o != 0xc00) offs[noffs++] = o;

    for (int k = 0; k < noffs; k++) {
        uint64_t tp = 0, ptr_base = 0, rune_flag = 0;
        int32_t n = 0;
        if (!read_ptr(inst + (uint64_t)offs[k], &tp) ||
            !scalar_flag_direct(tp, 0x18, 0xa439d800u, 0x1c, &rune_flag) ||
            !read_guest(tp + 0x08, &n, 4) || !read_ptr(tp + 0x10, &ptr_base) ||
            n <= 0 || n > 400000) continue;

        uint64_t pt_buf[256];
        int mask = 0, found = 0;
        uint64_t addrs[15] = {0};
        for (int base = 0; base < n && found < 15; base += 256) {
            int chunk = n - base < 256 ? n - base : 256;
            if (!read_guest(ptr_base + (uint64_t)base * 8ull, pt_buf, (size_t)chunk * 8ull)) break;
            for (int j = 0; j < chunk; j++) {
                uint64_t f = pt_buf[j];
                uint8_t hdr[16];
                if (f < GUEST_LO || f >= GUEST_HI || !read_guest(f, hdr, sizeof hdr)) continue;
                uint32_t h = 0;
                memcpy(&h, hdr + 0x0c, 4);
                for (int i = 0; i < 15; i++) {
                    if (!addrs[i] && h == want_hash[i]) {
                        addrs[i] = f;
                        if (hdr[0x0b] != 0) mask |= (1 << i);
                        found++;
                        break;
                    }
                }
            }
        }
        if (found == 15) {
            memcpy(cached_addrs, addrs, sizeof addrs);
            cached_100 = false;
            have_cache = true;
            LOG("[thor] towers live tp=+0x%x mask=0x%04x\n", offs[k], mask);
            pthread_mutex_unlock(&t_lock);
            return mask;
        }
        if (found > 0) break;  // found the TriggerParam but incomplete
    }
    pthread_mutex_unlock(&t_lock);
    return -1;
}

// The player's pins (5) and stamps (100) as the map keeps them, in the same world-map object as the revealed mask:
// count/capacity and a pointer array at +0x658/+0x660 (pins) and +0x610/+0x618 (stamps); each marker object has its
// kind at +0x1C, x/y/z at +0x28, and bit 4 of +0x3C set while it is placed. Exact-build vtables guard every read.
// Writes "[[kind,x,z],...]" into out; false when it doesn't look right.
static bool read_map_markers_safe(char *out, size_t cap) {
    uint64_t root = 0, vt_off = 0, pin_vt = 0, stamp_vt = 0;
    if (g_game_version == 190) root = 0x1e17ef8ull, vt_off = 0x1cdd6c8ull, pin_vt = 0x1cdd438ull, stamp_vt = 0x1cdd340ull;
    else if (g_game_version == 160) root = 0x2ca63b0ull, vt_off = 0x2b86848ull, pin_vt = 0x2b866b0ull, stamp_vt = 0x2b874f0ull;
    else return false;
    uint64_t obj = 0, vt = 0;
    if (!read_ptr(MAIN_BASE + root, &obj) || (obj & 7u) || !read_guest(obj, &vt, 8) || vt != MAIN_BASE + vt_off) return false;
    size_t o = 0;
    o += (size_t)snprintf(out + o, cap - o, "[");
    int written = 0;
    for (int group = 0; group < 2; group++) {
        int32_t count = 0, capn = 0;
        uint64_t arr = 0;
        uint32_t cnt_off = group == 0 ? 0x658 : 0x610;
        int want = group == 0 ? 5 : 100;
        if (!read_guest(obj + cnt_off, &count, 4) || !read_guest(obj + cnt_off + 4, &capn, 4) || count != want || capn != want ||
            !read_ptr(obj + cnt_off + 8, &arr) || (arr & 7u))
            return false;
        for (int i = 0; i < want; i++) {
            uint64_t m = 0, mvt = 0;
            int32_t kind = 0;
            uint32_t flags = 0;
            float xyz[3];
            if (!read_ptr(arr + (uint64_t)i * 8, &m) || (m & 7u) || !read_guest(m, &mvt, 8) ||
                mvt != MAIN_BASE + (group == 0 ? pin_vt : stamp_vt) || !read_guest(m + 0x1C, &kind, 4) ||
                !read_guest(m + 0x3C, &flags, 4) || !read_guest(m + 0x28, xyz, sizeof xyz))
                return false;
            if (!(flags & 16u)) continue;
            if (!isfinite(xyz[0]) || !isfinite(xyz[2]) || fabsf(xyz[0]) > 6000.f || fabsf(xyz[2]) > 5000.f) continue;
            if (group == 0 ? (kind != 37 + i) : (kind < 27 || kind > 35)) continue;
            if (o + 48 >= cap) break;
            o += (size_t)snprintf(out + o, cap - o, "%s[%d,%.0f,%.0f]", written ? "," : "", (int)kind, xyz[0], xyz[2]);
            written++;
        }
    }
    snprintf(out + o, cap - o, "]");
    return true;
}

// Hearts in quarter-heart units: current (actor+0x848), maximum including temporary yellow hearts (actor+0x1868) and
// the red containers (PlayerInfo+0xA0). Read only; anything implausible returns false.
// PlayerInfo+0xA0 is mMaxHeartValue, a FLOAT of quarter hearts (the public decompilation's PlayerInfo: it sits right
// before mStaminaCurrentMax / mStaminaMax at +0xA4 / +0xA8). It used to be read as an int, so the check always failed
// and the HUD page said "unavailable". If the actor's own maximum doesn't fit, the containers stand in for it.
static bool read_hearts_safe(uint64_t info, uint64_t actor, int *life, int *max_life, int *base) {
    int32_t l = 0, m = 0;
    float bf = 0;
    if (!info || !actor || !read_guest(actor + 0x848, &l, 4) || !read_guest(actor + 0x1868, &m, 4) ||
        !read_guest(info + 0xA0, &bf, 4))
        return false;
    int b = isfinite(bf) ? (int)lrintf(bf) : -1;
    static int32_t last_l = -9, last_m = -9, last_b = -9;
    if (l != last_l || m != last_m || b != last_b) {
        static int lines;
        if (lines++ < 60) LOG("[thor] hearts raw: life=%d actorMax=%d containers=%.2f\n", l, m, bf);
        last_l = l, last_m = m, last_b = b;
    }
    if (b <= 0 || b > 120) return false;
    if (m < b || m > b + 120) m = b;
    if (l < 0 || l > m) return false;
    *life = l, *max_life = m, *base = b;
    return true;
}

// ---- HUD page readings (1.9.0 only; each object's vtable must be this build's, every value range-checked)
#define R190(x) (MAIN_BASE + (uint64_t)(x))

// Weather now + forecast and temperature: the world manager (*(0x1e57580), vtable 0x1d518e0) holds 9 sub-managers
// (+0x5c0 count/capacity 9, +0x5c8 their array); [3] the weather one (vtable 0x1d51020: 5 forecast slots, bytes at
// +0x284, 0..8), [4] the temperature one (vtable 0x1d50d78: +0x40 the shown temperature in C, +0x20 / +0x60 the base and
// the instant one). Kinds out: 0 clear, 1 cloudy, 2 rain, 3 thunder, 4 snow (rain shows as snow at -2 C or below).
static bool read_environment_safe(float *temp_c, int forecast[5]) {
    if (g_game_version != 190) return false;
    uint64_t world = 0, vt = 0, arr = 0, wx = 0, tp = 0;
    int32_t count = 0, capn = 0;
    if (!read_ptr(R190(0x1e57580), &world) || (world & 7) || !read_guest(world, &vt, 8) || vt != R190(0x1d518e0) ||
        !read_guest(world + 0x5c0, &count, 4) || !read_guest(world + 0x5c4, &capn, 4) || count != 9 || capn != 9 ||
        !read_ptr(world + 0x5c8, &arr) || (arr & 7) || !read_ptr(arr + 24, &wx) || (wx & 7) ||
        !read_guest(wx, &vt, 8) || vt != R190(0x1d51020) || !read_ptr(arr + 32, &tp) || (tp & 7) ||
        !read_guest(tp, &vt, 8) || vt != R190(0x1d50d78))
        return false;
    uint8_t fc[5];
    float t = 0, base = 0, inst = 0;
    if (!read_guest(wx + 0x284, fc, 5) || !read_guest(tp + 0x40, &t, 4) || !read_guest(tp + 0x20, &base, 4) ||
        !read_guest(tp + 0x60, &inst, 4) || !isfinite(t) || t < -100.f || t > 100.f || !isfinite(base) || !isfinite(inst))
        return false;
    static const int kind[9] = {0, 1, 2, 2, 4, 4, 3, 3, 2};
    for (int i = 0; i < 5; i++) {
        if (fc[i] > 8) return false;
        int k = kind[fc[i]];
        forecast[i] = (k == 2 && (base <= -2.f || inst <= -2.f)) ? 4 : k;
    }
    *temp_c = t;
    return true;
}

// Time of day: the game data's float flag hashed 0x9c79a188 (0..360 degrees, 15 an hour). The float flags: the game
// data manager (*(0x1e3b188), vtable 0x1d210e0) +0xbe0 -> holder -> bank: +0x28 its count, +0x30 an array of pointers
// to flags sorted by hash (vtable 0x1d21bb0, type byte 2 at +8, min / max / value floats at +0x10 / +0x14 / +0x18,
// hash at +0x1c). Minutes since midnight, or -1.
static int read_time_minutes_safe(void) {
    if (g_game_version != 190) return -1;
    uint64_t mgr = 0, vt = 0, holder = 0, bank = 0, arr = 0;
    int32_t count = 0;
    if (!read_ptr(R190(0x1e3b188), &mgr) || (mgr & 7) || !read_guest(mgr, &vt, 8) || vt != R190(0x1d210e0) ||
        !read_ptr(mgr + 0xbe0, &holder) || (holder & 7) || !read_ptr(holder, &bank) || (bank & 7) ||
        !read_guest(bank + 0x28, &count, 4) || count <= 0 || count > 200000 || !read_ptr(bank + 0x30, &arr) || (arr & 7))
        return -1;
    struct { uint64_t vt; uint8_t type, props, pad[2]; float initial, min, max, value; uint32_t hash; } f;
    int lo = 0, hi = count;
    for (int step = 0; lo < hi && step < 20; step++) {
        int mid = lo + (hi - lo) / 2;
        uint64_t p = 0;
        if (!read_ptr(arr + (uint64_t)mid * 8, &p) || (p & 7) || !read_guest(p, &f, sizeof f) || f.vt != R190(0x1d21bb0) ||
            f.type != 2)
            return -1;
        if (f.hash < 0x9c79a188u) lo = mid + 1;
        else hi = mid;
    }
    uint64_t p = 0;
    if (lo >= count || !read_ptr(arr + (uint64_t)lo * 8, &p) || (p & 7) || !read_guest(p, &f, sizeof f) ||
        f.vt != R190(0x1d21bb0) || f.hash != 0x9c79a188u || f.min != 0.f || f.max != 360.f || !isfinite(f.value) ||
        f.value < 0.f || f.value > 360.f)
        return -1;
    return ((int)(f.value * 4.f)) % 1440;
}

// Stamina: PlayerInfo (vtable 0x1cd7b90) +0xa4 now, +0xa8 its maximum; the player actor (vtable 0x1cd7bb8). Floats.
static bool read_stamina_safe(uint64_t info, uint64_t actor, float *now, float *max) {
    if (g_game_version != 190 || !info || !actor) return false;
    uint64_t vt = 0, avt = 0;
    float n = 0, m = 0;
    if (!read_guest(info, &vt, 8) || vt != R190(0x1cd7b90) || !read_guest(actor, &avt, 8) || avt != R190(0x1cd7bb8) ||
        !read_guest(info + 0xa4, &n, 4) || !read_guest(info + 0xa8, &m, 4) || !isfinite(n) || !isfinite(m) || m <= 0 ||
        m > 100000.f || n < 0 || n > m * 3.f)
        return false;
    *now = n, *max = m;
    return true;
}

// The sound meter: one object made once (*(0x1e328d8), vtable 0x1d01cb8); +0x70 is the noise level the HUD gauge
// shows (frame = clamp(value * 0.5) of the gauge, so full at 2.0). Getter 0x7000e7ec90. -1 if unreadable.
static float read_noise_safe(void) {
    if (g_game_version != 190) return -1.f;
    uint64_t obj = 0, vt = 0;
    float v = 0;
    if (!read_ptr(R190(0x1e328d8), &obj) || (obj & 7) || !read_guest(obj, &vt, 8) || vt != R190(0x1d01cb8) ||
        !read_guest(obj + 0x70, &v, 4) || !isfinite(v) || v < 0.f || v > 20.f)
        return -1.f;
    return v;
}

// Sensor-strength finder (test builds): every ~0.25 s, compare the floats in the world-map object around the
// sensor flags (+0x3000..+0x4800) with the last look and log the ones in 0..1.05 that moved, for an ADB session
// where the sensor is pointed at a shrine and away. Capped so it can't flood the log.
static void sensor_finder_tick(void) {
    static float prev[0x600];
    static bool have;
    static uint64_t last_ms;
    static int lines;
    if (g_game_version != 190 || lines >= 1500) return;
    uint64_t now = plat_now_ns() / 1000000ull;
    if (last_ms && now - last_ms < 250) return;
    last_ms = now;
    uint64_t obj = 0, vt = 0;
    float cur[0x600];
    if (!read_ptr(R190(0x1e17ef8), &obj) || (obj & 7) || !read_guest(obj, &vt, 8) || vt != R190(0x1cdd6c8) ||
        !read_guest(obj + 0x3000, cur, sizeof cur)) {
        have = false;
        return;
    }
    if (have) {
        for (int i = 0; i < 0x600 && lines < 1500; i++) {
            float a = prev[i], b = cur[i];
            if (!isfinite(a) || !isfinite(b) || a == b) continue;
            if (a < 0.f || a > 1.05f || b < 0.f || b > 1.05f || fabsf(a - b) < 0.01f) continue;
            LOG("[sensor-find] %llu +0x%x %.3f -> %.3f\n", (unsigned long long)now, 0x3000 + i * 4, a, b);
            lines++;
        }
    }
    memcpy(prev, cur, sizeof cur);
    have = true;
}

// The Sheikah Sensor: in the world-map object (as the reveal mask), +0x38ac on/off and +0x38a8 what it looks for.
static int read_sensor_safe(int *mode) {
    if (g_game_version != 190) return -1;
    uint64_t obj = 0, vt = 0;
    int32_t m = 0;
    uint8_t on = 0;
    if (!read_ptr(R190(0x1e17ef8), &obj) || (obj & 7) || !read_guest(obj, &vt, 8) || vt != R190(0x1cdd6c8) ||
        !read_guest(obj + 0x38a8, &m, 4) || !read_guest(obj + 0x38ac, &on, 1) || on > 1 || m < 0 || m > 64)
        return -1;
    *mode = m;
    return on;
}

// The map screen's own record of revealed tower regions: a 15-bit mask (bit i = MapTower_(i+1)) kept in the
// world-map object, which is what the game itself uses to pick the fogged or revealed map art.
// Exact-build addresses; anything that does not look right returns -1.
static int read_reveal_mask_safe(void) {
    uint64_t root = 0, vt_off = 0;
    if (g_game_version == 190) root = 0x1e17ef8ull, vt_off = 0x1cdd6c8ull;
    else if (g_game_version == 160) root = 0x2ca63b0ull, vt_off = 0x2b86848ull;
    else return -1;
    uint64_t obj = 0, vt = 0;
    uint32_t mask = 0, again = 0;
    if (!read_ptr(MAIN_BASE + root, &obj) || (obj & 7u) || !read_guest(obj, &vt, 8) || vt != MAIN_BASE + vt_off ||
        !read_guest(obj + 0x120, &mask, 4) || (mask & ~0x7FFFu) || !read_guest(obj + 0x120, &again, 4) || again != mask)
        return -1;
    return (int)mask;
}

// Friendly place for the companion header: shrine names for CDungeon/DungeonNNN, "Hyrule" in the field.
static void place_label(const char *map, char *out, size_t cap) {
    out[0] = 0;
    if (!map || !map[0]) return;
    const char *slash = strchr(map, '/');
    const char *leaf = slash ? slash + 1 : map;
    if (!strcmp(map, "MainField")) {
        snprintf(out, cap, "Hyrule");
    } else if (!strncmp(map, "AocField", 8)) {
        snprintf(out, cap, "Trial of the Sword");
    } else if (leaf[0] && thor_lookup_place_name(leaf, out, cap)) {
        // shrine or named location
    } else if (!strncmp(leaf, "Dungeon", 7) || !strncmp(map, "CDungeon", 8)) {
        snprintf(out, cap, "Shrine");
    } else if (!strncmp(leaf, "RemainsElectric", 15) || !strncmp(leaf, "RemainsFire", 11) ||
               !strncmp(leaf, "RemainsWater", 12) || !strncmp(leaf, "RemainsWind", 11)) {
        snprintf(out, cap, "Divine Beast");
    } else if (!strncmp(map, "FinalTrial", 10) || !strncmp(leaf, "FinalTrial", 10)) {
        snprintf(out, cap, "Final Trial");
    } else {
        snprintf(out, cap, "Interior");
    }
}

JNIEXPORT jstring JNICALL Java_com_botwrecompandroid_WatchMapServer_nativeMapState(JNIEnv *env, jclass cls) {
    (void)cls;
    const char *unavailable = "{\"version\":1,\"status\":\"unavailable\",\"player\":null,\"markers\":[],\"markersAvailable\":false}";
    if (g_start_screen || g_rt_unwind) return (*env)->NewStringUTF(env, unavailable);
    uint64_t generation = __atomic_load_n(&epoch, __ATOMIC_RELAXED), info = 0, actor = 0;
    float position[3];
    char heading[32], map[68];
    bool is_190 = false;
    if (!read_player_and_map(&is_190, position, heading, map, &info, &actor))
        return (*env)->NewStringUTF(env, unavailable);

    if (strcmp(map, "MainField") != 0) {
        char indoor[224];
        snprintf(indoor, sizeof indoor, "{\"version\":1,\"status\":\"interior\",\"map\":\"%s\",\"player\":null,\"markers\":[],\"markersAvailable\":false}", map);
        return (*env)->NewStringUTF(env, indoor);
    }

    char markers[14000], objectives[3000], json[24576];
    bool available = false, objectives_available = false;
    int length = 0, objectives_length = 0;
    if (!is_190) {
        length = markers_json_100(markers, sizeof markers, &available);
        objectives_length = objectives_json_100(objectives, sizeof objectives, &objectives_available);
    }
    if (!available) length = 0;
    markers[length] = 0;
    objectives[objectives_available ? objectives_length : 0] = 0;

    uint64_t again = 0;
    uint64_t pinfo_ref = is_190 ? (MAIN_BASE + 0x1e13ed0ull) : (MAIN_BASE + 0x22b2c10ull);
    if (g_rt_unwind || g_start_screen || generation != __atomic_load_n(&epoch, __ATOMIC_RELAXED) ||
        !read_ptr(pinfo_ref, &again) || again != info ||
        !read_ptr(info + 0x60, &again) || again != actor)
        return (*env)->NewStringUTF(env, unavailable);

    snprintf(json, sizeof json,
        "{\"version\":1,\"session\":\"%llu-%llu\",\"sequence\":%llu,\"sampleAgeMs\":0,\"status\":\"ready\",\"map\":\"MainField\","
        "\"player\":{\"x\":%.3f,\"y\":%.3f,\"z\":%.3f,\"headingDegrees\":%s},\"markersAvailable\":%s,\"markers\":[%s],"
        "\"objectivesAvailable\":%s,\"objectives\":[%s]}",
        (unsigned long long)getpid(), (unsigned long long)generation,
        (unsigned long long)__atomic_add_fetch(&sequence, 1, __ATOMIC_RELAXED),
        position[0], position[1], position[2], heading, available ? "true" : "false", markers,
        objectives_available ? "true" : "false", objectives);
    return (*env)->NewStringUTF(env, json);
}

JNIEXPORT jstring JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeCompanionState(JNIEnv *env, jclass cls) {
    (void)cls;
    static uint64_t last_ns, last_frames;
    static float cached_fps;
    uint64_t now = plat_now_ns(), frames = renderer_present_count();
    if (!last_ns) {
        last_ns = now;
        last_frames = frames;
    } else if (now - last_ns >= 450000000ull) {
        cached_fps = (float)(frames - last_frames) * 1e9f / (float)(now - last_ns);
        last_ns = now;
        last_frames = frames;
    }

    PlatDeviceStats ds;
    memset(&ds, 0, sizeof ds);
    plat_device_stats(&ds);
    char gpu_esc[200];
    json_escape(vk_gpu_desc(), gpu_esc, sizeof gpu_esc);

    bool in_game = !g_start_screen && !g_rt_unwind;
    bool have_world = false;
    bool is_190 = false;
    float pos[3] = {0, 0, 0};
    char heading[32] = "null", map[68] = "";
    uint64_t info = 0, actor = 0;
    if (in_game) have_world = read_player_and_map(&is_190, pos, heading, map, &info, &actor);

    int rune = in_game ? read_selected_rune_safe(NULL) : -1;
    int towers = (in_game && have_world) ? read_towers_safe() : -1;
    int reveal = (in_game && have_world) ? read_reveal_mask_safe() : -1;
    int lit = reveal >= 0 ? reveal : towers;
    const char *tower_src = reveal >= 0 ? "map" : towers >= 0 ? "flags" : "none";
    char eq[4][64] = {{0}};
    char eq_disp[4][160] = {{0}};
    char eq_esc[4][256] = {{0}};
    int eq_val[4] = {-1, -1, -1, -1};
    if (in_game) {
        read_equipped_safe(eq, eq_val);
        for (int i = 0; i < 4; i++) {
            if (eq[i][0]) {
                thor_lookup_item_name(eq[i], eq_disp[i], sizeof eq_disp[i]);
                json_escape(eq_disp[i], eq_esc[i], sizeof eq_esc[i]);
            }
        }
    }
    char marks[4600] = "[]";
    int life = -1, life_max = -1, life_base = -1;
    if (in_game && have_world) {
        if (!read_map_markers_safe(marks, sizeof marks)) snprintf(marks, sizeof marks, "[]");
        if (!read_hearts_safe(info, actor, &life, &life_max, &life_base)) life = life_max = life_base = -1;
    }
    float temp_c = -999.f, stam = -1.f, stam_max = -1.f, noise = -1.f;
    int forecast[5] = {-1, -1, -1, -1, -1}, minutes = -1, sensor = -1, sensor_mode = -1;
    if (in_game && have_world) {
        if (!read_environment_safe(&temp_c, forecast)) temp_c = -999.f, forecast[0] = -1;
        minutes = read_time_minutes_safe();
        if (!read_stamina_safe(info, actor, &stam, &stam_max)) stam = stam_max = -1.f;
        sensor = read_sensor_safe(&sensor_mode);
        noise = read_noise_safe();
        sensor_finder_tick();
    }
    int eq_max[4] = {-1, -1, -1, -1};
    for (int i = 0; i < 3; i++)
        if (eq[i][0]) {
            int lf = thor_item_max_life(eq[i]);
            if (lf > 0) eq_max[i] = lf * 100;
        }
    char place[160] = "", place_esc[256] = "";
    if (in_game && have_world) {
        place_label(map, place, sizeof place);
        json_escape(place, place_esc, sizeof place_esc);
    }
    char names_diag[200], src_diag[160], diag[600], diag_esc[720];
    thor_names_status(names_diag, sizeof names_diag);
    thor_rom_source(src_diag, sizeof src_diag);
    snprintf(diag, sizeof diag, "Towers: %s (map %d, flags %d) | Map art: %s | %s | Files: %s", tower_src, reveal, towers,
             thor_map_has_reveal_variants() ? "fog variants" : "plain + overlay", names_diag, src_diag);
    json_escape(diag, diag_esc, sizeof diag_esc);

    char out[10240];
    snprintf(out, sizeof out,
        "{\"inGame\":%s,\"gameVersion\":%d,\"fps\":%.1f,\"gpuMs\":%.2f,\"gpu\":\"%s\","
        "\"fpsMode\":%d,\"fpsNow\":%d,\"showFps\":%s,\"shadows\":%s,\"thermalCap\":%s,\"dualScreen\":%d,\"noDurability\":%s,"
        "\"camSens\":%.2f,\"camCurve\":%d,"
        "\"battTempC\":%.1f,\"battPct\":%.0f,\"watts\":%.2f,\"thermal\":%d,\"headroom\":%.2f,"
        "\"worldReady\":%s,\"map\":\"%s\",\"x\":%.1f,\"y\":%.1f,\"z\":%.1f,\"heading\":%s,\"towers\":%d,"
        "\"rune\":%d,\"sword\":\"%s\",\"bow\":\"%s\",\"shield\":\"%s\",\"arrows\":\"%s\","
        "\"swordA\":\"%s\",\"bowA\":\"%s\",\"shieldA\":\"%s\",\"arrowsA\":\"%s\","
        "\"swordV\":%d,\"bowV\":%d,\"shieldV\":%d,\"arrowsV\":%d,"
        "\"lit\":%d,\"towerSrc\":\"%s\",\"place\":\"%s\",\"diag\":\"%s\","
        "\"swordM\":%d,\"bowM\":%d,\"shieldM\":%d,\"life\":%d,\"lifeMax\":%d,\"lifeBase\":%d,\"marks\":%s,"
        "\"minutes\":%d,\"tempC\":%.1f,\"fc\":[%d,%d,%d,%d,%d],\"stam\":%.1f,\"stamMax\":%.1f,\"sensor\":%d,\"sensorMode\":%d,\"noise\":%.3f,\"gyroFine\":%d}",
        in_game ? "true" : "false", g_game_version, cached_fps, vk_frame_gpu_ms(), gpu_esc,
        g_settings.fps_mode, fps_mode_now(), g_settings.show_fps ? "true" : "false",
        g_settings.shadows ? "true" : "false", g_settings.thermal_cap ? "true" : "false", g_settings.dual_screen,
        g_settings.no_durability ? "true" : "false",
        g_settings.cam_stick_sens, g_settings.cam_stick_curve,
        ds.batt_temp_c, ds.batt_pct, ds.watts, ds.thermal, ds.headroom,
        have_world ? "true" : "false", map, pos[0], pos[1], pos[2], heading, towers,
        rune, eq_esc[0], eq_esc[1], eq_esc[2], eq_esc[3],
        eq[0], eq[1], eq[2], eq[3], eq_val[0], eq_val[1], eq_val[2], eq_val[3],
        lit, tower_src, place_esc, diag_esc,
        eq_max[0], eq_max[1], eq_max[2], life, life_max, life_base, marks,
        minutes, temp_c, forecast[0], forecast[1], forecast[2], forecast[3], forecast[4], stam, stam_max, sensor, sensor_mode, noise, g_settings.gyro_fine);
    return (*env)->NewStringUTF(env, out);
}

JNIEXPORT void JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeQuickAction(JNIEnv *env, jclass cls, jint action, jint value) {
    (void)env; (void)cls;
    switch (action) {
    case 1:
        if (value == 1 || value == 2 || value == 3 || value == 4 || value == 0) {
            g_settings.fps_mode = value;
            settings_save();
        }
        break;
    case 2:
        g_settings.show_fps = value != 0;
        settings_save();
        break;
    case 3:
        g_settings.shadows = value != 0;
        settings_save();
        break;
    case 4:
        g_settings.thermal_cap = value != 0;
        settings_save();
        break;
    case 5:
        menu_request_toggle();
        break;
    case 6:
        if (value >= 50 && value <= 400) {
            float s = (float)value / 100.0f;
            g_settings.cam_stick_sens = s;
            g_settings.cam_stick_sens_y = s;
            settings_save();
        }
        break;
    case 7:
        if (value >= 0 && value <= 2) {
            g_settings.cam_stick_curve = value;
            settings_save();
        }
        break;
    case 9:
        g_settings.no_durability = value != 0;
        settings_save();
        break;
    case 10:
        if (value >= 0 && value <= 2) {
            g_settings.gyro_fine = value;
            settings_save();
        }
        break;
    case 8: {
        extern volatile int g_inject_plus;
        g_inject_plus = 1;
        break;
    }
    default:
        break;
    }
}

static jintArray argb_to_jint_array(JNIEnv *env, int w, int h, uint32_t *argb) {
    if (!argb || w <= 0 || h <= 0) { free(argb); return NULL; }
    size_t npx = (size_t)w * (size_t)h;
    jintArray arr = (*env)->NewIntArray(env, (jsize)(npx + 2));
    if (!arr) { free(argb); return NULL; }
    jint hdr[2] = {(jint)w, (jint)h};
    (*env)->SetIntArrayRegion(env, arr, 0, 2, hdr);
    (*env)->SetIntArrayRegion(env, arr, 2, (jsize)npx, (const jint *)argb);
    free(argb);
    return arr;
}

JNIEXPORT jintArray JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeMapTile(
        JNIEnv *env, jclass cls, jint col, jint row, jint maxDim) {
    (void)cls;
    int w = 0, h = 0;
    uint32_t *argb = NULL;
    if (!thor_decode_map_tile((int)col, (int)row, (int)maxDim, &w, &h, &argb)) return NULL;
    return argb_to_jint_array(env, w, h, argb);
}

JNIEXPORT jintArray JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeMapTileReveal(
        JNIEnv *env, jclass cls, jint col, jint row, jint maxDim, jint reveal) {
    (void)cls;
    int w = 0, h = 0;
    uint32_t *argb = NULL;
    if (!thor_decode_map_tile_reveal((int)col, (int)row, (int)maxDim, (int)reveal, &w, &h, &argb)) return NULL;
    return argb_to_jint_array(env, w, h, argb);
}

JNIEXPORT jboolean JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeMapHasRevealArt(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return thor_map_has_reveal_variants() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jintArray JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeMapTowerRegions(
        JNIEnv *env, jclass cls, jint dim) {
    (void)cls;
    int d = (int)dim;
    if (d <= 0 || d > 512) return NULL;
    int *grid = NULL;
    if (!thor_decode_tower_regions(d, &grid) || !grid) return NULL;
    size_t n = (size_t)d * (size_t)d;
    jintArray arr = (*env)->NewIntArray(env, (jsize)n);
    if (arr) (*env)->SetIntArrayRegion(env, arr, 0, (jsize)n, (const jint *)grid);
    free(grid);
    return arr;
}

JNIEXPORT jintArray JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeItemIcon(
        JNIEnv *env, jclass cls, jstring actor_j) {
    (void)cls;
    if (!actor_j) return NULL;
    const char *actor = (*env)->GetStringUTFChars(env, actor_j, NULL);
    if (!actor) return NULL;
    int w = 0, h = 0;
    uint32_t *argb = NULL;
    bool ok = thor_decode_item_icon(actor, &w, &h, &argb);
    (*env)->ReleaseStringUTFChars(env, actor_j, actor);
    if (!ok) return NULL;
    return argb_to_jint_array(env, w, h, argb);
}

static bool pmdm_bounds(uint64_t *head_out, uint64_t *lo_out, uint64_t *hi_out, uint64_t *first_node_out) {
    uint64_t ref = g_game_version == 160 ? 0x2ca6d50ull : g_game_version == 182 ? 0x1cb6cf8ull : g_game_version == 190 ? 0x1e18570ull : 0;
    if (!ref) return false;
    uint64_t inst = 0;
    if (!read_ptr(MAIN_BASE + ref, &inst)) return false;
    uint64_t head = inst + 0x68, lo = inst + 0x98, hi = lo + 420ull * 0x298ull;
    int32_t node_off = 0;
    uint64_t node = 0;
    if (hi > GUEST_HI || !read_guest(head + 0x14, &node_off, 4) || node_off != 8 || !read_ptr(head + 8, &node))
        return false;
    *head_out = head;
    *lo_out = lo;
    *hi_out = hi;
    *first_node_out = node;
    return true;
}

typedef struct {
    int slot, type, use, value;
    bool equipped, valid;
    char actor[64];
} PouchEntry;

static bool step_pouch_node(uint64_t lo, uint64_t hi, uint64_t *node, PouchEntry *out) {
    uint64_t item = *node - 8;
    if (item < lo || item >= hi || (item - lo) % 0x298ull) return false;
    uint8_t raw[0x80];
    if (!read_guest(item, raw, sizeof raw)) return false;

    int32_t type = -1, item_use = -1, val = 0;
    memcpy(&type, raw + 0x18, 4);
    memcpy(&item_use, raw + 0x1c, 4);
    memcpy(&val, raw + 0x20, 4);
    uint8_t equipped = raw[0x24];
    uint8_t in_inv = raw[0x25];

    memset(out, 0, sizeof *out);
    out->slot = (int)((item - lo) / 0x298ull);
    out->type = type;
    out->use = item_use;
    out->value = val;
    out->equipped = equipped != 0;
    memcpy(out->actor, raw + 0x3c, 63);
    out->actor[63] = 0;
    out->valid = (in_inv != 0 && type >= 0 && type <= 9 && safe_ascii_id(out->actor, 63));
    return read_ptr(*node + 8, node);
}

JNIEXPORT jstring JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeInventoryState(JNIEnv *env, jclass cls) {
    (void)cls;
    bool in_game = !g_start_screen && !g_rt_unwind;
    uint32_t runes_owned = 0xFFu;
    int rune = !in_game ? -1 : (g_game_version == 190 ? read_selected_rune_safe(&runes_owned) : gdt_rune(&runes_owned));

    const char *empty_hdr = "{\"inGame\":%s,\"gameVersion\":%d,\"rune\":%d,\"runesOwned\":%u,\"ready\":false,\"items\":[]}";
    char empty[192];
    snprintf(empty, sizeof empty, empty_hdr, in_game ? "true" : "false", g_game_version, rune, (unsigned)runes_owned);
    if (!in_game) return (*env)->NewStringUTF(env, empty);

    uint64_t head = 0, lo = 0, hi = 0, node = 0;
    if (!pmdm_bounds(&head, &lo, &hi, &node))
        return (*env)->NewStringUTF(env, empty);

    char *items_buf = (char *)malloc(64000);
    char *out = (char *)malloc(65536);
    if (!items_buf || !out) {
        free(items_buf);
        free(out);
        return (*env)->NewStringUTF(env, empty);
    }
    int items_used = 0;
    items_buf[0] = 0;
    int count = 0;
    bool complete = true;
    for (int n = 0; node != head; n++) {
        if (n > 420) { complete = false; break; }
        PouchEntry e;
        if (!step_pouch_node(lo, hi, &node, &e)) { complete = false; break; }
        if (e.valid) {
            char disp[160], a_esc[128], n_esc[320];
            thor_lookup_item_name(e.actor, disp, sizeof disp);
            json_escape(e.actor, a_esc, sizeof a_esc);
            json_escape(disp, n_esc, sizeof n_esc);
            int max_v = -1;
            if (e.type == 0 || e.type == 1 || e.type == 3) {
                int life = thor_item_max_life(e.actor);
                if (life > 0) max_v = life * 100;
            }
            int w = snprintf(items_buf + items_used, 64000 - (size_t)items_used,
                             "%s{\"s\":%d,\"t\":%d,\"u\":%d,\"v\":%d,\"m\":%d,\"eq\":%s,\"a\":\"%s\",\"n\":\"%s\"}",
                             count ? "," : "", e.slot, e.type, e.use, e.value, max_v, e.equipped ? "true" : "false", a_esc, n_esc);
            if (w > 0 && (size_t)(items_used + w) < 64000) {
                items_used += w;
                count++;
            }
        }
    }

    snprintf(out, 65536,
             "{\"inGame\":true,\"gameVersion\":%d,\"rune\":%d,\"runesOwned\":%u,\"ready\":%s,\"items\":[%s]}",
             g_game_version, rune, (unsigned)runes_owned, complete ? "true" : "false", complete ? items_buf : "");
    jstring ret = (*env)->NewStringUTF(env, out);
    free(items_buf);
    free(out);
    return ret;
}

// Returns: 0 = already active/equipped, 1 = queued/triggered, 2 = paused/in menu, 3 = release ZR, 4 = unavailable, 5 = use Pause (+)
// ---- Direct equip (1.9.0, experimental): the game's own equip, no weapon wheel.
// uking::ui::PauseMenuDataMgr's equip of one item (0x7000d93168: this, the PouchItem, the item list at this+0x68)
// clears the equipped item of that type, marks this one and refreshes the equipment, as the game does when it equips
// a picked-up weapon (0x7000d930f8 calls it under the manager's lock: 0x7000eaff08 / 0x7000eaff18 on this+0x28).
// Guest functions must run on a guest thread, so the bottom screen only queues the item; thor_game_frame does it at
// the start of the next frame (runtime/coop.c rt_coop_frame calls it on the game's main thread).
#define EQ_FN 0x7000d93168ull
#define EQ_LOCK 0x7000eaff08ull
#define EQ_UNLOCK 0x7000eaff18ull
#define GA(a) ((uint64_t)(a) - 0x7000000000ull + MAIN_BASE)
static volatile int g_equip_req = -1;

void thor_game_frame(Cpu *c) {
    int slot = __atomic_exchange_n(&g_equip_req, -1, __ATOMIC_ACQ_REL);
    if (slot < 0 || !c || g_game_version != 190) return;
    uint32_t w = 0;
    if (!read_guest(GA(EQ_FN), &w, 4) || w != 0xb9401828u) {  // ldr w8, [x1, #0x18]: this build's code
        LOG("[thor] direct equip: the game code isn't 1.9.0's here\n");
        return;
    }
    uint64_t head = 0, lo = 0, hi = 0, node = 0;
    if (!pmdm_bounds(&head, &lo, &hi, &node) || slot >= 420) return;
    uint64_t item = lo + (uint64_t)slot * 0x298ull, inst = lo - 0x98;
    int32_t type = -1;
    if (!read_guest(item + 0x18, &type, 4) || type < 0 || type > 3) return;
    Cpu saved = *c;
    c->x[0] = inst + 0x28;
    guest_call(c, GA(EQ_LOCK));
    c->x[0] = inst, c->x[1] = item, c->x[2] = inst + 0x68;
    guest_call(c, GA(EQ_FN));
    c->x[0] = inst + 0x28;
    guest_call(c, GA(EQ_UNLOCK));
    // The pouch now marks it equipped; Link's hands follow only when the game creates the equipment actor from
    // the item, which is what the pause menu does when it closes: createEquipmentFromItem(item, caller) at
    // 0x7000e88fb0, with the menu's own caller name (a SafeString at 0x7001e2e7d8). Swords, bows and shields.
    uint32_t cw = 0;
    bool created = false;
    if (type != 2 && read_guest(GA(0x7000e88fb0ull), &cw, 4) && cw == 0xd10103ffu) {  // sub sp, sp, #0x40
        c->x[0] = item, c->x[1] = R190(0x1e2e7d8);
        guest_call(c, GA(0x7000e88fb0ull));
        created = true;
    }
    *c = saved;
    LOG("[thor] direct equip: slot %d (type %d)%s\n", slot, (int)type, created ? " + created on Link" : "");
}

JNIEXPORT jint JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeUseItem(
        JNIEnv *env, jclass cls, jint action, jint param) {
    (void)env; (void)cls;
    if (g_start_screen || g_rt_unwind || !g_guest_lo) return 4;
    if (menu_input_captured() || framepace_in_menu()) return 2;

    if (action == 1 || action == 2) {
        if (param < 0 || param >= 8) return 4;
        uint32_t owned = 0;
        int cur = (g_game_version == 190) ? read_selected_rune_safe(&owned) : gdt_rune(&owned);
        if (cur < 0 || !(owned >> (unsigned)param & 1u)) return 4;
        if (action == 1 && cur == param) return 0;
        return touch_companion_select_rune((int)param, action == 2) ? 1 : 4;
    }

    if (action == 3) {
        uint32_t owned = 0;
        int cur = (g_game_version == 190) ? read_selected_rune_safe(&owned) : gdt_rune(&owned);
        if (cur < 0 || owned == 0) return 4;
        touch_companion_activate_rune();
        return 1;
    }

    if (action == 5) {  // direct equip (experimental): queued for the game's next frame
        if (param < 0 || param >= 420 || g_game_version != 190) return 4;
        uint64_t head = 0, lo = 0, hi = 0, node = 0;
        int32_t type = -1;
        uint8_t eq = 0;
        if (!pmdm_bounds(&head, &lo, &hi, &node)) return 4;
        uint64_t item = lo + (uint64_t)param * 0x298ull;
        if (!read_guest(item + 0x18, &type, 4) || type < 0 || type > 3 || !read_guest(item + 0x24, &eq, 1)) return 4;
        if (eq) return 0;
        __atomic_store_n(&g_equip_req, (int)param, __ATOMIC_RELEASE);
        return 1;
    }

    if (action == 4) {
        if (param < 0 || param >= 420) return 4;
        bool aiming_zr = (input_buttons_now() & (1ull << 9)) != 0;  // BTN_ZR held (aiming bow)
        uint64_t head = 0, lo = 0, hi = 0, node = 0;
        if (!pmdm_bounds(&head, &lo, &hi, &node)) return 4;

        int cat_count[10] = {0};
        int eq_idx[10];
        for (int i = 0; i < 10; i++) eq_idx[i] = -1;
        int target_type = -1, target_cat_idx = -1;
        bool target_eq = false;
        bool complete = true;

        for (int n = 0; node != head; n++) {
            if (n > 420) { complete = false; break; }
            PouchEntry e;
            if (!step_pouch_node(lo, hi, &node, &e)) { complete = false; break; }
            if (e.valid) {
                int idx = cat_count[e.type]++;
                if (e.equipped && eq_idx[e.type] < 0) eq_idx[e.type] = idx;
                if (e.slot == (int)param) {
                    target_type = e.type;
                    target_cat_idx = idx;
                    target_eq = e.equipped;
                }
            }
        }

        if (!complete || target_type < 0) return 4;
        if ((target_type == 0 || target_type == 3) && aiming_zr) return 3;
        if (target_type == 1 || target_type == 2) {
            if (!aiming_zr) return 5;  // Bows/Arrows quick-bar only opens while aiming (ZR)
        } else if (target_type != 0 && target_type != 3) {
            return 5;
        }
        if (target_eq) return 0;
        int start_idx = eq_idx[target_type] >= 0 ? eq_idx[target_type] : 0;
        int steps = target_cat_idx - start_idx;
        int dir_kind = (target_type == 0 || target_type == 1) ? 0 : 1;  // 0=TB_RIGHT (sword/bow), 1=TB_LEFT (shield/arrow)
        LOG("[thor-equip] slot=%d type=%d start=%d target=%d steps=%d dir=%d zr=%d\n",
            (int)param, target_type, start_idx, target_cat_idx, steps, dir_kind, aiming_zr ? 1 : 0);
        return touch_companion_quick_wheel(dir_kind, steps) ? 1 : 4;
    }

    return 4;
}
#endif

// ---- amiibo on the bottom screen (services/nfp.c: the same virtual reader as the overlay menu's Controls > amiibo)
int nfp_amiibo_count(void);
const char *nfp_amiibo_name(int i);
int nfp_reader_state(void);
void nfp_touch(int i);
void nfp_lift(void);

JNIEXPORT jobjectArray JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeAmiiboNames(JNIEnv *env, jclass cls) {
    (void)cls;
    int n = nfp_amiibo_count();
    jclass str = (*env)->FindClass(env, "java/lang/String");
    if (!str || n <= 0) return NULL;
    jobjectArray arr = (*env)->NewObjectArray(env, n, str, NULL);
    for (int i = 0; arr && i < n; i++) {
        jstring s = (*env)->NewStringUTF(env, nfp_amiibo_name(i));
        (*env)->SetObjectArrayElement(env, arr, i, s);
        (*env)->DeleteLocalRef(env, s);
    }
    return arr;
}

// 0 the game isn't using amiibo, 1 looking for one (the rune is out and placed), 2 a figure is on the reader
JNIEXPORT jint JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeAmiiboState(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return nfp_reader_state();
}

JNIEXPORT void JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeAmiiboTouch(JNIEnv *env, jclass cls, jint i) {
    (void)env; (void)cls;
    if (i < 0) nfp_lift();
    else nfp_touch((int)i);
}

// ---- map markers (thor_assets.c: Static.smubin's LocationMarker) with their discovered / completed state
// Game-data bool flags: the same bank as the time flag (game data root *(0x1e3b188) +0xbe0 -> holder -> bank); the
// bank's flag arrays are sead::PtrArrays in the order bool, s32, f32... (the public decompilation's TriggerParam), so
// bools at +0x08 (count) / +0x10 (pointers), sorted by hash. A bool flag (Flag<bool>): type byte 0 at +8, the value
// byte at +0xB, the hash at +0xC. -1: unreadable.
static bool gdt_bank(uint64_t *bank_out) {
    uint64_t mgr = 0, vt = 0, holder = 0, bank = 0;
    if (g_game_version != 190 || !read_ptr(R190(0x1e3b188), &mgr) || (mgr & 7) || !read_guest(mgr, &vt, 8) ||
        vt != R190(0x1d210e0) || !read_ptr(mgr + 0xbe0, &holder) || (holder & 7) || !read_ptr(holder, &bank) || (bank & 7))
        return false;
    *bank_out = bank;
    return true;
}

static int gdt_bool_by_hash(uint64_t bank, uint32_t hash) {
    int32_t count = 0;
    uint64_t arr = 0;
    if (!hash || !read_guest(bank + 0x08, &count, 4) || count <= 0 || count > 400000 || !read_ptr(bank + 0x10, &arr) ||
        (arr & 7))
        return -1;
    struct { uint64_t vt; uint8_t type, props, initial, value; uint32_t hash; } f;
    int lo = 0, hi = count;
    for (int step = 0; lo < hi && step < 24; step++) {
        int mid = lo + (hi - lo) / 2;
        uint64_t p = 0;
        if (!read_ptr(arr + (uint64_t)mid * 8, &p) || (p & 7) || !read_guest(p, &f, sizeof f) || f.type != 0) return -1;
        if (f.hash < hash) lo = mid + 1;
        else hi = mid;
    }
    uint64_t p = 0;
    if (lo >= count || !read_ptr(arr + (uint64_t)lo * 8, &p) || (p & 7) || !read_guest(p, &f, sizeof f) || f.type != 0 ||
        f.hash != hash || f.value > 1)
        return -1;
    return f.value;
}

// [x, z, kind, state] per marker; state -1 unknown, 0 not discovered, 1 discovered, 2 completed shrine
JNIEXPORT jfloatArray JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeMapMarkers(JNIEnv *env, jclass cls) {
    (void)cls;
    const ThorMarker *mk = NULL;
    int n = thor_map_markers(&mk);
    if (n <= 0 || !mk) return NULL;
    float *out = (float *)malloc((size_t)n * 4 * sizeof(float));
    if (!out) return NULL;
    uint64_t bank = 0;
    bool have = !g_start_screen && g_guest_lo && gdt_bank(&bank);
    int known = 0;
    for (int i = 0; i < n; i++) {
        int st = -1;
        if (have) {
            int d = mk[i].flag_hash ? gdt_bool_by_hash(bank, mk[i].flag_hash) : -1;
            if (d >= 0) {
                st = d;
                known++;
                if (d == 1 && mk[i].clear_hash && gdt_bool_by_hash(bank, mk[i].clear_hash) == 1) st = 2;
            }
        }
        out[i * 4] = mk[i].x, out[i * 4 + 1] = mk[i].z, out[i * 4 + 2] = (float)mk[i].kind, out[i * 4 + 3] = (float)st;
    }
    static int logged;
    if (have && logged < 3) {
        logged++;
        LOG("[thor] map markers: %d of %d flags readable\n", known, n);
    }
    jfloatArray a = (*env)->NewFloatArray(env, n * 4);
    if (a) (*env)->SetFloatArrayRegion(env, a, 0, n * 4, out);
    free(out);
    return a;
}

JNIEXPORT jobjectArray JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeMapMarkerNames(JNIEnv *env, jclass cls) {
    (void)cls;
    const ThorMarker *mk = NULL;
    int n = thor_map_markers(&mk);
    jclass str = (*env)->FindClass(env, "java/lang/String");
    if (n <= 0 || !mk || !str) return NULL;
    jobjectArray arr = (*env)->NewObjectArray(env, n, str, NULL);
    for (int i = 0; arr && i < n; i++) {
        char name[160] = "";
        if (!mk[i].msg[0] || !thor_lookup_place_name(mk[i].msg, name, sizeof name)) name[0] = 0;
        jstring s = (*env)->NewStringUTF(env, name);
        (*env)->SetObjectArrayElement(env, arr, i, s);
        (*env)->DeleteLocalRef(env, s);
    }
    return arr;
}
