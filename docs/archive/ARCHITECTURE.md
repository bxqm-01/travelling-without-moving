# 历史快照（1.2.37 数据流；1.6.0_Beta 仅客户端、专用服务端不支持）

# LodView 工程架构（基线 jar 74225，2026-11-28）

> 目的：把当前工程“实际在做什么”固定下来，便于后续清理与优化。
> 本文件描述的是**代码现状**，不是设计理想；已知问题集中在第 8 节。

---

## 0. 目标与非目标

**目标**
- 兼容性优先的超远视距 LOD：不依赖光影/渲染大修，能跟着原版地形自然衔接。
- 历史设计目标已过时；1.6.0_Beta 仅客户端：单人/局域网主机由集成服务端生成，专用服务端不支持。
- 32 区块视距下，整体 500fps 级别（本机基线：无模组 690fps）。

**非目标（v1 不做）**
- Iris 光影完整兼容（会被 composite / framebuffer 覆盖）。
- 移动端 / 非 NeoForge 加载器。
- 服务端粗 LOD 世界生成（Rough 路线已禁用并停止推进）。

---

## 1. 运行时总览

```
                     ┌─────────────── 服务端线程 ───────────────┐
  region 文件 ──────▶│ RegionSampler（异步 IO + 列缓存）        │
                     │ LodGenQueue（距离优先队列 → getChunkFuture）│
                     │      └─ extract：每 8 格抽 1 列 → GEN     │
                     └───────────────┬──────────────────────────┘
                                     │ markDirty(tile)
                     ┌───────────────▼────────────── 渲染线程 ──┐
                     │ LodRenderer（L3，圆形环，32 格 tile）     │
                     │ FarTiers（T2/T3/L4，粗采样色块）          │
                     │ Lod2Renderer（L2 贴图层，默认关）         │
                     │        └── 全部画进 LodCompositor 的 FBO  │
                     │ LodCompositor（AFTER_CUTOUT_BLOCKS 合成） │
                     └──────────────────────────────────────────┘
```

原版地形（L1）始终自己画；LOD 只负责“视距之外/数据之外”的那部分，通过深度比较合成。

---

## 2. 分层与覆盖

| 层 | 类 | 采样粒度 | 范围 | 状态 |
|---|---|---|---|---|
| L1 | 原版 | 1 格 | 视距内 | 原版自己画 |
| L3 | `LodRenderer` | 1 格（活区块）/ 1 格（region） | 视距边缘 ~ `startTiles+1` 个 tile | 开 |
| L2 | `Lod2Renderer` | 1 格 + 方块贴图 | 视距边缘 ~ 48 区块 | **关**（`ENABLE_L2=false`） |
| T2 | `FarTiers` | 4 格 | `(radius+1)*32` 格 ~ 1024 格（与 L3 外缘相接） | 开 |
| T3 | `FarTiers` | 8 格 | 1024 ~ 2048 格 | 开 |
| L4 | `FarTiers` | 128 格（一块一柱） | 2048 ~ 8192 格 | 开 |

- L3 的 `startTiles = max(1, rdChunks / 2)`，`radius = startTiles + 1`；tile 32 格，圆形范围（`dx²+dz² ≤ radius²`）。
- FarTiers 的 T2 起点 = `LodRenderer.l3EdgeBlocks()` = `(radius+1)*32`，和 L3 外缘相接（2026-11-28 P1 统一）。
- 让位规则：`fullyInsideViewCircle`（tile 四角都在圆形视距内）→ 交给原版，不建不画。

---

## 3. 数据源与格式

### 3.1 RegionSampler（已保存区块）
- 只读 `<world>/region`（主世界；其他维度未接）。
- 每列 `long`：`(h << 32) | rgb`，`h` 是绝对高度（0..512 内），rgb 24 位。
- 区块解码时把 `Block.getId(state)` 压 24 位，并把高度图读成相对 minY 再 +minY。
- 缓存：`CACHE_CHUNKS = 24576` 个区块列数组；`MISSING` 集合 60s 过期；IO 单线程 `LodView-region-io`。
- `sample()` 未命中返回 -1；FarTiers 遇到 -1 会退到 `GEN`。

