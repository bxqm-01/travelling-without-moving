# LodView 机制逆向（v1.2.18 快照）

> 目的：把“症状 ↔ 机制 ↔ 不变量”固定下来，避免下次重写时又把修好的东西丢掉。
> 依据：两个只读子代理对当前代码的逆向（数据生命周期、几何边界），结论带 file:line。
> 渲染矩阵/深度一节待第三份报告补齐（标记 TODO）。

## 1. 一帧的总流程（现有实现）

```
ClientTick (LodRuntime.tick)
  ├─ 计算 centerTile = (⌊px/32⌋, ⌊pz/32⌋)、R = min(24, max(2,rd)+2)   LodRuntime:280-286
  ├─ 0) 释放：builtVersion 里 |dx|>R+2 或 |dz|>R+2 → dispose + removeTile  :291-303
  ├─ 1) 填充：fillSome(filler.fillTile) 每 tick 6 个 tile                  :306
  ├─ 2) 脏队列：ChunkEvent.Load 标记的 tile，每 tick 6 个                   :400-417
  ├─ 3) 构建：每 tick ≤8 个 tile；version 未变则跳过                        :320-351
  └─ 4) 刷新：refreshNearest 每 5 tick 取固定 4 个                           :424-438

RenderLevelStage (AFTER_SOLID_BLOCKS 或当前注册阶段) → LodRuntime.onRenderLevelStage
  ├─ beginIfNeeded(FBO) → GlRenderBackend.draw(frustum) → 每 tile vb.drawWithShader
  └─ endPass → AFTER_CUTOUT_BLOCKS 合成 lod_composite（逐像素距离比较）
```

## 2. 数据来源与优先级

| 源 | 条件 | 高度 | 颜色/光 | 写入者 |
|---|---|---|---|---|
| LIVE | 区块已加载且 h>minY+1 | WORLD_SURFACE | 贴图平均×tint + 真光 | 客户端 tick（filler） |
| REGION | 存档 mca 命中（异步 IO） | 存档 Heightmaps | 存档色 + 0x0F | IO 线程 → 缓存 |
| GEN1 | 距玩家 chunk Cheb≤24 | 生成区块 | 服务端光 + 下探色 | 服务端 LodGenQueue |
| GEN2 | ≤64 | 同上，2 格采样 | 同上 | 同上 |
| GEN | >64 | 8 格采样 | 同上 | 同上 |
| INTERP | 前三者皆 NONE 且四邻≥2 | 邻均 | 邻均 | filler（仅 tile 内） |

## 3. 边界规则（互相矛盾的四套口径）

1. **填充/建 mesh/淘汰**：以 tile 为单位的 Chebyshev 方格；R=min(24, max(2,rd)+2)。`LodRuntime:286,306,292-303`
2. **内圈挖空**：先 `max<rd/2` 预检，再 `tile 中心` 到玩家欧氏距离 < rd*16；整 tile 丢弃，不逐列裁。`LodRuntime:325-337`
3. **生成队列**：refill Cheb≤64 chunk，skip Cheb<rd；prune 欧氏 89.6 chunk。`LodGenQueue:269-305,322`
4. **合成让位**：逐像素 `lodDist > vanDist - 0.5` 丢 LOD。`lod_composite.fsh:31`

> 结论：内圈是“玩家圆 + 中心采样”，外层是“tile 方格 + 中心吸附”，形状/原点/采样点都不同。

## 4. 症状 ↔ 机制（已确认）

| 症状 | 机制 | 位置 |
|---|---|---|
| 三角/弧形缝 | 内圈整 tile 按中心丢，tile 角落到原版 far/视锥之外；旧 v1 是“四角全在圆内才挖” | LR:325-337 |
| 十字/框状墙 | 邻居 NONE 一律画 24 格裙边；四个有数据 tile 各画一面向，拼成框 | CP:230-242 |
| 沿 tile 边竖缝 | INTERP 不跨 tile，边列 n<2 保持 NONE，邻 tile 当 NONE 画裙边 | LF:142-159；CP:237 |
| 层状/台阶 | GEN 采样 2/8 格 vs mesh 1 格；GEN8 滞后可写进中景 | LG:205-215,246-248 |
| 8×8 色块 | 同 cell 所有列同值 + 色只用一次采样 | LG:205-215 |
| 走回去没 LOD | `filled` 只增不清 + store 按半径淘汰 | LF:187,214；LR:292-303 |
| 迟到的数据不出现 | MISSING 永不过期；异步结果只进 CACHE 不触发重建 | RS:73,203-227 |
| 上传失败留空白 | 上传失败仍写 versions/builtVersion，无版本变化则永不重试 | GRB:142-145；LR:368 |
| 高度/颜色抖动 | INTERP 覆盖已有 LIVE/REGION；数据源切换 ±1 格 | LF:105-184 |
| 跑动时整层上下浮/翻层 | 合成阶段从含 bob 的投影反解 near/far，VanFar 随步频在 2046–9321 摆动，阈值每步翻转 | `LodCompositor:132-144`（1.2.19 已改常量） |
| 边界带 LOD 压地形 | 原版 far=rd×64，深度重映射/解码误用 rd×16，LOD 距离被压在 ~512 | `LodRuntime:173`（1.2.19 已改） |

## 5. 不变量（下一步修复的验收条件）

- **I1 单一口径**：填充、内圈、淘汰、生成必须用同一距离函数；同一条列不得被两侧同时放弃。
- **I2 不围框**：缺数据不得以 24 格裙边围成闭合框；裙边只允许出现在外边界。
- **I3 同源**：相邻 tile 对同一列的 h/rgb/light 必须来自同一源、同一版本。
- **I4 墙同版本**：墙的邻居高度必须绑定本 tile 快照；邻居后更需触发重建。
- **I5 闭合**：fill R、build R、evict R+2 必须闭合，不允许“填了不淘汰、淘汰了不重填”。
- **I6 采样一致**：数据 cell ≤ mesh cell；LOD 半径内禁止 2 格/8 格源。
- **I7 可审计**：一次修复必须能用离线扫描或日志断言证明，不靠肉眼。

## 6. 建议修复顺序（每步一个 commit + 离线/日志证据）

1. **补双弃（I1/I2）**：内圈改逐列圆裁剪；裙边只在外边界画；INTERP 跨 tile 至少一层。
2. **闭合半径（I5）**：filled 随淘汰失效；evict 与 fill 同半径同判据。
3. **采样一致（I6）**：LOD 半径内只用 GEN1（1 格）；GEN2/GEN 只在半径外。
4. **迟到的数据（R2/R9）**：MISSING 过期 + 异步完成标脏；上传失败不写 builtVersion。
5. **矩阵/晃动**：待渲染报告，按“bob 只出现一次”收敛。

## 7. 离线验证（设计）

- `scratch/CoverageCheck.java`：输入 rd/玩家坐标/源覆盖表，复刻内圈与 tile 规则，逐列断言 `C_lod ∨ C_van`，输出 abandoned 列及原因（内圈/R 外/tile 内 NONE/源 NONE）。
- 墙检查：每 tile 边界重算四向 bottom，统计双画、双不画且 h 不等、四邻 NONE 的裙边数。
- 分辨率检查：统计 48 chunk 内 GEN2/GEN cell 数，必须为 0。
- 数据取证：日志需同时带坐标、来源、版本（当前日志缺失，需补字段）。
