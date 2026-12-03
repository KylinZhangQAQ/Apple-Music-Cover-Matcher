# Apple Music Cover Matcher — 第一阶段：技术可行性分析报告

> **项目名称**：Apple Music Cover Matcher (`com.applemusic.covermatcher`)
> **目标宿主**：Salt Player for Windows (SPW `1.19.0+` / `1.20.0+`)
> **官方 API 依据**：`Moriafly/spw-workshop-api` (`0.1.0-dev23` / `0.1.0-dev24`)、`saltplayer.com/workshop` 官方文档
> **架构与生态参考**：`GaBoron/SPW-Lyrics`、`Jacob7179/SPW-Animated-Album-Art`、`GaBoron/AMLL-into-SPW`、`Apple Music API / iTunes Search API`

---

## 0. 核心结论摘要

通过对 `spw-workshop-api` 全部源码（`api`、`gradle-plugin`、`example`）、SPW 官方创意工坊文档、`SPW-Lyrics` 架构源码以及 SPW 宿主字节码契约的完整审计，得出以下明确结论：

1. **官方 API 原生能力边界**：
   - `spw-workshop-api` (`0.1.0-dev24`) 提供了完整的只读曲库查询（`WorkshopApi.library.getAllTracks` / `getTracks` / `getTrackById` / `getCoverById`）、当前播放状态与曲目读取（`WorkshopApi.playback.getCurrentMediaItem` / `isPlaying`）、播放事件扩展点（`PlaybackExtensionPoint`）、配置持久化（`ConfigManager` / `ConfigHelper`）以及快捷键管理（`KeyBindingManager`）。
   - 官方公开 API **目前没有独立的 `setCover` 或 `CoverExtensionPoint` 高层接口**（`PluginPermission.LIBRARY_WRITE` 在源码注释中明确标注为“预留给后续曲库写入接口，当前 API 尚未提供写入能力”）。
2. **主播放界面独立封面显示可行性（已获源码级证实）**：
   - 自 SPW `1.19.0`（`spw-workshop-api 0.1.0-dev22`）起，官方正式提供 **`WorkshopApi.hookRegistrar`（Direct Hook API）**，支持在声明并获得 `PluginPermission.CLASS_TRANSFORM` 权限后执行 `hookMethod`、`replaceComposable`、`afterComposable` 与 `appendContent`，并在插件停用/卸载/撤销权限时由宿主自动回滚释放。
   - 在 SPW 宿主（包命名空间 `com.xuncorp.voxzen`）中，歌曲封面解码统一经过单例 `com.xuncorp.voxzen.tag.TagParser` 的实例方法 `(songPath: String, width: Int, height: Int) -> Object`（返回 `androidx.compose.ui.graphics.ImageBitmap`），主播放界面浮动/全屏封面组件为 `com.xuncorp.voxzen.ui.player.FullScreenCover`（由 `FloatPlaybackCover` 调用），播放封面状态流由 `com.xuncorp.voxzen.service.PlaybackMonitor` 持有。
   - 通过 **“解码层 `TagParser` 方法 Hook + 曲库接口 `getCoverById` Hook + 播放界面 `FullScreenCover` 实时刷新层”** 组合方案，可在**完全不触碰原始音频文件任何字节**的前提下，实现 SPW 迷你播放条、主播放界面大图封面、沉浸式模糊背景及第三方联动插件的独立封面覆盖与无损回退。

---

## 1. 官方 API 版本和依赖方式

### 1.1 编译与工具链版本
依据 `spw-workshop-api` (`gradle/libs.versions.toml` 与 `example/build.gradle.kts`) 及 `SPW-Lyrics` (`build.gradle.kts`) 实测配置：

