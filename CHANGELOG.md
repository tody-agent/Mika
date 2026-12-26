# Changelog

All notable changes to this fork (`tody-agent/Mika`) are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

### Added
- **NVIDIA NIM free-tier provider integration** (`https://integrate.api.nvidia.com/v1`, API keys at `https://build.nvidia.com/settings/api-keys`):
  - Built-in **NVIDIA NIM** preset and vendor directory entry supporting chat, vision, reasoning, and tool-calling models (such as `nvidia/nemotron-3.5-super-vl-120b-a12b`, `moonshotai/kimi-k3.1-pro`, `qwen/qwen4-35b-a3b`, and `z-ai/glm-5.3-flash`) with multi-key rotation on HTTP `429`.
  - Support for `chat_template_kwargs.enable_thinking` in `OpenAiCompatModel` on NVIDIA NIM endpoints (mapped from thinking effort / model reasoning capability, with automatic stripping via `OptionalFields` if a model rejects the field).
  - **NVIDIA NIM Decision Models** preset in **Settings › Model › Advanced settings › Decision model** targeting `https://integrate.api.nvidia.com/v1/systemone` (and recognizing `/v1/decisions` as `SystemOne`), covering `nvidia/nemotron-3.5-decision-8b`, `perplexity-ai/pplx-decider-v1.3`, and future decision models, with automatic API key and key-pool borrowing from an added NVIDIA NIM provider.
  - **Automatic live model discovery**: live `GET /v1/models` parsing for `model_type`, `supports_tools`, `supports_thinking`, and `/v1/decisions` / `/v1/systemone` endpoints; NVIDIA capability enrichment and flagship-first ranking; live decision model selector chips with one-tap Refresh; persistent `decisionOutput` caching across app restarts; refreshed `models.dev` NVIDIA catalog; and cross-provider exact-slug `ModelFacts` fallback.

### Changed
- Updated `README.md`, all translated READMEs in `docs/readme/`, `docs/models.en.md`, `docs/models.md`, and `docs/dev/architecture.md` to document NVIDIA NIM, decision models, and link to `CHANGELOG.md`.

## [0.1.72-security-patched] - 2026-12-25

### Changed
- Security-patched fork build based on upstream Mika `v0.1.72` (`versionCode 73`), published with signed arm64 and universal APKs on `tody-agent/Mika` Releases.
