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

// The game's own fog-of-war map art: MapTex1_<Col>-<Row>_<bits>.sbmaptex variants.
// thor_map_tile_mask: the 15-bit tower mask that touches the tile (0 = always shown), or -1 when the
// romfs has no reveal variants. thor_decode_map_tile_reveal picks the variant for `reveal` (a mask of
// activated towers, bit i = MapTower_(i+1)); reveal < 0 decodes the fully revealed tile.
int thor_map_tile_mask(int col, int row);
bool thor_map_has_reveal_variants(void);
bool thor_decode_map_tile_reveal(int col, int row, int max_dim, int reveal, int *out_w, int *out_h, uint32_t **out_argb);

// Shrine and place names from StaticMsg/Dungeon.msbt and StaticMsg/LocationMarker.msbt ("Dungeon000" -> shrine).
bool thor_lookup_place_name(const char *label, char *out, size_t out_cap);

// A weapon's, bow's or shield's durability when new (ActorInfo generalLife), or -1 when unknown.
int thor_item_max_life(const char *actor);

typedef struct {
    float x, z;
    int kind;              // 1 shrine, 2 stable, 3 shop / inn, 4 town, 5 other
    uint32_t flag_hash;    // the SaveFlag (discovered), 0 if none
    uint32_t clear_hash;   // shrines: Clear_<MessageID>
    char msg[48];          // MessageID (the place name's label)
    char icon[32];
} ThorMarker;
int thor_map_markers(const ThorMarker **out);  // the world map's place markers (Map/MainField/Static.smubin)

// Short description of which game files the companion reads (last path parts only).
void thor_rom_source(char *out, size_t cap);

// One line describing whether item names loaded, for the companion's diagnostics.
void thor_names_status(char *out, size_t cap);

#ifdef __cplusplus
}
#endif