| 组件 | 选定版本 | 依据与兼容性说明 |
|---|---|---|
| **Java / JVM Target** | Java 25 (`JvmTarget.JVM_25`) | SPW 桌面端运行于现代 JVM (25+)，本地已安装 JDK `26.0.2`，可通过 `--release 25` / `JVM_25` 直接编译兼容字节码 |
| **Gradle** | `9.8.0` | 官方 `spw-workshop-api` 与 `SPW-Lyrics` 标准 Wrapper 版本 |
| **Kotlin** | `2.4.20` | 与宿主 Kotlin stdlib 及 Compose Compiler 对齐 |
| **SPW Workshop API** | `0.1.0-dev24` (兼容 `0.1.0-dev22+`) | 通过 JitPack 引入 `com.github.Moriafly.spw-workshop-api:spw-workshop-api`（`compileOnly`） |
| **Workshop Gradle 插件** | `com.xuncorp.spw.workshop` (`0.1.0-dev24`) | 映射至 `com.github.Moriafly.spw-workshop-api:spw-workshop-gradle-plugin`，负责注入 Manifest 与打包 `.spmod` |
| **Compose Multiplatform** | `1.12.2` / `1.13.0-rc01` (`compileOnly`) | 宿主运行时提供 Compose Desktop 与 Skiko 原生库，插件侧仅 `compileOnly` 编译期引用，严禁打入 `lib/` 以防 PF4J 类加载器隔离引发 `ClassCastException` |
| **Salt UI 组件库** | `io.github.moriafly:salt-ui:3.0.0-beta03` | Moriafly 官方 UI 风格组件库，打包时排除其传递的 `org.jetbrains.compose.*`、`org.jetbrains.skiko`、`org.jetbrains.kotlin` 与 `kotlinx-coroutines-core` |
| **SQLite 存储** | `org.xerial:sqlite-jdbc:3.49.1.0` | 提供插件独立 `cover-index.db` 事务型持久化存储 |
| **JSON 序列化** | `org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0` | 解析 Apple Music API 响应与本地配置快照 |

### 1.2 仓库与插件解析规则 (`settings.gradle.kts`)
严格遵循官方文档，通过 `pluginManagement.resolutionStrategy` 将 `com.xuncorp.spw.workshop` 映射至 JitPack 构件，仓库包含 `mavenCentral()`、`google()`、`maven("https://jitpack.io")`。

---

## 2. 插件入口及生命周期

1. **插件主类**：`com.applemusic.covermatcher.integration.AppleMusicCoverPlugin(pluginContext: PluginContext) : SpwPlugin(pluginContext)`
   - `start()`：初始化插件数据目录、日志系统、SQLite 数据库（`CoverDatabase`）、配置监听（`ConfigManager`）、后台播放追踪器（`SpwPlaybackAdapter`）、主播放界面封面适配器（`SpwCoverDisplayAdapter`）及工作台入口（`SpwHostUiEntry` + 独立窗口入口）。所有耗时 IO 与宿主字节码扫描均异步执行，绝不阻塞 SPW 启动主线程。
   - `stop()`：幂等关闭所有协程作用域与线程池、释放所有 `HookHandle`（宿主亦会自动兜底清理）、触发当前播放封面刷新以恢复原始封面、移除快捷键与配置监听器、关闭数据库连接。
   - `update()` / `delete()`：记录生命周期日志，平滑升级数据库 Schema。
2. **PF4J 扩展点注册**：
   - 实现 `SpwPlaybackExtension : PlaybackExtensionPoint`（标注 `@org.pf4j.Extension`），同时在 `src/main/resources/META-INF/extensions.idx` 中显式声明类名，无需依赖易在 JDK 25+ 上出错的 `kapt` 即可被 PF4J `LegacyExtensionFinder` 稳定发现。

---

## 3. 曲库读取方案

基于 `WorkshopApi.library`（需 `PluginPermission.LIBRARY_READ`，`@SinceApi("1.19.0", "0.1.0-dev21")`）：

1. **全量扫描**：调用 `WorkshopApi.library.getAllTracks(): CompletionStage<List<MediaItem>>` 获取一致性曲库快照；支持超大曲库按游标分页 `WorkshopApi.library.getTracks(afterId, limit = 500)` 流式读取。
2. **单曲查询与原始封面读取**：
   - `WorkshopApi.library.getTrackById(id)`：按曲库 ID 获取 `MediaItem`（包含 `id`、`title`、`artist`、`album`、`albumArtist`、`path`、`year`、`genre`、`number`、`duration`、`readable`）。
   - `WorkshopApi.library.getCoverById(id)`：获取音频文件原始内嵌封面的 `ByteArray?`（用于“当前原始封面 vs Apple Music 候选封面”对比展示；读取时开启插件内部 `ThreadLocal` Hook 绕过标记，确保始终读到真实的原始内嵌封面）。
3. **权限异常处理**：调用前同步检查 `WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ)`，并捕获异步 `CompletionException` 解包 `PluginPermissionDeniedException`，在 UI 中给出清晰的授权指引。

