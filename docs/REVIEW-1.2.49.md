# LodView 1.2.49 — 工程评审与修改建议

- 对象：`D:\deepseekH\lodview`，31 个 `.java` / 约 4300 行，HEAD `de583c6`，部署版本 1.2.49-beta
- 方法：**只读静态评审，未编译、未运行**
- 行号以本文写作时的工作区为准（1.2.49-beta）
- 对照基线：1.2.45（tag `baseline-1.2.45`，commit `fde4500`）

结论：**骨架 A−，实现纪律 B，卫生 C（总分 6.8/10）**。
该异步的已经异步了（mesh / cache / region 三条专用线程 + 异步区块生成），
不需要再加线程；瓶颈在渲染线程的 draw call 数与主线程每 tick 的分配。

**路线前提（2026-11-30 定）**：合批是**既定方向**，进度直接按"合批完成后"往下走，
本文后续所有条目（尤其是 §7 的数据结构与算法）都以合批后的形态评估，不再讨论"要不要合批"。
合批本身的步骤以 [`docs/BATCH-PLAN.md`](BATCH-PLAN.md) 为准——注意那份文档的阶段描述已部分过时，见 §7.3。

---

## 0. 改动守则（先立规矩，再列条目）

1. **三路一致**：LIVE / REGION / GEN 的产列规则必须同改，只改一路不算交付。
2. **真实数据优先**：任何改动不得让近似数据覆盖 LIVE/REGION。
3. **逻辑等价**：清理类改动不得改变行为；哪怕只有观感差异，也要单独成批。
4. **能跑就不动**：只在有明确收益（崩溃风险、可读性、每 tick 分配）时动。
5. 每批一个 commit，可 `git revert` 单独回退；批 2 之后每批打完测一版再进下一批。

---

## 1. 分层现状（作为改动的边界，不要破坏）

| 层 | 内容 | 纪律 |
|---|---|---|
| `core` | `LodStore` / `MeshBuilder` / `RenderBackend` / `ColumnSupplier` 接口 + `TileSnapshot` 不可变快照 | 接口 javadoc 里写了不变量 I1–I4 |
| `data` | `LodTileFiller`、`McColumnSupplier` | 只写 store，不碰 GL |
| `pipeline` | `ColumnPipeline`（纯函数，两遍法，确定性字节流） | 不读世界、不读文件 |
| `render` | `LodRuntime`（编排）、`GlRenderBackend`（GL）、`RadialCull` | GL 只在渲染线程 |
| `store` | `MapLodStore`、`LodCache`（编解码）、`LodCacheStore`（IO） | 版本号唯一真相源 |
| `client` | `LodSystem`（唯一装配点）、`LodGenQueue`、`RegionSampler` | 事件注册只在这里 |

**已具备的异步**（不要重复造）：
mesh 构建 `LodView-mesh`（`LodRuntime:100`）、缓存 IO `LodView-cache`（`LodCacheStore:37`）、
region IO `LodView-region-io`（`RegionSampler:51`）、区块生成 `CompletableFuture`（`LodGenQueue:159`）。

---

## 2. A 档 — 结构性问题（不建议现在动，记录在案）

| 编号 | 位置 | 现象 | 处理建议 |
|---|---|---|---|
| A1 | `LodRuntime`（889 行） | 上帝对象：tick 编排 + 渲染入口 + 相机矩阵 + HUD + 生命周期 | **不拆**。等下次要加功能时顺带抽 tick 流水线，单独重构不划算 |
| A2 | `LodGenQueue` / `RegionSampler` / `LodCacheStore` 全 static；`MeshOptions.LIGHT_BOOST`、`RadialCull.CULL_RADIAL` 为可变 static | 换存档靠人工清静态集合（注释里记过 A→B 串档 bug） | **不改**。改造成本高于收益；但**新增静态字段时必须提供 `reset()`** |
| A3 | `ColumnPipeline:148` 读 `static volatile MeshOptions.LIGHT_BOOST` | `MeshBuilder` 契约写的是纯函数，实际读全局可变值 | **建议做**（见批 4）：把 `lightBoost` 加成 `MeshOptions` 的字段，由 `LodRuntime` 每 tick 填入 |
| A4 | 线程归属只在注释里，代码无强制 | 仅 `GlRenderBackend:329 requireRenderThread` 一处守卫 | 可选：给 `MapLodStore` / `LodTileFiller` 加 `ThreadGuard` 断言（仅 debug 开启） |