### 3.2 LodGenQueue（已生成但未落盘）
- 服务端 `ServerTickEvent.Post`；半径 64 区块；`PRUNE_RADIUS = 1.4×`；`REFILL_CAP=8192`。
- 每 tick 最多发 8 个请求；`MAX_INFLIGHT=24`；`MIN_INTERVAL_MS=5`；`MSPT>40` 暂停。
- 每完成 `SORT_EVERY=128` 次或玩家跨 8 区块 → 按距离重排。
- 跳过 `视距+2` 以内的区块（那些交给原版/活区块）。
- 生成完成后 `getChunkNow` 取 `LevelChunk`，按 `WORLD_SURFACE` 每 8 格抽 1 列写 `GEN`（`(h<<32)|rgb`），并 `FarTiers.markDirty`。
- `GEN` 只按 (x,z)，维度固定 OVERWORLD；换世界 `reset()`。

### 3.3 RoughSampler（密度拟合，已禁用）
- `ENABLED=false`；原设计是 8 格采样 `RandomState.router().finalDensity()`，无树/结构，海面按海平面。
- 保留代码但不再启动线程，仅作历史参考。

---

## 4. 模块清单

### `LodView`（129 行）
- `@Mod(dist=CLIENT)`；注册 3 个 shader（`lod_terrain`、`lod_terrain_tex`、`lod_composite`）。
- 注册监听：LodRenderer/Lod2Renderer 的渲染与 HUD、LodCompositor 的合成与 finishPass、FarTiers、RoughProbe（禁用中）、RoughSampler（禁用中）、LodGenQueue、ClientTick。
- F8 五档诊断：`mode 0 全开 / 1 关 L2 / 2 关 L3 / 3 关 L2+L3 / 4 关合成`。
- `ENABLE_L2=false`。

### `LodRenderer`（997 行，L3）
关键方法：
- `onRenderLevelStage`：AFTER_SKY；`mv = event.getModelViewMatrix()`，`mv.translate(-cam)`，`applyViewBobbing`；`proj = wideProjection(unbobbedProjection(event))`；一次 `apply()` 后逐 tile `vb.bind()/draw()`。
- `ensureTiles`：圆形内、非 inner；每帧 1 块、3ms 预算；FAILED 冷却 500ms；`MAX_BUILD_ATTEMPTS=8`。
- `build`：逐列取活区块（真 `LevelChunk`）或 region；平顶 + 台阶侧壁（0.8/0.6）；`Y_OFFSET=-0.05`。
- `logRings`：每 5s 打每环 `built/total(iInner)`；**偶数环或未满才打**（奇数满环不显示，别误读）。
- `refillHoles`：每 20s 挑最近的 2 个带洞 tile 重建。
- `wideProjection`：从 base 的 `m11/m00` 反解 fov/aspect，far 固定 **12000**。
- `viewBobbing` / `applyViewBobbing` / `unbobbedProjection`：bob 是 `P'=P×B`，所以反解 fov 前要乘 `B⁻¹`。
- `isInner`：tile 四角外扩 32 格，四角区块须是 `getChunkNow` 的真实 `LevelChunk` 且在 `±rd` 内。

### `FarTiers`（440 行，T2/T3/L4）
- `TIERS`：`T2(4,128)`、`T3(8,256)`、`L4(128,1024)`；`configure(l3EdgeBlocks())`。
- `ensure`：每档每帧最多 1 块，**全局每 150ms 最多 1 块**；`DIRTY` 集合由 `markDirty` 写入。
- `build`：每 cell 采一点（region → GEN），平顶 + 侧壁；`rgb==0` 时用草色兜底；数据不齐整块返回 null（不画占位）。
- 卸载：`>256 区块且 60s 未见过` 才 close。

### `Lod2Renderer`（656 行，L2，默认关）
- 1 格采样 + 方块模型贴图 + lightmap；`END_TILES=24`；`SKIP_INNER=true`；`FALLBACK_DEPTH=24`。
- 目前的问题是片元成本高（约 2.3ms）与贴图管线复杂，先停用。