---

## 4. 当前播放歌曲监听方案

采用 **“事件回调为主 + 启动初始查询 + 轻量级状态核验为辅”** 的双保险机制（严格遵循 `PlaybackExtensionPoint` 文档“回调不保证在插件启用时重放初始状态，不能代替主动查询”的说明）：

1. **即时换曲捕获**：在 `PlaybackExtensionPoint.onBeforeLoadLyrics(mediaItem)` 中第一时间感知曲目加载（IO 线程回调，始终返回 `null` 以完全保留宿主及 `SPW-Lyrics` 的歌词加载链，零侵入！）。
2. **状态变更同步**：结合 `onStateChanged(state)` 与 `onIsPlayingChanged(isPlaying)` 刷新播放状态，并在后台单线程调度器调用 `WorkshopApi.playback.getCurrentMediaItem()` 获取完整 12 字段 `MediaItem` 快照。
3. **防串歌并发令牌（Epoch Guard）**：每次切歌递增 `AtomicLong` `playbackEpoch` 并绑定 `(trackId, normalizedPath, fingerprint)`，任何异步图片解码或自动匹配回调完成时必须核验当前令牌一致方可提交显示。

---

## 5. 插件数据目录方案

结合 `ConfigHelper.getConfigPath()`（SPW 官方托管的插件配置路径）与 `PluginContext.pluginPath`：

1. 优先解析 `WorkshopApi.manager.createConfigManager().getConfig().getConfigPath().parent` 下属的插件专属数据根目录（若不可写则回退至 `%LOCALAPPDATA%/AppleMusicCoverMatcher`），保证插件升级时独立封面与数据库不会因 `.spmod` 包替换而丢失。
2. 标准目录结构：
   ```text
   plugin-data/
   ├── covers/
   │   ├── album/          # 专辑级独立封面 (<album-key>-<sha256_12>.jpg|png)
   │   ├── track/          # 单曲级独立覆盖封面 (<track-key>-<sha256_12>.jpg|png)
   │   └── thumbnails/     # UI 列表高速预览缩略图 (<sha256>.jpg, 240px)
   ├── database/
   │   └── cover-index.db  # SQLite WAL 模式映射与资源索引库
   ├── cache/
   │   ├── search/         # Apple Music 搜索响应 JSON 缓存（含 TTL）
   │   └── temporary/      # 下载临时文件（校验通过后原子移动）
   └── logs/
       └── plugin.log      # 滚动诊断与错误日志
   ```

---

## 6. 权限清单

在 `build.gradle.kts` 的 `spmod.PluginPermissions` 中最小化声明以下权限：

| 权限枚举 | Manifest 标识 | 用途说明 | 缺失时降级行为 |
|---|---|---|---|
| `PluginPermission.LIBRARY_READ` | `library-read` | 读取本地曲库列表、歌曲元数据、当前播放歌曲及原始内嵌封面 | 禁用曲库扫描与自动匹配，在首页提示用户在 SPW 模组管理中开启“曲库读取”权限 |
| `PluginPermission.CLASS_TRANSFORM` | `class-transform` | 通过 `WorkshopApi.hookRegistrar` 注册主播放界面封面显示 Hook 与标题栏/播放器菜单快捷入口 | 插件内部搜索、预览、独立封面下载与管理功能仍可通过“模组设置 -> 打开封面管理工作台”独立窗口正常使用，仅禁用主界面封面覆盖并明确提示 |
| `PluginPermission.KEY_BINDINGS` | `key-bindings` | 注册快捷键快速打开 Apple Music 封面工作台（如 `Ctrl+Alt+C`） | 仅跳过快捷键注册，不影响核心功能 |

> **绝不声明 `LIBRARY_WRITE` 权限**，从权限层面杜绝写入曲库的可能，贯彻“绝不修改原始音频文件”的核心铁律。

---

## 7. Apple Music 搜索方案

遵循“合法、稳定、零硬编码密钥”原则（严格遵守安全要求第 14 条）：

1. **双通道架构**：
   - **默认公开通道（免配置开箱即用）**：使用 Apple 官方公开目录接口 `https://itunes.apple.com/search` 与 `https://itunes.apple.com/lookup`（支持 `entity=album` 专辑搜索与 `entity=song` 单曲搜索，支持多国家/地区 Storefront 如 `CN`、`US`、`HK`、`TW`、`JP` 自动切换与回退）。
   - **可选官方 Catalog API 通道**：设置页支持高级用户自行配置 Apple Music Developer Token（存储在用户本地配置中，代码零硬编码），配置后可走 `https://api.music.apple.com/v1/catalog/{storefront}/search`。
