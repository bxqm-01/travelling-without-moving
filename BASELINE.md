# 基线：1.5.84（结构重组前的冻结基线）

- 版本：`travelling_without_moving-1.5.84-beta.jar`（187488 B）
- commit：`80f40be`（分支 `feature/mist`）
- tag：`baseline-1.5.84`
- jar SHA256：`C9A395F1070BC8C341C4EC8137FF9CC92AFFBFF87FC90C7EBFDDBE62D46D1BAF`
- 备份副本：`baseline/travelling_without_moving-1.5.84-baseline.jar`
- 部署位置：`D:/deepseekH/新建文件夹/versions/Rapid Optimization/mods/`
- 内容：1.5.78–1.5.83 水汽方案（MistField 距离场+边缘高度雾、裙边 1 格、过渡 256 格）+ 1.5.84 HUD 行宽均衡；
  门禁 VertDump `17346 / f3dee3ac…`、VertDumpL3 `17382 / 27b5ac1b…`。
- 用途：S0–S5（正确性/冗余清理、渲染器拆分、L2/外层统一、策略收口、清理）的行为对照与回滚基线；
  结构计划见 `docs/ARCH-2.md`。
- 回滚：把 `baseline/travelling_without_moving-1.5.84-baseline.jar` 复制回 mods，删掉其它 `travelling_without_moving*.jar`。

---

# 基线：1.5.49（批次 4 完成，用户实测“性能明显要更好，加载得也更快”）

- 版本：`travelling_without_moving-1.5.49-beta.jar`（167023 B）
- commit：`e39af66`（代码 `4de2f8f`）
- tag：`baseline-1.5.49`
- jar SHA256：`034A1E19838A245978D5B5E44708A9A810FF75ED6143E9B65D880E1AA04D3B8E`
- 备份副本：`baseline/travelling_without_moving-1.5.49-baseline.jar`
- 部署位置：`D:/deepseekH/新建文件夹/versions/Rapid Optimization/mods/`

## 这一版包含什么

- 批次 4 完成：缓存请求状态机（A1）、外层域统一 Chebyshev 与脏队列范围过滤（A2/A3）、multiDraw 失败降级/渲染异常隔离/外层上传预算（A4）、TickQuota 与 HudWindow/诊断开关（B/D）、遮挡 blockedRect 重写与相机统一（C1/C2）；
- 层：L2 cell1 0–768、L3 cell2 768–1024、L4 cell4 1024–2048（region-only，可 `-Dlodview.l4off=true` 关）；
- 渲染：multiDraw + scissor 合成 + 宽投影/深度合成；离线门禁 VertDump 17346/ec205625…、VertDumpL3 17382/adac36a6…；
- 实测：L2 tiles=1863、cols=1,905,260、draw=647/824、arena=230.9/183.3/232.9MB、build=+40/s、prune=2ms/0；用户认可“性能明显要更好，加载得也更快”。

## 回滚方法

把 `baseline/travelling_without_moving-1.5.49-baseline.jar` 复制回 mods，删掉其它 `travelling_without_moving*.jar` 即可。更早的回滚点见下方 1.2.45 段落。

---

# 基线：1.2.45（用户实测“非常稳定、效果非常优秀”）

- 版本：`travelling_without_moving-1.2.45-beta.jar`
- commit：`fde4500`
- tag：`baseline-1.2.45`
- jar SHA256：`4321DDDD7B30F508DF27CED9CA398B0987EC2F3CB78741297FF975CB42270E5F`
- 备份副本：`baseline/travelling_without_moving-1.2.45-baseline.jar`
- 部署位置：`D:/deepseekH/新建文件夹/versions/Rapid Optimization/mods/`

## 这一版包含什么

- 数据层：Region → GEN → GEN2 → INTERP 阶梯，LIVE/REGION/GEN2/GEN/INTERP 五态 + 写入口 tier 守卫；
- 渲染：arena 单 VBO 合批（16 B/顶点、扩容 compact、direct buffer 上传），每帧只设一次 uniform；
- 光照：`setDefaultUniforms` 绑定 Sampler0..11（Sampler2 = 原版 lightmap），列内打包 block/sky 光；
- 线程：snapshot→顶点在 `LodView-mesh` 单线程池，上传在客户端线程，按版本闸门丢弃过期结果；
- 调度：RebuildGate（built/failed 版本记忆）、脏队列去重、REGION 回调标脏、事件钩子（破坏/放置/邻居更新）；
- 地表：`MOTION_BLOCKING` 取地表（花草不削顶、雪层保留），水色按深度，自发光按环境光判定；
- 视觉：2.5D 列 LOD，区块边界无缝、无层状、无翻层。

## 实测表现（用户 1.2.45 反馈）

- “非常稳定，效果非常优秀”；
- 视距 32 时约 500 fps（1.2.40 基线为 350）；
- 远景有颜色、与近景衔接正常。

## 回滚方法

把 `baseline/travelling_without_moving-1.2.45-baseline.jar` 复制回 mods，删掉其它 `travelling_without_moving*.jar` 即可。
