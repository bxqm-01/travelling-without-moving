# PLAN-2.0 —— 视距、遮挡、自适应加载的长期路线

状态：草案（待三路审计 + 用户拍板）
基线：1.5.1（`7feb526`），L2 cell=1 → 768，L3 cell=2 → 1024
约束：离线可验证优先；每步单独提交、单独部署；画面类改动必须能一键关掉；不引入新依赖。

---

## 0. 一句话目标

把「能画多远」拆成四个可独立验收的子系统：**分层（多远）→ 调度（先画谁、画多快）→ 遮挡（哪些不用画）→ 大气（远处怎么淡出）**，
每一层都只依赖上一层的公开接口，任何一步坏掉都能单独回退。

---

## 1. 分层：L2–L5 的表格与数据来源

### 1.1 层表（建议值）

| 层 | 区间（格） | cell（格/采样） | tile 边长（格） | 全环 tile 数（估） | 顶点预算（≈100KB/tile） |
|---|---|---|---|---|---|
| L2 | 0–768 | 1 | 32 | ~1.8k | ~180MB |
| L3 | 768–1024 | 2 | 64 | ~0.3k | ~30MB |
| L4 | 1024–4096 | **8** | 256 | ~0.75k | ~75MB |
| L5 | 4096–8192 | **16** | 512 | ~0.6k | ~60MB |

合计约 3.5k tile、345MB 顶点；实际只会加载视锥内 + 环带的一部分，稳态约 40–60%。

**为什么 L4 用 8、L5 用 16**：1024 格处 1 格≈1px，8 格采样在 1024–4096 段每像素仍有 ~1/8–1/2 个采样；
L5 在 4096 格处 16 格≈4px，再细没有意义。两者都不追求「看清方块」，只保证色块连续、轮廓不抖。

**不要 16384**：cell 32 的 L6 需要再 60 万格采样，收益只有地平线上一条细带；先不做，留接口。

### 1.2 数据来源矩阵（关键决策）

| 层 | 1st 来源 | 2nd 来源 | 3rd 来源 | 禁止 |
|---|---|---|---|---|
| L2 | LIVE | REGION | GEN（24–32 区块） | — |
| L3 | LIVE | REGION | GEN（48–64 区块） | — |
| L4 | REGION | **L3 上采样** | 无 | 不生成 128 区块 |
| L5 | REGION | **L4 上采样** | 无 | 不生成 512 区块 |

- **上采样 = 复用，不新增内容**：L4 的每个 8 格采样点，取 L3 对应 2 格采样的最近邻（高度、rgb、light）；L5 同理取 L4。
  状态标 `DERIVED`，优先级低于 REGION、高于 NONE；源 tile 版本变化时级联失效。
- **不生成 128/512 区块**：`setGenRadius` 上限 72 已经说明问题——再往上会写进存档、不可逆、且 mspt 崩。
- 代价：L4/L5 只有「走过的地方」是真实的；没探索过的远处会是空的。这符合「地形必须真实」——宁可空，不编。

### 1.3 需要先量的事（M0）

- 每层单 tile 的 `build` 耗时、上传字节（L4/L5 的 cell 更大，墙更少，实际可能只有 40–60KB/tile）。
- 上采样的成本（8×8 点/ tile，纯数组读，预期 <50µs）。
- 内存：3.5k tile 的 `record` + 槽池。

---

## 2. 调度：目标层 + 预算 + 毛笔式节流

### 2.1 目标层（target level）

每个 tile 维护 `targetLevel`（0–4），由**视图策略**每 100ms 计算一次，而不是每 tick：

```
score = w1 * screenCoverage      // 屏幕投影面积占比
      + w2 * (1 - dist / farBlocks)
      + w3 * dwellBoost          // 连续可见 ≥3s 的加成
      - w4 * speedPenalty        // 玩家速度 > 0.6 格/tick 时整体降级
targetLevel = 满足 score 阈值的最高层（且父层已存在）
```