2. **高清封面 URL 解析与尺寸分级**：
   - 将 Apple 返回的 `artworkUrl100`（`https://is*-ssl.mzstatic.com/image/thumb/.../100x100bb.jpg`）按用户配置安全转换为目标尺寸：
     - 缩略预览：`300x300bb.jpg` / `600x600bb.jpg`
     - 标准高清：`1200x1200bb.jpg`
     - 超清原画：`3000x3000bb.jpg`（Apple CDN 自动返回母带最高可用正方形封面，常见 `1400×1400` 至 `3000×3000`）。
   - 严格校验图片下载域名白名单（`*.mzstatic.com` / `*.apple.com`），限制响应体上限（20 MiB）与像素上限（25MP），防止异常响应耗尽内存。
3. **限流与反封禁策略**：
   - **同专辑聚合查询优化**：自动匹配曲库时先按归一化 `(album, albumArtist/primaryArtist)` 聚合专辑组，同一张专辑的 10~20 首歌曲仅需发起 **1 次** 专辑级搜索即可共享匹配结果，大幅降低 80%~95% 请求量！
   - 令牌桶限流（默认并发度 2，请求间隔平滑控制）+ HTTP `429`/`5xx` 指数退避重试 + 本地 `SearchCache` 持久化缓存。

---

## 8. 匹配算法设计

### 8.1 文本归一化与特殊版本识别 (`TextNormalizer`)
- **Unicode 与繁简统一**：NFKC 标准化、全半角统一、大小写折叠、内置高频音乐繁简字映射（处理港台/大陆译名差异）及中英文括号副标题拆分。
- **多歌手拆分**：支持 `/`、`、`、`,`、`&`、`feat.`、`ft.`、`with`、`×` 等分隔符，双向计算本地歌手集合与候选歌手集合覆盖率，防止合作曲或同名不同歌手误判。
- **版本标签提取 (`VersionTag`)**：精准提取 `Deluxe`、`Remastered`、`Live`、`Acoustic`、`Explicit`、`Clean`、`Instrumental`、`Remix`、`Anniversary Edition` 等版本语义标签。

### 8.2 多级查询策略
1. **优先级 1**：`专辑名称 + 专辑艺术家/主艺术家`（`entity=album`）
2. **优先级 2**：`歌曲名称 + 主艺术家`（`entity=song`，反查所属专辑封面）
3. **优先级 3**：`歌曲名称 + 专辑名称`（处理合辑/OST/群星专辑）
4. **优先级 4**：去除括号噪音与版本后缀后的核心关键词 + 跨区 Storefront（如中文歌 `CN -> HK -> TW -> US`，日文歌 `JP -> US`，英文歌 `US -> CN`）补充检索。

### 8.3 动态权重评分模型 (`MatchingEngine`)
基础维度权重遵循规范：
- **专辑名称相似度**：`40%`
- **艺术家相似度**：`35%`
- **歌曲名称相似度**：`20%`
- **版本/年份/时长一致性**：`5%`

**动态调整与防误判门禁（Safety Gates）**：
- 当本地歌曲**缺失专辑名**时，自动将权重重分配为：`歌曲名称 50% + 艺术家 42% + 时长/版本 8%`，并要求时长偏差合理或歌手强匹配。
- **一票否决防冲突机制**：
  - 若艺术家相似度 `< 0.65`（同名不同歌手），强制封顶低分，绝不自动应用；
  - 若专辑名与歌曲名同时偏低（同名歌手的不同专辑且非单曲收录关系），降级为人工确认或低可信度；
  - 若存在严重版本冲突（如本地为录音室原版而候选为 `Live` / `Karaoke` / `Cover` 翻唱致敬盘 `Tribute`），扣除惩罚分并禁止高可信度自动应用。
- **置信度分级**：
  - **高可信度 (`HIGH`, 默认 `>= 85` 分且通过门禁)**：可按用户设置自动下载并建立映射。
  - **中可信度 (`MEDIUM`, 默认 `65 ~ 84` 分)**：保留候选结果，标记为“待确认”，供用户预览一键确认。
  - **低可信度 (`LOW`, `< 65` 分)**：不自动应用，归入未匹配/低相关列表。
  - **无结果 (`UNMATCHED`)**：标记为未匹配，支持手动修改关键词搜索。

