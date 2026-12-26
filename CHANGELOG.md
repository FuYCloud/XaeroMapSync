# 更新日志

## 1.5.0

- **全量客户端地图校对（`/xms resync <on|off|status>`）**：解决服务端 `/xms generate ... force` 重转后，老客户端因“客户端时间戳 >= 源 .mca 时间”被判定为最新、永远收不到重转结果的问题。
  - 开启后，hash 成为唯一同步依据：客户端上报 hash 与服务端缓存一致则跳过，不一致则一律重发（无视客户端时间戳保护，也无需把区域写入 legacy 列表）。客户端收到并写入后本地 hash 随之更新，后续同步自动跳过，不会重复发送。
  - 开关状态保存在插件数据目录的 `force-resync.txt`，重启后保持，直到管理员执行 `/xms resync off` 关闭；离线玩家上线后按同一规则补发。
  - 同步节奏仍受 `expansion-batch-regions` / `expansion-batch-kib` / `incremental-update-interval-ticks` 与自适应节流限制；全量校对期间可临时增大批量、缩短周期，完成后关闭并恢复原设置。
  - `/xms status` 增加 `full client resync: ON/OFF` 行。
- `HashUtils.isValidRegionZip(Path)` 改为流式校验：只读 ZIP 头 4 字节与末尾最多 64 KiB 查找 EOCD，不再把整个 zip 读入内存；客户端每次同步扫描大量 region 文件时显著降低内存分配与磁盘读取。合法 ZIP 的判定结果不变，畸形文件判定更严格。

## 1.4.5

- **修复 waterlogged 隐形方块被跳过后水柱顶面降低 1 格的问题**：`PixelColumnProcessor` 扫描到 `FLAG_INVISIBLE` 方块（如 `minecraft:light`、`barrier`、玻璃等）时直接跳过，没有处理它的 waterlogged 流体。原生 Xaero 会先按 `FluidState` 为该 Y 层添加水 overlay；跳过会让水面凭空降 1 格。
  - 实测主世界 `r.-18.-2.mca`（截图坐标 -8970, -708 附近）：海里放置了 60,861 个 `light[waterlogged=true]` 位于 y=62；修复前该水域地图 `topBlockY=61`、`height=54`、`water(op=7)`，雪盖冰面顶层 y=63（短方块有效高度 62），交界处出现 1 格高度错位/明暗边；修复后该列 `topBlockY=62`、`water(op=8)`，与雪盖冰面及普通水域一致。
  - 现在 `PixelColumnProcessor` 遇到 waterlogged 的隐形方块时，先按水补一层 overlay 并更新顶层高度，再跳过隐形方块本身（与 Xaero 原生先处理流体、再跳过不可见方块的顺序一致）。
- 新增 `WaterloggedInvisibleTest`（1 项）：构造 `light[waterlogged=true]`（y=62）+ 水 + 海床 与 雪盖冰面（y=63 snow / y=62 ice）两列，断言水柱顶层为 y=62 且包含 y=62 水 overlay、雪仍为表面顶层 y=63。测试总数 44 → 45。
- 离线重转 `r.-18.-2.mca` 对比旧缓存：`nameDiff=0, heightDiff=0, lightDiff=0`，`topHDiff=60,658`、`overlayDiff=37,726`（均来自 waterlogged light 水层），`waterLost=0`；其余转换逻辑不变。

## 1.4.4

- **修复大区块 `PostProcessing` 列表导致整区转换失败**：部分预生成/编辑过的区块（实测 `r.-16.-16.mca` 的 chunk (4,25)）`PostProcessing` 光照后处理列表达到 106,016 项，超过 `NbtReader` 的 100,000 项通用上限，导致 `McaReader` 抛错、区域每 10 秒重试转换失败（日志：`NBT size limit exceeded: List '' length=106016, max=100000`、`Failed to convert region (-16, -16)`）。转换器完全不使用 `PostProcessing`，现在 `McaReader` 读取 NBT 时直接跳过该根标签子树，不再构造标签对象，也避免浪费内存；通用列表长度上限保留以防护异常数据。
- 新增 `NbtLargePostProcessingTest`（1 项）：构造含 106,016 项 `PostProcessing` 的区块并验证 `McaReader` 正常读取、`ChunkDataParser` 正常解析，同时验证未跳过时通用列表上限仍生效。测试总数 43 → 44。
- 其余转换/同步逻辑不变；实测问题区域 `r.-16.-16.mca` 离线转换成功。

## 1.4.3

- **修复 26.4 群系（河流/海洋等）边界错误与锯齿**：26.4 起区块 section 的 `biomes` 是 16×16×16 方块级调色板（4096 项，索引 `(y<<4 | z)<<4 | x`），与旧版 4×4×4 quart（64 项）不同。此前转换器按 quart 索引读取 26.4 的 `biomes`，实际读到的是 section 底部一行的数据，被平铺到整个 section，导致群系边界呈规则的 4 格/区块级阶梯，与实际已加载区块的群系不符（河流、海洋交界尤其明显）。现在按数据长度自动识别两种格式：26.4 方块级精确按方块索引读取，旧版 1.20.x/1.21.x 仍按 quart 读取，与 Xaero 原生 `WorldDataReader` 的读取方式一致。
- 新增 `BiomeResolutionTest`（2 项）：方块级 4096 项群系按 `(y<<4|z)<<4|x` 全量校验；旧版 64 项 quart 格式仍按 quart 索引校验。
- 测试总数 41 → 43；其余转换/同步逻辑不变。

