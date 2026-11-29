# lodview 数据流与职责（1.2.37）

> 目的：一页看清“数据从哪来、经过谁、在哪一步被改”。所有涉及列数据的位移/打包，
> 只允许走 `core/Column`；涉及地表高度，只允许走 `BlockColor.surfaceBlockY`。

## 一、一帧里的顺序

```
[数据源]                         [唯一写者]              [装配]                 [渲染]
LIVE   LodRuntime.liveColumn ─┐
REGION RegionSampler.sample  ─┼→ MapLodStore ─→ LodTileFiller ─→ ColumnPipeline ─→ GlRenderBackend
GEN    LodGenQueue.dataAt    ─┘   (tier 守卫)      (快照)          (纯函数)          (VBO/draw)
                 ▲                                                                    │
                 └──────────────── LodRuntime.tick 调度（填充/重读/重建/淘汰）──────────┘
```

- 列数据统一是 `long`：`height(40..63) | light(32..39) | rgb(0..23)`，定义在 `core/Column`。
- 状态优先级：`core/State.priority()`（LIVE 4 > REGION 3 > GEN2 2 > GEN 1 > INTERP 0），
  由 `MapLodStore.apply` 一处守住；任何写入都不能绕过它。

## 二、职责表（要改什么，去哪改）

| 关注点 | 唯一入口 | 说明 |
|---|---|---|
| 地表高度 | `BlockColor.surfaceBlockY` | `MOTION_BLOCKING-1`；雪层用 `WORLD_SURFACE-1` 保留一格 |
| 取色 | `BlockColor.of / region / water / emissiveLight` | 贴图平均（线性空间）×群系 tint；水按深度压暗 |
| 列编码 | `core/Column` | `build()` 是三路共用的最终裁决；打包/拆包/负高度符号扩展/tile 键 |
| 来源优先级 | `core/State.priority` + `MapLodStore.apply` | 低等级不能覆盖高等级 |
| 覆盖判据 | `MapLodStore.isCovered` | LIVE+REGION 填满 1024 列 ⇒ 跳过填充 |
| 数据生产 | `LodRuntime.liveColumn` / `RegionSampler` / `LodGenQueue` | 三条路，各自只负责“拿到本列数据” |
| 补洞 | `LodTileFiller`（INTERP） | 只填空列，不覆盖高等级 |
| 几何 | `ColumnPipeline` | 纯函数：快照 → 顶点；主线程调用 |
| 调度 | `LodRuntime.tick` | 填充 6 / 重读 6 / 重建 ≤8 / 淘汰 R+2（含未建 VBO 的已填 tile） |
| 重读 | `LodRuntime.reloadTile` | 事件队列（drain）与定期复检（refreshNearest）共用的唯一重读入口 |
| GL | `GlRenderBackend` | 上传/释放/绘制，只在渲染线程 |

## 三、当前仍存在的重复（v2.0 S1 要合并的）

1. **三条路各算一遍** `height/color/light`：`liveColumn`、`RegionSampler.readChunkData`、
   `LodGenQueue.extract`。规则已经收敛（都调 BlockColor），但调用顺序与兜底仍各写一份。
2. **`ColumnPipeline.build` 的 `BorderHeights` 闭包**在 build 内读 `store.column`，
   而 worker 线程读的是普通 `ConcurrentHashMap` ⇒ 跨线程不安全。S1 时改为主线程预采
   34×34 环高成 `short[]` 再传入。
3. tile 泄漏：`removeTile` 只由 `evictBeyond` 遍历 `builtVersion` 触发，已填未建的 tile 不会回收。

## 四、常见症状 → 该查哪

| 现象 | 先查 |
|---|---|
| 颜色发灰/发棕/荧光 | `BlockColor.of/region` 是否拿到 tint、是否退回 `getMapColor` |
| 水面深浅不一 | `BlockColor.water` 的 depth 来源（OCEAN_FLOOR vs region depth） |
| 花草/顶层草被削 | `BlockColor.surfaceBlockY` 与取色方块是否同一格 |
| 白天岩浆像发光块 | `BlockColor.emissiveLight` 的环境光阈值 |
| 层状/边缘空洞 | `MapLodStore` 边界口径、`LodTileFiller` 覆盖、`LodRuntime` 卸载半径 |
| 改方块后 LOD 不跟随 | `LodSystem` 事件注册 → `LodRuntime.blockChanged` |
