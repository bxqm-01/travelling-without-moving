# LodView 违反点修复状态（1.2.25-beta）

来源：`docs/MECHANISM-v1.2.18.md` 的 V1–V9 / R1–R10。
每个“已修”都对应一次 git 提交；标“待实机”的项只有代码/离线证据，没有画面证据。

| 编号 | 症状 | 机制 | 状态 | 证据 |
|---|---|---|---|---|
| V1 | 三角弧形缝 | 内圈整 tile 按中心丢，角落落到原版覆盖外 | 排除 | `scratch/CoverageCheck`：rd=8/12/32 双弃列 0 |
| V9 | 边缘 pop-in | RadialCull 侧向剔除 | 排除 | `scratch/CullCheck2`：屏幕内可见列被剔 0 |
| V2 | tile 边界竖缝/旧墙 | 墙读邻列，只按本 tile 版本重建 | 已修 `b9c035d` | 邻列变化触发四周 tile 重建；待实机 |
| V3 | 十字框/箱形 | 内部缺列也按 24 格深裙边 | 已修 `efa4a1a` | `scratch/SkirtCheck`：verts=6162，skirt2=12，skirt24=0（PASS） |
| V5 | 近景 8×8 板 | 远处按 8 格抽取的数据被近处复用 | 已修 `8cfee0d` | STEP 记录 + 走近重抽；待实机 |
| V6 | 飞远回来不重填 | `filled` 只增不清 + 半径淘汰 | 已修 `92a3c97` | `scratch/V6Check`：v1=1024→remove v=-1 filled=false→refill v=1024（PASS） |
| — | 跑动翻层 | 合成端 VanFar 从含 bob 的投影反解 | 已修 `fc61f53` | VanFar 常量 `max(64, rd×64)`；待实机 |
| — | 边界带压盖 | LOD 源 far 误用 `rd×16`（应为 `rd×64`） | 已修 `fc61f53` | 深度解码距离对齐；待实机 |
| V4 | 沿 tile 边竖缝 | INTERP 只在本 tile 内 | 已修 `d9c16b6` | `scratch/V4Check`：written=1024，edge=INTERP h=72（64/80 均值，PASS） |
| V7 | 颜色/光照不同源 | live 真光、region 0x0F、GEN 服务端光；WORLD_SURFACE 含花草 | 部分 | 取色已统一 BlockColor；光照仍分源 |
| V8 | 注释与常量不符 | 历史遗留 | 部分 | 随改动逐步修正 |
| — | 441 draw call | 每 tile 一次 drawWithShader | 未修 | 需要合批 |

## 待实机验证清单（按优先级）

1. 走近：8×8 板是否随距离细化（V5）。
2. 跑动：LOD 是否还相对地形上下浮（VanFar/bob）。
3. 沿 tile 边竖缝、十字框是否变薄/消失（V2/V3/V4）。
4. 飞远再回来：LOD 是否重新填满（V6）。
5. F12：`[LodView] holes` 的 `none`/`dist`，给三角归类。

## 回滚

- 1.0.0：`build/libs/lodview-1.0.0.jar`（SHA256 见 `docs/ROLLBACK-v1.0.1.md`）。
- 当前部署：`mods/lodview-1.2.25-beta.jar`。

## 1.2.30 数据管线修复（2026-11-29）

- 写入口等级守卫：LIVE(4) > REGION(3) > GEN2(2) > GEN(1) > INTERP(0)，低来源不得覆盖高来源；同来源允许刷新。
- REGION：读盘完成回调标脏（此前永不回填）；MISSING 每 200 tick 过期；reset 清 tried/regionDir 并按世界路径键控（修换存档读错 mca）。
- 填充预算：isCovered（全 LIVE/REGION）的 tile 直接跳过；written 只统计真正变化的列；扫描上限防饿死。
- refreshNearest 加环游标；方块破坏/放置/邻居更新事件 → tile 标脏重读；淘汰移到最后仍每 tick 执行（数据+VBO+filled 三清）。
- 离线证据：scratch/StoreTierCheck PASS（等级守卫 5 项 + 覆盖跳过 2 项）。
## 1.2.38：S2 状态位合一 + meshing 挪 worker

- LodTileFiller：filled/covered 两个 Set 合并为 Map<Long,Integer> tileState（FILLED=1 / COVERED=2），
  fillSome 语义不变（先记 FILLED 再填，异常不重试）。FillerCheck PASS（180 项）。
- LodRuntime：snapshot→顶点 的 pipeline.build 移出客户端线程，改到守护线程 LodView-mesh；
  tick 只提交（≤8/tick），结果在下一 tick 开头 drainMeshResults 回主线程上传；上传前校验
  store.version == 提交时版本，过期直接丢弃；shutdown 关闭线程池并清队列。
- 离线：ColumnCheck / RecipeCheck / StoreTierCheck / FillerCheck 全 PASS。
  线程路径只能在游戏内观察（LodView-mesh 线程存在、tick 日志 building= 收敛）。
- 新增 scratch/ThreadBuildCheck.java：同一快照 4 线程并发 build 16 次，输出与单线程基线
  逐字节一致（verts=15402 / bytes=246432）；单次 build 平均 197 µs ⇒ 8 tile/tick ≈ 1.6 ms，
  放在 worker 上不再占主线程。
## 1.2.39：失败版本记忆（防重建预算被坏 tile 吃掉）

- mesh worker 构建抛异常时，旧代码只是不记 builtVersion → 同一份数据每 tick 又被提交，
  8 个/tick 的重建名额会被一个永远失败的 tile 反复占住（worker 空转、日志刷屏、其它 tile 排队）。
- 现在记 failedVersion(key → version)：同版本不再提交；数据版本一变（或亮度重建、
  换世界、淘汰）就自动清掉重试。
- 顺带：shutdown / 淘汰 / 亮度循环都会清 failedVersion，避免残留。
## 1.2.40：重建闸门独立成类（可离线测）

- 把 1.2.39 的 builtVersion / failedVersion 两张表合并成 core/RebuildGate：
  stale(key,version) 一个判断回答“要不要提交”，失败/成功/淘汰/换世界四条路径共用。
- LodRuntime 里内圈挖空、tile 消失、drain、reload、邻居重排、淘汰六处改用闸门；
  逻辑不变，只是不再散在两个 Map 和四处 if 里。
- 新增 scratch/RebuildGateCheck（13 项）：新 tile 提交、已建不提交、换版本提交、
  失败同版本不提交、失败后新版本提交、成功后清失败、forget 可重建、空网格算已建、
  builtKeys 并集、clear 全清。
- 六份检查全 PASS（Column/Recipe/StoreTier/Filler/RebuildGate/ThreadBuild）。
## 1.2.41：合批步骤 A（arena 单 VBO + 逐 tile glDrawArrays）

- GlRenderBackend 不再每 tile 一个 VertexBuffer：所有顶点追加进同一块 arena VBO
  （16 B/顶点，扩容用 glCopyBufferSubData 保留旧内容），自建 VAO（attrib0 pos 3f、
  attrib1 color 4ubyte normalized、stride 16）。
- draw：只设一次 ModelViewMat / ProjMat / ColorModulator / DepthA / DepthB，shader.apply()
  一次，然后逐 tile glDrawArrays(first,count)。uniform 设置 390 次 → 1 次。
- 顶点格式与 DefaultVertexFormat.POSITION_COLOR 一致，shader 未改；淘汰只摘区间不搬数据。
- ⚠️ 只能在游戏内验证画面；回滚：mods 换回 build/libs/travelling_without_moving-1.2.40-beta.jar。
## 1.2.42：修 arena 覆盖（远景变黑的根因）

- 1.2.41 在替换同一 tile 时执行了 used -= oldBytes，但旧区间并没有从 buffer 里释放，
  于是下一次追加会写到旧区间上，把别的 tile 的顶点覆盖成垃圾（表现：远景全黑、或形状错乱），
  而且帧率会“虚高”（很多 tile 的 draw 区间已无有效数据）。
- 现在：used 只增不减；每 tile 保留一份 CPU 顶点副本，扩容时把仍然有效的 tile
  重排进新 buffer（compact），空洞在这一刻清掉；释放只摘引用，不还空间。
- 代价：每 tile ≈24 KB 主机内存（933 tile ≈22 MB）。
## 1.2.43：修 EXCEPTION_ACCESS_VIOLATION（heap ByteBuffer 传给 glBufferSubData）

- 1.2.42 的 CPU 副本用 yte[] + ByteBuffer.wrap(...) 上传，heap 缓冲没有 native 地址，
  GL15C.nglBufferSubData 直接把野指针交给驱动 → nvoglv64.dll 里 ACCESS_VIOLATION
  （hs_err 的 Java 栈：GlRenderBackend.write → upload）。
- 现在副本是 ByteBuffer.allocateDirect(bytes)，上传时 duplicate().rewind()，
  重排用 capacity() 计算长度。
## 1.2.44：回滚 arena 合批，恢复逐 tile 绘制

- 1.2.41–1.2.43 的 arena 路径在实机下远景仍是黑的（1.2.42 还崩过一次驱动）。
  黑屏原因不能只靠离线推断定位（属性布局与 shader 绑定都只能画面验证），
  为避免继续盲改，先把 GlRenderBackend 退回 1.2.40 的逐 tile VertexBuffer 实现。
- 保留：改名、meshing worker、失败记忆、RebuildGate、1.2.30–1.2.37 的所有数据/颜色修复。
- 性能回到 1.2.40 基线（约 350fps@32）；合批方案留在 docs/BATCH-PLAN.md，等能在游戏内迭代时再做。
## 1.2.45：黑屏真正根因——缺 setDefaultUniforms（Sampler2 没绑 lightmap）

- 反汇编 VertexBuffer._drawWithShader：它先调 shader.setDefaultUniforms(mode, view, proj, window)，
  再 shader.apply()，最后 draw()（draw 里才 ormat.setupBufferState()）。
- setDefaultUniforms 里有个循环：把 Sampler0..11 逐个设成 RenderSystem.getShaderTexture(i)。
  Sampler2 = 原版 lightmap。
- 1.2.41–1.2.43 的 arena 路径只手动设了 ModelViewMat/ProjMat/ColorModulator，**从未设 Sampler2**，
  于是它停在默认 0，光照查到别的纹理 ⇒ 几何正常画出（帧率反而更高）但整片发黑。
- 修法：arena 的 draw 改走 shader.setDefaultUniforms(VertexFormat.Mode.TRIANGLES, view, proj, mc.getWindow())，
  再补 DepthA/DepthB，最后 apply()。属性布局/缓冲类型都不用改。
## 1.2.46：P0 观测（HUD + 首次绘制日志 + BENCH）

- HUD 追加 rena=已用/总量MB 与 job=构建中/待上传：把内存与 worker 队列变成可读数。
- 首次成功画出 tile 时打一行 [LodView] first draw ok: tiles=… drawn=… arena=…MB/…MB，
  用于确认 arena 路径真的在跑（而不是退回旧路径还“看着正常”）。
- 新增 docs/BENCH.md：记录表 + 取数步骤 + 判读规则（job 堆积、arena 增长、draw 差距）。
- 只改观测，不动数据/绘制；六份 scratch 检查仍全 PASS。
## 1.2.47：P2 磁盘 LOD 缓存（编解码 + 接线）

- 新增 core/LodCache：magic/version/world/tx,tz/count + 1024 位 bitmap + 每列 7 字节
  （short height + rgb24 + light + state）；截断/魔数错/世界不符/计数不符一律返回 null。
- 新增 client/LodCacheStore：单线程 IO（LodView-cache），目录
  {@code <gameDir>/lodview-cache/<worldKey>/<tx>_<tz>.bin}。
- 接线：没有数据的 tile 先请求读缓存 → 读回按 State.GEN 灌进 store（写入口等级守卫让
  REGION/LIVE 覆盖它，所以缓存永远盖不过真值）→ 触发重建；成功上传的 tile 每 tick 最多写 4 份缓存。
- 离线：scratch/LodCacheCheck 15 项 PASS（含负高度、截断、魔数、世界不符、bitmap/count 不符）；
  其余六份检查仍 PASS。
- 预期：第一次进世界边玩边写盘；之后再进，已有缓存的地方不用等 region 解析就能先出地形。
## 1.2.48：缓存失效链（LOGIC 版本）+ HUD 命中计数

- LodCache 头增加 LOGIC（取色/高度/光照规则版本）：规则一改就 +1，老缓存整体失效。
  这解决“旧规则的颜色永远留在没有 region 覆盖的地方”这一类隐性错误。
- HUD 追加 cache=命中/请求 save=写入；文件不存在、逻辑版本不符、坏文件都算 miss。
- LodCacheCheck 增加“旧 LOGIC 被拒”用例（共 16 项），仍 PASS；其余六份检查 PASS。
## 1.2.49：首屏预热（按半径由近到远请求缓存）

- 新增 core/RingWalker：0 环 (0,0)，之后每环 8r 格，保证“由内到外、不重不漏”。
- LodRuntime 每 tick 从游标取 12 个 tile 请求缓存；换世界（LodCacheStore.epoch 变化）
  时游标归零，所以进世界是从近处开始铺，而不是随机冒块。
- 离线：scratch/RingWalkCheck（R=0..6，覆盖数 =(2R+1)^2、无重复、环序不回退）PASS；
  其余七份检查仍 PASS。
- 限制：视距在预热途中变大时，游标不会自动扩到新半径（下次进世界生效）。
## 1.2.51：批 2 静默风险修复（2026-11-30）

- 维度跟随：LodGenQueue 用玩家所在维度（原来硬编码 OVERWORLD，下界/末地会画主世界地形）。
- fail() 后可恢复：换世界/维度时 enabled 重新置 true（原来一次异常永久关闭）。
- shader 失败清引用：注册失败时 terrainShader/compositeShader 置 null，避免用已关闭的 program 静默变黑。
- 缓存不回头：applyCacheLoads 只填 NONE 列（同优先级 GEN 不再被上一局覆盖）；读盘任务按请求时的 world/epoch 校验，换世界后的结果直接丢弃；坏文件/异常释放 REQUESTED 以便重读。
- 上传失败重试：arena ensureCapacity 重排失败整体回滚（旧 vbo/偏移保留）；upload 异常不再被吞，调度层不记 built，下个 tick 重试（日志每 tile 一次）。
- 淘汰并集加 failedKeys：失败表不再只增不减。
- fillSome 异常撤销 FILLED 标记，避免半套数据挂到本局结束。

离线：九份 scratch 检查全 PASS。

## 1.3.7 – 1.3.11（内存改造三步）

