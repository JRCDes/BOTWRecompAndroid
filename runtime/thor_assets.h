// Runtime RomFS asset decoder & cache for AYN Thor bottom screen (Sheikah map tiles, item icons, actor display names).
// Reads exclusively from the user's own extracted romfs.bin / romfs.link (zero Nintendo assets stored in the repo/APK).
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Decodes UI/MapTex/MainField/MapTex1_<Col>-<Row>.sbmaptex (col 0..9 = A..J, row 0..9 = 0..9) into ARGB_8888 pixels.
// Scales down by 2x steps until width,height <= max_dim (when max_dim > 0). Caller frees *out_argb with free().
bool thor_decode_map_tile(int col, int row, int max_dim, int *out_w, int *out_h, uint32_t **out_argb);

// Decodes UI/StockItem/<actor>.sbitemico into ARGB_8888 pixels. Caller frees *out_argb with free().
bool thor_decode_item_icon(const char *actor, int *out_w, int *out_h, uint32_t **out_argb);

// Looks up localized display name from user's RomFS Bootup_*.pack (e.g. "Weapon_Sword_070" -> "Master Sword").
// Writes into `out` (returns `out`; falls back to cleaned actor name if MSBT is unavailable).
const char *thor_lookup_item_name(const char *actor, char *out, size_t out_cap);

// Decodes Ecosystem/MapTower.beco from Pack/Bootup.pack into a dim x dim grid over MainField
// (X in [-5000, 5000), Z in [-5000, 5000)): each entry is 0..14 matching MapTower_01..15, or -1 outside.
// Caller frees *out_grid with free().
bool thor_decode_tower_regions(int dim, int **out_grid);

#ifdef __cplusplus
}
#endif
