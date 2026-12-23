# Iris 光影适配调研（2026-12-23，基于 Iris 1.8.14-beta.1 / MC 1.21.1）

## 结论（先说结论）

1. **Iris 没有给任意第三方模组提供“注册自己的地形渲染 pass / LOD 层”的公开 API。**
   唯一稳定公开的接口是 `net.irisshaders.iris.api.v0.IrisApi`，只能查询状态/开关光影/取屏幕键名/太阳路径角，**不包含渲染接入点**。
2. **DH（Distant Horizons）是 Iris 自己内置的专用兼容**：Iris jar 里直接带 `net.irisshaders.iris.compat.dh.*`（DHCompat / DHCompatInternal / LodRendererEvents / IrisLodRenderProgram / DhFrameBufferWrapper），监听 DH API 事件并接管 FBO、深度纹理和 shader 程序。它依赖 shaderpack 提供 `dh_terrain` / `dh_water` 等程序源码，不是通用扩展点。
3. **Voxy 的 Iris 支持是独立的桥接/补丁层**：需要暴露 Voxy 的深度、sampler、矩阵和兼容的 pack uniform，并配合 shaderpack 的远地形支持（见 voxy fork / voxy-neoforge PR #38）。同样不是“随便一个模组调一个 API 就能融入光影包”。
4. 因此我们的适配上限分三档：
   - **A（检测+退让）**：`IrisApi.isShaderPackInUse()` 检测到光影就隐藏/停用 TWM LOD（或显示可配置提示），无黑屏/无花屏/无性能冲突，成本最低。
   - **B（借用 Iris 深度/目标做自绘合成）**：用 Iris 的 `RenderTargets`（尤其 `getDepthTextureNoTranslucents()` = 非半透明深度 / `getDepthTextureNoHand()`）在正确时机合成我们自己的纯色 shader。可行但需要 Mixin/反射进 Iris 内部，且**颜色、雾、色调映射、水下/半透明、阴影仍然不具有 shaderpack 的视觉效果**；要逐个验证时序、深度、状态，属于实验性兼容。
   - **C（真正进 Iris 管线，像 DH/Voxy）**：需要 Iris 侧通用 LOD 支持（目前不存在）+ shaderpack 提供对应程序。不是我们能单独完成的，不应作为近期目标。

## 1. Iris 1.8.14 本地 jar 验证（javap -p -c）

jar：`D:\deepseekH\新建文件夹\versions\Rapid Optimization\mods\iris-neoforge-1.8.14-beta.1+mc1.21.1.jar`

### 1.1 公开 API：`net.irisshaders.iris.api.v0.IrisApi`

唯一公开 API 接口（v0）方法：
- `static IrisApi getInstance()`
- `int getMinorApiRevision()`
- `boolean isShaderPackInUse()`
- `boolean isRenderingShadowPass()`
- `Object openMainIrisScreenObj(Object)`
- `String getMainScreenLanguageKey()`
- `IrisApiConfig getConfig()`（`areShadersEnabled` / `setShadersEnabledAndApply`）
- `IrisTextVertexSink createTextVertexSink(int, IntFunction<ByteBuffer>)`
- `float getSunPathRotation()`

`IrisApiInternal` 只有 `static final IrisApi INSTANCE`，没有额外公开扩展点。
`Iris`（内部类）有 `getPipelineManager()` / `getCurrentPack()` / `getIrisConfig()` / `isPackInUseQuick()` / `isFallback()` 等 public static，但不在 `api.v0` 包，属于内部实现（版本升级可能变）。

### 1.2 内部渲染管线（第三方只能反射/Mixin）

