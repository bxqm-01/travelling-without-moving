# 合批方案（历史设计稿）

> 现状（2026-12-23）：步骤 A（arena 单 VBO）和步骤 B（multiDraw，失败可逐 tile 回落）
> 均已落地并在实机验收（见 `docs/FIX-STATUS.md` 1.2.45 / 1.5.44 段）；本文件仅保留原始
> 设计与验收表作参考，不代表当前未实施。

当前绘制：每个 tile 一个 `VertexBuffer`，每帧 `bind + drawWithShader`，32 视距约
390 次 draw call。CPU 侧成本主要不在顶点数（tile 平均 ~1.5 万顶点），而在
**390 次 program/uniform 设置 + VAO 切换**。

## 目标

- draw call：390 → 每层 1 次（或每层 1 次 `glMultiDrawArrays`）
- 顶点内存：仍是一块一块上传，但落在同一块 arena VBO 里
- 不改数据层、不改 shader、不改合成器

## 步骤 A：arena 单 VBO（可先做，风险最低）

1. `GlRenderBackend` 持有一个 arena：`int vbo; int capacity; int used;`
   - 每个 tile 上传时按 16 字节对齐追加（顶点格式 POSITION_COLOR，16 B/顶点）；
   - 容量不够时按 1.6× 扩容：新建 buffer → `glCopyBufferSubData` 或重传（简单起见重传）；
   - 记录 `Map<Long, Range(byteOffset, vertexCount)>`。
2. 自建 VAO：位置 3×float offset 0、颜色 4×ubyte normalized offset 12，
   stride 16，`glVertexAttribPointer` 指向 arena。
3. draw：`shader.apply()` 一次（ModelViewMat / ProjMat / DepthA / DepthB /
   Sampler2 = lightmap），然后每个可见 tile 一次 `glDrawArrays(TRIANGLES, first, count)`。
4. 释放：`glMapBufferRange` 空位复用（第一版可以不做，只做“末尾追加 + 满则重建”）。

预期：uniform 设置 390 次 → 1 次，bind 390 次 → 2 次；顶点上传次数不变。

## 步骤 B：multiDraw（要 GL 4.3）

把步骤 A 的逐 tile `glDrawArrays` 换成一次
`glMultiDrawArrays(GL_TRIANGLES, firsts[], counts[], n)`（LWJGL: `GL43.glMultiDrawArrays`）。
每帧在 CPU 侧拼两个临时 int 数组，按径向剔除结果过滤。

需要确认：
- 当前 GL 上下文版本 ≥ 4.3（NeoForge 1.21.1 在 Windows 上一般 4.6，但仍要运行时判断，
  低于 4.3 时退回步骤 A）；
- Iris/Sodium 兼容：`glMultiDrawArrays` 走原生 GL，Iris 的 shader 管线可能拦截
  `glDrawArrays`，不确定是否同样拦截 multiDraw。**这是必须实机验证的第一件事**。

## 为什么现在不做

这两步都只能靠画面验证（VAO 布局、属性偏移、uniform 名字、绘制顺序任一错就是黑屏/错位）。
编译通过与 scratch 检查都证明不了“画出来是对的”。等一次实机：
先上步骤 A，看一眼远景正常；再上步骤 B，看一眼光影/正常都正常。

## 实机检查表

- 远景是否仍出现、颜色/亮度是否与 1.2.40 一致；
- 走动时是否抖动（矩阵只设一次，若某处仍按 tile 改 modelview 会抖）；
- 水面/树叶是否错位（属性偏移错会表现为“顶点被拉成三角形”）；
- F3 的 draw call 数是否明显下降；
- 开 Iris 光影时是否仍正常（若异常，检查 Iris 是否拦截 multiDraw）。
