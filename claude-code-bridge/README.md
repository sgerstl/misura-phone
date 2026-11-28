# Claude Code bridge (spike)

This lets Misura run on **your own Claude Code**, signed in to your own Claude plan, instead of an API key. It's a spike. It has worked on one phone with a manual setup, and it isn't meant to merge as it stands.

## The policy line

Misura can't offer a Claude.ai login. Anthropic's terms for Claude Code (code.claude.com/docs/en/legal-and-compliance) say third-party developers may not offer Claude.ai login in their own apps, may not route requests through Free, Pro, Max or Ultra plan credentials on behalf of their users, and may not collect, store or intermediate Claude.ai credentials or session tokens. The Agent SDK overview says the same for products built on the SDK.

What the terms do allow is a user signing in to the **unmodified Claude Code binary** with their own subscription. That's the shape here. You install Claude Code with Anthropic's own installer and sign in on Anthropic's own page. The login stays in Claude Code's config. Misura never sees it and only talks to this bridge on `127.0.0.1`, with a pairing token.

There's still a gray area. This uses Claude Code as the model behind Misura's own agent loop, which is closer to "plan as an API" than one person using Claude Code by hand. Plan limits "assume ordinary, individual usage." I'd ask Anthropic before Misura offers this as a feature.

## How it fits

Misura's `Brain` is one stateless call, `next(system, turns, tools)`. Claude Code is an agent with a live session. The bridge keeps the two in step:

1. Misura's tools are declared to Claude Code as SDK MCP tools (`mcp__misura__<name>`). Claude Code's own tools (Bash, files, web) are off, its settings files aren't loaded, and Misura's prompt is the system prompt.
2. When Claude calls a tool, the handler **holds**, and the bridge returns the calls to Misura. Misura runs them through its own gates, so the send/pay/delete checks don't move.
3. Misura's next call carries the results, which release the held handlers, and Claude carries on in the same session.
4. If Misura's history stops matching a live session (a new task, a retry), the bridge starts a new session and replays the history as text.

The app loop (`use_app`) rebuilds its prompt on every step, so every app step is a new Claude Code session. To hide the ~1.5 s startup, the bridge starts a spare session as each app step begins and hands it to the next one. Old sessions close in the background, and a session is never closed while a request is using it.

On the Misura side it's a new provider, `CLAUDE_CODE`, in `ClaudeCodeBrain.kt`. Its "key" is the bridge's pairing token. Web lookups (`look_up`) fall back to the browser for now.

## What it did on a phone

Tested on 2026-11-27 on a Pixel 7 (GrapheneOS, Android 17), Claude Code 2.1.332 on a Max plan, Sonnet for both roles.

| Task | Result | End to end |
|---|---|---|
| "Set a timer for 2 minutes." | Timer running in a hidden Clock | ~20 s |
| "Write a note in Easy Notes that says: call the bike shop about the brake pads." | Saved, text checked in Easy Notes | ~19 s |

- Steps in the main conversation take 1–3 s and continue the same session.
- Warm app steps take 1.4–2.5 s. The first app step of a run is cold, 3–4.5 s.
- For comparison, the same Easy Notes task took ~17 s on Gemini 3.5 Flash's free tier on 2026-11-25. So it isn't faster, but it didn't hit the 503s and 429s that sank most of that day's free-tier runs.

Not checked yet:
- how fast agent loops use up plan limits (the bridge's usage numbers are partial)
- whether Termux:Boot brings the bridge back after a reboot
- web lookups through the bridge
- the on-device tests (`HiddenChatTest`)

## Setup on the phone (manual)

Claude Code has no Android build, so it runs in Ubuntu under `proot-distro` in Termux.

1. Install Termux and Termux:Boot from their GitHub releases. The Play Store Termux is outdated.
2. In Termux, run `pkg install proot-distro && proot-distro install ubuntu`. Then inside Ubuntu (`proot-distro login ubuntu`): `apt install curl python3 python3-venv`, `curl -fsSL https://claude.ai/install.sh | bash`, and run `claude` to sign in. The browser doesn't open from inside Ubuntu, so tap the link in Termux and paste the code back.
3. Copy `bridge.py` to `~/misura-bridge/` in Ubuntu, create a `.venv`, and `pip install claude-agent-sdk aiohttp`.
4. Copy `start-bridge` to `~/.termux/boot/` in Termux and run it once.
5. Pair: `bash scripts/push-secret.sh claudecode < token-file`, with the contents of `~/.misura-bridge-token` from Ubuntu.

`smoke.py` and `hand_smoke.py` are fake-Misura tests you can run against the bridge from anywhere.

## Could setup be one button?

Mostly, because Misura already has Shizuku. With the GitHub (debuggable) Termux build, Misura could install Termux, run the installer through `run-as com.termux`, lift the battery limits and write the pairing token itself. Installing over adb and `run-as` worked on this phone; the one-button version isn't built. Signing in stays manual on purpose. It's Anthropic's flow, the user does it, and Misura mustn't relay the code.
