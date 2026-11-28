# Travelling Without Moving — v1.0.1-beta 框架设计（重写线）

> 状态：设计稿，待用户确认后进入 P0。现有 `lodview-1.0.0.jar` 保留为回滚基线。
> 旧实现（0.4.8 实验线）作为**参考**保留在 `main`，不删除；新线在 `rewrite/1.0.1-beta` 分支。

---

## 1. 目标与非目标

### 目标
1. **兼容性优先**的超远视距 LOD：不要求接管原版地形，不绑定 Sodium/Iris。
2. **可定位**：任何一个“洞 / 层 / 缝”，必须能在数据层被计数、被枚举坐标，而不是只在画面上出现。
3. **可回滚**：每个里程碑独立可运行；1.0.0 jar 随时可换回。
4. **长期性能**：32 区块视距下，LOD 增量 ≤ 0.55 ms（基线 690 fps ≈ 1.45 ms，目标 ≥ 500 fps）。
5. **黑盒化**：数据层 / 计算层 / 执行层之间只通过接口通信，单层可替换、可单测。

### 非目标（本期）
- 完整光影兼容（Iris 路径只保留开关，不承诺）；
- 移动端（Pojav）；
- 多人服务端的完整 tile 协议（先留接口，后做）。

---

## 2. 保留的已验证资产（作为黑盒复用）

| 资产 | 位置 | 为什么保留 | 已知坑 |
|---|---|---|---|
| FBO 深度合成 | `LodCompositor.java` + `lod_composite.*` | 唯一被用户认可的“LOD 不压地形”方案 | 自建 FBO 必须 unbind 回主 RT；天空深度=1.0 要当无限远 |
| 生成队列 | `LodGenQueue.java` | 服务端 `getChunkFuture(FULL)` 异步生成、限速、优先级的经验 | 结果不一定是 LevelChunk；`getChunkNow` 空壳要排除 |
| region 读取 | `RegionSampler.java` | 存档读取、异步 IO、LRU 的经验 | 高度相对 minY、水/树叶/雪的下探规则 |
| 三个 shader | `lod_terrain / lod_terrain_tex / lod_composite` | 已跑通的顶点/光照/合成链路 | GLSL `packed` 是保留字；图集 UV 必须在 CPU 算 |
| 边界数学 | `Boundary.java` / `LodLayout.java` | 圆/方边界、原版覆盖判定的历史结论 | 两层判据必须同一条列边界；方形会“方框套方框” |

> 复用方式：**接口不变、内部可重写**。旧文件保留在 `main` 作为对照，不在新线继续打补丁。

---

## 3. 三层架构

```
          ┌──────────────── 数据层 (LodStore) ────────────────┐
          │  LodData: h[] / rgb[] / state[] / version          │
  sources │  唯一写者：RegionProvider / GenProvider / LiveScan │
          └───────────────▲───────────────────────────────────┘
                          │ snapshot(tile)  (只读、带 version)
          ┌───────────────┴───────────────┐
          │  计算层 (TilePipeline)         │  MeshBuilder: snapshot → Mesh
          │  纯函数，不碰世界/文件/GL       │  可在 worker 或分帧执行
          └───────────────▲───────────────┘
                          │ Mesh (带 version，ownership 明确)
          ┌───────────────┴───────────────┐
          │  执行层 (LodRender)            │  upload / draw / dispose
          │  只做 GL，不取数               │  合成走 LodCompositor
          └───────────────────────────────┘
```

### 3.1 数据层接口（黑盒）

```java
interface LodStore extends AutoCloseable {
    ColumnView column(int wx, int wz);
    TileSnapshot snapshot(int tx, int tz);
    int version(int tx, int tz);
    void addListener(TileListener l);
    void removeListener(TileListener l);
    LodStats stats();
    void clear();
}

record ColumnView(int height, int rgb, int light, State state) {}
record TileSnapshot(int tx, int tz, int version, int valid,
                    short[] heights, int[] rgb, byte[] light, byte[] state) {}
enum State { NONE, LIVE, REGION, GEN2, GEN, INTERP }

// LodStore 接口只读；写入口是 MapLodStore（tile 级锁 + 版本号）
void setColumn(int wx, int wz, int height, int rgb, int light, State state);
void setColumn(int wx, int wz, int height, int rgb, State state); // 兼容：light = 0x0F
```

