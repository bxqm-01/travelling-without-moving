# v1.0.2-beta 架构速查（Travelling Without Moving）

> 目的：任何人（或下一个窗口）在 5 分钟内知道“数据从哪来、经过谁、在哪里可能坏、怎么定位”。
> 设计全文见 `PLAN-v1.0.1.md`；旧版实现见 `ARCHITECTURE.md`（仅作参考，v2 不依赖）。

## 1. 三层与唯一职责

| 层 | 入口 | 职责 | 禁止 |
|---|---|---|---|
| 数据层 | `com.lodview.core.LodStore` / `store.MapLodStore` | 六态列数据、version、唯一写者 | 不碰 GL、不建 mesh、不读世界 |
| 计算层 | `pipeline.ColumnPipeline` + `data.LodTileFiller` | 快照 → mesh；缺列 INTERP 补 | 不碰 GL、不读世界/文件 |
| 执行层 | `render.GlRenderBackend` | upload / draw / dispose | 不取数、不建 mesh |

数据来源（P3）：
`data.ColumnSupplier` → `ChainSupplier` → `McColumnSupplier`
（`RegionSampler.sample` → `LodGenQueue.dataAt`，优先级 region > GEN2 > GEN）。
`LodTileFiller` 把 supplier 的输出写进 store；**只有 store 写数据**。

装配（P4）：`render.LodRuntime` 持有 store / filler / backend；`LodSystem` 负责事件注册与 F9。

## 2. 六态与不变量

`State = NONE | LIVE | REGION | GEN2 | GEN | INTERP`

- `NONE`：无数据，不产生几何。
- `LIVE`：来自已加载区块（当前 v2 的 supplier 暂不产 LIVE）。
- `REGION`：来自存档 region 文件。
- `GEN2` / `GEN`：服务端生成后抽取的列（2 格 / 8 格采样）。
- `INTERP`：邻居平均补出来的列，HUD 里单独计数。

四条不变量（违反即视为 bug）：
- **I1** 渲染顶点只能来自 `state != NONE` 的列；
- **I2** 状态只能由 `LodStore` 的实现写；
- **I3** 渲染线程不通过 store 读世界或文件（supplier 在 tick 阶段跑）；
- **I4** 快照带 `version`，已画 mesh 的版本落后时必须重建或丢弃。

## 3. 一帧的时序

1. `ClientTickEvent.Post` → `LodRuntime.tick()`
   - 淘汰 `radius+2` 外的 tile（`backend.dispose` + `store.removeTile`）；
   - `filler.fillSome(...)`：每 tick 最多 2 tile，由近到远；
   - 扫半径内 tile：`store.version(tx,tz)` 与 `builtVersion` 不同则 `snapshot → pipeline → backend.upload`。
2. `RenderLevelStageEvent(AFTER_SKY)` → `LodRuntime.render()`
   - 复用 `LodCompositor` 的 FBO/深度合成 pass；
   - `GlRenderBackend.draw()`：逐 tile `RadialCull.culls(...)` 剔除后 `drawWithShader`。
3. `RenderGuiEvent`：HUD 一行：
   `v2 tiles=… valid=… interp=… none=… draw=<drawn>/<skipped>`

## 4. 可观测性与开关

| 入口 | 作用 |
|---|---|
| **F10** | 开/关 v2（`USE_V2`，默认 false；关闭时走旧 1.0 路径） |
| `RadialCull.CULL_RADIAL` | false = 不做径向剔除（对照性能/排查误剔） |
| HUD `draw=a/b` | 实际绘制 / 被剔除的 tile 数；比例异常小说明剔除过激 |
| HUD `interp=` | 补出来的列数；长期不降说明数据源没到 |
| `latest.log` `[LodView]` | v2 启动、shader loaded、异常自关断 |

## 5. 坏了先看哪里

| 现象 | 首先检查 |
|---|---|
| 整片不画 | HUD 是否出现；`USE_V2` 是否被 F10 打开；`latest.log` 是否 `v2 disabled by exception` |
| 一块有一块没有 | HUD `none=` 是否高；对应 tile 是否 `version<0`（supplier 没给数据） |
| 边缘缝/叠 | `LodRuntime.radiusTiles` 与原版视距的关系；`RadialCull` 是否误剔（关掉对照） |
| 方向反了/只画背后 | `RadialCull` 符号（`CullingCheck` 锁死了 `-(m02,m12,m22)`） |
| 换存档串数据 | `LodRuntime.shutdown()` 是否执行（reset RegionSampler/GenQueue） |
| 帧率骤降 | HUD `draw=` 分子是否接近 441；关 `CULL_RADIAL`/F9 对照 |

## 6. 离线验收（不启动游戏）

```
cd D:\deepseekH\lodview
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
javac -cp "build\classes" -d scratch\out scratch\StoreCheck.java
javac -cp "build\classes" -d scratch\out scratch\PipelineCheck.java
javac -cp "build\classes" -d scratch\out scratch\FillerCheck.java
javac -cp "build\classes;D:\deepseekH\新建文件夹\libraries\org\joml\joml\1.10.5\joml-1.10.5.jar" -d scratch\out scratch\CullingCheck.java
java -cp "scratch\out;build\classes" StoreCheck
java -cp "scratch\out;build\classes" PipelineCheck
java -cp "scratch\out;build\classes" FillerCheck
java -cp "scratch\out;build\classes;D:\deepseekH\新建文件夹\libraries\org\joml\joml\1.10.5\joml-1.10.5.jar" CullingCheck
```

四个都 `PASS` 才允许部署；构建产物固定为 `build/libs/lodview-1.0.2-beta.jar`。

## 7. 回滚

见 `docs/ROLLBACK-v1.0.1.md`：modId 相同只能留一个 jar；1.0.0 的 toml 版本为 `1.0.0`，SHA256 `7A81ACB4…6576`。
