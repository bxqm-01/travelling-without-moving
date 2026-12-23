# LodView v2.0 归一化方案（草案，待批判）

目标（用户原话）：把复杂逻辑合并、归一化、统一集中管理，“省得每次一推论就要找到许多个模块”。
硬约束：**行为不变**（画面、性能、加载速度不能倒退）；每一步可单独部署、可回滚。

## 一、现状问题（审计中，待补全）

1. **同一语义多份实现**：地表高度/取色/tint/光照/自发光在 LIVE、REGION、GEN 各写一份。
   - `BlockColor.surfaceY`（4 格下探）与 `RegionSampler.readChunkData` 里另有一段 4 格下探（`RegionSampler.java:300`）。
   - `LodGenQueue` 又有自己的高度/取色/光照写法。
2. **调度分散**：`LodRuntime.tick` 里依次 `fillSome` → `refreshNearest` → `drainDirtyTiles` → 重建 → `evictBeyond`，各自的去重/预算/顺序互不知情。
3. **反射桥**：`McColumnSupplier.of` 用反射拿 `RegionSampler.sample`（包私有 + 旧文件限制的产物）。
4. **薄包装**：`ChainSupplier`、`McColumnSupplier` 只是把三路拼起来，没有独立价值。
5. **状态分散**：`tiles / DIRTY_TILES / QUEUED / filled / covered / CACHE / PENDING / MISSING / tried / STEP / builtVersion` 分散在 5 个类，失效条件各写一套。

## 二、目标形态（五层，一层一件事）

```
事件/玩家 ──► TileScheduler（唯一调度：近→远、脏、事件、淘汰、预算、去重）
                 │  要一列 → ColumnFactory
                 ▼
             ColumnFactory（唯一产列：高度/取色/光照/来源判定，全部只在这里）
                 │  三个 provider 只提供原始输入
                 ├── LiveColumns   （客户端已加载区块）
                 ├── RegionColumns （mca，异步）
                 └── DensityColumns（服务端粗采样）
                 ▼
             TileStore（唯一写者 + tier 守卫 + 版本 + 覆盖判定）
                 ▼
             TileMesher（纯函数：快照 → 顶点）
                 ▼
             RenderBackend（合批 VBO → 一次 draw）
```

规则：
- **产列只允许一处**：`ColumnFactory.column(kind, wx, wz)` 返回 `Column(h, rgb, light, kind)`；任何 provider 不得自己算颜色/高度/光照。
- **调度只允许一处**：所有“何时填、何时刷新、何时删、先做谁”由 `TileScheduler` 决定；`LodRuntime` 只做事件转发与每帧绘制。
- **状态只允许一处**：队列状态全部收进 `TileScheduler`，store 只管数据。

## 三、分步实施（每步可部署、可回滚）

| 步 | 内容 | 验收 |
|---|---|---|
| S1 | 抽 `ColumnFactory`，把 surfaceY/取色/光照/自发光收成一份；三路改成“提供输入” | 同坐标三路输出的高度/颜色逐列比对，差异 0；截图对比不变 |
| S2 | `LodTileFiller` + `refreshNearest` + `drainDirtyTiles` + `evictBeyond` 合并成 `TileScheduler`（一个优先队列） | tile 数、holes 数、帧率不退化；飞远回来仍回填 |
| S3 | 删反射桥与 `ChainSupplier`/`McColumnSupplier`，GEN2/GEN 判定收进 Factory | 编译通过；近场仍走 GEN2 |
| S4 | 合批渲染（每层/每 8×8 tile 一个 VBO） | draw 390 → <20，帧率提升，画面不变 |
| S5 | 磁盘列缓存（可选，A 方案：命中仍走真值） | 二次进世界加载更快，编辑后不固化 |

## 四、风险

1. S1 的口径差 1 格 → 观感变化（削顶/下沉）。用离线比对脚本兜底。
2. S2 合并队列后优先级错了 → 近处反而慢。保留“近→远 + 脏优先”两条硬规则。
3. S4 合批后局部更新变贵 → 需要“脏 tile 重传整块”的预算限制。

## 五、明确不做

- 不改 2.5D 列模型、不改渲染数学、不动合成器深度口径。
- 不引入新依赖、不改 mod 加载方式。