## 1.4.2

- **修复高度图过期导致漏画水/建筑**：转换器不再信任区块 NBT 里的 `Heightmaps.WORLD_SURFACE`，改为始终按实际 `sections` 方块扫描重新计算高度图（最高非空气方块 Y + 1，与原版语义一致），再用它确定扫描起点、光照天空访问与群系采样高度。原先用 WorldEdit 等工具修改 `block_states` 却没有重算 `Heightmaps` 时（例如填湖后 `WORLD_SURFACE` 仍停在旧湖底高度），转换会从旧湖底开始扫描，直接显示湖底而漏掉上方的水；现在湖泊、建筑等高于旧高度图的内容都会正常渲染。
- 仅当区块完全没有 `sections` 数据（旧格式/特殊数据）时才回退到 NBT 高度图。
- 新增 `HeightmapFallbackTest` 回归测试（2 项）：构造 `WORLD_SURFACE` 过期（湖底高度）但实际方块为水+湖底的区块，验证高度图忽略过期值、扫描得到水面顶层与完整水叠加层；以及无 `Heightmaps` 时结果一致。测试总数 39 → 41。

## 1.4.1

- **与 XaeroTracker 共存**：`world-id: 0` 自动模式现在优先读取已启用 XaeroTracker 的 `plugins/XaeroTracker/config.yml` 中的 `level-id`（当其 `should-send-level-id: true` 时），让 MapSyncer 下发的 `server_installed.worldId` 与 XaeroTracker 发给 Xaero 客户端的服务器 level ID 一致，避免两个插件指向不同的 `mw$<id>` 地图目录。也可用 `world-id: <id>` 手动指定。
- 若 XaeroTracker 不可用或未发送 level-id，仍按原逻辑读取 `<world>/xaeromap.txt`，并新增读取服务器根目录 `<serverRoot>/xaeromap.txt`（Xaero Map Spigot / XaeroSupport 等同类工具的约定位置）。
- 其余同步逻辑与 1.4.0 相同；版本号升至 1.4.1。

## 1.4.0

- **多版本服务端兼容**：改用 Spigot API 1.20.1 编译并生成 Java 17 字节码（`options.release = 17`），单个 jar 面向 Paper/Spigot 1.20.x、1.21.x、26.x；`api-version` 声明为 `1.20`。
- Paper 专属的 TPS/MSPT 接口改为反射读取，Spigot 等无该接口时按健康（FAST）处理，不再直接依赖 Paper API。
- 新增 1.20.1 及更早版本中的 `grass`（矮草方块 ID）分类规则（与 1.20.3+ 的 `short_grass` 同义，视为不可见）。
- 构建脚本移除本机路径依赖，改为从 Spigot/PaperMC/Maven Central 解析依赖，并加入 Gradle wrapper。
- 仓库补充 README、LICENSE（LGPL-3.0-only）、NOTICE 与构建说明；新增缺陷/版本兼容说明。
- 服务端实测（Paper，客户端真机仅在 26.4.1 验证）：1.20.1（JDK 17）、1.21.1、1.21.11（JDK 21）、26.4.1（JDK 25）均可加载并完成真实区域转换（每版本 4–6 个区域，0 失败）。

## 1.3.2

- 同一区域的增量更新冷却（`incremental-update-cooldown-seconds`，默认 300 秒）：已发送过的区域在冷却期内不会因源 `.mca` 变化而立刻重发；首次发送与旧区域修复不受影响。
- 默认批大小回退为每次同步 8 个区域 / 2048 KiB，降低客户端 Xaero 区域缓存写入竞争概率（缓解 `Trying to save cache for a region with cache not prepared` 崩溃）。

## 1.3.1

- 旧污染区域修复从“按旧文件 hash 匹配”升级为“按区域坐标强制修复”（`legacy-regions.txt`）：凡旧转换器转换过的区域，只要客户端 hash 与当前缓存不同就重发修正版，覆盖被 Xaero 本地重存为 8.8 或更早版本缓存的情况。
- 分类修正：`packed_ice` 按表面方块处理；`tall_seagrass` 按不可见方块处理。
- 群系采样高度改为该列最高方块高度（`topBlockY`），对齐原生 Xaero 的 `topH` 采样。
- 默认批大小 8 → 16 区域 / 2048 → 4096 KiB（1.3.2 已回退为 8 / 2048）。

## 1.3.0

- 重写方块分类（`BukkitBlockLookup`）：纯名称规则对齐 MapSyncer 参考解析器，修正树冠纯色无细节、村庄建筑丢失等问题。
- 源时间戳改为源 `.mca` 文件的修改时间；旧转换器 hash 强制重发。
- 区域格式 6.8（MapSyncer 转换核心输出，Xaero World Map 1.40.11+ 兼容读取）。

## 1.2.0

- 以玩家位置为中心的由近及远扩张：每次同步只处理最近的未渲染区域批次，逐圈向外直到服务器已有区域全部发送。
- 按需转换（`on-demand`）、TPS/MSPT 四档自适应节流、`region_ack` RTT 自适应限速、TICK 周期同步。

## 1.1.0

- 后台多线程转换队列与优先队列、自适应节流、`region_ack` 流量控制与心跳保持。

## 1.0.0

- 首个版本：读取 `.mca` 转换 Xaero 区域 zip，按 MapSyncer v1.0.5 协议通过 Bukkit 插件消息发送。