- **父层优先**：L3 目标之前必须先有 L2 的同位置数据（避免「远处细、近处空」的倒挂）。
- **滞回**：升层需要 score 超阈值 10% 且持续 1s；降层需要低于 80% 且持续 3s。防止边界抖动。
- **速度**：`speedPenalty = clamp(speed / 1.2, 0, 1)`；高速时把远端层整体压到 `target-1`，只保留轮廓；停下 2s 后恢复。
- **长驻**：连续可见 ≥3s 的 tile 进入 `dwellSet`，预算优先级 +1 档，允许升一层。

### 2.2 预算（budget）

- 每 tick 的 `fill`（采样列）与 `build`（生成网格）各有一个**令牌桶**，容量与恢复速率可配。
- 令牌分配顺序：`dwellSet` 近 → 远；同距离按「缺层数」降序（缺得多的先补，保证连续）。
- 高速移动时令牌桶**只发一半**（`budgetScale`），把主线程时间让给原版区块加载；停下后恢复。
- 所有预算都进 HUD：`fill/s`、`build/s`、`upload/s`、`dropped/s`。

### 2.3 差集调度（不再全表扫描）

- 维护 `targetLevel` 数组 + `currentLevel` 数组；每 100ms 做一次 diff，产出 `(tile, from, to)` 队列。
- 事件（区块加载/方块变化/传送）只把 tile 标脏，不直接触发重建。
- 1 Hz 兜底扫描只查「target>current 且超过 5s 未动」的 tile，防止漏项。
- **不追求纯事件驱动**：原版区块是懒加载的，纯事件会漏；差集 + 兜底是这两种的折中。

---

## 3. 遮挡：三层，按成本从低到高

### 3.1 地下闸（O0，最便宜）

- 条件：`eyeY < 20` 且 `skyLight < 4`（洞穴/矿洞）。
- 行为：不提交 LOD 绘制；雾改黑（客户端渲染层，不改数据）。
- 代价：一次判断/帧；风险：低洼露天矿坑会被误判 → 加「头顶 32 格内有天空」的快速检测，或直接用 `canSeeSky`。

### 3.2 屏幕深度遮挡（O1，主力）

- 每帧（或每 2 帧）把原版深度缓冲降采样到 1/8（PBO 异步读回，延迟 1–2 帧）。
- 每个 tile 算屏幕 AABB，若其「最近深度」> 深度图对应区域的最大值 + margin，则整 tile 不提交。
- margin：2px + 距离相关（远处放宽），避免边缘闪烁。
- **只影响 draw，不影响当前层/驻留/缓存**（否则矿洞里待久了出洞会全量重载）。
- 兼容：Iris 开着时深度缓冲格式可能变；先检测 `RenderSystem` 的 depth 附件类型，失败则整套关掉。

### 3.3 地形地平线（O2，可选，用于首帧/回退）

- 复用 L2/L3 的列高度，建 256 方位 × 32 环的仰角表（1 Hz 更新，worker 线程）。
- 只对「深度不可用」的帧（首帧、切维度）生效；平时以 O1 为准。
- 这一层是保险，不是主力；不要为它做复杂的 GPU 方案。

### 3.4 为什么不做 Hi-Z / GPU 剔除

- 我们的几何是自建 VBO，没有 GPU 侧节点/命令缓冲；Hi-Z 需要 GL4.6 + indirect draw + 计算着色器，属于「重写渲染器」，与本项目「2.5D 列 + 简单 pass」的定位冲突。
- 屏幕深度 + CPU AABB 已经能拿到 80% 收益，且可离线验证。

---

## 4. 大气与边缘

### 4.1 大气消光（固定物理）

- 在 LOD shader 里按距离做 `mix(color, fogColor, 1 - exp(-d * k))`，`fogColor` 取当前天空色（随时间变）。
- 与档位无关：所有层用同一条曲线，只是远层天然更淡。
- 目标：1024 格外开始明显、4096 格接近天空色、8192 格完全融入。

### 4.2 边缘雾（工程手段）