---

## 9. 独立封面存储与身份映射方案

1. **绝不依赖单一文件路径作为唯一主键**：
   - 设计复合稳定标识 `TrackIdentity`：
     - `fingerprintKey`：基于归一化 `compact(title) + compact(primaryArtist) + compact(album) + durationBucket + fileSize` 生成的业务指纹哈希；
     - 同时在 SQLite 中索引 `spw_track_id`、`normalized_path` 与 `fingerprint_key`。
     - 当音乐文件移动目录或盘符变更导致 `path` 变化时，插件在曲库扫描时可通过 `fingerprint_key` **自动恢复并重新绑定已有独立封面映射**！
   - 专辑稳定标识 `AlbumKey`：基于 `compact(album) + compact(albumArtist ?: primaryArtist)` 的 SHA-256 前缀，确保同一专辑多首歌曲天然共享同一张专辑级封面文件。
2. **图片内容寻址去重（SHA-256）**：
   - 下载图片先写入 `cache/temporary/*.part` -> 使用 `ImageIO` 严格校验格式（JPEG/PNG）与真实宽高像素 -> 计算内容 `SHA-256` -> 若 `cover_assets` 表中已存在相同 `SHA-256` 且文件完好，直接复用物理图片文件，彻底消除重复存储！
   - 校验通过后通过 `Files.move(..., ATOMIC_MOVE / REPLACE_EXISTING)` 原子提交至 `covers/album/` 或 `covers/track/`，同时生成 `240x240` 高清缩略图存入 `covers/thumbnails/`。
3. **两级映射优先级**：
   - `单曲独立覆盖映射 (track_cover_mappings)` **>** `专辑默认封面映射 (album_cover_mappings)` **>** `SPW 宿主原始封面`。
   - 删除单曲覆盖后，自动无缝回退至该歌曲所属专辑的默认封面；删除专辑封面后，自动回退至 SPW 原始内嵌封面。

---

## 10. 主播放界面封面替换方案

针对 SPW (`com.xuncorp.voxzen`) 的真实渲染管线，设计三层协同覆盖机制：

1. **第一层（核心原生解码拦截）：`TagParser` 方法 Hook**
   - 通过结构化反射在 `com.xuncorp.voxzen.tag.TagParser` 中唯一定位签名 `(String, int, int) -> Object` 的封面读取方法（不硬编码混淆方法名）。
   - 使用 `WorkshopApi.hookRegistrar.hookMethod` 注册 `before` 回调：
     - 根据传入的 `songPath` 查询内存高速映射索引（O(1) 无锁查询 `ConcurrentHashMap`）。
     - 若命中有效独立封面文件且“主界面封面覆盖”开关开启：将独立封面按请求尺寸 `(reqWidth, reqHeight)` 高质量解码为 `androidx.compose.ui.graphics.ImageBitmap`（底层基于 `org.jetbrains.skia.Bitmap`），调用 `call.setResult(imageBitmap)` 直接返回。
     - 宿主原生 `PlaybackMonitor` 接收到该 `ImageBitmap` 后，自动驱动**底部迷你播放条封面、全屏主播放页封面、过渡动画以及背景流光/模糊背景**全部显示该独立封面！
     - 若未命中或插件关闭覆盖：不调用 `setResult`，原方法正常读取原音频内嵌封面，100% 原生回退。
2. **第二层（生态兼容拦截）：`WorkshopApi.library.getCoverById` Hook**
   - 对 `WorkshopApi.library` 实现类的 `getCoverById(String)` 注册 `before` Hook：当存在独立封面且未设置插件内部 `BYPASS_ORIGINAL_COVER_READ` 线程标记时，直接返回 `CompletableFuture.completedFuture(independentBytes)`，使 `AMLL-into-SPW` 等歌词页插件也能同步显示 Apple Music 高清独立封面；而本插件自己在对比“原始封面 vs 候选封面”时开启 `BYPASS_ORIGINAL_COVER_READ` 即可读取真实的原始内嵌封面。
