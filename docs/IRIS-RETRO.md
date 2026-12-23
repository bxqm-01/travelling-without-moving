# Iris / Photon 光影适配复盘（2026-12-20）

> 背景：1.5.56/1.5.57 在 `release/1.5.58` 分支外做过 A+B1 光影适配，用户实机反馈
> “开了 Photon 之后 LOD 很卡、还会被一个随视角变化的奇怪平面切掉一部分”，随后决定
> **先回到无光影的 1.5.55 分支做优化，之后再重做光影适配**。本文件记录已验证事实、
> 1.5.96 重做结果与后续计划。
>
> **更新（2026-12-23）**：1.5.96 在 `feature/iris-bg` 分支重做“背景叠加可见”探针，
> 用户开启 Iris 光影实机确认“实际效果不错……正常在它下面加载了一层 lod”。结论见第六节。

## 一、已验证的 Iris 1.8.14 / MC 1.21.1 事实

1. **未知 ShaderInstance 会被跳过**
   - `net.irisshaders.iris.mixins.sodiumcompat/MixinShaderInstance`（类名以 jar 实查为准）
     在 `allowUnknownShaders=false` 且有 shaderpack 时，对非 `ExtendedShader`/`FallbackShader`
     的 vanilla `ShaderInstance` 调 `DepthColorStorage.disableDepthColor()`：depthMask 与
     colorMask 置零，随后 `iris$unlockDepthColorState` 再解锁主 FBO。
   - 结论：光影下不能直接复用 `lod_terrain`/`lod_composite` 的 vanilla `ShaderInstance`。
     1.5.56 因此写了 `RawShaders`（原生 GL program + 自己绑 VAO/纹理）做地形与合成。

2. **Iris 的“世界深度”就是主 framebuffer 的深度纹理**
   - `IrisRenderingPipeline` 构造时取 `Minecraft.getMainRenderTarget().getDepthTextureId()`，
     传给 `RenderTargets` 的 `currentDepthTexture`；`createEmptyFramebuffer`、
     `createGbufferFramebuffer`、`createColorFramebufferWithDepth` 都把这个主深度作为深度附件。
   - `RenderTargets.getDepthTexture()` 返回该 id；另有 `noTranslucents` / `noHand` 两份
     `DepthTexture`（Iris 的 `depthtex1` / `depthtex2` 口径）。
   - 1.5.56 在 `main.bindWrite(true)` 后用 Sampler2 采同一个深度纹理，属于 FBO 自采样；
     1.5.57 已改成先 copy 到主 FBO 之外的 scratch 再采样（目前无光影分支进一步改为
     depth-only FBO + 只 blit LodScreenBounds 区域，见 1.5.62）。

3. **final pass 与 AFTER_LEVEL 的时序**
   - `MixinLevelRenderer.iris$endLevelRender` 在 `LevelRenderer.renderLevel` RETURN 处调用
     `HandRenderer.renderTranslucent` 与 `pipeline.finalizeLevelRendering()`；
     NeoForge 的 `RenderLevelStageEvent.AFTER_LEVEL` 在 `GameRenderer.renderLevel` 里、
     `LevelRenderer.renderLevel` 返回之后派发，即 **AFTER_LEVEL 晚于 Iris final pass**。
   - `FinalPassRenderer.renderFinalPass` 会 `depthMask(false)` 并绑定主 FBO，末尾把
     `depthMask` 保持为 false（但 `FullScreenQuadRenderer.end()` 会恢复 depthTest）。
   - `GameRenderer.renderLevel` 传给 AFTER_LEVEL 的矩阵与传给它内部 `LevelRenderer.renderLevel`
     的矩阵是同一对局部变量（view=R、projection=P×B），AFTER_LEVEL 的 event 矩阵可用。

