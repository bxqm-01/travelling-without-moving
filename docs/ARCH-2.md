# ARCH-2：结构重组、模块化与规范化（基线 1.5.84 / 80f40be）

> 历史快照：文件/行数为 2026-12-21 基线清点（61 个 Java 文件 / 11721 行）；1.6.0_Beta 当前 main 为 69 个 Java 文件，增加了 IrisCompat 等后续改动。

> 目标：在不改变画面、数据格式、渲染路径与外部行为的前提下，先把 1.5.84 的正确性/冗余问题修掉，
> 再把 61 个 Java 文件、约 11.7K 行代码按职责拆成可独立验证的模块，最后统一策略、常量、单位与线程契约。
> 渲染 pass、shader、深度合成公式、列格式、缓存格式、水汽公式在 S1–S5 中保持不变。

## 0. 基线（冻结）

- 版本：1.5.84-beta（`travelling_without_moving-1.5.84-beta.jar`，187488 B，SHA256 `C9A395F1070BC8C341C4EC8137FF9CC92AFFBFF87FC90C7EBFDDBE62D46D1BAF`）
- commit：`80f40be`（分支 `feature/mist`），tag `baseline-1.5.84`，备份 `baseline/travelling_without_moving-1.5.84-baseline.jar`
- 门禁：`build.ps1 -Check` 全过；`VertDump` = `17346 / f3dee3ac…`；`VertDumpL3` = `17382 / 27b5ac1b…`
- 部署：`<instance>\mods\`（只留一个 jar）
- 回退：复制 `baseline/` 下 jar 回 mods 并删除其它 `travelling_without_moving*.jar`

## 1. 当前复杂度画像（2026-12-21 清点）

- 61 个 Java 文件、11721 行；最大文件：
  - `render/LodRuntime.java` 1952 行：生命周期、tick 调度、L2 数据填充/构建/上传/淘汰/缓存预热/水汽更新/相机矩阵/雾/遮挡/HUD/GEN/ink 全部在内。
  - `render/OuterLayer.java` 892 行：L3–L7 另一套近似 fill/dirty/build/drain/evict/cache/reconcile/probe 逻辑。
  - `client/RegionSampler.java` 812、`client/LodGenQueue.java` 717、`render/GlRenderBackend.java` 677、`pipeline/ColumnPipeline.java` 550。
- 策略类碎片化：`LayerLayout / LayerPlan / LayerSpec / InkPolicy / HeatField / SettleCurve / TickQuota / WorkBudget / ViewRange / FogCurve / EvictRing / Reconciler / HudWindow / SwitchTable / Diag` 各自持有半径、配额、时间规则的一部分；参数单位混用 tiles/blocks/chunks/ticks。
- 状态分散：per-tile 生命周期分布在 `RecordStore(LodRecord)`、`MapLodStore`、`LodTileFiller`、`GlRenderBackend`、各层 dirty 队列、attempt/tracked 表。
- 线程契约靠约定：`LodGenQueue.reset()` 清普通 ArrayList、Region IO/服务端线程直接回调 `chunkLoaded`、部分字段非 volatile。
- 渲染器杂糅：`GlRenderBackend` 同时管槽池、overflow、上传、容量、统计、multiDraw、矩阵/uniform、雾、深度重映射、清理；`LodCompositor` 混合 FBO、深度 scratch、scissor、合成 shader；水汽 `MistField` + `MistTexture` 独立耦合。

## 2. 目标模块（逻辑分层，不强制一次性移动包）

```
bootstrap/  LodView、LodSystem、EventWiring、ShaderRegistration
source/     Live/Region/Gen 取数与缓存：RegionSampler、LodGenQueue、LodCacheStore、McColumnSupplier
domain/     纯逻辑与纯数据：TileKey、Column、TileSnapshot、State、RecordStore、
            LayerPlan/DemandPolicy、Reconciler、TileEvictor、Tuning、SwitchTable
