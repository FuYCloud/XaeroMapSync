# XaeroMapSync

**含AI生成内容，自测暂无问题，有bug欢迎及时反馈。**

XaeroMapSync 是一个 Paper/Spigot 服务端插件：读取服务器世界已有的 `.mca` 区域文件，转换为 Xaero 的区域地图格式，然后通过 [MapSyncer](https://github.com/RuoChennn/MapSyncer-for-XaeroWorldmap) 协议按需、渐进地发送给装有 MapSyncer 模组的客户端（Xaero's World Map / 小地图）。

> 使用前请备份世界与插件配置。本项目只读取服务器已有的区域文件，不会生成新区块、不会修改世界数据，但地图同步本身会占用磁盘/CPU/网络，请先在测试环境验证再用于生产服。

## 功能特性

- **按需转换，只读已有 `.mca`**：第一次收到同步请求时，才把附近区域转换成 Xaero 区域 zip，不预先生成、不生成新区块。
- **以玩家为中心由近及远**：每次周期性同步取离玩家最近的一批未渲染区域，一圈圈向外推进，直到服务器已有区域全部发送给客户端。
- **自适应限速（借鉴 DHS 异步分片思路）**：后台多线程转换；按 TPS/MSPT 自动调整并发与间隔（FAST / NORMAL / SLOW / PAUSED）；发送时根据客户端 `region_ack` 往返延迟自动加速/减速，高延迟时提前结束当前批次。
- **旧污染区域自动修复**：1.3.0 之前的转换结果可能污染过旧缓存；插件记录旧区域坐标（`legacy-regions.txt`）与旧 hash（`legacy-client-hashes.txt`），只要客户端版本与当前缓存不同就强制重发修正版，即使用户本地被 Xaero 重存过。
- **增量更新冷却**：同一区域在 `incremental-update-cooldown-seconds` 内不会反复重发（首次发送/旧图修复不受影响），降低客户端 Xaero 缓存写入竞争。
- **方块/群系/光照处理对齐 Xaero 原生**：纯名称规则分类方块（树叶/植物/雪层/台阶/建筑等为表面方块；水与玻璃/冰等为透明叠加层；`packed_ice` 作为表面方块；`tall_seagrass` 不可见）；群系在最高方块高度采样。
- **兼容新版区块格式**：支持 1.21.2+ 的 LZ4 `.mca` 区块压缩（内置 lz4-java）；支持 `status`/`Status` 两种区块状态字段。
- **多世界/维度**：支持主世界、下界、末地及 Multiverse/PlotSquared 等生成的维度，按 Xaero 目录（`null`、`DIM-1`、`DIM1` 等）发送。
- **管理命令**：`/xms status`、`/xms generate [world|all] [force]`、`/xms reload`（权限 `xms.admin`，默认 OP）。

## 兼容性

### 服务端

| 服务端 | Java | 状态 |
| --- | --- | --- |
| Paper 1.20.1（1.20.x 线） | 17+ | 已实测（Java 17）：`/xms status` 正常，`/xms generate all force` 4/4 区域转换成功 |
| Paper 1.21.x | 21+ | 已实测 1.21.1 与 1.21.11（Java 21）：`/xms generate all force` 各 4/4 区域转换成功 |
| Paper 26.x（实测 26.4.1） | 25+ | 已实测（Java 25）：`/xms status` 正常，`/xms generate all force` 6/6 区域转换成功 |
| Spigot / Purpur / Pufferfish 等 1.20.x–26.x | 对应版本要求 | 仅使用标准 Bukkit/Spigot API；Paper 专属的 `getTPS()` / `getAverageTickTime()` 通过反射读取，缺失时按健康（FAST）处理。未逐一实测 |
| Folia | — | 不支持（依赖 Bukkit 同步调度器） |
| 1.16.x / 1.18.x / 1.19.x | — | 不支持：MapSyncer 模组仅提供 1.20.1 及以上版本，插件同步依赖该客户端模组 |

- 构建产物为单个 jar（Java 17 字节码），同一份 jar 用于 1.20.x、1.21.x、26.x 服务端；`plugin.yml` 声明 `api-version: '1.20'`。
- 1.20.x 线中 MapSyncer 模组本身只发布了 1.20.1/1.20 版本；1.21.x 线（1.21–1.21.11）与 26.x 线（26.1–26.4）各有对应客户端构建。
- 1.20.1 与 1.21.1 单独实测；1.21.x 其余版本（1.21.2–1.21.10）与 26.x 其余版本（26.1–26.3）未逐一实测，但使用同一套 Bukkit API 与转换核心。
- 服务端实测均在 Paper 上完成；客户端真机（游戏内）端到端验证是在 Paper 26.4.1 + Xaero World Map 1.47.5 + MapSyncer 1.0.5 上完成的，1.20.1/1.21.x 验证了服务端加载与区域转换（还未做对应版本客户端真机验证）。

### 客户端

| 组件 | 版本 |
| --- | --- |
| MapSyncer 模组 | v1.0.5（协议 v1.0.5；v1.0.4 与 v1.0.5 的协议编解码完全一致） |
| Xaero's World Map | 1.40.11+（上游 MapSyncer 要求；已实测 1.47.5） |
| Xaero's Minimap | 可选；安装后小地图可复用世界地图（`minimap_display_world_map_chunks=true`） |

- 本插件发送的区域格式为 Xaero 旧格式 6.8，由 Xaero World Map 1.40.11+ 的旧格式兼容层自动升级读取（与 MapSyncer 上游转换核心一致）。
- 不保证更老的 MapSyncer 客户端（v1.0.3 及更早）可用；它们使用不同的请求/响应字段布局。

## 安装

1. 服务端：把 `XaeroMapSync-<version>.jar` 放入 `plugins/`，启动服务器。首次启动会生成 `plugins/XaeroMapSync/config.yml`。
2. 客户端：安装 MapSyncer 模组（与服务端/客户端 MC 版本匹配的构建）和 Xaero's World Map。无需在服务端安装 Xaero。
3. 让玩家进服并打开一次地图；客户端会自动执行进服同步并每 60 秒（`incremental-update-interval-ticks: 1200`）拉取下一批区域。也可以执行 `/mapsyncer sync all` 立即同步。
4. 查看状态：`/xms status`。

## 常用命令

| 命令 | 说明 |
| --- | --- |
| `/xms status` | 查看缓存区域数、世界目录、转换队列、TPS/MSPT、当前限速与批大小 |
| `/xms generate [world|all] [force]` | 后台生成地图缓存（非按需路径；`force` 强制重转） |
| `/xms reload` | 重新读取 `config.yml` 并重新发现世界 |

## 配置（`config.yml` 摘要）

完整注释见仓库内 `src/main/resources/config.yml`。

| 配置项 | 默认 | 说明 |
| --- | --- | --- |
| `on-demand` | `true` | 玩家同步时按需转换附近区域 |
| `expansion-batch-regions` / `expansion-batch-kib` | `8` / `2048` | 每次同步最多处理的区域数/字节软上限（保持适度，避免客户端 Xaero 缓存队列积压） |
| `sync-radius-regions` | `0` | 0=不限，逐步覆盖全部区域 |
| `adaptive-throttle` | `true` | TPS/MSPT 四档节流 + ack RTT 调速 |
| `max-concurrent-conversions` | `2` | 最快档并发转换线程数 |
| `update-mode` / `incremental-update-interval-ticks` | `TICK` / `1200` | 客户端在线周期同步（约 60 秒） |
| `incremental-update-cooldown-seconds` | `300` | 同一区域增量更新最小间隔；0 关闭 |
| `sync-speed-limit-kbps` | `1024` | 每玩家发送限速（自适应 ack RTT） |
| `cache-dir` | `server_map_cache` | 转换缓存目录 |
| `worlds` / `world-id` | `["*"]` / `0` | 服务哪些世界及世界 ID |

## 构建

需要 **JDK 17 或更高**（Gradle 9.4.1；项目用 `options.release = 17` 生成 Java 17 字节码，可在 1.20.x/1.21.x/26.x 服务端运行）。

```bash
./gradlew build          # Windows: gradlew.bat build
./gradlew test
```

- 产物：`build/libs/XaeroMapSync-<version>.jar`（shadow 打包，内置 lz4-java）。
- 编译依赖：Spigot API 1.20.1（`https://hub.spigotmc.org/nexus/content/repositories/snapshots/`）、PaperMC 仓库（传递依赖）、Maven Central。
- 测试：39 项，包括真实区域转换、与 MapSyncer v1.0.5 客户端 WireCodec 的互操作、协议边界、自适应策略、方块分类等。

首次构建需要联网下载 Gradle 发行版与依赖；若网络受限可配置 Gradle 镜像/代理。

## 已知限制与排查

- 只转换地表层（SURFACE）；不做洞穴层。
- 不生成新区块：服务器尚未探索/生成的区域不会出现在地图上。
- 只读取磁盘上已经保存的 `.mca`：新区块需等服务器自动保存、`save-all` 或停服落盘后才会被转换。纯粹的新服务器首次启动时，原版区域目录可能要到第一次保存后才出现，此时请执行一次 `/xms reload`（或重启服务器），让插件重新发现世界目录。
- **客户端 Xaero 偶发崩溃**（`Trying to save cache for a region with cache not prepared`）：这是 Xaero World Map 的异步缓存写入与外部地图模组刷新区域之间的竞争（同类同步 mod 也报告过相同崩溃），不是服务端插件异常。服务端已通过降低批大小与区域更新冷却缓解；客户端可把 `config/mapsyncer-client.properties` 的 `mapRegionLoadIntervalTicks` 从 `1` 调到 `10`~`20` 以减少同时加载给 Xaero 的区域数量。遇到崩溃重启客户端即可，地图数据不会丢。
- 模组方块、极少数特殊方块或新旧版本重命名的方块可能与客户端原生 Xaero 渲染存在细微差异；未知方块默认按不透明表面处理。
- 1.20.x/1.21.x 服务端与 1.21.x 客户端组合的端到端实测情况见发布说明；本仓库默认自测环境为 Paper 26.4.1 + 客户端 Xaero World Map 1.47.5 + MapSyncer 1.0.5。

## 许可证与致谢

- 本项目整体以 **GNU LGPL v3.0（仅限 3.0，LGPL-3.0-only）** 发布，见 [`LICENSE`](LICENSE) 与 [`COPYING`](COPYING)（LGPL-3.0 所引用的 GPL-3.0 文本）。
- 本插件包含/改编自 [MapSyncer-for-XaeroWorldmap](https://github.com/RuoChennn/MapSyncer-for-XaeroWorldmap)（作者 RuoChennn 及贡献者）的转换核心源码与协议测试辅助代码：`src/main/java/com/mapsyncer/`、`src/test/java/com/mapsyncer/`、`src/test/java/net/minecraft/`。上游 Modrinth 项目页面标注为 LGPL-3.0-only（其 README 文字写 GPL-3.0）；本项目按 **LGPL-3.0-only** 分发并保留来源说明（见 [`NOTICE`](NOTICE)）。客户端 MapSyncer 模组本身由上游单独分发，遵循其自身许可。
- 感谢 Xaero（Xaero's World Map / Minimap）、MapSyncer 及 Paper/Spigot 社区。
