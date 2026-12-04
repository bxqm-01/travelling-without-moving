# PLAN-1.6 — 视距跟随、传送重置与剩余预算项

基线 1.4.25（`61daafb`）。三件事：①非 32 视距下 L2/L3 之间的空白环；②传送后卸载慢且卡顿；③剩余主线程预算项。
每条都给出「根因 → 方案 → 代价 → 离线验证」，最后统一验收。

---

## A. 视距跟随：空白环

### 根因（已核实）

| 层 | 半径公式 | rd=12 | rd=32 |
|---|---|---|---|
| L2 | `min(24, rd+2)` tile × 32 格（`LodLayer.java:54-56`） | 14 tile = **448 格** | 24 tile = 768 格 |
| L3 | 固定 `768–1024`，`skipTiles=12`（`OuterLayer.java:29-30,62`） | 从 **768** 起 | 从 768 起 |

⇒ 只有 rd≥22 时 L2 才够到 768；rd<22 时 448–768 之间没有任何层。测试一直在 32，所以没暴露。

### 方案（二选一，建议②）

**① 让 L2 填满到 768**（用户直觉方案）
`LodLayer.radiusTiles()` 改为 `max(24, min(24, rd+2))` = 恒 24。
- 代价（rd=12）：L2 tile 672 → 2232（+1560），arena 约 64MB → **214MB**，GEN/region 数据面同步变大。
- 优点：全 cell=1，448–768 段质量最好；口径单一。

**② L3 起点跟随 L2 实际边缘**（建议）
`OuterLayer.skipTiles = min(16, l2RadiusTiles / 2)`（L3 tile=64 格，L2 tile=32 格）。
- rd=12：skip 14/2 = 7 → L3 从 448 起，覆盖 448–1024。
- rd=32：skip 24/2 = 12 → 与现状完全一致（无需回归测试 32 视距）。
- 代价：L3 tile 560 → 920（+360），arena 约 **+35MB**；448–768 段是 cell=2（2 格采样），远看无差别。
- 风险：L2/L3 交界要留 1 tile 缓冲防 z-fight（`skip-1`），与现在 768 的处理相同。

**建议②**：以 1/4 的内存代价解决全视距，且 32 视距行为不变。若你坚持 ①，可先做②、后续把 L2 的 `maxRadius` 调大即可，不需改代码结构。

---

## B. 传送：卸载慢 + 卡顿

### 根因（已核实）

1. `evictBeyond`（`LodRuntime.java:928-941`）**每 tick 遍历全部 tracked/built/failed**，一次传送通常有 1500–2500 个 tile 同时越界 ⇒ 同一 tick 内 2000 次「`gate.forget` + `filler.forget` + `store.removeTile` + `backend.dispose`（GL 删除）」，这就是那一下大卡。
2. 每 tick 还要 `new LinkedHashSet` 复制 3 个集合（4000+ 条）再遍历，平时 0.3–0.6ms，传送时叠加。
3. L3 的 `build` 同步在渲染线程（`OuterLayer.java:184` 一带），传送后新区域每个 tick 都要付 0.2–0.8ms。
4. 传送后 GEN 队列要重新枚举 64 区块半径（`refill` O(R²)），与卸载尖峰撞在同一帧。

### 方案

**B1 传送走硬重置（主修）**
判定沿用现在的 `jump > 64` tile，动作改为：
```
backend.disposeAll();            // 1 次 glDeleteBuffers + 1 次 glDeleteVertexArrays
store.clear();                    // 新增：清 tiles（O(1) 丢 map）
filler.clear(); gate.clear();     // 新增/复用
DIRTY_TILES/QUEUED.clear(); carveSeen.clear();
outer.reset();                    // 清 store/filler/gate/arena/dirty
scanWalk/preheat 游标重置
```
- 代价：传送后 1–2 秒画面靠磁盘缓存重建（缓存命中时很快），旧区域数据丢弃。
- 收益：2000 次 GL 删除 → **2 次**；tick 尖峰消失。
- 回退：保留现有增量路径，加开关 `-Dlodview.hardReset=false`。

**B2 常规卸载加预算 + 远优先**
非传送的逐帧淘汰改为：每 tick 最多删 256 个，且按 Chebyshev 从远到近；集合容器复用（成员 `LinkedHashSet` + `clear()`）。
- 平时几乎无感；远距离飞行时也不会一帧删几千。

**B3 L3 build 挪 worker**
快照与 `int[1156]` 环高已冻结；照 L2 的 `drainMeshResults` + 版本比对，上传仍回渲染线程。前置条件已满足（1.4.25 修了 `store.cell()`）。

**B4 refill 限流**
传送后第一次 `refill` 只装 `PENDING<64` 的一小批，之后每 tick 增量；避免 16k 区块一次性入队造成的 mspt 尖峰。

---

## C. 剩余预算项（与 B 并行）

| # | 改动 | 预期 |
|---|---|---|
| C1 | `evictBeyond` 4 tick 一次 + 复用容器 | −0.2～0.4 ms/tick |
| C2 | `OuterLayer` 淘汰不复制 `trackedTiles()` | −0.1～0.3 ms/tick |
| C3 | `refreshNearest` 4/5tick → 2/10tick | 站定重建 16/s → 4/s |
| C4 | L3 探针挂 `debugHud` 后 | 去掉 10s 一次的 1024 列尖峰 |

---

## D. 实施顺序与验证

顺序：**A②（1 天）→ B1（硬重置）→ B2 → C1/C2/C4 → B3 → B4**。
每步单独 commit；`VertDump = 17346 / ec205625…` 必须不变。

离线验证：
- A：新增 `scratch/LayerGapCheck`——对 rd ∈ {6,8,12,16,22,32} 计算 L2 覆盖与 L3 skip，断言「L2 外沿 ≥ L3 内沿 且 间隙 = 0（允许 1 tile 缓冲）」。
- B1：`scratch/ResetCheck`——构造 2500 个 tracked，调用 reset 后断言 store/filler/gate/arena 全空、O(1) 路径被走到（用计数桩）。
- B2：`EvictCheck` 扩「远优先 + 每 tick ≤256」两项。
- C：`Diag` 打印的 `fill/brd` 对照。

实机判据（一轮就能看完）：
1. rd 调到 8/12/16，L2/L3 之间**无空白环**，且 32 视距画面与 1.4.25 逐像素级一致（至少截图对比）；
2. 传送后 0.5 秒内不再有 >50ms 的 tick 尖峰，`evict` 不再一次性暴涨；
3. `build=`（真实值）< 60/s、`fill=` 均值下降。

---

## E. 不做

- 不给 L3 加独立线程池（共享 meshPool 足够）。
- 不改 `LayerLayout.DECLARED` 的链（L3 end=2048 是 L4 的锚点，等布局整体重排）。
- 不在传送时保留旧区域数据（那是“慢”的来源；缓存文件已经保留，重进可复用）。
