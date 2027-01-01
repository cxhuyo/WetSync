# 更新日志

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循 `主.次.修订`。
完整的逐条开发记录见 [`docs/DEVLOG.md`](docs/DEVLOG.md)。

## [3.20.7] - 2027-01-01

### 变更

- **包名变更为 `io.github.cxhuyo.wetsync`**：为符合 LSPosed 官方模块仓库（Xposed-Modules-Repo）的包名前缀验证规则（`com.*` 前缀要求持有对应域名并配置 TXT 记录），applicationId 从 `com.cxhuyo.wetsync` 迁移到 GitHub 账号命名空间 `io.github.cxhuyo.wetsync`。
- **兼容性提示**：包名变更后无法覆盖安装旧版本，需先卸载旧包再安装本版，并在 LSPosed 中重新勾选模块作用域（`com.oplus.keyboard`）。模块内部设置会随包名重置，需重新配置。
- 模块与注入宿主间的广播 IPC 协议 action 前缀同步迁移（`io.github.cxhuyo.wetsync.PROBE / BIND / STATUS / SETID` 等），两端定义于同一提交，行为不变。
- Java namespace 与代码包路径保持 `com.cxhuyo.wetsync` 不变，仅 applicationId 迁移，零代码结构改动。

## [3.20.6] - 2027-01-01

### 修复

- **词库同步长期「进行中」、新增词拉取不进来**：1.10.24 的全量回灌 30k 条需约 85 秒，ColorOS 在输入法退到后台后通过 cgroup freezer 冻结线程，导入被打断；改为只把本轮新增词条编码成增量 Protobuf（`userDictSyncImport(byte[])` 实机验证为合并语义），导入窗口压缩到毫秒级，不再落入冻结窗口。
- **不可编码词条导致 `xbd_verify lost=1`**：1.10.24 词条以 uint16 native ID 表示字/音，emoji 等映射表外字符无法编码。合并阶段新增 `XiaobuUdProto.canEncode` 前置过滤并计入 `xbd_merge unencodable=N`，避免为不可落地词条反复触发全量导入与静默丢弃。
- 1.9.x 全量 JSON 导入路径保持不变；导入后 `verifyLanded` 与塌库看门狗保留。

### 验证

- 实机：ColorOS / Android 17、小布 1.10.24.17-mkt、微信输入法 4.0.2、LSPosed 2.2.1
- `udsync_ready since=4289`、`wxdict_delta msgId=4290 n=2`、`ud_export_call entries=30163 decoded=30076 skipped=87`、`xbd_merge unencodable=0`、`userdict_sync ok=true`
- 同签名覆盖安装，发布 `release/WetSync-v3.20.6.apk`，SHA-256 `44e8e9976524ec71655a258c222b3859c9a6dd350d82450e35affc6fcf2fe554`

## [3.20.5] - 2027-01-01

### 适配

- **小布 1.10.24 个人词库 Protobuf v2 双向适配**：新增 `XiaobuUdIdMap`（2854 组 字+音节 ↔ native ID 映射）与 `XiaobuUdProto`（PB ↔ 同构 JSON 双向编解码）。`XiaobuPhraseStore` 导出时把 `release/1.1` Protobuf 翻回与 1.9.x 同构的 JSON、同时保留原始 PB 到 `xb_dict_full.pb`；导入时把 JSON 编回 PB 再调 `userDictSyncImport(byte[])`。上层词库增量合并、审计、塌库看门狗、词库管理页全部恢复，行为与 1.9.x 一致；本版移除 3.20.4 格式守卫的安全跳过（`xbd_bad_format_skip` 仅兜底未知新格式）。
- **剪贴板注入路径兼容**：`XiaobuInject.locate` 探测新旧 ClipboardManager 类名（`function.e` / `function.l`）与写入方法；1.10.24 已移除主动 DAO 写入方法，改由宿主 `onPrimaryClipChanged` 监听系统剪贴板自动入库，模块记 `event=xiaobu_locate mode=sys_clip_only` 并干净回退，消除启动异常。
- **移除调试探针**：删除 `io.github.cxhuyo.wetsync.TESTIMP` 广播入口，保留原有 `PROBE` / `BIND` / `STATUS` / `SETID`。

### 验证

