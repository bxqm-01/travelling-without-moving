# 批次 4 修复计划（v2，经独立批判修订）

状态：**已获用户批准，Step 0–4 已实现（1.5.45–1.5.49），待用户实机验证 Step 4**。v1 经只读子代理 `plan4-critic` 对照源码批判，已按下文修订。
基线：`release/1.4.0`，HEAD `54e7912`（1.5.45-beta，V3a 合成 scissor 已部署）。

## 执行记录

- Step 0（完成）：`build.ps1` 门禁硬化——JDK 自动探测（JAVA_HOME/Zulu）、缺 java/检查器源码/编译失败显式失败、版本号单点常量、检查器清单补入 9 个可离线跑检查并显式列出不纳入项、`-Check` 内置 VertDump/VertDumpL3 哈希门禁（期望值硬编码比对）。`build.ps1 -Check` ALL CHECKS PASS（36 项检查 + 2 门禁），基线 1.5.45 行为零变化。
- Step 1（完成，1.5.46-beta）：A1 缓存请求状态机（`core/CacheRequestTable` + Entry epoch + apply 二次校验 + resetRequests）；A2 外层写/建/回灌域统一切比雪夫 `outerWriteDomain`、脏队列先取后计费/强制修复入队、淘汰域 `outerEvictDomain` + 周期全表兜底；A3 `Reconciler.scanBookSquare` 与 `fillSome` squareSkip（L2 不变）。新增 `CacheStateCheck`/`TileDomainCheck`，`build.ps1 -Check` ALL CHECKS PASS（26 项 + 2 门禁），VertDump/VertDumpL3 不变。
- Step 2（完成，1.5.47-beta）：A4.1 multiDraw 异常局部降级重画（不抛、只记一次日志）；A4.3 render 异常只停渲染提交不连锁 `fail()`；A4.2 外层上传纳入 `WorkBudget` 且失败日志独立。`build.ps1 -Check` ALL CHECKS PASS，VertDump/VertDumpL3 不变。
- Step 4（完成，1.5.49-beta）：C1 `OcclusionPlan.blockedRect` 重写为跨扇区保守判定（矩形水平覆盖的全部扇区、跨 0°、边界各扩一个扇区、取最小 tan、任一 -inf 不剔、顶面最大仰角取四角与最近点最大值，覆盖俯视/仰视）；C2 遮挡表/判定统一用每帧 `event.getCamera()` 相机位置（`camX/Y/Z` + tick 用上一帧缓存），`markOccDirty` 脏 bbox 加锁且按相机位置过滤，重建触发与 bbox 同源，`hardReset` 清 `camValid`。`OcclusionCheck` 补 10 组 C1 用例；`build.ps1 -Check` ALL CHECKS PASS，VertDump/VertDumpL3 不变。`n- Step 3（完成，1.5.48-beta）：B1 配额重算（`core/TickQuota`：L2 fill 4 / drain 3 / refresh 1 / 外层 fill 2 + drain 1，`refreshNearest` 改为每 10 tick 1 个缺列/无版本 tile 并计费，`drainDirtyTiles` 先域过滤再计费，L2 fill 改固定 4）；B2 小项（`RegionSampler` 拆 `READ_FAILED` 退避 2s 与 `MISSING`；`LodGenQueue.refill` 内带不超过 `RADIUS_CHUNKS`；`TileEvictor` 删未用 `mesh/fill`；`LodCacheStore` 换世界清观测计数、删 `pendingLoads`；`OuterLayer` 删 `usedMb`、`filled()` 用 `tilesWithData()`）；D 诊断（`core/HudWindow`、`core/SwitchTable`、HUD 速率/窗口换算与丢帧重置、`demandStats` 扣内圈且 need 不再显示 `?`、`hardReset` 清统计、`LIVE_DBG/DIFF_DBG` 加 `debugHud()` 门控、外层 HUD `rec=`→`recStat=`）。新增 `HudWindowCheck`/`SwitchCheck` 并更新 `BudgetPolicyCheck`；`build.ps1 -Check` ALL CHECKS PASS，VertDump/VertDumpL3 不变。

## 0. 背景与原则

四路只读审计（audit-data2 / audit-sched2 / audit-diag / audit-render2）的候选问题已由我 + `plan4-critic` 逐条回源码核对：

- **已核实成立并保留**：缓存 `REQUESTED` 残留 / 无 epoch 二次校验 / 不做在途去重；外层 L3/L4 事件入队无上界、`applyCache` 无域过滤、`repairDirty` 无条件清零、`drainDirty` 先取预算再空返；外层填/建用圆而淘汰用切比雪夫；`multiDraw` 异常 `throw` → `fail()` 停模组；遮挡四角跨扇区与玩家眼/相机不一致；外层上传未记预算；HUD 窗口/速率口径与 `LogSwitches` 等。
- **已驳回/修正**：audit-diag P0-1（每层各自 `new GlRenderBackend`，不共享计数）驳回；`LodRuntime.applyCacheLoads` 已有 `l2DirtyRelevant` 过滤（非无过滤）；`TileEvictor.mesh/fill` 等死代码需逐个 grep 再定；检查器实际数量/名称以 `scratch/` 与 `build.ps1` 为准。
- **原则**：只修能对源码或离线检查证实的缺陷；行为改动单步 commit、单步部署、保留回滚包；`VertDump` / `VertDumpL3` 门禁不变；视觉/剔除类改动最后单独交用户实机确认。

## 1. 不变量（本轮要钉死的契约）

- **I-缓存**：`requestLoad` 的所有出口都要清 `REQUESTED` 之一致状态（缺文件、坏文件、IO 失败、epoch 过期）；`release` 清 `TRIED + REQUESTED` 并作废在途请求；旧世界 IO 结果绝不进入新世界；每个 tile 同一时刻最多一份在途请求，完成后 `Entry` 带 epoch 并在 apply 前再次校验。
- **I-范围**：每层只允许在“层数据域”内写 store / 入脏 / 回灌缓存。外层（cell≥2）**统一切比雪夫**：
  - 写/建/缓存回灌域：`skipTiles <= cheb <= radiusTiles`；
  - 淘汰容差：`cheb > radiusTiles + 2` 才删（稳态保留外 2 环，避免边界抖动）；`cheb < skipTiles` 属内圈（归内层）。
  - L2 保持现有几何语义**不变**（`fillSome` 圆内圈、`carve` 的 `withinInner && coveredByVanillaFully && chunksReady`、`l2DirtyRelevant` 切比雪夫+四角圆），只把谓词收进统一接口并加测试。
- **I-脏队列**：越界/内圈事件不入队；`repairDirty` 的溢出计数在扫描前清零或快照，扫描中再溢出继续计数，绝不能被无条件清掉；队列满不静默永久丢事件。
- **I-绘制降级**：`multiDraw` 失败只在本帧降级为逐 tile 重画（不计双份 drawnTiles、吞掉二次异常、只记一次 WARN），不得 `fail()` 停掉模组；渲染异常不得连锁禁用数据/同步层。
- **I-遮挡**：遮挡表与逐帧判定使用同一个渲染相机位置（同帧一致；第三人称用相机而非玩家脚/眼）；判定按“矩形方位区间覆盖的所有扇区的最小遮挡仰角 > 矩形最大仰角 + 余量”，宁可不剔、不可误剔；被剔只影响绘制。
- **I-预算**：每 tick 的 fill/build/upload 配额统一由同一个 `WorkBudget` 记账，L2 与所有外层（含上传）都从它取，并在配额重算后写明各层保底；未用配额可退。
- **I-诊断**：HUD 各量有明确窗口与单位，F3 关闭不积攒错误窗口，重开重置基线；世界/传送重置清空窗口统计；`LogSwitches` 只打印真实存在的系统属性；`need=` 与 `Reconciler` 同一期望域定义。
- **I-门禁**：`build.ps1 -Check` 全通过；缺 java/检查器源码必须显式失败而非 SKIP；`VertDump` = `verts=17346 sha=ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7`；`VertDumpL3` = `l3 verts=17382 sha=adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0`。

## 2. 问题清单与修复方案（按优先级，v2 修订）

### A. 正确性 P0（数据/生命周期）

**A1 缓存状态机漏洞**（`LodCacheStore.java:118-167, 176-186, 237-250`；`LodRuntime.java:507-536, 1644-1687`）
- 现状（核实）：`requestLoad` 先 `TRIED.add`、`REQUESTED.add`；IO 线程缺文件直接 return（:139-142）不清 `REQUESTED`；坏文件 decode 为 null 时清 `REQUESTED`、**保留 TRIED**（:148-153）；IOException 连续 2 次失败才保留 TRIED（:158-164）；`release()` 只清 TRIED（:248-250）；`Entry` 无 epoch（:48），`ensureWorld` 的 `EPOCH++`（:144 后）与 decode+`LOADED.add`（:147-156）之间仍有竞态窗口；`drainLoaded` 无 epoch 校验；`hardReset` 不清缓存请求状态。
- 方案（修订）：
  1. **在途去重**：每个 `(cell,tx,tz)` 维护请求代次（如 `REQUEST_GEN` map/原子计数）；`requestLoad` 分配新 gen 并在 IO 完成时校验 `REQUEST_GEN.get(k)==gen`，不一致直接丢弃。`release` / `resetRequests` 清掉该 key 的 gen，使在途结果失效，避免 release 后立刻重请求产生两份 `LOADED`。
  2. `Entry` 携带请求时的 `epoch`（及可选的 gen）。`drainLoaded` 的消费端 `LodRuntime.applyCacheLoads` 与 `OuterLayer.applyCache` 在应用前校验 `entry.epoch() == LodCacheStore.epoch()`；不一致丢弃。不要在 decode 前才创建 Entry（Entry 在 decode 后才存在），真正防线是 IO 内 `:144` 校验 + apply 前二次校验。
  3. 缺文件出口 `REQUESTED.remove(k)`（保留 TRIED）；IO 失败策略不变（连续 2 次保留 TRIED）；坏文件策略不变（清 REQUESTED、保留 TRIED）。
  4. `release()` 同时清 `TRIED` 与 `REQUESTED`（并作废在途 gen）；`ensureWorld` 保持统计清零；新增 `resetRequests()` 供传送/换世界：`EPOCH++`、清 `REQUESTED/TRIED/IO_FAILS/LOADED/REQUEST_GEN`（是否清统计见 D）；调用点 `LodRuntime.hardReset()` 与 `shutdown()`。
  5. 越界/已覆盖缓存条目必须 `release()`，不能只“忽略”（否则 TRIED 留着，该 tile 进域后再也不重载）。

**A2 外层脏队列/缓存越界 + 淘汰漏删**（`OuterLayer.java:193-201, 210-254, 433-479, 614-668`）
- 现状（核实）：`onChunkLoaded` 与 `onBlockChanged` 只过滤 `cheb < skipTiles`，无上界（:197/:652）；`drainDirty` 先 `takeFill(1)` 再 poll，空返浪费（:241-246）；`applyCache` 无域过滤（:614-645）；`repairDirty` 已按 `skip..radiusTiles` 切比雪夫扫描（:214），真问题是结尾无条件 `dirtyDropped=0`（:229）且扫描里入队可再次溢出；`LodRuntime.applyCacheLoads` 对 L2 已用 `l2DirtyRelevant` 过滤并 release（:1653-1656），无需改 L2 逻辑。
- 方案：
  1. 统一域谓词（与 A3 同一处）：外层事件、`drainDirty`、`applyCache` 只用写/建域 `skip..radiusTiles`；`LodRuntime.applyCacheLoads` 分流到 `stack.applyCache(e.cell(), s)` 后，由对应层自己校验域，越界 `LodCacheStore.release(e.cell(), s.tx(), s.tz())`。
  2. `repairDirty`：进入时把 `dirtyDropped` 清零（或记录 `before` 后清零），扫描中若 `enqueueDirty` 再溢出则再次累计；扫描内入队用超过 `DIRTY_CAP` 的专用补队路径（或把旧项先处理）保证修复能落队；`fixed` 与 `dropped` 分开计数。
  3. `drainDirty` 先 poll 到 key 再 `takeFill(1)`（拿不到 key 不计预算）；丢弃越界项不计产出。
  4. `evictBeyond`：保留增量环；当 store 的 tile 计数超过域理论上限 `(2*(radiusTiles+2)+1)^2`，或每 300 tick 做一次全表清理（四清：record/mesh/data/fill），并把全表扫描限流（每 tick 256 个，跨 tick 续扫）避免突刺；修正任何越界写入为零来源。

**A3 几何口径统一**（`LodTileFiller.java:269-338`，`OuterLayer.java:146-150, 410, 469-470, 510`，`Reconciler.java:55-134`，`TilePolicy.java`）
- 现状（核实）：外层填/建用圆 `dx²+dz² < skip²`（`LodTileFiller:295`、`OuterLayer:410`），淘汰/内圈用切比雪夫 `withinInner`（`OuterLayer:469/510`、`TilePolicy:41-44`），对角 tile（如 L3 的 (9,8)，cheb<12、d²=145≥144）会被填/建后被淘汰或反复；Reconciler 扫描也是圆（`Reconciler:85,131-134`，当前只作诊断）。
- 方案：
  1. `TilePolicy` 新增/明确外层域原语：`outerWriteDomain(tx,tz,ctx,ctz,radiusTiles,skipTiles)` = `skipTiles <= cheb <= radiusTiles`；`outerEvictDomain` = `cheb > radiusTiles+2 || cheb < skipTiles`。
  2. `LodTileFiller.fillSome` 的跳过判据改为按域原语（L2 仍传现有 `innerTiles` 并保持圆跳过；外层传 `skipTiles` 后用切比雪夫）；`OuterLayer` build 循环去掉圆形判据、用写域；`LodRuntime` 的 `fillSome` 调用 L2 不变。
  3. `Reconciler` 的 scanBook/scan 增加“域形状/谓词”参数：L2 用现有圆+`l2DirtyRelevant`，外层用切比雪夫写域；若该步只动统计，则明确标注“诊断口径”并在 `TileDomainCheck` 验证与真实调度同域。
  4. 新增 `scratch/TileDomainCheck.java`：L2/L3/L4 边界、skip 边界、对角 tile（如 L3 (9,8)）的 写域/淘汰域 一致性；验证 `fillSome` 与淘汰不再互相打架。

**A4 构建/上传/绘制失败路径**（`GlRenderBackend.java:95, 350-372`；`LodRuntime.java:438-439, 1611-1620`；`OuterLayer.java:574-610`）
- 现状（核实）：multiDraw 异常 `throw e`（GlRenderBackend:372）→ `LodRuntime.render` catch(Throwable)（:438-439）→ `fail()`（:1611-1620）→ `enabled=false` + `shutdown()`，仅换世界恢复；外层上传 `backend.upload` 无预算记账（OuterLayer:600-601），上传失败只计数+markFailed 无日志；外层 `building` 在 epoch 不符时 `continue`（:578-580，依赖 `resetAll` 清空，不能简单提前 remove，否则会误删同 key 的新构建）。
- 方案：
  1. **multiDraw 局部降级**（A4.1）：catch 后置 `MULTI_DRAW=false`，用本帧已收集的 `first/count` 对 `0..batch-1` 逐 tile `glDrawArrays` 重画（先恢复 `IntBuffer` 的 position/limit；`drawnTiles` 只加一次；fallback 内再异常也吞掉只记 WARN，一次性日志），不得向上抛。`-Dlodview.nomultidraw=true` 的逐 tile 路径保持对照。
  2. **渲染异常不连锁停模组**（A4.3）：`render()` 的 catch 不再调用 `fail()`/`shutdown()`；记录一次错误并仅禁用渲染提交（数据/同步继续运行），换世界可恢复；`fail()` 只用于数据初始化等致命路径。
  3. **外层上传记账**：`OuterLayer.drainResults` 上传前从共享 `WorkBudget.takeUpload(meshBytes)` 取配额，不足则把结果留到下一 tick（暂存队列），与 L2 同口径。
  4. 上传失败日志：`OuterLayer` 对失败 tile 用独立 `uploadFailLogged`（同 `scanUpFail` 计数）记一次 WARN；`building.remove(r.key())` 只在“结果属于当前代次且当前 version 仍是提交版本”时移除，epoch 不符依赖 `resetAll`。

### B. 调度与性能 P1（修正后）

**B1 预算/总配额重算**（`LodRuntime.java:878, 947-955, 1319-1337, 1384-1404`；`OuterLayer.java:241, 372, 419`；`WorkBudget.java`）
- 现状：当前总 fill 桶 `FILL_BUDGET_TILES+4 = 10` 已被分配满：L2 `spec.budget(6)-2=4` + 外层每层 `drainDirty(1)+fillSome(2)`；双外层正好 `4+3+3=10`，三层时需重算。`L2 drainDirtyTiles` 循环 `spec.budget(DRAIN_BUDGET_TILES)`（share=100 时等效 6）不记入预算；`refreshNearest` 每 5 tick 4 tile 不计预算。
- 方案：
  1. 重新定义每 tick 配额并写进注释/常量表：例如 `totalFill = baseFill + perOuter * outerCount`（按实际层数计算）；每层 `drainDirty` 1 + `fillSome` 2 + 外层保底；L2 `drainDirtyTiles` 与 `fillSome` 共享 L2 份额且都走 `WorkBudget.takeFill`；`refreshNearest` 同样计费（每 tile 一次），超份额直接跳过本 tick。给出分配表（单外层/双外层/三层）。
  2. `WorkBudget` 保留实际有调用的方法（`refundBuild` 在 `LodRuntime:1029` 使用）；无调用的 `refundFill/refundUpload/reserveBuild/fillRemaining` 要么接入预算或删除（先 grep 确定）。
  3. `L2.drainDirtyTiles` 先 poll 再计费；`refreshNearest` 改为只在缺列/`version<0`/`columnsWithData<1024` 的 tile 上重读，周期可放宽（如 10–20 tick）；上层残留的 `-2`（LodRuntime:947）/`+4`（:878）收敛到同一个策略常量。
  4. `OuterLayer` 外层全环扫描/`fillSome` 已有轮转起点（`OuterLayer:401-402`、`LodTileFiller:282`）；进一步用持久游标减少空扫，收益与实现按审计后再定。

**B2 调度/生成/缓存小项**
- `LodGenQueue` 实际吞吐约 1 chunk/tick 的根因是 `onServerTick` 的 `now` 每 tick 只取一次（`LodGenQueue:140,176-182`）导致首个 issue 后 `lastRequest≈now`、第二圈必 break；不是 5ms 常量。计划：保留现状并写明；如要提吞吐需单独小改（按 `nanoTime()` 或每 tick 多轮）并评估 MSPT，默认不改。
- 内带环上限 `47` 是 `OUTER_BAND_BONUS_FROM-1` 推导（`LodGenQueue:56`/`:383`），默认 `RADIUS_CHUNKS=24` 时内带 24..47 实际会被 prune（1.3×），属无效生成：改为按 `RADIUS_CHUNKS` 推导上限或显式常量，避免白生成外圈。
- `drainReady` 已有 `dropped` 计数（`LodGenQueue:242-247`）；不新增字段名，改为在日志单独区分 `dropped` 与 `seens`。
- `RegionSampler` 的 MISSING 混杂读失败与真缺失（`readChunkData:436-438`、`readChunk:468-469`、`MISSING.add:365`、`expireMissing:117-119`）：拆成 `readFailed`（可重试）与 `missing`（确认无文件）；读失败按退避重试，不再全清 MISSING 导致反复读盘。
- `LodTileFiller` 的 INTERP 铺满判定（`:249-255`）与 `fillTile` 200t 退避语义：
  - 现状：INTERP 填满 1024 列也算 FILLED，导致“部分 tile 每 200t 重读”或反之固化近似；需按审计定义检查：只有 `columnsWithData>=1024`（或确认不再增长）才 FILLED，缺列且触顶则保持 retry 退避。**此项需先读源码确认后再纳入**（列为候选）。
- `MapLodStore.stats` 全表加锁、缓存回写逐列 `setColumn` 锁粒度：先加读数/基准再决定是否做批量写入口（不在 P0 范围）。

### C. 遮挡与相机（视觉正确性，需实机确认）

**C1 遮挡四角跨扇区语义**（`OcclusionPlan.java:185-224`，`LodRuntime.java:655-799, 1485-1524`）
- 现状：`blockedRect` 对四角各自调用 `blocked()`（各自扇区），中间扇区有山谷也可整块剔除；注释声称同扇区，实现不符。
- 方案（保守）：遮挡表 `sectorTans` 仍为每 5.625° 扇区近场最大仰角。对 tile 顶面矩形：
  1. 计算矩形水平覆盖的全部扇区集合（跨 0° 做环绕；相机在矩形内时直接不剔或用最小/最大角处理）。
  2. 取这些扇区的**最小** `tan`（若任一扇区为 -∞ 则不剔）。
  3. tile 的“最大仰角 tan”取矩形上能取得的最大值：若 `topY >= eyeY`，最大在最近水平距离处；若 `topY < eyeY`（俯视向下），最大（最接近 0/最高仰角）在最远角处——用四角 tan 与最近点 tan 取最大值覆盖这两种情况；`minDist >= 160` 仍作为近处不剔保护。
  4. 比较 `minSectorTan > maxTileTan + 0.06` 才判被挡；补 `OcclusionCheck` 用例：中间扇区山谷→不剔；全扇区够高→剔；跨 0°；-∞；相机在矩形内；俯视（topY<eyeY）；第三点说明。

**C2 遮挡坐标系与线程安全**（`LodRuntime.java:409, 428, 664, 677-678, 793-796, 1505-1507, 1505-1511`）
- 现状：遮挡表与 `occFrame` 用玩家眼/脚坐标；绘制视锥用 `event.getCamera().getPosition()`（第三人称偏移约 4 格可越过山脊但判定按玩家）；`markOccDirty` 跨线程（`LodGenQueue:335`、`LodSystem` 客户端事件、`RegionSampler` 回调）写非原子 `int`（`:793-796`）。
- 方案：
  1. 相机位置缓存字段（每帧 `render()` 从 `event.getCamera()` 更新，并刷新 `occFrame` 同帧使用）；`occlusionStats`（tick 20Hz，使用上一帧缓存的相机位置）与 `render()` 同源，HUD 与实际剔除一致；拿不到相机时回退玩家并统一。
  2. `markOccDirty` 的 bbox 字段改为 `synchronized`/`AtomicInteger` 更新，保证跨线程不丢更新；地表数据采样仍在客户端线程做。
  3. 遮挡表重建触发按相机位移（当前用玩家位移 `:920-921`）；改为相机位移后缓存表与剔除方位一致。

### D. 诊断/HUD/日志（P1/P2，低风险）

- `hardReset` 清空 `demandNeed/rec*/occ*/hudLines/buildRate/meshRateKb` 等窗口统计（`LodRuntime:507-536`）；`cache=` 统计按世界 `reset()` 清零（当前跨世界累计，`LodCacheStore:232-235`）。
- `hudStats` 速率窗口：F3 关闭期间不更新/不积攒；重新打开时把 `lastMeshBytes/lastBuilds` 重置为当前值（`:1085-1096`）；明确 `build/s`、`up=`、`merge=` 的采样间隔与换算。
- `need=`：与 `Reconciler` 相同期望域，扣除内圈/被原版覆盖 tile，按缺数据条件统计；只在 F3 打开（`debugHud`）时刷新（周期 600t 不变）；初值显示 `0`（当前 `?` 在 `:226/:476`，以源码为准）。
- `fill=` 改为“有数据 tile 数（`store.version>=0` 或 `columnsWithData>0`）”，不再等于 `trackedTiles().size()`；`drop=` 明确为窗口溢出量；外层 `rec=` 标注为仅统计（外层无动作循环），或隐藏/给 `n/a`；`rec` 的 BUILD 动作只对 L2 有效需在 UI/文档说明。
- `LogSwitches`（`LodRuntime:92-97`）：删除不存在的 `layers`/`l4gen`，只列真实系统属性：`l3off`、`l4off`、`nomultidraw`、`noscissor`、`reconcile`（以代码为准；无 `lodview.horizon`）。
- `LIVE_DBG`/`DIFF_DBG`（前 10/24 次 INFO）降为 `LOG.debug` 或仅在 `debugHud` 时输出；`matrixLog` 已门控。
- 死代码清理：先逐个 grep 确认零调用再删：`TileEvictor.mesh/fill`、`OuterLayer.usedMb`、`LodCacheStore.pendingLoads`、`WorkBudget` 未用方法、`LayerStack` 无用字段/过时注释。

### E. 文档与检查器门禁（P2，建议最优先做）

- **门禁前置硬化**（`build.ps1:6-7, 30, 49, 71, 74`）：
  1. 缺 java/缺检查器源码或 javac 失败必须使 `-Check` 失败（当前 `:71` SKIP 静默跳过会导致假绿）；java 路径可自动探测或显式参数，Zulu21 硬编码改为配置/环境变量。
  2. 版本号从单一参数/常量读取（`:30`, `:49` 目前写死 `1.5.45-beta`），避免漏改。
  3. 修正检查器清单：`scratch/` 现有 49 个 `.java`、6 个仅 `.class`（EvictCheck/HorizonCheck/LayerCoverCheck/LightBoostCheck/StepCheck/TierPlanCheck）；`HorizonCheck`/`LayerCoverCheck` 目前无 `.java` 源码，`MeshParity`/`VarCheck` 不存在。把有源码且可离线跑的检查全部纳入 `-Check` 或显式列出“不纳入原因”，并修正文档。
- **新增检查器**：`TileDomainCheck`（A3 域谓词）、`CacheStateCheck`（A1 状态机，必要时抽纯类便于测）、`OcclusionGeomCheck`（C1 保守判定，可纯函数测）、`HudWindowCheck`（D 窗口/换算纯函数）、`SwitchCheck`（真实属性表与 LogSwitches 一致）、`GateListCheck`（脚本/文档/检查器一致）。
- **文档漂移**：`PLAN-AUDIT-1.5.30.md`（状态/条目数）、`PLAN-3.0.md`、`ACCEPT-B3.md`、`DESIGN-BATCH3.md`、`BENCH.md`、`ARCH.md`、`STAGE-4.md` 里已删除的 F6/F7/F12/死开关；`PLAN-1.6*`/`PLAN-2.0` 等完结文档加归档标记。

### F. 后续功能（本批次不做）

- `PLAN-3.0` 的 P4 世界坐标热度、P6 雾与圆边界、L5+（2048–4096 cell8）默认开启、服务端 tile 分发：等本批次稳定后另行立项；L5+ 需 GEN 半径/内存评估和实机。
- 更大性能项（顶点 12B 局部坐标、更多合批、地平线重构）与 Iris/光影兼容继续后置。

## 3. 修订后的实施顺序（可独立回滚）

0. **Step 0（只动脚本/文档，无行为变更）**：E 门禁硬化（缺 java 失败、版本参数化、检查器清单修正并纳入可跑的 source 检查）+ 文档漂移清理 + 记录基线（`build.ps1 -Check` 全绿、VertDump/VertDumpL3 hash）。
1. **Step 1（离线可证的 P0 正确性）**：A1 缓存状态机（在途 gen、Entry epoch、release、resetRequests）+ A2 外层事件/缓存域过滤 + repairDirty 计数 + evict 兜底 + A3 外层切比雪夫域统一 + 新检查器；**A1 与 A2/A3 分开 commit**；`-Check` + VertDump 门禁；部署 1.5.46，让用户跑一次确认无空白环/无异常。
2. **Step 2（局部降级，不涉视觉）**：A4.1 multiDraw 降级 + A4.2 外层上传记账/日志/`building` 清理 + A4.3 渲染异常不连锁停模组；部署 1.5.47（画面应无变化，可单独回滚）。
3. **Step 3（预算/诊断）**：B1 配额重算（含 refreshNearest/drainDirty 计费、外层上传）+ D 全部 HUD/日志/死代码 + B2 中已确认小项；部署 1.5.48，读 `build/s`、`prune`、`need/rec/drop/fill` 对比 1.5.45。
4. **Step 4（视觉语义，需实机）**：C1 遮挡保守重写 + C2 相机统一/线程安全；`OcclusionCheck` 扩用例；部署 1.5.49，用户实机看第三人称/山脊/高差、确认“少剔但不误剔”。
5. 每一步保留上一版 jar 与 SHA；出现画面/帧率异常回滚上一版并记录到 `FIX-STATUS.md`；`BUILD` 版本号逐版更新。

## 4. 验收判据

- **数据**：`L3/L4` 的 `drop=` 不再持续溢出；`need=` 与实际缺块一致；越界缓存/事件不写 store；`fill/tiles` 口径一致；无空白环增加。
- **生命周期**：缓存首读/写盘/传送回来能重新命中；跨世界不串数据；在途请求不会产生重复 Entry；`REQUESTED/TRIED/IO_FAILS` 不泄漏。
- **绘制**：multiDraw 正常逐帧；异常（若发生）只降级并继续渲染；无黑屏/停模组。
- **遮挡**：不误剔（扇区山谷不被整块剔除）；第三人称与第一人称一致；`occ=` 计数合理。
- **性能**：`build/s`、`up KB/s`、`prune ms`、`fill us`、`bld us` 对比 1.5.45 不恶化；F3 读数语义与窗口一致。
- **门禁**：`build.ps1 -Check` 全部 PASS（新增检查器在内）；失败时不可 SKIP 假绿；`VertDump` 17346/`ec205625…`；`VertDumpL3` 17382/`adac36a6…`；部署到 Rapid Optimization 且 mods 只留一个 jar；回滚包与 SHA 记入 `FIX-STATUS.md`。

## 5. 需要用户拍板的问题

1. 是否同意按 **Step 0→Step 1（P0）→Step 2（A4）→Step 3（B/D）→Step 4（C）** 的顺序推进？其中 Step 4 需要你实机看遮挡，其余可在离线验证后部署。或先只做 Step 0 + Step 1？
2. 外层写域改为切比雪夫方形 `skip..radius`（L2 保持现有圆内圈+方外圈语义不变），是否认可？
3. 遮挡改为“矩形方位覆盖的所有扇区最小仰角 > 矩形最大仰角（俯视时最远角/最近点处理），跨扇区保守”的判据（可能少剔一些，但不会误剔），是否认可？
4. `rec=` 外层只统计不动作：显示 `n/a`/隐藏，还是后续给外层接动作（会改重建节奏，建议后置）？
5. `refreshNearest` 允许降频并只重读缺列 tile，是否认可？