3. **第三层（播放中即时热刷新）：`FullScreenCover` 响应式层 + `PlaybackMonitor` 刷新器**
   - 针对“歌曲正在播放中途用户点击【应用封面】/【恢复默认】或启停插件，宿主已缓存当前曲目旧 Painter”的场景：
     - 通过 `java.lang.classfile` 在宿主字节码中按源码常量特征（`FullScreenCover.kt:` 与 `FloatPlaybackCover.kt:`）唯一定位主播放封面 Composable，或通过 `PlaybackMonitor` 触发封面重载状态更新，使正在播放的歌曲无需切歌即可**毫秒级实时切换封面**；插件 `stop()` 时关闭所有 `HookHandle`，立即恢复宿主原始封面。

---

## 11. Hook 实现方式与安全边界

1. **结构化发现（Zero-Obfuscation-Guessing）**：
   - 使用 JDK 标准库 `java.lang.classfile` 与反射类型签名匹配发现目标类与方法。所有查询强制要求 `candidates.size == 1`，若发现 0 个或多个候选立即中止该 Hook 并写入诊断日志，绝不盲目猜测。
2. **缓存加速**：
   - 将首次字节码扫描定位到的宿主目标签名连同宿主归档文件指纹（文件大小 + 修改时间 + `spwVersion`）缓存于 `cache/host-hook-targets.properties`，二次启动耗时 `< 5ms`；SPW 升级后指纹变化自动重扫校验。
3. **异常隔离与自动回滚**：
   - 任何单个 Hook 安装失败自动回滚已注册句柄，降级运行并通过 `WorkshopApi.ui.toast` 温和提示兼容性状态，绝不导致 SPW 崩溃。

---

## 12. UI 实现方案

采用 **SPW 原生设计语言（Compose Multiplatform + `SaltTheme`）+ 双模式挂载架构**：

1. **双模式入口，完美兼容多插件共存**：
   - **入口 A（SPW 顶部标题栏按钮 + 播放器更多菜单）**：使用 `HookRegistrar.afterComposable` 在 SPW 顶部控制栏追加“封面匹配”图标按钮，并使用 `hookMethod(after)` 在播放器弹出菜单追加“匹配当前歌曲封面”菜单项。因为采用 `afterComposable` 而非独占的 `replaceComposable(navigationRoot)`，可与 `SPW-Lyrics`、`AMLL-into-SPW` **100% 无冲突同时启用**！
   - **入口 B（模组设置一键打开 + 全局快捷键 + 独立现代 Compose 桌面窗口）**：在 `preference_config.json` 中提供“打开 Apple Music 封面管理工作台”按钮，并通过 `ComposePanel` 承载遵循 SPW 深浅色主题（同步宿主 `isDarkTheme` 或跟随设置）的完整工作台窗口——即使未授予 `CLASS_TRANSFORM` 权限或未来 SPW 大版本重构主界面导航，用户依然能 100% 正常打开和使用全部 6 大功能页面，甚至可以一边打开工作台预览切换封面、一边在旁边实时观看 SPW 主播放界面封面同步变化！
2. **六大核心视图模块**：
   - `HomePage`（首页仪表盘：曲库统计卡片、匹配率环图/进度条、独立封面数、缓存占用、快捷入口、最近匹配流水）
   - `AutoMatchPage`（自动匹配中心：实时进度面板、开始/暂停/继续/取消/失败重试控制栏、高/中/低可信度筛选、勾选与批量应用确认弹窗）
   - `ManualMatchPage`（单曲精准匹配：当前播放/选定曲目信息、当前生效封面与原始封面指示、可编辑搜索框 + 地区选择、Apple Music 候选卡片网格/列表）
   - `CoverPreviewDialog`（大图对比预览器：高清大图加载、当前封面 vs Apple Music 候选封面并排/切换对比、多候选左右切换、真实像素分辨率与文件大小展示、应用为“专辑默认封面”或“仅单曲独立封面”双模式确认）
   - `CoverLibraryPage`（独立封面库管理：按“已匹配专辑”与“单曲独立覆盖”双视图切换、缩略图网格、关键词/来源筛选、单曲/批量替换、恢复专辑封面、删除映射恢复原始封面）
   - `SettingsPage`（完整设置面板：自动匹配开关、高可信度自动应用开关、高/中可信度评分阈值滑块、图片下载分辨率选择 `600/1200/3000px`、Apple Music 地区选择、可选 Developer Token、主播放界面封面覆盖总开关、缓存统计与一键清理、宿主 Hook 兼容性状态诊断面板）

