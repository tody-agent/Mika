# Meta Muse & Muse Connector Guide

English | [简体中文](muse.md) | [Tiếng Việt](muse.vi.md)

Mika integrates **Meta Muse** (`muse.ai`) 100% on-device and serverless — no VPS, Python backend, or external browser proxy is needed. You can use Meta Muse accounts (including multi-account 1B-token pools) as Mika's chat, image, and video models, and connect **Meta Muse Custom Connector** back to your phone over MCP to control Mika remotely.

---

## 1. Install Mika from GitHub Releases

1. Open [Releases](https://github.com/tody-agent/Mika/releases/latest) on GitHub.
2. Download the APK for your phone (most modern Android phones use `arm64`; use `universal` if unsure).
3. Optional: verify the APK SHA-256 digest against `SHA256SUMS-muse-ondevice.txt` listed in the release notes.
4. Install the APK on your Android 10+ phone (Android 14+ recommended for background app control). If Google Play Protect or Samsung Auto Blocker blocks sideloading, see the [FAQ](faq.en.md#installing-and-getting-started).

---

## 2. Use Meta Muse as Mika's Model (Chat, Images & Video)

### Entry points in Mika
- **Settings › Model › Providers › Sign in with an account › Meta Muse**
- Or search `muse` in the **Add provider** directory (available under **All**, **Chat**, **Images**, and **Video** filters)
- Or tap **Meta Muse** under the unconnected suggestions on **Settings › Model › Image model** / **Video model**

### Method A: Sign in directly on your phone (WebView auto-capture)
1. Tap **Sign in on muse.ai** inside the Meta Muse sheet.
2. Sign in to `muse.ai` in the embedded WebView.
3. Once login finishes, Mika automatically reads the `hatch_sess` and `hatch_native_auth_device` cookies from Android's `CookieManager`, validates the session, and saves the encrypted account on your phone.
4. To add more accounts to your rotation pool, open the **Meta Muse** provider detail page and tap **Add account** (Mika clears `muse.ai` WebView cookies before each new sign-in so you can log into another account cleanly).

### Method B: Paste cookies / JSON (bulk multi-account import)
1. Sign in at `https://muse.ai` in a desktop or mobile browser and open DevTools or EditThisCookie.
2. Copy one of the supported formats containing `hatch_sess` and `hatch_native_auth_device`:
   - Raw `Cookie` header string (one account per line for bulk import)
   - JSON object (`{"hatch_sess": "...", "hatch_native_auth_device": "..."}`)
   - EditThisCookie JSON array export
3. In Mika's Meta Muse sheet, switch to **Paste cookies / JSON**, paste one or more accounts, and tap **Verify & add**.

### Models & capabilities
| Role | Model ID | Notes |
| --- | --- | --- |
| Main / Chat | `muse-spark-1.3`, `muse-chat` | Streams over Hatch Noise WebSocket with emulated tool calling (`MuseToolBridge`) and automatic WebView fallback for CVM accounts |
| Image generation | `muse-image-2.0` | Pick under **Settings › Model › Image model**; supports text-to-image and image editing |
| Video generation | `muse-video-2.0` | Pick under **Settings › Model › Video model**; uses the same account pool |

### Multi-account pool rotation & failover
- Accounts are stored encrypted on-device in the same keystore-backed credential store as API keys.
- Conversations stay sticky to one account; new conversations rotate across healthy accounts (`MuseAccountPool`).
- **Rate limits & quotas**: text rate limits cool an account down automatically; video quota limits cool video generation down independently without blocking chat; expired sessions (`401`) are flagged so Mika fails over to the next account.
- Open **Settings › Model › Providers › Meta Muse** at any time to check per-account status (`Cooldown`, `Video limit`, `Expired`), add or remove accounts, or tap **Reactivate all**.

---

## 3. Control Your Phone from Meta Muse (Muse Connector / MCP)

You can connect `muse.ai` back to Mika so Meta Muse can delegate tasks to your Android phone from anywhere.

### Step 1: Turn on Remote connection in Mika
1. Open **Use from other AIs** (top of the sidebar or in **Settings**).
2. Turn on **Remote connection** using **Tailscale** (free, no server needed — sign in and enable Funnel once) or your own **Self-hosted gateway**.
3. Wait until the top card shows **Remote connection · Ready**.

### Step 2: Connect in `muse.ai`
1. In Mika, tap **Connect a new AI** and scroll to **Meta Muse Custom Connector**.
2. On `muse.ai`, open **Settings → Connectors → Custom** and paste the **Server URL** (`https://….ts.net/mcp` or `https://your-domain/mcp`).
3. Choose one authentication method:
   - **OAuth 2.1 + PKCE S256 (recommended)**: copy the pre-registered **OAuth Client ID** (`mika-muse`). When Mika's authorization page opens, enter the 6-digit code shown on the **Meta Muse Custom Connector** card and tap **Allow**.
   - **Bearer token**: copy **Bearer token (Secure store)** from the card and save it in Muse's Secure store as `Authorization: Bearer <token>`.
   - **One-tap prompt**: tap **Copy** on **One-tap Muse setup** to copy ready-made setup instructions.

### What Meta Muse can do via MCP
Once connected, Meta Muse gets Mika's standard MCP tools (`mika_send`, `mika_read`, `mika_file`) to send instructions, follow task progress, and exchange files. Payments, sensitive confirmations, and steps handed over to you still stay on the phone. You can revoke access anytime under **Use from other AIs › Connected AIs**.

---

## 4. Pair with Direct Accessibility Mode & Decision Model

- **Direct accessibility mode (no wireless debugging, Android 11+)**: open **Settings › Phone control** and turn on **Direct accessibility mode (no wireless debugging)** — or tap **Use Accessibility only (no wireless debugging)** right in the phone setup flow. Mika operates apps directly on the main screen via Accessibility (`DirectAccessibilityScreen`) with no ADB, Shizuku, or computer required. If the wireless helper is unavailable while Accessibility is active, Mika also falls back automatically to direct mode.
- **Pairing Meta Muse with a Decision model**: open **Settings › Model › Decision model** directly (also indexed in Settings search). Keep **Meta Muse** as your Main, Vision, or Light model and enable a fast Decision model (Gemini, OpenRouter, or NVIDIA NIM) to accelerate routine UI steps, route matching, and notice triage. When no Gemini key is stored yet, Mika automatically preselects OpenRouter or NVIDIA NIM and borrows its stored API key on first open.

---

## 5. Troubleshooting

- **`Muse workspace is not assigned (status=unavailable)`**: sign-in succeeded on `muse.ai`, but Meta has not assigned a workspace VM to the account yet. Two common causes:
  1. **Region geo-gate**: Meta Muse workspace provisioning is limited to supported countries (US, Singapore, Japan, Canada, Australia). Connect a VPN to one of those regions before signing in or refreshing `muse.ai`.
  2. **Unfinished first-time activation (`/access` → `/thread/new`)**: complete any Terms, invite code, or age-verification prompt inside the WebView until the chat composer opens. Mika now keeps the WebView open, navigates to `/thread/new`, and only completes capture once `/api/session` returns `status=assigned` (tap **Refresh (↻)** after enabling VPN).
- **CVM account message or slow first turn**: Confidential VM accounts automatically fall back to Mika's hidden WebView transport (`MuseWebViewFallback`). Keep Mika in the foreground for the first verification if needed.
- **Session expired (`401`)**: Sign in again via **Add account** or paste fresh cookies from `muse.ai`.
- **OAuth callback rejected**: Confirm Remote connection is **Ready** and that `client_id` is `mika-muse` (Mika pre-registers `https://muse.ai/api/hatch/oauth/callback` and `https://agent.meta.ai/api/hatch/oauth/callback`).
- **More details**: see [Models and sign-in](models.en.md), [Computer access (MCP)](mcp.en.md), and the [developer notes](dev/account-signin.md).
