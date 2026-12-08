# STAGE-4 — 稳定性收口与接口冻结（基线：1.5.24）

日期：2026-12-08 　分支：release/1.4.0 　tag：`stage-4` 　jar：`build/libs/travelling_without_moving-1.5.24-beta.jar`（141237 B，SHA256 `258B390A…7BC22F`）

## 本阶段做了什么（只做稳定性，不加功能）

| 编号 | 内容 | 提交 |
|---|---|---|
| S4.1 | 遮挡剔除改为 F7 运行时开关（默认开，不再读 `-Dlodview.occ.off`），F3 `occ=on/off`，actionbar 提示 | `41e1ffa`（1.5.23） |
| S4.2 | GEN 清理从“整表 removeIf（实测 19ms/17013 键）”改为**限时续扫**：单次 ≤2ms，扫完才轮到下一张表 | `1.5.25`（1.5.24 的版本是假续扫，见 FIX-STATUS） |
| S4.3 | 接口冻结 + 本文档 + 基线快照（tag + jar 备份） | 本提交 |

## 验证状态

- 离线：`build.ps1 -Check` 19 份 ALL PASS（含 OcclusionCheck 17 项）；`VertDump` 17346/`ec205625…`、`VertDumpL3` 17382/`adac36a6…` 均不变（几何零变化）。
- 实机（1.5.23 已确认）：遮挡剔除生效 `[cull] occ=911/1793 maxTan=0.416 drawCut=540`，F7 可切 on/off；`[L3] tiles=560 cov=99%`；`build=+20/s`、`heap=1.6–2.1GB`、`direct=2.7MB`。
- 待确认（下一阶段开始前顺手看）：`prune=` 应 ≤5ms（此前 19ms）；山脊/谷口无被挖空；F7 开关的帧率差。

## 接口冻结清单（下一阶段从这里进）

1. `core/OcclusionPlan`：纯函数 `sectorTans / blocked / blockedRect`，参数化 `margin`、`minDist`。换实现只改它。
2. `GlRenderBackend.setOccluder(Occluder)` / `occludedTiles()`：L2 已接；L3/L4 各自的 backend 用同一接口即可。
3. `LodRuntime.occlusionStats(...)`：扇区表唯一构建点（**没有** `rebuildHorizonTable`，那只是计划里的名字），扩半径/提高方位数只改这里。
4. `Mesh.maxY/minY`：tile 垂直包围，`tops` 记录 topY；将来“低处/洞内遮挡”直接用。
5. HUD `occ=`：现只有 `on/off`，将来扩成 `draw/off/load` 三个取值，字段不变。
6. `core/WorkBudget`：三令牌桶，prune 的分片预算与它同类，未来 GEN/上传限流沿用。

## 故意没做（下一阶段候选，按建议顺序）

1. L3/L4 接遮挡（同接口，`tileBlocks=64/128`）。
2. P3-c 遮挡影响加载（需要在 `TileEvictor` 加“长期被遮挡”参数，不改本阶段代码）。
3. P5 L2 epoch（卸载不丢数据、region 覆盖回填）。
4. P6 雾/大气消光（固定公式 + 边缘雾跟档位）。
5. P4 世界坐标热度（加载倾斜）。

## 回滚

1. jar：删 mods 里的 1.5.24，放回 `baseline/travelling_without_moving-1.5.24-stage4.jar`（同版本）；
2. 上一个大版本：`baseline/travelling_without_moving-1.2.45-baseline.jar` 或占位 1.5.22；
3. 源码：`git checkout stage-4` 或 `git checkout baseline-1.3.15`。
## 已知缺口（下一阶段 backlog，本阶段刻意不做）

1. **横向扇区误差**：16 扇区各取 max-tan，一棵 28 格高的树会把整个 22.5° 楔形的地平线抬高 ⇒ 轮廓外的远处 tile 也被剔。修法：`SECTORS` 16→64，或记每扇区 argmax 方位、目标与 argmax 差 > 半扇区就不剔。
2. **地平线时效**：表只在移动 >16 格或每 60 tick 重建；挖穿山脊/搭塔最多 3 s 用旧表。修法：`blockChanged`/邻区块变化时把表标脏，下一 tick 重建。
3. **统计口径**：`occ=` 用 tile 中心 / margin 0.02 / 无 160 格闸，绘制用近角 / 0.06 / 160；两数不可互相验证。修法：统计也走 `blockedRect`，并把 `occluded` 计入 `draw=a/b` 的分母。
4. **L3 未接遮挡**：`OuterLayer` 的 backend 没有 `setOccluder`，768–1024 三层全不做地平线剔除；`[cull]` 已标 L2 以免误读。