### `LodCompositor`（186 行）
- `beginIfNeeded`：把 `lodTarget`（颜色+深度）绑上并清屏；`LodRenderer`/`Lod2Renderer`/`FarTiers` 画完 `markDrew`；`endPass` 绑回主 RT。
- `finishPass`：AFTER_SKY 末尾兜底，保证回主 RT（否则原版地形画进 FBO）。
- `onRenderLevelStage`：AFTER_CUTOUT_BLOCKS；`depthScratch.copyDepthFrom(main)`；全屏三角形 + `lod_composite`。
- 深度：`LodNear=0.05`、`LodFar=12000`（与 wideProjection 一致；2026-11-28 P1 对齐）；`VanNear/VanFar` 由投影 `m22/m32` 反解；`lodDist > vanDist-0.5` discard；天空当无限远。

### `RegionSampler`（342 行）
- 缓存、MISSING、异步 IO、`rawColumn`、`minY`、24 位 stateId 解码。

---

## 5. 时序

**每帧（渲染线程）**
1. `LodRenderer.onRenderLevelStage`（AFTER_SKY）：算矩阵 → `ensureTiles`（≤1 块/3ms）→ 一次 `apply()` → 逐 tile bind/draw。
2. `FarTiers.onRenderLevelStage`（AFTER_SKY）：每 150ms 最多建 1 块 → draw。
3. `Lod2Renderer`（关闭）。
4. `LodCompositor.onRenderLevelStage`（AFTER_CUTOUT_BLOCKS）：拷 depth → 全屏合成。
5. `LodCompositor.finishPass`（AFTER_SKY 末尾）：确保回主 RT。

**每 tick（服务端）**
- `LodGenQueue`：refill（距离排序）→ 每 tick ≤8 个请求 → `drainReady`（≤32）→ 每 128 完成重排 → 每 10s prune。

**HUD（RenderGuiEvent.Post）**
- L3：`tiles / drawn / cols / drawMs / shader`；L2：`tex tiles / cells / start`；第 3 行 `F8 mode / near`。

---

## 6. 矩阵、深度与合成（最容易踩坑的部分）

1. `event.getModelViewMatrix()` **不含 bob 平移**；`getProjectionMatrix()` **含 bob**（`P'=P×B`）。
2. 所以：`mv` 自己乘 bob；反解 fov 前先 `P×B⁻¹`（`unbobbedProjection`），否则俯仰时 fov 偏 0.3°，500 格外错 2–3 格。
3. `RenderSystem.getModelViewMatrix()` 在这个事件点是单位阵，不能用。
4. 自建投影 far 与原版 far 不同 ⇒ **深度不可比**，这是 B 方案存在的原因：LOD 画进自己的 FBO，用原版深度逐像素比较。
5. `depthMask(false)` 会破坏层内遮挡（远近片互相覆盖），不要用。
6. 天空深度=1.0 要当无限远，否则视距外 LOD 会被比较裁掉。
7. 画完 LOD 必须回绑主 RT；任何 LOD 层都不画时，靠 `finishPass` 兜底。

---

## 7. 调度、预算与边界

| 项 | 当前值 |
|---|---|
| L3 建 mesh | 1 块/帧，3ms |
| FarTiers 建 mesh | 全局 1 块/150ms |
| 队列请求 | 8/tick，inflight 24，间隔 5ms |
| 队列半径 | 64 区块，1.4× 卸载 |
| 队列排序 | 每 128 完成 / 跨 8 区块 |
| region 缓存 | 24576 区块 |
| 释放 VBO | >256 区块且 60s 未见 |
| 让位 | 圆形 `fullyInsideViewCircle` |
| 宽投影 far | 12000 |

---

## 8. 已知问题（按严重度）

