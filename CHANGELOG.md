# Changelog

All notable changes to this fork (`tody-agent/Mika`) are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [0.1.73-muse-r2] - 2026-12-27

### Fixed
- **Premature Meta Muse WebView capture & `status=unavailable` diagnostics**:
  - Updated `MuseWebViewLoginPage` to keep the login WebView open and interactive until `/api/session?vm_state=live` returns `status=assigned` instead of closing immediately when `hatch_sess` appears; automatically navigates `/` to `/thread/new`, performs one in-WebView `lease-vm` attempt, displays localized geo-gate / onboarding hints across all 15 locales, and syncs rotated cookies back to `CookieManager`.
  - Updated `MuseSessionHttp.bootstrap` to enforce `status == "assigned"` even when `acquireToken = false`, try `confidential` VM leasing when `standard` fails with non-auth errors and WebView fallback is available, skip the 12s wake poll loop when `vm_id` is empty, handle `Max-Age=0` cookie deletions, preserve rotated `Set-Cookie` values across non-401 errors via `onCookiesRotated`, and classify `MuseWorkspaceUnavailableException` (`GeoGated`, `OnboardingPending`, `CapacityUnavailable`) using `/access` and error fields.
  - Updated `MuseAccountScheduler.executeWithFailover` to fail over past unassigned accounts without cooldown and rethrow `MuseWorkspaceUnavailableException` if every account is unassigned; updated `connectMuseAccounts` to deduplicate by non-generic account email label and evict stale sessions.

## [0.1.73-muse-openphone] - 2026-12-27

### Added
- **Direct Accessibility phone control (100% on-device, Android 11+)**: added `DirectAccessibilityScreen` operating directly on `Display.DEFAULT_DISPLAY` via `ScreenAccessibility` without requiring Wireless Debugging, ADB, Shizuku, or a computer. Includes concealed screenshots with 750ms cache, OCR, gestures, `WheelDriver`, `SplashScan`, native IME / `ACTION_SET_TEXT` / clipboard input, `GLOBAL_ACTION_BACK` + `BackAffordance`, IME enter/delete/navigation keys, and automatic fallback in `connectPhone` when the wireless helper is unavailable while Accessibility is active.
- **Direct Accessibility settings & 1-tap setup**: added `directAccessibility` flag in `FeatureFlags`, `DIRECT_MIN_SDK = 30` and `effectiveMinSdk` in `Prerequisites`, toggle row in `PhoneOpsScreen` (`phone-direct-a11y`), 1-tap **Use Accessibility only** button in `PhoneSetupScreen` (`setup-direct-a11y`), and 15-locale string resources.
- **Prominent Decision Model entry & smart borrowed-key preselection**: promoted `DecisionModelSection` onto the main **Settings › Model** screen (outside onboarding, showing live `Off` or active model short name), registered `SettingsModelRoute.Decision` / `Route.DecisionModel` in settings search (`decision_model`), and added `DecisionSettings.initialConfig()` so first-time users with OpenRouter or NVIDIA NIM keys (and no Gemini key) get that preset and borrowed key preselected automatically.

### Fixed
- **App-launching verbs on Mika's own screen**: refined `ConfirmDecision.ownApp` to allow `APP_LEAVE_VERBS` (`LaunchApp`, `OpenLink`, `Share*`, `ShowAlarms`, `AddCalendarEvent`) from Mika's chat screen while still blocking self-targeted launches and in-screen writes on `selfPackage`.
- **Desktop web slider & drag handover (`upstream v0.1.73` / `#1606`)**: merged `FingerMouse` and `TabWebView` so finger drags on desktop-mode web widgets that only listen to mouse events (such as CAPTCHA sliders, sortable lists, and canvas controls) dispatch trusted CDP mouse events while scrollable pages continue scrolling normally.