- 每层在 `endBlocks` 前 15% 的区间做 alpha 渐隐，只对「该层最外圈 tile」生效。
- 目的：遮住层边界与数据空洞，不参与物理。
- 可一键关：`-Dlodview.edgefog=false`。

---

## 5. 验证：每层都要有离线证据

| 层 | 离线检查 | 语义 |
|---|---|---|
| 分层 | `VertDump`（L2）、`VertDumpL3`、新增 `VertDumpL4/L5` | 顶点字节不变/符合预期 |
| 调度 | `PolicySim`：60s 脚本化移动（静止/步行/鞘翅），断言覆盖率、收敛时间、无振荡、令牌不超发 | 纯函数模拟，不需要游戏 |
| 遮挡 | `OcclusionCheck`：构造深度图 + tile AABB，断言「完全遮挡必剔、部分遮挡必留、margin 生效」 | 纯函数 |
| 大气 | 截图对比（人眼） | 只能实机 |

所有检查进 `build.ps1` 的 `-Check` 目标；HUD 提供对应计数（`culled=`、`derived=`、`dwell=`）。

---

## 6. 里程碑（每步都能单独回滚）

- **M0 量**（0.5 天）：L4/L5 单 tile 成本、上采样成本、内存模型 → 落 `BENCH-2.0.md`。
- **M1 策略骨架**（1 天）：`ViewPolicy`（score/target/滞回）+ `Scheduler`（diff/令牌桶），**行为等价**（target 恒等于 current），用 `PolicySim` 证明不改现有加载顺序。
- **M2 节流**（1 天）：接入速度/驻留/预算；`PolicySim` 断言高速时远端降级、停下恢复；实机看 `fill/s`、`build/s`。
- **M3 L4**（1–2 天）：cell=8、REGION + L3 上采样、`VertDumpL4`；开关 `-Dlodview.l4=false`。
- **M4 L5**（1–2 天）：cell=16、REGION + L4 上采样、`VertDumpL5`；开关 `-Dlodview.l5=false`。
- **M5 遮挡 O1**（2 天）：深度读回 + AABB + margin；`OcclusionCheck`；HUD `culled=`；失败自动关。
- **M6 大气 + 边缘雾**（1 天）：shader 曲线 + 层边界渐隐；实机调参。
- **M7 O0/O2 + 收尾**（1 天）：地下闸、地平线兜底、multiDraw 评估（只在帧率仍不足时做）。

---

## 7. 风险与退出条件

| 风险 | 触发条件 | 退出/回退 |
|---|---|---|
| 深度读回拖慢主线程 | `glReadPixels` 同步 >1ms | 改 PBO 双缓冲；仍不行则关 O1 |
| Iris 下深度格式不兼容 | 黑屏/花屏 | 自动检测失败 → 关 O1，保留视锥 |
| 上采样质量差 | L4/L5 出现明显色阶/断层 | 提高 cell 或改用「最近 REGION 邻域平均」 |
| 调度振荡 | `PolicySim` 出现 target 反复 | 加大滞回/延长驻留，禁止同 tick 升降 |
| 内存超预算 | arena > 400MB 或 heap <300MB | 降 L5 优先级/关 L5 |

---

## 8. 需要用户拍板的三件事

1. **L4 = 8 格、L5 = 16 格、最远 8192** 是否就是你要的口径（不再做 16384）。
2. **L4/L5 只读 region + 上采样，不生成区块**——没探索过的地方就是空的，接受吗？（生成 128 区块会写存档且极慢）
3. **遮挡主力是屏幕深度（O1）**，地平线（O2）只做首帧兜底——还是你希望先做纯几何地平线？

---

## 9. 修订 v2（基于调度审计 886d2012）

审计结论：方向可行，但 2.1/2.3 与现有实现是两套并行的工作发现机制，且「父层已存在」在当前层布局下不可满足。以下为修正，正文相应条目以本节为准。

### 9.1 父层谓词改为「覆盖下界」，不是「父 tile 存在」