pipeline/   唯一实现 LayerPump：dirty → fill → snapshot → mesh(worker) → upload(主线程) → evict
render/     VertexArena（槽池/upload/multiDraw）、ShaderPipeline（uniform/雾/深度）、
            LodRenderTargets（FBO/深度拷贝/scissor）、LodCompositor、MistRenderer、RadialCull
ui/         HudBuilder、HudPanel（只读统计、不产生副作用）
```

- `LayerPump` 由 L2 与 L3–L7 共用，差异只通过 `LayerSpec/LayerPolicy`（cell、skip、region-only、ink cap、budget）表达；
  不允许再出现“L2 写在 LodRuntime、外层写在 OuterLayer”的两套 fill/drain/build/evict。
- `LodRuntime` 只保留：上下文/level 生命周期、tick 顺序、事件转发、主线程命令队列 drain、渲染入口、总预算编排。
- 渲染器只碰 GL 与已上传数据，不读世界、不碰队列、不调玩家状态。

## 3. 线程契约（硬规则）

| 线程/执行域 | 允许做的事 | 禁止 |
|---|---|---|
| 客户端主线程 / 渲染线程 | 所有可变 per-tile 状态、队列 drain、所有 GL 调用、事件注册、缓存请求决策 | 在 worker 里改主线程状态 |
| mesh worker（`TWM-mesh*`） | 纯函数：只读不可变 `TileSnapshot` + 预采边界高度 → `Mesh` 字节 | 读 store/世界/Region/玩家/GL；回调进主线程 |
| IO worker（`TWM-region-io-*`、cache-io） | 只读写文件（持有各自锁）；结果入主线程命令队列 | 直接调用 `LodRuntime.chunkLoaded` 等主线程方法 |
| 服务端线程（`LodGenQueue`） | 请求/推进区块生成；结果入主线程命令队列 | 直接清客户端集合；无 epoch 守卫的回调 |

跨线程通道统一为 `CommandQueue`（无锁并发队列）：IO/服务端线程 `post(command)`，主线程在 tick 开头 drain；
组件不得再各自回调主线程字段。

## 4. 状态唯一属主

| 状态 | 属主 | 说明 |
|---|---|---|
| 每 tile 生命周期（state/dataVersion/built/failed/fillState/retryAt） | `RecordStore`（`LodRecord`） | 主线程唯一读写；层内按 key 索引 |
| 列数据（height/rgb/light/state） | `MapLodStore`（tier 守卫唯一写入口） | 外部不能直接改底层数组 |
| 缓存请求/命中/写回状态 | `LodCacheStore`（`CacheRequestTable`） | 磁盘编解码在 `LodCache` |
| GPU 顶点/槽位/绘制区间 | `render/VertexArena` + `ShaderPipeline` | 只在渲染线程 |
| 层配置（cell/start/end/skip/radius/cap） | `LayerPlan` + `DemandPolicy` | 单一来源，其他模块只读 |
| 数值常量/开关 | `Tuning` + `SwitchTable` | 字段名带单位后缀 |

## 5. 单位与命名规范

- 单位后缀强制：`Blocks`（方块格）、`Tiles`（层内 tile 数）、`Chunks`（区块）、`Ticks`（刻）。
  跨单位换算只允许在边界出现一次，函数名体现：如 `genChunksForDemand(int l2DemandTiles, int l3ActiveTiles)`。
- 配置唯一来源：`Tuning` 常量（原先散在各类的 `static final` 数值全部收口）；
  运行开关继续走 `SwitchTable`（属性名统一 `lodview.*`）。
- 日志统一前缀 `[TWM]`；HUD 行必须标清作用域：`[L2]`、`[L3..]`、`[all]`；
  `build/up/job/miss` 若为全局统计不能与 L2-only 的 `need/rec` 并排展示而不标注。
- HUD/诊断探针只读：不得在 HUD/探针里写 store、触发 fillTile、snapshot 全表。

## 6. 不变量（重构前后必须保持）

- I1 列编码 `height(40..63)|light(32..39)|rgb(0..23)` 不变，唯一入口 `core/Column`。
- I2 tier 守卫：LIVE>REGION>GEN2>GEN>INTERP，低等级不能覆盖高等级；`MapLodStore.apply` 唯一写入口。
- I3 `ColumnPipeline.build` 是纯函数；`VertDump/VertDumpL3` 哈希是几何回归门禁。
- I4 渲染深度合成链不变：LOD FBO → 原版深度拷贝/比较 → 合成；`setDefaultUniforms` 必须保留；
  GL 状态（depthMask/cull/blend/scissor/unpack/PBO）进入与退出对称恢复。
- I5 线程契约（§3）与状态属主（§4）不可破坏；跨线程只走命令队列。
- I6 缓存格式（`TWM1` FORMAT 2 LOGIC 3 cell 隔离）不变；缓存永不压过真值（priority<GEN 才回填）。
- I7 行为等价优先：S1–S5 只修正确性/冗余/结构，不改块/雾/shaders/深度公式与默认参数；
  任何实机可感的行为变化单独立项，经用户确认。
- I8 `SwitchTable` 里每个开关必须可检索（属性名 + F3 可见状态）；不允许新增隐藏的 `Boolean.getBoolean` 散点。

## 7. 分阶段实施与退出条件

- **S0**（已完成，`398e565`）：固化基线 tag `pre-reorg-1.5.84`/`baseline-1.5.84` + 备份 jar + 本文件 + `BASELINE.md` 追加。不改代码。
- **S1**（已完成，`c245877`）：正确性/冗余清理（小步提交）：
  1. `OuterLayer.drainDirty` 版本比较后再 `gate.forget/fillTile`（与 L2 一致）；
  2. `chunkUnloaded` 不再 demote 后无条件再 `chunkLoaded`；
  3. `LodGenQueue.reset()` 并发安全（客户端清集合改命令队列/由服务端线程自行 reset + epoch 守卫）；
  4. `chunkLoaded` 从 IO/服务端线程改为 `CommandQueue` 入主线程 drain；
  5. 外层 F3 探针/`l3 scan` 只读，不写 store、不调 fillTile（保留统计计数）；
  6. HUD 口径标注（全局 vs 仅 L2）；
  7. 每个改动：编译 + `-Check` + 门禁不变 + 单独 commit（不部署，或按批部署）。
- **S2**（已完成，`e7125e9`+`13b962e`）：渲染器拆分（行为等价）：`GlRenderBackend` → `VertexArena`（槽池/upload/multiDraw/统计）+ `TerrainUniforms`（uniform/雾/深度）+ 门面；`LodCompositor` 抽 `LodRenderTargets`（FBO/深度 scratch/拷贝/scissor）。验证：编译 + `-Check` + 代码路径对照 + 实机待用户。
- **S3**（部分完成，`9a8dde6` + 1.5.85）：新增 `DirtyQueue`、`TileBorders`、统一 `TileEvictor.Sink`；共享 `LayerPump` 收口 L2/外层的 worker/在途/结果队列/代次（`LodRuntime` 与 `OuterLayer` 各持一个实例）；窗口/scan/carve/预算策略仍分开。全量 `LayerPump` 合并「L2=配置、外层=策略」留待后续（不改行为优先）。
- **S4**（已完成，`3b53c38`）：策略/常量/单位收口：`Tuning`（数值唯一来源）、`MeshOptions.defaultFor(cell)`；删除重复公式/零调用方法；`TickQuota` 保留（每层配额规则）。
- **S5**（已完成，1.5.85）：死代码/过期小类清理（`LodGenQueue.enqueue` 等）、检查器与文档收尾、`docs/ARCH-2.md` 状态回写。
- **S6**（之后）：性能优化（MistField 增量/异步、GEN 节流、Region 缓存、FBO 清理）与 Iris 重做（按 `docs/IRIS-RETRO.md`）。

## 8. 审计来源

三路只读审计（调度/数据/渲染）结论与误报纠正记录见 `FIX-STATUS.md`、记忆决策 `0mxx83hd`；
S1 各条对应审计提出的 P0/确定性冗余，行为变化最小；每条改完必须回写本文件 §7 状态。
