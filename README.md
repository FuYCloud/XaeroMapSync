# XaeroMapSync

**含AI生成内容，自测暂无问题，有bug欢迎随时反馈。**

XaeroMapSync 是一个 Paper/Spigot 服务端插件：读取服务器世界已有的 `.mca` 区域文件，转换为 Xaero 的区域地图格式，然后通过 [MapSyncer](https://github.com/RuoChennn/MapSyncer-for-XaeroWorldmap) 协议按需、渐进地发送给装有 MapSyncer 模组的客户端（Xaero's World Map / 小地图）。

> 使用前请备份世界与插件配置。插件只读取服务器已有的区域文件，不会生成新区块、不会修改世界数据；但地图读取、转换与发送会占用磁盘、CPU 与网络，请先在测试环境验证再用于生产服。本项目自测覆盖范围见[兼容性](#兼容性)与[实测记录](#实测记录)，其它环境欢迎反馈问题（请附服务端版本、插件日志与客户端日志）。

---

## 工作原理

```
服务器已有 .mca 区域文件
        │  （只读；不生成新区块）
        ▼
[转换核心] McaReader → ChunkDataParser/ChunkColumnScanner → PixelColumnProcessor → BiomeFillPass
        │  读取区块 NBT、方块调色板、高度图、光照、群系；按 Xaero 规则取“地表最高方块”
        ▼
[写入] XaeroBinaryWriter + XaeroBlockStateNbtWriter
        │ 生成 Xaero 区域格式 6.8（Xaero World Map 1.40.11+ 的旧格式兼容层自动升级读取）
        ▼
插件缓存：plugins/XaeroMapSync/server_map_cache/<xaero维度>/<rx>_<rz>.zip
        │
        ▼ 客户端进服 / 每 60 秒同步请求（TICK）
MapSyncer 插件消息协议 v1.0.5
  server_installed / sync_request / sync_progress / sync_response / region_ack
        │  逐区域发送（超过 28KB 自动分片，客户端按 partIndex 重组）
        ▼
客户端 MapSyncer 模组写入 Xaero 世界地图目录并触发重载
        ▼
Xaero's World Map / 小地图显示服务器地图
```

同步策略：

- **按需转换**：只有需要发送给客户端时才转换对应区域；不预生成（除非手动 `/xms generate` 或开启 `auto-generate`）。
- **以玩家为中心、由近及远**：每次同步从玩家所在区域开始，取距离最近的、尚未最新的一批区域；每 60 秒推进一批，逐圈向外直到服务器已有区域全部渲染完成。
- **自适应节流**：转换线程根据服务器 TPS/MSPT 在 FAST / NORMAL / SLOW / PAUSED 间切换；发送线程根据客户端 `region_ack` 往返延迟自动加速/减速，高延迟时提前结束本批。
- **增量更新**：源 `.mca` 文件时间更新时重新转换并重发；同一区域在冷却期内不反复重发。
- **旧图修复**：旧版本转换器（1.3.0 之前）污染过的区域按坐标记录，只要客户端 hash 不同就强制重发修正版（即使本地缓存较新或被 Xaero 重存过）。
- **全量客户端校对**：执行 `/xms resync on` 后，临时忽略客户端的时间戳保护——只要客户端上报的 hash 与服务端缓存不同就重发（hash 相同则跳过）。状态保存在 `force-resync.txt`，重启后保持；全部校对完成后执行 `/xms resync off` 恢复时间戳保护。离线玩家上线后同样生效。
- **高度图兜底**：转换器按实际 `sections` 方块重新计算每列高度（不再信任可能过期的 NBT `Heightmaps.WORLD_SURFACE`），因此用 WorldEdit 等工具改过方块、但未同步重算高度图的区域（如填湖后水高于旧湖底高度）也能正确渲染水面与建筑。
- **群系格式兼容**：26.4 起 section 的 `biomes` 为 16×16×16 方块级（4096 项），转换器按 `(y<<4|z)<<4|x` 精确读取，与 Xaero 原生读取一致；旧版 1.20.x/1.21.x 的 4×4×4 quart 格式继续兼容，避免河流/海洋等群系边界出现错误阶梯。

---

## 功能特性

- **按需、只读已有 `.mca`**：不生成区块、不改世界；没有生成的区域不会凭空出现在地图上。
- **以玩家为中心渐进扩张**：`on-demand: true` 时每次同步只处理最近的未渲染批次，玩家附近优先。
- **自适应限速**：
  - 服务端：TPS ≥ 19.5 且 MSPT ≤ 35 → FAST（配置并发，无休息）；TPS ≥ 18 且 MSPT ≤ 50 → NORMAL（并发减半，每区域休息 100ms）；TPS ≥ 15 且 MSPT ≤ 80 → SLOW（1 并发，休息 500ms）；否则 PAUSED（1 并发，休息 1500ms）。
  - 网络：客户端每个响应包处理完（写盘后）才回 `region_ack`；RTT > 800ms 时发送速率减半（下限 256 KiB/s），已发至少 2 个区域后提前结束本批；RTT < 150ms 时每次提速 25%（上限 `sync-speed-limit-kbps`）。`ack-timeout-seconds` 内未收到 ack 会中止本次同步并通知客户端。
- **分片与批量**：单区域 zip 超过 28000 字节自动拆分为 `partIndex/totalParts` 分片；单个响应包最多 16 个分片条目，`max-packet-size` 控制包大小；`expansion-batch-regions` / `expansion-batch-kib` 控制每次同步的工作量。
- **旧污染修复**：
  - `legacy-client-hashes.txt`：旧版转换器生成 zip 的 CRC 列表；
  - `legacy-regions.txt`：扫描 `server_map_cache_legacy*` 目录得到的旧污染区域坐标集合；这些区域无视客户端时间戳强制校对，避免被 Xaero 本地重存为 8.8 或旧缓存版本后永远不更新。
- **增量更新冷却**：`incremental-update-cooldown-seconds`（默认 300 秒）内同一已发送区域不会因源 `.mca` 再次变化而重复下发；首次发送与旧区域修复不受影响。
- **方块/群系/光照处理**：
  - 纯名称规则分类方块（`BukkitBlockLookup`），对齐 Xaero 原生渲染语义：树叶/花/植物/雪层/台阶/半砖/门/栅栏/建筑等为表面方块；水与玻璃/冰类为透明叠加层；`packed_ice` 为表面方块；`tall_seagrass` 不可见；未知/模组方块默认按不透明表面处理。
  - 兼容 1.20.1 的旧方块名 `grass`（矮草）与 1.20.3+ 的 `short_grass`。
  - 群系在地表最高方块高度（`topBlockY`）采样，对齐 Xaero 的 `topH` 采样；树叶有群系着色与 lightBlock 1。
- **格式与版本**：输出 Xaero 区域格式 6.8（`6.8` 头 + `Name`/`Properties` NBT 键），由 Xaero 1.40.11+ 的旧格式兼容层读取；支持 `status` / `Status` 两种区块状态字段；支持 1.21.2+ 的 LZ4 `.mca` 区块压缩（内置 lz4-java 1.8.0）。
- **多世界/维度**：主世界→`null`、下界→`DIM-1`、末地→`DIM1`、其他命名空间维度→`ns$path`；区域目录自动兼容 26.x 的 `<world>/dimensions/<namespace>/<path>/region` 与旧版 `<world>/region`、`<world>/DIM-1/region` 布局。
- **管理命令**：`/xms status`、`/xms generate [world|all] [force]`、`/xms reload`（权限 `xms.admin`，默认 OP）。

---

## 兼容性

### 服务端

| 服务端 | Java | 状态 |
| --- | --- | --- |
| Paper 1.20.1（1.20.x 线） | 17+ | 已实测（Java 17）：加载、`/xms status`、`/xms generate all force` 4/4 区域转换成功 |
| Paper 1.21.x | 21+ | 已实测 1.21.1 与 1.21.11（Java 21）：各 4/4 区域转换成功 |
| Paper 26.x（实测 26.4.1） | 25+ | 已实测（Java 25）：加载、`/xms status`、`/xms generate all force` 6/6 区域转换成功 |
| Spigot / Purpur / Pufferfish 等 1.20.x–26.x | 对应版本要求 | 编译基于 Spigot API 1.20.1，仅使用标准 Bukkit/Spigot API；Paper 专属的 `getTPS()` / `getAverageTickTime()` 通过反射读取，缺失时按健康（FAST）处理。未逐一实测 |
| Folia | — | 不支持（依赖 Bukkit 同步调度器） |
| 1.16.x / 1.18.x / 1.19.x | — | 不支持：MapSyncer 模组仅提供 1.20.1 及以上版本，插件同步依赖该客户端模组 |

- 构建产物为**单个 jar**（Java 17 字节码，major 61），同一份 jar 用于 1.20.x、1.21.x、26.x 服务端；`plugin.yml` 声明 `api-version: '1.20'`（Paper 26.4.1 实测接受旧 api-version）。
- 1.20.x 线中 MapSyncer 模组本身只发布 1.20.1/1.20 版本；1.21.x 线（1.21–1.21.11）与 26.x 线（26.1–26.4）各有对应客户端构建。
- 1.20.1、1.21.1、1.21.11、26.4.1 已分别实测；1.21.x 其余版本（1.21.2–1.21.10）与 26.x 其余版本（26.1–26.3）使用同一套 Bukkit API 与转换核心，但未逐一实测。
- 服务端测试均在 Paper 上完成；客户端真机（游戏内）端到端验证在 Paper 26.4.1 + Xaero World Map 1.47.5 + MapSyncer 1.0.5 上完成。

### 客户端

| 组件 | 版本 |
| --- | --- |
| MapSyncer 模组 | v1.0.5（协议 v1.0.5）；v1.0.4 与 v1.0.5 的协议编解码完全一致 |
| Xaero's World Map | 1.40.11+（上游 MapSyncer 要求；已实测 1.47.5） |
| Xaero's Minimap | 可选；安装后小地图可复用世界地图（`minimap_display_world_map_chunks=true`） |

- **不做 Xaero / MapSyncer 逐版本适配**：MapSyncer v1.0.4 与 v1.0.5 协议字段与编解码一致；更早的 v1.0.3 及以前使用不同请求/响应字段布局，不保证兼容。Xaero 区域格式 6.8 由 1.40.11+ 各版本兼容读取（含实测的 1.47.5）。
- 客户端与服务器应使用**相同 MC 版本**的 MapSyncer 构建；本插件只负责服务端协议与区域转换。

---

## 安装

1. 服务端：把 `XaeroMapSync-<version>.jar` 放入 `plugins/`，启动服务器。首次启动生成 `plugins/XaeroMapSync/config.yml`。
2. 客户端：安装与服务端/客户端 MC 版本匹配的 MapSyncer 模组（Modrinth：`mapsyncer-for-xaeroworldmap`）以及 Xaero's World Map（1.40.11+）。无需在服务端安装 Xaero。
3. 玩家进服并打开一次地图；客户端自动发起进服同步，之后每 60 秒（`incremental-update-interval-ticks: 1200`）拉取下一批区域；也可执行 `/mapsyncer sync all` 立即同步。
4. 查看状态：`/xms status`。
5. 如需预先批量生成缓存（非按需路径）：`/xms generate all`（可选 `force`）；`/xms reload` 可在不重启服务器的情况下重新读取配置并重新扫描世界目录。

---

## 命令与权限

| 命令 | 说明 |
| --- | --- |
| `/xms status` | 显示插件版本、缓存区域数、世界→Xaero 维度映射与区域目录、转换队列/生成状态、TPS/MSPT 节流档位、批大小、协议参数、全量客户端校对状态、在线 MapSyncer 客户端数与活动同步会话数 |
| `/xms generate [world\|all] [force]` | 后台生成地图缓存（`auto-generate` 的显式版本）；`force` 强制重新转换；`world` 可填 Bukkit 世界名（如 `world`、`world_nether`）或 `all` |
| `/xms reload` | 重新读取 `config.yml` 并重新发现世界/区域目录 |
| `/xms resync <on\|off\|status>` | 开启/关闭/查看全量客户端校对模式：hash 不同即重发，忽略客户端时间戳；状态持久化，完成后用 `off` 关闭 |
| `/mapsyncer sync all`（客户端命令） | 在客户端立即触发一次同步请求；服务端每次仍只处理一个批次 |

权限：`xms.admin`（默认 OP）。

---

## 配置说明（`config.yml`）

完整带注释文件见 [`src/main/resources/config.yml`](src/main/resources/config.yml)。主要配置项：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `server-name` | `""` | 发送给客户端的服务端统一标识；客户端据此在同一 Xaero 地图目录下复用存档目录（多入口/多域名场景有用）。留空让客户端自动识别。 |
| `world-id` | `0` | Xaero 服务端世界 ID。`0` 表示自动：若 XaeroTracker 已启用且正在发送 level ID，则使用它的 `level-id`；否则读取 `<world>/xaeromap.txt`，再读服务器根目录 `<serverRoot>/xaeromap.txt`（Xaero Map Spigot 等工具的约定位置），否则回退 `0`。非 0 时直接使用该值。客户端优先使用已创建的 `mw$` 目录。详见“与 XaeroTracker 共存”。 |
| `cache-dir` | `server_map_cache` | 转换缓存目录，相对插件数据目录；布局 `<cache-dir>/<xaero维度>/<rx>_<rz>.zip`。 |
| `on-demand` | `true` | 玩家同步时按需转换并发送附近区域（默认地图扩张方式）。 |
| `sync-radius-regions` | `0` | 单次同步可选硬半径（以玩家所在 region 为中心的方形，单位 region，0=不限，持续扩张到所有区域）。 |
| `expansion-batch-regions` | `8` | 每次同步最多转换/发送的区域数（玩家中心扩张批次）。建议保持较小值以限制 CPU/磁盘/客户端压力。 |
| `expansion-batch-kib` | `2048` | 每次同步发送的 zip 字节软上限（KiB，0=不按字节限制）；检查粒度是区域，不会截断单个区域。 |
| `auto-generate` | `false` | 启动时自动后台生成（非按需路径）。 |
| `max-region-radius` | `2` | `auto-generate` 与 `/xms generate` 的世界中心半径限制（0=全部区域）；不影响玩家中心同步扩张。 |
| `adaptive-throttle` | `true` | 根据 TPS/MSPT 四档节流 + ack RTT 调速（见上）。 |
| `max-concurrent-conversions` | `2` | FAST 档最大并发转换线程数（NORMAL 减半，SLOW/PAUSED 为 1）。生产服建议 1–2。 |
| `worlds` | `["*"]` | 服务哪些 Bukkit 世界：`"*"` 全部，或世界名列表（`world`、`world_nether` 等）。 |
| `max-packet-size` | `262144` | 单个 `sync_response` 包的大致字节上限（建议 ≤ 262144）；单区域还会按 28000 字节分片。 |
| `sync-speed-limit-kbps` | `1024` | 每玩家区域数据发送限速（KiB/s）；0 表示以 8192 KiB/s 为初始/上限进行自适应。 |
| `use-region-ack` | `true` | 使用 `region_ack` 流控（客户端自动声明能力）；保持 `true` 才能测量客户端延迟并自适应降速。 |
| `ack-timeout-seconds` | `30` | 等待客户端 ack 的超时秒数；超时中止本次同步并提示客户端。 |
| `update-mode` | `TICK` | `TICK`：客户端在线周期同步 + 进服同步；`SCHEDULED`：仅进服时按服务端生成时间判断；`DISABLED`：不自动同步。 |
| `auto-sync-interval-minutes` | `5` | `SCHEDULED` 模式下客户端进服同步提示间隔（分钟）。 |
| `incremental-update-interval-ticks` | `1200` | `TICK` 模式下客户端在线同步周期（ticks；1200 = 60 秒）。 |
| `incremental-update-cooldown-seconds` | `300` | 同一区域两次增量发送的最小间隔（秒）；0=关闭。降低客户端 Xaero 缓存写入竞争概率；首次发送/旧图修复不受限。 |
| `server-version` | 插件版本（`1.4.5`） | 通过 `server_installed` 发给客户端的版本字符串。 |

### 与 XaeroTracker / Xaero Map Spigot 等服务端支持插件共存

- [XaeroTracker](https://github.com/inf-mc/XaeroTracker) 会把它的 `level-id` 作为 Xaero 服务器的 level ID 发给客户端（Xaero 需要它才能在多人游戏中显示同步玩家标记，并据此创建 `mw$<level-id>` 地图目录）。
- 当本插件 `world-id: 0` 且检测到 XaeroTracker 已启用、`should-send-level-id: true` 时，会自动读取 `plugins/XaeroTracker/config.yml` 中的 `level-id` 作为 `server_installed.worldId`，使 MapSyncer 客户端写入的目录与 Xaero 正在使用的目录一致，避免“同步了地图但不显示”或重复目录。
- 也可手动设置 `world-id: <相同数字>`。**同一时间只应有一个插件向 Xaero 发送 level ID**：若还安装了 Xaero Map Spigot、XaeroSupport 或使用 Leaves 内置的 `xaero-map-protocol`，请在其余插件之间只保留一个，或将 XaeroTracker 的 `should-send-level-id` 设为 `false` 并由对应插件提供 ID，同时把本插件的 `world-id` 设为同一个值。

> 修改配置后可在服务器运行时执行 `/xms reload` 生效（`/xms reload` 会重新扫描世界目录；对新建世界特别有用）。

---

## 实测记录（2026-12-22 ~ 2026-12-23）

测试环境：独立 Paper 测试服（与新世界），插件 1.4.0（Spigot API 1.20.1 编译，Java 17 字节码），对应 JDK；通过 RCON 执行命令并检查日志与缓存输出。1.4.1 仅新增 `world-id` 自动对齐逻辑；1.4.2 修复 NBT 高度图过期时的扫描起点问题（改为按实际 `sections` 重算高度图）；1.4.3 修复 26.4 方块级 `biomes` 误按 quart 读取导致的群系边界错误；1.4.4 跳过区块中未使用的超大 `PostProcessing` 列表，修复整区转换失败；1.4.5 修复 waterlogged 隐形方块（如 `light`）被跳过后丢失水层、水面降低 1 格导致与雪盖冰面衔接错位，已构建并通过 45 项单元测试。

| 服务端 | Java | 结果 |
| --- | --- | --- |
| Paper 1.20.1 | JDK 17 | 加载成功；`/xms status` 正常（`tps=19.88 mspt=7.9ms level=FAST`）；`/xms generate all force` → 4 converted / 0 failed（`null\{-1_-1,-1_0,0_-1,0_0}.zip`） |
| Paper 1.21.1 | JDK 21 | 加载成功；`/xms status` 正常；`/xms generate all force` → 4 converted / 0 failed |
| Paper 1.21.11 | JDK 21 | 加载成功；`/xms generate all force` → 4 converted / 0 failed（先让区块保存落盘，见下） |
| Paper 26.4.1 | JDK 25 | 加载成功；`/xms status` 正常（`tps=20.02 mspt=1.3ms`）；`/xms generate all force` → 6 converted / 0 failed |
| 26.4.1 + 客户端 Xaero World Map 1.47.5 + MapSyncer 1.0.5 | 25 | 真机端到端同步正常（1.3.x 验证阶段）；1.4.0 沿用同一同步逻辑与转换核心 |

- 测试用的 1.20.1/1.21.x 服务端都是全新世界：原版区块与区域文件在**保存**（`save-all flush`、自动保存或停服）后才写入 `.mca`；1.21.11 新生成但未落盘的区块状态为 `structure_starts`/`biomes` 等（转换器只会接受达到 `features` 及以上状态的区块），因此首次直接 `/xms generate` 可能得到 `empty`，保存后重新生成即正常。这不是 1.21.11 格式兼容问题（离线转换保存后的 4 个区域均正常产出 Xaero zip）。
- 客户端真机端到端测试目前只在 Paper 26.4.1 + 客户端 Xaero 1.47.5 + MapSyncer 1.0.5 上做过；1.20.1/1.21.x 已验证服务端加载与区域转换、命令可用，尚未做对应版本客户端真机验证。

---

## 构建

需要 **JDK 17 或更高**（项目用 Gradle wrapper 9.4.1；`options.release = 17` 生成 Java 17 字节码，可在 Java 17 / 21 / 25 服务端运行）。

```bash
./gradlew build          # Windows: gradlew.bat build
./gradlew test           # 运行 45 项测试
```

- 产物：`build/libs/XaeroMapSync-<version>.jar`（shadow 打包，内置 lz4-java 1.8.0）。
- 编译依赖：`compileOnly 'org.spigotmc:spigot-api:1.20.1-R0.1-SNAPSHOT'`（仓库：`https://hub.spigotmc.org/nexus/content/repositories/snapshots/`、PaperMC、Maven Central）；`compileOnly org.jetbrains:annotations:24.1.0`；测试 junit 4.13.2。
- 首次构建需要联网下载 Gradle 发行版与依赖（网络受限时可配置镜像/代理）。
- 测试（45 项）：
  - `WireTest`（5）：VarInt、基础类型、UTF 与 `FriendlyByteBuf` 一致、字节数组、截断/超限校验；
  - `ProtocolTest`（11）：sync_request/response/progress/server_installed 布局、分片边界、畸形包拒绝、客户端能力键识别等；
  - `ConversionTest`（2）：真实 `.mca`（`src/test/resources/r.0.0.mca`）转换到 Xaero zip、空区域处理；
  - `HeightmapFallbackTest`（2）：NBT `WORLD_SURFACE` 过期（旧湖底高度）时按实际 section 方块扫描出水面与完整水叠加层；无 `Heightmaps` 时结果一致；
  - `BiomeResolutionTest`（2）：26.4 方块级（4096 项）`biomes` 按方块索引读取；旧版 64 项 quart 格式保持 quart 索引；
  - `NbtLargePostProcessingTest`（1）：区块 `PostProcessing` 超过 100,000 项时被跳过且不影响解析；通用列表上限仍生效；
  - `WaterloggedInvisibleTest`（1）：`light[waterlogged=true]` 等隐形水合方块仍保留水 overlay 与顶层高度，雪盖冰面仍作为表面；
  - `MapSyncerInteropTest`（7）：与 MapSyncer v1.0.5 客户端 WireCodec 的互操作测试；
  - `AdaptivePolicyTest`（4）：TPS/MSPT 分档、并发/间隔、ack RTT 调速与高延迟判定；
  - `BlockLookupTest`（10）：方块分类规则（树叶/建筑/不可见/透明叠加/水/雪/水生植物/`packed_ice`/旧名 `grass`/未知方块默认等）。

---

## 项目结构

```
src/main/java/com/yunshu/xms/        插件本体（Bukkit/Spigot 适配与同步服务）
  XmsPlugin.java                     插件入口：注册通道/监听器/命令、关闭清理
  Config.java                        config.yml 不可变快照
  MapCacheService.java               世界发现、按需转换队列、缓存/空区域/哈希缓存、旧区域修复集合
  SyncService.java                   MapSyncer 服务端协议实现、批次选择、region_ack 流控、限速、冷却
  Protocol.java / Wire.java          协议结构体与字节读写（无 MC 依赖，可单元测试）
  Dims.java                          Bukkit 世界 → Xaero 维度目录 / 区域目录 / 维度类型信息
  AdaptivePolicy.java                负载四档与 ack 调速数学
  AdaptiveThrottle.java              转换并发/休息门闸（TPS/MSPT 反射读取）
  BukkitBlockLookup.java             纯名称方块属性规则（不访问服务器内部）
  IncomingListener.java              接收 mapsyncer:sync_request
  PlayerListener.java                进服/退出/注册通道时发送 server_installed
  XmsCommand.java                    /xms 命令与 Tab 补全
src/main/java/com/mapsyncer/         转换核心（MapSyncer libs/core 副本及本地适配，LGPL-3.0-only）
  mca/ChunkDataParser.java           区块 NBT 解析（1.18+ 与旧格式；status/Status）
  mca/ChunkSectionParser.java        区块 section、调色板、光照数组解析
  mca/McaReader.java                 .mca 表头/区块读取与 gzip/zlib/LZ4 解压
  mca/convert/...                    扫描、像素处理、群系填充、叠加层、Xaero 二进制写出
  nbt/..., util/..., server/XaeroWriter.java
src/test/java/                       45 项测试；含 MapSyncer 协议测试辅助类与最小 FriendlyByteBuf
src/main/resources/plugin.yml        Bukkit 插件描述（api-version 1.20）
src/main/resources/config.yml        默认配置与注释
```

---

## 缓存与数据文件

```
plugins/XaeroMapSync/
├── config.yml                        配置
├── server_map_cache/                 转换缓存（布局 <xaero维度>/<rx>_<rz>.zip）
│   ├── null/                        主世界（Xaero 目录名）
│   ├── DIM-1/                       下界
│   ├── DIM1/                        末地
│   └── <ns>$<path>/                 其它维度
├── server_map_cache_legacy_<时间>/   旧版本缓存（可保留用于旧区域修复；可手动清理）
├── legacy-client-hashes.txt          旧转换器 zip 的 CRC32 列表（自动维护）
├── legacy-regions.txt                旧转换器污染过的区域坐标列表（如 null/1_1，自动维护）
└── mapsyncer-1.0.5-fabric-26.4.jar   客户端模组副本（若随服分发；不参与服务端运行）
```

- 区域 key 为 `<xaero维度>/<rx>_<rz>`；缓存 zip 内含 `region.xaero` 条目。
- 服务端返回 `server_installed` 的 `lastGenerationTimestamp` 取缓存中最新 zip 生成时间；客户端用时间戳 + CRC32 hash 判断是否需要更新。
- 转换判断：源 `.mca` 的修改时间晚于缓存 zip 时视为过期；空区域会记录 mtime 避免反复重试；同一区域 zip 哈希按 `路径+mtime+大小` 缓存。
- 旧区域修复：`legacy-regions.txt` 与 `server_map_cache_legacy*` 中出现的区域，只要客户端 hash 不等于当前缓存 hash 就重发（无视客户端时间戳）；客户端已是最新 hash 时跳过。

---

## 已知限制与常见问题

1. **只转换地表层（SURFACE）**：不做洞穴层/地下地图。
2. **不生成新区块**：仅服务端已有（磁盘上已保存）的 `.mca`；未探索/未保存的区块不会出现在地图上。
3. **全新服务器首次启动**：原版区域目录可能尚未生成，插件启动扫描时该世界会被跳过（日志 `No region directory found for world ...`）；等服务器生成并保存世界后执行 `/xms reload` 或重启服务器即可。另：自动保存/停服前的内存区块尚未写入 `.mca`，`/xms generate` 读不到，先 `save-all flush` 再生成。
4. **客户端 Xaero 偶发崩溃**（`Trying to save cache for a region with cache not prepared`）：这是 Xaero World Map 1.47.5 的异步缓存写入与外部地图模组刷新区域之间的竞争（同类同步 mod 也报告过相同崩溃），并非服务端插件异常。缓解：服务端保持较小的 `expansion-batch-regions` 与 `incremental-update-cooldown-seconds`；客户端可将 `config/mapsyncer-client.properties` 的 `mapRegionLoadIntervalTicks` 从 `1` 调到 `10`~`20`，减少同时喂给 Xaero 的区域数量。崩溃后重启客户端即可，地图数据不会丢。
5. **模组/特殊方块差异**：未知方块默认按不透明表面处理；方块重命名、特殊模型或客户端版本差异可能导致与原生渲染细微不同。
6. **客户端版本**：MapSyncer v1.0.3 及更早版本不保证兼容；需要 MapSyncer v1.0.4/v1.0.5 协议（推荐 v1.0.5）。
7. **1.16.x/1.18.x/1.19.x 不支持**：MapSyncer 模组没有这些 MC 版本的构建。
8. **Folia 不支持**；Spigot/Purpur 未实测（仅标准 Bukkit/Spigot API + 反射 TPS/MSPT）。
9. **性能建议**：生产服保持 `max-concurrent-conversions: 1~2`、`expansion-batch-regions: 8` 左右；TPS 低时自适应降速，若仍偏高可下调批大小/并发并重启或 `/xms reload`。
10. **`/xms generate` 与按需同步共用缓存**；强制生成可能短时占用大量 CPU/磁盘（大体量预生成世界单区域可达 10+ MB）。

---

## 许可证与致谢

- 本项目整体以 **GNU LGPL v3.0（仅限 3.0，LGPL-3.0-only）** 发布，见 [`LICENSE`](LICENSE) 与 [`COPYING`](COPYING)（LGPL-3.0 所引用的 GPL-3.0 文本）。
- 本插件包含/改编自 [MapSyncer-for-XaeroWorldmap](https://github.com/RuoChennn/MapSyncer-for-XaeroWorldmap)（作者 RuoChennn 及贡献者）的转换核心源码与协议测试辅助代码：`src/main/java/com/mapsyncer/`、`src/test/java/com/mapsyncer/`、`src/test/java/net/minecraft/`。上游 Modrinth 项目页面标注为 **LGPL-3.0-only**（其 README 文字写 GPL-3.0）；本项目按 LGPL-3.0-only 分发并保留来源说明（见 [`NOTICE`](NOTICE)）。客户端 MapSyncer 模组本身由上游单独分发，遵循其自身许可。
- 感谢 Xaero（Xaero's World Map / Minimap）、MapSyncer 及 Paper/Spigot 社区。

---

## English summary

**XaeroMapSync** is a Paper/Spigot server plugin that converts existing `.mca` regions into Xaero map region zips (legacy format 6.8, readable by Xaero's World Map 1.40.11+) and streams them on demand to clients running [MapSyncer](https://github.com/RuoChennn/MapSyncer-for-XaeroWorldmap) v1.0.5 (world map / minimap). One Java 17 jar targets written support for MC 1.20.x / 1.21.x / 26.x servers (tested on Paper 1.20.1, 1.21.1, 1.21.11, 26.4.1). Features: player-centred outward expansion, TPS/MSPT and ack-RTT adaptive throttling, legacy polluted-region repair, update cooldown, multi-dimension support, no chunk generation. Surface heights are derived from actual chunk sections, so stale NBT `Heightmaps` (for example after WorldEdit terrain changes) cannot hide water or buildings. **Contains AI-generated content; self-tested with no known issues; bug reports are always welcome.** Licensed under LGPL-3.0-only; conversion core adapted from MapSyncer (see NOTICE).