L2 半径上限 24 tile = 800 方块，L3 起点 768 ⇒ 832 以后永远没有父 tile。
改为：子 tile 的目标层只在**其覆盖区域内 ≥50% 的父级采样点有数据**时成立（L4 的 8 格 tile 对应 L3 的 4×4 个 2 格点，要求 ≥8 个非 NONE）。
谓词放 `LayerPlan.canPromote(child, parentStore)`，纯函数，可离线测试。

### 9.2 移除 768–800 的重叠带（振荡源）

L2 一律收到 **23 tile（736–768）**，不再按视距取 24；L3 从 768 起。消除「L2 覆盖 800 / L3 起点 768」的 32 格重叠，也消除「升 1s / 降 3s」不对称导致的 2–3s 振铃。
代价：768 附近少 32 格近景细节；若观感下降，再讨论「L2 保 800、L3 覆盖率感知淘汰」的替代方案。

### 9.3 工作发现：用 diff 替换 512 扫，版本检查下沉

- 删除 `LodRuntime` 每 tick 512 候选扫描；`RingWalker` 保留为 **enqueue 迭代器**。
- 100ms diff 产出 `(tile, from, to)` 队列；消费端仍做 `gate.stale` 准入（版本失效的 tile 直接重建，不降级）。
- `fillSome` 的 `retryAt` 退避保留在数据层，**不折进令牌桶**（否则丢重试）。

### 9.4 令牌桶：分别控「采样 / 上传 / 构建」

只限 submit=8 挡不住 `drainMeshResults` 全排空、`drainDirtyTiles` 6 次整块、L3 同步 build。
- `fillTokens`：控采样列（含 dirty tile 的整块重采）；
- `uploadTokens`：控 `drainMeshResults` 的上传数；
- `buildTokens`：控同步 build（L3/L4）；
- 提交保持现状（worker 池自带背压）。
- **预留配额**：每 4 个令牌留 1 个给「最远未满足层」（沿用 `LodGenQueue` 三发一给外环的做法），防止 dwellSet 吃光桶导致远端永久空。

### 9.5 滞回与节流参数修正

- 冲刺速度约 0.28 格/tick，原文 0.6 阈值会漏掉最常见场景 ⇒ 阈值改 `0.15`，`speedPenalty = clamp(speed / 0.28, 0, 1)`。
- 升/降滞回改为对称：升需超阈值 +10% 且持续 2s；降需低于 −10% 且持续 2s。
- 屏幕占比只在 100ms tick 里算，禁止在 render 循环里逐 tile 投影（`RadialCull` 已在 draw 期遍历，别再叠一层）。

### 9.6 PolicySim 断言补全

除覆盖率外，必须断言：①每 tile target 翻转次数（上限）；②每 tick 实耗 ≤ 令牌；③子层先于父层构建的违例数=0；④单 tile 从 target 到 built 的 p99；⑤阈值附近往返切换=0；⑥10s 内 evict 又重填的 churn 计数；⑦高速 K 秒后停车恢复到满覆盖的时间上界；⑧issued vs consumed。
模拟必须调用真实的 `LodTileFiller`/`RingWalker`/`LayerPlan`，不重写模型。

### 9.7 顺带修的两个缺陷（并入 M1）

- `LodRuntime.tileBlocksHint` 声明后**从未赋值** ⇒ L3/L4 的方块改动标错 tile。改为从 `store.tileBlocks()` 初始化，L3 层用 64。
- `OuterLayer` 的 `dirtySet` 满 512 直接丢事件 ⇒ 永久漏项。改为「丢弃时标 `dirtyOverflow++` 并触发一次全层 1Hz 兜底」，HUD 可见。
### 9.8 与现有代码的层表对齐（审计补充）

当前 `LayerLayout.DECLARED`（`LayerLayout.java:43-50`）是 5 层：L4 1024–2048(cell4)、L5 2048–4096(cell8)、L6 4096–8192(cell16)、L7 8192–16384(cell32)。
本文 1.1 的「L4 1024–4096(cell8)、L5 4096–8192(cell16)」是**目标态**，M3 里需要：
- 把 DECLARED 改为 4 条（L2/L3/L4/L5），删除 L6/L7；
- `LayerPlan.skipTiles` 对 L5 的“上一层外沿”改成 4096/512=8；
- `LodGenQueue.setGenRadius` 上限仍是 72，L4/L5 不调用它（只读 region + 上采样）。
`LayerStackCheck` 需同步改成 4 层断言。

