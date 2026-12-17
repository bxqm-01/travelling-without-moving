# 批次 3 设计（V1–V4）与 U10 观察项

状态：批次 2（U1–U9）已部署到 1.5.40-beta；V4 层配置三合一已完成（1.5.42-beta，提交 `0d3a349`）；V2 剔除清理已完成（1.5.43-beta，提交 `ee252bd`，实机验收通过）；V1 multiDraw 已完成并实机验收通过（1.5.44-beta，提交 `d37cd87`）；V3 合成 scissor 已完成（1.5.45-beta，待实机验收）。
批次 3 的 V1–V4 都是渲染/结构改动，按计划需要实机验证后才能推进；下面写清改哪里、为什么、怎么验收、坏了怎么回滚。

## U10 — 外层（L3/L4）邻居重排（观察项）

- 现状：L2 的 `LodRuntime.reloadTile` 在数据变化时调 `markNeighborTiles(tx,tz)`，把已建邻居重新入脏队列（修 1.2.24 的 V2 边界墙）。`OuterLayer.drainDirty` 只重读自身 tile，不通知四邻。
- 风险：外层 tile 更大（L3=64、L4=128 格），边界墙高度来自 `BorderHeights` 的邻列读取；邻 tile 数据变化后，已建邻 tile 不重建会留下旧墙高度接缝。反过来若无条件入队会重演 L2 的 A↔B 乒乓（每 tick 6 个 budget 被互刷吃光）。
- 结论：**先观察**。等实机看到 L3/L4 边界竖缝或十字纹理后再做；实现时只对 `gate.builtVersion(nk) >= 0` 且 `neighbor version != builtVersion` 的邻居入队，并用 `dirtySet`/`dirty` 去重，禁止在 `drainDirty` 里无条件互相回排。

## V1 — 共享 GL 状态/uniform 一次 + `glMultiDrawArrays` 合批

- 现状（`GlRenderBackend.draw` 263–338，V2 已落地）：
  - 每层一次：`enableDepthTest/depthMask/disableCull/disableBlend`、`turnOnLightLayer`、`setShader`、`shader.setDefaultUniforms(...)`、`DepthA/DepthB`、`shader.apply()`、`glBindVertexArray(vao)`。
  - 逐 tile：`RadialCull.cullsBox(...)` → `occluder.hidden(...)` → `GL11.glDrawArrays(GL_TRIANGLES, first, count)`。
  - 每帧每个外层（L3/L4）各做一遍状态，L2 也一遍；逐 tile 一个 draw call（约 1000 个/帧）。
- 方案：
  1. 在现有剔除循环里收集通过的 `first = MultiDrawPlan.first(range[0], 16)`（`first/count` 单位是**顶点**，不是字节；arena 槽位 16 字节对齐）与 `count = range[1]` 到每 backend 复用的**直接 `IntBuffer`**（容量不足才扩容），剔除/遮挡判定顺序不变。**不能用复用 `int[]` 直接传 `GL14.glMultiDrawArrays(int, int[], int[])`：数组长度就是 drawcount，会画出容量尾部的脏数据**。
  2. `IntBuffer` 路径每帧 `position(0).limit(batch)` 精确裁剪，再调用 `GL14.glMultiDrawArrays(GL11.GL_TRIANGLES, firstBuf, countBuf)`（`glMultiDrawArrays` 是 GL 1.4 核心函数，`lwjgl-opengl-3.3.3.jar` 核实；GL30 无此函数；GL43 的 `glMultiDrawArraysIndirect` 需 GL 4.3，macOS 4.1 不可用，不采用）。调用后恢复 `limit(capacity)`；`batch == 0` 不调用。`IntBuffer` 重载以 `remaining()` 为 drawcount。
  3. `drawnTiles/occludedTiles/skippedTiles` 统计保持逐 tile 语义（`drawnTiles += batch`）；能力检查 `GL.getCapabilities().glMultiDrawArrays != 0L`，并保留 `MULTI_DRAW` 开关（`-Dlodview.nomultidraw=true` 回退逐 tile）；调用失败时置 `MULTI_DRAW=false` 并向上一帧日志记录，不在同帧重画。
  4. 多个层仍各自调用 `backend.draw`（共用同一 terrain shader，但各 backend 有独立 VAO/VBO；每层各自设 uniform），状态共享只在单次 `draw` 内做，不改变层间绘制顺序。
