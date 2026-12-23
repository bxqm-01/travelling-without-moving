# LodView 1.3.14 优雅度复评（2）

> 对象：`lodview` HEAD `2f52c88`（1.3.14-beta）
> 方法：静态阅读 `ColumnPipeline` / `GlRenderBackend` / `LodRuntime` / `RadialCull` /
> `MeshOptions` / `LayerLayout` / `VertexLayout` + grep 核对旧结论；**未编译、未运行**。
> 对照基线：1.2.49 那次评审（6.8/10，见 `REVIEW-1.2.49.md`）。

## 0. 一句话

**7.4/10。** 骨架仍是最优雅的部分，内存与线程纪律这一版明显变好；
唯一的优雅度倒退是：`ColumnPipeline` 的“纯函数”承诺被两个静态开关打破。

## 1. 分数

| 维度 | 1.2.49 | 1.3.14 | 依据 |
|---|---|---|---|
| 分层与契约 | A− (7.5) | A− (7.2) | 新增层表加分；管线纯函数被开关破坏减分 |
| 内存/线程纪律 | B (7.0) | B+ (8.0) | 1.3.0–1.3.7 回收链完整，注释自洽 |
| 卫生（死码/格式/注释） | C (5.5) | B− (6.5) | 死码清零；新增重复代码与注释腐烂 |
| 可验证性 | B+ (7.8) | A− (8.2) | 三个新 check 覆盖新原语，不依赖 MC 类 |
| **总分** | **6.8** | **7.4** | |

## 2. 变好的地方

1. **内存从“补丁”变“源头治理”**（1.3.0/2/3/7）
   - 原地覆盖旧槽位：`GlRenderBackend.java:120`（新数据塞得进旧槽就写回原偏移）
   - 槽位 25% 余量：`:126`（顶点数抖动不再整块重追加）
   - 空洞回收：`:139` 触发 + `compact()` `:398-443`，按偏移升序 GPU 拷贝
   - 删掉 240MB per-tile 副本，只留 ≤8MB 暂存：`:155-161`
   - mesh 建在堆上：`ColumnPipeline.java:152-158`（避免直缓垃圾）

2. **异步闭环**：`meshPool` 单线程 + `building` 去重 + `meshResults` 队列；
   上传按版本丢弃过期结果（`LodRuntime.java:502-510`、`:571-573`）；构建失败记版本不再重试（`:568`）。

3. **上轮评审按优先级落了**：`refitFar`/`probeBob` 已删；`System.out` 清零；
   `State.values()` 只剩两处且都缓存；`RadialCull.Frame` 每帧预计算（`RadialCull.java:83-103`），
   javadoc 记录了 `m20` vs `m02` 的实测证据与 float 舍入顺序。

4. **新原语都先配离线校验**：`scratch/GreedyCheck`（面积不变）、`LayerLayoutCheck`（坐标往返）、
   `VertexPackCheck`（12B 往返）。

## 3. 没变好 / 新增的不优雅

### ① 最刺眼：管线纯函数契约被静态开关破坏
- `ColumnPipeline.java:123` 读 `MeshOptions.GREEDY_TOP` 决定几何
- `:173`、`:443` 读 `MeshOptions.LIGHT_BOOST`
- 类注释 `:16` 仍写“纯函数”
- ⇒ 同一快照 + 同一 options 可产出两种字节流；该层唯一可离线回归的性质失效

顺带产生重复代码：
- 逐列版墙面 `:206-239` vs 贪心版墙面 `:357-390`（四个 case 逐字重复）
- 光照补偿 `:173-180` 与 `alphaOf()` `:441-452` 两份

### ② 贪心路径每次 build 都分配
`new int[1024] alphas`（`:270`）、`boolean[1024]` 两遍各一次（`:277`、`:313`）、
每个矩形 `new int[]{...}`（`:437`）。

### ③ S3/S4 未落
`LodTileFiller.java:133`、`:213`、`LodRuntime.java:887` 仍逐列 `setColumn`（每 tile 1024 次加锁）。

### ④ 全局可变状态变多
`LIGHT_BOOST`、`GREEDY_TOP`、`CULL_RADIAL`、`depthA/depthB`、`enabled`、`DIRTY_TILES/QUEUED`，
加三个只增不减的累计计数（`MESH_BYTES/BUILDS/GREEDY_RECTS`）——HUD 的 `merge=%` 是自启动累计值，
不是当前状态。

### ⑤ 老问题原样还在
`tickCounter` 同 tick 自增两次（`LodRuntime.java:524`、`:533`）；
格式瑕疵三处：`LodRuntime.java:276`、`:600`、`GlRenderBackend.java:337`（javadoc 孤悬），
`ColumnPipeline.java:248-254`（`wallBottom` 注释漂到 `buildGreedy` 头上）。

### ⑥ `LodRuntime` 仍 917 行上帝对象
内部方法切分变好，但同时管 HUD/矩阵/深度重映射/缓存 IO/淘汰/失败恢复。

### ⑦ `LayerLayout` 只有 HUD 在用
`LodRuntime.java:262-263` 每帧两次 `active()`（每次 `new Layer[]{...}`）；
`byCell/forRadius/coveredByInner` 未接线；而采样环仍用 `MeshOptions.DEFAULT.cell()`（`:485`）
⇒ **cell 有两个来源**，L3 接线前必须统一。

## 4. 如果只动三处

1. `MeshOptions` 加 `greedyTop`/`lightBoost` 字段，管线只读 `options`（恢复纯函数，行为不变）。
2. 抽 `emitTop`/`emitWall`，逐列版与贪心版共用（消掉 140 行重复，靠 GreedyCheck 保底）。
3. `tickCounter` 拆成两个字段 + `setColumns` 批量写（前者是频率减半的 bug 级）。

## 5. 遗留

- 贪心顶面在接缝/色差上是否肉眼无差：**必须实机**，GreedyCheck 只证面积不变。
- 本轮未读 `LodCompositor`(160)、`LodTileFiller`(290)、`MapLodStore`(234) 的 1.3.x 增量。
- `multiDraw`（BATCH-PLAN 步骤 B）仍未做，属既定路线，不计退步。

---
（2）2026-12-01
