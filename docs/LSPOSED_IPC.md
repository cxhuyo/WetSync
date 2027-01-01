# LSPosed 状态检测通信协议

> 适用版本：WetSync 3.20.x（libxposed API 102，LSPosed 2.1+）
> 相关源码：`FrameworkStatus.java`、`WetSyncApp.java`、`StatusActivity.java`、`MainHook.java`
> 姊妹文档：[`LSPOSED_STATUS.md`](LSPOSED_STATUS.md)（面向使用的状态说明）——本文讲**通信本身**。

## 0. 一句话结论

模块 App 判断自己「有没有被激活」，只能靠两条通道，没有第三条：

| 通道 | 端点 | 权威性 | 能回答什么 |
|---|---|---|---|
| **A. libxposed service** | 管理器 → 模块 Provider 的 binder | 权威 | 框架是否在线、API 版本、框架版本、**作用域勾了谁**、当前注入了哪些进程、申请作用域 |
| **B. 显式广播探活** | 模块 App ⇄ 宿主进程 | 参考 | 模块代码**是否真的跑在宿主进程里**（注入发生），以及宿主版本 |

A 拿不到时用 B 兜底；两者都不通就显示 `未检测到`。全程不读 `/data/adb/lspd` 下任何文件、不需要 root、不拉起管理器界面。

---

## 1. 进程模型：为什么必须跨进程通信

```
┌──────────────────────────┐        ┌──────────────────────────────┐
│ 模块 App 进程             │        │ 宿主进程 com.oplus.keyboard   │
│ io.github.cxhuyo.wetsync       │        │                              │
│ · StatusActivity         │        │ · MainHook（模块注入的代码）   │
│ · FrameworkStatus        │        │ · 微信输入法同步引擎          │
│ · 无 Xposed 环境          │        │ · 知道「模块被加载了」         │
│ · 不知道是否被启用         │        │ · 拿不到管理器 binder          │
└───────────┬──────────────┘        └──────────────┬───────────────┘
            │                                       │
            │  A. binder（管理器推送）               │  B. 广播 PROBE / PROBE_BACK
            │                                       │
┌───────────▼──────────────┐                        │
│ LSPosed 框架 / 管理器      │                        │
│ · 持有 scope 表            │                        │
│ · 注入宿主、维护 running    │                        │
│   targets                 │                        │
└──────────────────────────┘                        │
            └────────── 注入（fork 时加载模块）────────┘
```

三个进程互相隔离，**uid 不同**，因此：

- 注入侧写文件、模块 App 去读 —— 读不到（`/data/data/com.oplus.keyboard` 与 `/data/data/io.github.cxhuyo.wetsync` 是两个沙箱）；
- `SharedPreferences` / `ContentProvider` 自建共享 —— 同样被沙箱挡住，且需要额外导出组件；
- 模块 App 进程里 `XposedBridge` 之类根本不存在，无法自证注入。

能穿过沙箱的只剩系统提供的 IPC：**binder**（通道 A）与**广播**（通道 B）。

---

## 2. 通道 A：libxposed service

### 2.1 端点定义

依赖 `io.github.libxposed:service:102.0.0`（`implementation`，会打进 APK）。该 AAR 的清单里带一个空壳 Provider：

```xml
<provider
    android:name="io.github.libxposed.service.XposedProvider"
    android:exported="true"
    android:authorities="${applicationId}.XposedService" />
```

合并后本模块的端点为：

| 项 | 值 | 来源 |
|---|---|---|
| Provider authority | `io.github.cxhuyo.wetsync.XposedService` | `${applicationId}` + `AUTHORITY_SUFFIX` |
| 调用方法名 | `SendBinder` | `IXposedService.SEND_BINDER` |
| Bundle key | `binder` | `XposedProvider.call()` |
| Binder 接口描述符 | `io.github.libxposed.service.IXposedService` | `IXposedService.DESCRIPTOR` |

Provider 本身不提供任何数据（`query` / `insert` / `update` / `delete` 全部返回空），**只实现 `call()`**。

### 2.2 握手时序