---

## 3. B 档 — 死码与无效链路（批 1，零风险）

| 编号 | 位置 | 现象 | 改法 |
|---|---|---|---|
| B1 | `LodRuntime:708–715`、`788–802` | 两个 `refitFar` 重载，**均无调用方**（grep 确认） | 删除两个方法 |
| B2 | `LodRuntime:724–743` + 字段 `722 bobProbeCounter` | `probeBob` 无调用方 | 删除 |
| B3 | `LodRuntime:697–703` | 一段描述 `viewBobbing` 的 javadoc 悬空贴在 `refitFar` 上；`viewBobbing`（745）自己反而没有注释 | 把这段注释挪回 `viewBobbing` 上方，与 B1 一起处理 |
| B4 | `LodRuntime:218` `setDepthRemap(12000,0.05,12000,0.05)` | 源 far == 目标 far ⇒ `depthA=1, depthB=0`，整条深度重映射恒等（214 行注释已自认） | **保留，只补注释**「恒等占位」。删它要动 shader uniform 与 backend 字段，影响面不值 |
| B5 | `GlRenderBackend:295` `invalidate(...,version)` | 实现里完全忽略 `version`，直接 release；无调用方 | 从 `RenderBackend` 接口删除，或标 `@Deprecated` |
| B6 | `MapLodStore.stateCounts`、`RegionSampler.{cacheSize,missingCount,pendingCount,isAvailable,rawColumn}`、`RebuildGate.{builtCount,failedCount}`、`LodStats.missing`、`LodGenQueue.status`、`LodTileFiller.{isFilled,filledTiles}` | 全部无调用方（grep 确认） | 删除；若想留作诊断，标 `@VisibleForTesting` 并在文档注明 |
| B7 | `ColumnPipeline:149`、`TileSnapshot.stateAt` | `State.values()[...]` **每次调用都 clone 整个枚举数组**；pipeline 里是每列一次（1024×/tile） | 两处各加 `private static final State[] ALL = State.values();` 后改用它 |
| B8 | `RingWalker.advance()` | `perimeter` 赋值写了两遍；`if (ring <= maxRing && ring > 0)` 分支是死逻辑（上面一行已赋同样的值） | 删重复赋值与死分支 |
| B9 | `GlRenderBackend:3` 与 `:5` | `import java.nio.ByteBuffer;` 重复 | 删一个 |
| B10 | `LodRuntime:392–394` | 「1b) 复检」整段注释写了两遍 | 删一份 |
| B11 | `LodView:17`、`LodSystem:89/95/99/100` | 唯一使用 `System.out.println` 的 5 处（其余全 slf4j） | 改成 slf4j；`LodSystem` 加 `private static final Logger LOG` |
| B12 | `LodRuntime:285` `shutdown()`、`:745` `viewBobbing()` | 方法体第一条语句与 `{` 挤在同一行 | 格式清理 |
| B13 | `LodRuntime:488` 与 `:497` | `tickCounter` 在同一 tick 里各自 `++` 一次 ⇒ `expireMissing`（应 200 tick）与 5 秒日志（应 100 tick）**实际都按一半频率**在跑 | **不属零风险**，会改变频率 ⇒ 放到批 4（拆成 `expireTick` / `logTick`） |

---

## 4. C 档 — 注释与代码不一致（批 1，优先于 B 档任何一条）

> 这几条不修，下次读代码的人（包括我）会被注释骗；比死码更贵。

| 编号 | 位置 | 注释说 | 实际是 | 改法 |
|---|---|---|---|---|
| C1 | `LodRuntime:186` | 「AFTER_SKY：先开合成 pass…」 | 判定 `AFTER_SOLID_BLOCKS`（188 行） | 改注释 |
| C2 | `LodRuntime:52–69` 类 javadoc | 「默认不启用 USE_V2 / LodRenderer / FarTiers / enabled=false」 | 那些类 1.2.0 已删；`enabled = true`（82 行） | 重写为当前单路径描述 |
| C3 | `LodTileFiller:23–24` | 「补洞只用本 tile 本地数组，**不跨 tile 边界借邻居**」 | `158–165` 行**会**跨边界 `store.column()`（且这是刻意的：否则邻 tile 会把它当空洞画裙边） | 改注释，说明跨边界是为了边界一致 |
| C4 | `LodCacheStore:146` | 「已存在则不重写，省 IO」 | `147–165` 无任何存在性检查，每次都写 | **只改注释，不要加检查**——加检查会让变好的数据写不进缓存 |
| C5 | `LodGenQueue:335` | 「玩家当前视距（区块）+2」 | `336–342` 原样返回，没有 +2 | 改注释（+2 在调用方做） |