M0 的“量”要顺带给出：旧的 cell4/8/16/32 各层单 tile 的实际字节数，用来校准 1.1 的顶点预算表。
### 9.9 上采样只能补缝，不能补层（基于分层审计 29f57611）

层是同心环、不是金字塔：L3 只到 1024，L4 从 1024 起 ⇒ L4 环里父层最多覆盖最内 ~64 格，其余只能靠 REGION。
因此修正 1.2：

- **L4/L5 的主来源是 REGION**；`DERIVED` 只用于「交界带」（L4 的 1024–1088、L5 的 4096–4160），且必须新增：
  - `State.DERIVED`（优先级低于 REGION、高于 NONE）；
  - 父→子反查表（L4 的一个 tile 对应 4×4 个 L3 tile；L5 对应 2×2 个 L4），源版本变化时级联失效；
  - `OuterLayer.applyCache` 放行 DERIVED（现在见 present 即跳过）。
- 未探索区域：**空**。不再宣称「上采样能填满 L4/L5」。
- `State.priority()` 是穷举 switch，加枚举时一并改；`LayerPlan.byCell(4)` 在改表后会返回 null，`LodRuntime.java:236` 会 NPE ⇒ 改表必须同步加 L4/L5 开关与启动断言。
- 显存：全环 ~4.1k tile、活数据 ~410MB、arena 按 2× 容量会到 800MB ⇒ **必须改成全局共享 arena + 400MB 上限 + 超限按层级从远到近淘汰**，并把 `ensureCapacity` 的增长从 2× 改为 1.25×。
- `LayerStackCheck` 同步改成 4 层；M0 必须先量「1024 之外 L3 是否真有数据可采」（决定 DERIVED 是否值得做）。
### 9.10 遮挡与大气修正（基于审计 67b263b9）

- **O1 深度来源**：读主 RT 的深度（`LodCompositor.java:126` 已做全屏 `copyDepthFrom`），不是 LOD FBO；LOD 在 `AFTER_SOLID_BLOCKS` 画，因此只能拿上一帧深度 ⇒ 必须缓存上一帧 VP 做重投影，并加 2 帧连续命中才剔的滞回；`hardReset` 后当帧禁用。
- **成本重估**：已有 8.3MB/帧深度拷贝，O1 再加 1/8 降采样 + 2–3.5k 次 AABB 测试 ≈0.5–1.5ms。PBO 用 `GlStateManager._glBindBuffer/_glMapBuffer/_readPixels(...,long)`，格式用 `_getTexLevelParameter` 探测；Iris 检测点放 `LodCompositor.beginIfNeeded`（比对 `GL_DRAW_FRAMEBUFFER_BINDING` 与 `main.frameBufferId` + `depthTextureId`），失败整场关 O1。
- **定位修正**：O1 是 **perf-only**、默认关、`-Dlodview.occlusion=true` 才开；收益只是省 draw call，不承担“洞穴正确性”（正确性由合成器逐像素深度保证）。
- **O2 删除**：`HorizonCull` 源码不存在；首帧本就没有 tile，且 `hardReset` 后无内容，不存在“首帧兜底”需求。地平线整章不做。
- **最容易翻车**：整 tile 二值 + 一帧延迟，1/8 图 1 texel=8 屏 px，1024 格外 64 格 tile 只有 8–12px，快速转视角会整块判反。因此 O1 第一版只剔「屏幕 AABB 完全落在深度图覆盖内、margin ≥8px、距离 >512、且视角角速度 <阈值」的 tile，宁少剔不误剔。
- **大气**：`lod_terrain.fsh` 目前无雾；`vertexDistance` 在 vsh 算了没用。消光加在 **fsh**（大三角形插值会带纹）；`edgeFog` 不能用 alpha（a 是 packed light，合成器对 a<0.01 discard），只能做 RGB 渐隐 + 新增 `fogColor` uniform。
- **前置**：`Mesh` 没有 bounds、`RadialCull` 用固定 `TILE_PROBE_Y=80` ⇒ M1 里给 `Mesh` 加 `minY/maxY`（build 时算），供 AABB 与剔除共用。
### 9.11 v4：按玩家高度定义可视距离（76–400 段），曲率与消光同源