```
管理器（LSPosed）                         模块 App 进程
      │                                        │
      │ 1. 枚举已启用模块，发现本包声明了        │
      │    <pkg>.XposedService                 │
      │                                        │
      │ 2. ContentResolver.call(               │
      │      uri = content://<pkg>.XposedService│
      │      method = "SendBinder",            │
      │      extras = { binder: IXposedService })│
      │───────────────────────────────────────>│
      │                                        │ 3. XposedProvider.call()
      │                                        │    extras.getBinder("binder")
      │                                        │    → XposedServiceHelper
      │                                        │        .onBinderReceived(binder)
      │                                        │
      │                                        │ 4. IXposedService.Stub.asInterface()
      │                                        │    new XposedService(...)
      │                                        │    binder.linkToDeath(...)
      │                                        │
      │                                        │ 5. listener.onServiceBind(service)
      │<───────────────────────────────────────│    （模块开始查询状态）
      │  6. getApiVersion() / getScope() / ...  │
      │───────────────────────────────────────>│
      │  7. binder 死亡 → onServiceDied()       │
```

关键细节（都在 `XposedServiceHelper` 里，反编译可见）：

- **`mListener` 是单例静态字段，后注册的覆盖先注册的**。所以全进程只允许 `registerListener()` 一次 —— 本模块放在 `WetSyncApp.onCreate()`。
- **binder 可能比监听器先到**：Provider 的 `onCreate()` 早于 `Application.onCreate()`。此时 Helper 把 service 塞进 `mCache`，等 `registerListener()` 时再回放（`onServiceBind`）。所以早注册是优化，不是正确性前提。
- **死亡监听用 `linkToDeath(..., 0)`**：管理器进程退出、或主动回收 binder，都会回调 `onServiceDied`，回调发生在 binder 线程。

### 2.3 AIDL 方法表（API 102 实测编号）

编号来自 `IXposedService$Stub`，稀疏是历史保留位，**不要自己硬编码 `transact()`**，一律走 `XposedService` 包装类：

| 方法 | transact | 最低 API | 返回 | 本模块用途 |
|---|---|---|---|---|
| `getApiVersion()` | 2 | 101 | `int` | 判定框架是否在线 |
| `getFrameworkName()` | 3 | 101 | `String` | 「框架」一行的名称 |
| `getFrameworkVersion()` | 4 | 101 | `String` | 「框架」一行的版本号 |
| `getFrameworkVersionCode()` | 5 | 101 | `long` | 版本号括注 |
| `getFrameworkProperties()` | 6 | 101 | `long`（位掩码） | 未使用 |
| `getScope()` | **11** | 101 | `List<String>` | 判断宿主是否勾选 |
| `requestScope(list, cb)` | 12 | 101 | `void` | 「申请作用域」 |
| `removeScope(list)` | 13 | 101 | `void` | 未使用 |
| `getRunningTargets()` | 14 | **102** | `List<HookedProcess>` | 判断宿主进程是否被注入 |
| `hotReloadModule(...)` | 15 | 102 | `void` | 未使用 |
| `requestRemotePreferences` | 21 | 102 | `Bundle` | 未使用 |
| `updateRemotePreferences` | 22 | 102 | `void` | 未使用 |
| `deleteRemotePreferences` | 23 | 102 | `void` | 未使用 |
| `listRemoteFiles` | 31 | 102 | `String[]` | 未使用 |
| `openRemoteFile` | 32 | 102 | `ParcelFileDescriptor` | 未使用 |
| `deleteRemoteFile` | 33 | 102 | `boolean` | 未使用 |

作用域回调是反向 binder（`IXposedScopeCallback`）：

| 回调 | transact | 参数 |
|---|---|---|
| `onScopeRequestApproved` | 2 | `List<String> approved` |
| `onScopeRequestFailed` | 3 | `String message` |

`XposedService.OnScopeEventListener` 的两个方法都有默认空实现，且回调触发后会把 listener 从静态表里移除 —— **一次申请只回调一次**，重试必须重新发起。

### 2.4 数据格式

`getScope()` 返回本模块被授权的包名列表，例如：

```json
["com.oplus.keyboard"]
```

`getRunningTargets()` 返回 `HookedTarget`，字段与含义：

