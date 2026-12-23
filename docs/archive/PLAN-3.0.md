# PLAN-3.0：加载同步、墨水式需求与整体收口

> 状态：**待用户确认**（本文件是立项稿 + 理论审计对象；确认前不改行为代码）
> 基线：`baseline-1.3.15`；当前部署 1.5.15（`bcf6418`）
> 原则：**不做主动删除**——现有加载/淘汰路径在替代品通过对照验证前一律保留；新增能力默认关闭、可一键回退。

---

## 0. 本稿整合了什么

| 来源 | 内容 | 本稿落点 |
|---|---|---|
| PLAN-2.0 v5 | 层表、雾/圆边界、M0–M7 | P6（后置） |
| 用户 12-06 反馈 | 卡顿=GEN 雪崩；要设计级方案 | P1/P2 |
| 用户 12-06 追加 | 墨水/热力图、待得越久越远、收敛 | P4（已备基元） |
| 用户 12-06 追加 | L2/L3 加载不同步 | P2（本轮重点） |
| 用户 12-06 追加 | 加载机制不要主动删除 | 全文约束 + P5 |
| 审计遗留 | 遮挡 5×5 扇区 + 两次信号 | P3 |
| 审计遗留 | C3 对账、C2 预算、L3 512 丢弃 | P1（收口） |

**不在本稿**：multiDraw 合批（冻结，需实机逐帧看）、L4/L5 真正接入（P6 之后）、地平线 GPU 查询（冻结）。

---

## 1. 现象与假设（L2/L3 不同步）

**现象**：L2（0–768）几十秒内成形，L3（768–1024）要几分钟到十几分钟，且是“零散冒出来”而非从内向外推进。

**结构性原因（按贡献排序）**：

1. **数据源成本差 16 倍**：L2 tile=32 格=2×2 区块；L3 tile=64 格=4×4 区块，且 768–1024 环带通常没有 region 覆盖，**每个 L3 tile 要 16 个区块现生成**。L2 近处直接吃 region/live，几乎零等待。
2. **同一个 GEN 半径**：`RADIUS_CHUNKS` 为 L3 提到 64（16641 区块），其中大部分是给 L3 的；而 L2 只需要到 768（48 区块）。两者共用 `RADIUS_CHUNKS`，L2 的完成不受“L3 是否就绪”影响，L3 的进度却被 L2 邻近区的生成顺序挤压。
3. **优先级只看距离**：`refill` 从近到远塞 GEN，L3 环带在 48–64 区块，天然排最后；双带只缓解了出队，没解决“L2 永远先满、L3 永远后补”的观感。
4. **构建/填充预算不对称**：L2 fill 6/tick、build 8/tick；L3 fill 2/tick、build 1/tick（主线程已挪 worker 但预算仍是 1）。L3 tile 数量 512，按 1/tick 也要 8 分钟才首次铺满。
5. **L3 首轮空数据被 `FILLED` 钉死**：`fillTile` 写 0 列不再标 FILLED（1.4.3 已修），但重试要等 `retryAt`，首次扫描窗口一旦错过，补块靠 60 tick 退避，观感就是“零星冒”。

**结论**：不同步不是单个 bug，是「L3 的数据源贵 16 倍 + 预算只有 L2 的 1/4 + 排序永远最后」三者叠加。修法必须同时动“成本、预算、顺序”，只调一个不会同步。

---

## 2. 设计（四条主线）

### P1 需求层（Demand，观察 → 接管）

- `DemandSet`：每层当前“该有数据”的 tile 集合 = 视锥可见 ∧ 未被遮挡 ∧ region 未覆盖 ∧ 在驻留半径内。
- `DemandPlanner`：`needed = DemandSet − 已有 − 在途`，按 `热度 ↓, 距离 ↑` 排序；每秒发出量受 `RateGovernor` 限制。
- `RateGovernor`：`issue/s = clamp(base, min, max) × f(mspt, heapFree)`；mspt 超阈值自动降。
- 顺序：**观察版**（只算 `needed/wouldIssue` 打日志）→ 对照 3 场（站定/移动/传送）确认 `needed ≪ 现请求量` → 再接 refill。
- 现有 `refill` 保留，`-Dlodview.demand=false` 时仍走旧路径。

