# Changelog

## 1.6.1_Beta

- Added runtime key bindings (rebindable): F8 toggles **Fast Loading** (default off), F9 toggles LOD completely on/off (default on). They are session-only and reset to defaults on each game/world entry.
- Fast Loading temporarily doubles per-tick fill/build/upload budgets and speeds up the ink growth curve by 3× without changing terrain precision or hard caps; F8 shows `fast=on/off` in the F3 panel.
- Turning LOD off releases runtime resources / render targets, stops distant generation, and clears queued events; turning it on rebuilds from the current world.
- Language entries for the new keys in English and Simplified Chinese.

## 1.6.0_Beta

First public Beta release of **不动而行 (Travelling Without Moving)**.

- Multi-layer client-side LOD rendering for Minecraft 1.21.1 / NeoForge 21.1.x:
  - L2 cell 1 block, up to 768 blocks
  - L3 cell 2 blocks, 768–1024 blocks
  - L4 cell 4 blocks, 1024–2048 blocks
  - L5 cell 8 blocks, 2048–3072 blocks
- Uses loaded chunks, local region files (singleplayer/LAN host), integrated-server distant generation (singleplayer/LAN host), and a local disk cache. The mod is client-only; dedicated multiplayer servers do not generate distant terrain.
- Vanilla-depth composition so real terrain remains authoritative near the player.
- Iris background-layer compatibility when a shader pack is active (visibility layer only; full shader integration not included).
- Offline verification checks and vertex-hash gates included in `build.ps1 -Check`.
- License: MIT. Author: bxqm-01. Developed with AI assistance (DeepSeek).
- Release cleanup: historical docs archived under `docs/archive/`, dead code and obsolete scratch probes removed, build script made portable.

### Known issues / limitations

- Beta quality: expect bugs and changing behavior.
- 2.5D column approximation: caves, overhangs and fine details are not represented at distance.
- No in-game configuration screen; experimental JVM switches are documented in README (troubleshooting/development only).
- Shader support is limited to background visibility integration.
- Distant terrain requires available data (explored chunks, singleplayer/LAN-host generated chunks or local cache); dedicated multiplayer servers do not provide generation.