### Changed
- **Synced upstream `wangzan101/Mika` `v0.1.73` (`versionCode 74`)**: bumped `versionName` to `0.1.73` (`versionCode = 74`) and removed Magic Hour from the built-in MCP connector catalog (`catalog.json`).

## [0.1.72-muse-v3] - 2026-12-26

### Fixed
- **Meta Muse WebView login black screen**: moved on-device `muse.ai` sign-in out of Compose `ModalBottomSheet` into a full-screen `ModelSubPage.MuseLogin` hosted in the main Activity window (`MuseWebViewLoginPage`), with explicit `MATCH_PARENT` layout params, white initial background, synchronous pre-load cookie clearing, clean mobile Chrome User-Agent (without `; wv`), in-place OAuth popup routing (`onCreateWindow`), external scheme blocking (`intent:`, `fb:`), live progress bar, and visible error reporting.

### Added
- Dedicated GitHub usage guides for Meta Muse & Muse Connector in English ([`docs/muse.en.md`](docs/muse.en.md)), Simplified Chinese ([`docs/muse.md`](docs/muse.md)), and Vietnamese ([`docs/muse.vi.md`](docs/muse.vi.md)), linked from `README.md`, all 14 translated READMEs in `docs/readme/`, `docs/README.md`, `docs/README.en.md`, `docs/faq.md`, `docs/faq.en.md`, `docs/computer.md`, and `docs/computer.en.md`.

### Changed
- Updated `README.md` and all translated READMEs in `docs/readme/` to include Meta Muse account sign-in, on-device chat/image/video support, Meta Muse Custom Connector, and links to the Meta Muse usage guide.

## [0.1.72-muse-v2] - 2026-12-26

### Added
- **Meta Muse vendor directory & media onboarding**:
  - Added **Meta Muse** (`Vendors.MUSE_ID = "muse"`, `accountChat = true`) to `Vendors.all` covering Chat, Image (`muse-image-2.0`), and Video (`muse-videos`), searchable by `"muse"` in the Add provider directory and matched by `Vendors.of(ProviderConfig.Kind.Muse)`.
  - Surfaced **Meta Muse** in `UnconnectedVendors` and enabled the **Sign in with an account** shortcut (`OtherWay.SignIn`) under Image and Video filters, routing directly to `MuseSignInSheet`.
- **In-sheet step-by-step guides & complete Meta Muse Custom Connector card**:
  - Added step-by-step instructions for WebView login (`signin_muse_webview_steps`) and manual cookie/JSON import (`signin_muse_paste_steps`) in `MuseSignInSheet`.
  - Expanded the **Meta Muse Custom Connector** card (`connect-way-muse`) in `ConnectAiPages` with inline setup instructions (`connect_muse_steps`), the 6-digit OAuth authorization code + renew button (`connect-muse-code`), and a one-tap **Bearer token (Secure store)** copy row (`connect-muse-bearer`) alongside Server URL, `mika-muse` Client ID, and the one-tap setup prompt.
- **Localization & documentation**:
  - Updated `connect_add_intro` and added 4 localized guide/label keys across all 15 UI locales (`translations.py check`: 5,194 resources).
  - Updated `docs/models.md`, `docs/models.en.md`, `docs/mcp.md`, `docs/mcp.en.md`, `docs/dev/account-signin.md`, and `docs/dev/remote-mcp.md`.

## [0.1.72-muse-ondevice] - 2026-12-26

### Added
- **100% On-Device Serverless Meta Muse integration**:
  - Built-in WebView cookie capture on `https://muse.ai/` (`MuseSignInSheet`) reading HttpOnly `hatch_sess` and `hatch_native_auth_device` directly from Android `CookieManager`, plus manual single/bulk import of Cookie headers, JSON objects, and EditThisCookie arrays (`MuseCookieParser`).
  - Pure-Kotlin RFC 7748 `X25519` + `Noise_XX_25519_AESGCM_SHA256` (`MuseNoise`) and Hatch WebSocket multiplexer (`MuseHatchClient` + `hatch.proto`), with automatic `MuseWebViewFallback` for Confidential VM (`cvm`) accounts.
  - Emulated tool calling and streaming markup filter (`MuseToolBridge`, `MuseStreamingFilter`), supporting `muse-spark-1.3`, `muse-chat`, `muse-image-2.0` (`ImageProtocol.MuseWeb`), and `muse-video-2.0` (`MuseVideos`).
  - Encrypted multi-account 1B-token pool (`MuseAccountPool`, `MuseAccountScheduler`) with conversation affinity, LRU rotation, separate text/video cooldowns, and automatic `401` failover.