### P2 L2/L3 同步（本轮重点）

> 审计修正后的真正根因（按贡献）：**① L3 环带根本没进 GEN 队列**——`refill` 用 `REFILL_CAP=8192` 从 ring 0 往外扫，rd=12 时 12..47 环已有 8496 个，外带 48.. 一个都进不来（`LodGenQueue.java:54,349-389`）；**② 共用单半径**：`setGenRadius(64)` 把 `RADIUS_CHUNKS` 顶到 64，L2 的 0–768 与 L3 的 768–1024 共用一张网；**③ 预算倾斜**：L2 先取 4 个 fill、build 可吃满 8，L3 拿残渣（`LodRuntime.java:705-706,726-783`、`OuterLayer.java:280,311-327`）；**④ L3 tile 需 16 区块现生成**，L2 近处吃 region 近乎零等待。

1. **给 L3 独立 refill 通道 + 双半径**（前置）：`QUEUE_L2`（0–48 区块）与 `QUEUE_L3`（48–64 区块）分开枚举、分开限额；`setGenRadius` 改为 `setRadii(l2Chunks, l3Chunks)`；这是 P2 其它项生效的前提。
2. **扇区优先**：16 方位，正前 ±45° 先补；`weight` 改成“先扇区、后距离”的乘性因子；转头按 16 扇区量化成事件（原地转头不触发 `sort`，必须加信号）。
3. **预算按份额 + 保底**：启用 `WorkBudget.reserveBuild(2)` 给 L3 保底；L2 fill 上限 6、L3 fill 4（把现在每 tick 白扔的 2 个捡回来）；**fill 计量从 tile 改列**，否则 4 个 tile = 4096 次 `supplier.column`/tick 全在客户端线程。
4. **先窄后宽**：L3 初始只画到 896（skip=12→radius=14），覆盖率达 95% 后按 `SettleCurve` 扩到 1024；覆盖率读数用 `Reconciler.scanBook` 的期望域 + `columnsWithData==1024`，不用 `version>=0`。
5. **过渡带**：优先用方案 A——`borders()` 在 768 边界跨层读 L2 的真实列（只影响墙高，不写 store、不进缓存）；方案 B（L2 最外环多填到 800）作为后备。**不做整环上采样**。
6. **L3 分档暂缓**：审计确认“同层混 cell”不可行（`MapLodStore.cell` 是 store 级 final），要分档必须拆成两个独立 Layer 并按层 index 查表（涉及 `byCell` 三处、缓存按 cell 分发、检查器大面积改动）。本轮**不做 766–896/896–1024 分档**，先靠 1/2 解决观感。

### P3 遮挡（三阶段 + 两次信号）

- 5×5 区块 × 16 方位扇区的地平线仰角表（内存 ~1.6KB）。
- 阶段 1：只统计 `hc=`（不剔）；阶段 2：只挡绘制；阶段 3：挡加载需求。
- 卸载/降级一律“两次信号”：第一次记候选，隔 ≥N tick 第二次仍成立才动作；中途有反向信号则撤销。
- 不删数据，只停止请求与绘制（与“不要主动删除”一致）。

### P4 墨水式驻留（基元已就绪）

- `SettleCurve` 给“允许半径”：`R(t)=min(Rmax, Rmin·(1+0.5·ln(1+t/60s)))`，前快后慢。
- `HeatField` 给“优先级”：中心 +4/中环 +2/边缘 +1，封顶 1000。
- 规则：**只有热度 ≥ 阈值的 tile 才进入 DemandSet**；半径随驻留增长，但增长被“当前半径覆盖率 ≥95%”闸门限制——铺满了才允许外扩，天然收敛。
- 换区域：热度按“离开时长”缓慢衰减（可选，先不做），避免换地方后旧热区抢预算。

