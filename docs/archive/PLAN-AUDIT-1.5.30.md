# 审计修复计划（1.5.30 起）— v2（批判性复核后修订）

状态：**v2 已批准；批次 1（T1–T17）已实现并部署 1.5.30-beta；1.5.31 移除 F6/F7/F12 按键与 lightBoost、遮挡常开、F3 驱动诊断；批次 2 U1–U9 已实现并部署（1.5.32–1.5.40-beta，待实机验证），批次 3 V1–V4 已出设计（docs/DESIGN-BATCH3.md，未动行为，待实机前推进）；U10 为观察项（等 L3/L4 边界缝实机确认后再立项）**。
基线：`6961b41`，部署 `travelling_without_moving-1.5.29-beta.jar`（142436 B）。

## 0. 当前逻辑链与时序（复核依据）

### 0.1 每 tick（客户端线程，LodRuntime.tick）

1. 建 `WorkBudget(fill=FILL_BUDGET_TILES+2, build=spec.budget(8), upload=2MB)`；算 `ctx/ctz`、`centerTile`；`setViewYaw`。
2. 传送跳变 >64 tile → `hardReset()`（清 DIRTY/QUEUED/carveSeen/building/meshResults/uploadFailLogged；`backend.disposeAll`；`store.clear`；`gate.clear`；`stack.resetAll`；重置预热/refreshRing）。
3. 诊断：`reconcileStats`（每20t，扫期望域，仅RECONCILE_ACT时动作）/ `demandStats`（每600t全圆扫）/ `occlusionStats`（每60t或移动>16或地形脏≥10t：**重建 occTans 给绘制用** + F3时再跑 per-tile 统计）。
4. `drainMeshResults`：取 worker 结果 → 上传（先 `budget.takeUpload`，**先扣预算后校验版本**）→ `gate.markBuilt` → 最多4个 `submitSave`（每次 `store.snapshot`）。
5. `LodCacheStore.ensureWorld` → `applyCacheLoads`（≤4）→ `preheatCache`（≤12 请求，LOADED≥256 暂停）。
6. L2 `fillSome`（`takeFill(budget-2)`，`innerTiles=max(1,rd/2)` 圆形跳过）→ `Diag`。
7. 每5t `refreshNearest`（4块 `reloadTile` + 无条件 `markNeighborTiles`）。
8. `drainDirtyTiles`（≤6 `reloadTile`，**不**标邻居）。
9. L2 重建提交：RingWalker ≤512 候选；内圈 carve（carveSeen 40t 宽限，`gate.hasBuilt` 才 `TileEvictor.evict`，`requestLoad`）；`version<0` 清旧网格/请求缓存；`gate.stale`；`building.add`；`budget.takeBuild`；`snapshot`；34×34 ringH；`meshPool.execute(build → meshResults.add)`；条件 `budget.buildRemaining() > buildReserve(1)`。
10. `evictBeyond`（隔tick；并集 `trackedTiles∪builtKeys∪failedKeys∪store.addTileKeys`；越界 `radius+2`；≤256 远优先；`TileEvictor.evict` 四清）。
11. `stack.tick`：每外层 `drainDirty → drainResults → reconcileStats(每20t) → repairDirty → coverPct(每200t)/半径增长 → fillSome(takeFill(2)) → 构建循环(每层 built<1, takeBuild(1)) → 淘汰(并集, 无L2邻居标记)`。
12. `hudStats`（每10t `store.stats()`）；`expireMissing`（每200t）；日志（含两次 `store.stats()`/mem 日志）；F3时 `logHoles`。

### 0.2 线程与队列

