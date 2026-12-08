// Switch package (.nsp / .xci / .nca) and key (prod.keys / title.keys) extraction via libnstool.so.
#include "switch_pkg.h"

#include "paths.h"
#include "platform.h"
#include "romfs_build.h"
#include "rt.h"

#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/stat.h>
#include <unistd.h>

extern int game_version_of_build(const uint8_t id[8]);

#define BOTW_BASE_ID   "01007ef00011e000"
#define BOTW_DLC_PACK  "01007ef00011f001"
#define BOTW_DLC_UNLOCK "01007ef00011f002"

#define MAX_TICKETS 32
#define MAX_NCAS    128

enum { PKG_UNKNOWN = 0, PKG_NSP, PKG_XCI, PKG_NCA, PKG_TIK, PKG_COMPRESSED };

typedef struct {
    char path[1024];
    char prog_id[32];
    char rights_id[40];
    bool is_program;
    bool is_dlc;
    bool is_patch;
    uint64_t size;
} NcaEntry;

static bool ends_with_ci(const char *s, const char *suf) {
    if (!s || !suf) return false;
    size_t ls = strlen(s), lf = strlen(suf);
    if (ls < lf) return false;
    for (size_t i = 0; i < lf; i++) {
        if (tolower((unsigned char)s[ls - lf + i]) != tolower((unsigned char)suf[i])) return false;
    }
    return true;
}

static bool mkdir_p(const char *path) {
    char tmp[1024];
    snprintf(tmp, sizeof tmp, "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = 0;
            mkdir(tmp, 0755);
            *p = '/';
        }
    }
    return mkdir(tmp, 0755) == 0 || errno == EEXIST;
}

static bool copy_file_path(const char *src, const char *dst, char *why, size_t why_size) {
    FILE *in = fopen(src, "rb");
    if (!in) {
        snprintf(why, why_size, "Cannot read %s: %s", src, strerror(errno));
        return false;
    }
    FILE *out = fopen(dst, "wb");
    if (!out) {
        fclose(in);
        snprintf(why, why_size, "Cannot write %s: %s", dst, strerror(errno));
        return false;
    }
    char buf[1 << 16];
    size_t n;
    bool ok = true;
    while ((n = fread(buf, 1, sizeof buf, in)) > 0) {
        if (fwrite(buf, 1, n, out) != n) {
            snprintf(why, why_size, "Write error on %s (check free storage)", dst);
            ok = false;
            break;
        }
    }
    if (ferror(in)) {
        snprintf(why, why_size, "Read error on %s", src);
        ok = false;
    }
    fclose(in);
    if (fclose(out) != 0 && ok) {
        snprintf(why, why_size, "Flush error on %s (check free storage)", dst);
        ok = false;
    }
    return ok;
}

static bool copy_dir_tree(const char *src, const char *dst, char *why, size_t why_size) {
    if (!mkdir_p(dst)) {
        snprintf(why, why_size, "Cannot create directory %s", dst);
        return false;
    }
    DIR *d = opendir(src);
    if (!d) {
        snprintf(why, why_size, "Cannot open directory %s", src);
        return false;
    }
    struct dirent *e;
    bool ok = true;
    while (ok && (e = readdir(d))) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        char sp[1024], dp[1024];
        snprintf(sp, sizeof sp, "%s/%s", src, e->d_name);
        snprintf(dp, sizeof dp, "%s/%s", dst, e->d_name);
        struct stat st;
        if (stat(sp, &st) != 0) continue;
        if (S_ISDIR(st.st_mode)) ok = copy_dir_tree(sp, dp, why, why_size);
        else if (S_ISREG(st.st_mode)) ok = copy_file_path(sp, dp, why, why_size);
    }
    closedir(d);
    return ok;
}

static bool move_or_copy_tree(const char *src, const char *dst, char *why, size_t why_size) {
    if (rename(src, dst) == 0) return true;
    return copy_dir_tree(src, dst, why, why_size);
}

bool switch_keys_dir(char *out, size_t n) {
    char root[1024];
    if (!rt_version_root(100, root, sizeof root)) return false;
    snprintf(out, n, "%s/.switch", root);
    return true;
}