- 实机：ColorOS / Android 17、小布 1.10.24.17-mkt、微信输入法 4.0.2、LSPosed 2.2.1
- `group_rsp status=0`、`devs_n n=3`、`phrase_api_ok kernel=true`、`hotwords_sync ok=true`
- `ud_export_call bytes=728141 fmt=proto_v2 entries=30163 decoded=30076 skipped=87`、`xbd_merge`、`userdict_sync ok=true`
- 中文新词 JSON→PB 导入实测条目 `30161 → 30162`、解码 `30074 → 30075`；3.20.5 启动后各类 `*_fail` / `*_err` 归零
- 同签名覆盖安装，身份与同步水位保留；`release/WetSync-v3.20.5.apk`，SHA-256 `9a517c9fb5a328e848b21e4bab1a0644eadf195df5271ad4d6f644ca53040c31`

### 已知限制

- ID 映射表覆盖 2854 个 (字, 音节) 组合；全量导出 30,163 条中 87 条含未知 ID 的词条被跳过，不会回灌污染宿主词库；微信侧新增词若含未收录字/读音亦会被整条跳过而非写入错词。

## [3.20.4] - 2027-01-01

### 适配

- **小布输入法 1.10.24.17-mkt（versionCode 1520024）**：`Kernel.userDictSyncExport` 由 `(String)boolean` 改为 `()byte[]`、`userDictSyncImport` 由 `(String)boolean` 改为 `(byte[])boolean`。`XiaobuPhraseStore` 运行时按签名兼容新旧两套 API，保持 `exportUserDict(path)` / `importUserDict(path)` 调用契约不变，个人词库同步、导入后回读校验、诊断工具全部恢复。
- **模块页兼容标注**：`StatusActivity` 宿主兼容区间扩至 `1519000–1520999`（`1.9.x / 1.10.x`）。

### 核查与限制

- 两版 dex 全量比对：模块引用的 15 个宿主/COUI 类均存在；`Kernel` 9 个使用方法中仅上述 2 个签名变更；剪贴板 Room 表结构、FileProvider 配置与动态资源名一致。
- 1.10.24 导出格式同时由 JSON 改为 Protobuf（`release/1.1`，词条为 native 拼音 ID 序列）。`XiaobuDictSync` 增加格式守卫，遇到非 JSON 导出记 `event=xbd_proto_v2_skip` 并安全跳过合并，避免误解析与词库污染；个人词库备份的导出/原样回灌仍可用，微信词库增量合并需后续独立适配 Protobuf。
- 其余接口、配置、权限、回调与交互流程无需改动。

## [3.20.3] - 2026-12-30

### 修复

- **对齐微信输入法 4.0.2 协议版本**：`WxClient.VER` 3.5.4.57423 → 4.0.2.60201；签名盐与拼接顺序未变，实机 `group_rsp status=0`、设备组 3 台在线。
- **抑制窗丢复制**：3 秒 `RX_SUPPRESS_MS` 内若当前剪贴板是用户新复制（非刚收到的远端内容），退回 `lastSeenClipTs` / `lastLocalText` / `startupPending`，下一轮补发，不再永久吞掉这一次复制。新增 `event=clip_tx_defer` 便于确认。
- **挂起远端文本顶掉本地新复制**：本地 `wx.publish` 成功后清除不同内容的 `pendingText`（`clip_pending_done why=local_tx_newer`）。
- **网络抖动拖死同步线程**：DNS 缓存 5 分钟、仅 IPv4、上次成功 IP 优先、单次最多 3 个候选、连接 6s / 读 15s，全失败清缓存重解析。

### 验证

- ColorOS / Android 17、小布 1.9.25.17-mkt、微信输入法 4.0.2、LSPosed 2.2.1
- `Kb-Version: 4.0.2.60201`、`/api_v2` 200、`group_rsp status=0`、`devs_n n=3`
- 同签名覆盖安装，身份与同步水位文件保留

## [3.20.2] - 2026-12-12

### 变更

- **版本号更新**：`3.20.1 / 54` → `3.20.2 / 55`，实机验证通过后发布。
  本次不改业务代码，仅同步 `app/build.gradle` 与 `META-INF/xposed/module.prop` 的版本字段。

### 验证

