# Apple Music Cover Matcher

> 为 **Salt Player for Windows (SPW)** 打造的独立高清专辑封面匹配与管理插件。  
> 本项目在 AI 的辅助下完成开发与维护。

通过 Apple Music 获取高质量专辑封面，支持全曲库自动匹配、单曲精准搜索、高清对比预览与独立封面库管理，在主播放页大图与底栏缩略图中实时显示替换后的高清封面，同时保持原始音频文件零修改。

---

## 核心特点

- **原始音频零修改**：所有下载或导入的封面均独立保存在插件专属目录，绝不改写 MP3、FLAC、M4A、WAV 等音频文件及其内嵌标签与歌词。
- **全场景封面显示**：自动在 Salt Player 的主播放页大图与底栏缩略图显示独立高清封面；关闭或停用插件后立即恢复原始封面。歌曲列表/专辑页缩略图受宿主 Coil 缓存影响，部分情况下需刷新页面或重启播放器后才会更新。
- **跨地区简繁体智能匹配**：自动识别简繁体与港台异体差异、常见中英文艺人名及发行版本，支持跨地区结果聚合与防误判校验；高/中可信度可直接自动应用，低可信度保留人工确认。
- **单曲精准搜索与大图对比预览**：支持自由编辑关键词、切换多个 Apple Music 曲库地区（CN / HK / TW / JP / US / GB），预览时可左右对比当前封面与候选高清大图（最高 3000×3000），也可导入本地图片替换。
- **两级独立封面管理**：遵循「单曲独立封面 > 专辑默认封面 > 原始封面」优先级，同一专辑共享封面，支持单曲独立覆盖、批量管理、一键恢复默认及缓存清理。
- **可选 AMLL 兼容模式**：在设置页提供独立开关，开启后可在搭配 [AMLL into SPW](https://github.com/GaBoron/AMLL-into-SPW) 使用时正常显示替换后的高清封面。

---

## 安装与使用

### 快速安装

1. 从本仓库的 [Releases](https://github.com/KylinZhangQAQ/apple-music-cover-matcher/releases) 下载最新 `.spmod` 插件包（或自行本地构建）。
2. 打开 **Salt Player for Windows**（建议 `1.19.0` 及以上版本）。
3. 进入 **设置 → 创意工坊 → 模组管理 → 导入**，选择 `apple-music-cover-matcher-1.0.0.spmod` 并启用。
4. 按提示授予插件权限：
   - **曲库读取**：扫描本地歌曲信息与识别当前播放曲目（只读，不修改文件）。
   - **类变换**：在播放器主播放页与底栏缩略图显示独立封面，并在顶部栏添加工作台快捷入口。
   - **快捷键**（可选）：使用 `Ctrl + Alt + C` 快速打开插件工作台。

详细使用说明、功能介绍与常见问题请查看：👉 [安装与使用指南](docs/Installation-and-Usage-Guide.md)

---

## 推荐搭配插件

以下两款插件均为独立项目，与本插件无强制依赖关系；推荐一同搭配使用，以获得更完整的歌词显示与播放视觉体验：

- **[AMLL into SPW](https://github.com/GaBoron/AMLL-into-SPW)**  
  为 Salt Player for Windows 提供 Apple Music 风格的动态歌词体验。与本插件搭配使用时，可在设置页开启「AMLL 兼容模式」，让动态歌词播放页同步显示本插件获取的高清专辑封面。
- **[SPW Lyrics](https://github.com/GaBoron/SPW-Lyrics)**  
  为 Salt Player for Windows 提供多来源歌词搜索、匹配、逐字歌词、翻译与音译等功能，与本插件的专辑封面管理互补。

想探索更多社区作品？欢迎访问 **[Salt Player 插件社区](https://github.com/topics/salt-player-plugins)**。

---

## 更新日志与问题反馈

- **版本更新记录**：查看面向用户的完整更新内容 👉 [CHANGELOG.md](CHANGELOG.md)
- **问题反馈与建议**：遇到使用问题或有功能建议，欢迎在 [GitHub Issues](https://github.com/KylinZhangQAQ/apple-music-cover-matcher/issues) 提交反馈。

---

## 已知限制

- **列表/专辑页缩略图**：SPW 内部 Coil 缓存不会随插件映射立即失效；当前可靠位置为主播放页与底栏缩略图。
- **CN 区搜索**：公开 iTunes Search API 的中国区音乐目录不完整；部分专辑（包括一些原声带）可能需要切换到 JP/TW/HK，或配置 Apple Music Developer Token 使用 Catalog API。
- **403 风控**：Apple 接口可能按 IP 限流；插件已改为 403 熔断冷却 10 分钟，冷却期内不会继续请求。若长时间仍 403，请更换网络出口或等待风控解除。
- **宿主版本**：Hook 目标名按 SPW `1.19.3` 验证，升级宿主后需要重新核对。

---

## 本地构建

环境要求：**JDK 25+**

```powershell
.\gradlew.bat clean test plugin
```

构建产物位于 `build/libs/apple-music-cover-matcher-1.0.0.spmod`。

---

## 开源协议与致谢

- 本项目基于 [Apache License 2.0](LICENSE) 开源。
- 第三方开源组件与词表署名说明请见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- 开源仓库：[https://github.com/KylinZhangQAQ/apple-music-cover-matcher](https://github.com/KylinZhangQAQ/apple-music-cover-matcher)
