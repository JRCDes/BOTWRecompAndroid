// Nintendo Switch package (.nsp / .xci / .nca) and key (prod.keys / title.keys) extraction helpers (runtime/switch_pkg.c).
// Uses user-supplied keys and Switch game packages only; delegates decryption/unpacking to bundled libnstool.so.
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Directory where user-supplied prod.keys / title.keys are stored (<v1.0.0 root>/.switch).
bool switch_keys_dir(char *out, size_t n);
bool switch_have_prod_keys(void);
bool switch_have_title_keys(void);

// Validates and installs a user-picked prod.keys or title.keys from fd (closes fd).
// Sets *out_is_title = true when the file looks like title.keys rather than prod.keys.
bool switch_install_keys_fd(int fd, const char *filename, bool *out_is_title, char *why, size_t why_size);

// Callback invoked once the Base/Update version (100/160/182/190) is known so the caller can prepare the destination
// directory (using nativeImportBegin semantics). Must write destination path into out_dest and return true.
typedef bool (*SwitchPrepareDestFn)(void *ctx, int version, char *out_dest, size_t out_dest_cap, char *why, size_t why_size);

// Extracts Base (.nsp/.xci/.nca) + optional Update package fds (takes ownership of all fds and closes them).
// Produces <dest>/exefs/, <dest>/romfs.bin, and loose Movie/ files in <dest>/romfs/.
bool switch_extract_game_fds(const int *fds, const char *const *names, int nfiles, const char *work_dir,
                             bool (*keep_loose)(const char *rel), SwitchPrepareDestFn prepare_dest, void *prepare_ctx,
                             void (*on_status)(const char *msg), void (*on_progress)(uint64_t done, uint64_t total),
                             int *out_version, char *out_dest, size_t out_dest_cap, char *why, size_t why_size);

// Status codes matching BOTWRecompAndroidActivity DLC_* constants.
enum {
    SWITCH_DLC_OK = 0,
    SWITCH_DLC_NONE = 3,
    SWITCH_DLC_FAILED = 4,
    SWITCH_DLC_BALLAD_ONLY = 5,
};

// Extracts BOTW DLC (01007EF00011F001) from Switch .nsp/.xci/.nca fds (closes all fds) into <v1.0.0 root>/dlc/.
int switch_extract_dlc_fds(const int *fds, const char *const *names, int nfiles, const char *work_dir,
                           bool (*keep_loose)(const char *rel), void (*on_status)(const char *msg),
                           void (*on_progress)(uint64_t done, uint64_t total), char *why, size_t why_size);

#ifdef __cplusplus
}
#endif