- 环境：ColorOS / Android 17、小布 1.9.25.17-mkt、微信输入法 4.0.2、LSPosed 2.2.1
- 模块注入、作用域、设备组（`group_rsp status=0`）、剪贴板收发、个人词库同步均正常

## [3.20.1] - 2026-11-21

### 变更

- **项目定名 WetSync**（曾用名 WtSync / ImeSync），模块包名同步改为 `io.github.cxhuyo.wetsync`。
  宿主私有目录仍沿用 `files/wtsync/`，已入组的设备不需要重新配对。
- **模块主页回到模块自身**：新增 `StatusActivity`（桌面图标 `WetSync`），按 COUI 风格自绘，
  运行在模块进程里，不再往小布输入法里注入状态页。展示状态胶囊、作用域、模块/API/框架版本、
  适配的小布输入法版本。
- **状态检测对齐 LuckyTool**：通过 `XposedServiceHelper` 绑定管理器，按「拿到 service 且
  `getApiVersion() >= 101`」判定框架在线，用 `getScope()` / `getRunningTargets()` 判断作用域与
  注入进程；作用域状态做成粘性，管理器回收 binder 后不会把「已激活」打回「未检测到」。
- **申请作用域只发请求**：`requestScope()` 直接向管理器申请，由它推送「作用域请求」通知，
  不再查询/拉起任何管理器 Activity；首次打开且未授权时自动申请一次。
- 管理器不可用时回退到广播探活（`PROBE` / `PROBE_BACK`），仍能确认模块是否注入宿主。
- 页面不再有「刷新检测」按钮：`onResume` 起 5 秒轮询 + service 回调，状态自动更新。
- 「申请作用域」不再弹对话框：只发请求 + 一条 toast，授权结果由管理器通知承载。
- 移除「同步引擎」一栏：状态卡片只保留模块状态与作用域，引擎内部状态不再暴露。
- 模块主页底部新增固定提示「如何使用：小布输入法 → 输入法设置 → 跨设备同步」。
- 新增技术文档 `docs/LSPOSED_IPC.md`：libxposed service 握手、AIDL 方法与 transaction 编号、
  广播探活报文、状态合成与失败矩阵、安全模型。
- 新增独立「关于」页：模块说明、免费声明、开源声明（`github.com/cxhuyo/WetSync`）、
  赞赏支持、版本尾注；主页新增「关于」入口，
  未读时带红点。
- 首次安装、覆盖更新或重装后首次启动，会自动打开「关于」页（按 `lastUpdateTime` 判定）。
- 修复「授权成功却提示失败」：管理器在作用域已存在时也会回调 `onScopeRequestFailed`，
  现在失败回调后 400ms 重新读一次 `getScope()`，以真实作用域为准；已授权时直接跳过请求。

### 文档

- 新增 [`docs/LSPOSED_STATUS.md`](docs/LSPOSED_STATUS.md)：libxposed service 原理、
  LuckyTool 检测方式的反编译结论、本模块状态机与作用域申请时序、验证命令。

### 移除

- 移除宿主内的「模块状态」二级页（`ModuleStatusPage`）及其入口。

## [3.18.8] - 2026-11-16

### 修复

- **PC 复制图片整条丢失**：接收分支只覆盖 `type=1/3/6`，`type=2/4`（COS 直链的纯文本形态）
  掉出整条判断链，既不写剪贴板也不推进水位。新增 `cosRefToJson()` 把直链收敛成 `type=6` 的
  JSON 形态，复用既有的下载、AES-128-CTR 解密与 `toJpeg` 逻辑。
- 连带修复：图片被丢弃时 `lastRxAt` 未置位，3 秒 RX 抑制窗失效，会让手机在收到图片后
  立刻把上一段旧文本重新发布出去，顶掉 PC 刚复制的图片。

### 新增

- `clip_ref_raw`：打印 `type=2/4` 的完整载荷（前 700 字），用于确认分隔符与字段顺序。
- `clip_write_text ok`：记录写剪贴板成功（此前成功时无任何日志）。
- `clip_stamp_only … desc=<label>/self|ext`：内容未变、仅时间戳变化时记录来源归属。

## [3.18.7] - 2026-11-16

### 修复