- worker：L2 `meshPool`；外层每层 `buildPool`，只读 snapshot/ringH/options → `results`。
- `RegionSampler` IO 线程回调 `chunkLoaded` → `enqueueTile`（L2 tile）+ `stack.onChunkLoaded`；同时置 `occTableDirty`。
- `LodCacheStore` IO → `LOADED` 队列；客户端 tick `applyCacheLoads` 消费。
- `LodGenQueue` 服务器线程 `extract` → `LodRuntime.chunkLoaded`；future 回调线程在 `whenComplete` 里会调 `sort`。
- 渲染（AFTER_SOLID_BLOCKS）：`LodCompositor.beginIfNeeded` → 算矩阵 → `backend.draw`（视锥+occHidden 用 `occTans`）→ `stack.draw` → 结束 pass；AFTER_CUTOUT_BLOCKS 合成。

### 0.3 复核发现的要点（修订依据）

- **T3**：`fillTile` 的 `after>0 && after==before && written==0` 分支**也会**标 FILLED（`LodTileFiller.java:247-249`），所以部分填充稳定后即被永久跳过。仅把 `fillSome` 的 `written>0→FILLED` 改掉不够；`fillTile` 那支必须一起改。改后所有 FILLED 消费者（Reconciler 的 FILL、`trackedTiles`、`isFilled`）语义由“试过”变成“满 1024”，需同步检查 Reconciler 与检查器。
- **T4**：`drainMeshResults` 在下发上传前 `takeUpload` 已扣预算（`LodRuntime.java:1056-1062`）；失败目前只是不 `markBuilt`，扫描会每 tick 重新提交同版本（无限重建）。修法二选一：① `retryAt=now+40` 退避 + submit 扫描尊重 `retryAt` + 数据变化清 `retryAt`；② 直接 `gate.markFailed(key, version)`（与 L3 一致，数据变化才重试）。推荐②更简单、与 L3 同语义；如需“瞬时失败可自愈”再加退避重试。
- **T5**：`OuterLayer.buildOne` 的 lambda 无 try/catch，异常后 `results.add` 不执行，`building` 永久占 key（`OuterLayer.java:475-480`）。改法：worker 内 catch `Throwable`，仍投递 `BuildResult(mesh=null)`；`drainResults` 对 null 走 `markFailed + building.remove + 日志一次`；淘汰时同时 `building.remove(key)`。
- **T6**：`MeshResult` 无 epoch；`hardReset` 清队列但 running worker 会回来投递旧世界结果，若 key/version 恰好相同会误上传。加 epoch 后 drain 必须先判 epoch：**不符只丢弃、不动 `building`**（否则会误删同 key 的新构建标记）。
- **T8**：`markNeighborTiles` 目前只在 `refreshNearest`（5t）调用且无条件；`reloadTile` 已返回是否变化（内部比较 version）。改法：让 `reloadTile` 返回 boolean（version 变化），并在 `reloadTile` 内统一做 `gate.forget + markNeighborTiles`（仅变化时），`refreshNearest`/`drainDirtyTiles` 共用；未变化不排邻居，天然无乒乓。副作用：dirty 路径（区块到达/编辑/缓存回写）也会更新邻居墙——这是修既有缺口。另发现 **OuterLayer 完全没有邻居标记/重排**（与 L2 的 markNeighborTiles 不对应），L3+ 边界墙在邻 tile 后填时可能留旧裙边；列为后续项，不在本批加（会增队列）。
- **T9**：`occlusionStats` 里**扇区表重建（lines 640-676）是绘制依赖**（`occHidden` 用 `occTans`），不能按 debugHud 门控；真正可门控的只有 678-710 的 per-tile 统计（已受 F3 判断）以及 `demandStats`、`reconcileStats`（当 `RECONCILE_ACT` 关闭时）、`hudStats`、日志里的重复 `store.stats()`。
- **T10**：`ColumnPipeline.wallBottom` 只在邻居索引 `nx/nz` 越出 `[0,31]` 时读 `borders.heightAt`（`ColumnPipeline.java:483-492`），内部邻居走本地 `states/heights`。所以 34×34 内圈 1024 格从不读取，只填 132 格外边安全；仍加 `BorderCheck` 与 VertDump 双证，`Diag.borders` 按 132 计。
- **T12**：`applyCacheLoads`（`LodRuntime.java:1504-1507`）与 `OuterLayer.applyCache`（`:532-535`）用 `cur.present()` 短路，INTERP 会挡住缓存 GEN。改成仅 `cur.priority >= State.priority(State.GEN)` 才跳过（同优先级 GEN 保持“本局新 GEN 优先”，INTERP 被缓存真实值覆盖）。副作用：写回后 version 变化 → 触发重建/上传短时增加，属预期。
- **T13**：`RecordStore.setRetryAt` 可创建只有 `retryAt` 的孤儿记录；淘汰并集不含它。加 `orphanRetryKeys()` 并入两处淘汰（或直接把 retryAt 记录纳入 `trackedTiles`）。注意：半径内不删，半径外删除后下次 fill 重新建。
- **T14-T17**：`skipChunks()` 在 refillBand 内层循环（`:378`）读客户端设置，移到循环外一次取；`sort` 比较器每比较一次算 sqrt/sin/cos + 读 volatile yaw（`:420-464`），排序前快照 yaw、预计算权重数组（tie 顺序需与现比较器一致）；`whenComplete` 在 IO 完成线程直接 `sort`（`:200-202`）与服务器线程 `PENDING.remove(0)` 并发，改回调只置 `volatile needSort`，服务器 tick 开头排序；`sort` 早退只看 `PENDING.size()`（`:421`）会跳过 OUTER，拆开判；重抽路径（`:383-393`）清了 STEP 未写回新值、SEEN 留着 → 加回 desired/清 SEEN。

