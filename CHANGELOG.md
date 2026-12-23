# Changelog

## 1.6.0_Beta

First public Beta release of **不动而行 (Travelling Without Moving)**.

- Multi-layer client-side LOD rendering for Minecraft 1.21.1 / NeoForge 21.1.x:
  - L2 cell 1 block, up to 768 blocks
  - L3 cell 2 blocks, 768–1024 blocks
  - L4 cell 4 blocks, 1024–2048 blocks
  - L5 cell 8 blocks, 2048–3072 blocks
- Uses loaded chunks, local region files, optional server-side distant generation, and a local disk cache.
- Vanilla-depth composition so real terrain remains authoritative near the player.
- Iris background-layer compatibility when a shader pack is active (visibility layer only; full shader integration not included).
- Offline verification checks and vertex-hash gates included in `build.ps1 -Check`.
- License: MIT. Author: bxqm-01. Developed with AI assistance (DeepSeek).

### Known issues / limitations

- Beta quality: expect bugs and changing behavior.
- 2.5D column approximation: caves, overhangs and fine details are not represented at distance.
- No in-game configuration screen; only limited experimental JVM flags are available.
- Shader support is limited to background visibility integration.
- Distant terrain requires available data (explored chunks, server generation or local cache).