static bool key_file_present(const char *name) {
    char dir[1024], p[1024];
    if (!switch_keys_dir(dir, sizeof dir)) return false;
    snprintf(p, sizeof p, "%s/%s", dir, name);
    struct stat st;
    return stat(p, &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 16;
}

bool switch_have_prod_keys(void) { return key_file_present("prod.keys"); }
bool switch_have_title_keys(void) { return key_file_present("title.keys"); }

static bool is_hex_32(const char *s) {
    if (strlen(s) != 32) return false;
    for (int i = 0; i < 32; i++) {
        if (!isxdigit((unsigned char)s[i])) return false;
    }
    return true;
}

bool switch_install_keys_fd(int fd, const char *filename, bool *out_is_title, char *why, size_t why_size) {
    if (out_is_title) *out_is_title = false;
    if (fd < 0) {
        snprintf(why, why_size, "Could not open key file");
        return false;
    }
    size_t cap = 512 * 1024;
    char *buf = malloc(cap + 1);
    if (!buf) {
        close(fd);
        snprintf(why, why_size, "Out of memory");
        return false;
    }
    size_t len = 0;
    while (len < cap) {
        ssize_t r = read(fd, buf + len, cap - len);
        if (r < 0) {
            if (errno == EINTR) continue;
            free(buf);
            close(fd);
            snprintf(why, why_size, "Failed reading key file: %s", strerror(errno));
            return false;
        }
        if (r == 0) break;
        len += (size_t)r;
    }
    close(fd);
    buf[len] = 0;
    if (len == 0) {
        free(buf);
        snprintf(why, why_size, "Key file is empty");
        return false;
    }

    int kv_lines = 0, hex_keys = 0;
    bool has_header_or_master = false;
    char *copy = strdup(buf);
    char *save = NULL;
    for (char *ln = strtok_r(copy, "\r\n", &save); ln; ln = strtok_r(NULL, "\r\n", &save)) {
        char *p = ln;
        while (*p == ' ' || *p == '\t') p++;
        if (!*p || *p == ';' || *p == '#') continue;
        char *eq = strchr(p, '=');
        if (!eq) continue;
        *eq = 0;
        char *k = p, *v = eq + 1;
        char *kend = k + strlen(k);
        while (kend > k && (kend[-1] == ' ' || kend[-1] == '\t')) *--kend = 0;
        while (*v == ' ' || *v == '\t') v++;
        char *vend = v + strlen(v);
        while (vend > v && (vend[-1] == ' ' || vend[-1] == '\t')) *--vend = 0;
        if (!*k || !*v) continue;
        kv_lines++;
        if (is_hex_32(k)) hex_keys++;
        if (!strcasecmp(k, "header_key") || !strcasecmp(k, "nca_header_key") ||
            !strcasecmp(k, "nca_header_key_source") || !strncasecmp(k, "master_key_", 11))
            has_header_or_master = true;
    }
    free(copy);

    if (kv_lines == 0) {
        free(buf);
        snprintf(why, why_size, "Not a valid Switch key file (no key = value entries)");
        return false;
    }

    bool is_title = (filename && ends_with_ci(filename, "title.keys")) || (!has_header_or_master && hex_keys == kv_lines);
    if (!is_title && !has_header_or_master) {
        free(buf);
        snprintf(why, why_size, "prod.keys is missing header_key / master_key entries");
        return false;
    }

    char dir[1024], tmp[1024], dst[1024];
    if (!switch_keys_dir(dir, sizeof dir) || !mkdir_p(dir)) {
        free(buf);
        snprintf(why, why_size, "Cannot create .switch folder");
        return false;
    }
    const char *target_name = is_title ? "title.keys" : "prod.keys";
    snprintf(tmp, sizeof tmp, "%s/%s.tmp", dir, target_name);
    snprintf(dst, sizeof dst, "%s/%s", dir, target_name);
    FILE *out = fopen(tmp, "wb");
    if (!out || fwrite(buf, 1, len, out) != len) {
        if (out) fclose(out);
        remove(tmp);
        free(buf);
        snprintf(why, why_size, "Could not write %s", target_name);
        return false;
    }
    fclose(out);
    free(buf);
    if (rename(tmp, dst) != 0) {
        remove(tmp);
        snprintf(why, why_size, "Could not save %s", target_name);
        return false;
    }
    if (out_is_title) *out_is_title = is_title;
    return true;
}

static bool lookup_title_key(const char *rights_id, char *out_hex, size_t cap) {
    if (!rights_id || !*rights_id || cap < 33) return false;
    char dir[1024], p[1024];
    if (!switch_keys_dir(dir, sizeof dir)) return false;
    snprintf(p, sizeof p, "%s/title.keys", dir);
    FILE *f = fopen(p, "r");
    if (!f) return false;
    char line[256];
    bool found = false;
    while (fgets(line, sizeof line, f)) {
        char *eq = strchr(line, '=');
        if (!eq) continue;
        *eq = 0;
        char *k = line, *v = eq + 1;
        while (*k == ' ' || *k == '\t') k++;
        char *ke = k + strlen(k);
        while (ke > k && (ke[-1] == ' ' || ke[-1] == '\t')) *--ke = 0;
        while (*v == ' ' || *v == '\t') v++;
        char *ve = v + strlen(v);
        while (ve > v && (ve[-1] == ' ' || ve[-1] == '\t' || ve[-1] == '\r' || ve[-1] == '\n')) *--ve = 0;
        if (!strcasecmp(k, rights_id) && strlen(v) >= 32) {
            snprintf(out_hex, cap, "%.32s", v);
            found = true;
            break;
        }
    }
    fclose(f);
    return found;
}

static bool nstool_exe_path(char *out, size_t cap) {
    const char *lib = getenv("LARECOMP_NATIVE_LIB_DIR");
    if (!lib || !*lib) return false;
    snprintf(out, cap, "%s/libnstool.so", lib);
    return access(out, X_OK) == 0;
}

static int detect_pkg_type(int fd, const char *name) {
    if (ends_with_ci(name, ".nsz") || ends_with_ci(name, ".xcz")) return PKG_COMPRESSED;
    uint8_t hdr[0x108] = {0};
    ssize_t r = pread(fd, hdr, sizeof hdr, 0);
    if (r >= 4 && !memcmp(hdr, "PFS0", 4)) return PKG_NSP;
    if (r >= 0x104 && !memcmp(hdr + 0x100, "HEAD", 4)) return PKG_XCI;
    if (ends_with_ci(name, ".nsp")) return PKG_NSP;
    if (ends_with_ci(name, ".xci")) return PKG_XCI;
    if (ends_with_ci(name, ".nca")) return PKG_NCA;
    if (ends_with_ci(name, ".tik")) return PKG_TIK;
    return PKG_UNKNOWN;
}

static bool read_log_text(const char *log_path, char *out, size_t cap) {
    out[0] = 0;
    FILE *f = fopen(log_path, "rb");
    if (!f) return false;
    size_t n = fread(out, 1, cap - 1, f);
    out[n] = 0;
    fclose(f);
    return true;
}

static void extract_log_error(const char *log_text, char *why, size_t why_size) {
    static const char *const needles[] = {
        "Exception", "[ERROR]", "not readable", "was not determined", "could not be loaded", "FAIL", "error"
    };
    char *copy = strdup(log_text ? log_text : "");
    char *save = NULL;
    for (char *ln = strtok_r(copy, "\r\n", &save); ln; ln = strtok_r(NULL, "\r\n", &save)) {
        for (size_t i = 0; i < sizeof needles / sizeof *needles; i++) {
            if (strstr(ln, needles[i])) {
                snprintf(why, why_size, "%s", ln);
                free(copy);
                return;
            }
        }
    }
    free(copy);
}

static bool run_nstool(const char *const argv[], const char *log_path, bool fail_on_warning_unread,
                       char *log_out, size_t log_cap, char *why, size_t why_size) {
    PlatProc p = plat_spawn(argv, log_path, false);
    if (!p) {
        snprintf(why, why_size, "Failed to launch Switch extractor (libnstool.so)");
        return false;
    }
    int rc = -1;
    while ((rc = plat_proc_wait(p, false)) < 0) plat_sleep_until_ns(plat_now_ns() + 150000000ull);
    if (log_out && log_cap > 0) read_log_text(log_path, log_out, log_cap);
    char small_log[4096];
    const char *txt = (log_out && log_cap > 0) ? log_out : (read_log_text(log_path, small_log, sizeof small_log) ? small_log : "");
    if (rc != 0) {
        extract_log_error(txt, why, why_size);
        if (!why[0]) snprintf(why, why_size, "Switch extractor exited with code %d", rc);
        return false;
    }
    if (fail_on_warning_unread && (strstr(txt, "not readable") || strstr(txt, "was not determined") || strstr(txt, "could not be loaded"))) {
        extract_log_error(txt, why, why_size);
        if (!why[0]) snprintf(why, why_size, "Could not decrypt NCA — verify your prod.keys or ticket");
        return false;
    }
    return true;
}

typedef struct {
    NcaEntry ncas[MAX_NCAS];
    int n_ncas;
    char tickets[MAX_TICKETS][1024];
    int n_tickets;
} ScanList;

static bool parse_nca_header(const char *nstool, const char *prod_keys, const char *nca_path,
                             const char *tmp_log, NcaEntry *out, char *why, size_t why_size) {
    memset(out, 0, sizeof *out);
    snprintf(out->path, sizeof out->path, "%s", nca_path);
    struct stat st;
    if (stat(nca_path, &st) == 0) out->size = (uint64_t)st.st_size;

    const char *argv[] = {nstool, "-t", "nca", "-k", prod_keys, "--showlayout", nca_path, NULL};
    char log[8192];
    if (!run_nstool(argv, tmp_log, false, log, sizeof log, why, why_size)) return false;

    if (strstr(log, "nca_header_key could not be loaded") || strstr(log, "Failed to decrypt NCA header")) {
        snprintf(why, why_size, "prod.keys cannot decrypt NCA headers — re-import a valid prod.keys");
        return false;
    }
    if (strstr(log, "AesCtrEx") || strstr(log, "Base NCA not supplied")) out->is_patch = true;

    char *save = NULL;
    for (char *ln = strtok_r(log, "\r\n", &save); ln; ln = strtok_r(NULL, "\r\n", &save)) {
        char *val = strchr(ln, ':');
        if (!val) continue;
        *val++ = 0;
        while (*val == ' ' || *val == '\t') val++;
        if (strstr(ln, "Content Type")) {
            out->is_program = strstr(val, "Program") != NULL;
            out->is_dlc = strstr(val, "PublicData") != NULL;
        } else if (strstr(ln, "ProgID")) {
            if (!strncasecmp(val, "0x", 2)) val += 2;
            size_t j = 0;
            while (val[j] && isxdigit((unsigned char)val[j]) && j + 1 < sizeof out->prog_id) {
                out->prog_id[j] = (char)tolower((unsigned char)val[j]);
                j++;
            }
            out->prog_id[j] = 0;
        } else if (strstr(ln, "RightsId")) {
            size_t j = 0;
            while (val[j] && isxdigit((unsigned char)val[j]) && j + 1 < sizeof out->rights_id) {
                out->rights_id[j] = (char)tolower((unsigned char)val[j]);
                j++;
            }
            out->rights_id[j] = 0;
        }
    }
    return true;
}

static bool scan_unpacked_dir(const char *dir, const char *nstool, const char *prod_keys,
                              const char *tmp_log, ScanList *list, char *why, size_t why_size) {
    DIR *d = opendir(dir);
    if (!d) return true;
    struct dirent *e;
    while ((e = readdir(d))) {
        if (e->d_name[0] == '.') continue;
        char p[1024];
        snprintf(p, sizeof p, "%s/%s", dir, e->d_name);
        struct stat st;
        if (stat(p, &st) != 0) continue;
        if (S_ISDIR(st.st_mode)) {
            if (!scan_unpacked_dir(p, nstool, prod_keys, tmp_log, list, why, why_size)) {
                closedir(d);
                return false;
            }
            continue;
        }
        if (!S_ISREG(st.st_mode)) continue;
        if (ends_with_ci(e->d_name, ".tik") && list->n_tickets < MAX_TICKETS) {
            snprintf(list->tickets[list->n_tickets++], sizeof list->tickets[0], "%s", p);
        } else if (ends_with_ci(e->d_name, ".nca") && !ends_with_ci(e->d_name, ".cnmt.nca") && list->n_ncas < MAX_NCAS) {
            NcaEntry ent;
            if (!parse_nca_header(nstool, prod_keys, p, tmp_log, &ent, why, why_size)) {
                closedir(d);
                return false;
            }
            if (ent.is_program || ent.is_dlc) list->ncas[list->n_ncas++] = ent;
        }
    }
    closedir(d);
    return true;
}

static bool unpack_all_containers(const int *fds, const char *const *names, int nfiles, const char *work_dir,
                                  const char *nstool, const char *prod_keys, void (*on_status)(const char *),
                                  ScanList *out_scan, char *why, size_t why_size) {
    memset(out_scan, 0, sizeof *out_scan);
    char log_path[1024];
    snprintf(log_path, sizeof log_path, "%s/nstool.log", work_dir);

    for (int i = 0; i < nfiles; i++) {
        int fd = fds[i];
        const char *name = names && names[i] ? names[i] : "package";
        int kind = detect_pkg_type(fd, name);
        if (kind == PKG_COMPRESSED) {
            snprintf(why, why_size, "Compressed .nsz / .xcz files aren't supported yet — convert to .nsp or .xci first.");
            return false;
        }
        if (kind == PKG_UNKNOWN) {
            snprintf(why, why_size, "Unrecognized Switch file: %s (expected .nsp, .xci, or .nca)", name);
            return false;
        }
        int flags = fcntl(fd, F_GETFD);
        if (flags >= 0) fcntl(fd, F_SETFD, flags & ~FD_CLOEXEC);

        char fd_path[64], pkg_dir[1024];
        snprintf(fd_path, sizeof fd_path, "/proc/self/fd/%d", fd);
        snprintf(pkg_dir, sizeof pkg_dir, "%s/pkg_%d", work_dir, i);
        mkdir_p(pkg_dir);

        if (on_status) on_status("Unpacking Switch package...");
        if (kind == PKG_NCA || kind == PKG_TIK) {
            char dst[1024];
            if (kind == PKG_TIK) {
                const char *base = strrchr(name, '/');
                snprintf(dst, sizeof dst, "%s/%s", pkg_dir, base ? base + 1 : name);
            } else {
                snprintf(dst, sizeof dst, "%s/%d.nca", pkg_dir, i);
            }
            int out_fd = open(dst, O_WRONLY | O_CREAT | O_TRUNC, 0644);
            if (out_fd < 0) {
                snprintf(why, why_size, "Cannot create temp file %s", dst);
                return false;
            }
            lseek(fd, 0, SEEK_SET);
            char buf[1 << 16];
            ssize_t r;
            bool ok = true;
            while ((r = read(fd, buf, sizeof buf)) > 0) {
                if (write(out_fd, buf, (size_t)r) != r) { ok = false; break; }
            }
            close(out_fd);
            if (!ok) {
                snprintf(why, why_size, "Failed copying %s (check free storage)", name);
                return false;
            }
        } else {
            const char *argv_nsp[] = {nstool, "-t", "nsp", "-x", pkg_dir, fd_path, NULL};
            const char *argv_xci[] = {nstool, "-t", "xci", "--secure", pkg_dir, fd_path, NULL};
            const char *const *argv = (kind == PKG_NSP) ? argv_nsp : argv_xci;
            if (!run_nstool(argv, log_path, false, NULL, 0, why, why_size)) return false;
        }
        if (!scan_unpacked_dir(pkg_dir, nstool, prod_keys, log_path, out_scan, why, why_size)) return false;
    }
    return true;
}

static void close_fds(const int *fds, int n) {
    for (int i = 0; i < n; i++) {
        if (fds[i] >= 0) close(fds[i]);
    }
}

static int append_ticket_args(const char **argv, int argc, int max_argc, const ScanList *scan, const NcaEntry *target,
                              const NcaEntry *base, char *tkey_buf1, char *tkey_buf2) {
    for (int i = 0; i < scan->n_tickets && argc + 2 < max_argc; i++) {
        argv[argc++] = "--tik";
        argv[argc++] = scan->tickets[i];
    }
    if (target && target->rights_id[0] && lookup_title_key(target->rights_id, tkey_buf1, 40) && argc + 2 < max_argc) {
        argv[argc++] = "--titlekey";
        argv[argc++] = tkey_buf1;
    } else if (base && base->rights_id[0] && lookup_title_key(base->rights_id, tkey_buf2, 40) && argc + 2 < max_argc) {
        argv[argc++] = "--titlekey";
        argv[argc++] = tkey_buf2;
    }
    return argc;
}

bool switch_extract_game_fds(const int *fds, const char *const *names, int nfiles, const char *work_dir,
                             bool (*keep_loose)(const char *rel), SwitchPrepareDestFn prepare_dest, void *prepare_ctx,
                             void (*on_status)(const char *msg), void (*on_progress)(uint64_t done, uint64_t total),
                             int *out_version, char *out_dest, size_t out_dest_cap, char *why, size_t why_size) {
    why[0] = 0;
    if (out_version) *out_version = 0;
    if (out_dest && out_dest_cap) out_dest[0] = 0;

    char nstool[1024], keys_dir[1024], prod_keys[1024];
    if (!nstool_exe_path(nstool, sizeof nstool)) {
        close_fds(fds, nfiles);
        snprintf(why, why_size, "Switch package extractor (libnstool.so) is missing from this build.");
        return false;
    }
    if (!switch_have_prod_keys() || !switch_keys_dir(keys_dir, sizeof keys_dir)) {
        close_fds(fds, nfiles);
        snprintf(why, why_size, "Import your prod.keys first.");
        return false;
    }
    snprintf(prod_keys, sizeof prod_keys, "%s/prod.keys", keys_dir);

    plat_remove_tree(work_dir);
    if (!mkdir_p(work_dir)) {
        close_fds(fds, nfiles);
        snprintf(why, why_size, "Cannot create temp folder %s", work_dir);
        return false;
    }

    bool ok = false;
    ScanList scan;
    if (!unpack_all_containers(fds, names, nfiles, work_dir, nstool, prod_keys, on_status, &scan, why, why_size)) {
        close_fds(fds, nfiles);
        plat_remove_tree(work_dir);
        return false;
    }
    close_fds(fds, nfiles);

    const NcaEntry *base_prog = NULL, *upd_prog = NULL;
    for (int i = 0; i < scan.n_ncas; i++) {
        const NcaEntry *e = &scan.ncas[i];
        if (!e->is_program || strcmp(e->prog_id, BOTW_BASE_ID) != 0) continue;
        if (e->is_patch) upd_prog = e;
        else if (!base_prog || e->size > base_prog->size) base_prog = e;
    }
    if (!base_prog) {
        snprintf(why, why_size, upd_prog
                ? "That package is only a BOTW update — also select your Base BOTW (.nsp or .xci)."
                : "No Breath of the Wild base game (01007EF00011E000) found in the selected package(s).");
        plat_remove_tree(work_dir);
        return false;
    }

    if (on_status) on_status(upd_prog ? "Decrypting game + update files..." : "Decrypting game files...");
    char exefs_dir[1024], romfs_dir[1024], log_path[1024];
    snprintf(exefs_dir, sizeof exefs_dir, "%s/exefs", work_dir);
    snprintf(romfs_dir, sizeof romfs_dir, "%s/romfs", work_dir);
    snprintf(log_path, sizeof log_path, "%s/nstool.log", work_dir);
    mkdir_p(exefs_dir);
    mkdir_p(romfs_dir);

    const char *argv[96];
    int ac = 0;
    argv[ac++] = nstool;
    argv[ac++] = "-t";
    argv[ac++] = "nca";
    argv[ac++] = "-k";
    argv[ac++] = prod_keys;
    char tkey1[40] = "", tkey2[40] = "";
    ac = append_ticket_args(argv, ac, 84, &scan, upd_prog ? upd_prog : base_prog, base_prog, tkey1, tkey2);
    if (upd_prog) {
        argv[ac++] = "--basenca";
        argv[ac++] = base_prog->path;
    }
    argv[ac++] = "--part0";
    argv[ac++] = exefs_dir;
    argv[ac++] = "--part1";
    argv[ac++] = romfs_dir;
    argv[ac++] = upd_prog ? upd_prog->path : base_prog->path;
    argv[ac] = NULL;

    if (!run_nstool(argv, log_path, true, NULL, 0, why, why_size)) {
        plat_remove_tree(work_dir);
        return false;
    }

    // Remove raw NCA/container extracts right away so romfs.bin build has maximum free storage.
    for (int i = 0; i < nfiles; i++) {
        char pkg_dir[1024];
        snprintf(pkg_dir, sizeof pkg_dir, "%s/pkg_%d", work_dir, i);
        plat_remove_tree(pkg_dir);
    }

    char main_path[1024];
    snprintf(main_path, sizeof main_path, "%s/main", exefs_dir);
    FILE *mf = fopen(main_path, "rb");
    uint8_t head[0x48] = {0};
    if (!mf || fread(head, 1, sizeof head, mf) < sizeof head) {
        if (mf) fclose(mf);
        snprintf(why, why_size, "Extracted exefs/main is missing — check prod.keys for this game version.");
        plat_remove_tree(work_dir);
        return false;
    }
    fclose(mf);
    int version = game_version_of_build(head + 0x40);
    if (version == 0) {
        snprintf(why, why_size, "Unsupported Breath of the Wild version (only 1.0.0, 1.6.0, 1.8.2, and 1.9.0 are supported).");
        plat_remove_tree(work_dir);
        return false;
    }
    if (romfs_check_dir(version, romfs_dir, why, why_size) != ROMFS_SET_OK) {
        plat_remove_tree(work_dir);
        return false;
    }

    char dest[1024] = "";
    if (!prepare_dest || !prepare_dest(prepare_ctx, version, dest, sizeof dest, why, why_size)) {
        plat_remove_tree(work_dir);
        return false;
    }

    char dst_exefs[1024], dst_romfs_img[1024], dst_romfs_loose[1024];
    snprintf(dst_exefs, sizeof dst_exefs, "%s/exefs", dest);
    snprintf(dst_romfs_img, sizeof dst_romfs_img, "%s/romfs.bin", dest);
    snprintf(dst_romfs_loose, sizeof dst_romfs_loose, "%s/romfs", dest);

    if (!move_or_copy_tree(exefs_dir, dst_exefs, why, why_size)) {
        plat_remove_tree(work_dir);
        return false;
    }
    if (on_status) on_status("Building romfs.bin image...");
    if (!romfs_build(romfs_dir, dst_romfs_img, on_progress, why, why_size)) {
        plat_remove_tree(work_dir);
        return false;
    }
    mkdir_p(dst_romfs_loose);
    if (keep_loose) {
        int img_fd = open(dst_romfs_img, O_RDONLY);
        if (img_fd >= 0) {
            ok = romfs_image_extract(img_fd, dst_romfs_loose, keep_loose, why, why_size);
            close(img_fd);
        } else {
            snprintf(why, why_size, "Cannot reopen built romfs.bin");
        }
    } else {
        ok = true;
    }

    plat_remove_tree(work_dir);
    if (ok) {
        if (out_version) *out_version = version;
        if (out_dest && out_dest_cap) snprintf(out_dest, out_dest_cap, "%s", dest);
    }
    return ok;
}

int switch_extract_dlc_fds(const int *fds, const char *const *names, int nfiles, const char *work_dir,
                           bool (*keep_loose)(const char *rel), void (*on_status)(const char *msg),
                           void (*on_progress)(uint64_t done, uint64_t total), char *why, size_t why_size) {
    why[0] = 0;
    char nstool[1024], keys_dir[1024], prod_keys[1024], v100[1024];
    if (!nstool_exe_path(nstool, sizeof nstool)) {
        close_fds(fds, nfiles);
        snprintf(why, why_size, "Switch package extractor (libnstool.so) is missing from this build.");
        return SWITCH_DLC_FAILED;
    }
    if (!switch_have_prod_keys() || !switch_keys_dir(keys_dir, sizeof keys_dir)) {
        close_fds(fds, nfiles);
        snprintf(why, why_size, "Import your prod.keys first.");
        return SWITCH_DLC_FAILED;
    }
    if (!rt_version_root(100, v100, sizeof v100)) {
        close_fds(fds, nfiles);
        snprintf(why, why_size, "No app data folder");
        return SWITCH_DLC_FAILED;
    }
    snprintf(prod_keys, sizeof prod_keys, "%s/prod.keys", keys_dir);

    plat_remove_tree(work_dir);
    if (!mkdir_p(work_dir)) {
        close_fds(fds, nfiles);
        snprintf(why, why_size, "Cannot create temp folder %s", work_dir);
        return SWITCH_DLC_FAILED;
    }

    ScanList scan;
    if (!unpack_all_containers(fds, names, nfiles, work_dir, nstool, prod_keys, on_status, &scan, why, why_size)) {
        close_fds(fds, nfiles);
        plat_remove_tree(work_dir);
        return SWITCH_DLC_FAILED;
    }
    close_fds(fds, nfiles);

    const NcaEntry *dlc_main = NULL;
    bool has_unlock_only = false;
    for (int i = 0; i < scan.n_ncas; i++) {
        const NcaEntry *e = &scan.ncas[i];
        if (!e->is_dlc) continue;
        if (!strcmp(e->prog_id, BOTW_DLC_PACK)) {
            if (!dlc_main || e->size > dlc_main->size) dlc_main = e;
        } else if (!strcmp(e->prog_id, BOTW_DLC_UNLOCK)) {
            has_unlock_only = true;
        }
    }
    if (!dlc_main) {
        plat_remove_tree(work_dir);
        return has_unlock_only ? SWITCH_DLC_BALLAD_ONLY : SWITCH_DLC_NONE;
    }

    if (on_status) on_status("Decrypting DLC...");
    char romfs_dir[1024], log_path[1024];
    snprintf(romfs_dir, sizeof romfs_dir, "%s/dlc_romfs", work_dir);
    snprintf(log_path, sizeof log_path, "%s/nstool.log", work_dir);
    mkdir_p(romfs_dir);

    const char *argv[96];
    int ac = 0;
    argv[ac++] = nstool;
    argv[ac++] = "-t";
    argv[ac++] = "nca";
    argv[ac++] = "-k";
    argv[ac++] = prod_keys;
    char tkey1[40] = "", tkey2[40] = "";
    ac = append_ticket_args(argv, ac, 86, &scan, dlc_main, NULL, tkey1, tkey2);
    argv[ac++] = "--part0";
    argv[ac++] = romfs_dir;
    argv[ac++] = dlc_main->path;
    argv[ac] = NULL;

    if (!run_nstool(argv, log_path, true, NULL, 0, why, why_size)) {
        plat_remove_tree(work_dir);
        return SWITCH_DLC_FAILED;
    }

    for (int i = 0; i < nfiles; i++) {
        char pkg_dir[1024];
        snprintf(pkg_dir, sizeof pkg_dir, "%s/pkg_%d", work_dir, i);
        plat_remove_tree(pkg_dir);
    }

    char aoc_ver[1024], pack_dir[1024];
    snprintf(aoc_ver, sizeof aoc_ver, "%s/System/AocVersion.txt", romfs_dir);
    snprintf(pack_dir, sizeof pack_dir, "%s/Pack", romfs_dir);
    if (access(aoc_ver, R_OK) != 0 || access(pack_dir, F_OK) != 0) {
        snprintf(why, why_size, "Extracted DLC is incomplete (missing System/AocVersion.txt or Pack)");
        plat_remove_tree(work_dir);
        return SWITCH_DLC_FAILED;
    }

    char dst_dlc[1024], dst_img[1024], dst_loose[1024];
    snprintf(dst_dlc, sizeof dst_dlc, "%s/dlc", v100);
    snprintf(dst_img, sizeof dst_img, "%s/aoc.bin", dst_dlc);
    snprintf(dst_loose, sizeof dst_loose, "%s/romfs", dst_dlc);
    plat_remove_tree(dst_dlc);
    mkdir_p(dst_dlc);
    mkdir_p(dst_loose);

    if (!romfs_build(romfs_dir, dst_img, on_progress, why, why_size)) {
        plat_remove_tree(work_dir);
        return SWITCH_DLC_FAILED;
    }
    bool ok = true;
    if (keep_loose) {
        int img_fd = open(dst_img, O_RDONLY);
        if (img_fd >= 0) {
            ok = romfs_image_extract(img_fd, dst_loose, keep_loose, why, why_size);
            close(img_fd);
        } else {
            ok = false;
            snprintf(why, why_size, "Cannot reopen built aoc.bin");
        }
    }
    plat_remove_tree(work_dir);
    return ok ? SWITCH_DLC_OK : SWITCH_DLC_FAILED;
}
