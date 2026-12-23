# 不动而行 (Travelling Without Moving)

[English](#english) | [中文](#中文)

> **Beta release** — 这个模组仍处于测试阶段，功能和表现会继续变化，请期待 bug 与不稳定的情况，并在体验后反馈问题。

---

## English

**Travelling Without Moving** (mod id: `lodview`) is an experimental, client-side Level-of-Detail (LOD) renderer for Minecraft Java Edition. It extends the visible distant terrain beyond the vanilla render distance with simplified 2.5D column meshes, while keeping vanilla terrain authoritative near the player.

### Status

This is a **Beta** release (`1.6.0_Beta`). It is not a stable release. Behavior, compatibility and performance may change between versions, and the distant-terrain result depends on what data the client/server has available. Feedback from players is essential at this stage.

### Requirements

- Minecraft Java Edition **1.21.1**
- **NeoForge 21.1.x** (built against 21.1.232; tested on newer 21.1.x builds)
- Java 21
- Client-side installation is required for rendering. The server-side component is **optional**: when installed on the server, it can generate additional terrain data for LOD beyond already explored areas. Without it, the client only uses chunks it has loaded, local region data and its local LOD cache.
- Same GPU/OpenGL requirements as Minecraft 1.21.1.

### Installation

1. Install Minecraft 1.21.1 with NeoForge 21.1.x.
2. Put `travelling_without_moving-1.6.0_Beta.jar` into your `mods/` folder.
3. (Optional, multiplayer) Put the same jar on the server `mods/` folder to allow server-side LOD data generation.
4. Launch the game.

The mod is **client-side first**: it does not change world generation, blocks, entities or gameplay.

### What it does

- Renders distant terrain as layered LOD rings:
  - L2: cell size 1 block, vanilla edge to 768 blocks
  - L3: cell size 2 blocks, 768–1024 blocks
  - L4: cell size 4 blocks, 1024–2048 blocks
  - L5: cell size 8 blocks, 2048–3072 blocks
- Uses simple vertex-colored column geometry and Minecraft's vanilla lightmap; it does **not** require a resource pack or shader pack.
- Uses real chunk/region data where available:
  - loaded chunks (`LIVE`),
  - local region files (`.mca`),
  - optional server-side generation for distant chunks,
  - a local disk cache for LOD tiles.
- Works with **Iris shaders**: while a shader pack is active, LOD is rendered as a background layer beneath the final shaded world, using Iris's scene depth. This is a background-visibility integration, not full shader-based lighting/shadows.
- Sodium is not required; the mod does not depend on Sodium or Iris APIs at compile time.

### Compatibility and known limitations

- This is **Beta** and not feature-complete.
- LOD geometry is approximate 2.5D column terrain: caves, overhangs, small decorations and many block details are not represented at distance.
- Distant terrain can only appear where data is reachable: explored chunks, server-generated regions, or the local cache. Unexplored areas may remain empty until data arrives.
- First-time loading/teleporting can take time to fill; the local cache can help subsequent visits.
- Memory/VRAM usage grows with the number of LOD tiles and layers; low-memory devices may need a smaller render distance.
- Shader-pack support is limited to the background LOD layer described above; full shader integration (shadows, reflections, custom fog, etc.) is not implemented.
- Other render/optimization mods may affect behavior; report incompatibilities with details.

### Optional JVM flags (experimental)

The mod currently has no in-game configuration screen. These flags are intended for troubleshooting and may change between versions:

- `-Dlodview.irisbgoff=true` — hide LOD completely while an Iris shader pack is active (fallback if Iris integration causes issues).
- `-Dlodview.debuglog=true` — enable extra diagnostic logging.

### Build from source

The build uses a direct `javac` script and requires:

- JDK 21
- NeoForge `21.1.232` merged jar (e.g. from a ModDevGradle artifact)
- A Minecraft/NeoForge libraries directory containing JOML and the other runtime jars

On Windows PowerShell:

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1 -MergedJar "D:\path\to\neoforge-21.1.232-merged.jar" -Libraries "D:\path\to\libraries"
```

Or set `TWM_MERGED_JAR` and `TWM_LIBRARIES` environment variables and run `.\build.ps1`.

Run all offline checks and vertex-hash gates:

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1 -Check -MergedJar "..." -Libraries "..."
```

Output: `build/libs/travelling_without_moving-<version>.jar`.

### Author and license

- Author: **bxqm-01**
- AI assistance: **Developed with AI assistance (DeepSeek).**
- License: **MIT** (see [LICENSE](LICENSE)).

---

## 中文

**不动而行**（Travelling Without Moving，mod id：`lodview`）是一个实验性的 Minecraft Java 版客户端远景 LOD 渲染模组。它通过简化的 2.5D 列网格，在原版渲染距离之外继续绘制远处地形，同时近处仍由原版地形主导。

### 状态

当前版本为 **测试版（`1.6.0_Beta`）**，不是稳定版。功能、兼容性和性能可能随版本变化；远处地形能否显示取决于客户端/服务端已有的数据。现阶段非常需要玩家体验后的反馈。

### 环境要求

- Minecraft Java 版 **1.21.1**
- **NeoForge 21.1.x**（以 21.1.232 构建，已在较新的 21.1.x 上测试）
- Java 21
- 客户端必须安装模组才能渲染；服务端组件是**可选**的：服务端安装后可以为 LOD 额外生成远处地形数据。若服务端未安装，客户端只使用已加载区块、本地 region 文件和本地 LOD 缓存。
- 显卡/OpenGL 要求与 Minecraft 1.21.1 相同。

### 安装

1. 安装 Minecraft 1.21.1 与 NeoForge 21.1.x。
2. 将 `travelling_without_moving-1.6.0_Beta.jar` 放入 `mods/` 文件夹。
3. （可选，多人游戏）将同一个 jar 放入服务端 `mods/`，允许服务端为 LOD 生成数据。
4. 启动游戏。

本模组以**客户端优先**：不修改世界生成、方块、实体或玩法。

### 功能

- 将远处地形按层渲染：
  - L2：格边长 1 格，原版边界至 768 格
  - L3：格边长 2 格，768–1024 格
  - L4：格边长 4 格，1024–2048 格
  - L5：格边长 8 格，2048–3072 格
- 使用纯顶点颜色的柱面几何，并采样原版 lightmap；不需要资源包或光影包。
- 尽可能使用真实数据：
  - 已加载区块（`LIVE`），
  - 本地 region 文件（`.mca`），
  - 可选的服务端远处区块生成，
  - 本地磁盘 LOD 缓存。
- 支持 **Iris 光影**：开启光影包时，LOD 会在最终着色世界之后作为背景叠加，并使用 Iris 的场景深度判断可见性。这是背景可见性适配，不是完整的光影材质接入。
- 不强制依赖 Sodium 或 Iris；编译期不依赖 Sodium/Iris API。

### 兼容性与已知限制

- 当前是 **Beta**，功能尚不完整。
- 远处几何是近似的 2.5D 列地形，不包含洞穴、悬垂结构、大量装饰和远处细节。
- 远处地形只能在有数据的位置出现：已探索区块、服务端生成的区域或本地缓存；未探索区域可能暂时为空。
- 首次进入世界或传送后，补全数据需要时间；本地缓存能加快之后的加载。
- 内存/显存占用会随 LOD tile 和层数增加；低内存设备可能需要降低渲染距离。
- 光影支持仅限上述背景 LOD 层；完整的阴影、反射、自定义雾等光影效果未实现。
- 其他渲染/优化模组可能影响表现，遇到不兼容请附上环境信息反馈。

### 可选 JVM 参数（实验性）

目前没有游戏内配置界面。以下参数用于排查，可能随版本变动：

- `-Dlodview.irisbgoff=true` — 开启 Iris 光影时完全隐藏 LOD（Iris 适配出问题时的回退开关）。
- `-Dlodview.debuglog=true` — 输出额外诊断日志。

### 从源码构建

构建使用直接的 `javac` 脚本，需要：

- JDK 21
- NeoForge `21.1.232` merged jar（例如 ModDevGradle 产物）
- 包含 JOML 等运行时库的 Minecraft/NeoForge libraries 目录

Windows PowerShell：

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1 -MergedJar "D:\path\to\neoforge-21.1.232-merged.jar" -Libraries "D:\path\to\libraries"
```

也可以设置环境变量 `TWM_MERGED_JAR` 和 `TWM_LIBRARIES` 后直接运行 `.\build.ps1`。

运行全部离线检查和顶点哈希门禁：

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1 -Check -MergedJar "..." -Libraries "..."
```

产物：`build/libs/travelling_without_moving-<version>.jar`。

### 作者与许可证

- 作者：**bxqm-01**
- AI 协助：**Developed with AI assistance (DeepSeek).**
- 许可证：**MIT**（见 [LICENSE](LICENSE)）。
