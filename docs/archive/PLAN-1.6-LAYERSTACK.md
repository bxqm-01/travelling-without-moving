# PLAN 1.6 — LayerStack 多层通用化（衔接层）

> 目标：把“层”从手写单例（`OuterLayer`）变成数据 + 列表，使后续
> L4/L5、每层缓存、合批、遮挡、服务端分发都只是“加一条数据 + 一个开关”。
> 硬约束：默认行为与 1.4.29 完全一致；`VertDump` 逐字节不变；一次构建交付。

## 1. 现状与卡点

| 指标 | 数量 |
|---|---|
| `LodRuntime` 引用 `outer` | 12 处 |
| `TileKey.of(...)` 调用 | 6 处 |
| `LayerLayout.*` 调用 | 9 处 |

`OuterLayer` 已是一层的完整实现（store/filler/backend/gate/半径/预算），
所以本任务是**参数化 + 列表化**，不是重写。

## 2. 目标结构

```
core/LayerSpec.java     record LayerSpec(int index, int cell, int startBlocks, int endBlocks)
core/LayerPlan.java     static List<LayerSpec> plan(int farBlocks, boolean l4)
render/LodLayer.java    （OuterLayer 改名 + 参数化；字段不变）
render/LayerStack.java  List<LodLayer>，tick/draw/onChunkLoaded/resetAll/disposeAll 遍历
```

- `LodLayer` 内所有 768/1024/64/12/16 由 `spec` 推导：
  `tileBlocks = 32*cell`、`skipTiles = ceil(startBlocks/tileBlocks)`、
  `radiusTiles = ceil(endBlocks/tileBlocks)`。
- 每层独立 `MapLodStore(cell)`、`GlRenderBackend(tileBlocks)`、`RebuildGate`、`ColumnPipeline`。
- 全局唯一：`RingWalker`、`LodGenQueue`、`LodCacheStore`、`TileEvictor`、预算。

## 3. 预算（总数不变，按层轮转）

| 预算 | 现值 | 分配 |
|---|---|---|
| fill | 6 tile/tick | 近层优先，每层至少 1；剩余按层轮转 |
| build | 8 tile/tick | 同上 |
| evict | 256 tile/tick | 同上（远层优先删） |

另加守卫：每层 `store` 字节数上限（默认 L2 400MB、L3 200MB、L4 200MB），
超限时先降该层半径，不直接影响其它层。

## 4. 键空间与缓存

- store 每层独立 ⇒ `(tx,tz)` 层内唯一，**不改** `TileKey` 编码（避开 29/28 位隐患）。
- 磁盘缓存文件名加 cell：`<tx>_<tz>@c<cell>.bin`。
- 兼容：旧 `<tx>_<tz>.bin` 视为 L2（cell=1）读取，读到后写回新名；
  新名不存在且旧名存在时不删除旧名（保守，避免一次迁移写坏）。

## 5. 分步与门禁

| 步 | 内容 | 门禁 |
|---|---|---|
| S1 | `LayerSpec` + `LayerPlan` + `LayerStackCheck`（层不重叠、cell 与区间一致、默认只 L3） | 检查器 PASS |
| S2 | `OuterLayer` → `LodLayer(spec)` | `VertDump` 17346/ec205625… |
| S3 | `LodRuntime` 改 `LayerStack` 遍历；F3 面板重做 | 同上 + `l3=` 数字不变 |
| S4 | 缓存键加 cell + 每层预算/守卫 | `LodCacheCheck` 扩用例 |
| S5 | `-Dlodview.layers=4` 开 L4（cell=4, 1024–2048） | 实机：远景/帧率/内存 |

S1–S4 一次构建、一次部署、一次实测；S5 单独开关。

## 6. F3 面板重做（分组、定宽、不重叠）

只在 F3 打开时显示（不占 F12 开关），固定 6 行，每行一个类别：

```
[TWM] L2 on | L3 on | L4 off | rd=32 tier=4(8192) boost=2 greedy=on
[L2] cell1 0-768    tiles=4130 draw=765/1051 arena=286/196/400MB waste=31%
[L3] cell2 768-1024 tiles=4100/4100/259 arena=36/30/64MB waste=18%
[src] live=554210 region=3621602 gen2=5 gen=30745 interp=226 none=22832
[work] build=20/s up=18MB/s fill=681us evict=180/t prune=18ms job=0/0
[cache] hit=4574 req=4873 save=2709 l3hit=0/0
```

实现：`render/HudPanel.java`，`List<String> lines()`，每行用固定宽度格式化
（`String.format("%-18s")`），行数固定；`LodRuntime.onRenderGui` 只 append。

## 7. 一次性验收（用户侧）

1. 进世界 30 秒：画面与 1.4.29 一致（尤其 768 接缝、L3 外沿）；
2. F3 面板六行齐全、字不重叠、每行一个类别；
3. 内存与帧率不离谱（arena/L2/L3 各自读数）；
4. 传送一次：卡顿与恢复时间；
5. 退出后看一次日志：无 `[TWM]` 报错、`prune` 单项 <5ms。

## 8. 风险

- L4 到 2048 需要 GEN 128 区块（≈6.5 万区块），首次生成极慢 ⇒ S5 只在高空/长视距开，
  或 L4 走 region + 粗采样兜底。
- draw call 线性增长（每层 +200~300）⇒ 合批排在 L4 之后。
- 每层 50–150MB ⇒ 预算守卫必须先于 S5 落地。
