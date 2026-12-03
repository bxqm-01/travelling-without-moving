# PLAN 1.4.11 — 正确性、可观测性与收敛（v2，经审计修正）

审计代理：`c07eb051`。本版修正了 v1 的 3 处自相矛盾与 6 处事实错误（依据见各步“审计更正”）。

## 0. 不变量（修订）

- I1 几何：`scratch/VertDump` 必须恒为 `verts=17346 sha=ec205625…`；注意它只覆盖 `MeshOptions.DEFAULT`，对 L3/L4 不是护栏。
- I2 分层：S1–S3 不改绘制；S4 只改淘汰/覆盖判据，不改 `drawVisible`；S6/S7 才碰渲染。
- I3 每步编译 + 检查 + 单独 commit + 部署 + 读数口径。
- I4 删除必须带 `reason`：`TileEvictor.Sink` 增加枚举（`CARVE/COVERED/OUTSIDE/TELEPORT/FAILED/CACHE`），`removeTile` 只允许 Evictor 调用。

## X 前置（先做，否则后面基线是脏的）

**X1 TileKey 解码访问器**：`TileKey` 增加 `tx(long)/tz(long)/layer(long)/cell(long)`，把 5 处手写解码（`LodRuntime.java:785/849/1028`、`OuterLayer.java:93`、`GlRenderBackend.java:305`）改调它。**编码不动**，两参 `of` 暂留。验收：`VertDump` 不变、grep 无 tile 语境 `>> 32`。
**X2 RegionSampler 维度目录**：`:135` 只 `resolve("region")`，下界/末地读主世界 mca；改为按 `level.dimension()` 取目录；同批修 `reset()` 的 `regionDir` 竞态（`:70-79` 与 `:369→:258` 的假 MISSING）。
**X3 HUD `miss=`**：`LodRecord` 增加 `columnsWithData`(short)，`fillTile` 结束时统计“state != NONE 的列数”（**不是** `written`——`written` 只统计值变化的列，`MapLodStore:113` 同值返回 false）。HUD 显示缺列 tile 数。

## S1 补洞语义（修订）

- `COMPLETE` = `columnsWithData == 1024`；`fillTile` 不再以 `written>0` 标 FILLED（真实位置是 `LodTileFiller.java:242-243`）。
- `SETTLED`：连续 8 次 `columnsWithData` 不增才落定，等事件唤醒；不能用 `written==0`（同值也会 0）。
- `isCovered` **不改**成“store 有 1024 列”——会永久挡住 GEN/INTERP 被 REGION/LIVE 覆盖（`MapLodStore.java:181-189`）。
- 改法：`ChunkEvent.Unload` 时把包含该区块的 tile 清 `COVERED` 位，并 `retryAt` 唤醒。

验收：站定 180s `miss=` 归零（60s 不现实：预算 6/tick、2401 tile）。

## S2 调度（修订）

- **不删** `fillSome`/`refreshNearest`（`OuterLayer.java:122` 依赖；region 读是懒请求，没有先 `fillTile` 就永无事件 → 1 Hz 看门狗是主路径，不是补充）。
- 改为：事件入队（区块/方块/region/相机）+ 现有 `fillSome` 降为 1 Hz 发现扫描（预算不变）。
- 方块事件限流 100ms、仅 256 格内。

## S3 键与缓存（拆分，降风险）

- 3a（可立即）：X1 已把解码收口；**不删**两参编码（删了会静默错位：5 处解码点若漏改，剔除中心算错、整片消失）。
- 3b（依赖 S7 的 CellSpec）：编码升为 `layer|cell|tx|tz`，需要 `MapLodStore` 持有 CellSpec（现在只拿 cell，`MapLodStore.java:55-57`）。
- 3c 缓存：**不迁 `saves/`**（身份含绝对路径、多人无单机 server）。改为实例目录 + `world.meta`（seed+维度），保留按 serverHash；`TRIED` 改为确认缺文件后才置位。
- 3d 命名：日志前缀 `[TWM]`、logger `TWM`、目录 `twm-cache/`、lang `key.twm.*`；modid/包名不动。

## S4 Coverage（修订）

- `drawVisible` **保持方形挖空**（改圆会重开 V1 弧缝；V1 已用 CoverageCheck 证明双弃列 0）。
- 只统一 `evictable`（方形洞 + 圆 + 2）与 `coveredByInner`（只给 L3）。
- 验收：`LayerCoverCheck` 加对角用例。

## S5 L3 收尾（修订）

- “L3 区 L2 不画”目前是 **no-op**：L2 半径 24 tile=768，L3 起点 768，不重叠；删除该条。
- 真问题是 `OuterLayer` 实为 768–1024，而 `LayerLayout.DECLARED` 写 768–2048 → 统一为 1024。
- L3 缓存是**新功能**：`LodCache` 头加层号与 cell，文件名带 `L{layer}`；不能按现名 `tx_tz`（会撞名）。
- 传送：>64 tile 时 L2/L3 store/VBO/队列一起清。

## S6 自适应遮挡（重写，不是移植）

- stash 里没有 `HorizonCull`（只有 `Mesh.topY` + draw skip）；需**新写**。
- 查询必须在渲染阶段发（`LodCompositor` 的 pass 内），不能在 tick 里发；异步读回下一帧用。
- Iris 无依赖声明 → 只能能力探测，失败 `cal=off`。
- 低眼位偏置 + `visible` 置信度按 v1 设计保留。

## S7 性能（降级为“先验后做”）

- 与 `PLAN-1.4.0.md:43`“不做 multiDraw（不可离线验证）”冲突 → 先改计划文档再动手。
- macOS 最高 GL4.1：走 `ARB_multi_draw_indirect` 或直接跳过。
- 前置：`GlRenderBackend.java:412` 与 `:430` 的 `range[2]` 语义不一致先修。
- L4+：`LodRuntime.java:581` 写死 `MeshOptions.DEFAULT.cell()`，不接线会体积 ×16。

## S8 审计遗留（修订）

- `reset` 真 bug 是 `regionDir` 置空竞态（已并入 X2）。
- 维度目录 → X2（前置）。
- gen 半径 64 是回归（`LodRuntime.java:215` vs `LodGenQueue.java:45=24`）→ 回 32（与 `McColumnSupplier.java:36` 同源）。
- `TILE_PROBE_Y=80` 在 `GlRenderBackend.java:51`，不是 L3 剔除中心。
- HUD 每帧 `stats()` 加锁（`MapLodStore.java:203-216`）→ 用 S1 的快照。

## S9 clipmap

暂缓；与“不做四叉树”一致但缺少扩层落地形态，先不做。

## 明确不做

不改 modid/包名；不引新依赖；不做四叉树；不删轮询；S1–S3 不碰绘制；S4 不改 `drawVisible`。

## 开工顺序

X1 → X2 → X3 → S1 → S2 → S4 → S3c/3d → S5 → S6 → S7 → S8 余项。