### P5 生命周期（传送/换世界）

- `epoch` 代次：传送/换维度自增，在途 GEN/缓存请求回来直接丢弃。
- 硬重置只清“内存中的渲染数据”，**不动磁盘缓存、不删 region**。
- 淘汰保持“外侧 + 超预算”才删，不做按时间主动删。

### P6 观感收口（后置，需实机）

- 雾 `H=5120` + 每层 12% RGB 边缘淡出（alpha 是 packed light，不能用）。
- 圆形边界只用于 `drawVisible`，数据仍方形。
- L4/L5 只读 region，不触发生成。

---

## 3. 里程碑与验收

| 步骤 | 内容 | 离线验收 | 需实机 |
|---|---|---|---|
| D0 | 诊断探针：L2/L3 各自 `have/need/fill/build/draw` 曲线 + GEN 每秒区块数 | 编译 + 日志字段 | 是（3 分钟） |
| P1-a | `DemandPlanner` 观察版（只打 `needed/wouldIssue`） | 单测 + 不变量 | 是 |
| P2-a | L3 扇区优先 + 复用 L2 区块 + 2:1 交错 | `LayerGapCheck`/新 `SectorPlanCheck` | 是 |
| P2-b | L3 先到 896，按覆盖率/驻留扩到 1024 | `SettleCurve` 扩展检查 | 是 |
| P1-b | 切 refill 到 planner + 速率反馈 | 对照 3 场 | 是 |
| P3-a/b/c | 遮挡统计 → 绘制 → 加载 | `HorizonCheck`/`OcclusionCheck` | 是 |
| P4 | 热度闸门 + 驻留半径 | `GrowthCheck` 扩展 | 是 |
| P5 | epoch 取消 + 重置 | `ResetCheck` | 是 |
| P6 | 雾/圆边界 | `FogTableCheck` 扩展 | 是 |

**门禁（每步）**：`build.ps1 -Check` 全 PASS；`VertDump`/`VertDumpL3` 逐位不变（视觉项除外）；单独 commit；部署后停等实机。

---

## 4. 不变量（防复发）

- I1 渲染需求 ≠ 生成请求，必须有 planner。
- I2 任何队列有界，丢弃可观测。
- I3 速率由能力（mspt/heap）反馈，不由半径决定。
- I4 世界切换使在途请求失效（epoch）。
- I5 数据方形、绘制圆形。
- I6 不做主动删除；淘汰只在“外侧 + 超预算”发生。
- I7 每个新机制默认关闭、可单独回退。

---

## 5. 风险

1. L3 分级精度会让 896–1024 的接缝出现 1–2 格台阶（观感需确认）。→ **已删**：本轮不做分档，避免 `byCell`/缓存串层。
2. 过渡带上采样可能遮住真数据到达（需“真数据优先替换”）。→ 改为只跨层读边界墙高，不写 store。
3. 扇区优先在玩家转头时可能抖动（用 16 扇区量化 + 20 tick 滞回）。
4. DemandPlanner 接管后，若需求集合漏项，会出现“永远不加载”的静默空洞（用 1 Hz 对账兜底）。
5. 预算提升会短期增加 mspt（用 RateGovernor 上限约束；fill 计量改列）。

---

## 6. 理论审计修正（2026-12-06，两份只读审计）

### 6.1 必先修的现存缺陷（与 P1 无关，今天就成立）

