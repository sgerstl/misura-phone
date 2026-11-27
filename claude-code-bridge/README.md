# Claude Code bridge (spike)

Lets Misura use **your own Claude Code**, signed in to your own Claude plan, instead of an API key.

Misura never sees your Claude login. You install Anthropic's unmodified Claude Code yourself and sign in through Anthropic's own flow. Misura only talks to this bridge on `127.0.0.1`, with a pairing token. This keeps to Anthropic's terms for Claude Code (code.claude.com/docs/en/legal-and-compliance): an app may not offer Claude.ai login or hold Claude tokens, but you may sign in to the unmodified Claude Code binary with your own subscription. Plan limits assume ordinary individual use.

## How it fits

Misura's `Brain` is one stateless call, `next(system, turns, tools)`. Claude Code is an agent with a live session. The bridge keeps them in step:

1. Misura's tools are declared to Claude Code as SDK MCP tools. Claude Code's built-in tools (Bash, files, web) are off.
2. When Claude calls a tool, the handler **holds**, and the bridge returns the calls to Misura. Misura runs them through its own gates.
3. Misura's next call carries the results, which release the held handlers. Claude carries on.
4. If Misura's history stops matching a live session, the bridge starts a new one and replays the history as text.

`ClaudeCodeBrain.kt` is the Misura side. The provider is `CLAUDE_CODE`; its "key" is the bridge pairing token.

## Setup on the phone (manual, for the spike)

Claude Code publishes no Android build, so it runs in Ubuntu under `proot-distro` in Termux.

1. Install Termux and Termux:Boot from their GitHub releases (the Play Store Termux is outdated).
2. In Termux: `pkg install proot-distro && proot-distro install ubuntu`, then inside Ubuntu (`proot-distro login ubuntu`): `apt install curl python3 python3-venv`, `curl -fsSL https://claude.ai/install.sh | bash`, and sign in by running `claude`.
3. Copy `bridge.py` to `~/misura-bridge/` in Ubuntu, create `.venv`, `pip install claude-agent-sdk aiohttp`.
4. Copy `start-bridge` to `~/.termux/boot/` in Termux and run it once.
5. Pair: `bash scripts/push-secret.sh claudecode < token-file` with the contents of `~/.misura-bridge-token` from Ubuntu, or paste it into Misura settings → Claude Code.

## Not yet

- Web lookups (`look_up`) fall back to a browser while Claude Code is the provider.
- Usage numbers are partial.
- No one-button setup; see the design notes for what Shizuku could automate.