光照字段（P5c 起进入数据层）：

- `light` 是 `block << 4 | sky`（0..255，与原版 `LightTexture.pack` 同口径），**逐列一个值**，不是逐顶点；
- `ColumnView.DEFAULT_LIGHT = 0x0F`（方块光 0 / 天空光 15）：光照未知、旧数据源、region/GEN 统一用它，
  与 P5c 之前的占位值完全一致，渲染结果不会变暗；region/GEN 的真实光照待 provider 升级；
- `light` 只对 present 列有意义（NONE 列不产生几何、不进顶点流）；`TileSnapshot.lightAt(lx,lz)` 按无符号读取；
- 写入口的同值比较包含 `light`：只有 light 变化也会 `version++` 并通知监听器（重复写同值不产生版本）；
- `INTERP` 补洞时 light 与 height/rgb 一样取邻居通道均值：block、sky 两个 4 bit 通道分别平均后拼回。

状态机（唯一允许的迁移）：

```
NONE ──region──▶ REGION ──写盘失败/过期──▶ NONE
NONE ──live───▶ LIVE   ──区块卸载──▶ REGION 或 NONE
NONE ──队列───▶ GEN2/GEN ──被真实数据覆盖──▶ REGION/LIVE
NONE/缺列 ──邻列≥2──▶ INTERP ──真实数据到达──▶ 对应态
```

不变量：
- **I1** 渲染出的每个顶点都来自 `state != NONE` 的快照；
- **I2** 状态只能由 `LodStore` 写，provider 只能提交“候选数据”；
- **I3** 渲染线程不做世界读写、不做文件 IO、不做逐列世界查询；
- **I4** mesh 带 `version`；`version` 落后于快照时不得绘制。

### 3.2 计算层接口

```java
interface MeshBuilder {
    Mesh build(TileSnapshot snapshot, MeshOptions options);
}
record MeshOptions(int cell, float yOffset, int skirtDepth, boolean walls, LightMode lightMode) {}
record Mesh(ByteBuffer data, int vertexCount, int indexCount, int version) {}
```

- 顶点格式固定 `POSITION_COLOR`（16 B/顶点：float3 + rgba）；alpha 携带 packed light（`LIGHTMAP` 模式下逐列取快照 `light`，`FLAT` 模式恒 255），顶点缓冲与 GL 句柄解耦，便于离线测试。

- 线程模型：首版单线程分帧（每帧 1 tile / 3 ms）；P2 验收通过后挪 worker。
- `ColumnMesher` 保留为内部实现，不再被渲染层直接调用。

### 3.3 执行层接口

```java
interface RenderBackend {
    void upload(int tx, int tz, Mesh mesh);
    void draw(FrustumInfo frustum, float partialTick);
    void dispose(int tx, int tz);
    void invalidate(int tx, int tz, int version);
}
```

- 数据供给：`LodRuntime` 订阅 `LodStore` 变更，把 `snapshot.version` 传给 backend。
- 合成：`LodCompositor` 仍是唯一出口；四个 layer 只是同一 backend 的 mask。

---

## 4. 数据精度与分层（沿用，但同一套判据）

| 层 | 范围 | 采样 | 说明 |
|---|---|---|---|
| L1 | 0–RD | 原版 | 不接管 |
| L2 | RD–768 | 1 格 | 圆边界，列级裁剪 |
| T2 | 768–1024 | 4 格 | 方形世界对齐 |
| T3 | 1024–2048 | 8 格 | 方形 |
| L4 | 2048–8192 | 128 格 | 一格一区块，后续可换地平线带 |

所有层共用 `Boundary` 的 `hi/lo`，**同一列只能属于一层**；这条写成单元测试。

---

## 5. 可观测性（框架的一部分）