- **Bidirectional Meta Muse Custom Connector (MCP)**:
  - Pre-registered `mika-muse` OAuth 2.1 client in `RemoteOAuth` allowing `https://muse.ai/api/hatch/oauth/callback` and `https://agent.meta.ai/api/hatch/oauth/callback` with PKCE S256 and `none` / `client_secret_basic` / `client_secret_post`, plus `ConnectAiPages` connector card.
- **Decision Models v1, 3-tier image profiles, `UltrafastStepper` & 0-LLM `ScreenGraph`** (PR #1):
  - Added `DecisionChain`, `DeskFastDispatch`, `UltrafastStepper`, `GraphNavigator`, `NoticeTriage`, `OutcomeJudge` / `Locator` decision routing, and 3-tier `ImageProfile` compression.
- **NVIDIA NIM free-tier provider integration** (`https://integrate.api.nvidia.com/v1`, API keys at `https://build.nvidia.com/settings/api-keys`):
  - Built-in **NVIDIA NIM** preset and vendor directory entry supporting chat, vision, reasoning, and tool-calling models (such as `nvidia/nemotron-3.5-super-vl-120b-a12b`, `moonshotai/kimi-k3.1-pro`, `qwen/qwen4-35b-a3b`, and `z-ai/glm-5.3-flash`) with multi-key rotation on HTTP `429`.
  - Support for `chat_template_kwargs.enable_thinking` in `OpenAiCompatModel` on NVIDIA NIM endpoints (mapped from thinking effort / model reasoning capability, with automatic stripping via `OptionalFields` if a model rejects the field).
  - **NVIDIA NIM Decision Models** preset in **Settings › Model › Advanced settings › Decision model** targeting `https://integrate.api.nvidia.com/v1/systemone` (and recognizing `/v1/decisions` as `SystemOne`), covering `nvidia/nemotron-3.5-decision-8b`, `perplexity-ai/pplx-decider-v1.3`, and future decision models, with automatic API key and key-pool borrowing from an added NVIDIA NIM provider.
  - **Automatic live model discovery**: live `GET /v1/models` parsing for `model_type`, `supports_tools`, `supports_thinking`, and `/v1/decisions` / `/v1/systemone` endpoints; NVIDIA capability enrichment and flagship-first ranking; live decision model selector chips with one-tap Refresh; persistent `decisionOutput` caching across app restarts; refreshed `models.dev` NVIDIA catalog; and cross-provider exact-slug `ModelFacts` fallback.

## [0.1.72-security-patched] - 2026-12-25

### Changed
- Security-patched fork build based on upstream Mika `v0.1.72` (`versionCode 73`), published with signed arm64 and universal APKs on `tody-agent/Mika` Releases.

[Unreleased]: https://github.com/tody-agent/Mika/compare/v0.1.72-muse-v3...HEAD
[0.1.72-muse-v3]: https://github.com/tody-agent/Mika/releases/tag/v0.1.72-muse-v3
[0.1.72-muse-v2]: https://github.com/tody-agent/Mika/releases/tag/v0.1.72-muse-v2
[0.1.72-muse-ondevice]: https://github.com/tody-agent/Mika/releases/tag/v0.1.72-muse-ondevice
[0.1.72-security-patched]: https://github.com/tody-agent/Mika/releases/tag/v0.1.72-security-patched