| 字段 | 类型 | 说明 |
|---|---|---|
| `getProcessName()` | `String` | 进程名，子进程形如 `com.oplus.keyboard:xxx` |
| `getPid()` | `int` | 当前进程号 |
| `getUid()` | `int` | 应用 uid |
| `getState()` | `State` | `UP_TO_DATE` / `STALE` / `RELOADING` / `FAILED` |
| `getLoadedVersionCode()` | `long` | 该进程实际加载的模块版本号 |

本模块只关心「列表里有没有 `com.oplus.keyboard` 或 `com.oplus.keyboard:*`」，不解析 state —— state 用于热重载场景，模块没有这套 UI。

`getFrameworkProperties()` 位掩码（未被使用，列出备查）：`CAP_SYSTEM = 1`、`CAP_REMOTE = 2`、`RT_API_PROTECTION = 4`。

### 2.5 异常语义

| 情况 | 表现 | 本模块处理 |
|---|---|---|
| 远端抛 `RemoteException` | `XposedService.ServiceException`（RuntimeException） | `try/catch` 后保留上一次值 |
| `getRunningTargets()` 在 API 101 上调用 | `UnsupportedOperationException("Requires Xposed service API 102")` | 视为「读不到」，不崩 |
| binder 已死但对象还在 | 任意调用抛 `ServiceException` | 同上，等下一次 `onServiceBind` |
| `getScope()` 返回 null | 理论上不会（`@NonNull`） | 判空，视为未授权 |

因为所有调用都是**同步 binder**，管理器主线程卡住时调用方也会卡住 —— 所以 `FrameworkStatus.refresh()` 一律在后台线程执行。

### 2.6 判定公式

与 LuckyTool 完全一致的「在线」定义：

```java
// FrameworkStatus.alive()
XposedService s = service;
return s != null && apiVersion >= 101;   // apiVersion 来自 getApiVersion()
```

```java
// FrameworkStatus.hostRunning()
List<HookedTarget> targets = s.getRunningTargets();
for (HookedTarget ht : targets) {
    String pn = ht.getProcessName();
    if (pn.equals("com.oplus.keyboard") || pn.startsWith("com.oplus.keyboard:")) return true;
}
```

> 注意 `alive()` 只要求 101，但 `hostRunning()` 依赖 102 的 `getRunningTargets()`。
> 在 101 的框架上，前者为真、后者恒为假，状态会停在 `已授权`（合理降级）。

---

## 3. 通道 B：显式广播探活

### 3.1 报文定义

| 方向 | Action | `setPackage` | Extras |
|---|---|---|---|
| App → 宿主 | `io.github.cxhuyo.wetsync.PROBE` | `com.oplus.keyboard` | `from` = 模块包名（仅调试用） |
| 宿主 → App | `io.github.cxhuyo.wetsync.PROBE_BACK` | `io.github.cxhuyo.wetsync` | `api`、`fw`、`engine`、`host`、`module` |

`PROBE_BACK` 的 extras 都是字符串，缺项留空，页面自己降级：

| key | 示例 | 来源（注入侧） |
|---|---|---|
| `api` | `102` | `XposedBridge.getApiVersion()` |
| `fw` | `LSPosed 2.2.1（7912）` | 框架名 + 版本 + versionCode |
| `engine` | `运行中` / `未启动（缺身份凭证）` | `WtClient.active != null` |
| `host` | `1.9.18.17-mkt（1519017000）` | 宿主 `PackageInfo` |
| `module` | `3.20.6（59）` | `BuildConfig` |

### 3.2 接收端注册

宿主侧（`MainHook.registerConfigReceiver()`）：

```java
IntentFilter f = new IntentFilter();
f.addAction("io.github.cxhuyo.wetsync.PROBE");
// Android 13+ 必须显式声明导出标志，否则收不到跨应用广播
if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
else ctx.registerReceiver(r, f);
```

模块侧（`StatusActivity.registerProbeReceiver()`）注册 `PROBE_BACK`，同样带 `RECEIVER_EXPORTED`。

### 3.3 去抖与判定窗口

