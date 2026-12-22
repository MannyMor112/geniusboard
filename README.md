<img src="assets/icon.svg" width="64" height="64" alt="">

# GeniusBoard

Morphe patches for **Gboard** that add a local LLM autocomplete & autocorrect strip backed by fast models (**GPT-6 Luna**, **Gemini 2.5 Flash-Lite**, **Claude Haiku**) using your existing agent/CLI logins (`codex`, `claude`, `gemini`) in Termux/Linux.

## Features

- **LLM Autocomplete & Autocorrect Strip:** Injects a theme-aware suggestion bar above Gboard with up to 3 LLM completions, post-space/sentence-level autocorrect (auto-apply with 1-tap `Undo` chip, or suggest-only), and automatic exclusion of password/PIN/URL/email fields.
- **Multi-Provider Agent Login Backend (`backend/`):** Zero-dependency Node.js daemon (`127.0.0.1:8765`) that connects to:
  - **OpenAI** via Codex OAuth (`~/.codex/auth.json` — `codex login`) or `OPENAI_API_KEY`, defaulting to `gpt-6-luna` (`reasoning.effort: "none"`).
  - **Claude** via Claude CLI login (`claude login`) or `ANTHROPIC_API_KEY`, defaulting to `claude-haiku-4-5`.
  - **Gemini** via Gemini OAuth (`~/.gemini/oauth_creds.json`) or `GEMINI_API_KEY` / `GOOGLE_API_KEY`, defaulting to `gemini-2.5-flash-lite`.
- **In-App Settings:** Tap the `✦` pill on the keyboard strip (or the `✦ GeniusBoard LLM` button in Gboard Settings) to switch provider, model, backend URL, autocorrect mode, and test connectivity live.
- **Side-by-Side Install (No Root Required):** Includes the **Install side-by-side (GeniusBoard)** patch (`com.google.android.inputmethod.latin.genius`) and bypasses Gboard's internal APK certificate check so it installs cleanly alongside stock Gboard.
- **Standard Morphe Updates:** Built from `MorpheApp/morphe-patches-template` with fingerprint-based hooks and `.mpp` releases.

## Getting Updates in Morphe Manager

1. Open **Morphe Manager** → **Settings** → **Sources** → **Add source**.
2. Add this repository URL:
   `https://github.com/MannyMor112/geniusboard`
3. Select **Gboard**, keep **GeniusBoard LLM** and **Install side-by-side (GeniusBoard)** enabled, and patch.
4. Whenever a new GeniusBoard patch release or Gboard update is available, Morphe Manager updates it just like any other patched app.

## Running the Local Backend (Termux / Linux)

```bash
# Log in to your preferred provider(s) like an agent:
node backend/cli.mjs login openai    # runs: codex login
node backend/cli.mjs login claude    # runs: claude login
node backend/cli.mjs login gemini    # runs: gemini

# Start the local backend daemon (127.0.0.1:8765):
./backend/termux-start.sh
# or:
node backend/cli.mjs start

# Check status and test live suggestions:
node backend/cli.mjs status
node backend/cli.mjs test "I am goign to the stor"
```

## Building Locally

```bash
./gradlew buildAndroid generatePatchesList
# Output bundle: patches/build/libs/patches-<version>.mpp
```