## 1. 总原则

1. **单写者**：源码改动由我落盘；子代理只读复核、跑门禁，或独立新增纯类 + 检查器（新文件不冲突）。
2. **一项一提交**，版本 +0.0.1，不混多项。
3. **门禁**：`build.ps1 -Check`（19 项全 PASS）；不改几何/编码项 `VertDump`/`VertDumpL3` 逐位一致；新纯逻辑加 `scratch/*Check`；GL/渲染/画面改动需实机 → 到点即停。
4. **回退**：开跑前打 tag `audit-baseline-1.5.29` + 备份 1.5.29 jar。
5. **实机停机点**：每批部署后列 F3 观察点等用户读数。

## 2. 批次 1（正确性 + 低风险性能，可离线验证）

### 2.1 P0

| ID | 问题 | 改法 | 验证 |
|---|---|---|---|
| T1 | `fail()`→`shutdown()` 把 `lastLevel` 置 null，同世界每 tick 重建 | `shutdown()` 不再清 `lastLevel`；失败后仅 `mc.level` 引用变化才恢复 `enabled`；日志只一次 | 编译+复核（`onClientTick` 状态机推演） |
| T2 | `compact()` 中途异常不回滚 range 偏移 | 拷贝时只写临时偏移数组，全部成功后再提交 `range[0]/[2]`；失败保留旧 vbo/ranges | `scratch/CompactPlanCheck` + 编译 |
| T3 | 部分填充被永久当完成（两处：`fillTile` 静默支 + `fillSome` written>0） | `fillTile` 仅 `columnsWithData==1024` 标 FILLED；部分填充设长退避 `PARTIAL_RETRY_TICKS`（建议 200）不标 FILLED；`fillSome` 按 `store.columnsWithData(tx,tz)>=1024` 判完成，部分填充仍计 produced 但设退避；`reloadTile` 事件路径仍先 forget 立即重读 | `FillerCheck` 扩充：半满不标 FILLED、退避后重试、满 1024 才 FILLED、部分写入不永久跳过；`ReconcilerCheck` 复核语义 |

### 2.2 P1（正确性/泄漏）

