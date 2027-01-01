# ZYTV MCP 服务

让 Claude Code、Cursor、Cherry Studio、豆包 Work 等 AI 助手查询和控制电视上的 ZYTV。

## 开启

电视上：**设置 → AI 助手 → MCP 服务**，打开后点「连接信息」查看地址和口令（也可以用手机扫二维码拿 JSON 配置）。

- 地址：`http://<电视IP>:8766/mcp`（Streamable HTTP，无状态，不提供 SSE）
- 认证：`Authorization: Bearer <口令>`（也接受 `?t=<口令>`）
- 改设置 / 片源 / 服务器 / 安装更新需要另外打开「允许修改配置」（默认关闭）
- 只在局域网可用；Claude 手机 App / 网页版的远程连接器从云端发起，连不到内网

## 客户端配置

Claude Code：

```bash
claude mcp add --transport http zytv http://<电视IP>:8766/mcp --header "Authorization: Bearer <口令>"
```

Cursor / Cherry Studio（JSON）：

```json
{"mcpServers":{"zytv":{"type":"http","url":"http://<电视IP>:8766/mcp","headers":{"Authorization":"Bearer <口令>"}}}}
```

豆包 Work 等只支持 STDIO 的客户端（用 mcp-remote 中转）：

```bash
npx -y mcp-remote http://<电视IP>:8766/mcp --header "Authorization: Bearer <口令>" --allow-http
```

## 工具（41 个）


### 状态

| 工具 | 说明 |
|---|---|
| `get_status` | **电视当前状态**：电视上的 ZYTV 现在的整体状态：在哪个页面、App 是否在前台、LibreTV 服务器是否连上、是否在播放（片名 / 进度）、媒体库规模和扫描状态、是否有新版本。 |

### 在线片源

| 工具 | 说明 |
|---|---|
| `search_videos` | **搜索在线片源**：在 LibreTV 已启用的采集站里搜片（和电视上的搜索一样，耗时几秒到十几秒）。结果按片名分组，每组列出各个来源的 source_url + vod_id， |
| `get_video_detail` | **在线片子详情**：拿一部在线片子的简介和分集列表（含每集看过没有、看到哪），以及续播应该从第几集开始。 |
| `play_video` | **播放在线片子**：在电视上播放一部在线片子。不指定 episode 时从上次看到的地方续播；from_start = true 从头播放。 |
| `search_and_play` | **找片并播放**：一步到位：按片名找片并在电视上播放。默认先找本地媒体库 / 夸克网盘，找不到再搜在线片源（优先片名完全一致、年份匹配的， |
| `open_detail` | **在电视上打开详情页**：在电视上打开一部在线片子的详情页（让用户自己在电视上选集 / 换源）。B 站视频也用这个。 |

### 媒体库 / 夸克

| 工具 | 说明 |
|---|---|
| `list_library` | **浏览媒体库**：列出媒体库（或夸克网盘）里的电影 / 剧集，支持按类型、风格筛选和排序、分页。 |
| `search_library` | **搜索媒体库**：在媒体库 / 夸克网盘里按片名、原名、演员、导演、分集标题搜索。 |
| `get_library_title` | **媒体库条目详情**：媒体库里一部片子的完整资料：简介、导演演员、文件（格式标签、字幕、原盘章节），剧集还有每一集的看过状态和进度。 |
| `play_library_title` | **播放媒体库里的片子**：在电视上播放媒体库 / 夸克网盘里的片子。剧集不指定集数时播放「下一集」（没看完的那一集）。 |
| `open_library` | **打开媒体库页面**：在电视上打开媒体库或夸克网盘页面；给了 id 就打开那部片子的详情页（不播放）。 |
| `mark_library_watched` | **标记看过 / 没看**：把媒体库里一部片子（或剧集的某一集 / 某一季 / 全部）标记为看过或没看。 |
| `set_library_favorite` | **媒体库收藏**：收藏 / 取消收藏媒体库里的一部片子。 |
| `list_media_sources` | **媒体库的共享和文件夹**：列出已添加的局域网共享（SMB / WebDAV / FTP / SFTP，不含密码）、加入媒体库的文件夹，以及扫描状态。 |
| `scan_library` | **重新扫描媒体库**：后台重新扫描媒体库或夸克网盘（增量，没变的文件不重读）。rescrape = true 时重新联网刮削资料。扫描进度用 get_status 看。 |

### 历史 / 收藏 / 直播

