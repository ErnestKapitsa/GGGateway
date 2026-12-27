# 分支更新说明（基于 GoldenglowMeow/GGGateway）

本仓库为 `GoldenglowMeow/GGGateway` 的个人定制分支（包含 **Android 端** 与 **Windows PC 网页版**），面向 **SillyTavern（酒馆）** 等长回复场景，重点增强了 **断线续跑取回、回复型工具调用正文直出、0 额度回放建楼、Windows 桌面独立运行与控制台增强**，以及 **云端固定签名自动打包** 能力。

> **改动范围**：仅涉及 `Android/`（含新增的 `:desktop` PC 网页版模块）与 `.github/`，**`iOS/` 与上游主分支保持完全一致**，且未改变原有账号调度、WAA 签名、额度统计与官方协议路由行为。

## 与上游主分支的核心区别

| 维度 | 上游主分支 (`GoldenglowMeow/GGGateway`) | 本分支 (`ErnestKapitsa/GGGateway`) |
| --- | --- | --- |
| 运行平台 | Android / iOS | 新增 **Windows PC 网页版**（免装 Java 便携包，内置网页控制台 + Chrome CDP 签名保活） |
| 客户端断开后行为 | 客户端断连时立即取消 Google 上游请求 | 开启「断线续跑取回」后，后台继续收完上游回复并写入本地缓存 |
| 历史回复取回 | 仅保留调用记录与可选抓包，无专用取回面板 | 新增 **「取回」** 面板，支持时间戳、默认折叠正文/思考（点「阅读」展开）、锁定、一键复制纯正文与自定义保留策略 |
| 回复型工具调用（如 `soliumbra_reply`） | 仅按标准 `tool_calls` 原样透传，酒馆侧容易空白 | 新增 **「工具正文直出」** 开关（默认开启），自动解包为标准 `content` 与 `reasoning_content` |
| 断线后重新入楼 | 需手动复制粘贴或重新消耗额度生成 | 新增 **「下次返回」**（0 额度回放），按模型匹配，酒馆下次发请求时直接本地秒回并自动建楼 |
| 云端构建与安装 | 仅发布标签触发正式构建 | 新增 `Android Build APK`（固定调试签名，可覆盖安装）与 `Windows Build PC Web Edition` 自动构建工作流 |

## 新增功能详情

### 1. 断线续跑与可自定义本地取回缓存
- **上下游解耦**：当酒馆切后台、网络闪断或超长等待超时断开时，本地网关自动将上游流切换至后台协程继续收完，仅在手动停止服务时中止。
- **自定义保留策略**：支持自定义 **保留条数**（1–200，默认 10）、**容量上限**（1–1024 MB，默认 50 MB）与 **保留时长**（1–8760 小时，默认 168 小时）；淘汰时优先清理过期与最旧的未锁定记录，保护已锁定条目；异常中断时自动保留为 **「部分抢救」**。
- **独立「取回」页面**：顶部提供总开关与保留策略配置，记录卡片显示模型、账号、精确时间戳、状态与字数；PC 网页版默认折叠正文与思考过程，点击 **「阅读 / 收起」** 按需展开（轮询刷新时保留展开状态），支持一键复制纯正文、单独复制思考、锁定与删除。

### 2. 回复型工具调用正文直出（`工具正文直出`）
- 针对将正文与思考封装在 `functionCall` 参数中的预设（如 `soliumbra_reply` 的 `game_content` / `think_nya`，以及同类 `*_reply` 回复型工具调用）：
  - **发往酒馆**：在 OpenAI 协议下（流式 SSE 与非流式 JSON 均支持）自动解包为标准 `content` 与 `reasoning_content`，并将 `finish_reason` 转为 `stop`，避免酒馆无法渲染 `tool_calls` 而空白。
  - **写入取回器**：同步提取正文与思考内容，解决取回页显示「正文 0 字」的问题。
  - **安全边界**：普通功能型/检索型工具调用（如 `search`、`lookup` 等）保持原样透传；可随时关闭「工具正文直出」。

### 3. 0 额度「下次返回」自动建楼
- 在「取回」页点击 **「下次返回」**，可将任意已完成缓存设为待发状态（显示 **「待下次返回」** 标签，再次点击可取消）。
- 切回酒馆发起下一次对话/重新生成时，网关会在调用上游前直接拦截，**不发起 Google 请求、不触发签名、不消耗任何额度**，按客户端当前协议与流式/非流式格式秒级返回正文与思考，自动完成建楼。
- 返回一次后自动清除待发状态，并自动跳过旧脚本发出的 `probe=1` / `vprobe=1` 探测请求，避免误触发。
- **按模型隔离匹配**：仅当后续请求的模型名与待发缓存记录的模型一致时才触发回放；其他模型（如酒馆摘要插件使用的副 API 模型）发起请求时会直接放行，不会误吃或清空主剧情的待发状态。