- **面板历史重复堆积**：`recordText()` 用原始文本做去重、却写入截断到 64 KiB 的内容，
  两者永不相等，导致每轮心跳都插一行。改为**先截断、后去重**。
- **A→B→A 回声循环**：接收侧仅在「真的写了剪贴板」时才打 `rxEchoHash` 标记，
  剪贴板里已有同一段（不写）时不打标，下一轮会被判定为本地复制发回对端。改为无条件打标。

### 新增

- 诊断命令 `clipdb|dedup`：清理同文本重复行，执行前后打印行数变化。

## [3.18.6] - 2026-11-10

### 修复

- **息屏同步后「面板里没有这一条」**：宿主在剪贴板写入被拒时自己也读不到，`OnPrimaryClipChangedListener`
  不会入库。模块改为在写失败时直接按宿主表结构补录一行（`tab_clipboard_data`）。

## [3.18.4] - 2026-11-10

### 新增

- 维护命令 `clipdb|stat` / `clipdb|trim|<n>` / `clipdb|clear`：宿主不会自己裁剪剪贴板历史，
  实测面板计数已到 `1029/500`。支持裁到指定条数，执行前后打印行数与词条数变化。

## [3.18.3] - 2026-11-10

### 修复

- 文本接收侧新增**待写队列**（`clip_pending.txt`）：写入被拒时不再永久丢失，键盘亮起即补写。
- 新增 `clip_lastrx.txt`：剪贴板被系统或 `com.oplus.linker` 清空后，键盘亮起时补回最近一条。
- `applied=false` 明确为「读回被拒」，不再当作写失败的唯一判据。

## [3.18.0] - 2026-11-10

### 变更

- 采用方案 B：键盘亮起时评估并补发最后一条；内容未变则不回写剪贴板（避免刷新时间戳自激）。
- 新增 `imeCatchup` 一次性标记与 `flushLock` 唤醒机制，键盘亮起时立刻跑一轮，省掉最多 2 秒延迟。

## [3.17.1] - 2026-11-10

### 修复

- 定位「输入法没被唤醒时复制的内容不同步」的根因：ColorOS 在键盘收起后把宿主线进程放进
  `cgroup.freeze`，线程完全停摆。改为由 `onWindowShown` 驱动补发与补写。

## [3.16.1] - 2026-11-08

### 修复

- 「IME 没运行时复制的没同步、再复制同样内容也发不出去」：去掉发送侧的 10 分钟内容指纹拦截，
  指纹只用于接收侧防重复写。

## [3.15.2] - 2026-11-08

### 修复

- 剪贴板回环与重复同步：补齐 `SELF_ECHO_MS` / `RX_SUPPRESS_MS` 两级去抖，修正 `lastHash` 推进时机。

## [3.14.6] - 2026-10-28

### 修复

- 增量游标被写成 `1` 导致词库「大面积消失」，改为仅在成功解析后推进 `msgId`。

## [3.14.4] - 2026-10-28

### 新增

- 个人词库扩容至 14,828 条，新增「塌库自愈」看门狗：导入后行数异常下降则自动回滚快照。

## [3.13.5] - 2026-10-28

### 变更

- 清理历史坏记录；确认「本机微信输入法全量词库」不可得（`ApplyCosTokenReqV2` 未定位）。

## [3.11.0] - 2026-10-27

### 变更

- 图片落地策略定稿：统一走 MediaStore 的 `content://` URI 写入系统剪贴板，
  放弃在宿主面板里渲染缩略图（该版本宿主无图片渲染能力）。

## [3.2.0] - 2026-10-27

### 新增

- PC → 手机图片真正打通：COS 下载 + AES-128-CTR（key 复用为 IV）解密 + `BitmapFactory` 归一化。

## [3.0.0] - 2026-10-27

### 变更

- 需求收敛：只做「PC 复制图片 → 手机粘贴进微信」，砍掉面板内图片展示等不可达目标。

## [2.0.0] - 2026-10-26

### 新增

- 剪贴板图片支持（`type=3` 内联 jpeg），MediaStore 托管 + `FLAG_GRANT_READ_URI_PERMISSION`。

## [1.0.0] - 2026-10-22

### 新增

- 首个可用版本：ECDH 握手、设备组关联（cmd30/31/32）、剪贴板文本双向同步（cmd34/36）。