---

## 5. D 档 — 主线程每 tick 的隐形分配（批 2，行为等价）

> 前提：先确认 `LodTileFiller` / `RebuildGate` 只在客户端 tick 线程被访问（当前代码满足，但无线程断言）。
> 确认方式：给两处加临时 `assert RenderSystem.isOnRenderThread()` 跑 5 分钟，无异常再动。

| 编号 | 位置 | 现象 | 改法 |
|---|---|---|---|
| D1 | `LodRuntime:665–680` `evictBeyond` | 每 tick `new LinkedHashSet<>(filler.trackedTiles())` + `gate.builtKeys()`，两个都是 O(n) 拷贝（约 1000 项） | 让 filler / gate 各自提供 `evictBeyond(ctx, ctz, limit, callback)`，内部用 `Iterator.remove()` 原地淘汰。**零分配、零语义变化** |
| D2 | `LodRuntime:450–461` 边界环 | 每提交一个 tile，主线程 `store.column()` **1156 次**，每次 new 一个 `ColumnView`（8 提交/tick ≈ 9.2K 次/秒级分配） | 环里只要高度 ⇒ 给 `LodStore` 加 `int heightOrNone(int wx, int wz)`，不走 record；或让 `MapLodStore` 提供可复用槽。需改接口 + 全部实现 |
| D3 | `MapLodStore.stats()` | 遍历**全部** tile 并逐个加锁，HUD 每次刷新都走 | 维护 running `tiles/valid` 计数（`byState[]` 已是增量），`stats()` 只读快照 |
| D4 | `LodCacheStore:152` | `LodCache.encode(...)` 在**调用线程**（主线程）做，每 tick 最多 4 个 tile | 把 encode 挪进 `IO.execute` 里；`TileSnapshot` 是不可变输入，安全 |
| D5 | `MapLodStore.snapshot()` | 每次 clone 4 个数组（≈8KB/tile），在主线程 | 可选：挪进 mesh worker 的 `execute` 内（`store` 有 per-tile 锁），但**必须**先做 A4 的线程断言 |

D1/D2 预期效果：主线程每 tick 的分配量下降一个数量级，`F3` 的 GC 曲线（young gc 频率）应当可见下降。

---

## 6. 性能：要不要多线程（结论：不要新增线程）

**前提**：合批已是既定方向。合批把每帧 390 次 draw 压到 <20 之后，瓶颈会从 draw call 转移到
**顶点处理（GPU 侧）与主线程准备（CPU 侧）**——这也是 §7 里 S6 的收益必须重估的原因。

**已论证的三段成本：**

1. **渲染线程每帧**：约 390 次 `glDrawArrays` + 390 次 `RadialCull.culls`。
   GL 上下文单线程，**线程化无解**，唯一解是合批（390 → <20）。
2. **主线程每 tick**：8 个提交 ×（1156 次取列 + 8KB 快照 clone）。这是**分配与加锁**问题，不是核数问题。
3. **mesh worker**：单线程且大概率空转（`RebuildGate:15` 注释自己写了「worker 空转」）。

**因此优先级：**

| 顺序 | 事项 | 预期 | 风险 |
|---|---|---|---|
| ① | **合批**（390 → <20 draw） | 每帧主线程提交时间显著下降 | 中（已有一版 arena 骨架，`e9e6902` 曾经回滚过，需逐段验证） |
| ② | **worker 按空闲驱动**：每 tick 先 `drainMeshResults()`，再按 `min(预算, MAX_INFLIGHT − building.size())` 提交，而不是固定 8 | 走近新区域时不排队、不卡顿 | 低 |
| ③ | D 档四项（去分配） | GC 压力下降 | 低（行为等价） |
| ④ | prep 分流（LIVE 留主线程，REGION/GEN 列挪 worker） | 中等 | **高**（需严格区分数据来源，LIVE 读 `ClientLevel` 必须主线程） |

**明确不做：**