### 4. Windows PC 网页版（`Android/desktop`）
- **独立桌面运行与 Chrome CDP 签名**：复用共享 `:gateway` 核心，通过本机 Chrome CDP 完成账号登录、Cookie 导入与 20 分钟定时保活；提供内置网页控制台（默认 `127.0.0.1:18081`），开启允许局域网访问后同步监听 `0.0.0.0`。
- **低风险按需静默续期**：平时仅走轻量 HTTP 保活，不主动拉起浏览器；仅在明确遇到短效 Cookie 过期（`AuthRequired / NotSignedIn`，且非二次验证/地区封锁）时，先对 `aistudio.google.com` 做匿名无 Cookie 前置连通性探测（拦截断网、`/sorry/` 人机验证、地区受限），通过后才按 **单账号 15 分钟冷却 + 全局串行锁** 启动 `--headless=new` 原 Profile 刷新并校验核心鉴权 Cookie 后回写，失败即熔断并确保进程退出不锁目录。
- **启停状态清晰化与地址栏重构**：顶部与概览页拆分明确的「启动网关 / 停止网关」按钮与状态徽章；地址栏按 **本机回环 / 局域网 / 移动热点 / 公网隧道** 独立分组展示并支持一键复制，自动过滤 VMware、Hyper-V、WSL、Docker、Tailscale、Clash/mihomo/sing-box TUN 等虚拟网卡，同时保留 Windows 移动热点地址。
- **「请求与响应」抓包与导出**：支持网页端直接开关抓包与配置保留时长/容量上限，提供分类与关键词搜索、多轮上游请求切换查看，以及整条 JSON / 客户端请求 / 上游原始请求与响应 / 合并响应分项导出下载。
- **Cloudflare Tunnel（CF 隧道）**：复刻安卓端内置纯 JVM 隧道能力，支持粘贴原始 Token 或整段 `cloudflared service install ...` 命令、自动补齐 API Key、配置连接数与保活选项、手动重连，并在概览页直接展示公网 HTTPS 接入地址。
- **局域网 PC 遥控模式（Android 端内置）**：PC 端新增 UDP `18082` 自动发现应答服务，网页控制台支持 `?remote=1` 精简顶栏与原生剪贴板桥接；Android 端概览页新增「PC 遥控模式」入口，激活后切换专属青绿色遥控顶栏并隐藏手机本机内容，自动搜索局域网电脑（支持记住上次 IP 与手动输入），全屏内嵌 PC 控制台实时同步操作。
- **分发与新手友好适配**：PC 启动脚本与构建默认开启 `-Djava.net.useSystemProxies=true`（兼容仅开系统代理未开 TUN 模式）与 `chcp 65001` 防乱码，支持通过 Windows 注册表自动识别非默认目录的 Chrome / Edge 并动态显示浏览器名称，端口被占用时给出清晰中文提示；便携包内附带 `放行局域网防火墙(右键管理员运行).bat` 一键放行脚本。

### 5. 云端自动打包与固定调试签名
- **Android 自动打包**：`.github/workflows/android-build-apk.yml` 推送至 `main` 或手动触发即可运行 `:gateway:test` 并产出 `GGGateway-Android-Recovery-APK`（`app-debug.apk`）。调试包应用名为 **GG Gateway Dev**（`com.gggateway.app.dev`），与官方正式版数据隔离；内置固定调试密钥 `.github/debug.keystore`，签名保持不变，后续版本可直接覆盖安装并保留登录状态、API Key 与取回缓存。
- **Windows 自动打包**：`.github/workflows/windows-build-desktop.yml` 自动运行 `:gateway:test`、`:desktop:test` 与 `:desktop:installDist`，并通过 `jlink` 打包精简 JRE 与 `启动GGGateway.bat`，产出免装 Java 的便携包 `GGGateway-PC-Web-Windows`。

## 主要变更文件

- **新增文件**
  - `Android/gateway/src/main/kotlin/com/gggateway/gateway/RecoveryCacheStore.kt`：可配置保留策略的取回缓存、工具调用正文提取与 0 额度待发状态管理
  - `Android/app/src/main/java/com/gggateway/app/RecoveryScreen.kt`：Android 底部「取回」列表页、详情页、开关与「下次返回」交互
  - `Android/desktop/`：Windows PC 网页版完整模块（`Main.kt`、`WebConsoleServer.kt`、`DesktopChromeSigner.kt`、`DesktopPreferencesStore.kt`、`resources/web/index.html` 及单元测试）
  - `Android/gateway/src/test/kotlin/com/gggateway/gateway/RecoveryCacheTest.kt`：缓存淘汰、持久化抢救、回复型工具解包与 0 额度回放单元测试
  - `.github/workflows/android-build-apk.yml`、`.github/workflows/windows-build-desktop.yml` & `.github/debug.keystore`：Android 与 Windows 双端云端自动测试打包与固定调试签名
- **修改文件**
  - `Android/gateway/src/main/kotlin/com/gggateway/gateway/LocalGateway.kt`：接入断线后台续跑、0 额度回放拦截与工具正文直出配置传递
  - `Android/gateway/src/main/kotlin/com/gggateway/gateway/ResponseConversion.kt`：支持回复型 `functionCall` 解包为标准 `content` / `reasoning_content`
  - `Android/gateway/src/main/kotlin/com/gggateway/gateway/GatewayState.kt`：新增 `keepOnDisconnect`、`unwrapReplyToolCalls` 及取回保留策略配置项（`recoveryMaxSlots` / `recoveryLimitMB` / `recoveryRetentionHours`）
  - `Android/app/src/main/java/com/gggateway/app/BridgeApplication.kt`、`MainActivity.kt`、`SettingsScreen.kt`：挂载取回缓存实例、底部导航栏入口与设置项

## 使用与拉取构建产物

- **Android APK**：打开 GitHub 仓库的 **Actions → Android Build APK**，点进最新绿勾记录，在底部 **Artifacts** 下载 `GGGateway-Android-Recovery-APK` 解压覆盖安装即可。
- **Windows PC 网页版**：打开 GitHub 仓库的 **Actions → Windows Build PC Web Edition**，点进最新绿勾记录，在底部 **Artifacts** 下载 `GGGateway-PC-Web-Windows`，解压后双击 `启动GGGateway.bat` 即可运行。