---

## 13. `.spmod` 打包方式

严格使用官方 `com.xuncorp.spw.workshop` Gradle 插件执行 `./gradlew plugin` 任务：

1. 自动生成符合 PF4J 规范的 `META-INF/MANIFEST.MF`（包含 `Plugin-Class`、`Plugin-Id`、`Plugin-Version`、`Plugin-Provider`、`Plugin-Name`、`Plugin-Description`、`Plugin-Has-Config: true`、`Plugin-Permissions: library-read,class-transform,key-bindings`）。
2. 插件自身编译产物及 `preference_config.json`、`META-INF/extensions.idx` 展开至压缩包内 `classes/` 目录。
3. 运行时独立第三方库（如 `sqlite-jdbc`、`kotlinx-serialization-json`、`salt-ui`）打入 `lib/` 目录，并严格排除 `org.jetbrains.kotlin`、`org.jetbrains.compose.*`、`androidx.compose.*`、`org.jetbrains.skiko`、`kotlinx-coroutines-core` 等宿主共享运行时库。
4. 最终产物输出至 `build/libs/plugin-com.applemusic.covermatcher-1.0.0.spmod`。

---

## 14. 兼容性风险与应对矩阵

| 风险项 | 风险等级 | 应对与隔离措施 |
|---|---|---|
| SPW 版本升级导致内部类名或方法签名变动 | 中 | 全部宿主交互封装于 `integration` 隔离层；基于 `java.lang.classfile` 结构特征而非混淆名定位；校验不唯一时自动安全降级并在设置页展示诊断详情 |
| 与 `SPW-Lyrics`、`AMLL-into-SPW`、`SPW-Animated-Album-Art` 同时运行冲突 | 中 | 避免抢占 `navigationRoot` 的 `replaceComposable`；`onBeforeLoadLyrics` 仅监听换曲并固定返回 `null`；封面解码在 `TagParser.before` 提供 `ImageBitmap` 供下游插件继续消费 |
| Apple Music / iTunes 接口限流 (`HTTP 429/403`) 或网络波动 | 中 | 专辑级去重合并请求 + 令牌桶限流 + 指数退避重试 + 搜索缓存 + 任务断点恢复 |
| 曲库文件移动或重命名导致路径失效 | 低 | 数据库采用 `fingerprint_key` + `spw_track_id` + `normalized_path` 三重关联，路径变化后扫描自动迁移映射 |
| 原始音乐文件意外被修改风险 | 极高关注 | 项目零引入任何音频标签写入库（不引入 `jaudiotagger` 写逻辑），不申请 `LIBRARY_WRITE` 权限，所有音频路径仅只读访问，并配套自动化 `SHA-256` 前后一致性回归测试 |

---

## 15. 预计开发阶段与里程碑

严格遵循既定六阶段推进纪律：

1. **第一阶段：项目分析与可行性报告**（当前已完成）
2. **第二阶段：最小化封面显示验证**：搭建 Gradle 工程骨架，实现最小验证模块（识别当前歌曲 + 加载插件目录固定测试封面 + `TagParser`/`FullScreenCover` 主界面封面替换、切歌同步、无封面回退、停用恢复），并通过仿真宿主字节码容器执行全链路自动化验证。
3. **第三阶段：核心业务模块**：实现 `domain` 模型、`AppleMusicSearchProvider`、`ArtworkDownloader`、`ImageProcessor`、`MatchingEngine`、SQLite `CoverDatabase`、`CoverFileStore`、`CoverMappingRepository`、`SearchCache` 及 `AutoMatchService` / `ManualSearchService` / `BatchMatchService` / `CoverApplyService`。
4. **第四阶段：完整 UI**：基于 Compose Multiplatform + `SaltTheme` 实现首页、自动匹配、单曲匹配、大图对比预览、封面库管理、设置六大页面。
5. **第五阶段：SPW 深度集成**：完成曲库适配器、播放状态防串歌适配器、主界面封面覆盖适配器、顶部栏/菜单快捷入口与 `preference_config.json` 联动。
6. **第六阶段：全面测试与 `.spmod` 交付**：执行匹配准确性测试、网络异常与重试测试、存储与路径漂移恢复测试、SPW 集成与多插件共存测试、原始音频文件 `SHA-256` 零改动完整性测试，输出测试报告、安装使用说明及最终 `.spmod` 安装包。