- mesh 构建多核并行 —— 每 tile 都要读 34×34 邻域，跨 tile 边界必须逐位一致；为并行切边界环会把这个不变量变成「依赖线程调度的运气」。
- 任何读 `ClientLevel` / `ClientChunkCache` 的工作移出主线程 —— 属于「平时没事、偶尔崩一次、崩了难复现」。
- 给缓存/region 再加线程 —— region 已有 LRU 24576 与专用 IO 线程，当前不是瓶颈。

**什么时候才真需要加线程（判据，三条里满足两条再说）：**
`spark` 主线程 LodView 占比 >15%、 worker 占用率 >30%、 合批后每帧上传耗时仍 >15%。

---

## 7. 数据结构与算法（2026-11-30 追加，按"合批已完成"评估）

> 本节回答"数据结构与算法上还需要优化吗"。S 编号与 §3 的 B、§5 的 D 平级，互不重叠。
> 判据沿用 §0：逻辑等价、每批一个 commit、能跑就不动。

### 7.1 值得做

| 编号 | 类别 | 位置 | 问题 | 收益 | 风险 |
|---|---|---|---|---|---|
| S1 | 算法 | `RadialCull.culls` | 每个 tile 都重算 `atan`/`toDegrees`/`cos(limit)` 与前向向量模长（`sqrt`），而这些量**一帧内恒定** | 933 次/帧 → 1 次，省约 900 次三角+开方 | 零 |
| S2 | 数据结构 | `MapLodStore`、`GlRenderBackend.ranges/copies/versions`、`RebuildGate.built/failed`、`LodTileFiller.tileState` | 全是 `HashMap<Long,X>`，`get(long)` 每次 `Long.valueOf` 装箱；超出 -128..127 缓存即分配（draw 每帧 933 次、`fillTile` 每 tile 1024 次） | 零装箱、更紧凑 | 零（遍历顺序变化，现有用法不依赖顺序） |
| S3 | 数据结构 | `LodTileFiller.fillTile`、`LodRuntime.applyCacheLoads` | 逐列 `store.setColumn` ⇒ 每 tile **1024 次 synchronized** + 1024 次版本判断 | 加 `setColumns(...)` 批量写：一次锁、一次版本计算 | 低（要改 store 接口） |
| S4 | 算法 | `LodTileFiller` 插值 | 每遍都扫全部 1024 列，填满的 tile 也照扫 | 先收集洞索引，后续只走洞；填满 tile 从 3×1024 → 0 | 零 |
| S5 | 数据结构 | `GlRenderBackend.copies` | 每 tile 常驻一份 `ByteBuffer` 副本（注释自述 ≈24KB×933 ≈22MB），唯一用途是扩容时 compact | 固定槽位 arena：不需要 copies、不需要 compact、增删 O(1) | 中（动 backend，建议与合批一起决定） |
| S6 | 算法 | `RadialCull` 的 85° 径向剔除 | 过保守：fov 70° 时 `limit≈72°`，仍会画侧面一大片 | 每 tile AABB + 4 平面真剔除 | 中（写路径要维护包围盒；**合批后收益需重估**） |
| S7 | 算法/功能 | `ColumnPipeline`（cell 固定 1） | 外圈 tile 只占屏幕几像素却全精度 | 远层 cell=2/4，顶点降 4–16 倍 | 高（粗-细接缝缝合，属功能开发） |

### 7.2 不做

- **`RegionSampler.CACHE` 压缩**（24576 × `long[256]` ≈50MB → 6B/列省 12MB）：IO 线程不是瓶颈，为省而省。
- **`LodGenQueue` 的 PENDING 排序换环形桶**：n ≤ 8192、每 128 次才排一次，可忽略。
- **`RegionSampler` 的 LRU 分片**：没有 profiling 指向它。
- **顶点 16B → 8B**（短整型局部坐标 + 原点 uniform）：现在不缺带宽，纯复杂度。
- **mesh 流式输出**：两遍法精确分配反而是优点。

### 7.3 与合批的关系（重要）

