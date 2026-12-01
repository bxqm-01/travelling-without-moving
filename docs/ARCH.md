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
| 几何 | `ColumnPipeline` | 纯函数：快照 → 顶点；在 `LodView-mesh` 单线程 worker 上跑 |
| 调度 | `LodRuntime.tick` | 填充 6 / 重读 6 / 提交构建 ≤8 / 淘汰 R+2（含未建 VBO 的已填 tile） |
| 上传 | `LodRuntime.drainMeshResults` | worker 结果在 tick 开头回主线程上传；版本变了就丢弃 |
| 重读 | `LodRuntime.reloadTile` | 事件队列（drain）与定期复检（refreshNearest）共用的唯一重读入口 |
| GL | `GlRenderBackend` | 上传/释放/绘制，只在渲染线程 |

## 三、v2.0 进度

1. **三条路各算一遍** `height/color/light`：最终裁决已收敛到 `core/Column.build`
   （三路都调它），但调用顺序与兜底仍各写一份——再合就要把“取数”和“产列”分层。
2. ~~`BorderHeights` 闭包在 build 内读 `store`~~：已改为主线程预采 34×34 环高 `int[]`，
   worker 只读数组（S1b）。
3. ~~tile 泄漏~~：淘汰改为遍历 `filler.trackedTiles() ∪ builtVersion`（S2）。
4. 已完成：S1（`Column.build` 三路统一）、S1b（环高预采）、S2（状态位合一 + 泄漏）、
   S3（`reloadTile` 单入口）、S4（事件/跨存档）、meshing 挪 `LodView-mesh` worker。
   未做：合批（每层一个 arena VBO，multiDraw 需实机确认）。

## 四、常见症状 → 该查哪

| 现象 | 先查 |
|---|---|
| 颜色发灰/发棕/荧光 | `BlockColor.of/region` 是否拿到 tint、是否退回 `getMapColor` |
| 水面深浅不一 | `BlockColor.water` 的 depth 来源（OCEAN_FLOOR vs region depth） |
| 花草/顶层草被削 | `BlockColor.surfaceBlockY` 与取色方块是否同一格 |
| 白天岩浆像发光块 | `BlockColor.emissiveLight` 的环境光阈值 |
| 层状/边缘空洞 | `MapLodStore` 边界口径、`LodTileFiller` 覆盖、`LodRuntime` 卸载半径 |
| 改方块后 LOD 不跟随 | `LodSystem` 事件注册 → `LodRuntime.blockChanged` |


## 1.3.x 变更

- core/VertexLayout：12B 顶点编码（局部 x/z int16、y×20 int16、rgb24、packed light），**未接渲染**，见 docs/VERTEX-12B.md。
- MeshOptions.GREEDY_TOP：顶面 2D 贪心合并开关，F7 运行时切换；几何键=(高度,rgb,alpha)。
- GlRenderBackend：无 copies 常驻，单块 scratch 上传；扩容/紧凑用 glCopyBufferSubData。
- LodGenQueue.RADIUS_CHUNKS=24：生成半径对齐 L1（768 格）。

- core/LayerLayout：层表（L2 = 当前 768 格 cell1；L3 cell2 768–2048 占位）+ coveredByInner() 让位判定；HUD 显示 layer=L2/768。