1. HUD：`v1.0.1-beta | states NONE/REGION/LIVE/GEN2/GEN/INTERP | tiles | drawCalls | mspt`。
2. 命令 `/lodview stats`：六态总数、按层统计、NONE 的前 20 个 tile 坐标。
3. `dump(tile)`：输出 32×32 state 图（字符：`N/L/R/2/G/I/.`）。
4. 断言模式（`-Dlodview.assert=true`）：绘制前校验 I1/I4，违反即抛异常并打印 tile。
5. 日志：每个 tile 的 version 变化一行，便于回放。

---

## 6. 性能预算

| 项 | 预算 | 验证 |
|---|---|---|
| 每帧 mesh 构建 | ≤ 3 ms | 日志 `buildMs` |
| 每帧上传 | ≤ 0.5 ms | 日志 `uploadMs` |
| draw call | ≤ 200（L2+T2） | HUD |
| 常驻内存 | ≤ 300 MB（含 GEN 表） | F3 / 日志 |
| 帧率 | ≥ 500 fps @32 区块 | 用户实机 |

---

## 7. 里程碑与验收

| 阶段 | 内容 | 验收（必须可复现） |
|---|---|---|
| P0 | 分支、`PLAN.md`、接口骨架 | 编译通过，旧 jar 不动 |
| P1 | `LodStore` + 六态 + HUD/命令 | 随机 1000 列抽样与 stats 完全一致；dump 可读 |
| P2 | `TilePipeline` + 合成高度场测试 | 平地/斜坡/断崖/空洞四种图无缝、无重叠 |
| P3 | Region/Gen 写入 Store，精度分层 | 1024 格内 NONE=0（除未生成边缘）；NONE 坐标可列 |
| P4 | 渲染接入 + 合成 | 离线边界扫描 0 列未覆盖；实机边界无洞 |
| P5 | 性能与回退开关 | ≥500 fps；一键切回 1.0.0。**当前**：光照入数据层、半径外淘汰、保守径向剔除（CullingCheck 24 断言）已完成；实机 fps 与 1.0.0 换 jar 回滚仍待用户验证 |

每个阶段单独 commit；P1 结束停一次，给用户看 stats。

---

## 8. 未来规划（留接口）

1. **L2 贴图层**：贴图 mesher + 图集；接口 `MeshOptions.lightMode/textured`。
2. **光照**：live 用真实 lightmap；region/GEN 用 block-light 标记 + 天空时间；后续加 AO。
3. **大气与曲率**：`T = exp(−σ0·d·exp(−(y−76)/H))`、`y −= d²/(2R)`；接口 `RenderBackend.setSkyParams`。
4. **动态视距**：`R = 162.6·√y` 封顶 2048；热格权重队列。
5. **服务端供数**：`/lodview sync` 协议；单机集成服优先。
6. **持久化**：GEN 落盘（16 KB/tile），跨会话复用。
7. **方块编辑**：编辑事件 → `Store.markDirty` → 重建。
8. **光影兼容**：最后做，独立开关。
9. **水面/冰/雪**：统一 `fluidSurface` 语义，避免 region/GEN 口径差。

---

## 9. 知识索引（避免重复踩坑）

- `ARCHITECTURE.md`：旧实现逐模块说明（保留，作为对照）；
- 渲染坑：自建 FBO 必须 unbind；`drawWithShader` 前先 `bind()`；`setShader` 不绑 program；bob 在投影里（`P' = P×B`）；
- 数据坑：`getChunkNow` 空壳、`getChunkFuture` 返回包装、region 高度相对 minY、`getMapColor` 不能当显示色；
- 边界坑：两层判据必须同一条列边界；方形判定会“方框套方框”；
- 观测坑：先确认实机加载的是哪个 jar（HUD 版本号）。

---

## 10. 风险与回退

| 风险 | 处理 |
|---|---|
| 新框架观感回退 | 每阶段与 1.0.0 截图对比；保留 A/B 开关 |
| 数据层引入额外拷贝 | 快照复用数组，只在 version 变化时复制 |
| worker 线程竞争 | 首版单线程；接口预留 `Executor`，P2 后再开 |
| 版本混乱 | 只部署最新 jar；旧 jar 放 `build/libs/archive/` |

回退：把 `lodview-1.0.0.jar` 拷回 `mods`，删掉新 jar。