```java
// 发送
probeStartedAt = System.currentTimeMillis();
Intent i = new Intent("io.github.cxhuyo.wetsync.PROBE");
i.setPackage("com.oplus.keyboard");
sendBroadcast(i);

// 1.5s 后仍没回包 → 强制重绘一次（让「已注入」及时掉下去）
ui.postDelayed(() -> { if (seq == probeSeq && lastProbeReplyAt < probeStartedAt) render(); }, 1500);
```

- `probeSeq`：每次发送自增，旧定时器看到序号变化直接返回，避免连点时错乱；
- `lastProbeReplyAt`：收到回包的时间戳；
- 页面判定用 **5 秒窗口**：`probeAlive = now - lastProbeReplyAt < 5000`。

发送频率（`ticker`，5 秒一跳）：

| 状态 | `probe()` 频率 | 原因 |
|---|---|---|
| 未连上管理器（`!connected()`） | 每 5 秒 | 唯一的状态来源，必须勤快 |
| 已连上管理器 | 每 15 秒（3 跳一次） | 只用于补充「宿主是否在跑」，避免反复唤醒宿主 |

### 3.4 边界

- **不能唤醒被强行停止的包**：广播没有带 `FLAG_INCLUDE_STOPPED_PACKAGES`，宿主被 `am force-stop` 后收不到 `PROBE`，必须先弹出一次键盘。这也是页面提示「弹出一次键盘」的原因。
- **会拉起宿主进程**：把输入法进程从缓存态叫起来是有成本的（内存、同步引擎初始化），所以连上管理器后降到 15 秒。
- **没有签名校验**：`PROBE_BACK` 是普通广播，同设备任何应用都能伪造一条。它只影响页面上的「已注入」文案，不参与任何授权决策。
- **读不到作用域**：广播只能证明「注入发生了」，作用域必须走通道 A。

---

## 4. 状态合成

`StatusActivity.render()` 的判定顺序（自上而下，先命中先返回）：

| 条件 | 胶囊 | 颜色 | 含义 |
|---|---|---|---|
| `scopeGranted && (hostRunningCache \|\| probeAlive)` | `已激活` | 绿 | 勾了作用域，且宿主进程真的带着模块在跑 |
| `scopeGranted` | `已授权` | 蓝 | 作用域已勾，但键盘进程没起来 |
| `(alive \|\| everBound) && api < 101` | `框架版本过低` | 红 | 连上了管理器，但服务 API 太老 |
| `alive \|\| everBound` | `未授权` | 红 | 框架在线，作用域没勾 |
| `running` | `已注入` | 绿 | 广播证明注入成功，但拿不到 service |
| 其它 | `未检测到` | 红 | 两条通道都没通 |

变量来源：

```java
boolean connected = FrameworkStatus.connected();   // service != null
boolean everBound = FrameworkStatus.everBound();   // 本进程曾经拿到过 binder
boolean alive     = FrameworkStatus.alive();       // service != null && api >= 101
boolean lowApi    = everBound && api > 0 && api < 101;
boolean scoped    = FrameworkStatus.scopeGranted(); // 粘性 + 持久化
boolean running   = hostRunningCache || probeAlive;
```

为什么需要 `everBound`：管理器在授权后会回收 binder，此时 `connected == false`。
若只用 `connected` 判断，页面会从 `已授权` 掉回 `未检测到`，看起来像「授权丢了」。
`everBound` 区分「从没连过」和「连过又断」，前者才提示「在管理器里启用模块」。

---

## 5. 典型时序

### 5.1 冷启动拿到 binder

```
Application.onCreate
  └─ FrameworkStatus.init()
       ├─ 读 SharedPreferences：上次的 scope 结果（粘性）
       └─ XposedServiceHelper.registerListener(...)
            ↑ 若 binder 已在 mCache，立即 onServiceBind
StatusActivity.onResume
  └─ tick() → refreshFramework()（WetSyncFw 线程）→ render()
```

### 5.2 首次自动申请作用域

```java
// 每进程只发一次
if (autoScopeRequested || !connected || scopeGranted) return;
autoScopeRequested = true;
ui.postDelayed(() -> { if (!scopeGranted) requestScope(true); }, 600);
```

600ms 是留给 `refresh()` 读完真实 scope 的窗口，避免「刚打开就发申请」。

### 5.3 申请与「假失败」复核

