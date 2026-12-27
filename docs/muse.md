# Meta Muse 与 Muse Connector 使用指南

[English](muse.en.md) | 简体中文 | [Tiếng Việt](muse.vi.md)

Mika 已原生集成 **Meta Muse**（`muse.ai`），100% 在手机本机直连运行，无需自建服务器、Python 代理或外部浏览器中转。你可以把 Meta Muse 账号（支持多账号 1B 额度轮换池）作为 Mika 的聊天、出图和视频模型，也可以通过 **Meta Muse 自定义连接器** 经 MCP 反向控制手机上的 Mika。

---

## 1. 从 GitHub Releases 安装 Mika

1. 打开本仓库的 [Releases](https://github.com/tody-agent/Mika/releases/latest) 页面。
2. 下载对应架构的 APK（绝大多数现代安卓手机选 `arm64`，不确定则选 `universal`）。
3. 可选：对照发布说明里的 `SHA256SUMS-muse-ondevice.txt` 校验 APK 的 SHA-256。
4. 在安卓 10 及以上手机安装（操作手机 App 推荐安卓 14+）。若遇到 Google Play Protect 或三星「自动拦截」，见[常见问题](faq.md#安装与上手)。

---

## 2. 用 Meta Muse 作为 Mika 的模型（对话、出图、视频）

### 入口位置
- **设置 › 模型 › 服务商 › 用账号登录 › Meta Muse**
- 或在「添加服务商」目录搜索 `muse`（在「全部」「聊天」「出图」「视频」筛选下均可找到）
- 或在 **设置 › 模型 › 图片模型** / **视频模型** 的「能做、还没接」里直接点 **Meta Muse**

### 方式 A：手机内直接登录（WebView 自动抓 Cookie）
1. 在 Meta Muse 面板中点 **登录 muse.ai**。
2. 在内置 WebView 中登录你的 `muse.ai` 账号。
3. 登录完成后，Mika 自动从安卓 `CookieManager` 读取 `hatch_sess` 与 `hatch_native_auth_device`，验证会话并加密保存在手机上。
4. 若要加入多个账号组成轮换池，在 **Meta Muse** 服务商详情页点 **添加账号**（每次打开前 Mika 会自动清理旧的 `muse.ai` WebView Cookie，方便继续登录下一个账号）。

### 方式 B：粘贴 Cookie / JSON（支持批量导入多账号）
1. 在电脑或手机浏览器登录 `https://muse.ai`，打开 DevTools 或 EditThisCookie 导出 Cookie。
2. 复制包含 `hatch_sess` 和 `hatch_native_auth_device` 的任一格式：
   - 原始 `Cookie` 请求头（多账号按行分隔即可批量导入）
   - JSON 对象（`{"hatch_sess": "...", "hatch_native_auth_device": "..."}`）
   - EditThisCookie 导出的 JSON 数组
3. 在 Meta Muse 面板切换至 **粘贴 Cookie / JSON**，粘贴后点 **验证并添加**。

### 支持的模型与能力
| 用途 | 模型 ID | 说明 |
| --- | --- | --- |
| 主模型 / 对话 | `muse-spark-1.3`、`muse-chat` | 通过 Hatch Noise WebSocket 直连流式输出，支持仿真工具调用（`MuseToolBridge`），CVM 账号自动切回 WebView 兜底 |
| 图片生成 | `muse-image-2.0` | 在 **设置 › 模型 › 图片模型** 选择，支持文生图与改图 |
| 视频生成 | `muse-video-2.0` | 在 **设置 › 模型 › 视频模型** 选择，复用同一套账号池 |

### 多账号池轮换与容错
- 账号会话与 API Key 一样加密保存在手机本地。
- 同一段对话固定走同一账号，新对话在可用账号间自动轮换（`MuseAccountPool`）。
- **限流与额度保护**：对话限流自动冷却该账号；视频额度用满只单独冷却视频能力，不影响聊天；会话失效（`401`）会标记为已过期并自动切换至下一个账号。
- 随时可在 **设置 › 模型 › 服务商 › Meta Muse** 查看每个账号状态（冷却中、视频额度已满、已过期）、增删账号或点 **全部重新启用**。

---

## 3. 用 Meta Muse 远程控制手机（Muse Connector / MCP）

你可以把 `muse.ai` 反向连回 Mika，在外也能直接让 Meta Muse 给手机派发任务。

### 第 1 步：在 Mika 打开远程连接
1. 打开 **让 AI 用 Mika**（侧栏最上面一行，或在 **设置** 里）。
2. 打开 **远程连接**：默认 **Tailscale**（免费免服务器，登录并开启一次 Funnel 即可），或使用 **自建网关**。
3. 等顶部状态变为 **远程连接 · 已就绪**。

### 第 2 步：在 `muse.ai` 配置自定义连接器
1. 在 Mika 点 **接一个新的 AI**，滑到底部的 **Meta Muse 自定义连接器** 卡片。
2. 打开 `muse.ai` → **Settings → Connectors → Custom**，粘贴卡片上的 **服务器地址**（`https://….ts.net/mcp` 或 `https://你的域名/mcp`）。
3. 任选一种鉴权方式：
   - **OAuth 2.1 + PKCE S256（推荐）**：复制预注册的 **OAuth Client ID**（`mika-muse`）。弹出 Mika 授权页时，输入卡片上显示的 6 位授权码并点 **允许**。
   - **Bearer 令牌**：复制卡片上的 **Bearer 令牌（Secure store）**，在 Muse 的 Secure store 中保存为 `Authorization: Bearer <令牌>`。
   - **一键配置说明**：点 **Muse 一键配置说明** 右侧的 **复制** 获取完整指引文本。

### 连上后能做什么
连上后，Meta Muse 可调用 Mika 的标准 MCP 工具（`mika_send`、`mika_read`、`mika_file`）给手机派活、查看进度和互传文件。付款、敏感确认和需要亲手处理的步骤仍只在手机上完成。随时可在 **让 AI 用 Mika › 已接入的 AI** 中单独移除授权。

---

## 4. 搭配直接主屏操控与决策模型

- **直接主屏操控（免无线调试，Android 11+）**：打开 **设置 › 手机操作** 并开启 **直接主屏操控（免无线调试）**，也可在手机操作引导页直接点 **仅用无障碍直接操控（免无线调试）**。Mika 会直接通过无障碍（`DirectAccessibilityScreen`）在主屏操作应用，无需 ADB、Shizuku 或电脑；当手机助手不可用且无障碍已开启时，也会自动回落到直接模式。
- **搭配 Meta Muse 与决策模型**：在 **设置 › 模型 › 决策模型**（也支持设置搜索直达）中，可保留 **Meta Muse** 作为主模型、视觉或轻量模型，同时启用超快决策模型（Gemini、OpenRouter 或 NVIDIA NIM）加速常规界面步骤、路线匹配与通知筛选。若未填写 Gemini 密钥但已添加 OpenRouter 或 NVIDIA NIM 密钥，首次打开会自动预选并借用对应密钥。

---

## 5. 常见问题排查

- **提示 `Muse workspace is not assigned (status=unavailable)`**：说明已登录 `muse.ai`，但 Meta 尚未给该账号分配工作区 VM。常见原因有两项：
  1. **地区限制**：Meta Muse 工作区目前仅在部分国家/地区（美国、新加坡、日本、加拿大、澳大利亚）开放分配，请先连接上述地区的 VPN 后再登录或刷新 `muse.ai`。
  2. **首次激活未完成（`/access` → `/thread/new`）**：请在登录 WebView 内完成条款同意、邀请码或年龄验证等步骤，直到出现聊天输入框。新版 Mika 会保持 WebView 打开、自动跳转 `/thread/new`，仅在 `/api/session` 返回 `status=assigned` 后才完成采集（开启 VPN 后可点右上角 **刷新（↻）** 重试）。
- **CVM 账号或首轮响应偏慢**：检测到 Confidential VM 账号时会自动切换至隐藏 WebView 通道（`MuseWebViewFallback`），首次验证建议保持 Mika 在前台。
- **提示会话过期（`401`）**：在服务商详情点 **添加账号** 重新登录，或粘贴新导出的 `muse.ai` Cookie。
- **OAuth 回调被拒**：确认手机端远程连接为 **已就绪**，且 `client_id` 填为 `mika-muse`（Mika 已预放行 `https://muse.ai/api/hatch/oauth/callback` 与 `https://agent.meta.ai/api/hatch/oauth/callback`）。
- **更多文档**：见[模型与登录](models.md)、[电脑连接（MCP）](mcp.md)与[开发文档](dev/account-signin.md)。
