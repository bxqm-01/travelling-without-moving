# PLAN-1.5 (v3) — 从 1.4.21 到「可加层 + 帧预算内」

基线：`495fe90`（1.4.21），`VertDump = 17346 / ec205625…`。
来源：三路只读审计（生命周期 `831c3909`、主线程预算 `33d8c4df`、多层接口 `ddb65c7a`）+ 对本文 v2 的批判审计 `64a33c6d`。
**每阶段单独 commit、可单独 revert；任何阶段都不允许 `VertDump` sha 变化。**

> v2 的 9 处错误已按批判审计修正：删掉不存在的 `LayerCoverCheck`；撤回「改 `DECLARED` 到 1024」（会断链且 1024 是数据硬上限）；撤回 `blockChanged` 接 L3；重写孤儿 tile 与缓存分层的原因；把 `:607 cell=1` 列为 L3 任何改动的**前置阻塞项**；2.3 否决；4.1/4.2 互斥。

---

## 0. 读数修正（2 行，先做）

`LodRuntime.java:649` 每 10 tick（0.5 s）采样，`:655-656` 乘 `×5` 当每秒 → 改 `×2`。
真实值：站定 build 14/s、移动 118/s、mesh 2.0 / 7.7 MB/s。**在修正前，所有性能判断都放大 2.5 倍。**

验收：编译；`grep` 该两行无 `* 5L`；实机 HUD 数值减半且趋势不变。

---

## 1. 正确性（P0）

### A. L3 脏通道的数据竞争（最高危）

`RegionSampler.java:283-295` 在 `TWM-region-io` 线程回调 → `LodRuntime.chunkLoaded` → `OuterLayer.onChunkLoaded` 写裸 `HashSet/ArrayDeque`（`OuterLayer.java:54-55,82-85`），客户端线程同时 `drainDirty(:88-99)`；L2 才用并发容器（`LodRuntime:188,214`）。

**首选修法（删语义）**：L3 不加入队语义，REGION 升级由下一次 `fillTile` 轮询命中 `RegionSampler` 缓存完成。改动 ~10 行，顺带消灭 `dirtySet` 512 卡死。
**若保留**：并发容器 + **只入队 `cheb ≥ skipTiles` 的 tile**（当前 `chunkLoaded` 对任意已加载区块触发，内圈 tile 会把 512 名额瞬间打满）+ `drainDirty` 后 `clear()`。

### B. L2 外径 < L3 内径的空洞

`LodLayer.java:54-56`：`radius = min(24, rd+2) × 32`；rd=12 → 448 格，而 L3 从 768 起 ⇒ 448–768 无层。
二选一：① L2 半径下限抬到 24 tile（768 格，口径单一，常驻增加）；② L3 `skipTiles` 改为 `min(16, L2 实际半径)`（不增常驻，但两层重叠区要处理 z-fight）。**需用户拍板。**

### C. 卸载不降级 LIVE

`LodTileFiller.java:131-134` `isCovered` 直接 `COVERED|FILLED` 不重读；`MapLodStore.java:109-111` 低源拒覆盖 ⇒ 卸载期间 `/setblock` 后 LOD 永远旧快照。
修：`MapLodStore.demoteLive(tx,tz)`（LIVE→NONE、version++）；`chunkUnloaded` 先降级再 `enqueueTile`；`isCovered` 短路条件加「无 LIVE」。

### D. 传送/换视距残留

`carveSeen`（`LodRuntime.java:557,573,578`）传送不清 → 回旧地宽限失效；`OuterLayer` 无 flush（`disposeAll:228-231` 只清 backend/gate）；`preheat` 的 `maxRing` 只在 epoch 变时重建（`:1090-1093`）→ 调大视距后永久停摆。
修：传送分支 `carveSeen.clear()` + `outer.flush()`；`preheat` 重建条件扩到 ctx/ctz/radius 变化。

### E. L3 淘汰键不全

`OuterLayer.java:206` 只取 `trackedFill`；L2 取 `tracked ∪ built ∪ failed`（`LodRuntime.java:911-913`）。
修：并集；`gate.forget`/`backend.dispose`/`records.remove` 成对。

### F. 真正的孤儿 tile / 记录泄漏（v2 原因写错）

`MapLodStore.column()` 只 `tiles.get`，不会新建；`interp` 只写本 tile（`LodTileFiller:155,235`）——**不存在跨 tile 新建邻居**。真实来源：
1. `applyCacheLoads` 写列时完全不建记录（`LodRuntime:1053-1083`）；
2. `reloadTile` 里 `gate.forget` → `LodRecord.forget` 清掉 fill/built，而扫描半径 `radiusTiles` < 淘汰半径 `radiusTiles+2`（`:909`）⇒ 落在 +2 环上的 tile 永久不可见；
3. `RecordStore.remove` 零调用（`:129-131`），记录只增。
修：写列路径统一「建记录」；把扫描半径与淘汰半径对齐（或让扫描覆盖 +2 环）；淘汰时 `removeTile` + `records.remove`（单主线程，无中间态观察者）。

### G. STEP 表从不清理

`LodGenQueue` 的 `STEP` 表 prune 不碰（`:434-477`），长跑泄漏；`desired` 用 ring（`:366`）而 `extract` 用 cheb（`:267-271`），refill 不常跑时走近重抽判据失效。修：prune 同步 `STEP`；统一 ring/cheb 口径。

### 验收
`VertDump` 不变；`FillerCheck` 180、`LodCacheCheck` 16、`PolicyCheck`、`LayerLayoutCheck`、`LayerSpecCheck` PASS；新增针对 A/F 的 scratch 用例（并发写入计数、+2 环可见性）。

