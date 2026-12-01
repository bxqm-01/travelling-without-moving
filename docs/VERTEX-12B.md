# 顶点 16B → 12B：设计草案（编码层已实现，接线未做）

> 状态：**编码层已实现并通过往返校验**（`core/VertexLayout` + `scratch/VertexPackCheck`，
> 2 万随机样本 + 边界值全部原值还原）；**渲染接线未做**——它同时碰 VAO 属性描述和 shader
> 输入解码，改完只能靠画面判断有没有偏移/错位，和 arena 三次翻车同类风险，等用户在场时再做。

## 现状

- 每顶点 16B：`position 3×float(12B) + color 4×ubyte(4B)`，alpha 里塞 packed light。
- 每列至少一个顶面 quad = 6 顶点 = 96B；3M 列 ≈ 288MB，与实测 `arena≈270MB` 吻合。
- 1.3.9 的顶面贪心（`GREEDY_TOP`）能把平坦区压到 1/1024，但它不改变“每顶点 16B”。

## 目标布局（12B）

```
offset 0  : x  int16   (tile 内局部格，0..512，足够 cell ≤ 16 的 32×32)
offset 2  : z  int16
offset 4  : y  int16   (绝对 Y，−64..320，直接放得下)
offset 6  : rgb 3×ubyte
offset 9  : alpha ubyte (packed light)
offset 10 : 2B padding/保留（可放面朝向或 cell 指数）
```

- x/z 用**局部坐标** ⇒ 每次 draw 需要传一个 `vec2 tileOrigin`，在 shader 里加回世界坐标。
  这会让“每帧一次 uniform”变成“每 tile 一次 uniform”——但对 900 个 tile 只是一次 glUniform2f，
  远小于 draw call 本身，可接受。
- y 用绝对 short：范围 −64..320 全覆盖，不需要缩放。
- 顶点压缩只省 25%（96B→72B/quad），**收益小于贪心**；它的价值主要在带宽与 VBO 尺寸。

## 风险

1. 局部坐标 + 每 tile uniform：任何一处漏设，整块 tile 会跳到原点；
2. 属性步长/偏移改动要同步改 `GlRenderBackend` 的 VAO 设置与 shader 的 `in` 声明类型；
3. 拾取/剔除仍用世界坐标，不能跟着改；
4. 与 Iris 的兼容性未知（它可能替换 shader）。

## 建议顺序

1. 先开 `GREEDY_TOP` 看画面（收益大、改动小、可回滚）；
2. 顶点压缩放在贪心之后，单独一版、单独回滚点；
3. 两者都默认关，实机确认后再谈默认开。
