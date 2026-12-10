# Thor bottom-screen companion: working notes

Status of the AYN Thor Sheikah Slate companion (`ThorPresentation.java`, `runtime/watch_map.c`, `runtime/thor_assets.c`)
and what's known about BOTW 1.9.0 (build id cd57b23fa4bbad65803d9788c01821ee). Addresses are canonical
(`0x7000000000 + offset in main`); in the runtime, `MAIN_BASE + offset` (`R190()` / `GA()` in watch_map.c).

The public BOTW decompilation (zeldaret/botw, `src/Game/UI/uiPauseMenuDataMgr.cpp`) explains PauseMenuDataMgr.
Its addresses are for another version.

## Rebuild rule
The Thor runs the phone-translated game code `botwgame.so`. Any change to `tools/patches.py` changes GAMELIB_ID,
and the game code is rebuilt on the device on next start (~14 min). App-side changes (bottom screen, memory reads,
`thor_game_frame` calls on the game thread via `guest_call`) only need an APK install. Batch patches.py changes.

## Working
- **Weapons never break** (Status > Gameplay, setting `no_durability`). The weapon hit at 0x70007b08f4 passes its
  life pointer to the durability component (actor+0xe28, vtable +0x78, only call at 0x70007b09f0). The patch at
  0x70007b09e4 (`mov x1, x0`) hands it a per-thread scratch copy instead. Covers swords, bows and shields.
- **HUD page:** hearts, gear, minimap, time, weather + forecast, temperature, stamina wheel, Sheikah Sensor on/off.
  Every read checks the object's vtable and range-checks the value (see `read_*_safe` in watch_map.c).

## In the latest test build, not yet confirmed on device
- **Sound meter:** singleton `*(0x7001e328d8)` (vtable 0x1d01cb8), float at +0x70. The HUD gauge shows
  clamp(value * 0.5, 0, 1), so it's full at 2.0 (getter 0x7000e7ec90).
- **Direct equip** (Status > Equip: Direct): 0x7000d93168 under the pouch lock (0x7000eaff08 / 0x7000eaff18 on
  pmdm+0x28) only flips the pouch's equipped flag. The game's pause menu shows the item as equipped but Link's hands
  don't change. The menu then calls **0x7000e88fb0(item, caller) = createEquipmentFromItem**, with caller = the
  SafeString at 0x7001e2e7d8. `thor_game_frame` now calls that too (not for arrows).
- **Map:** tiles whose tower regions are all unrevealed (variant bits == 0) are drawn blank. The game has no `_0`
  variant, and before this they fell back to fully revealed art. Labels avoid overlaps; pins clamp to the round map's rim.
- **Probes** (log only, `[chain-probe]` in logcat, capped at 2000 lines): "pouch save" at 0x7000d93574 (runs after
  any pouch change; x30 = caller, used to find what eating calls) and "create equip" at 0x7000e88fc0.
  `[sensor-find]` logs floats 0..1 that change in the world-map object (+0x3000..+0x4800) every 0.25 s, to find
  sensor strength.

## Findings
- Arrows: 0x7000d93814 (removeArrow), called from 0x70007fd024.
- 0x7000d93320 = removeItem(name) (uses "PouchDelete"). Eating a food did NOT call it, nor 0x7000d93658.
- The wheel swap does not call 0x7000d93168.
- 0x7000d93e34 = createPlayerEquipment (string "PauseMenuDataMgr_FromSaveData").
- Sensor HUD icon pane: `Pa_SensorIcon_00` at MainScreen+0x3ad8. Sound gauge pane: `Pa_SoundGauge_00` at +0x3948.
- World root 0x1e57580 (+0x5c8 array: [3] weather, [4] temperature); game data root 0x1e3b188 (time flag hash
  0x9c79a188); PlayerInfo 0x1e13ed0 (+0xa4 / +0xa8 stamina); map object 0x1e17ef8 (+0x38a8 / +0x38ac sensor).

## To do
1. Confirm direct equip and the sound meter on device.
2. Eating from the bottom screen: find the eat path from the "pouch save" probe's caller.
3. Sensor strength from the `[sensor-find]` log (point the sensor at a shrine, then away).
4. Hide the in-game HUD while the HUD page is open. The renderer does not classify HUD draws today. Look at how
   the game hides its HUD during talks (hle/widescreen.c notes it) or the "MainScreenOnOff" path.
5. If every tower diamond on the full map looks lit, the tower-region grid (Ecosystem/MapTower.beco in
   Pack/Bootup.pack) failed to load; logcat shows "[thor] tower regions: ...".
6. Remove the probes once their questions are answered (they're in tools/patches.py and runtime/native.c).

Never commit shader caches or copies of the game's code.