- `WorldRenderingPipeline`（接口）：`beginLevelRendering`、`renderShadows`、`finalizeLevelRendering`、`finalizeGameRendering`、`setPhase`/`setOverridePhase`、`beginHand`、`beginTranslucents`、`getDHCompat`、`hasFeature`、`getCurrentNormalTexture` 等。
- `IrisRenderingPipeline implements ... ShaderRenderingPipeline`：持有 `RenderTargets`、`ShaderMap`、`FinalPassRenderer`、`DHCompat dhCompat`、`createDHFramebuffer(...)`、`createDHFramebufferShadow(...)`、`getDHTerrainShader()`、`getDHWaterShader()`、`getDHGenericShader()`、`getDHShadowShader()` 等——全部围绕 Iris 自有 shaderpack 程序。
- `RenderTargets`：`getDepthTexture()`、`getDepthTextureNoTranslucents()`（`DepthTexture`）、`getDepthTextureNoHand()`、`copyPreTranslucentDepth()`、`copyPreHandDepth()`、`createGbufferFramebuffer(Set, int[])`、`createDHFramebuffer(...)`、`createColorFramebufferWithDepth(...)` 等。
- `IrisRenderingPipeline.finalizeLevelRendering` 在 `LevelRenderer` 的 mixin 中执行，晚于 NeoForge 的 `AFTER_LEVEL` 渲染阶段；因此 NeoForge 事件在光影下拿不到/拿晚了正确的 Iris 状态。

### 1.3 未知 `ShaderInstance` 会被 Iris 跳过/锁深度颜色

`net.irisshaders.iris.mixin.MixinShaderInstance`：
- `iris$shouldSkipThis()`：当 `IrisConfig.shouldAllowUnknownShaders()` 为 false（默认）时，非 `ExtendedShader`/`FallbackShader` 且 `shouldOverrideShaders()` 为 true → 跳过。
- `apply()` HEAD/TAIL 注入 `iris$lockDepthColorState` / `iris$unlockDepthColorState`；非已知 shader 会调用 `DepthColorStorage.disableDepthColor()`（把 depthMask/colorMask 锁为 0）再解锁。
- 结论：普通 `RegisterShadersEvent` 注册的自定义 `ShaderInstance`（`lod_terrain` / `lod_composite`）在开启光影时**不能按原版方式画**；即使不被跳过，深度/颜色写入也可能被锁。只能走 `ExtendedShader`/`FallbackShader` 或完全绕过 `ShaderInstance` 状态。

## 2. 其他模组的实现方式

### 2.1 Distant Horizons（Iris 内置专用兼容）

- Iris jar 中存在 `net.irisshaders.iris.compat.dh.DHCompat`、`DHCompatInternal`、`LodRendererEvents`、`IrisLodRenderProgram`、`IrisGenericRenderProgram`、`DhFrameBufferWrapper` 及配套 mixin。
- `DHCompat` 用 `MethodHandle` 访问 DH 类：`getDepthTex`、`getDepthTexNoTranslucent`、`getNearPlane`/`getFarPlane`、`checkFrame`、`getRenderDistance` 等，DH 未安装时整包沉睡。
- `LodRendererEvents.setupEventHandlers()` 订阅 DH 事件（BeforeRenderSetup / BeforeRenderPass / BeforeApplyShader / BeforeRenderCleanup 等），由 `DHCompatInternal` 在对应事件中绑定 DH 的 framebuffer、深度纹理和 Iris 编译好的程序（`solidProgram`/`translucentProgram`/`shadowProgram`/`genericShader`）。
- DH 主仓 `LodRenderer.render/renderDeferred` 分阶段渲染（OPAQUE / SSAO / TRANSPARENT / Fog / FarFade / AA / deferred water），并通过 `ApiEventInjector` 派发事件；关键源码：
  - https://gitlab.com/distant-horizons-team/distant-horizons-core/-/blob/main/core/src/main/java/com/seibel/distanthorizons/core/render/renderer/LodRenderer.java
- DH 渲染器通过自己的 `IIrisAccessor` 查询光影是否启用/是否影子 pass，跳过不兼容步骤（如 far fade、AA 由光影接管）。
- **它依赖 shaderpack 提供 `dh_terrain` / `dh_water` 等程序**；`IrisRenderingPipeline.getDHTerrainShader()` 等返回 shaderpack 的 `ProgramSource`，没有该程序的光影包会走 fallback 或无法显示。