用户口径：76–400 是**玩家 Y 高度**，不同高度可视距离不同；几何遮挡要在这个区间分若干离散档位，
每档表现不同；雾按“相机到像素的真实距离”计算，用来平滑档位边界；最终外边界是圆。

#### 9.11.1 一条公式定所有距离

游戏化的地球半径取 `R_EFF = 335544` 格（真值 6.37e6 的 1/19，目的是让 y=400 时地平线正好 16384）：

```
horizon(y)   = sqrt(2 * R_EFF * max(y, 1))          // 格
drop(d)      = d*d / (2 * R_EFF)                    // 该距离处相对切线的下沉（格）
visible(y, d) = tileTopY + drop(d) >= eyeY - MARGIN  // MARGIN=2
```

代入得到（并向上取整到 1024 的倍数，作为绘制外沿）：

| 玩家 y | horizon（格） | 取整外沿 | 该距离曲率下沉 |
|---|---|---|---|
| 76 | 7142 | 7168 | 76.6 |
| 100 | 8192 | 8192 | 100 |
| 140 | 9693 | 9728 | 140.8 |
| 190 | 11292 | 11264 | 189.5 |
| 250 | 12953 | 13312 | 263.9 |
| 320 | 14654 | 14336 | 306.3 |
| 400 | 16384 | 16384 | 400 |

- **外沿 = 圆半径**：`dx²+dz² ≤ far²` 决定 draw/evict；方形 tile 只用于数据，形状不参与判定。
- **层的激活**：某层只有在 `layer.startBlocks < far` 时才参与（y=76 时 L5b 根本不会申请）。
- **折射**：可选系数 `k_r = 1.06`，`horizon *= k_r`，默认关，开了只影响雾的“完全融合点”。

#### 9.11.2 雾：按真实距离，不按档位

```
H(y)   = far(y) / 3.2                      // 消光尺度
T(d)   = exp(-pow(d / H, 1.25))            // 透过率
fog    = 1 - T(d)
color  = mix(lodColor, skyFogColor, fog)
```

- `d` 用**片元到相机的世界距离**（fsh 里已有 `vertexDistance`，只是没接），所以档位切换时雾是连续的。
- 档位只决定 `far` 与遮挡判定的粒度；`far` 变化用 2 秒线性插值（`farCurrent → farTarget`），避免突然拉伸。
- 天空色取当前 `fogColor`（随时间和维度变），不写死。

#### 9.11.3 几何遮挡：档位化 + 曲率

每个高度档位给一组参数：`far`、`horizon`、采样步长、AABB 余量。判定用 9.11.1 的 `visible()`：
低于切线的 tile 不提交 draw（不影响数据与缓存）。档位之间用 `far` 插值 + 雾平滑，玩家上升时看到的是“远处逐渐出现、雾逐渐后退”，而不是硬切。

#### 9.11.4 圆形边界与层的关系

- 数据：方形 tile（采集/缓存/淘汰最便宜）。
- 绘制与淘汰：圆形半径（`TilePolicy` 已有 `withinInner`，扩展成 `withinRadius`）。
- L5b（8192–16384）只在 `far ≥ 9216` 时激活；低空时整层不加载，内存自然省下来。
- 回退开关：`-Dlodview.round=false` 回方形，`-Dlodview.far=fixed` 固定距离。

#### 9.11.5 怎么“认定数值”