- 风险：Iris/驱动对 multiDraw 的兼容、VAO 绑定状态、shader apply 时机；画面黑/缺块/顺序错。
- 离线：只能证明编译与统计正确（可写纯 `MultiDrawPlan`/单测 first/count 数组与旧 range 一一对应）；画面必须实机。
- 验收：画面与 1.5.43 一致（无缺/闪/黑），F3 `draw=` 与 `tiles` 关系不变，FPS ≥ 1.5.43；`VertDump`/`VertDumpL3` 不变；`-Dlodview.nomultidraw=true` 逐 tile 回退对照一致。
- 回滚：换回 `travelling_without_moving-1.5.43-beta.jar`（commit `ee252bd`）；`-Dlodview.nomultidraw=true` 可只关合批。

## V2 — 径向剔除去 `TILE_PROBE_Y`、预计算 + 遮挡去反三角

- 现状：
  - `GlRenderBackend.java:53` `TILE_PROBE_Y = 80.0f`，绘制循环 `:315` 用 `(tile方块中心X, 80, tile中心Z)` 做径向点剔除；tile 实际最高/最低由 `Mesh.minY/maxY` 已有（`Mesh` record 带 `minY/maxY`）。
  - `RadialCull.Frame` 已每帧只算一次（`GlRenderBackend.java:310`），`RadialCull.culls` 是点中心判定。
  - `OcclusionPlan.blockedRect` 对 tile 四角分别算方向三角函数（每 tile 每帧 4 次 `atan2/sqrt`），且 `occHidden` 每 tile 取 `Minecraft.getInstance()`。
- 方案：
  1. 径向剔除不再写死 y=80：tile 记录的 `minY/maxY` 传到绘制剔除，用中点与半高做球/包围盒保守判定（或对竖直区间取最不利点），避免对高空/深地 tile 误剔；阈值常量与 `MIN_CULL_DIST` 仍按 tile 尺寸。
  2. 每帧预计算相机基向量、视锥/径向参数、当前 `occTans` 引用与 `px/pz/eyeY` 传给 `Occluder`/循环，避免逐 tile 调 `Minecraft.getInstance()` 与重复取点。
  3. 遮挡谓词去反三角：`sectorOf(dx,dz)` 的 `atan2` 可改用预计算的 64 扇区方向表或角点共享；保持**四角保守规则**（四角全被挡才剔）、`margin=0.06`、`minDist=160` 不变。可用离线 `OcclusionCheck` 逐位比较新实现与旧实现。
- 风险：保守性变差会产生误剔（缺口）；只能实机确认。
- 验收：与 1.5.40 同机位对比无新增缺口、`drawCut` 规模同量级、FPS 不掉；`OcclusionCheck` 全 PASS。

## V3 — `LodCompositor` 全屏深度拷贝/合成优化

- 现状（`LodCompositor.onRenderLevelStage` 107–162）：每帧 `depthScratch.copyDepthFrom(main)`（全分辨率深度拷贝）→ 绑主 FB → 绑 3 张贴图 → 设 4 个 uniform → `fullscreen.drawWithShader(identity, identity, shader)`（全屏三角形覆盖整屏）。
- 审计结论（实施前只读核对）：
  - `RenderSystem.enableScissor(int x, int y, int width, int height)` 是**左下角像素坐标**（直接 `glScissor`）；必须用 `GL11.glIsEnabled(GL11.GL_SCISSOR_TEST)` + `GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, int[])` 保存/恢复原 scissor 状态，不能无条件 `disableScissor()`（会破坏 Iris/上层 scissor）。
  - 屏幕包围盒必须用 `M = projection × view`（相机相对空间）计算；只对**通过视锥与遮挡剔除、真正提交绘制**的 tile 累积；角点齐次 w ≤ eps 的盒子要在近平面做边裁剪，出现 NaN/退化矩阵一律回退全屏；padding 2px，像素用 `main.width/main.height`（不是 guiScale）。
  - `RenderTarget.copyDepthFrom` 写死整屏（无区域参数），且 `glBlitFramebuffer` 不受 scissor 影响 ⇒ 深度拷贝按区域做不了，若要做只能自调 `GL30.glBlitFramebuffer` 到局部矩形（未做、后续单独评估，收益小风险高）。
  - `fullscreen`/uniform 查询结果已复用；状态切换已按 pass 合并，可再省的收益近零（V3c/V3d 不做）。
  - 现有缺陷：`LodRuntime` 原先只查 L2 `backend.drawnTiles()>0` 才 `markDrew()`，当 L2 一张没画而 L3/L4 有绘制时会跳过合成 ⇒ 本版改为聚合全部层（`LodScreenBounds.any()`）。
