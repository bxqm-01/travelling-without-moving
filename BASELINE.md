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