- **1.3.7** 删 copies 每 tile 常驻直缓（约 240MB），上传改单块 256KB 复用暂存；扩容/紧凑重排改 glCopyBufferSubData 从旧 VBO 搬（槽偏移不变）。读数 copies= 应接近 0。
- **1.3.8** RADIUS_CHUNKS 64→24、PRUNE_RADIUS 1.3×：生成半径对齐 L1 覆盖（24 tile × 32 = 768 格），消除"站定仍持续生成"的空转环。
- **1.3.9** 顶面 2D 贪心合并（MeshOptions.GREEDY_TOP，默认关）；GreedyCheck：平坦 1024→1、起伏 1814→1109（1.64×），顶面覆盖面积前后均 1024 格（cell=2 时 4096）。
- **1.3.10** F7 运行时切换贪心（key.lodview.greedy），HUD 加 greedy=on/off，切换时 gate.clear() 全量重建。
- **1.3.11** 12B 顶点编码层 core/VertexLayout + VertexPackCheck（2 万随机+边界值往返全等）；渲染接线未做，见 docs/VERTEX-12B.md。
- 检查：17 份 scratch 全绿（含修掉 PipelineCheck 的 V3 裙边断言、StoreCheck 的 tier 守卫断言）。
- 待实机：①② 的 copies=/gen= 读数；F7 开启后的接缝/色差；12B 接线。
## 1.4.11–1.4.16（X1–X3 + S1/S2/S3c）