### 2.2 Voxy（外部桥接）

- `yaoxi-std/voxy` README：Iris shaderpack 通过 bridge 把 Voxy 的深度、sampler、矩阵和兼容的 pack uniform 暴露给 distant-terrain pass；不透明地形在 pack 的 hand-depth copy 之前整合，远处半透明地形在 Sodium 近处半透明之前合成。
- `voxy-neoforge` PR #38 说明这是独立的 Iris 1.8.1 集成（mixin/dependency/注册），运行时 wiring 需要单独启用；不是 Iris 通用 API。

### 2.3 对比

| 方案 | 需要改 Iris | 需要 shaderpack 支持 | 稳定 API | 视觉一致性 |
|---|---|---|---|---|
| DH | 是（内置 compat） | 是（dh_* 程序） | 否 | 高 |
| Voxy | 是（桥接/混入） | 视包而定 | 否 | 高（有桥接时） |
| TWM A 退让 | 否（只查 IrisApi） | 否 | 是 | 无 LOD（不破坏画面） |
| TWM B 自绘合成 | 是/反射 | 否 | 否 | 中低（无 pack 雾/色调/阴影） |
| TWM C 真整合 | 是 | 是 | 否 | 高但不可行 |

## 3. 建议推进路线（先验证，后实施）

1. **先做 A：IrisApi 探测 + 安全退让**（推荐先落地，低风险）。
   - 用反射调用 `net.irisshaders.iris.api.v0.IrisApi`（不把它设成硬依赖），缓存 `isShaderPackInUse()` 结果，仅状态变化时刷新。
   - 光影启用时：不绘制 TWM 的自绘 FBO 层（可保留 HUD 状态或给可关闭提示），关闭 `MistField`/LOD 资源创建，避免冲突与额外开销。
   - 无光影路径必须**完全零改动**（除一个布尔判断），并用旧版本对照确认帧率不回退。
2. **再做 B 的可行性探针（仅在 A 工作后，加实验开关）**：
   - 反射/Mixin 读取当前 Iris pipeline 和 `RenderTargets`（`getDepthTexture()`、`getDepthTextureNoTranslucents()`、`getDepthTextureNoHand()`），在日志中打纹理 id、分辨率、当前渲染目标，验证 1.8.14 签名稳定。
   - 确定正确接入点：优先在 Iris 自己的 `finalizeLevelRendering` 之后或通过 mixin 到 `LevelRenderer`/`FinalPassRenderer` 前后；禁止再用 `AFTER_LEVEL` + 最终深度（1.5.56/57 的截断根因是时序和最终深度含半透明/手）。
   - 用最小测试面（不接整个 LOD）验证：视角旋转/跑动/水下/手部遮挡时不裁切；无光影路径不变；开光影时 FPS 可接受。
   - 如果 B 仍然无法取得可接受的画面（颜色/雾/色调与光影包不一致、需要维护 Iris 内部 API），则停在 A，把 B 标记为实验性关闭。
3. **C 不做**：没有 Iris 官方通用 LOD 接口，无法保证兼容；除非 Iris 未来提供公共扩展点或用户指定某光影包并愿意做专用适配（不推荐近期投入）。
4. 所有改动保留 `-Dlodview.iris=off/force` 或配置开关，默认走 A 的保守行为；每次涉及渲染路径都要实机 A/B 确认无光影性能不退化。

## 4. 待确认/下一步实验

- Iris 1.8.14 是否允许在不 Mixin 的情况下通过 `Iris.getPipelineManager()` + 反射稳定访问 `RenderTargets`；不同版本（1.8.x）字段名是否稳定。
- 光影开启时我们希望“退让隐藏”还是“保留粗略显示但不保证风格一致”（建议先 A：隐藏，避免黑屏/花屏；B 成熟后再提供显示选项）。
- 需要用户提供/确认用于测试的光影包与版本（实例中现有 Iris 1.8.14-beta.1，Photon 等）。
- 在开始改动前先写本文件的实施清单，按 A → B 探针分开提交，A 不碰现有渲染代码。