```
StatusActivity      FrameworkStatus            管理器
     │ requestScope()    │                      │
     │──────────────────>│ requestScope([host]) │
     │                   │─────────────────────>│ 写 scope 表
     │                   │                      │ 推「作用域请求」通知
     │                   │<─────────────────────│ approved(scope)
     │<──────────────────│ scope=true, 持久化    │
     │ toast + render    │                      │
```

实测坑（LSPosed 2.2.1）：**scope 已存在时再申请，管理器仍回 `onScopeRequestFailed`**。
因此失败回调后延时 400ms 复核一次 `getScope()`：

```java
onScopeRequestFailed(msg):
    sleep(400ms)
    if (getScope().contains(host))  -> 视为成功（onApproved）
    else                            -> 真失败（onFailed，toast 带 msg）
```

同时页面在 `scopeGranted == true` 时根本不发请求，只提示「作用域已授权，无需重复申请」。

### 5.4 binder 被回收

```
管理器回收 binder
  └─ onServiceDied(service)         [binder 线程]
       ├─ service = null
       ├─ 保留 apiVersion / framework / scopeGranted（粘性）
       └─ notifyListeners() → 页面重绘
```

---

## 6. 线程模型与生命周期

| 动作 | 线程 | 频率 / 时机 |
|---|---|---|
| `registerListener` | 主线程（Application） | 进程启动一次 |
| `onServiceBind` / `onServiceDied` | binder 线程 | 管理器推送 / 回收时 |
| `refresh()`（6 次 binder 调用） | `WetSyncFw` 线程（每跳新建） | 5 秒 |
| `getRunningTargets()` | 同上 | 5 秒 |
| `sendBroadcast(PROBE)` | 主线程 | 5 秒 / 15 秒 |
| `PROBE_BACK` 接收 | 主线程 | 宿主回包时 |
| `render()` | 主线程 | 状态变化 / 每跳 |
| 作用域请求回调 | binder 线程 → `WetScopeCheck` 线程 | 申请后一次 |

约定：

- **binder 调用不碰主线程**：`refresh()` 是同步 IPC，管理器卡住会连带 ANR；
- **监听器集合是 `CopyOnWriteArraySet`**：回调可能来自 binder 线程，Activity 侧统一 `ui.post()` 再动 View；
- **`onPause` 停表**：`ui.removeCallbacks(ticker)`，`onResume` 重启；
- **`onDestroy` 反注册广播接收器**（否则 Activity 泄漏）。

`onServiceBind` 里直接调 `refresh()` 是个取舍：它跑在 binder 回调线程上，会阻塞该线程一次往返。
好处是拿到 binder 立刻就有数据，页面不用等下一跳。

---

## 7. 失败矩阵

| 现象 | 根因 | 定位 | 处理 |
|---|---|---|---|
| 一直 `未检测到` | 模块未在管理器启用 → 不会推 binder；宿主也没跑 | `logcat -s WetSync` 无 `app_fw_listener_registered` 之后的 bind 日志 | 管理器启用 + 勾作用域 + 弹一次键盘 |
| `未授权`，但管理器里明明勾了 | 读的是旧 scope / 刚改没重载 | `getScope()` 返回值 | 强停宿主，或重新读一次 |
| 授权后跳回 `未检测到` | 旧实现把 `onServiceDied` 当失败清空状态 | — | 现已改为粘性 + 持久化 |
| 点了申请却提示失败 | 管理器对已存在 scope 也回 failed | `event=app_scope_req_failed msg=...` | 400ms 后复核 `getScope()` |
| `已注入` 但读不到作用域 | 管理器没给 binder（未启用 / 被回收） | 广播能回、`getScope` 不可用 | 打开一次管理器，重开本应用 |
| `框架版本过低` | 服务 API < 101 | `getApiVersion()` | 升级 LSPosed 2.1+ |
| 状态卡在 `已授权` | 键盘进程没起来 / 被回收 | `getRunningTargets()` 为空 | 弹出一次键盘 |

---

## 8. 安全模型（这条通道能被谁利用）

