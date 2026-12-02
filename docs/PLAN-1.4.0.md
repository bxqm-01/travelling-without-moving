# 1.4.0 落地方案（层 = 配置，管线 = 唯一实现）

状态：用户 2026-12-02 批准。基线 `baseline-1.3.15`（`3e38a96`），分支 `release/1.4.0`。

## 0. 原则

1. **层是数据，不是代码**：新增层级 = `LayerSpec` 表加一行（可选一个 `LayerPolicy`），不新增管线副本。
2. **唯一取数口**：`LodSource.produce(wx,wz)`；region / GEN / live 都实现它，层不知道数据来自哪。
3. **记录是主线程独占的调度态**：worker 只吃不可变 `Snapshot` 深拷贝 + 主线程预采 `ringH`，绝不读 `Record`。
4. **删除只有一个入口**：`Evictor.evict(key, reason, dropData)`；内圈不删数据，只有换世界才允许“全零”。
5. **预算按 tile**：`fillTile` 的最小单元是整块（1024 列），不按列切；层间用 `budgetShare` 分配，粗层不能饿死细层。
6. **验收靠字节**：L2 与 `ParityBaseline`（含墙/裙边）顶点逐位一致；`MeshHash` 只作辅助。

## 1. 结构

```
LayerSpec   { id, cell, startBlocks, endBlocks, budgetShare, policy }
Record      { key(layer|cell|tx|tz), state, dataVersion, meshVersion, slot, topY, retryAt, lastSeen }
LodSource   { ColumnView produce(int wx, int wz); }
Pipeline    { fill(record, source) -> Snapshot; build(snapshot, int[] ringH) -> Mesh; }
Scheduler   { layers -> (layer, ring) 队列, 预算拆分, 提交到共享 worker 池 }
Evictor     { evict(key, reason, dropData); }
LayerPolicy { onFill, onCovered, aggregate, cullMargin; }   // 默认实现覆盖细层
```

`Record.key` 位布局：`layer(3) | cellLog2(3) | tx(28) | tz(28)`（世界限度 ±2^27 格，足够）。

## 2. 步骤

| 步骤 | 内容 | 验收 | 回滚 |
|---|---|---|---|
| P0 | 修 `StoreCheck`（S0 删了监听器）；基线指标换 `ParityBaseline`；确认现有检查全绿 | `ParityBaseline` 输出记录进文档 | 单提交 |
| P1 | `TileKey` + `Record`（仅主线程调度态）+ 单 map；`store/filler/gate/ranges` 的 per-tile 字段并入；`LodStore` 签名不变 | L2 顶点逐位一致 | 单提交 |
| P2 | `Evictor(key, reason, dropData)`；内圈/半径/换世界三类 reason；补 cache TRIED、static 队列、uploadFailLogged | 按 reason 断言；换世界全零 | 单提交 |
| P3 | `Scheduler`：`RingWalker` 近→远、tile 预算 6–8、层间份额；34×34 环高按 tile 缓存 + 邻居 version 失效 | tick ≤2ms，`fill=` 稳定 | 单提交 |
| P4 | HUD 增量计数、5Hz 采样；`stats()` 不再每帧全表加锁 | 帧耗时不升 | 单提交 |
| P5 | 独立分支：clipmap 设计（聚合规则/缝合/缓存格式）→ 离线误差 ≤1 格 → 实机 | 设计评审通过 | 不合并 |

## 3. 明确不做

- 四叉树索引、平衡树、可持久化线段树（访问模式是点查 + 有界全扫，哈希足够）。
- GPU-driven / multiDraw（draw call 不是当前瓶颈，且不可离线验证）。
- 两套层逻辑副本（1.3.0 的 L3Layer 已证明代价：14 组重复、5 条删除路径不一致）。

## 4. 已知前置坑

- `scratch/MeshHash.java` 用两参 `build`，不画墙/裙边 ⇒ 不能单独作为一致性证据。
- `scratch/StoreCheck.java` 仍调 `addListener/removeListener`（S0 已删）⇒ 当前编译失败。
- 缓存文件名与头部无 layer/cell（`LodCacheStore.java:123`、`LodCache.java:24-33`）⇒ P1 起键必须带层。