---

## 2. 主线程预算（P1）

**前置阻塞项**：`LodRuntime.java:607` 环采样用 `MeshOptions.DEFAULT.cell()`（=1），而 `meshOptions()` 用 `store.cell()`（`:107`）——L3（cell=2）环高错一倍，墙高/边界缝必错。**先改成 `store.cell()`，否则所有 L3 改动都建立在错数据上。**

| # | 改动 | 行数 | 预期 |
|---|---|---|---|
| 2.1 | `evictBeyond` 每 4 tick 一次 + 复用成员容器（`clear()`+`addAll`） | ~6 | −0.2～0.4 ms/tick，去掉每 tick 4 个临时集合 |
| 2.2 | `OuterLayer` 淘汰不复制 `trackedTiles()`，直接遍历收集小 `ArrayList` 后删 | ~5 | −0.1～0.3 ms/tick |
| 2.3 | `refreshNearest` 4/5tick → 2/10tick（或只对 `!isCovered`） | ~3 | 站定重建 16/s → 4/s |
| 2.4 | L3 `build` 挪 `meshPool`（在 :607 修复之后；`snapshot`+`int[1156]` 已冻结；上传照 L2 `drainMeshResults`+版本比对） | ~30 | 去掉 tick 尾部 0.15–0.5 ms |
| 2.5 | L3 探针（每 200 tick 额外 `fillTile`+日志）挂 `debugHud` 后 | ~3 | 去掉 10 s 一次 1024 列尖峰 |

**否决 / 推迟**：
- `interpPasses` 收窄：现有 3 趟靠跨 tile 借读补齐边缘；收窄后邻 tile 写入不升本 tile version，`markNeighborTiles` 只排 `hasBuilt` 邻居，L3 又无 `refreshNearest` ⇒ 边缘洞长期不补。**否决，除非同时加「邻 tile 写完也标记未建邻接 tile」**。
- GEN1 step 1→2：`shift` 写死在 `dropChunkData:329-339`、`dataAt/cellKey:479-504`，改了要同步；且会降近景质量。**推迟到 P0 落地并实机确认后。**

---

## 3. 加层接口（P2）

- `List<LayerRuntime>` 取代单字段 `layer` + 独立 `OuterLayer`；每实例持 `LodLayer`+`RebuildGate`+`ColumnPipeline`+`GlRenderBackend`+游标+预算+HUD 快照。
- `LayerSpec` 增 `radiusTiles(rd)/innerTiles(rd)/fillBudget/buildBudget/uploadBudget/drainBudget`（不要把四种操作塞进一个 `budget()`）。
- **缓存分层必须与实例化一起做**：`LodCacheStore` 目前是 static 单例、`LOADED` 全局（`:110,220`），`applyCacheLoads` 恒写 L2 store（`:1073`）⇒ L3 接缓存即写错层。改为每层一个 store 实例；文件名 `L{layer}_{tx}_{tz}.bin`；`LodCache.decode` 校验 layer/cell（旧文件自然 miss，不必 FORMAT+1）；`TileSnapshot` 不加字段。
- `TileKey` 4 参统一：**读写同一 commit**。读点清单：`MapLodStore:56`、`Column:60`、`LodTileFiller:357`、`OuterLayer:81/167/209-210`、`LodRuntime:489/553/792/827-828/915-916/1094-1095`、`GlRenderBackend:305-307`、`LodCacheStore:220`，以及 `TileKey.tx()/tz()` 解码本身（4 参下会把 layer/cell 位一起解掉）。
- `GlRenderBackend` 补 `probeY` 与 `[minBlocks,maxBlocks]`；`RadialCull.MIN_CULL_DIST=8` 变参数（L4 tile=128 时会误剔）。
- **不改** `LayerLayout.DECLARED` 的 L3 end=2048：与 L4 start=2048 首尾相接是 `LayerLayoutCheck.chain()` 的断言，改成 1024 会 FAIL；且 1024 是数据硬上限（`LodGenQueue:49` clamp 72 区块=1152 格）。范围问题只记注释，等布局整体重排。

顺序：3a 只搬 L2（List 长度 1，行为逐字节不变）→ 3b L3 成第二实例、删 `OuterLayer` → 3c 加 L4 只改 `DECLARED/ACTIVE` + 配置。

---

## 4. 帧侧（P3，需实机；两项互斥）

- 4.1 multiDraw 合批（L2 759 + L3 251 段）：预估 1.1–2.3 ms/帧；`disableCull`/光照状态是自平衡的，不影响。需真机验 GL 调用与 Iris。
- 4.2 合成器 scissor：省 60–90% 的 118 MB/帧；但 scissor 是**全局单状态**，multiDraw 一次多段无法逐段设矩形（只能并集，收益归零）⇒ **与 4.1 二选一**。用完必须 `glDisable(GL_SCISSOR_TEST)`，否则会裁掉 `LodCompositor` 的全屏 pass。

**不做**：直接画进主 framebuffer（深度口径不同）、每帧重建整块 VBO、删 `lodTarget.clear`、把 `ranges` 的 HashMap 顺序当跨帧假设。

---

## 5. 实施顺序（v3）

0 → 1A（含「只入队外环」）→ 1C → 1E → **2 前置：`:607 → store.cell()`** → 2.4 → 1D → 2.1/2.2/2.3/2.5 → 1F → 1G → 1B（**待用户拍板**）→ 3a/3b → 3 其余 → 4.1（或 4.2，二选一，实机）。

回滚点：单 commit revert；整体回 `1.4.21 = 495fe90`。