| 工具 | 说明 |
|---|---|
| `list_history` | **最近播放**：最近播放记录（新的在前）：片名、第几集、看到哪、来源。index 用于 resume_history / remove_history。 |
| `resume_history` | **续播**：从最近播放里续播一条（按 index，或按片名模糊匹配最近的一条）。 |
| `remove_history` | **删除播放记录**：从最近播放里删掉一条（不影响片子本身的进度标记以外的数据）。 |
| `list_favorites` | **收藏、追剧和直播收藏**：列出收藏的片子、追剧（含新增集数）和收藏的直播频道。 |
| `set_favorite` | **收藏在线片子**：收藏 / 取消收藏一部在线片子。 |
| `set_follow` | **追剧**：追剧 / 取消追剧（追剧后电视会提醒有更新）。 |
| `play_live_channel` | **播放直播频道**：播放收藏的直播频道（按名字模糊匹配或按序号）。频道列表见 list_favorites 的 live_channels。 |

### 播放控制

| 工具 | 说明 |
|---|---|
| `get_playback` | **正在播放**：当前播放的详细状态：片名、第几集 / 共几集、进度、是否暂停、倍速、视频格式、可选的音轨 / 字幕（带序号和当前选中）、原盘章节。 |
| `playback_control` | **播放控制**：控制正在进行的播放：play / pause / toggle / stop（退出播放）/ next / previous（下一集上一集，直播是换台）/  |
| `set_playback_options` | **音轨 / 字幕 / 倍速 / 章节 / 弹幕**：调整正在播放的选项，可以一次给多个：speed 倍速（0.25 ~ 4）、audio_track 音轨序号、subtitle_track 字幕序号（0 = 关闭）、 |

### 界面 / 遥控

| 工具 | 说明 |
|---|---|
| `navigate` | **切换页面**：让电视切到某个页面：home 首页、search 搜索（可带 query 直接搜）、library 媒体库、quark 夸克网盘、history 最近播放、 |
| `send_remote_key` | **遥控器按键**：模拟遥控器按键（只在 ZYTV 在前台时有效）：up / down / left / right / ok / back / menu / playpause。times 连按几次。 |
| `input_text` | **输入文字**：往电视当前获得焦点的输入框里填文字（替换原内容）；submit = true 时相当于按「完成 / 搜索」。 |
| `show_message` | **在电视上显示提示**：在电视屏幕上弹一条短提示（几秒后自动消失）。 |

### 设置 / 片源 / 更新

| 工具 | 说明 |
|---|---|
| `get_logs` | **读运行日志**：读 ZYTV 这次运行以来的日志，可按级别、分类（player / net / lib / mcp / voice / perf …）、关键字筛选；`previous_session=true` 读上一次进程最后 400 行。分析卡顿、播放失败、闪退前发生了什么时先用它。 |
| `get_crash_reports` | **读闪退报告**：列出闪退报告；给 `index` 返回那一份的全文。 |
| `test_tmdb` | **测试 TMDB 连接**：测试 TMDB 接口地址、API Key 和图片地址能不能用，返回每一项的结果和耗时。刮削不出海报 / 简介时先用它排查。 |
| `get_settings` | **查看设置**：列出可以通过 update_settings 修改的设置项：当前值、类型、取值范围和说明。密钥类只显示打码后的值。 |
| `update_settings` 🔒 | **修改设置**：修改一项或多项设置，传 {\ |
| `list_sources` | **片源列表**：列出采集站片源（启用状态、测速结果）、直播源，以及最近的搜索词。 |
| `manage_source` 🔒 | **管理片源**：添加、删除、启用或停用一个采集站片源（按 url 识别）。 |
| `set_server` 🔒 | **更换 LibreTV 服务器**：让电视连接新的 LibreTV 服务器（会验证能否连上）。 |
| `reconnect_server` | **重新连接服务器**：让电视重新连接当前的 LibreTV 服务器（服务器刚重启、网络抖动后用）。结果用 get_status 看。 |
| `check_update` | **检查更新**：去 GitHub 检查 ZYTV 有没有新版本，返回版本号和更新说明。有新版本时电视上也会弹出提示。 |
| `install_update` 🔒 | **安装更新**：在电视上开始下载并安装最新版（系统安装器会让用户在电视上确认）。先用 check_update 确认有新版本。 |
| `sync_with_phone` | **和手机同步**：立刻和已配对的手机同步一次（播放进度、收藏、追剧、设置）。 |

🔒 = 需要在电视上打开「允许修改配置」。

另外提供资源 `zytv://status`、`zytv://playback`、`zytv://history`、`zytv://settings`，提示词 `watch`（找片并播放）、`whats_on`（电视在播什么）。

## 运行日志

ZYTV 一直在记运行日志（播放器起播耗时 / 卡顿 / 加载失败、网络请求、页面切换、主线程卡顿、内存、MCP 和语音调用……），地址里的口令和 Key 会打码。三种看法：

- 让 AI 助手调用 `get_logs`，例如「看看刚才为什么卡」「最近有没有加载失败」
- Mac 上 `bash tools/tv-logs.sh` 把日志文件拉到工程的 `run-logs/`；`bash tools/tv-logs.sh -f` 实时看
- `adb logcat -s ZYTV`
