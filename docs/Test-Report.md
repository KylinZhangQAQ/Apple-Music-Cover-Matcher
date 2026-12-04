# Apple Music Cover Matcher — 完整测试与质量验证报告

## 1. 测试执行概览

- **测试执行命令**：`.\gradlew.bat test plugin`
- **构建与测试环境**：Windows (x64) · JDK 26.0.2 (字节码目标 `--release 25` / `JVM_25`) · Gradle 9.8.0 · Kotlin 2.4.20 · Compose Multiplatform 1.12.2 · SQLite JDBC 3.49.1.0
- **测试套件总数**：当前 **53 个端到端/单元测试方法**（覆盖超 80 项细分断言指标；最近一次全量离线测试 53/53 通过）
- **最终打包产物**：`build/libs/apple-music-cover-matcher-1.0.1.spmod`

---

## 2. 分模块测试结果矩阵

### 2.1 第二阶段里程碑：最小化封面替换验证 (`Phase2MinimalCoverVerificationTest`)

| 序号 | 验证目标 | 测试方法与判定依据 | 结果 |
|---:|---|---|---|
| 1 | 识别当前播放歌曲 | 通过 `WorkshopApi.playback.getCurrentMediaItem()` 读取标题、艺术家、专辑与路径 | **通过 (PASS)** |
| 2 | 加载插件目录固定测试图片 | 在 `plugin-data/covers/test/` 生成并读取测试 PNG，校验尺寸与像素特征色 | **通过 (PASS)** |
| 3 | 替换主播放界面原始封面 | 通过 `HookRegistrar` 拦截 `TagParser` 解码与 `Library.getCoverById`，输出像素准确变为插件独立封面特征色 `0xFFFA2D48` | **通过 (PASS)** |
| 4 | 切歌同步更新与防串歌 | 连续切换 `track-001 -> track-002 -> track-003`，验证 `playbackEpoch` 立即淘汰旧曲目异步令牌 | **通过 (PASS)** |
| 5 | 无独立封面自动回退原始封面 | 播放无独立封面的 `track-003` 时，自动原样返回宿主原始琥珀色封面 `0xFFFB8C00` | **通过 (PASS)** |
| 6 | 插件停用恢复原始显示 | 执行 `close()/stop()` 后所有 `HookHandle` 计数归零，歌曲 1/2 立即恢复各自原始蓝/绿色内嵌封面 | **通过 (PASS)** |

---

### 2.2 匹配算法测试 (`MatchingEngineTest`)

| 序号 | 测试场景 | 覆盖用例与预期行为 | 结果 |
|---:|---|---|---|
| 1 | 中文歌曲与繁简转换 | 本地简体《十一月的萧邦 / 周杰伦 / 夜曲》精准高可信匹配港台繁体《十一月的蕭邦 / 周杰倫》（得分 >= 95%） | **通过 (PASS)** |
| 2 | 英文歌曲大小写与标点容错 | `don't start now!` 精准匹配 `Don’t Start Now` (`Dua Lipa / Future Nostalgia`) | **通过 (PASS)** |
| 3 | 同名不同歌手与翻唱伴奏拦截 | 同歌名同专辑名但歌手不符、或含 `Karaoke / Tribute / Originally Performed by` 字样时触发 `hasArtistConflict`，强制封顶 `<= 45` 分拒绝自动应用 | **通过 (PASS)** |
| 4 | 同名歌曲不同专辑区分 | 同一歌手精选辑 vs 原专辑同时存在时，精准选中原专辑且将不匹配专辑降级至人工确认以下 | **通过 (PASS)** |
| 5 | 同专辑多首歌曲聚合共享 | 清洗 `Midnights` 与 `Midnights (3am Edition)` 后生成完全相同的稳定 `AlbumKey` | **通过 (PASS)** |
| 6 | 缺失本地专辑名称自适应 | `album = ""` 时自动切换至 `歌曲名 50% + 艺术家 42% + 版本/时长 8%` 动态权重模型，准确命中所属专辑 | **通过 (PASS)** |
| 7 | 多发行版本兼容与冲突识别 | `Deluxe / Remastered` 平滑匹配高可信度；录音室版对比 `Live` 现场版准确标记 `hasVersionConflict` 阻止误覆盖 | **通过 (PASS)** |
| 8 | Apple Music 无结果 | 空候选集安全返回 `MatchConfidence.UNMATCHED` | **通过 (PASS)** |

---

### 2.3 网络异常与韧性测试 (`NetworkAndProviderTest`)