1. 约束一：y=400 时外沿 = 16384（你定的最大视距）⇒ 反解 `R_EFF = d²/(2y) = 335544`。
2. 约束二：y=76 时外沿 ≈ 7168（低空看不到 8k 外）⇒ 与上式自洽（7142）。
3. 约束三：雾在 `d = far` 处剩余透过率 ≤2% ⇒ `H = far/3.2`（`(3.2)^1.25 ≈ 4.28`，`e^-4.28 ≈ 1.4%`）。
4. 约束四：档位边界不能出现硬线 ⇒ 档位只改 `farTarget`，`farCurrent` 2 秒插值，雾连续。

所有值都写在 `docs/TUNING-2.0.md` 的一张表里，改数值不改代码；验证用 `FogTableCheck`（离线算表，断言单调、边界连续、`far ≥ layer.start` 才激活）。
---

## 10. 执行版 v5（统合，与 1.5.1 衔接）

### 10.1 现状（起点）

1.5.1（`7feb526`）：L2 cell=1→768、L3 cell=2→1024（`OuterLayer`）、`LayerStack`、缓存 FORMAT=2 按 cell 隔离、F3 分组面板、全局槽池 arena（每层一个后端）。

**待修（M1 范围，2026-12-06 只读审计 `2b6a29fb` 逐条核对）**：父层谓词（`LayerPlan.canPromote` 不存在）、512 扫描（`LodRuntime.java:577` 仍在）、三令牌桶（不存在）、`tileBlocksHint` 声明后从未赋值（`:834`，恒 32）、L3 dirtySet 满 512 直接丢（`OuterLayer.java:106`，在 add 之前 return）、`Mesh` 无 bounds（`Mesh.java:6` 只有 4 个分量）。另外：`RegionSampler` 用主线程回调 L3 的 dirty（并发容器已改），`drainDirty` 固定 6/4 绕过 `fillSome` 预算，`meshPool`/`meshResults` 无界。

**分阶段（取代“直接开工”）**：M0 测量（零行为）→ M1-A 行为保持重构 + 纯策略（byte-identical）→ M1-B 实机开 diff/令牌 → M2-A 纯表/判据（flag off）→ M2-B 实机开雾/圆边界 → M3 L4。
`TUNING-2.0.md` 已定：`H=5120` 固定（不随档位），档位只裁剪；768/1024 硬边由每层 12% RGB edge fade 负责，不能用 alpha（alpha 是 packed light）。

### 10.2 目标态（一句话）

在 1.5.1 的骨架上加三件事，**不改数据模型**：
1. **看得更远**：L4 1024–4096(cell8) + L5a 4096–8192(cell16) + L5b 8192–16384(cell32)；
2. **看得更像真的**：高度→地平线（R=335544）、距离雾（H=far/3.2）、圆形边界；
3. **画得更省**：diff 调度 + 三令牌桶 +（可选）屏幕深度遮挡。

### 10.3 六条不变量（写进代码注释与检查器）

- I1 数据方形、边界圆形；形状只影响 draw/evict，不影响采样。
- I2 任何层不得把 GEN 半径推过 72 区块；L4/L5 只读 region（+交界上采样）。
- I3 目标层谓词是「父级覆盖 ≥50%」，不是「父 tile 存在」。
- I4 所有剔除只影响 draw，不影响数据/驻留/缓存。
- I5 每层可单独关（`-Dlodview.l4/l5/occlusion/round=false`），关掉即回到 1.5.1 行为。
- I6 缓存格式变更必须带版本号与迁移/作废说明，不允许静默读错。

### 10.4 里程碑与验收（每步单独 commit + 部署 + 可回退）