1. **【已修复 2026-11-28】合成 far 与投影 far 不一致**：`LodCompositor.lodFar` 已改为 12000，与 `wideProjection` 一致。
2. **【已修复 2026-11-28】L3 与 T2 覆盖公式不一致**：T2 起点改为 `LodRenderer.l3EdgeBlocks() = (radius+1)*32`，与 L3 外缘相接。
3. **【中】渲染线程建 mesh**：加载时帧率被建 mesh 吃掉（`drawMs=0` 但帧时间 11ms）；已用预算压住，但根治要挪 worker。
4. **【中】GEN 不落盘、维度固定 OVERWORLD**：重进世界要重新生成；下界/末地会白跑主世界数据。
5. **【中】源码注释乱码**：多处中文注释是 GBK/UTF-8 混写（PowerShell 写入导致），影响维护；需要整文件用 UTF-8 重写。
6. **【低】调试残留**：`DEBUG_WALLS`、MVDBG 块、F8 五档、`near` 计数、RoughProbe/RoughSampler（已禁用但仍在 jar）。
7. **【低】缓存整表清空**：24576 后缓解，但仍是“满了清空”而非 LRU。
8. **【未知】彩色方块**：曾出现“浅棕/荧光色大色块”，现版本消失但原因未证（怀疑粗档单点采样，未定位）。
9. **【已知限制】光影**：Iris 下 B 方案不保证；`enabled=false` 可回退旧路径。
10. **【已知限制】多人无模组服务端**：只能读客户端已保存 region，未探索区域无数据。

---

## 9. 清理 / 优化清单

### P0（不改行为，纯减负）
- 删除 `RoughProbe.java`（299 行）与 `RoughSampler.java`（198 行）及 `LodView` 里两个监听（已禁用）。
- 删除 MVDBG 调试块、`DEBUG_WALLS`、未使用的 `fullyInsideViewSquare`（若确认无引用）。
- 修复所有乱码注释（用 `write` 整文件重写，UTF-8 无 BOM）。
- 删除未使用 import / 私有方法。

### P1（小改，先验证再动）——2026-11-28 已完成
- ✅ 统一 `lodFar` 与投影 far（均为 12000）。
- ✅ 统一 L3/T2 覆盖公式（T2 起点 = `(radius+1)*32`）。
- ✅ region 缓存改 LRU（`CACHE_CHUNKS=24576`，`LinkedHashMap(accessOrder)`）。
- `GEN` 落盘（16KB/tile，后台线程）+ 维度跟随。

### P2（结构性）
- mesh 构建挪后台线程，主线程只上传 VBO。
- L2 决策：修到可用，或整层删除（656 行）。
- 大气消光、曲率、几何遮挡（视距削减主线）。
- 方块编辑触发局部重建。

---

## 10. 调试与验收

**F8**：`mode 0/1/2/3/4`（全开 / 关 L2 / 关 L3 / 全关 / 关合成）。

**HUD**：`tiles / drawn / cols / drawMs / shader`；`L2 tex tiles / cells / start`；`F8 mode / near`。

**日志关键字**
- `[LodView] custom shader loaded:` / `tex shader loaded:` / `composite shader loaded:`
- `[LodView] gen queue: pending= seen= cells= done= fast= inflight= mspt=`
- `[LodView] far tiles T2= T3= L4= drawn= drawMs=`
- `[LodView] cam= center= tiles= drawn= cols= drawMs= shader=`
- `[LodView] rings ...`（偶数环或未满才打）

**判据**
- 队列正常：`done` 增长、`cells/writes` 增长、`inflight>0`。
- `done` 涨但 `cells=0` ⇒ extract 静默失败。
- `drawMs=0` 且帧低 ⇒ 渲染线程建 mesh。
- 视距边缘白缝 ⇒ 侧壁没画（不是深度问题）。

**验收基线（本机）**
- 32 区块、无模组：约 690fps。
- L1+L3、32 区块：约 480–500fps。
- 远景加载中允许掉帧，但 idle 应回到 300fps 以上。

---

## 11. 目录与构建

```
<project>/
  src/main/java/com/lodview/LodView.java
  src/main/java/com/lodview/client/
      LodRenderer.java      (L3)
      Lod2Renderer.java     (L2，默认关)
      FarTiers.java         (T2/T3/L4)
      LodCompositor.java    (FBO + 合成)
      LodGenQueue.java      (服务端生成队列)
      RegionSampler.java    (region 读取)
      RoughSampler.java     (禁用)
      RoughProbe.java       (禁用)
  src/main/resources/assets/lodview/shaders/core/
      lod_terrain.{json,vsh,fsh}
      lod_terrain_tex.{json,vsh,fsh}
      lod_composite.{json,vsh,fsh}
  build.ps1                 (javac 直编 + 打资源)
```