| 缺陷 | 证据 | 症状 | 处理 |
|---|---|---|---|
| L3 不处理 unload，LIVE 永不降级 | `LodRuntime.java:980-995` 只对 L2 demote；`OuterLayer` 无 onChunkUnloaded | 卸载区块的 LIVE 列压住 REGION/GEN ⇒ 永久鬼影 | P0：unload 转发 LayerStack，各层 demoteLive + 清 built |
| L2 `RecordStore` 永不 remove | `RecordStore.java:82-87`、`:141-143` 仅 OuterLayer:355 调用 | 走过的 tile 永久留条目（100 万格≈150MB） | P0：淘汰路径接 `records.remove` |
| `LodGenQueue.STEP` 不进 prune | `prune` 六阶段不含 STEP（`:438-489`） | 长线数十 MB | P0：STEP 纳入轮转 |
| `LodCacheStore.LOADED` 无背压 | preheat 12/tick、drain 4/tick（`LodRuntime.java:1368,1308`） | 净 +8/tick，单世界≈22MB，往返会重复灌 | P0：生产>消费暂停 preheat；`release` 不清 TRIED |
| 缓存只写“空列” | `applyCacheLoads` `if(!store.has)`（`:1308-1346`） | 盘上 GEN 进不来，远处一直是插值 | P1：改成“来源可信度低于缓存才写” |
| 传送只认 >2048 格 | `:664-670`（64 tile ×32） | 1000/2000 格传送不清，慢淘 19s，ABA 风险 | P5：条用 `epoch`，不再看阈值 |
| 亮度切换保留 failed | `cycleLightBoost` 清 built 不清 failed（`:420-439`） | 切 F6 后一小片永久缺失 | P0：clearBuilt 同清 failed |
| 转身不是事件 | tick 只看坐标（`:658-660`） | 原地转 90°，新视锥区 1–10s 空白 | P1：yaw 量化 16 扇区当事件 |
| 连服方块变化收不到 | `LodSystem.java:56-61` 用的是服务端事件 | 连服挖放 LOD 不更新（单机测不出） | P4：1 Hz 抽样复检近处 3×3 tile |

### 6.2 需求模型的两处设计修正

- **热度不能只存在“相对中心”数组里**：`HeatField` 是 `int[side²]`，回 A 后从 0 重算 ⇒ 往返两地两边都不涨。改成世界坐标（或 16×16 tile 粗网格）键控，驻留用“该区域累计停留”。
- **覆盖率闸门不能用 `version>=0`**：`fillTile` 允许“有数据但无新写入”标 FILLED，半空 tile 也算完；且边界/多人服的不可用 tile 永远 version<0 ⇒ 覆盖率永远 <95%，半径永不增长。改成 `Reconciler` 期望域 + `columnsWithData==1024` 的占比，并把 need 分 `UNAVAILABLE / PENDING`。

### 6.3 两次信号的安全间隔

20 tick（1 s）为下限：对账周期 20 tick；1s 内鞘翅最多 30 格 < 1 tile；两次信号必须**不同来源**（unload + 不在 loaded 集合），PENDING 期间照常请求与绘制，只有 HIDDEN 才停。

### 6.4 检查器缺口

必须新建：`OcclusionCheck`、`ResetCheck`、`HorizonCheck`（源码已丢，只剩 class）、`DemandSetCheck`（口径差分）、`CellTierCheck`（若做分档）、`LayerUnloadCheck`。
必须参数化：`LayerLayoutCheck`、`LayerGapCheck`、`LayerStackCheck`、`FogTableCheck`、`BudgetPolicyCheck`、`GrowthCheck` 里写死的 768/1024/1024 列/cell=2 断言。
`build.ps1 -Check` 目前只跑 15 个，`VertDump`/`VertDumpL3`/`LayerLayoutCheck`/`LayerSpecCheck` 不在门禁里 → P0 一并纳入。

### 6.5 审计给出的“只做三件事”

1. 补元数据回收（RecordStore.remove、STEP、LOADED 背压）。
2. L2 引 epoch + L3 unload 降级 + need 分 UNAVAILABLE/PENDING + 转身扇区事件。
3. 先建验收（Horizon 源码、Occlusion、Reset、DemandSet 差分、-Check 参数化）。

本稿把这三件并入 **P0**（先做，零观感变化），再接 P1/P2。
