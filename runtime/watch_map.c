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
#include "hle.h"
#include "platform.h"
#include "settings.h"
#include "thor_assets.h"
#include "ui/menu.h"

extern int g_start_screen;
extern const char *vk_gpu_desc(void);
extern double vk_frame_gpu_ms(void);
extern uint64_t renderer_present_count(void);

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

static void read_equipped_safe(char out[4][64]) {
    for (int i = 0; i < 4; i++) out[i][0] = 0;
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
            if (read_guest(item + 0x3c, name, 63) && safe_ascii_id(name, 63))
                snprintf(out[slot], 64, "%s", name);
        }
        if (!read_ptr(node + 8, &node)) break;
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
    char eq[4][64] = {{0}};
    if (in_game) read_equipped_safe(eq);

    char out[2048];
    snprintf(out, sizeof out,
        "{\"inGame\":%s,\"gameVersion\":%d,\"fps\":%.1f,\"gpuMs\":%.2f,\"gpu\":\"%s\","
        "\"fpsMode\":%d,\"fpsNow\":%d,\"showFps\":%s,\"shadows\":%s,\"thermalCap\":%s,\"dualScreen\":%d,"
        "\"battTempC\":%.1f,\"battPct\":%.0f,\"watts\":%.2f,\"thermal\":%d,\"headroom\":%.2f,"
        "\"worldReady\":%s,\"map\":\"%s\",\"x\":%.1f,\"y\":%.1f,\"z\":%.1f,\"heading\":%s,"
        "\"rune\":%d,\"sword\":\"%s\",\"bow\":\"%s\",\"shield\":\"%s\",\"arrows\":\"%s\"}",
        in_game ? "true" : "false", g_game_version, cached_fps, vk_frame_gpu_ms(), gpu_esc,
        g_settings.fps_mode, fps_mode_now(), g_settings.show_fps ? "true" : "false",
        g_settings.shadows ? "true" : "false", g_settings.thermal_cap ? "true" : "false", g_settings.dual_screen,
        ds.batt_temp_c, ds.batt_pct, ds.watts, ds.thermal, ds.headroom,
        have_world ? "true" : "false", map, pos[0], pos[1], pos[2], heading,
        rune, eq[0], eq[1], eq[2], eq[3]);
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

JNIEXPORT jstring JNICALL Java_com_botwrecompandroid_ThorPresentation_nativeInventoryState(JNIEnv *env, jclass cls) {
    (void)cls;
    bool in_game = !g_start_screen && !g_rt_unwind;
    uint32_t runes_owned = 0xFFu;
    int rune = in_game ? read_selected_rune_safe(&runes_owned) : -1;
    uint64_t ref = g_game_version == 160 ? 0x2ca6d50ull : g_game_version == 182 ? 0x1cb6cf8ull : g_game_version == 190 ? 0x1e18570ull : 0;

    const char *empty_hdr = "{\"inGame\":%s,\"gameVersion\":%d,\"rune\":%d,\"runesOwned\":%u,\"ready\":false,\"items\":[]}";
    char empty[192];
    snprintf(empty, sizeof empty, empty_hdr, in_game ? "true" : "false", g_game_version, rune, (unsigned)runes_owned);
    if (!in_game || !ref) return (*env)->NewStringUTF(env, empty);

    uint64_t inst = 0;
    uint64_t head = 0, lo = 0, hi = 0, node = 0;
    int32_t node_off = 0;
    if (!read_ptr(MAIN_BASE + ref, &inst)) return (*env)->NewStringUTF(env, empty);
    head = inst + 0x68;
    lo = inst + 0x98;
    hi = lo + 420ull * 0x298ull;
    if (hi > GUEST_HI || !read_guest(head + 0x14, &node_off, 4) || node_off != 8 || !read_ptr(head + 8, &node))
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
        uint64_t item = node - 8;
        if (item < lo || item >= hi || (item - lo) % 0x298ull) { complete = false; break; }
        uint8_t raw[0x80];
        if (!read_guest(item, raw, sizeof raw)) { complete = false; break; }

        int32_t type = -1, item_use = -1, val = 0;
        memcpy(&type, raw + 0x18, 4);
        memcpy(&item_use, raw + 0x1c, 4);
        memcpy(&val, raw + 0x20, 4);
        uint8_t equipped = raw[0x24];
        uint8_t in_inv = raw[0x25];
        char actor[64] = {0};
        memcpy(actor, raw + 0x3c, 63);
        actor[63] = 0;

        if (in_inv && type >= 0 && type <= 9 && safe_ascii_id(actor, 63)) {
            char disp[160], a_esc[128], n_esc[320];
            thor_lookup_item_name(actor, disp, sizeof disp);
            json_escape(actor, a_esc, sizeof a_esc);
            json_escape(disp, n_esc, sizeof n_esc);
            int w = snprintf(items_buf + items_used, 64000 - (size_t)items_used,
                             "%s{\"t\":%d,\"u\":%d,\"v\":%d,\"eq\":%s,\"a\":\"%s\",\"n\":\"%s\"}",
                             count ? "," : "", type, item_use, val, equipped ? "true" : "false", a_esc, n_esc);
            if (w > 0 && (size_t)(items_used + w) < 64000) {
                items_used += w;
                count++;
            }
        }
        if (!read_ptr(node + 8, &node)) { complete = false; break; }
    }

    snprintf(out, 65536,
             "{\"inGame\":true,\"gameVersion\":%d,\"rune\":%d,\"runesOwned\":%u,\"ready\":%s,\"items\":[%s]}",
             g_game_version, rune, (unsigned)runes_owned, complete ? "true" : "false", complete ? items_buf : "");
    jstring ret = (*env)->NewStringUTF(env, out);
    free(items_buf);
    free(out);
    return ret;
}
#endif