- X1 dfacd13：TileKey 增加解码访问器（tx/tz/layer/cell/…），6 处手写 >>32 迁走。
- X2 8d0117d：RegionSampler 按维度读 region 目录（DIM-1/DIM1/dimensions/*）；chunk() 在 IO 前快照 dir+generation，reset/换世界后回来的结果整份丢弃、不写 MISSING。
  - gen 半径**未**降到 32：L3 需要到 1024 格（64 区块），降到 32 会让 L3 环带无数据源（1.4.10 的 l3=0 就是这个症状）。真正该做的是跳过 28..47 无人消费的环（见 PLAN-1.4.11 R1）。
- X3 d3ad70e：HUD 增加 miss=（有列但 version<0 的 tile 数，5Hz 窗口）。
- S1 3aee8a1：完成判定改为“铺满 1024 列，或已有数据但本轮不再增长”，不再用 written>0；部分填充的 tile 会重试而不是被永久钉死。
- S2 4038407：ChunkEvent.Unload 也触发重读；chunkLoaded 同时喂 L3 的脏通道（此前 L3 的 onChunkLoaded 无人调用）。
- S3c 93ec72f：缓存 TRIED 在解码失败/重写后撤销，miss 可重试。
- 门禁：VertDump 恒 17346/ec205625…；FillerCheck 180、LodCacheCheck 16 PASS；jar 1.4.16（111322 B）已部署。

待实机：miss= 是否趋 0、外圈空洞是否补上、L3 的 l3= 是否持续增长、卸载后重进是否正确。
## 1.4.19 / S5（2026-12-03）
- L3 构建扫描起点按 tick 轮转（`OuterLayer` 的 ring 起点 = skipTiles + ticks % ringSpan），修“固定从 -x/-z 环开始、有数据的方向永远轮不到”的同类饥饿；预算仍为 1 tile/tick。
- 未改：L3 采样仍 cell=2；未接磁盘缓存（键需带 cell，属下一版）。
- 偏离 PLAN-1.4.11：X2 的“gen 半径回 32”未执行——L3 环带 768–1024 的唯一数据源是 GEN，降到 32 区块（512 格）会直接掐掉它；实测 64 区块才让 `l3=560` 起来。若以后要降，必须先给 L3 接独立数据源。
## 1.4.21 (carve grace + chunk margin)
- carve: tile 被原版完全覆盖后先观察 40 tick（CARVE_GRACE_TICKS）再让位，避免 Sodium 异步重建期间出现瞬时小三角。
- chunksReady: 额外要求 tile 四周各一圈邻区块存在。
- VertDump: verts=17346 sha=ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7（不变）。
## 1.5.21 — P3-a 遮挡统计（只读，零行为）

- core/OcclusionPlan（纯函数）：16 扇区高度场 → 每扇区最大仰角正切；locked() 判 `(topY-eyeY)/dist + margin < tan`。无样本 / 高度 < -1000（无数据）一律不判，宁可不剔。
- LodRuntime.occlusionStats()：每 60 tick 取玩家 ±80 格、step=4 的高度场，遍历半径内 tile 统计"有多少会被挡"，日志 `[TWM] occ: scanned= blocked= maxTan=`，F3 加 `[cull] occ=挡/总 maxTan=`。
- 本版**只统计、不改绘制/加载**，用来在实机里量"地形遮挡到底能省多少"，再决定 P3-b 是否接剔除。
- 门禁：`OcclusionCheck` 12 项 PASS；`build.ps1 -Check` 19 份 ALL PASS；VertDump 17346/ec205625…、VertDumpL3 17382/adac36a6… 均不变。
- 部署：`travelling_without_moving-1.5.21-beta.jar`（139044 B，SHA256 7A06627A…9C04）。
## 1.5.22 — P3-b 绘制期地平线遮挡（L2）

- OcclusionPlan.blockedRect：用 tile 矩形**最近角**算距离（近角更近 ⇒ 更难判遮挡），相机在块内或 <160 格不判。
- GlRenderBackend：上传时记 	ops（Mesh.maxY），draw 循环在径向剔除之后多一道 Occluder.hidden(tx,tz,topY)，命中则跳过提交（计入 occludedTiles），不改变数据与淘汰。
- LodRuntime：扇区地平线表从统计用途转成绘制用途，玩家移动 >16 格或每 60 tick 重建；默认开，`-Dlodview.occ.off=true` 关。F3 `[cull]` 增加 `drawCut=` 与 `occ=on/off`。
- 保守余量 0.06（≈3.4°）、最近角、160 格下限：宁可少剔，不制造可见空洞。
- 门禁：`OcclusionCheck` 17 项 PASS；`build.ps1 -Check` 19 份 ALL PASS；VertDump/VertDumpL3 不变。
- 部署：`travelling_without_moving-1.5.22-beta.jar`（140417 B，SHA256 43E56083…BCDC）。
## 1.5.23 — 遮挡剔除改为 F7 运行时开关

- 1.5.22 用 -Dlodview.occ.off=true 做 A/B，但实机 F3 显示出 occ=off：JVM 属性是隐藏状态、容易残留（本次就是这样被关掉的）。改为 **默认开 + F7 运行时切换**，actionbar 提示「遮挡剔除：开/关」，F3 occ=on/off 同步。
- 不再读任何 JVM 属性；键位 F7（原贪心开关已删，空出）。
- 门禁：OcclusionCheck 17 项 PASS、uild.ps1 -Check 19 份 ALL PASS、VertDump/VertDumpL3 不变。
- 部署：	ravelling_without_moving-1.5.23-beta.jar（140998 B，SHA256 13A23994…00A5）。
## 1.5.24 — prune 限时续扫（阶段基线）

- 实机读数：prune=19ms/17013（10 秒周期一次），是当前唯一的可见顿挫。根因是一次 emoveIf 扫整表。
- 改为 pruneIter：每 2048 条检查一次时间预算（2ms），到点返回 false 并**不推进 stage**，下一轮同一张表继续；扫完才 pruneStage++。⚠️ 实测该描述不成立（见 1.5.25）：每轮都新建迭代器从头重扫，不是续扫。
- 语义不变（仍是超出 pruneRadius() 才算 stale），只是把单次 19ms 摊成多次 ≤2ms。
- 门禁：19 份检查 ALL PASS；VertDump/VertDumpL3 不变。
- 部署：	ravelling_without_moving-1.5.24-beta.jar（141237 B，SHA256 258B390A…7BC22F），备份 aseline/travelling_without_moving-1.5.24-stage4.jar，tag stage-4。

## 1.5.25 — prune 真续扫 + 地下闸（阶段基线修正）

- **修正 1.5.24 的错误描述**：1.5.24 声称“下一轮同一张表继续”，实际每轮 `X.iterator()` 都从表头重扫，且只有 `done` 才推进 stage ⇒ 只要表比一次 2ms 能扫的条数多，stage 永远不前进。按代码采样密度估算 GEN1≈4.6e5 键、GEN2≈1e5 键，而 2ms 只能走 1.6–4.5 万条 ⇒ 实际效果是 stage 被钉死在 GEN1/GEN2，STEP/SEEN 永不清理（比原来的 19ms 更糟）。
- 修法：GEN / GEN2 / GEN1 / STEP 改成**跨调用持有的 keySet 迭代器**（`mapIter` + `mapIterStage`，换 stage 或 `reset()` 时丢弃），单次 ≤2ms，扫完才 `pruneStage++`；PENDING / OUTER / SEEN 是 ≤4096 / 2048 / 8k 的小表，改回**整表 `removeIf`**（实测 ≤1ms，避免 ArrayList 逐条 remove 的平方代价）；预算检查粒度 512，返回前判 `!it.hasNext()`（修“最后一条超预算”误报。
- `Diag.prune(nanos, removed, stage, done)`：HUD 追加 `s<stage>`，未扫完带 `~`（例 `prune=2ms/0 s5~`），否则 `2ms/0` 会被误读成“什么都没删”。
- **地下闸**（遮挡审计 P1）：眼高 < 20 且天光 < 4 时 `occTans = null` ⇒ 完全不剔除，修“从洞口/悬崖下看出去 192–768 硬缺口”；HUD 显示 `occ=on dark`。
- HUD `[cull]` 标注 `L2`（L3 尚未接遮挡，`drawCut` 只统计 L2）。
- 门禁：`build.ps1 -Check` 19 份 ALL PASS；VertDump 17346/ec205625…、VertDumpL3 17382/adac36a6… 不变。
- 部署：`travelling_without_moving-1.5.25-beta.jar`（141926 B，SHA256 9FEE80B7…D4BB）；tag `stage-4` 移到本提交，备份 `baseline/travelling_without_moving-1.5.25-stage4.jar`。
- **已知未修（下一阶段）**：①16 扇区取 max-tan 的横向误差（窄高物抬高一整个 22.5° 楔形，会把轮廓外的远处 tile 也剔）；②地平线表只在移动 >16 格或 60 tick 重建，挖/搭后最多 3 s 用旧表；③`occ=` 统计口径与绘制不同（中心 vs 近角、0.02 vs 0.06、无 160 闸），两数不可互相验证；④`-Dlodview.occ.off` 自 1.5.23 起已不存在（旧文档漂移已在此更正）。

### 1.5.25 实机读数（2026-12-08，rd=32）

- 遮挡开：`[cull] L2 occ=956/1793 maxTan=0.420 drawCut=526 occ=on`，`[L2] draw=186/1047`，**≈575 fps**；
- F7 关闭：`drawCut=0 occ=off`，`[L2] draw=741/1018`，**≈515 fps**；
- 净收益：少提交 526 个 tile ⇒ **+60 fps（约 +11.6%）**；`prune=2ms/0 s4~` 属正常（GEN2 约 1e5 键，2ms 一片需要数轮扫完，`~` 会逐轮前进）。

## 1.5.26 — B1 遮挡收口（stage-4 之后第一步）

- `OcclusionPlan.SECTORS` 16 → 64（扇区张角 22.5° → 5.6°）：修“山脊旁边的谷口被同一扇区的地形误剔”。
- 地平线表随地形变化标脏：`blockChanged` / `chunkLoaded` 置 `occTableDirty`，10 tick 后重建（原先只在移动 >16 格或 60 tick 重建，挖开一堵墙最多等 3 秒才透光）。
- 统计口径统一：`occ=` 改为与绘制期同一判据（`backend.topOf` + `blockedRect`、margin 0.06、minDist 160），HUD `draw=` 分母改为 `skipped + occluded`。
- 离线：`OcclusionCheck` 20 项 PASS（新增扇区边界/扇区宽度/偏离墙方向不判）；`build.ps1 -Check` ALL PASS；`VertDump` 17346/ec205625、`VertDumpL3` 17382/adac36a6 不变。
- 部署：`travelling_without_moving-1.5.26-beta.jar` 142050 B，SHA256 `5CB6267117B27F72F0B8488EC3B92CAC69E9CE05C9FDE80F47D29D564C7E2078`。
- 待实机：挖墙/垒墙后 1 秒内远景是否跟着变；山脊旁边的谷口是否不再整片消失；HUD `occ=` 与 `drawCut=` 是否同量级。
## 1.5.27 — B2 多层对齐（遮挡接到外层 + 消 768–800 重叠）

- **遮挡参数化**：`GlRenderBackend.Occluder.hidden(tx,tz,tileBlocks,topY)`——tileBlocks 由每层 backend 自己传入（L2=32 / L3=64 / L4=128），谓词里不再写死 32。原先若把 L2 的谓词直接借给 L3，L3 的 tile 索引会被当成 32 格 tile 的位置去查，成片误剔。
- **四角保守判定**：`OcclusionPlan.blockedRect` 从“最近角”改为**四角全部被挡才剔**。L3 的 64 格 tile 角宽约 4.8°，而扇区只有 5.625°，单角在 L3 上不保守（近角被挡、远半截伸进无遮挡扇区时整块被剔，天际线出缺口）。只多 3 次常数时间查表。
- **外层接线**：`LayerStack.setOccluder` → `OuterLayer.setOccluder` → backend；`LodRuntime` 构造时 `stack.setOccluder(this::occHidden)`，所有外层共用同一张地平线表（表是“玩家周围的高度场”，与层无关）。
- **消 768–800 重叠**：`LodRuntime.MAX_RADIUS_TILES` 24 → 23（tile 23 覆盖 [736,768)，正好到 L3 起点）。原先 rd≥22 时 L2 建到第 24 环 = [768,800)，与 L3 同表面各画一次（深度打架，也让“遮挡是否生效”无法从闪烁里分辨）。
- **HUD**：`[L3]` 行加 `cut=`（该层上次 draw 被遮挡剔除的 tile 数），与 L2 的 `drawCut=` 同口径。
- 离线：`OcclusionCheck` 20 项 PASS；`build.ps1 -Check` ALL PASS；`VertDump` 17346/ec205625…、`VertDumpL3` 17382/adac36a6… 均不变。
- 部署：`travelling_without_moving-1.5.27-beta.jar` 142339 B，SHA256 `963DB4C72CCB26E286704C4B4B75CE6E236B70892993EA3D0C4B94D88E00CB25`；回滚点 `baseline/travelling_without_moving-1.5.25-stage4.jar`。
- 待实机：站山脊/谷口看 `[L3] cut=` 是否明显 >0；768 边界是否不再闪（两层重叠消失）；L3 天际线是否整块缺口（四角保守不应有）。
## 1.5.30 — PLAN-AUDIT v2 批次 1（T1–T17，离线可证部分）

基线 `6961b41`（1.5.29，tag `audit-baseline-1.5.29`），提交 `92e55d8`。
- **T1 fail 不再死循环**：`shutdown` 不再清空 `lastLevel`；`fail()` 只关 enabled，新单例/换世界才恢复，日志只打一次。
- **T2 compact 回滚安全**：`GlRenderBackend.compact` 先由 `core/CompactPlan.plan` 算出全部新偏移，拷贝成功后才统一写回 `range[0]/range[2]`；失败删 newVbo、保留旧状态。
- **T3 部分填充不再钉死**：`LodTileFiller.fillTile(...,nowTick)` 只在 `columnsWithData==1024` 标 FILLED；部分填充（>0 但 <1024）设 `retryAt=now+200` 退避重试；`fillSome` 以 store 列数判定，部分填充计入 produced；调用点改 3 参。
- **T4 上传失败不无限重试**：`drainMeshResults` 先验 epoch、再验 version、失败记 `markFailed` 并只 log 一次，`building` 只在确认阶段移除。
- **T5 外层 worker 异常留痕**：`OuterLayer` worker `catch(Throwable)` 产出 `mesh=null`；`drainResults` 对空网格 `markFailed` + `building.remove`，失败日志只记一次（淘汰/reset 时清 `buildFailLogged`）。
- **T6 层结果带 epoch**：`MeshResult` 增 epoch；`hardReset`/`shutdown` 自增 epoch；过期结果丢弃且不动 building。
- **T7 缓存重置与 IO 策略**：`LodCacheStore.reset()` 自增 EPOCH 并清 REQUESTED/TRIED/IO_FAILS/LOADED；decoder 失败只清 REQUESTED、保留 TRIED；IOException 连续 2 次失败后才保留 TRIED（首败允许重试）；`shutdown` 调 `reset()`。
- **T8 reload 只在真变化时 forget/标邻居**：`reloadTile` 返回 changed，changed 才 `gate.forget + markNeighborTiles`；`refreshNearest` 删掉无条件 `markNeighborTiles`。
- **T9 统计与日志门控**：`demandStats` 仅 debugHud；`reconcileStats` 需 debugHud 或 `-Dlodview.reconcile=true`；`hudStats` 只在 debugHud/F3 开时跑；重复 `store.stats()` 去掉；遮挡表重建（绘制用）不受门控。
- **T10 边界环只采 132 边格**：`LodRuntime.borders` 与 `OuterLayer.borders` 由 1156 次 store.column 降为 132 次（内格默认 `BorderHeights.NONE`），`BorderCheck` 证明内圈 1024 格改动不影响网格字节。
- **T11 亮度不再写死**：`LodRuntime.lightBoost()` 统一取 `MeshOptions.DEFAULT.lightBoost`，`OuterLayer.options()` 使用它。
- **T12 缓存不被低优先级占位挡住**：`applyCacheLoads`/`OuterLayer.applyCache` 仅在现列优先级 ≥ GEN 时跳过；INTERP/GEN 占位可被缓存 GEN 覆盖。
- **T13 retryAt 孤儿记录纳入淘汰**：`RecordStore.orphanRetryKeys()` + `RebuildGate` 转发，L2/L3 淘汰并集都加它。
- **T14 跳过判断移出内循环**：`refill` 每 tick 算一次 `skipChunks()`，`refillBand` 从 `max(ring0, skip)` 起环。
- **T15 排序去三角与快照 yaw**：`sort` 一次快照 viewYaw 与玩家坐标、预计算权重数组；比较器不再调 sin/cos；权重相同保持原序。
- **T16 whenComplete 不跨线程排序**：回调只置 `sortNeeded`，服务器 tick 开头单线程 `sort(center)`。
- **T17 排序早退修复**：`PENDING.size()<2` 只跳过 PENDING，不再跳过 OUTER；重抽路径 `STEP.put(key, desired)` 而不是 remove。

门禁：`VertDump` 17346/`ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7`；`VertDumpL3` 17382/`adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0`；`build.ps1 -Check` ALL CHECKS PASS（包含新增 BorderCheck/CompactPlanCheck/RecordOrphanCheck，FillerCheck 196 项）。
部署：`travelling_without_moving-1.5.30-beta.jar` 145603 B，SHA256 `10026D692440B5DFD8DE77CFD274FA71950A0AE46345C05975D682BAC0D6008D`；回滚点 `baseline/travelling_without_moving-1.5.29-baseline.jar`（tag `audit-baseline-1.5.29`）。
待实机：任意场景下观察 `build=/up=` 不再异常飙升、L2/L3/L4 画面与 1.5.29 一致、长时间运行内存/arena 不涨、渲染/收材不卡顿；若出现边界/空洞异常，回滚 1.5.29。
## 1.5.31 — 收掉测试用按键与无效的亮度旋钮

- 删除 F6/F7/F12 三个自定义键位及 lang 键（key.twm.*、	wm.occ.*）：LodSystem 不再注册按键与 onClientTick 按键处理（LodSystem.java 只保留事件注册与 shader）。
- 删除天光补偿 lightBoost（MeshOptions 字段/DEFAULT_LIGHT_BOOST/ColumnPipeline boost 分支/LodRuntime.lightBoost()/OuterLayer.options() 传参/cycleLightBoost()）；原因：地表列 sky 本已为 15（RegionSampler 默认 0x0F、开阔地表 getBrightness(SKY)=15），F6 只在树荫下生效，夜里亮度由原版 lightmap 决定，抬 sky 几乎无观感变化。
- 遮挡剔除常开（删 occDraw/	oggleOcclusionDraw()/HUD occ=）；绘制期谓词仍走 OcclusionPlan.blockedRect。
- 调试信息唯一开关改为原版 F3 调试屏：LodRuntime.debugHud() 实时读 showDebugScreen()，HUD/洞取证/矩阵日志/reconcile/demandStats 都由 F3 驱动（demandStats 因此修掉 
eed=?：F3 打开时每 600 tick 统计一次）。
- 同步清理 MeshOptions javadoc、scratch VertDumpL3/GreedyCheck/TileCost 构造参数与注释（删 LightBoostCheck.java）。
- 门禁：VertDump 17346/ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7；VertDumpL3 17382/dac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0；uild.ps1 -Check ALL CHECKS PASS（22 项）。
- 部署：`travelling_without_moving-1.5.31-beta.jar` 143817 B，SHA256 `EE301FDE14455F4C16AA3C0363FC01A7A733C69CEE23B0800220D46E1418411B`；回滚点 1.5.30 jar。

## 1.5.32 — 批次 2 U1：淘汰枚举化与预算记账

- 新增 `core/EvictRing`（单环/环带逐格枚举）；`RecordStore.hasRecord`/`RebuildGate.hasRecord`。
- `LodRuntime` 淘汰改增量：首次/半径缩小/跳变 >8 tile 才全表并集扫描，其余只枚举新越界的环（`limit+1..limit+jump`），`evictPending` 复用 + 限流 256/tick（远→近），删除前复核 `TileEvictor.outside` 与 `hasTile`。删除旧 `evictTracked/evictOutside`。
- `OuterLayer` 淘汰改增量（新越界远环 + 新被覆盖内环 `skip-jump..skip-1`），256/tick、隔 tick；`drainDirty` 改为 `WorkBudget.takeFill(1)`；`buildFailLogged` 在淘汰/reset 时清理。
- 预算：tick 初始 fill 桶 +4（10/ tick），外层每层 `drainDirty` 1 + `fillSome` 2；`buildReserve=stack.size()` 给每外层留 1 个 build 名额（避免 L4 被 L3 饿死）。
- 新增 `scratch/EvictRingCheck`（环枚举、环带公式、L2/L3 增量淘汰与全量对拍 PASS）。
- 门禁：`VertDump` 17346/`ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7`；`VertDumpL3` 17382/`adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0`；`build.ps1 -Check` ALL CHECKS PASS（23 项）。
- 部署：`travelling_without_moving-1.5.32-beta.jar`（146672 B），回滚点 1.5.31。
## 1.5.33 — 批次 2 U2：取色缓存

- `BlockColor` 新增 `BASE_CACHE`（BlockState → 顶面贴图平均色 + tintIndex，位置无关）与 `REGION_CACHE`（region 最终色，含默认 tint）；`of()` 仍每次按位置取群系 tint 相乘；`region()` 命中缓存直接返回。
- 新增 `BlockColor.clearCaches()`（清 SPRITE_AVG/BASE_CACHE/REGION_CACHE）；`LodSystem` 注册 `RegisterClientReloadListenersEvent` 在资源重载时清理；`LodRuntime.onClientTick` 换世界时也清理。
- 门禁：VertDump 17346/`ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7`；VertDumpL3 17382/`adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0`；`build.ps1 -Check` ALL CHECKS PASS（23 项）。
- 部署：`travelling_without_moving-1.5.33-beta.jar`（147841 B），回滚点 1.5.32。
## 1.5.34 — 批次 2 U3：整块批量写列

- `MapLodStore.setTileColumns(tx,tz,heights,rgb,light,state)`：一次锁整块 tile、只写 `state!=NONE` 的列，每列仍走 apply 等级守卫与四元组变化判定，返回真实变化列数；全 NONE 不建 tile。
- `MapLodStore.columnsWithData` 不再克隆 `byState`（直接返回 `tile.valid`，O(1)）。
- `LodTileFiller.fillTile`：supplier 采样与 INTERP 补洞先在本地数组完成，末尾一次 `setTileColumns` 写回（去掉每列 `setColumn` 的加锁与 floorDiv/floorMod）。
- 新增 `scratch/StoreBulkCheck`：批量与逐列逐列对拍、等级守卫、NONE 跳过、version/columnsWithData 一致、全 NONE 不建 tile。
- 门禁：VertDump/VertDumpL3 哈希不变；`build.ps1 -Check` ALL CHECKS PASS（24 项）。
- 部署：`travelling_without_moving-1.5.34-beta.jar`（148106 B），回滚点 1.5.33。
## 1.5.35 — 批次 2 U4：贪心网格缓冲复用

- `ColumnPipeline` 新增 `ThreadLocal<GreedyScratch>`（alphas int[1024]、used boolean[1024]、rect int[4]），每线程复用，build 内不再分配三块数组与每矩形 int[4]；`greedyRect` 改为写入 out 数组；两遍扫描前 `Arrays.fill(used,false)`。
- 门禁：VertDump `17346/ec205625…`、VertDumpL3 `17382/adac36a6…` 不变；GreedyCheck PASS（flat 1024x、cell2 4096、terrain 1814→1109）；`build.ps1 -Check` ALL CHECKS PASS。
- 部署：`travelling_without_moving-1.5.35-beta.jar`，回滚点 1.5.34。
## 1.5.36 — 批次 2 U5：区域列按行批量取

- `ColumnSupplier` 新增默认 `columnRow(wx0,wz,step,count,out)`：一行 32 列复用同一批取列调用，结果必须与逐列一致；`LodTileFiller` 每行调用一次并复用 `rowViews[32]`。
- `RegionSampler.sampleRow`：同一行内按 chunk 缓存 `cols`，同区块多列只做一次 `chunk()` 查找；`McColumnSupplier.RawRowSource` 合并 live→region→gen 的位掩码（区域行只填 needMask 槽位）；`LodRuntime` 与 `of(mc)` 使用批量入口。
- 离线：`ColumnRowCheck` PASS（default row 与逐列一致、supplier live/region/gen 掩码合并、regionRow 只填 needed 槽位；该检查需要完整 MC classpath，不列入 build.ps1 -Check）；VertDump/VertDumpL3 不变；`build.ps1 -Check` ALL CHECKS PASS。
- 部署：`travelling_without_moving-1.5.36-beta.jar`，回滚点 1.5.35。
## 1.5.37 — 批次 2 U6：HUD 5 Hz 缓存与宽度单次测量

- `LodRuntime` 新增 `hudLines` 缓存：在 10 tick（0.5 s）统计刷新时一次性拼好面板行，`onRenderGui` 每帧只调用 `HudPanel.draw`；缓存为空时才兜底重建。`directMb()` 随之从每帧一次降到 2 Hz 一次。
- `HudPanel.fit` 增加 `widthOut` 输出，`draw` 复用该宽度，去掉原来 `fit` 之后又调 `font.width` 的重复测量。
- VertDump/VertDumpL3 逐位不变；`build.ps1 -Check` ALL CHECKS PASS。
- 部署：`travelling_without_moving-1.5.37-beta.jar`，回滚点 1.5.36。
## 1.5.38 — 批次 2 U7：构建与落盘共用快照、缓存编码移出客户端线程

- `LodRuntime.MeshResult` 携带构建时的 `TileSnapshot`；上传成功后直接编码该快照写盘，去掉原来再向 store 索取一次 `snapshot()` 的 8KB 深拷贝（降低主线程分配，且磁盘内容与本次网格版本一致）。
- `LodCacheStore.submitSave` 把 `LodCache.encode` 挪进 IO 线程；提交时记录 world 与 epoch，换世界后迟到的写盘任务直接丢弃。
- VertDump/VertDumpL3 不变；`build.ps1 -Check` ALL CHECKS PASS。
- 部署：`travelling_without_moving-1.5.38-beta.jar`，回滚点 1.5.37。
## 1.5.39 — 批次 2 U8：GEN 队列代次与线程模型

- `LodGenQueue` 新增 `EPOCH`：换世界/维度 `reset()` 递增代次、清空 INFLIGHT 与 READY（READY 里未消费的条目按来源层补摘票）。
- `READY` 改为 `Ready(ChunkPos, ServerLevel, epoch)`：完成回调携带请求时的 level 与代次；`drainReady` 用来源层摘票，旧代次只摘票不抽数、不改 SEEN/计数。
- future 回调按代次守卫：旧代次不递减 INFLIGHT、不计 failed/done/loadsSinceSort，不再污染新世界。
- VertDump/VertDumpL3 不变；`build.ps1 -Check` ALL CHECKS PASS。
- 部署：`travelling_without_moving-1.5.39-beta.jar`，回滚点 1.5.38。
## 1.5.40 — 批次 2 U9：遮挡表最小重建间隔、数组复用与脏 bbox
- 遮挡表重建统一最小间隔 `OCC_MIN_REBUILD_TICKS=10`：高速移动（moved>16）不再每 tick 全量重采 41×41=1681 列；仍保留 60 tick 周期与脏事件触发。
- `OcclusionPlan` 新增复用输出数组的 `sectorTans(..., float[] out)` 重载（原分配版委托）；`LodRuntime` 复用 `occHeights`（int[1681]）与 `occTans`（float[64]），表重建不再每次分配两数组。
- 脏 bbox：`markOccDirty` 合并区块/方块事件的坐标范围，仅重采 bbox 覆盖的网格单元（±1 格裕量）；表只覆盖玩家周围 ±80 格，范围外事件直接忽略（NeighborNotify 等高频事件被节流）；`hardReset` 清空表与脏态。
- 离线：`OcclusionCheck` 21 项 PASS（新增复用重载与分配版逐位一致）；`build.ps1 -Check` ALL CHECKS PASS（24 项）；VertDump 17346/ec205625…、VertDumpL3 17382/adac36a6… 不变。
- 部署：`travelling_without_moving-1.5.40-beta.jar` 153669 B，SHA256 `D750294E3824AD52FDB57E31ADDA4DEBF5CF6DC6114BD8E54509CD356636DEE7`。

## 1.5.41-beta — L2 脏回调/缓存回灌范围过滤（修 tiles 无限增长）

- 现象（1.5.40 实测截图）：rd=32 时 L2 	iles=12969（理论上限 (2·(23+2)+1)^2=2601），draw=619/950、arena 仅 172MB；日志 	iles 静止时也从 533 涨到 13404。
- 根因：LodGenQueue.extract（GEN 到 64–72 区块）、RegionSampler 读盘监听（L3/L4 到 2048 格）、ChunkEvent.Load/Unload 都会调 LodRuntime.chunkLoaded，旧实现无条件把区块所在 L2 tile 入脏队列；drainDirtyTiles 无范围过滤，把 GEN/REGION 数据写进 L2 store 的远处 tile。1.5.40 U1 把全表淘汰改成"移动穿越边界环"，抓不到事后在半径外写入的 tile ⇒ store 只增。
- 修复：
  - core/TilePolicy.l2DirtyRelevant(tx,tz,ctx,ctz,radius,inner,tb,px,pz)：半径 +2 外或原版完全覆盖的 tile 一律不处理；
  - LodRuntime.chunkLoaded 只在 L2 范围内入队（lastCtx/lastCtz/radiusTiles 改 volatile）；
  - drainDirtyTiles 与 pplyCacheLoads 按同一判据过滤（越界/内圈缓存调用 LodCacheStore.release 释放 TRIED）；
  - preheatCache 跳过原版完全覆盖的内圈；
  - 内圈 carve 时数据-only（store.version>=0）也走 TileEvictor.evict，移除对 covered 内圈 tile 的 LodCacheStore.requestLoad。
- 验证：新增 scratch/DirtyRangeCheck（边界/内圈/方形角/远处/上限/映射/移动中心）PASS（rel=1852 ≤ 2601）；uild.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625…、VertDumpL3 17382/adac36a6… 不变。
- 部署：	ravelling_without_moving-1.5.41-beta.jar（153996 B，SHA256 F673BDA36904D9711E2F81F47A15A060272CAC3FCC4FA6693B9E79FAEE3C1E21），提交 16b66a7。
- 待实机：站定 1–2 分钟 	iles 应稳定在 ≤ 约 1700–2600 且不单调涨；dirty 应回落到接近 0；之后按 docs/DESIGN-BATCH3.md 推进 V4→V2→V1→V3。

## 1.5.42-beta — V4 层配置三合一（行为不变）

- 层表唯一真值 LayerLayout.DECLARED；删除 LayerLayout.ACTIVE/active()（原来只含 L2 的第二套“启用层”口径），运行时 L2 改取 LayerLayout.byCell(1)。
- LayerPlan.active(l3,l4) 改为按声明表顺序与 cell 属性挑层，不再在 LayerPlan 里重复区间/模块；adiusTiles 委托 Layer.tilesPerSide() 去重公式。
- LayerSpec 删除 of(id,cell,start,end,share) 第二构造入口，改为 LayerSpec.from(LayerLayout.Layer, sharePercent)，运行时 spec 从层表派生。
- OuterLayer 只算一次 LayerPlan.radiusTiles(layout)；LayerGapCheck/LayerLayoutCheck/LayerSpecCheck 同步更新（LayerSpecCheck 增 from-layer-table 用例）。
- 验证：uild.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625…、VertDumpL3 17382/dac36a6… 不变。
- 部署：	ravelling_without_moving-1.5.42-beta.jar（154076 B，SHA256 FD2977180F36AA4180848D364545AA5E9D425D8C76FF521296B5C30C1D142492），提交  d3a349。

## 1.5.43-beta — V2 径向剔除用垂直包围 + 遮挡判定预计算/去 atan2

- 径向剔除不再写死探针高度 TILE_PROBE_Y=80：GlRenderBackend 记录每个已上传 tile 的 {minY, maxY}（取 floor/ceil 保守），绘制改用 RadialCull.cullsBox——球心在 tile 中心+垂直中点、半径含水平外接半宽与垂直半高；整个球都在视锥外才剔。高空/深地 tile 不再被 80 探针误剔。
- 遮挡每帧缓存：LodRuntime.render() 每帧只取一次 player x/z/eyeY 与 occTans 引用到 occFrame* 字段，逐 tile occHidden 不再调 Minecraft.getInstance()；occDark 帧内生效。
- OcclusionPlan.sectorOf 去掉逐角 tan2：象限 + 预计算 	an(k·π/32) 边界比较（轴对齐/45°显式分支）；OcclusionCheck 用 16 万整数网格 + 20 万随机方向对拍旧 atan2 实现全一致。
- 检查器：OcclusionCheck 新增等价的快速扇区对拍；CullingCheck 新增 sectionBox（高 tile 保留/背后剔除/近处保留）。
- 验证：uild.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625…、VertDumpL3 17382/dac36a6… 不变。
- 部署：	ravelling_without_moving-1.5.43-beta.jar（155045 B，SHA256 7A7348C0A94EB2B2DE4440CAEF1B132780BC1E1FA699352851C6AE3684AF8DC2）；提交 ee252bd。

## 1.5.44-beta — V1 multiDraw 合批（每层一次 glMultiDrawArrays）

- 审计结论：GL14.glMultiDrawArrays 是 GL 1.4 核心函数（lwjgl-opengl-3.3.3 核实；GL30 无此函数；GL43 的 glMultiDrawArraysIndirect 需 GL 4.3、macOS 4.1 不可用，不采用）；first/count 单位是顶点；int[] 重载以数组长度作 drawcount，不能用扩容后的复用数组，改直接 IntBuffer + limit(batch)。
- 实现：core/MultiDrawPlan（字节偏移→顶点下标的多算与容量策略）；GlRenderBackend.draw 在现有剔除/遮挡循环中收集通过的 first/count 到每 backend 复用的直接 IntBuffer，循环结束 position(0).limit(batch) 调 GL14.glMultiDrawArrays，调用后恢复 limit，drawnTiles += batch，空批次不调用；加 GL.getCapabilities().glMultiDrawArrays != 0L 与 MULTI_DRAW（-Dlodview.nomultidraw=true 回退逐 tile），失败时置 MULTI_DRAW=false 记录后上抛，不在同帧重画。剔除谓词、统计（draw/skip/cut）、层序与 GL 状态全部不变。
- 离线：新增 scratch/MultiDrawCheck（first 映射/对齐异常、容量增长、IntBuffer limit 裁剪、一一对应、空集合、越界）；build.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7、VertDumpL3 17382/adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0 不变。
- 部署：travelling_without_moving-1.5.44-beta.jar（156672 B，SHA256 79ABD701AF50FBFDA4B922FFB52E2C68969A373B3359A4B960CAA81B35B833D3），提交 d37cd87。
- 待实机：与 1.5.43 同机位对比无缺块/闪/黑、F3 draw=/tiles 计数不变、FPS 观察；Iris/多驱动风险；异常回滚 1.5.43-beta 或用 -Dlodview.nomultidraw=true 只关合批对照。
## 1.5.45-beta — V3a 合成 scissor（只合成 LOD 实际覆盖的屏幕矩形）

- 审计：`RenderSystem.enableScissor(int,int,int,int)` 为左下角像素坐标；必须保存/恢复原有 scissor 状态（`GL11.glIsEnabled(GL_SCISSOR_TEST)` + `GL_SCISSOR_BOX`）；`copyDepthFrom` 无区域参数且 blit 不受 scissor 影响 ⇒ 深度拷贝按区域留后续自调 `glBlitFramebuffer`；`fullscreen`/uniform 缓存已有。顺带修 `LodRuntime` 只按 L2 `drawnTiles>0` 调 `markDrew` 的缺陷（L2 为 0 而 L3/L4 有绘制会整帧跳过合成）。
- 实现：新增 `render/LodScreenBounds`（纯 JOML：`reset/any/full/includeBox`，近平面边裁剪，NaN/退化回退全屏，`pixelRect(fbW,fbH,pad)` 换算并 clamp）；`LodRuntime.render()` 每帧 reset；`GlRenderBackend.draw` 每层一次 `vp=proj×view`，通过径向剔除与遮挡的 tile 在提交绘制前 `includeBox`；`LodRuntime.onRenderLevelStage` 用 `LodScreenBounds.any()` 调 `markDrew`；`LodCompositor` 用 `pixelRect(main.width,main.height,2)` 为空则跳过合成，全屏 pass 外套 scissor 并在 finally 恢复原状态，`-Dlodview.noscissor=true` 可关（等价 1.5.44）。
- 离线：新增 `scratch/ScreenRectCheck`（37 项：正交/透视映射、跨近平面、背后相机、NaN/null 回退全屏、并集、离屏 null、pad/clamp、`proj×view` 顺序、reset）；`build.ps1 -Check` ALL CHECKS PASS；`VertDump` 17346/`ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7`、`VertDumpL3` 17382/`adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0` 不变。
- 部署：`travelling_without_moving-1.5.45-beta.jar`（160596 B，SHA256 `E04173C64BE91BD8213242A4A3121452ACB11AE79CE0DF293C7ECD33A15AF8FC`）。
- 待实机：地平线/屏边/高 FOV/近平面/窗口缩放/GUI scissor/Iris 下合成与 1.5.44 一致、无缺块闪黑、FPS 不降；异常回滚 1.5.44-beta 或 `-Dlodview.noscissor=true` 对照。
## 1.5.46-beta — 批次4 Step 1（A1 缓存状态机 / A2 外层域与淘汰 / A3 方形域统一）

- A1：新增 `core/CacheRequestTable`（在途去重：begin/isCurrent/finish/fail/release/clear，`release` 同时清 TRIED/REQUESTED 并作废在途 gen）；`LodCacheStore` 改为由该表管理请求状态（缺文件/坏文件/IO 失败/epoch 过期所有出口一致清理），`Entry` 增加 epoch，`applyCacheLoads` 应用前二次校验 `entry.epoch()==epoch`；`resetRequests()` 清 REQUESTED/TRIED/IO_FAILS/LOADED/REQUEST_GEN，`LodRuntime.hardReset/shutdown` 调用；越界/无对应层的缓存条目 release。
- A2：`OuterLayer.onChunkLoaded/onBlockChanged/drainDirty/applyCache/build 扫描` 全部改用 `TilePolicy.outerWriteDomain`（skip≤cheb≤radiusTiles）；`drainDirty` 先取 key 再计预算，非域内条目丢弃并 release 缓存请求；`repairDirty` 清零前置、扫描内用强制入队路径（`enqueueDirtyForced`）保证修复落队；`evictBeyond` 改用 `outerEvictDomain`，并增加每 300 tick 或 store tile 数超过 `(2*(radius+2)+1)^2` 时的全表兜底清理（仍限流 256/tick、跨 tick 续扫）；`OuterLayer.radiusTiles` 改 volatile；新增 `MapLodStore.tileCount()`。
- A3：`TilePolicy` 新增 `outerWriteDomain/outerEvictDomain`；`LodTileFiller.fillSome` 增 `squareSkip` 重载（外层传入 true，L2 保持圆形）；`Reconciler.scanBookSquare` 供外层方形对账；`OuterLayer` 构建循环改用写域谓词；`L2` 几何语义不变。
- 离线：新增 `scratch/CacheStateCheck`（24 项）与 `scratch/TileDomainCheck`（写域/淘汰域边界、方形对账 560 项、圆/方差异）；`FillerCheck` 196、`ReconcilerCheck` 57、`LayerStackCheck` 37、`PolicyCheck` 5157224 全过；`build.ps1 -Check` ALL CHECKS PASS；`VertDump` 17346/`ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7`、`VertDumpL3` 17382/`adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0` 不变。
- 部署：`travelling_without_moving-1.5.46-beta.jar`（162750 B，SHA256 `CA3DBC771EEEB03E94FEE54667982110B941546D7C6E2CFBDEBEC4222F28F7C8`）。
- 待实机：L2 tiles 不再膨胀（回到约 2600 内）、L3/L4 角落不再抖振、边界环不丢、缓存命中/首屏与 1.5.45 一致；异常回滚 1.5.45-beta。
## 1.5.47-beta — 批次4 Step 2（A4 失败路径：multiDraw 局部降级 / 渲染异常不连锁 / 外层上传预算）

- multiDraw 失败（`GlRenderBackend.draw`）不再向上抛：置 `MULTI_DRAW=false`，用本帧已收集的 `first/count` 逐 tile `glDrawArrays` 重画（`drawnTiles` 只计一次），只记一次 ERROR；二次异常也吞掉。
- `LodRuntime.onRenderLevelStage` 的 catch 不再调 `fail()/shutdown()`：只置 `renderDisabled=true`（仅停渲染提交，数据/同步/调度继续），记一次日志；`hardReset`/换世界恢复。`fail()` 留给 tick/数据初始化等致命路径。
- `OuterLayer.drainResults(WorkBudget)`：外层上传也从共享 `WorkBudget.takeUpload` 取配额（队首允许超发一次，不足则留到下一 tick）；上传失败用独立 `uploadFailLogged` 每 tile 记一次 ERROR，并 `gate.markFailed`。
- 离线：`build.ps1 -Check` ALL CHECKS PASS；`VertDump`/`VertDumpL3` 不变。
- 部署：`travelling_without_moving-1.5.47-beta.jar`（163289 B，SHA256 `F33FE0DA4E203D57045B8962CC8062A81FEFFDCC96E2982FC40B549A47896B45`）。
- 待实机：multiDraw 异常时画面不消失/不连锁停模组；外层大面积重建时帧时间平稳；回滚 1.5.46-beta。

## 1.5.48-beta — 批次4 Step 3（B 预算/调度小项 + D HUD/日志/死代码）

- B1：新增 `core/TickQuota`（L2 fill 4 / drain 3 / refresh 1，外层 fill 2 + drain 1；`fillTotal(outerCount)`）。L2 `fillSome` 改固定取 4；`refreshNearest` 由每 5 tick 复检 4 个 tile 改为每 10 tick 复检 1 个「无版本或缺列」tile 且走 `budget.takeFill(1)`；`drainDirtyTiles` 改为先域过滤（`TilePolicy.l2DirtyRelevant`）再计费，队列为空/域外不耗预算。
- B2：`RegionSampler` 新增 `READ_FAILED`（key→重试时间 ns，退避 2 秒），`readChunkData` 的 IO/解码异常抛私有 `ReadFailure`，不再与「文件不存在」共用 `MISSING`；`reset()` 清 `READ_FAILED`。`LodGenQueue.refill` 内带上限 `min(OUTER_BAND_BONUS_FROM-1, RADIUS_CHUNKS)`，RADIUS=24 时不再白生成 24..47 环。`TileEvictor` 删除零调用 `mesh()/fill()`。`LodCacheStore.ensureWorld` 换世界清零 `REQUESTS/HITS/MISSES/SAVES`，删除零调用 `pendingLoads()`。`OuterLayer` 删除零调用 `usedMb()`，`filled()` 改用 `MapLodStore.tilesWithData()`。`LayerStack` 删除零调用 `layers()`，外层 HUD `rec=` 改 `recStat=`。
- D：新增 `core/HudWindow`（`SAMPLE_TICKS=10`、`perSecond`/`kbPerSecond`）与 `core/SwitchTable`（真实属性表：`lodview.l3off/l4off/nomultidraw/noscissor/reconcile`）；`LodRuntime.logSwitches()` 改为遍历该表；HUD 速率按 10 tick 窗口换算，关闭再打开时重置基线（`hudWasOpen`），不再显示放大倍数；`demandStats` 增加 `innerTiles` 参数并跳过内圈，`need` 初值 0 不再显示 `?`；`hardReset` 清零 demand/rec/occ/hud 窗口统计；`LIVE_DBG/DIFF_DBG` 加 `debugHud()` 门控。
- 离线：新增 `scratch/HudWindowCheck`（19 项 PASS）、`scratch/SwitchCheck`（8 项 PASS）、更新 `BudgetPolicyCheck`；`build.ps1 -Check` ALL CHECKS PASS；`VertDump` 17346/`ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7`、`VertDumpL3` 17382/`adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0` 不变。
- 部署：`travelling_without_moving-1.5.48-beta.jar`（165977 B，SHA256 `119391396E701328079F19CC1F6D81BE896F03A5E7A850478E2DC81B8A76BE6F`）。
- 待实机：`build/s`、`prune`、`need/rec/drop/fill` 与 1.5.45/1.5.47 对比不恶化；F3 读数与窗口一致；回滚 1.5.47-beta。

## 1.5.49-beta — 批次4 Step 4（C1 遮挡跨扇区保守 + C2 相机统一/线程安全）

- C1：core/OcclusionPlan.blockedRect 重写——取矩形水平覆盖的全部扇区（跨 0° 环绕、边界各多扩一个扇区）的最小地平线 tan；任一扇区 -inf 则不剔；顶面最大仰角 tan 取四角与最近点的最大值（覆盖 topY≥eyeY 在最近点、topY<eyeY 在最远角）；相机在矩形内或张角 ≥135° 不剔；仍保留 minDist 保护。scratch/OcclusionCheck 增 10 组用例（中间扇区山谷不剔、全扇区高剔、跨 0° 环绕、-inf、远处无关扇区、俯视最远角、仰视最近点）。
- C2：LodRuntime 新增 camX/camY/camZ/camValid（每帧 ender() 从 event camera 位置更新）；occlusionStats 与重建触发按上一帧相机位置（未取得回退玩家）；markOccDirty 改按相机位置过滤并用 occDirtyLock 保护脏 bbox 更新，occlusionStats 原子快照并清空；hardReset 清 camValid。
- 离线：uild.ps1 -Check ALL CHECKS PASS；VertDump 17346/`ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7`、VertDumpL3 17382/`adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0` 不变。
- 部署：`travelling_without_moving-1.5.49-beta.jar`（167023 B，SHA256 `034A1E19838A245978D5B5E44708A9A810FF75ED6143E9B65D880E1AA04D3B8E`）。
- 待实机：第三人称/山脊/高差下地平线剔除不误剔（少剔可接受）；切换视角/相机偏移时遮挡一致；回滚 1.5.48-beta。
## 1.5.50-beta — 阶段B 墨水式加载（InkPolicy，-Dlodview.inkoff 可回退）
- core/InkPolicy：L2 需求半径 SettleCurve(12..23)、外层需求 far 768..2048、L3/L4 cap、GEN 半径 = 需求外沿+4 区块（8..72）；锚点（4 tile / 单tick>32 跳变）重置驻留 dwell/热场并 resetInk。
- OuterLayer：ink cap 只作用于需求（fill/build/dirty/coverage）；淘汰/缓存/对账/绘制仍用硬半径；GEN prune 下限 52 区块。LayerStack setInk/resetInk/hasLayer/layerFull，LodRuntime 锚点/热场/HUD [ink]。
- 门禁：VertDump 17346/ec205625…、VertDumpL3 17382/adac36a6…、build.ps1 -Check ALL CHECKS PASS（新 InkCheck 41 项）。
- 提交 940140e；未单独部署（并入 1.5.51 候选）。

## 1.5.51-beta — 阶段C 大气消光/边缘雾 + 阶段D L5–L7 开关/动态 near-far/圆裁剪/region 护栏
- C：core/FogCurve（T=exp(-(d/5120)^1.25)，边缘雾 far 最后 12% smoothstep）；lod_terrain shader 新增 TmxFogColor/TmxFogH/TmxFogFar，fog 色取 RenderSystem.getShaderFogColor()；far=当前最外层数据边界，-Dlodview.fogoff 可关；FogCurveCheck 17 项。
- D：ViewRange（near 8、far max(12000, activeFar+512)），LodRuntime/Compositor 同步 near/far 并按同一组数线性化深度；L5/L6/L7 默认关，-Dlodview.l5/l6/l7=true 开启（region-only）；最外层圆裁剪（内层保持方形防缺角）；RegionSampler MISSING 改 60s 逐块 TTL、PENDING 上限 4096、READ_FAILED 过期清理；ViewRangeCheck 13 项。
- 门禁：build.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625…、VertDumpL3 17382/adac36a6… 不变。
- 提交 940140e（B）、13c3e6d（C+D）；jar traveling_without_moving-1.5.51-beta.jar（173629 B，SHA256 12053328A954E4F2553B4BF6DBDF6D8E91D4A144AD3C6F5C41111556D8917D13），已部署 mods。
- 待实机：建筑/地形远处雾色与天空衔接、边缘雾是否藏住 2048 边界；近处 LOD 无被裁剪；墨水式 L2/L3/L4 按驻留逐环增长；回退 baseline-1.5.49（tag baseline-1.5.49 / baseline jar）或 -Dlodview.fogoff / -Dlodview.inkoff。
## 1.5.52-beta — L5 默认开启（cell8 2048–4096，region-only）
- LayerPlan.l5Enabled 改为默认开（-Dlodview.l5off=true 关）；SwitchTable 改 L5_OFF；ViewRangeCheck 默认层数改为 4（L2/L3/L4/L5）。
- OuterLayer：L5+ region-only 远层在墨水式模式下不做 95% 覆盖率闸门，直接按本层满半径 16 起步（否则未探索区覆盖率低会永远卡在起步环）；L5 仍只读 region，不抬 GEN 半径。
- 门禁：build.ps1 -Check ALL CHECKS PASS（SwitchCheck 9、ViewRangeCheck 13），VertDump 17346/ec205625…、VertDumpL3 17382/adac36a6… 不变；jar 173660 B SHA256 9A635D573582977480163CD23FA569479E248757DFB75CBAE5CAFC3F396BA040，已部署 mods（删 1.5.51）。
- 回退：-Dlodview.l5off=true 或换回 baseline-1.5.49 jar。待实机：2048–4096 段是否出现、远景是否更接近天空、内存/读盘是否可接受；L6/L7 仍默认关（-Dlodview.l6=true/-Dlodview.l7=true）。
## 1.5.55-beta — 墨水曲线放宽 + 加载提速 + 外层远层 region-only/独立门控
- SettleCurve：REFERENCE_SECONDS 30、SLOPE 0.75（L2 12→23 约 72s；768→2048 约 4 分钟），保留墨水驻留锚点与热场语义；InkCheck/GrowthCheck 期望同步。
- TickQuota 提速：L2_FILL=8、L2_DRAIN=4、L2_REFRESH=1、OUTER_FILL=4、OUTER_DRAIN=2；fillSome 改内圈→外圈固定环序（环内轮转）；OuterLayer drainDirty/fillSome 用配额；LodRuntime 缓存 drain 8/tick、preheat 24/tick 且背压阈值 512、applyCacheLoads 按 ink 需求半径批量 setTileColumns，save 8/tick。
- 正确性：McColumnSupplier 新增 allowGen（of(mc,false) 供 cell>=4 外层，L4+ 真正 region-only 不再回退 GEN）；OuterLayer.isFull 区分 ink 模式；L5+ 由 l4Full 门控（同一次 setInk 传入）；未启用 L4 时 L5 不亮。
- 门禁：build.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625…、VertDumpL3 17382/adac36a6… 不变。
- jar：travelling_without_moving-1.5.55-beta.jar（174427 B，SHA256 DFB6F80103096F4548B0CB83A14DC80B4F9BF61B0E9FF46F3F771279D7AFFD8D），已部署 mods（删 1.5.54）。待实机：墨水驻留仍生效、加载/补块更快、L5 仅 L4 解锁后出现、外远层不再走 GEN。
## 1.5.58-beta — GEN 预生成按实际活跃半径收敛（从 1.5.55 分支出 release/1.5.58，不碰光影代码）
- 根因：1.5.55 的 InkPolicy.genChunks 用 L3 cap（1 分钟就到 16）+4 区块余量，rd32 下启动即生成 32..72 区块（约 1.7 万块），而 L3 实际半径要 95% 覆盖率+600 tick 才从 12 涨到 16；L4+ region-only 不消费 GEN。用户 1.5.56 后日志（含未开光影时）显示 gen 持续 done 11214+ / outer 2000–3500、mspt 8–24，卡顿与这批预生成时间重合。
- InkPolicy.genChunks(l2DemandTiles, l3ActiveTiles)：去掉 GEN_ADVANCE_CHUNKS；GEN 半径 = max((L2 需求+1)*2, (L3 实际活跃半径+1)*4)，clamp 8..72（冷启动 26、L2 满 48、L3 12→52、L3 16→68）。
- OuterLayer.genDemandTiles()：ink 下 return demandRadius()>=skipTiles ? demandRadius() : 0（实际 tile 半径，不是 cap）；LayerStack.layerGenDemandTiles(index)；LodRuntime 构造器 genChunks(base,0)，tick 里 stack.setInk 之后取 L3 实际需求半径计算 genChunks 并仅在变化时 setGenRadius；InkCheck 期望同步（gen-cold 26、gen-l2full 48、gen-l3-12 52、gen-l3-16 68、gen-min 8、gen-clamp 72）。
- LodGenQueue 出队过滤：弹出 pos 后若 cheb > RADIUS_CHUNKS 或 cheb < skipChunks()，丢弃并 SEEN/STEP remove，每 tick 最多丢 64 条，避免半径收缩/视距变大后旧队列继续白生成或占 SEEN。
- 门禁：build.ps1 -Check ALL CHECKS PASS（INK CHECK 42 项 PASS）；VertDump 17346/ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7、VertDumpL3 17382/adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0 不变。
- jar：travelling_without_moving-1.5.58-beta.jar（174642 B，SHA256 13F0CC3DB4868901E5AB10ACD53DBC365F4CA787C478F7C636ABFE8320AE9218），已部署 mods（删 1.5.57）。
- 待实机（不开光影）：首次进入时 gen queue 的 GENERATING 目标/outer/pending 是否按 L3 实际半径逐级增长而不是一上来 72；站定加载是否更快；mspt/帧率是否明显改善。回退：baseline-1.5.49 或 1.5.55 jar。
## 1.5.59-beta — 批2：GEN 阀门/排空限时/还票 + 事件半径过滤
- LodGenQueue：mspt 阀门（MSPT_PAUSE=40）前仍排空 READY；drainReady(level, maxReady) 每 tick ≤1.5ms（DRAIN_BUDGET_NS=1_500_000，慢时只 4 个）；onServerTick 在暂停前也执行 sort/prune/refill；getChunkFuture 抛异常时归还 UNKNOWN 票；日志用 holders= 表示 ServerChunkCache.getLoadedChunksCount()（ChunkHolder 数，非区块内存，旧 loaded= 曾误报泄漏）；SEEN 用 ConcurrentHashMap.newKeySet()。
- LodSystem：BlockEvent.Break/EntityPlace/NeighborNotify 只在 ClientLevel 时转发（专用服务端不再无谓派发）。
- 门禁：build.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625…、VertDumpL3 17382/adac36a6… 不变。jar 174884 B SHA256 635FB7777FE0BF1A23B6B5C91D145390C04CA3448F94FCB1F5E9D3E4331C58F8，提交 10cd523，已部署。

## 1.5.60-beta — 批2：RegionSampler region 预检/负缓存 + palette 一次解析
- RegionSampler：新增 REGION_PRESENT/REGION_MISSING 两级缓存；readChunk 先按 region 文件存在性/负缓存（60s TTL）早退；IO 异常抛 ReadFailure 而非吞成 MISSING；readChunkData 用 SectionView 一次解析 section palette，readSections/stateAt 取代不断重复 blockAt；anyLamp=false 时跳过 7 格铺光循环。
- 门禁：ALL CHECKS PASS；VertDump/VertDumpL3 不变。jar 176619 B SHA256 5CB9BC24F8302A721110EAB8B39D559668B24C7D6918C7C9361555BF4AF2247F，提交 38deb9f，已部署。

## 1.5.61-beta — 专用服务端跳过 LOD 生成
- LodGenQueue.onServerTick 开头：!ENABLED || server.isDedicatedServer() || server.getPlayerList().getPlayers().isEmpty() 直接返回；单人（集成服）与客户端逻辑不变。
- 门禁：ALL CHECKS PASS；VertDump/VertDumpL3 不变。jar 176633 B SHA256 F3DF0DDF62F78BC64188E577F66AD5569F0DF4A76A980F2263FDF1652442AFAA，提交 b5da377，已部署。

## 1.5.62-beta — 批2：LodCompositor 去全尺寸深度副本 + 逐层/总 arena 记账
- LodCompositor：depthScratch(TextureTarget) 改为 depth-only FBO（depthFbo+depthTex，TextureUtil.generateTextureId/generateTextureId 与 GL_DEPTH_COMPONENT/GL_FLOAT，与主 target 深度格式一致，CHECK_FRAMEBUFFER_COMPLETE）；原 copyDepthFrom 全屏 blit 改为 copyDepthScissored，只在 LodScreenBounds 区域 glBlitFramebuffer(GL_DEPTH_BUFFER_BIT)，并保存/恢复 scissor 状态；保存/恢复 active texture 与绑定纹理，避免状态污染。
- OuterLayer/LayerStack：新增 arenaUsedBytes/arenaLiveBytes/arenaCapacityBytes 访问器与求和；OuterLayer HUD 每层行尾加 arena=used/live/capMB；LodRuntime [sys] 行加总 arena=used/capMB，10s mem 日志加 arenaAll=used/capMB。
- 门禁：build.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7、VertDumpL3 17382/adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0 不变。
- jar：travelling_without_moving-1.5.62-beta.jar（178312 B，SHA256 BBDDE783A37458E66F9AEBDE69C21D2F3F1C8FE78EDCEEBB8300EDB2504D60B6），已部署 mods（删 1.5.61）。待实机：无光影下画面/帧数正常，HUD arena 读数与 [sys] 总 arena 正常，切分辨率/窗口缩放不崩（depth FBO 重建）。回退 1.5.58-beta（无光影稳定候选）。
## 1.5.63-beta — 批2：无 LOD tile 时跳过整帧合成 pass + 合成器热路径去分配
- LodRuntime.onRenderLevelStage：若 L2 backend 无已上传 tile 且外层 stack 任一层也无 tile（LayerStack.hasTiles() 新方法），直接返回，不再执行 LodCompositor.beginIfNeeded（省掉每帧全屏 LOD FBO 的 color+depth clear）、深度拷贝与合成 pass。
- LodCompositor：合成用的 identity 矩阵改为静态常量 IDENTITY；scissor 保存数组改为静态复用（SCISSOR_BOX / DEPTH_SCISSOR_BOX），去掉每帧 new Matrix4f 与 new int[4]。
- 门禁：build.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7、VertDumpL3 17382/adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0 不变。
- jar：travelling_without_moving-1.5.63-beta.jar（178465 B，SHA256 892D894E1CD83280EE3BDAF7B473EB22D3A750C495C56E3472087312356844BE），已部署 mods（删 1.5.62）。
## 1.5.64-beta — 批2：RegionSampler region 文件句柄 LRU 缓存
- RegionSampler 新增 REGION_HANDLES（LinkedHashMap accessOrder，最多 8 个）与 RAF_LOCK；readChunk 不再每个区块 new RandomAccessFile/close，同一 region 内连续读数复用句柄；读失败或长度/压缩非法时 dropRegionHandleLocked 关闭并移除，reset()/换世界 init() 调 closeRegionHandles() 全部关闭。所有读写都在 RAF_LOCK 内，reset 与 IO 线程互斥。
- 目的：L4/L5 大 tile 一次要读 16–256 个区块，单 IO 线程逐区块 open/close 的 syscall 开销大；句柄缓存后加载/补块更快。
- 门禁：build.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625608243804b8ae604223769abd12d924fc927f1bb56015898bad93eb7、VertDumpL3 17382/adac36a61f75d1b9ab5e2d7390c75ab4b9ef9dab2928aeafd0c7dd555dda71d0 不变。
- jar：travelling_without_moving-1.5.64-beta.jar（179265 B，SHA256 2CCBF4F7F17CA9CCF84993052585D3BD4D646B4FAF5EE1828F35C1C273085B5B），已部署 mods（删 1.5.63）。

## 1.5.65-beta（2026-12-20）
- RegionSampler：新增 region 头占用位图缓存（每 region 一次读 4KB 头，1024 位，LRU 最多 64 个，TTL 2s / 文件长度变化即重读）。缺失区块不再每个都 seek+读 4 字节头；region 存在但大量未生成区块的探索边缘读盘成本显著下降。
- 缓存随 reset/init 换世界清空；读写异常时丢弃对应 region 缓冲与句柄。
- build.ps1 -Check 全过；VertDump/VertDumpL3 门禁未变；jar len=180553 sha256=A2B4EEF25EC1EFF5FBA4C6E6D2145DD8970B728A43B929848803B7B0B464BCE3。

## 1.5.66-beta（2026-12-20）
- 配置收口：所有隐藏开关的系统属性读取集中到 core/SwitchTable（新增 typed 访问器 l3Enabled/l4Enabled/l5Enabled/l6Enabled/l7Enabled/multiDraw/scissor/reconcileAct/ink/fog 与 isOn）；LayerPlan、FogCurve、InkPolicy、LodCompositor、GlRenderBackend、LodRuntime 改为调用 SwitchTable，行为不变。
- SwitchCheck 更新为校验开关表声明全部 key 且相关类不再直接 Boolean.getBoolean（checks=9→30）。
- build.ps1 -Check 全过；VertDump/VertDumpL3 门禁未变；jar len=180578 sha256=323A4D45F15A65C8E702638DE632B698577F0FC3FFDB39646F6B5D0C634D6148。

## 1.5.67-beta（2026-12-20）
- 缓存回灌批量化：MapLodStore.mergeGenTile(TileSnapshot) 整块只锁一次 tile、不分配临时数组，只把快照中 present 且库内来源优先级严格低于 GEN 的列（NONE/INTERP）按 GEN 写入；已有 GEN/GEN2/REGION/LIVE 的列不动（避免上一局旧 GEN 顶掉本局新数据）。
- LodRuntime.applyCacheLoads 与 OuterLayer.applyCache 改走 mergeGenTile，去掉每列 store.column 加锁与 4 个 1024 长度临时数组（加载/回灌期降锁次数与 GC）。
- StoreBulkCheck 增加 mergeGenTile 用例（只写 INTERP/NONE、已有 GEN 不覆盖、再次合并 0 变化、全 NONE 不建 tile）；build.ps1 -Check 全过，VertDump/VertDumpL3 门禁未变。
- jar len=180237 sha256=2C1F94F722B5035306F24850739A1C38068E423CBAA2F1C14A4AA5FCB3C7457F。

## 1.5.68-beta（2026-12-20）
- RegionSampler IO 线程解码批量化：SectionView 在 readSections 时把 palette 一次性摊平成按 palette 下标索引的数组（stateIds / emissions / snow / water），逐列扫描不再重复调用 getLightEmission()/getFluidState()/Block.getId()/stateAt；stateAt 改为纯下标 paletteIndex，语义（越界回退 0、null 方块输出 0、雪层按 WORLD_SURFACE）与 1.5.65 一致。
- 只影响 IO 线程的区块解码 CPU，不改缓存格式/线程模型/渲染；build.ps1 -Check 全过，VertDump/VertDumpL3 门禁未变。
- jar len=180422 sha256=328F5EE4E5321F2A193CC2BE3D2040D32A20BEF096C9AC97239FE464AAEAC92F。

## 1.5.69-beta（2026-12-20）
- RegionSampler 读盘并行化：IO 从单线程扩为固定 2 线程（TWM-region-io-1/2），整包约束仍只加 2 个（整合包友好）；NBT 解压/解码在 RAF_LOCK 之外并发，文件句柄/区块头位图仍由 RAF_LOCK 串行保护。
- 修多线程下的一条竞态：每个 IO 任务启动前快照 minY 并传入 readChunkData（原先 IO 线程读静态 minY，切维度/重置时可能与 init 改值相撞）。
- 不改缓存格式/数量上限/渲染；build.ps1 -Check 全过，VertDump/VertDumpL3 门禁未变；jar len=180502 sha256=5AFFB41DC636D5FCA7F7824EDECFE90CFAAFF15E26FABF2487F9BBFCBEC7B34C。

## 1.5.70-beta（2026-12-20）
- 外层构建提速：TickQuota.OUTER_BUILD=2；LodRuntime.tick 的 build 总桶 = spec.budget(REBUILD_SUBMIT_BUDGET)+outerCount，uildReserve=outerCount*2（L2 份额仍 8-outerCount）；OuterLayer 扫描每层每 tick 最多提交 2 个构建。
- 外层缓存补齐：OuterLayer.buildOne 对 columnsWithData < 1024 的 tile 也调用 LodCacheStore.requestLoad（TRIED 去重；部分填充 tile 可由磁盘缓存 mergeGenTile 补齐并重建）。
- 门禁：uild.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625…；VertDumpL3 17382/adac36a6…；jar 180539 B sha256 900F5A831D64FF91AF09CFFAFF80D8C9AEDB9389A4159BFFD1368B86C88148B1；已部署 1.5.70。
## 1.5.71-beta（2026-12-20）
- 缓存回流提速：TickQuota.CACHE_DRAIN=16（原 drainLoaded(8)）、CACHE_PREHEAT=24 集中常量；LodRuntime.applyCacheLoads 每 tick 最多合并 16 个缓存 tile。
- 外层扫描减负：OuterLayer.buildOne 的部分填充缓存请求移到 gate.stale 判定之后，稳定已建 tile 不再每 tick 做 columnsWithData 计数锁开销（仅 version<0 或需要重建的 tile 才请求缓存）。
- 门禁：uild.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625…；VertDumpL3 17382/adac36a6…；jar 180569 B sha256 9C336A83C30240AE42AFA53630D9ECCE38AD899E98F1978B7D746ABF094B5197；已部署 1.5.71。
## 1.5.72-beta（2026-12-20）
- 缓存 IO 改 2 个守护线程（TWM-cache 固定池 2），读盘/写盘并行；同一 tile 文件读写按 64 条带互斥（FILE_LOCKS）防撕裂。
- 修复缓存目录创建失败时的每 tick 重入与日志风暴：ensureWorld 用 ttemptedWorld 记录已尝试的 worldKey，世界不变不再重试；eset() 清 ttemptedWorld。
- 清理 RegionSampler.sample 里遗留的 8 次 DBG 日志与字段（无行为变化）。
- 门禁：uild.ps1 -Check EXIT=0 / ALL CHECKS PASS；VertDump 17346/ec205625…；VertDumpL3 17382/adac36a6…；jar 180579 B sha256 8ADABF58B82487EF8EE22624302263E7F847762F97F8C22723F67A9A4DAD99FB；已部署 1.5.72。
## 1.5.73-beta（2026-12-20）
- 渲染固定开销微优化（GlRenderBackend.draw）：按 ShaderInstance 身份缓存 5 个 uniform 对象（DepthA/DepthB/TmxFogColor/TmxFogH/TmxFogFar），不再每层每帧 getUniform(name) 按名查找；复用 pScratch 矩阵代替每层每帧 
ew Matrix4f(proj).mul(view)。行为/画面不变。
- 门禁：uild.ps1 -Check EXIT=0 / ALL CHECKS PASS；VertDump 17346/ec205625…；VertDumpL3 17382/adac36a6…；jar 180780 B sha256 D97090869A5C2FFC365FA7589A4E375C8085F94F89225E0EE7B18DF4158DEA34；已部署 1.5.73。## 1.5.78-beta（2026-12-21）
- V1 水汽/高度雾（无云海几何，特性分支 feature/mist，基线 1.5.73）：新增 core/MistField（512×512 格网、CELL=32、chamfer 3/4 距离变换、已加载=0/未加载=1，10 tick 节流、64 格重居中）；render/MistTexture（共享 R8 纹理，按 version 上传）；SwitchTable 增加 lodview.mistoff；lod_terrain shader 增加 Sampler3 + TmxMistOn/TmxMistOrigin/TmxMistSpan，按距离雾色公式叠加高度水汽雾；GlRenderBackend 接线，LodRuntime 在 tick 更新、成功上传/淘汰同步、硬重置清空。
- 门禁：build.ps1 -Check ALL CHECKS PASS（含 MistCheck/SwitchCheck）；VertDump 17346/ec205625…；VertDumpL3 17382/adac36a6…；jar 186069 B sha256 8B586A7634DE99A253A79B537871F5EB62F391F68C32829D1527EE940FE643C2；已部署 1.5.78。

## 1.5.79-beta（2026-12-21）
- 修 MistField 距离场方向：原先以"已加载"为种子，导致已加载格 mist=0、未加载（无网格）格 mist=1 ⇒ 地形着色器采样到 0、水汽完全不显示。改为以"未加载"为种子：未加载格=255、紧邻边界的已加载格≈247、向加载区内部 16 cell（512 格）渐淡到 0。
- MistCheck 同步改写：单 tile 靠近未加载区应>0；新增 41×41 已加载实心块用例（内部中心=0、边界加载格>0、远处未加载=255）；全加载=0、全卸载=255、节流与 500 次重算性能断言保持。
- 门禁：build.ps1 -Check ALL CHECKS PASS（MistCheck 13 项）；VertDump 17346/ec205625…；VertDumpL3 17382/adac36a6…；jar 186069 B sha256 0D4F11CBB724872456A23C30068E0B46D5AC42867578AB09A0558059BFE07521；已部署 1.5.79。
## 1.5.80-beta（2026-12-21）
- 修复 1.5.79 实机崩溃（hs_err_pid36776：nvoglv64 glTexSubImage2D 访问违例）：MistTexture 改为复用一块常驻 DirectByteBuffer（不再每次上传新建直缓交给 GC/Cleaner），上传前设 GL_UNPACK_ALIGNMENT=1。
- 按用户反馈收窄水汽：FADE_CELLS 16→4（过渡带 512→128 格）；新增原版真实地形内圈遮罩（setInner，半径 innerTiles×32 + 128 格），该圈 mist 恒 0，雾不蔓延到真地形/LOD 交界；密度改为时间缓动（每次重算向目标靠拢 50%、至少 ±1，settled 标志），数据变化时雾渐隐/渐显而非瞬变。
- MistCheck 适配缓动并新增内圈=0/外部=255 用例（16 项 PASS）；build.ps1 升 1.5.80-beta。
- 门禁：build.ps1 -Check ALL CHECKS PASS；VertDump 17346/ec205625…；VertDumpL3 17382/adac36a6…；jar 186813 B sha256 9F82FDE663A3D2A01635FA74B26500A58B40061B4264B782AA7819D38EA0895A；已部署 1.5.80（mods 只留该 jar）。
## 1.5.81-beta（2026-12-21）
- 1.5.80 实机再崩（错误报告-2026-12-21_18.17.01.zip，hs_err_pid7592：nvoglv64.dll glTexSubImage2D 访问违例，读取 0x...3cab1000）——栈仍是 MistTexture 上传。只常驻 DirectByteBuffer 未解决，判定更可能是其它模组残留 GL 像素解包状态（GL_PIXEL_UNPACK_BUFFER 非 0 时 glTex(Sub)Image2D 会把 ByteBuffer 当 PBO 偏移，或 UNPACK_ROW_LENGTH/SKIP_* 越界读）。
- MistTexture.ensure 上传前保存并重置 PBO + UNPACK_SWAP_BYTES/LSB_FIRST/ROW_LENGTH/SKIP_ROWS/SKIP_PIXELS/ALIGNMENT/IMAGE_HEIGHT/SKIP_IMAGES，上传后 finally 原样恢复；常驻直缓保留。
- 门禁：build.ps1 -Check ALL CHECKS PASS（MistCheck 16 项）；VertDump/VertDumpL3 门禁不变；jar 187159 B sha256 66BE18B73FF4EBA9517DE45AAD30B144BCBC0C743FBC7C1C35A061D698872362；已部署 1.5.81。

## 1.5.82-beta（2026-12-21）
- 裙边：MeshOptions 新增 SKIRT_DEPTH=1，DEFAULT/LodRuntime/OuterLayer/VertDumpL3 全部改用它（原 24），数据边界不再出现醒目的垂直色带；几何门禁更新：VertDump 17346/f3dee3acf40fcd43b4a97c4548408acc9cb061d25475706b87e3d2ef143935a5、VertDumpL3 17382/27b5ac1b54397645a1db68d1e53dd52afdf66ddaa29b181d79aca4783c798ce9。
- 水汽/高度雾：MistField.FADE_CELLS 4→8（过渡带 256 格），密度改反比曲线 `t=clamp((cells-0.5)/FADE_CELLS); m=(1-t)/(1+1.5*t)`，向内快速变淡后留淡尾；lod_terrain.fsh 水汽权重 `edge=pow(vapor,1.5)`、`mistHaze=1-exp(-d/2000*edge*heightFactor*2.2)`，并加入仅在 TmxMistOn 下的轻微内圈高度雾（低处/远处才出现）。MistCheck 新增反比尾部断言（18 项 PASS）。
- 门禁：build.ps1 -Check ALL CHECKS PASS；jar 187458 B SHA256 8C5EBC90968F0B1F65235956A4210BEA630FDB3A7234B892B65ADF37D85BEE61；已部署 1.5.82（mods 只留该 jar），分支 feature/mist，回退点 1.5.73。

## 1.5.83-beta（2026-12-21）
- 按用户要求去掉内圈轻高度雾（接近真实地形处不再额外加雾），只保留未加载/数据边缘附近由 MistField 驱动的水汽。
- lod_terrain.fsh 性能优化：先读 vapor，`if (vapor > 0.002)` 才计算高度因子与雾，绝大多数内部像素跳过 pow/exp；`pow(vapor,1.5)` 换成 `vapor * sqrt(vapor)`。
- MistCheck 的 500 次重算性能阈值 2000→5000ms（避免连续跑检查时 JIT/调度抖动误红；独立运行实测约 757ms）。
- 门禁：build.ps1 -Check ALL CHECKS PASS；VertDump 17346/f3dee3ac…、VertDumpL3 17382/27b5ac1b… 不变；jar 187348 B SHA256 87A58D2497E63DCF97803FCE30659585CC1BFEDD6894E65C1C5C9228ACBB5292；已部署 1.5.83（mods 只留该 jar）。
### 1.5.84-beta（2026-12-21）F3 HUD 行宽均衡
- 用户反馈 F3 面板行太长、左侧被挡。LayerStack.hudLines() 每层拆两行；LodRuntime.buildHudLines() 把 L2/ink/work/sys 拆成多条标签重复的短行（约 50-70 字符/行）。
- 纯显示改动，不触碰渲染/数据路径；uild.ps1 -Check ALL CHECKS PASS；VertDump 17346/f3dee3ac…、VertDumpL3 17382/27b5ac1b… 未变。
- jar 187488 B，SHA256 C9A395F1070BC8C341C4EC8137FF9CC92AFFBFF87FC90C7EBFDDBE62D46D1BAF；已部署 mods（只留该 jar）。
## 1.5.85-beta（2026-12-21）正确性冗余清理 + 结构重组（S0–S5）
- 基线：tag `pre-reorg-1.5.84` / `baseline-1.5.84`，备份 jar 在 `baseline/`；计划见 `docs/ARCH-2.md`。
- S1（`c245877`）：`OuterLayer.drainDirty` 与 `LodRuntime.reloadTile` 先比较 `store.version` 再决定 `gate.forget`+`fillTile`；`LodRuntime.chunkUnloaded` 不再 demote 后又调 `chunkLoaded`；Region IO / 服务端 GEN 的区块事件改走 `CHUNK_CMDS` 命令队列主线程 drain（`chunkQueued` + 传送清队列）；`LodGenQueue.reset()` 改在服务端线程执行、客户端 shutdown 只清 `CHUNK_CMDS`；外层 F3 探针去掉写 store 的 `fillTile`/`logHoles`，HUD 标注 L2-only；`maxAttempts` 先 `peek` 再 `poll`。
- S2（`e7125e9` + `13b962e`）：`GlRenderBackend` 拆出 `VertexArena`（槽池/扩容/compact/上传/释放/多绘制）与 `TerrainUniforms`（uniform 缓存、雾/深度 uniform、vpScratch），`GlRenderBackend` 保留门面；`LodCompositor` 的 FBO/深度 FBO/深度拷贝/全屏三角形抽到 `LodRenderTargets`。
- S3a（`9a8dde6`）：新增 `render/DirtyQueue`（容量去重队列，溢出计数+takeDropped）、`pipeline/TileBorders`（34×34 边界环采样单实现）、L2/外层 eviction 统一 `TileEvictor.Sink`。
- S3b（本次）：新增 `render/LayerPump`（单线程 worker、在途 `begin/finish`、`BuildResult` 结果队列、epoch、`submit`）；`LodRuntime` 与 `OuterLayer` 各自持有实例，删去重复的线程池/在途集/结果队列/记录与提交 lambda。
- S4（`3b53c38`）：新增 `core/Tuning` 常量表收口（INTERP_PASSES、UPLOAD_BUDGET_BYTES、MAX_INFLIGHT_BUILDS、MAX_PENDING_UPLOADS、SCAN_BUDGET_TILES(_RECONCILE)、CARVE_GRACE_TICKS、L2_MAX_RADIUS_TILES、MAX_EVICT_PER_TICK、OUTER_DIRTY_CAP、OUTER_REPAIR_PERIOD_TICKS、GROW_COVERAGE_PERCENT、GROW_INTERVAL_TICKS、CACHE_SAVES_PER_TICK、CACHE_PREHEAT_BACKPRESSURE）；新增 `MeshOptions.defaultFor(cell)`；删除未用常量与 `LodGenQueue.enqueue(int,int,int)` 零调用方法。
- S5：`docs/ARCH-2.md` §7 回写 S0–S5 状态；全仓无未引用类；`build.ps1 -Check` 全过（13 项检查器）。
- 门禁：ALL CHECKS PASS；VertDump `verts=17346 sha=f3dee3acf40fcd43b4a97c4548408acc9cb061d25475706b87e3d2ef143935a5`、VertDumpL3 `verts=17382 sha=27b5ac1b54397645a1db68d1e53dd52afdf66ddaa29b181d79aca4783c798ce9` 不变。
- 未做：完整 `LayerPump` 合并（L2/外层 scan/预算/carve 策略仍各自实现；`OuterLayer` 与 `LodRuntime` 仍是两层调度），留待后续不改行为时继续。
- 产物：jar 196328 B，SHA256 DA2506609AF0179D1922F6079ABF60ED4A4A4F919EE7C7EE0956931DD04BABBF；已部署 mods（只留该 jar），回退点 1.5.84。
## 1.5.86-beta（性能：MistField 优化）
- MistField.compute()：去掉 present/next 数组，直接在 short[] dist 上做距离变换（缺席=0、已加载=INF）；仅对“内圈+已加载 tile”的包围盒做两遍 chamfer；密度目标改用静态 32 项查表 + 整数缓动（与原浮点公式等价）。scratch\MistBench 实测每次 compute 15.75ms → 3.1ms（首次）/1.17ms（预热后）。
- 内圈单独移动时走 updateInnerOnly()：只有内圈位置变、tile 集合未变且场已收敛时，只更新新旧内圈并集包围盒内的 innerMask 翻格（约 32µs），不再全图 26 万格重算；	ilesVersion 变化或视野中心重锚时仍走完整 compute。
- MistCheck 18 项 PASS；uild.ps1 -Check ALL CHECKS PASS；VertDump/VertDumpL3 门禁不变；jar 1.5.86-beta 已部署（回退 1.5.85）。
## 1.5.87-beta（1.5.87 A+B：墨水驻留不再被跑动清零 + 交接式延迟卸载）
- A：InkPolicy 拆分 teleportJump（单 tick >32 tile 才清 dwell/resetInk）与 leftAnchor（走出 4 tile 只移动锚点，不收缩 cap）。跑动时不再把 L3/L4 的 ink cap 打回 0，解决停停走走时雾/地形补块停摆。
- B：OuterLayer/LodRuntime 淘汰加 evictSeen/evictDeferred：首次越界后至少等 Tuning.HANDOFF_GRACE_TICKS=80 tick；等待替代层覆盖（LayerStack.replacementReady：按源 tile 中心找活跃层并要求目标层 tile 已构建且未过期，L2 由 lodgate 判定）；最长等 HANDOFF_MAX_WAIT_TICKS=400 tick 后强删防泄漏。外层全表扫描阈值放宽 expected+256，避免延迟期间频繁全表。resetAll/disposeAll/hardReset/shutdown 清两张新表。
- 门禁：ALL CHECKS PASS；VertDump erts=17346 sha=f3dee3acf40fcd43b4a97c4548408acc9cb061d25475706b87e3d2ef143935a5、VertDumpL3 erts=17382 sha=27b5ac1b54397645a1db68d1e53dd52afdf66ddaa29b181d79aca4783c798ce9 不变。jar 	ravelling_without_moving-1.5.87-beta.jar（199951 B，SHA256 F8890A631778548BA3842619142CD987C57FD81DA88B73D57FC56B2C7B60539E）。
## 1.5.88-beta（1.5.88 C：水汽边界圆角与 C1 尾端）
- MistField：密度目标曲线改为 u=1-t, m=u²/(1+1.5t)（C1 尾端：内端斜率→0、归零更早、不再残留薄雾）；新增 rawTarget/targetSmooth 两数组与 3×3 权重 [1 2 1;2 4 2;1 2 1]/16 平滑（只影响边界过渡，内部 0 与未加载 255 保持；原版内圈强制 0）；updateInnerOnly 在扩大 1 格的包围盒内同步重算 raw/smooth。
- 门禁：MistCheck PASS；ALL CHECKS PASS；VertDump/VertDumpL3 不变。jar 	ravelling_without_moving-1.5.88-beta.jar（200413 B，SHA256 见部署记录），已部署 mods（只留该 jar）；回退点 1.5.86。
## 1.5.89-beta（2026-12-22）L5 收缩到 3072 + 加载提速 + 传送/真实地形强制卸载
- 层表：LayerLayout L5 2048–3072（cell8，12 tile 环），L6 3072–8192；ViewRangeCheck 与 InkCheck 期望同步更新。
- 墨水式加载提速：InkPolicy 新增 L3_PARENT_MIN_TILES=20（L2 需求 20 环即允许 L3 并行）、L3_MIN_CAP_FOR_L4=12（不再要求 L3 铺满 16 环）、L4_MIN_CAP_FOR_L5=12、FAR_TIME_SCALE=2（外层曲线按 2 倍驻留计）；OuterLayer.setInk 让 L3 radius 直接跟随 cap（取消 95% 覆盖×600 tick 慢生长闸门）；RegionSampler IO_THREADS 2→4。
- 传送/卸载：LodRuntime 新增 lastPlayerBlockX/Z，单 tick 方块位移 > Tuning.TELEPORT_JUMP_BLOCKS=64 即 hardReset（清旧位置全部数据/缓存请求/墨水）；新增 forceCarveInside 每 10 tick 独立扫描内圈，已确认被原版完整覆盖且 chunksReady 的 tile 只等 CARVE_GRACE_TICKS 即删，不受普通淘汰 80/400 tick 宽限与 256/tick 限流；OuterLayer 无更近替代层时（handoff.hasReplacement=false）等本层 pump.inflight()==0 && pump.pending()==0 再卸载，仍保留 400 tick 兜底。
- 门禁：build.ps1 -Check ALL CHECKS PASS；VertDump/VertDumpL3 与既有门禁一致；jar travelling_without_moving-1.5.89-beta.jar（201854 B，SHA256 6B2FFCFD0C84ECCDFEC92324F886D5716A4C1EB5574882DD8F620F0C30EF6FA4）；已部署 mods（只留该 jar）；回退点 1.5.88。
## 1.5.90-beta（2026-12-22）外层构建背压 + 启动期线程/缓存自适应
- OuterLayer：提交构建前检查 `pump.inflight() >= Tuning.MAX_INFLIGHT_BUILDS(16)` 或 `pump.pending() >= Tuning.MAX_PENDING_UPLOADS(32)`，超限本 tick 跳过构建循环；慢机上 worker 落后时不再无界积压 Mesh 结果，正常桌面（job 0/0）几乎无感。
- RegionSampler：`IO_THREADS = clamp(2, 4, availableProcessors()/2)`（4 核→2，8 核及以上→4）；`CACHE_CHUNKS` 按 `Runtime.maxMemory()`：≤2560MiB→8192、≤4096MiB→16384、否则 24576（约 16/32/48MB），低内存设备少常驻。
- LodCacheStore：`IO_THREADS = cores <= 4 ? 1 : 2`（原固定 2），低核设备少一条后台线程。
- 门禁：`build.ps1 -Check` ALL CHECKS PASS（含 SwitchCheck 30、Region/Layer/Ink 等）；VertDump `verts=17346 sha=f3dee3acf40fcd43b4a97c4548408acc9cb061d25475706b87e3d2ef143935a5`、VertDumpL3 `verts=17382 sha=27b5ac1b54397645a1db68d1e53dd52afdf66ddaa29b181d79aca4783c798ce9` 不变。
- jar：`travelling_without_moving-1.5.90-beta.jar`（202221 B，SHA256 E20E3B2F9C0210AE5FD3B75001F9375BC14D33BB7FAE7D1371DD68C9AC34BF0C）已部署 mods（只留该 jar）；回退 1.5.89。
- 未做（待实机/手机实测后再评估）：动态 tick 预算 governor、GEN 请求速率、边界采样复用；不做 DeviceProfile/不改渲染。

## 1.5.91-beta — 批次4 审计修正（空环 / 缓存来源 / 区块代次 / 遮挡包围 / 纹理绑定）

- 层间空环（审计 sched）：InkPolicy 收紧解锁门槛——L3 需 L2 需求达 23 环（768 格）、L4 需 L3 cap≥15（(15+1)*64=1024）、L5 需 L4 cap≥15（(15+1)*128=2048），防止超前解锁留下 96–384 格空环；FAR_TIME_SCALE=2 保留（墨水驻留按 2 倍计，加载仍快）。
- 缓存回灌（审计 data）：MapLodStore.mergeGenTile 按缓存原始来源限强：缓存里 LIVE/REGION 写 State.GEN2，GEN/INTERP 写 State.GEN；不写 REGION/LIVE，避免 isCovered 短路本局 dirty 重读，也避免上一局缓存压掉本局新 GEN。
- RegionSampler.invalidate(cx,cz)：清 CACHE/MISSING/READ_FAILED 并自增区块代次 CHUNK_STAMPS；在途读盘完成时代次不符即丢弃。LodRuntime.chunkUnloaded / blockChanged / hardReset 调用，修“卸载/修改瞬间旧读盘结果覆盖新数据”。
- hardReset 补 RegionSampler.reset + LodGenQueue.reset；LayerStack.replacementReady 中 sourceIndex==2 时不再要求 L2 覆盖自身（修 L2 自等 400 tick）。
- ColumnPipeline.bounds 纳入边界环 34×34 高度，边界墙底低于本 tile 时 AABB minY 不再高估（防遮挡误剔）。
- MistTexture 统一用 GlStateManager._genTexture/_bindTexture/_deleteTexture 与 _activeTexture，保存/恢复原绑定与 unit，避免裸 glBindTexture 与原版绑定缓存不一致。
- 门禁：build.ps1 -Check ALL CHECKS PASS（InkCheck 46、StoreBulkCheck 新增缓存来源用例）；VertDump 17346/f3dee3acf40fcd43b4a97c4548408acc9cb061d25475706b87e3d2ef143935a5、VertDumpL3 17382/27b5ac1b54397645a1db68d1e53dd52afdf66ddaa29b181d79aca4783c798ce9 不变。
- 部署 travelling_without_moving-1.5.91-beta.jar（203014 B，SHA256 EAA59142CC5821992545C9C3AD8654FFA4D9F76BA2510FFEAD30F0504D0A55DF）；回滚点 1.5.90。
## 1.5.92-beta — 周期诊断日志门控 + 缓存写域 + 死代码清理

- 诊断门控（性能/日志清理）：新增开关 `lodview.debuglog`（默认关闭）；非调试状态下不再输出每 5/10 秒的 `tick tiles` / `mem` 周期日志，也不再格式化它们和触发 `store.stats()` 全表统计（计数器照常清零）；`LodGenQueue` 的 `gen queue` 周期日志与 `occ:` 日志同样只在 F3 打开或 `-Dlodview.debuglog=true` 时输出。`occlusionStats` 的地形表/遮挡表更新仍照常运行（它是真实绘制剔除的数据源，不能停），只去掉周期性 INFO 日志。
- `OuterLayer.applyCache` 的写域检查改回 `demandRadius()`（与构建/脏队列同口径），不再接受超出当前墨水需求半径的缓存 tile，减少无效留存与后续重建。
- 清理确认零调用的方法/常量：`RegionSampler.cacheSize/missingCount/pendingCount/isAvailable/isMissing/rawColumn`、`LayerLayout.describe`、`TileKey.txStacked/tzStacked`、`LodLayer.coversBlocks`、`MapLodStore.stateCounts`、`LodGenQueue.REFILL_CAP`；把误入 git 的 26 个 `scratch/**/*.class` 从索引移除（文件仍留本地，已被 .gitignore 忽略）。
- 门禁：build.ps1 -Check ALL CHECKS PASS；VertDump `17346/f3dee3ac...`、VertDumpL3 `17382/27b5ac1b...` 不变。
- 产物：`travelling_without_moving-1.5.92-beta.jar`（202483 B，SHA256 `DD7BFFCBA147AB04651E3CF3D9A1DB50B31A403D46990C190E4535EB64B45569`）；已部署 mods（只留该 jar）；回退点 1.5.91。
## 1.5.93-beta — 修复 MistTexture 每帧同步 GL 查询导致的帧率回退

- 回归定位：1.5.91 为统一 `GlStateManager` 绑定缓存，把 `MistTexture.ensure` 的状态保存/恢复（`_getActiveTexture`、`_activeTexture`、`glGetInteger(GL_TEXTURE_BINDING_2D)`、`_bindTexture`）放到了版本比较之前，导致 `GlRenderBackend.draw` 每帧每层（L2+L3+L4+L5 ≈4 次/帧）都做同步 GL 查询与纹理状态切换，即使纹理版本没变。1.5.91→1.5.92 唯一每帧 GL 路径退化，与用户实测静止 420→380、移动 300→240 吻合（1.5.86→1.5.92 渲染/后端/shader 文件无其它改动）。
- 修复：`MistTexture.ensure` 在 `id != 0 && lastVersion == field.version()` 时直接返回 `id`，不做任何 GL 查询/绑定/状态切换；仅创建或版本变化上传时才走 GlStateManager 状态保存/恢复。
- 门禁：build.ps1 -Check ALL CHECKS PASS；VertDump `17346/f3dee3ac...`、VertDumpL3 `17382/27b5ac1b...` 不变。
- 产物：`travelling_without_moving-1.5.93-beta.jar`（202500 B，SHA256 `C93C0247E32DF6C784B389337E392AE645BE7A3BCE7A0D4E10257F4EE0741E30`）；已部署 mods（只留该 jar）；回退点 1.5.92。
## 1.5.94-beta 回退加载提速/自适应批次（性能优先）
- 背景：1.5.93 修掉 MistTexture 每帧 GL 状态查询后帧率仍约静止 380 / 移动 240；审计对比 1.5.86 与 1.5.92 HUD：渲染/shader 代码自 1.5.86 未改，但 1.5.87「移动不重置 dwell」+ 1.5.89 `FAR_TIME_SCALE=2`/半径跟随 cap/门槛放宽 + 1.5.90 自适应线程缓存使同驻留下 L4/L5 更早出现并长期保留（L4 591→676 tiles，L5 0→171 tiles，多约 5% draw 与 55MB arena），这是帧率下降的来源。
- 回退：`InkPolicy.farInkBlocks` 恢复不缩放；`l4CapTiles` 恢复要求 `l3Full`；`OuterLayer.setInk` L5 恢复要求 `l4Full` 且不再让 radiusTiles 直接跳到 cap；`RegionSampler` IO_THREADS=2、CACHE_CHUNKS=24576 常量；`LodCacheStore` IO_THREADS=2 常量；移除 `LodSystem` 的 NeighborNotifyEvent 监听（减少每方块更新触发 region 失效与脏队列）。
- 保留：1.5.89 的 L5 2048–3072 缩短、硬传送清理与 forceCarve、1.5.90 外层构建背压、1.5.91 的门槛边界/来源感知缓存合并/切换失效/bounds/MistTexture GlStateManager、1.5.92 诊断门控与死代码清理。
- 门禁：`build.ps1 -Check` ALL CHECKS PASS；VertDump 17346/f3dee3ac…、VertDumpL3 17382/27b5ac1b… 不变；jar 201974 B，SHA256 6BB025362E1B387988C2BDC96EF8B708FE6448D14AA46A51F6E4193879D2474B。
## 1.5.95-beta 鈥?1.5.94 审计修复批
- MistField：tileKey 改用 tileBlocks>>5（修 32 格 tile 被 &0xFF 截断为 0 的 P2）；updateInnerOnly 改为对内外圈并集 bbox（外扩 FADE_CELLS+4）重算局部距离场 + 3×3 平滑 + density 直写目标（修玩家离开内圈后 dist 恒为 INF 的 P1 雾缺失）。
- RegionSampler：新增 CACHE_LOCK；invalidate/expireMissing/chunk 的 CACHE/MISSING/READ_FAILED/CHUNK_STAMPS 访问加锁；CHUNK_STAMPS 随 missing 过期清理（修无界）；region 级表 REGION_PRESENT/MISSING/HANDLES/HEADERS 改为按目录+region 坐标的 String 键（修跨世界/换目录句柄串用）。
- 层间空环：OuterLayer.setInk 在 L3 cap 增长时同步提升 radiusTiles=min(max,cap)（L3 不再被 95%×600tick 生长闸门卡在 12 环）；isFull 改为 radius>=max && cap>=max（双层确认后才解锁外层父层）。
- 传送/卸载：LodRuntime 删除重复的 InkPolicy.teleportJump 判断，统一由 TELEPORT_JUMP_BLOCKS=64 触发 hardReset；forceCarveInside 加单次 64 tile 上限（新 Tuning.MAX_FORCE_CARVE_PER_RUN）；handleChunkLoaded 时 invalidate region 缓存（避免旧缓存覆盖重加载数据）。
- 队列线程：LodGenQueue releaseTicket 在非服务器线程调用时入 PENDING_RELEASES，由服务器 tick 开头 drainPendingReleases 摘票；whenComplete 的 INFLIGHT 递减入 STATE_LOCK 并 clamp ≥0。
- 测试：InkCheck anchorBroke/teleportJump 测试改为 leftAnchor 语义；build.ps1 -Check ALL CHECKS PASS，VertDump/VertDumpL3 门禁不变。
- 产物：travelling_without_moving-1.5.95-beta.jar，203387 B，SHA256 8061ADED244E2FF9F579CB61A71373F6976263CEA66BF6CC7F7848E1315D2C98；已部署 mods。
- 余留（低风险已知项）：GlRenderBackend/LodCompositor 仍直接写 GL 状态（未逐项保存恢复）；MistTexture 的 PBO/UNPACK 保存仍用裸 GL（已正确保存恢复）；部分文档计数未同步；后续继续优化与 Iris 适配。
## 1.5.96-beta（Iris 背景叠加探针，分支 feature/iris-bg）
- 目标：在 Iris 光影包开启时仍能显示 LOD，但不要求匹配光影着色/后处理；按用户拍板只做“背景叠加可见”探针（不写光影着色器、不动阴影/GBuffer）。
- 探针入口：`client/IrisCompat`（全反射、无编译期 Iris 依赖）：`IrisApi.isShaderPackInUse()` 判断光影是否启用（250ms 缓存）；取 `Iris.getPipelineManager().getPipelineNullable()` → `IrisRenderingPipeline.renderTargets` → 深度纹理（优先 `getDepthTextureNoTranslucents()`，退回 `getDepthTexture()`）；不可用时自动退回“A 退让：光影下直接不画 LOD”（`-Dlodview.irisbgoff=true` 可强制退让）。
- 渲染路径：光影开启且探针可用时，`LodRuntime` 仍在 AFTER_SOLID_BLOCKS 把 LOD 画进自建离屏 FBO；`GlRenderBackend.draw` 在 `shader.apply()` 之后调 `IrisCompat.afterLodShaderApply()`（解开 Iris `DepthColorStorage` 的深度/颜色锁、恢复 colorMask/depthMask 并重新绑定 LOD FBO，避免被 Iris 改绑默认 FBO 或屏蔽写入）；跳过 AFTER_CUTOUT_BLOCKS 的正常合成，改在 `AFTER_LEVEL`（Iris 最终 pass 之后、手渲染之前）用 `lod_composite` 读取 LOD 颜色/深度 + Iris 深度纹理，在主 framebuffer 上做原版深度比较后叠加，且不写深度、不做 GL 深度测试（遮挡全由 shader 完成）。
- 合成 shader 仍是无光影路径的 `lod_composite`，但光影下因 `drawWithShader` 的 apply→draw 之间没有恢复状态的插入点，改为手动 `setDefaultUniforms → apply → IrisCompat.afterCompositeShaderApply() → draw → clear`。
- HUD：F3 第一行在光影开启时追加 `iris=bg` 或 `iris=off`；无光影路径完全沿用旧逻辑。
- 门禁：`build.ps1 -Check` ALL CHECKS PASS（含 SwitchCheck 30、InkCheck 46、StoreBulkCheck、ViewRangeCheck 等）；VertDump 17346/f3dee3ac…、VertDumpL3 17382/27b5ac1b… 不变。
- 产物：`travelling_without_moving-1.5.96-beta.jar` 208072 B，SHA256 1ED63F18110044373CC5F23DA9EA371869A7BA0C15619A1990ED8FCFA850F4EF；已部署到 mods（只留该 jar）；回退 1.5.95。
- 待实机：无光影路径回归不变；开启 Iris 光影后 F3 显示 `iris=bg`、日志出现 IRIS 深度 id、LOD 能叠加在最终画面之上；关闭光影立即恢复正常合成（`iris=off` 表示退让不画）。
## 1.5.97-beta — 恢复邻居方块更新合批 + Iris 实测结论文档同步

- 恢复 `BlockEvent.NeighborNotifyEvent` 监听（1.5.94 为恢复 FPS 删除后，活塞/流体/落沙/爆炸等间接方块变化不会再让 LOD 失效）：事件只入 `LodRuntime.blockChangedQueued(wx,wz)` 的去重队列（`ConcurrentLinkedQueue` + `ConcurrentHashMap.newKeySet`，上限 8192，满则丢弃），客户端 tick 开头 `drainBlockCmds` 每 tick 最多消费 64 条再走正常 `blockChanged`（region 失效 + L2/L3+ 脏 tile + 遮挡重算）。高频更新风暴被摊平，不会直接改调度/store。
- 注释修正：`LodRuntime.blockChanged` 已喂 `stack.blockChanged`（L3+ 各自换算），删掉“只喂 L2”的过期注释；`SwitchCheck` 补 `lodview.irisbgoff` / `lodview.debuglog` 声明与读取点（34 项）。
- 文档：`docs/IRIS-RETRO.md` 记录 1.5.96 实机结论（AFTER_LEVEL + depthtex1 + Iris mask 锁恢复可行，用户确认光影下正常叠加）；`docs/BATCH-PLAN.md` 标注步骤 A/B 已落地为历史设计稿；移除 `LodSystem` 中旧文档“NeighborNotify 已删除”的隐含假设。
- 门禁：`build.ps1 -Check` ALL CHECKS PASS（SwitchCheck 34、FillerCheck 196、InkCheck 47 等）；VertDump 17346/f3dee3ac…、VertDumpL3 17382/27b5ac1b… 不变。
- 产物：`travelling_without_moving-1.5.97-beta.jar`（208564 B，SHA256 `E7CEBC662F62D520FD3CDBD5C481CF6702BFB59A8DF694CB55E1F0C35C8CA4AC`）；已部署 mods（只留该 jar）；回退 1.5.96（`0d9bb6c`）。