| 序号 | 测试场景 | 覆盖用例与预期行为 | 结果 |
|---:|---|---|---|
| 1 & 2 | 网络断开与请求超时 | 模拟 `SocketTimeoutException`，严格按最大重试次数执行有界重试后抛出可读异常，绝不卡死或崩溃 | **通过 (PASS)** |
| 3 | 下载失败与分辨率自动降级 | 模拟 `3000x3000bb.jpg` 返回 HTTP 404 时，自动平滑降级下载 `1200x1200bb.jpg` 并完成图像校验 | **通过 (PASS)** |
| 4 | 损坏图片与非支持格式拦截 | 截断损坏的 PNG 文件头（触发底层 `IIOException`）与非支持的 `GIF89a` 字节流均被 `ImageProcessor` 精准捕获并拒绝入库 | **通过 (PASS)** |
| 5 | API 返回异常 HTML/非法 JSON | 返回非 JSON 错误页时抛出清晰可读的受控异常，不产生未捕获崩溃 | **通过 (PASS)** |
| 6 | HTTP 429 限流指数退避重试 | 模拟前两次返回 `HTTP 429`、第三次返回 `HTTP 200`，验证退避等待后自动恢复并成功解析结果 | **通过 (PASS)** |
| 7 | HTTP 403 风控熔断 | 模拟 `HTTP 403`，验证不重试、只发一次请求，并进入 10 分钟冷却；冷却期内再次搜索直接失败且不再发请求 | **通过 (PASS)** |

---

### 2.4 文件存储与 SQLite 数据库测试 (`StorageAndDatabaseTest`)

| 序号 | 测试场景 | 覆盖用例与预期行为 | 结果 |
|---:|---|---|---|
| 1 | 重复图片 SHA-256 识别与复用 | 不同单曲应用相同字节图片时仅保留 1 条 `cover_assets` 记录并共享物理路径；删除其一不影响另一引用，全部删除后自动回收物理图片 | **通过 (PASS)** |
| 2 | 搜索缓存与过期清理 | 验证 `SearchCache` 读写命中及超出 TTL 后自动失效清理 | **通过 (PASS)** |
| 3 | SQLite 数据库文件损坏恢复 | 向 `.db` 写入非法损坏字节后启动 `CoverDatabase`，验证在 Windows 下正确先释放 JDBC 句柄、自动重命名备份 `.corrupt.<timestamp>` 并重建新库 | **通过 (PASS)** |
| 4 & 5 | 插件重启持久化恢复 | 关闭数据库连接后重新初始化 `CoverDatabase` + `CoverMappingRepository`，全部映射与内存索引完整恢复 | **通过 (PASS)** |
| 6 | 音频文件路径移动自动迁移 | 模拟歌曲从 `D:\OldFolder\七里香.flac` 移动至 `E:\LosslessMusic\Jay\02-七里香.flac` 且 SPW ID 变化后，通过不依赖路径的 `fingerprintKey` 自动迁移映射 | **通过 (PASS)** |

---

### 2.5 SPW 全链路集成与原始音频完整性校验 (`SpwFullIntegrationAndIntegrityTest`)

| 验证维度 | 测试内容与结果 | 结果 |
|---|---|---|
| 同专辑多曲共享封面 | 《叶惠美》下两首歌曲（`.mp3` 与 `.flac`）自动合并检索并共享同一张专辑级封面 | **通过 (PASS)** |
| 预览阶段零副作用隔离 | 调用 `ManualSearchService.loadCandidatePreview` 期间，主播放界面已生效封面完全不受预览图片影响 | **通过 (PASS)** |
| 两级封面映射优先级 | 为单曲单独设置覆盖封面后优先显示单曲封面；移除单曲覆盖后立即无缝恢复显示所属专辑默认封面；移除专辑封面后恢复宿主原始封面 | **通过 (PASS)** |
| 快速连续切歌防串歌 | 连续高频切歌 20 次，旧 `playbackEpoch` 100% 拦截过期状态 | **通过 (PASS)** |
| 多插件同时运行兼容性 | 1) `onBeforeLoadLyrics` 固定返回 `null`，不阻断 `SPW-Lyrics`；2) `MethodHook` 优先级设为 `35`（低于默认 `50`），确保 `SPW-Animated-Album-Art` 等插件的 `after` 观察器正常接收到本插件替换后的 `ImageBitmap`；3) 顶部栏采用非独占 `afterComposable` 并排共存 | **通过 (PASS)** |
| 权限缺失安全降级 | 移除 `CLASS_TRANSFORM` 权限启动 `PluginRuntime`，验证安全跳过 Hook 安装且不抛异常崩溃 | **通过 (PASS)** |
| **原始音乐文件 SHA-256 零修改校验** | 对 `.mp3`、`.flac`、`.m4a`、`.wav` 四个测试音频文件在 **匹配前 → 全库自动匹配后 → 单曲覆盖与预览后 → 批量删除与缓存清理后 → 插件启停后** 五个阶段逐字节核对 `SHA-256` 哈希，**100% 完全一致** | **通过 (PASS)** |