4. **Photon 1.4 的已查事实**
   - 扫描 zip 内全部 shader：没有任何 `gl_FragDepth` 写入；顶点投影是标准
     `project(gl_ProjectionMatrix, view_pos)`；天空/云 fullscreen 用 `vec4(-1.0)`；
     TAAU 默认被注释掉（`taau_render_scale=1.0`）；
     `lod_mod_support.glsl` 仅在定义 `DISTANT_HORIZONS` / `VOXY` 时生效，本实例未装 DH/Voxy；
     `final.fsh` 只在 `DISTANCE_VIEW` + `LOD_MOD_ACTIVE` 下使用 `lod_depth_tex`。
   - 因此 Photon 本身没有用 `gl_FragDepth` 修改深度，颜色/深度都在标准管线内。

5. **Sodium / Iris 的 GL 状态调用范围（静态扫描）**
   - Iris jar 中与遮罩相关的字符串只见 `_depthMask`（`DepthColorStorage` /
     `MixinGlStateManager_DepthColorOverride`）与 `_viewport`；未搜到 `glScissor`/`_scissor`、
     `glDepthFunc`/`_depthFunc`、`glDepthRange`。
   - Sodium 内嵌 mod jar 中只搜到 viewport mixin，没有 scissor/depthFunc/depthMask 直接调用。
   - 不能只靠字符串扫描下结论，最终仍需实机验证；但“状态被 Iris 改坏”的优先级比“深度来源不对”低。

## 二、为什么被“随视角变化的奇怪平面”切掉（1.5.57 的根因，1.5.96 已规避）

1.5.57 的 B1 在 **AFTER_LEVEL** 才做深度合成。此时主 FBO 的深度纹理（也就是 Iris 的
`currentDepthTexture`）已经经历了完整关卡渲染，**包含半透明阶段（水、云、粒子等）写入的深度**。
我们的 `lod_composite` 用这条深度与原版深度线性化后比较，并把“vanilla 更近”的像素直接丢弃；
于是远景 LOD 会被半透明水面/云层等大面积深度“平面”挡掉，且随视角、高度、朝向变化——
现象与用户描述一致（尤其 Photon 的云/水写深度与 vanilla 表现可能不同）。
**下一步验证方向：合成时改用 Iris `RenderTargets.getDepthTextureNoTranslucents()`
（`depthtex1`，不含半透明）做比较，或在 final pass 之前/不透明阶段后就合成；不要用
AFTER_LEVEL 的最终主深度。**

其他仍需实机排除的候选：
- `lodNear=8 / lodFar=ViewRange` 与 Iris/Photon 深度缓冲的 near/far/精度口径；
- Photon 某些 pass 对 depth 的读写（如天空、云、水、雾）是否覆盖或改变深度；
- 我们自己在 AFTER_LEVEL 后恢复 GL 状态时与 Iris 输出状态的相互影响。

## 三、性能与观感问题（1.5.56/57 实测）

- **卡顿**：日志已证实两个独立来源，不能全算到光影上：
  1. 1.5.55 的 GEN 预生成半径过宽（L3 cap 16 + 4 余量 → rd32 下 32..72 区块约 1.7 万块，
     mspt 10–16、outer 2000–3500）。1.5.58 已按实际 L3 活跃半径收敛；
  2. Iris/Photon 本身的开销 + 1.5.57 的 B1 每帧在 final pass 之后再跑一遍 LOD 渲染与全屏合成。
- **观感**：B1 的 LOD 画在 Iris final pass 之后，不参与 Photon 的 GBuffer/光照/雾/曝光/色调映射，
  颜色只会是顶点色×vanilla lightmap，影调会和近处 Photon 渲染不一致；A 方案（光影下隐藏 LOD）
  没有这个问题，但用户希望保留远景。

## 四、其他模组的参考结论（来自之前源码调研）

- **Distant Horizons**：以 mixin 注入 Sodium 的 chunk 渲染入口（`renderSectionLayer` 上
  `order=800`，需低于 Sodium 取消顺序）；光影下切换顶点格式为带 normal/material 的
  `POS_META_COLOR_MATERIAL_NORMAL_TEXTURE`，使用 forward-Z 与自有雾 FBO。它是“进
  Iris/原版渲染管线内部”而不是“在 final pass 后贴一层”。
