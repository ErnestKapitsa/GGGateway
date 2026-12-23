<p align="center">
  <img src=".github/assets/AppIconRounded.png" alt="GG Gateway" width="96" />
</p>

<h1 align="center">GG Gateway</h1>

<p align="center">
  支持 iOS 与 Android 系统的 Google AI Studio 本地 API 网关
</p>

<p align="center">
  <strong>iOS 17.0+</strong> · <strong>Android 10+</strong> · <a href="LICENSE">GNU AGPL-3.0</a>
</p>

GG Gateway 将手机本机的 Google AI Studio 网页登录态转换为标准的 **OpenAI / Gemini** 接口，支持本机、同局域网以及通过内置 Cloudflare Tunnel 的公网 HTTPS 调用。

---
[查看本分支更新说明](./fork_changelog.md)
## 下载与安装

前往 [GitHub Releases](../../releases)，在对应平台版本的 **Assets** 中下载安装包：

- **iOS**（需 iOS 17.0 及以上）：下载未签名 `.ipa`，使用 SideStore、Sideloadly、AltStore 或其他自签工具安装。
- **Android**（需 Android 10 / API 29 及以上，且系统 WebView 支持基础网页消息能力）：下载已签名 `.apk` 直接安装即可。老旧系统 WebView 行为见下方[兼容说明](#android-webview-兼容说明)。

---

## 快速上手

1. **添加账号**：打开「账号 → 添加账号」，通过「网页登录」完成 Google 登录，或使用「导入 Cookie」粘贴已导出的登录态。
2. **启动服务**：在「概览」页点击启动按钮，等待服务进入「运行中」状态。
3. **复制地址与密钥**：
   - **同机调用**：在「概览」页直接复制 `Base URL`（默认 `http://127.0.0.1:18080`）与 `API Key`。
   - **局域网设备调用**：先在「设置 → 服务与接入」开启「允许局域网访问」，再回到「概览」页复制「局域网地址」与 `API Key`。
   - **公网访问**：在 Cloudflare 后台创建 Tunnel 并将公网域名指向 `http://127.0.0.1:18080`，在「设置 → 服务与接入 → Cloudflare Tunnel」粘贴 Token 或完整 `cloudflared` 安装命令并开启隧道，连接成功后在「概览」页复制「公网地址」与 `API Key`。
4. **配置客户端**：参照下表在客户端填入对应格式的 Base URL 与 API Key，拉取模型列表即可调用。

### 本地接口速查

默认端口为 `18080`（可在「设置」中自定义），鉴权支持 `Authorization: Bearer <API Key>`、`x-api-key: <API Key>`、`x-goog-api-key: <API Key>` 或查询参数 `?key=<API Key>`。

| 协议 | 模型列表 | 对话 / 生成接口 | 常见客户端 Base URL 填法 |
| --- | --- | --- | --- |
| **OpenAI** | `GET /v1/models` | `POST /v1/chat/completions` | `http://<地址>:<端口>/v1` |
| **Gemini 原生** | `GET /v1beta/models` | `POST /v1beta/models/{model}:generateContent`<br>`POST /v1beta/models/{model}:streamGenerateContent` | `http://<地址>:<端口>` |

模型 ID 统一带 `pg-` 前缀（拉取模型列表即可获取）；支持思考等级的模型也可直接在名称后追加 `-minimal` / `-low` / `-medium` / `-high` / `-xhigh` 后缀切换思考等级。

---

## 核心特性

- **双协议兼容**
  - 同时提供 OpenAI Chat Completions 与 Gemini 原生接口，共享同一套本地端口、鉴权与账号调度。
  - 支持流式 / 非流式响应、函数工具调用、图片多模态输入、模型内置 Google 搜索、思考等级控制以及长输出自动续写。
- **双签名模式**
  - **轻量 WAA 桥接（默认）**：仅在极简空壳 WebView 中运行官方 WAA 签名脚本，免加载完整 AI Studio 网页，启动快、内存占用低。
  - **完整网页兼容**：在后台加载完整 AI Studio 网页并挂钩签名，轻量模式出现异常时可在设置中切回兜底。
- **多账号池与自动调度**
  - 支持网页登录与 Cookie 导入（浏览器导出的 JSON 数组、键值对 JSON、原始 HTTP Cookie 请求头，Android 端另支持 Netscape 文件）。
  - 支持粘性调度 / 轮询调度、拖拽调整顺位、模型级与账号级冷却、失败自动重试与自动切号，以及按账号等级自动合并可调度模型目录。
- **每日额度追踪**
  - 按太平洋时间零点周期统计各模型在单账号与全池的调用次数、Token 消耗及剩余次数，支持自定义或通过 JSON 导入导出配额上限。
- **移动端后台保活**
  - **iOS**：支持无声音频、画中画与定位服务三种后台保活方式，默认使用无声音频。
  - **Android**：默认仅基于前台服务维持后台运行，建议在「设置 → 后台运行」配置忽略电池优化与悬浮窗保活。
- **内置 Cloudflare Tunnel 公网隧道**
  - 原生内置 Cloudflare Named Tunnel 客户端，支持直接粘贴 Token 或完整安装命令，可配置 1–4 条连接，支持切网自动重连与流式心跳保活。
  - 默认关闭，开启时强制要求配置 API Key。
- **本地观测与排障**
  - 可记录运行日志、调用记录，以及可选的原始请求与响应报文。

---

## Android WebView 兼容说明

Android 端会根据设备当前系统 WebView 能力自动降级，无需手动配置：

- **支持 `MULTI_PROFILE` 的较新系统 WebView**：各账号使用完全独立的 WebView 存储，支持全部功能（完整网页模式另需 `DOCUMENT_START_SCRIPT`）。
- **缺少 `MULTI_PROFILE` 但支持 `GET_COOKIE_INFO` 的旧版 WebView**：自动使用轻量 WAA 桥接，支持逐个网页登录或导入 Cookie，登录态按账号独立加密保存并支持多账号调度。
- **仅提供普通 `CookieManager` 的更老 WebView**：自动使用轻量 WAA 桥接，支持逐个网页登录（登录完成后从内置浏览器提取 Cookie 存入独立账号存储并清理默认浏览器）或导入 Cookie 参与多账号调度。
- **不支持 `WEB_MESSAGE_LISTENER`**：请先更新系统 WebView；可通过 `adb shell dumpsys webviewupdate` 查看当前生效的 WebView 包名与版本。

---

## 项目结构

```text
.
├── iOS/                 # SwiftUI 原生 iOS 工程（XcodeGen + XCTest）
├── Android/             # Kotlin + Jetpack Compose 原生 Android 工程（gateway + app）
├── shared/              # 双端共享资源（应用图标、完整网页挂钩脚本、默认站点 Key）
├── .github/workflows/   # 双端自动化测试与按标签发布工作流（ios-v* / android-v*）
└── LICENSE              # GNU AGPL-3.0 协议
```

---

## 本地构建

### iOS

环境要求：macOS、Xcode 16+ 与 [XcodeGen](https://github.com/yonaskolb/XcodeGen)。

```sh
cd iOS
xcodegen generate --spec project.yml
```

生成 `GGGateway.xcodeproj` 后即可在 Xcode 中打开运行，或使用命令行构建并打包未签名 `.ipa`：

```sh
xcodebuild \
  -project GGGateway.xcodeproj \
  -scheme GGGateway \
  -configuration Release \
  -sdk iphoneos \
  -destination "generic/platform=iOS" \
  -derivedDataPath build/DerivedData \
  CODE_SIGNING_ALLOWED=NO \
  CODE_SIGNING_REQUIRED=NO \
  CODE_SIGN_IDENTITY="" \
  DEVELOPMENT_TEAM="" \
  build

rm -rf build/Payload build/GGGateway-iOS.ipa
mkdir -p build/Payload
cp -R build/DerivedData/Build/Products/Release-iphoneos/GGGateway.app build/Payload/
(cd build && zip -qry GGGateway-iOS.ipa Payload)
```

- 产物路径：`iOS/build/GGGateway-iOS.ipa`。
- `Debug` 配置使用 `com.gggateway.app.dev`，显示名为 `GG Gateway Dev`，可与正式版 `com.gggateway.app`（`GG Gateway`）同机共存。

### Android

环境要求：JDK 17、Android SDK 36、Build Tools 35.0.0。

```sh
cd Android
./gradlew :gateway:test :app:assembleDebug
```

- `Debug` 产物位于 `Android/app/build/outputs/apk/debug/app-debug.apk`，包名为 `com.gggateway.app.dev`，显示名为 `GG Gateway Dev`，可与正式版 `com.gggateway.app`（`GG Gateway`）同机共存、数据完全隔离。
- 构建正式签名包时，配置 `ANDROID_KEYSTORE_PATH`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD` 四个环境变量后执行 `./gradlew :app:assembleRelease`。

---

## 隐私、安全与声明

- **默认本机运行**：默认仅监听本机回环地址，可选开启局域网访问或自建 Cloudflare Tunnel。未开启隧道时所有流量均不经过第三方服务器，上游请求均直接发往 Google 官方域名。
- **本地安全存储**：账号凭据与 Cookie 使用系统级安全存储加密保存；日志与请求头会自动隐去密钥和 Cookie，原始报文保存默认关闭，所有数据仅留在设备本地。
- **免责声明**：本项目为独立开源工具，与 Google 无任何关联。本项目仅供个人学习、研究与本地开发测试使用，使用前请确保遵守 Google AI Studio 相关服务条款及所在地区的法律法规。

## 开源协议

本项目采用 [GNU Affero General Public License v3.0 (AGPL-3.0)](LICENSE) 开源协议。
