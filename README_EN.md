# Heimao AI

An Android AI chat client based on [RikkaHub](https://github.com/rikkahub/rikkahub), with portable workspaces, local Python, history search and prompt-cache diagnostics. This fork is maintained independently under [AGPL-3.0](LICENSE). See [UPSTREAM.md](UPSTREAM.md) for provenance and changes.

[简体中文](README.md) · **English** · [繁體中文](README_ZH_TW.md)

## Download and setup

Use [this repository's Releases](https://github.com/ani13-teach/heimao-AI/releases). `nightly` is a development prerelease. Requires Android 8.0 or newer; arm64-v8a and x86_64 are supported.

1. Install the APK and configure your provider endpoint and API key.
2. Add a model, assign it to an assistant and test chat.
3. Enable memory, search, MCP and workspace tools as needed. Tool use requires model support.

The release application ID remains `me.rerere.rikkahub`. Back up and check signing compatibility before upgrading from upstream or another fork; do not uninstall an existing app just to bypass a signature mismatch.

## Features

- OpenAI-, Google- and Anthropic-type providers with custom models, headers and request bodies.
- Streaming, message branches, multimodal attachments, Markdown, math, tables and Mermaid.
- Independent assistants, prompt templates, Mode Injection, MCP and web search.
- Image generation and editing in chat, enabled by default per assistant under Assistant settings → Local Tools → Chat images. Disabling removes image tools and instructions from subsequent chat requests; the standalone image page remains available.
- Memory, permanent conversation numbers, history search and multi-conversation summaries.
- Automatic context compression and retrieval of saved originals without deleting chat records.
- Bounded built-in commands, local Python, workspace files and independent HOME; no Linux installation required. The file browser searches names in the current directory and all subdirectories and shows each match's location.
- Native Code Mode uses JavaScript to call the current assistant's MCP, search and workspace tools, filter or aggregate results locally, and send only script output to the model. The default catalog contains brief tool purposes; full parameters and examples are retrieved on demand. Small definitions for directory listing, file reading and capability lookup remain available in advance. Operation details are saved with the chat.
- Prompt-cache controls, usage diagnostics, full workspace backups.
- Device-local token statistics filtered by provider, model and date, with prominent cache hit rate and total tokens. Providers are ranked by token usage in the selected date range and can be searched; expandable details retain cache hit rate when collapsed and show input/output/cached tokens and average time to first response. Statistics start after enabling this feature, survive chat/log deletion, and stay on the device; first-response timing covers streaming requests only.
- Independently selectable error, cache and reasoning logs with diagnostic export. Error logging alone includes redacted response diagnostics when Code Mode cannot parse an MCP result, with bounded previews and truncation markers.

The default runtime does not provide full Bash or apt. The old Web UI, ASR/TTS, Lorebook and character-card import have been removed.

## Build

Requires JDK 21, Android SDK 37, NDK 28.2.13676358, CMake 3.22.1 and Python 3.13. Use the Gradle Wrapper; Python is integrated through Chaquopy.

~~~sh
git clone --recurse-submodules https://github.com/ani13-teach/heimao-AI.git
cd heimao-AI
~~~

Set your SDK path in the ignored `local.properties` and provide your own `app/google-services.json` for a complete APK build.

~~~sh
./gradlew :app:assembleDebug
~~~

Use `.\gradlew.bat` in PowerShell. Debug APKs are in `app/build/outputs/apk/debug/` with the `.debug` application suffix. Signing, tests and dependency details are in the [maintenance guide (Chinese)](docs/PROJECT_GUIDE.md).

## Data and permissions

- Requests send relevant content to the selected model, search or MCP service.
- New backups are plaintext ZIP files containing chat, settings and workspaces, potentially including API keys and sync credentials. Keep them private.
- File tools are restricted to `/workspace`. Python runs under the application's UID; path mapping does not provide separate operating-system account isolation.
- Portable backups store files and HOME, not the old Linux environment. Legacy import rules are in the maintenance guide.

## Documentation and support

[Documentation index](docs/README.md) · [Prompt caching](docs/prompt-cache-optimization-plan.md) · [Repository guidelines](AGENTS.md)

Report fork-specific problems in this repository with version, device, reproduction steps and redacted logs. RikkaHub's website, stores and communities support its official releases.

## License

[GNU Affero General Public License v3.0](LICENSE). Preserve upstream copyright and provide corresponding source when distributing modified versions; comply with AGPL source-availability requirements for applicable network services. Third-party components retain their own licenses.