- **Voxy**：GPU-driven（MDIC、compute 剔除、Hi-Z），对 GL 能力/架构要求高。
- **结论**：B1 若要真正兼容光影，方向应是接入 Iris 的 GBuffer/着色器管线或至少使用
  `depthtex1` 等正确深度口径，在 final pass 之前合成；单纯 final pass 后做深度比较不可靠。

## 五、后续重做计划（保留作长期方向）

1. **A 保底**：检测到 `IrisApi.isShaderPackInUse()` 时默认只隐藏 LOD 并 HUD 提示
   （`-Dlodview.iris=off|auto|on`，或将来配置文件）。
2. **B1 诊断版**：保留 AFTER_LEVEL 合成，但深度比较改用
   `RenderTargets.getDepthTextureNoTranslucents()`（`depthtex1`）；加一个 HUD/日志
   显示当前用的深度纹理来源与 `vanFar`。实机开 Photon 验证“奇怪平面”是否消失。
3. **若仍不成立**：改为在 Iris 管线内部合成（参考 DH 的注入点/顶点格式），需要先
   读懂并验证 Iris 的 gbuffer/Framebuffer 绑定、final pass 前可用的深度/颜色附件。
4. 每次改完先过离线检查与 `VertDump`/`VertDumpL3` 门禁，再单版本部署实机；1.5.56/57 的
   旧实现只作参考，不要在 1.5.58 优化分支上直接恢复。

## 六、1.5.96 重做结论（实机已验证）

- 入口：`client/IrisCompat` 全反射读取 `IrisApi.isShaderPackInUse()` 与
  `Iris.getPipelineManager().getPipelineNullable().renderTargets` 的
  `getDepthTextureNoTranslucents()`（退回 `getDepthTexture()`），无编译期 Iris 依赖。
- 渲染时序：LOD 仍先在 `AFTER_SOLID_BLOCKS` 画进自建离屏 FBO；光影开启时跳过
  `AFTER_CUTOUT_BLOCKS` 的正常合成，改在 `AFTER_LEVEL`（Iris finalize/最终 pass 之后、
  手渲染之前）用 `lod_composite` 采 LOD 颜色/深度 + Iris `depthtex1` 深度，在主
  framebuffer 上只做“原版更近则丢弃”的深度比较后叠加。合成不写深度、不启用 GL 深度测试。
- 关键避坑：我们的 shader 是 vanilla `ShaderInstance`，Iris 的 `MixinShaderInstance` 会在
  `apply()` 尾部对未知 shader 调 `DepthColorStorage.disableDepthColor()` 或
  `pipeline.bindDefault()`。因此：
  - `GlRenderBackend` 在 `shader.apply()` 后调用 `IrisCompat.afterLodShaderApply()`：
    解开深度/颜色锁、恢复 mask 并重新绑定 LOD FBO；
  - 合成用 `setDefaultUniforms → apply → IrisCompat.afterCompositeShaderApply() →
    draw → shader.clear`，在 apply 与 draw 之间恢复深度/颜色写入并绑定主 FBO；
  - 光影下所有方块仍只经我们自己的 shader，不写 Iris GBuffer/阴影。
- 回退：`-Dlodview.irisbgoff=true` 开光影时直接不画 LOD；`-Dlodview.mistoff` 等仍照旧。
- 结论：只要目标不是“颜色/雾与光影包一致”，AFTER_LEVEL 背景叠加是可行且低耦合的；
  若以后要进入光影 GBuffer 做真正着色/阴影，需要单独评估 DH/Voxy 式的管线内接入。

## 七、回退与版本

- 无光影优化分支：`release/1.5.58`（起点 1.5.55 `f8646c5`；当前 1.5.64）。
- 光影实验：1.5.56 / 1.5.57（不在本分支），1.5.57 为最后一次 Iris 实机版本。
- 旧稳定基线：`baseline-1.5.49`（tag / `baseline/` 备份 jar）。
- 背景叠加探针：`feature/iris-bg` 分支 1.5.96（`0d9bb6c`，jar SHA256
  `1ED63F18110044373CC5F23DA9EA371869A7BA0C15619A1990ED8FCFA850F4EF`），用户已实机确认。