| ID | 问题 | 改法 | 验证 |
|---|---|---|---|
| T4 | L2 上传失败无限重建；版本校验前扣上传预算 | 先判 `store.version==r.version` 再 `takeUpload`；失败 `gate.markFailed(key,version)`（或 retryAt 退避，见 §0.3）+ 日志一次；`building.remove` 在确认阶段处理 | 编译+复核 |
| T5 | 外层 buildPool 异常使 `building` 永久卡死 | worker 内 catch Throwable 投递 `mesh=null` 结果；drain 对 null `markFailed` + 清 `building`；淘汰/reset 也清 `building` 对应 key | 编译+复核 |
| T6 | L2 MeshResult 缺 epoch | `MeshResult` 加 epoch；hardReset/shutdown 自增；drain 先判 epoch，不符丢弃且**不动 building**；`hardReset` 清 building | 编译+复核 |
| T7 | 缓存 TRIED 逻辑（见代码） | 解码失败移除 `REQUESTED`，不 `TRIED`（防坏文件每 tick 重读；文件被重写后 `submitSave` 会 `TRIED.remove`）；`IOException` 移除 REQUESTED 且有限次重试（失败计数到 2 后保留 TRIED）；`shutdown()` 调 `LodCacheStore.reset()`，`reset()` 递增 EPOCH 清 world/dir/队列 | `LodCacheCheck` 扩 4 路径 |
| T8 | refreshNearest 无条件重读+排邻居；dirty 不标邻居 | `reloadTile` 返回 changed；changed 时 `gate.forget + markNeighborTiles`，所有调用方共用；refreshNearest 删除其无条件标记 | 编译+复核+`FillerCheck`；VertDump 不变 |
| T9 | 诊断常开（只门控纯诊断部分） | `demandStats` 仅 debugHud；`reconcileStats` 仅 `debugHud \|\| RECONCILE_ACT`；`hudStats` 仅 debugHud/ F3 开时刷新；日志去掉重复 `store.stats()`；**不动 occTans 表重建与 678-710 已有 F3 判断** | 编译；`ReconcilerCheck` 不变 |
| T10 | 边界环 34×34 只读 132 | 内圈跳过采样默认 `BorderHeights.NONE`，只填外边 132；`Diag.borders` 计 132 | VertDump/VertDumpL3 逐位一致 + `BorderCheck`（随机快照/洞与管线逐字节对比） |
| T11 | 外层写死 `DEFAULT_LIGHT_BOOST` | `LodRuntime.lightBoost()` 静态 getter；外层 options 用它；F6 已清外层 gate（现有 `cycleLightBoost` 调 `stack.clearBuilt`） | 编译+复核 |
| T12 | 缓存被 INTERP/GEN 短路 | `present()` 改 `priority(cur.state()) >= priority(GEN)` 跳过（两处同改） | `StoreTierCheck` + `LodCacheCheck` |
| T13 | `retryAt` 孤儿记录只增 | `RecordStore.orphanRetryKeys()` 并入 L2/外层淘汰并集 | `scratch/RecordOrphanCheck` |

### 2.3 P1（GEN 队列低风险）

| ID | 改法 |
|---|---|
| T14 | `skipChunks()` 提出 refillBand 循环外，一次取 |
| T15 | 排序前快照 yaw/预计算权重，保持同权重稳定序 |
| T16 | `whenComplete` 只置 `needSort`，服务器 tick 开头排序 |
| T17 | PENDING/OUTER 分别判是否排序；重抽路径 `STEP.put(key, desired)` / `SEEN` 处理 |

### 2.4 推荐落地顺序与 T8 防乒乓

1. 不改变外部可见行为的纯正确性/低风险组（T1、T2、T5、T6、T7、T10、T11、T12、T13）。
2. T9 诊断门控（只影响 HUD/日志/后台统计，不影响画面）。
3. T4 上传失败（语义二选一，按 §6 拍板）。
4. T8 邻居统一：`reloadTile` 返回 changed；只有 `changed==true` 才对已建邻居 `markNeighborTiles`；`QUEUED` 去重 + drain ≤6 天然限流；**要防 1.2.26 的 A↔B 乒乓**，验收时在稳定世界等 `rec=0/0/0`、`[work] build` 回落、`stale` 归零；若仍复发，退化为只对“数据到达类事件”（chunkLoaded/blockChanged/cache 回写）排邻居，周期复检不排。
5. T3 完成判定（语义变化最大，单独一版）：`fillTile` 只有 `columnsWithData==1024` 才 FILLED，部分填充设 `PARTIAL_RETRY_TICKS`（建议 200）并记 `retryAt`；`fillSome` 不再以 `written>0` 完成；`FillerCheck` 加“半满不标 FILLED / 满 1024 / 部分填充退避后重试 / 零写入 60t”用例，`ReconcilerCheck` 复核 FILL 语义不变（data>=0 的 tile 不会发 FILL）。
6. T14–T17 GEN 队列（并发/调度行为变化，单独一版）：全部纯逻辑可离线检查，部署后看 `gen queue` 与 `l3/l4 fill=`、无卡顿。