- **S1 / S2 / S3 / S4 与合批互不影响**，可以先做；其中 S2、S3 还能直接减少合批后每帧的 CPU 侧开销。
- **S5 必须和合批一起决定**：合批本来就要重排 arena；若选固定槽位，`copies` 与 `ranges` 里的 `int[]` 可以一起消失。
- **S6 的收益在合批后会被重估**：draw call 少了以后，剔除省下的是**顶点处理（GPU 侧）**，不再是 CPU 提交。
- **`docs/BATCH-PLAN.md` 的阶段描述已过时**：该文档写着"未实施 / 为什么现在不做"，但 HEAD 的 `GlRenderBackend` 已经是
  **单 arena VBO + 逐 tile `glDrawArrays`**（= 步骤 A），并且 `fde4500` 修过 `setDefaultUniforms`（黑屏根因）。
  **待做的是步骤 B（`glMultiDrawArrays`）**，以及 Iris 是否拦截 multiDraw 的实机确认。下次动合批前先把那份文档按实况改一遍。

---

## 8. 执行批次（建议顺序，每批一个 commit）

### 批 1 — 零风险：死码 + 注释 + 纯计算优化（不动任何执行路径与绘制结果）
B1–B3、B5–B12、C1–C5、**S1**、**S4**。
- 验证：`build.ps1` 编译通过；jar 体积应变小；进游戏 32 视距跑 2 分钟，远景画面**逐像素不变**（截图对比）；F12 HUD 数字与改前一致。
- 回滚：`git revert` 单个 commit。
- 说明：S1 只影响每帧常量怎么算，S4 只影响"扫了但没写"的次数，两者都不改字节流，所以和 B/C 档同批安全。

### 批 2 — 行为等价：数据结构 + 热路径去分配
D1–D4、**S2**、**S3**（先在主线程侧加断言确认线程归属）。
- 验证：F12 HUD 的 `tiles/vbo/rebuilt` 与改前一致；`spark` 对比主线程占比与 GC 次数；远景画面截图不变。
- 风险：D2 与 S3 都要改 `LodStore` 接口，实现方（`MapLodStore`、测试桩）同步改；S2 换 fastutil 后注意不要引入依赖顺序的用法。

### 批 3 — 合批（既定方向，= `BATCH-PLAN.md` 步骤 B）
- 先按 §7.3 把 `BATCH-PLAN.md` 更新到实况，再做 multiDraw；**S5（copies / 固定槽位 arena）在这一批一起定**。
- 验证：`BATCH-PLAN.md` 的实机检查表 + `F3` 的 draw call 数（390 → <20）+ 开 Iris 时画面正常。
- 这批**必须单独实机验证**，不能和批 1/2 混在一个 commit 里。

### 批 4 — 小改行为：需点头
- **`tickCounter` 拆分**（B13）：拆成 `expireTick` / `logTick`，两者频率翻倍——属于修 bug，但 `MISSING` 重探测次数与日志量会随之变化。
- **`LIGHT_BOOST` 入参化**（A3）：`MeshOptions` 加字段，`ColumnPipeline` 恢复纯函数。F6 循环仍可用。

### 批 5 — 功能级（合批验证之后）
- **S6** 每 tile AABB + 真视锥剔除（先测合批后 GPU 侧是否仍是瓶颈，再决定做不做）。
- **S7** 远层 cell=2/4 降采样（需要粗-细接缝缝合，属新功能，按"先调舒服再做下一层"排最后）。

### 批 6 — 结构性：暂不做
抽 tick 流水线、消静态、注入 Context。

---

## 9. 附：待确认（动手前必须回答）

1. **线程归属**：`LodTileFiller` 与 `RebuildGate` 是否只在客户端 tick 线程访问？D1 依赖这一点（否则要换 `ConcurrentHashMap` + 快照）。
2. **shader 是否强依赖** `DepthA` / `DepthB` uniform？若强依赖，B4 只能补注释，不能删。
3. **合批的切分维度**：按空间相邻（tile 排序后连续打包）还是按状态（同状态同批次）？前者利于视锥剔除，后者利于 uniform 复用——建议前者，先做一版测 draw call 数。
4. **合批后瓶颈落在哪**：决定 S6/S7 做不做——看 `spark` 里 LodView 的 CPU 占比与 GPU 侧耗时，而不是看 fps。

---

## 10. 一句话总结

分层的骨架是对的（接口写纪律、快照隔线程、版本号做真相源），
问题全在表皮：一个上帝对象、一片全局静态、几段撒谎的注释、几条恒等链路。
**按批 1 → 批 2 → 批 3（合批）走，不动架构就能拿回可读性、一部分帧时间，以及合批后继续往下的基础。**