构建：`powershell.exe -NoProfile -ExecutionPolicy Bypass -File <project>/build.ps1`
产物：`build/libs/lodview-1.0.0.jar` → 复制到 `<instance>/mods/`
`build.ps1` 必须 UTF-8 带 BOM（含中文路径），javac 不认 `-J-Duser.language`。

---

## 12. 0.4.0 重构：扁平化与模块化（2026-11-28）

> 原则：**先结构、后行为**。重构期间不改变画面；1.0 jar 继续部署，重构版只编译不部署，直到 S5 验收。

### 12.1 现状的四个结构性问题（“改了这处漏那处”的根源）

1. **取数逻辑在 3 处**：`LodRenderer.build`、`FarTiers.build`、`LodGenQueue.extract` 各自实现 `region→GEN→兜底` 与取色。
2. **边界判定在 4 处**：`insideL2`（圆）、`vanillaCovers`（方）、`coversRect`（覆盖面积）、`FarTiers.sweep`（近边）。
3. **状态全是静态字段**：`TILES / FAILED / DIRTY / MAPS / GEN / SEEN` 无生命周期边界，换世界靠各自 `reset()`。
4. **跨线程共享表**：`GEN/SEEN/DIRTY` 服务端线程写、渲染线程读，只靠约定。

### 12.2 目标结构（黑盒 + 唯一口径）

```
LodSource (interface)          // 纯数据，不碰 GL
  ├─ RegionSource              // 已保存区块（原 RegionSampler）
  ├─ GenSource                 // 生成队列数据（原 GEN/GEN2）
  └─ LiveSource                // 当前已加载区块
ChainedSource                  // 按 region → gen → live 的优先级取值
LodLayout                      // 唯一几何口径：边界、让位、覆盖查询
ColumnMesher                   // 唯一 mesh 生成器（cell 参数不同）
LodLayer (interface)           // ensure / draw / stats
  ├─ NearLayer                 // 原 LodRenderer（1 格）
  └─ FarTierLayer              // 原 FarTiers（4/8/128 格）
LodSystem                      // 装配：install(sources, layout, layers)
```

- **取色只在 source 层**：统一 `textureColor × tint`；NO `getMapColor`（历史教训）。
- **渲染层只做 mesh/上传/draw**；不再自己查 region/GEN。
- 所有坐标/边界判断只来自 `LodLayout`。

### 12.3 重构顺序（每步一个 commit；行为不变或可逐项对照）

| 步骤 | 内容 | 验收判据 | 部署 |
|---|---|---|---|
| S0 | 本文档 + 基线对齐（1.0 行为） | 与 1.0 jar 的 rings/画面一致 | 不部署 |
| S1 | 抽 `LodSource` + `ChainedSource`，三处 build 改调 | 同场景 `tiles/cols/HUD` 数值与旧版一致 | 不部署 |
| S2 | 抽 `LodLayout`，合并 4 处边界判据 | `rings` 逐环 `built/total` 与旧版一致 | 不部署 |
| S3 | 抽 `ColumnMesher`，L3/T2/T3/L4 共用 | 几何字节数、画面一致 | 不部署 |
| S4 | 抽 `LodLayer` / `LodSystem`，`LodView` 只装配 | F8 五档、HUD 行为不变 | 不部署 |
| S5 | 行为修复：三角缝（重叠/补角）、卸载（>1024 且 60s） | 缝消失、卸载符合规则 | 部署 0.4.0 |

### 12.4 回溯与版本

- 每步版本 `0.4.0.N`；`build/libs` 保留上一版 jar；失败 `rollback.ps1` 切回。
- `git commit` 一对应：`0.4.0.N: <一句话>`。
- 每次改动必须在本文档第 8 节“已知问题”与第 10 节“判据”中同步一行。

### 12.5 已知风险

- S0 的“1.0 基线”无源码（git 最早 683ab59=0.2.4）；若对齐失败，改为 **jar 为唯一基线 + 新代码 `src-new` A/B 并排跑**。
- 重构期不部署，意味着用户实机仍跑 1.0；S5 才替换，回滚成本最低。