| 面 | 暴露情况 | 影响 | 为什么可以接受 |
|---|---|---|---|
| `XposedProvider`（exported） | 任意应用可 `call("SendBinder", {binder})` 塞入**伪造的 service** | 页面会显示伪造的 api / 框架 / scope；`requestScope()` 发到假 binder | 状态仅用于展示；真正的 scope 表只有管理器能改，模块只能「申请」 |
| `PROBE` 广播（exported） | 任意应用可向宿主发 | 触发一次回包，无副作用 | 回包内容只读 |
| `PROBE_BACK` 广播（exported） | 任意应用可伪造「已注入」 | 页面文案错误 | 不参与授权、不改变行为 |
| `getScope` 结果 | 只读 | 泄露「本模块勾了哪个包」 | 该信息在管理器 UI 里本就可见 |

结论：**通道 A/B 都只做「状态展示 + 发起申请」**，不做任何「凭状态放行」的逻辑。
越权写入 scope 的唯一入口是管理器的通知/对话框，模块无法绕过。

---

## 9. 观测与验证

```bash
# 1) 模块侧：监听器是否注册、申请是否发出/失败
adb logcat -s WetSync | grep -E "app_fw_|app_scope_|app_probe_"

# 2) 宿主侧：探活是否收到、是否回包
adb logcat -s WetSync | grep -E "cfg action=.*PROBE|probe_back"

# 3) 管理器是否写了 scope（框架日志，需要 root）
adb shell su -c 'grep wetsync /data/adb/lspd/log/verbose_*.log | tail'

# 4) 模块是否被注入宿主（框架日志）
adb shell su -c 'grep -E "wetsync.*(module_loaded|package_ready)" /data/adb/lspd/log/verbose_*.log | tail'

# 5) 手动探活（不依赖管理器）
adb shell am broadcast -a io.github.cxhuyo.wetsync.PROBE -p com.oplus.keyboard

# 6) Provider 是否真的合并进 APK
adb shell dumpsys package io.github.cxhuyo.wetsync | grep -A3 XposedService
```

日志事件对照：

| 事件 | 含义 |
|---|---|
| `app_fw_listener_registered` | 监听器注册成功（进程启动即应有） |
| `app_fw_listener_fail` | 注册抛异常（依赖缺失 / 类加载失败） |
| `app_scope_req_fail` | `requestScope()` 本身抛异常（binder 已死） |
| `app_scope_req_failed msg=` | 管理器回了 failed，进入 400ms 复核 |
| `app_probe_reg_fail` | 模块侧广播接收器注册失败 |
| `app_probe_send_fail` | `PROBE` 发送失败 |
| `cfg action=...PROBE` | 宿主收到探活 |
| `probe_back` | 宿主已回包 |

---

## 10. 源码索引

| 文件 | 角色 |
|---|---|
| `FrameworkStatus.java` | service 单例、状态缓存/持久化、`requestScope()`、`getRunningTargets()` 解析 |
| `WetSyncApp.java` | `Application.onCreate` 里尽早 `registerListener` |
| `StatusActivity.java` | 状态机渲染、5 秒 tick、广播探活、申请入口 |
| `MainHook.java` | 宿主侧广播接收器与 `PROBE_BACK` 回包 |
| `module.prop` | `minApiVersion=101` / `targetApiVersion=102`，决定管理器是否下发 binder |

参考实现：LuckyTool（`com.luckyzyx.luckytool` 1.x，R8 后 `m72` 状态单例 / `jd0` 监听器 / `f55` 读 scope），
判定同样是 `service != null && getApiVersion() >= 101`，不读 root 文件、不猜管理器包名。

---

## 11. 与旧实现的差异

| 旧做法 | 问题 | 现做法 |
|---|---|---|
| 注入侧写 `state.txt`，App 读 | 跨 uid 沙箱，读不到 | 不落盘 |
| App 用 `startActivity` 拉起管理器 | 管理器包名因 fork 而异、Activity 可能未导出 | `requestScope()` 走 binder，管理器自己发通知 |
| 靠「模块是否安装 / 是否启用」猜状态 | 猜不准，勾了作用域也不知道 | `getScope()` + `getRunningTargets()` 实读 |
| 手动「刷新检测」 | 状态滞后，用户以为坏了 | 5 秒 tick + service 回调自动更新 |
