# Changelog

## 0.2.3 — 2026-12-02
- **Caves crash fix (Mali / Dimensity & all OpenGL ES drivers):** `GL_RGBA16F` HDR framebuffers in
  Caves were created with desktop-style `GL_UNSIGNED_BYTE` type, which OpenGL ES rejects with
  `GL_INVALID_OPERATION` (`0x502`), leaving an incomplete FBO (`0x506`) that crashed Mali drivers
  before battle. Float textures (`RGBA16F`, `RGBA32F`, `RGB16F`, `R/RG16F/32F`) and float
  renderbuffers now use valid ES types/caps and MSAA sample clamping; `uniform sampler2D noise`
  (renamed to `_noise` by SPIRV-Cross in Caves godrays & vignette shaders) is now resolved cleanly.
- **Smoother rain & battles:** Eliminated per-blit `glGetIntegerv`/`glGetError` pipeline stalls on
  non-MSAA framebuffers, added a 16 MB warm cache in the memfd arena to prevent `fallocate` +
  page-fault stutter on transient particle/combat buffers, and added a 1280 px Performance render
  preset alongside 1920 px Standard and Native resolution.
- **PC Save Import & Export:** Import `.sav` files from Steam (`steamcampaign01..03.sav`) into any
  slot right in the launcher (with automatic backup & `owner_steamid` alignment), plus export back
  to PC.
- **Easy Right-Click & Middle-Click (Tactical View):** Added a compact draggable/collapsible
  floating `R` / `M` helper pill (tap `R` for one-shot right-click, long-press `R` to lock; tap `M`
  to toggle middle-click / tactical view) plus 3-finger tap for middle-click and wider 2-finger
  right-click timing.

## 0.2.2 — 2026-11-24
- DXT texture atlases are decoded to RGBA8 on every OpenGL ES driver. Drivers that expose S3TC
  (Adreno 840, Galaxy Z Fold8) showed battles without floor and with broken scenery, because the
  game allocates compressed atlases with `glTexImage3D`, which ES does not allow.

## 0.2.1
- "Save and Quit to Desktop" exits cleanly (two CRT atexit thunks were missing from the lift).
- x87 control-word instructions of the CRT are handled.
- Game data is also found in the app's OBB folder (`Android/obb/ch.plum.mewgenics/`).

## 0.2.0
- Renders at up to 1920 px width and lets the compositor scale (storage/inventory screens 22 → 60+
  fps on a 2960×1848 tablet); launcher option for full resolution.
- Reliable finger drags (cats, items, collars), first tap previews / second tap confirms.
- Relaunching from the home screen returns to the running game.
- Short-lived game threads free their memory.
- Lifter: functions after `ret`/`int3` padding are found (fixed a crash in the first battle).

## 0.1.0
- First Android build: boot, menus, saves, map, first battle; low-memory profile and memfd arena so
  the game stays under vendor memory limits; GLSL 150 → ESSL translation; DXT decode; touch → mouse.
