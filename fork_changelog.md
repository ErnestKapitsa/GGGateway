# 分支更新说明（基于 GoldenglowMeow/GGGateway）

本仓库为 [GoldenglowMeow/GGGateway](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2FGoldenglowMeow%2FGGGateway) 的 Android 个人定制分支，面向 **SillyTavern（酒馆）** 等移动端长回复场景，重点增强了 **断线续跑取回、回复型工具调用正文直出、0 额度回放建楼** 与 **云端固定签名打包** 能力。

> **改动范围**：仅涉及 `Android/` 与 `.github/`，**`iOS/` 与上游主分支保持完全一致**，且未改变原有账号调度、WAA 签名、额度统计与官方协议路由行为。

## 与上游主分支的核心区别

| 维度 | 上游主分支 (`GoldenglowMeow/GGGateway`) | 本分支 (`ErnestKapitsa/GGGateway`) |
| --- | --- | --- |
| 客户端断开后行为 | 客户端断连时立即取消 Google 上游请求 | 开启「断线续跑取回」后，后台继续收完上游回复并写入本地缓存 |
| 历史回复取回 | 仅保留调用记录与可选抓包，无专用取回面板 | 新增底部 **「取回」** 标签页，最多保留 10 条，支持锁定、折叠思考、一键复制纯正文 |
| 回复型工具调用（如 `soliumbra_reply`） | 仅按标准 `tool_calls` 原样透传，酒馆侧容易空白 | 新增 **「工具正文直出」** 开关（默认开启），自动解包为标准 `content` 与 `reasoning_content` |
| 断线后重新入楼 | 需手动复制粘贴或重新消耗额度生成 | 新增 **「下次返回」**（0 额度回放），酒馆下次发请求时直接本地秒回并自动建楼 |
| Android 构建与安装 | 仅发布标签触发正式构建 | 新增 `Android Build APK` 自动构建工作流 + 固定调试密钥，后续更新支持直接覆盖安装 |

## 新增功能详情

### 1. 断线续跑与 10 条本地取回缓存
- **上下游解耦**：当酒馆切后台、网络闪断或超长等待超时断开时，本地网关自动将上游流切换至后台协程并维持唤醒锁继续收完，仅在手动停止服务时中止。
- **10 槽位循环缓存**：本地持久化保存最近 10 条回复（含实时生成进度、已完成正文与思考内容），支持单条 **锁定**（避免被新记录顶掉）；若中途上游异常或应用被杀，已收到的半截内容自动保留为 **「部分抢救」**。
- **独立「取回」页面**：顶部提供总开关，卡片直接展示模型、账号、状态与字数，支持一键 **「复制正文」**（纯正文不混思考）；详情页支持全文选择、折叠展开/单独复制思考过程、锁定与删除。

### 2. 回复型工具调用正文直出（`工具正文直出`）
- 针对将正文与思考封装在 `functionCall` 参数中的预设（如 `soliumbra_reply` 的 `game_content` / `think_nya`，以及同类 `*_reply` 回复型工具调用）：
  - **发往酒馆**：在 OpenAI 协议下（流式 SSE 与非流式 JSON 均支持）自动解包为标准 `content` 与 `reasoning_content`，并将 `finish_reason` 转为 `stop`，避免酒馆无法渲染 `tool_calls` 而空白。
  - **写入取回器**：同步提取正文与思考内容，解决取回页显示「正文 0 字」的问题。
  - **安全边界**：普通功能型/检索型工具调用（如 `search`、`lookup` 等）保持原样透传；「取回」页顶部可随时关闭「工具正文直出」。

### 3. 0 额度「下次返回」自动建楼
- 在「取回」页卡片或详情页点击 **「下次返回」**，可将任意已完成缓存设为待发状态（显示 **「待下次返回」** 标签，再次点击可取消）。
- 切回酒馆发起下一次对话/重新生成时，网关会在调用上游前直接拦截，**不发起 Google 请求、不触发签名、不消耗任何额度**，按客户端当前协议与流式/非流式格式秒级返回正文与思考，自动完成建楼。
- 返回一次后自动清除待发状态，并自动跳过旧脚本发出的 `probe=1` / `vprobe=1` 探测请求，避免误触发。
- **按模型隔离匹配**：仅当后续请求的模型名与待发缓存记录的模型一致时才触发回放；其他模型（如酒馆摘要插件使用的副 API 模型）发起请求时会直接放行，不会误吃或清空主剧情的待发状态。

### 4. 云端自动打包与固定调试签名
- 新增 `.github/workflows/android-build-apk.yml`，推送至 `main` 或手动触发即可自动运行 `:gateway:test` 单元测试并产出 `GGGateway-Android-Recovery-APK`（`app-debug.apk`）。
- 调试包应用名为 **GG Gateway Dev**（`com.gggateway.app.dev`），与官方正式版数据完全隔离，可同机共存。
- 内置固定调试密钥 `.github/debug.keystore`，构建时自动复用同一签名，后续版本可直接覆盖安装，保留登录状态、API Key 与取回缓存。

## 主要变更文件

- **新增文件**
  - `Android/gateway/src/main/kotlin/com/gggateway/gateway/RecoveryCacheStore.kt`：10 槽位取回缓存、工具调用正文提取与 0 额度待发状态管理
  - `Android/app/src/main/java/com/gggateway/app/RecoveryScreen.kt`：底部「取回」列表页、详情页、开关与「下次返回」交互
  - `Android/gateway/src/test/kotlin/com/gggateway/gateway/RecoveryCacheTest.kt`：缓存淘汰、持久化抢救、回复型工具解包与 0 额度回放单元测试
  - `.github/workflows/android-build-apk.yml` & `.github/debug.keystore`：云端自动测试打包与固定调试签名
- **修改文件**
  - `Android/gateway/src/main/kotlin/com/gggateway/gateway/LocalGateway.kt`：接入断线后台续跑、0 额度回放拦截与工具正文直出配置传递
  - `Android/gateway/src/main/kotlin/com/gggateway/gateway/ResponseConversion.kt`：支持回复型 `functionCall` 解包为标准 `content` / `reasoning_content`
  - `Android/gateway/src/main/kotlin/com/gggateway/gateway/GatewayState.kt`：新增 `keepOnDisconnect` 与 `unwrapReplyToolCalls` 配置项
  - `Android/app/src/main/java/com/gggateway/app/BridgeApplication.kt`、`MainActivity.kt`、`SettingsScreen.kt`：挂载取回缓存实例、底部导航栏入口与设置项

## 使用与同步上游说明

- **从仓库拉取 APK**：打开 GitHub 仓库的 **Actions → Android Build APK**，点进最新绿勾记录，在底部 **Artifacts** 下载 `GGGateway-Android-Recovery-APK` 解压安装即可。
