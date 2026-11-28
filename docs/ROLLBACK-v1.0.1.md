# 回滚指南（v1.0.2-beta ↔ 1.0.0）

## 1. 版本与产物

| 版本 | jar | 字节 | 说明 |
|---|---|---|---|
| 1.0.0 | `build/libs/lodview-1.0.0.jar` | 65504 | 行为基线，单环 L3 + 区域数据，无 v2 框架 |
| 1.0.1-beta | `build/libs/lodview-1.0.2-beta.jar` | 107059 | v2：LodStore/TilePipeline/RenderBackend，F9 切换 |

- 1.0.0 SHA256：`7A81ACB4FEDF38AFDA8449628FDCE1F0956B67E00E7BCBA396F4671E3E765576`
- 1.0.0 的 `META-INF/neoforge.mods.toml` 实测：`modId="lodview"`、`version="1.0.0"`（回滚后可用 HUD/日志核对）
- 实例 mods：`D:\deepseekH\新建文件夹\versions\Rapid Optimization\mods\`（同 modId `lodview`，**只能放一个**）

## 2. 从 1.0.1-beta 回滚到 1.0.0

1. 完全退出游戏（关到启动器）。
2. 删除 `mods\lodview-1.0.2-beta.jar`。
3. 把 `D:\deepseekH\lodview\build\libs\lodview-1.0.0.jar` 复制进 `mods\`。
4. 重启，进存档；HUD 不再显示 `TWM v1.0.2-beta`，而是旧版布局。

## 3. 从 1.0.0 升回 beta

1. 退出游戏，删除 `mods\lodview-1.0.0.jar`。
2. 复制 `build\libs\lodview-1.0.2-beta.jar` 进 `mods\`。
3. 进存档后按 **F10** 打开/关闭 v2；`USE_V2` 默认 false，行为与旧版一致。

## 4. 判定是否回滚成功

- 崩溃：`versions\Rapid Optimization\crash-reports\` 最新文件里 mod list 只有 `lodview` 一行，版本号应为目标版本。
- 世界内：`logs\latest.log` 里 `[LodView]` 行不再出现 `v2` 字样（1.0.0 无 LodRuntime）。
- 数据：两种版本共用 `<存档>/lodview` 目录（若有），回滚不删数据。

## 5. 注意

- 两个 jar 的 modId 相同（`lodview`），同时存在会因重复 modId 启动失败。
- 回滚不需要删 world；但 v2 的 `LodGenQueue` 生成过的区块会留在存档 region 里，属正常副作用。
