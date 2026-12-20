# Apple Music Cover Matcher

> **本项目由 AI 辅助制作，相关功能由 AI 参与开发和维护。**  
> 为 **Salt Player for Windows (SPW)** 打造的独立高清专辑封面匹配与管理插件。

通过 Apple Music 获取高质量专辑封面，支持全曲库自动匹配、单曲精准搜索、高清对比预览与独立封面库管理，在主播放页、底栏缩略图、歌曲列表与专辑页面中实时显示替换后的高清封面，同时保持原始音频文件零修改。

---

## 核心特点

- **原始音频零修改**：所有下载或导入的封面均独立保存在插件专属目录，绝不改写 MP3、FLAC、M4A、WAV 等音频文件及其内嵌标签与歌词。
- **全场景封面显示**：自动在 Salt Player 的主播放页大图、底栏缩略图、歌曲列表与专辑页显示独立高清封面；关闭或停用插件后立即恢复原始封面。
- **跨地区简繁体智能匹配**：自动识别简繁体与港台异体差异、常见中英文艺人名及发行版本，支持跨地区结果聚合与防误判校验；高/中可信度可直接自动应用，低可信度保留人工确认。
- **单曲精准搜索与大图对比预览**：支持自由编辑关键词、切换多个 Apple Music 曲库地区（CN / HK / TW / JP / US / GB），预览时可左右对比当前封面与候选高清大图（最高 3000×3000），也可导入本地图片替换。
- **两级独立封面管理**：遵循「单曲独立封面 > 专辑默认封面 > 原始封面」优先级，同一专辑共享封面，支持单曲独立覆盖、批量管理、一键恢复默认及缓存清理。
- **可选 AMLL 兼容模式**：在设置页提供独立开关，开启后可在搭配 [AMLL into SPW](https://github.com/GaBoron/AMLL-into-SPW) 使用时正常显示替换后的高清封面。

---

## 安装与使用

### 快速安装

1. 从本仓库的 [Releases](https://github.com/KylinZhangQAQ/apple-music-cover-matcher/releases) 下载最新 `.spmod` 插件包（或自行本地构建）。
2. 打开 **Salt Player for Windows**（已适配 `1.20`，兼容 `1.19.0` 及以上版本）。
3. 进入 **设置 → 创意工坊 → 模组管理 → 导入**，选择 `apple-music-cover-matcher-1.0.11.spmod` 并启用。
4. 按提示授予插件权限：
   - **曲库读取**：扫描本地歌曲信息与识别当前播放曲目（只读，不修改文件）。
   - **类变换**：在播放器主界面、列表及专辑页显示独立封面，并在顶部栏添加工作台快捷入口。
   - **快捷键**（可选）：使用 `Ctrl + Alt + C` 快速打开插件工作台。

详细使用说明、功能介绍与常见问题请查看：👉 [安装与使用指南](docs/Installation-and-Usage-Guide.md)

---

## 使用前提与依赖

- **系统**：Windows 10 / Windows 11（x64）。
- **宿主**：Salt Player for Windows `1.19.0` 及以上（已适配 `1.20`，支持 Microsoft Store 与 Steam 渠道）。
- **网络**：匹配与下载封面时需要访问 Apple 官方公开目录服务与 `*.mzstatic.com`；已经下载的封面可离线显示。
- **构建**：仅本地构建时需要 JDK 25+；普通用户下载 `.spmod` 无需安装 JDK。
- **权限**：曲库读取、类变换为必需；快捷键权限可选。

---

## 致谢与推荐

以下插件均为独立项目，与本项目**没有代码依赖或合作关系**；推荐一同使用以获得更完整的播放体验：

- **优先推荐：[AMLL into SPW](https://github.com/GaBoron/AMLL-into-SPW)**  
  从实际使用角度看，它能为 Salt Player for Windows 提供 Apple Music 风格的动态歌词与播放页视觉。与本插件搭配时，可在设置页开启「AMLL 兼容模式」，让动态歌词播放页同步显示本插件匹配到的高清专辑封面；一个负责歌词体验，一个负责封面匹配与管理，互补性最强。
- **[SPW Lyrics](https://github.com/GaBoron/SPW-Lyrics)**  
  为 Salt Player for Windows 提供多来源歌词搜索、匹配、逐字歌词、翻译与音译，与本插件的专辑封面管理互补。

想探索更多社区作品？欢迎访问 **[Salt Player 插件社区](https://github.com/topics/salt-player-plugins)**。

---

## 更新日志与问题反馈

- **版本更新记录**：查看面向用户的完整更新内容 👉 [CHANGELOG.md](CHANGELOG.md)
- **问题反馈与建议**：遇到使用问题或有功能建议，欢迎在 [GitHub Issues](https://github.com/KylinZhangQAQ/apple-music-cover-matcher/issues) 提交反馈。

---

## 已知限制

- **CN 区搜索**：公开 iTunes Search API 的中国区音乐目录不完整；部分专辑（包括一些原声带）可能需要切换到 JP/TW/HK，或配置 Apple Music Developer Token 使用 Catalog API。
- **403 风控**：Apple 接口可能按 IP 限流；插件已改为 403 熔断冷却 10 分钟，冷却期内不会继续请求。若长时间仍 403，请更换网络出口或等待风控解除。
- **宿主版本**：Hook 目标已按 SPW `1.20.0` 验证（同时兼容 `1.19.3`）；宿主大版本升级后如内部结构变更，插件会安全降级并需重新核对。

---

## 常见问题

### 封面已经应用，但列表/专辑页没有立即变化？

主播放页与底栏缩略图会即时刷新；列表/专辑页缩略图经过宿主 Coil 缓存，个别情况下需要刷新页面或重启 Salt Player。插件不会修改音频文件，恢复映射即可回到原始封面。

### CN 区搜索经常没有结果？

Apple Music 各国家/地区曲库授权不同，公开 iTunes Search API 的中国区目录也不完整。可以切换到 JP/TW/HK，或在设置中配置 Apple Music Developer Token 使用 Catalog API。

### 出现 HTTP 403 / 429 怎么办？

这是 Apple 接口按 IP 限流，不是账号被拉黑。插件遇到 403 会暂停搜索 10 分钟，冷却期内不会继续请求；请等待风控解除，或更换网络出口。不要反复点击重试。

### 插件启用后没有替换封面？

确认已在 SPW「设置 → 创意工坊 → 模组管理」授予曲库读取和类变换权限，并打开「主播放界面独立封面覆盖开关」。可查看插件日志确认是否注册了 7 个 Hook。

### 如何恢复所有原始封面？

在「封面管理」中删除对应映射，或关闭插件；插件不会修改原始音频，关闭后会恢复宿主原始封面。

---

## 免责声明

- 本项目是第三方开源插件，与 Salt Player、Apple Inc. 无隶属、授权或合作关系。
- Apple Music、专辑封面及相关名称/商标归 Apple Inc. 及相应版权方所有；本项目仅按用户操作读取公开目录与封面，不提供音乐下载、破解或绕过版权保护的功能。
- 插件只维护自己的封面数据库与图片目录，**不修改原始音频文件及其内嵌标签**；使用本插件产生的匹配结果与网络请求风险由使用者自行承担。
- 本项目按 Apache License 2.0 提供，不附带任何明示或暗示担保。

---

## 本地构建

环境要求：**JDK 25+**

```powershell
.\gradlew.bat clean test plugin
```

构建产物位于 `build/libs/apple-music-cover-matcher-1.0.11.spmod`。

---

## 开源协议与致谢

- 本项目基于 [Apache License 2.0](LICENSE) 开源。
- 第三方开源组件与词表署名说明请见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- 开源仓库：[https://github.com/KylinZhangQAQ/apple-music-cover-matcher](https://github.com/KylinZhangQAQ/apple-music-cover-matcher)