| 步 | 交付 | 验收（离线/实机） | 回退 |
|---|---|---|---|
| M0 | `TUNING-2.0.md`、`FogTableCheck`、`TileCost`（已跑）、1024 外数据探针 | 表单调/连续；探针给出 region 覆盖率 | 无代码改动 |
| M1 | diff 调度、三令牌桶、`Mesh.minY/maxY`、修 `tileBlocksHint`/dirtySet | `PolicySim` 8 断言、`VertDump*` 不变 | 单个 commit |
| M2 | 雾 + 圆形边界（只作用 L2/L3） | `FogTableCheck`、实机看 768/1024 外沿 | `round=false`、`fog=0` |
| M3 | L4（cell8，REGION+交界上采样，默认关） | `VertDumpL4`、`LayerStackCheck`、实机开关 | `-Dlodview.l4=false` |
| M4 | L5a/L5b（按高度激活） | `VertDumpL5`、激活表 | `-Dlodview.l5=false` |
| M5 | 几何遮挡 7 档（曲率） | 表驱动 + 实机升空观察 | `-Dlodview.horizon=false` |
| M6 | O1 屏幕深度（perf-only，默认关） | `OcclusionCheck` + 实机帧率 | 默认关 |
| M7 | 收尾：文档、回退演练、multiDraw 评估 | 全检查绿 | — |

### 10.5 风险与封堵

| 风险 | 封堵 |
|---|---|
| 显存爆（4.6k tile） | 全局 400MB 上限 + 超限按层从远到近淘汰 + L5b 高度门控 |
| 主线程尖峰 | 三令牌桶 + 上传限流 + 构建 worker 化（M1 内） |
| 远景色阶/断层 | 上采样只补交界；色阶用雾掩盖；必要时 cell×2 |
| 遮挡误剔（一帧延迟） | 默认关；margin ≥8px；两帧滞回；hardReset 清状态 |
| 缓存读错层 | FORMAT 版本 + cell 校验（已有）+ 单测 |
| 层间缝隙 | 圆形判据统一 + 父级覆盖率谓词 + `LayerGapCheck` |

### 10.6 与旧工作的衔接

- 1.5.0 的 `LayerPlan/LayerStack` 是 M3/M4 的落点；
- 1.4.x 的 `TilePolicy` 扩展成 `withinRadius`（M2）；
- 1.3.x 的 `HorizonCull` 源码不存在，M5 重写（复用 `Mesh.minY/maxY`）；
- 3 份审计（调度/分层/遮挡）的结论分别落在 M1/M3/M5，已并入 9.1–9.10。
## M1-B 审计修正（6eb28f38，2026-12-06）

审计逐行核对后，M1-B 的做法改为三段可独立回滚的提交：

- **C1（事件补齐，尽量零行为）**：lockChanged 按层换算 tile（现在恒 32，L3 收不到编辑）；pplyCacheLoads 消费后入队而不是只 gate.forget；chunkUnloaded 喂 L3；OuterLayer.onChunkLoaded 满 512 时改 overflow 标志而不是静默丢；illSome 返回产出的 key。
- **C2（限流，可一键退回）**：三令牌桶接线 + L3 异步 build + 上传背压；**保留每 tick 重扫做对账**，桶只负责限流。回滚 = 桶容量调到 Integer.MAX_VALUE。
- **C3（纯调度）**：重扫换 64/tick 版本游标 + 1 Hz records 对账；carve 拆独立低频 pass；innerTiles 变化也重置游标。留 -Dlodview.scan=1 老路径一版。

审计确认的四条硬约束：

1. uildOne 里只有 pipeline.build 能搬 worker；equestLoad/ackend.upload/submitSave 必须留主线程，且要给 L3 补 uilding 集合、结果队列、epoch，否则会重复提交、未上传就写盘（OuterLayer.java:259/282/290）。
2. 共用单线程 worker 会让 L3 排在 L2 后面饿死（L2 8/tick、L3 1/tick）；要么 L3 独立队列，要么按层加权。
3. 1 tile = 1024 列，L2/L3 等价，但 L3 一个 token 买 4 倍面积；fill 桶要按“未满足面积/来源成本”分，不能按 tile 平均。
4. upload 字节桶管不住 ensureCapacity/compact 的整 VBO 拷贝（GlRenderBackend.java:180-227、:151）——扩容/压缩要单独记账或当帧停止 drain，否则“限流了照样卡一帧”。

另：ersion == -1 的 tile 要 gate.forget + building.remove，否则 carve 会反复 evict 一个没有 VBO 的 builtVersion。