- 实现（1.5.45-beta）：
  - 新增 `render/LodScreenBounds`：纯逻辑 NDC 包围盒累积（`reset/any/full/includeBox`，近平面裁剪、非有限回退全屏）+ `pixelRect(fbW,fbH,pad)` 换算并 clamp；每帧 `LodRuntime.render()` 开头 reset；`GlRenderBackend.draw` 每层算一次 `vp=proj×view`，每个通过剔除/遮挡的 tile 提交前 `includeBox`；`LodRuntime.onRenderLevelStage` 用 `LodScreenBounds.any()` 调 `markDrew`。
  - `LodCompositor`：合成前取 `pixelRect(main.width, main.height, 2)`，为空直接跳过合成；全屏 pass 用 `RenderSystem.enableScissor` 套 scissor，`try/finally` 恢复原 scissor 状态（`GL11.glIsEnabled(GL_SCISSOR_TEST)` + `GL_SCISSOR_BOX`）；回退开关 `-Dlodview.noscissor=true`（等价 1.5.44 全屏合成）。
  - 新增 `scratch/ScreenRectCheck`（37 项：正交/透视映射、近平面跨面裁剪、背后相机、NaN/null 回退全屏、并集、离屏返回 null、pad/clamp、`proj×view` 顺序、reset）。
- 风险：scissor 与世界坐标/投影不一致会裁掉可见合成区域、全屏 pass 漏像素；Iris 自己设置 scissor 时必须恢复原状态。必须实机。
- 离线门禁：`build.ps1 -Check` ALL CHECKS PASS（含 ScreenRectCheck）；`VertDump` 17346/`ec205625…`、`VertDumpL3` 17382/`adac36a6…` 不变。
- 验收：地平线/边缘/高 FOV/近平面/窗口缩放/GUI scissor/Iris 下合成结果与 1.5.44 一致，无缺失/闪烁；FPS 不降；`-Dlodview.noscissor=true` 对照一致。
- 回滚：换回 `travelling_without_moving-1.5.44-beta.jar`（commit `d37cd87`）；`-Dlodview.noscissor=true` 可只关 scissor。

## V4 — Layer 配置三合一（`LayerLayout` / `LayerPlan` / `LayerSpec` 去双源）

- 现状：`LayerLayout.DECLARED` 是层表（id/cell/start/end），`LayerPlan.active/l3/l4/skipTiles/radiusTiles` 派生开关与半径/跳过环，`LayerSpec.of(...)` 在运行时再按同样数字构造一份；`LayerStackCheck`/`LayerGapCheck`/`LayerLayoutCheck`/`LayerSpecCheck` 分别锁住。
- 方案：
  - 单一真值留在 `LayerLayout.DECLARED`；`LayerSpec.from(LayerLayout.Layer)` 生成 spec（或把 `LayerSpec` 收进 `LayerLayout.Layer` 的派生方法），`LayerPlan` 只读表与开关；删掉重复的数字与第二套构造入口。
  - `LayerPlan` 的 `active(l3,l4)` 语义与当前一致（默认 L2+L3+L4，L4 只 region）；`skipTiles` 规则保持不变（L3=12、L4=8）。
  - 这是结构改动，可离线验证：`LayerStackCheck`（37）、`LayerGapCheck`（94）、`LayerLayoutCheck`、`LayerSpecCheck`（11）全 PASS 且 `VertDump`/`VertDumpL3` 不变后再实机看画面/帧率。
- 风险：低-中（若把 `skipTiles` 规则改错会造成空洞/重叠）；必须先跑四份检查器。

## 推荐推进顺序（获批后）

1. V4（纯配置合并，离线门禁最硬）→ 2. V2（Minecraft 端渲染，先离线对拍遮挡检查）→ 3. V1（multiDraw，需实测 Iris/驱动）→ 4. V3（合成优化，需实测画质）。每步单独 commit/部署，门禁统一 `build.ps1 -Check` + `VertDump` 17346/`ec205625…` + `VertDumpL3` 17382/`adac36a6…`；任一画面异常回滚到前一版（V3 回滚 1.5.44；更早 1.5.40）。