### 2.5 批次 1 验收

- `build.ps1 -Check` 全 PASS + 新检查器 PASS
- 不改几何项 VertDump / VertDumpL3 与基线逐位一致
- 部署 `1.5.30-beta`；实机观察：长时间不重启、无日志刷屏、静止 `build≈0`、`tiles/arena` 稳定、空洞补齐、F6 亮度外层跟随；异常回退 1.5.29

## 3. 批次 2（性能结构改造，离线编译+实机确认）

| ID | 内容 | 风险 |
|---|---|---|
| U1 | 淘汰枚举化（按半径枚举 key，不再全表并集）+ 外层 256/tick 上限/隔 tick/容器复用 + `drainDirty` 走 WorkBudget + 外层 build 名额轮转保底 | 中 |
| U2 | `BlockColor` BlockState 基础色缓存（LIVE 再乘位置 tint；region 最终色缓存）；资源重载/换世界清 `SPRITE_AVG` | 中 |
| U3 | 批量锁写整 tile（去掉逐列 `setColumn` 加锁/两次 `columnsWithData` 克隆） | 中 |
| U4 | 贪心网格缓冲复用（worker/线程本地复用 alphas/used/rect 数组） | 低-中（逐顶点对比） |
| U5 | RegionSampler 按 chunk 批量取列 | 中 |
| U6 | HUD 5-10Hz 缓存 + `HudPanel.fit` 单次 + `directMb()` 限频 | 低 |
| U7 | 构建+落盘共用 snapshot；`LodCache.encode` 移 IO 线程 | 低 |
| U8 | GEN 队列代次/线程模型（reset 清 INFLIGHT/epoch、旧 future 丢弃、ticket 按来源 level 释放） | 中高 |
| U9 | 遮挡表最小重建间隔 + 复用数组 + 脏扇区增量 + 事件节流 | 中 |
| U10 | 外层邻居重排（与 L2 markNeighborTiles 对应；单独立项，观察 L3+ 边界缝后再定） | 中 |

## 4. 批次 3（需实机验证的渲染/结构改动，先设计）

| ID | 内容 |
|---|---|
| V1 | 共享 GL 状态/uniform 一次 + `glMultiDrawArrays` 合批 |
| V2 | 径向剔除用 Mesh `minY/maxY` 替代 `TILE_PROBE_Y=80`；每帧预计算 cam/遮挡/扇区；遮挡谓词去反三角 |
| V3 | `LodCompositor` 全屏深度拷贝/合成优化 |
| V4 | Layer 配置三合一（`LayerLayout`/`LayerPlan`/`LayerSpec` 去双源） |

## 5. 并行代理安排（执行时）

- **lead**：唯一写源码，逐项实现/构建/提交/部署。
- **agent-r1（只读复核）**：逐 diff 对照审计清单，抓错改/漏改/新回归。
- **agent-r2（验证）**：独立跑 `build.ps1 -Check`、VertDump/VertDumpL3、新检查器并回报原始输出。
- **agent-r3（风险）**：专查线程/生命周期/跨世界清理（T1/T4/T5/T6/T8/U8）。

## 6. 待拍板

1. 是否批准本计划与批次划分；
2. T4 选“markFailed（简单）”，还是“retryAt 退避重试（瞬时失败可自愈）”；
3. T3 部分填充的退避时长（建议 200 tick）是否接受。
