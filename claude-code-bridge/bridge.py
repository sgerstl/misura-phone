"""Misura <-> the user's own Claude Code (spike).

Runs next to an unmodified Claude Code that the user installed and signed in to
themselves (Anthropic's own install script and login). Misura never sees that
login: it only talks to this bridge over 127.0.0.1 with a pairing token.

Misura's Brain is one stateless call, next(system, turns, tools). Claude Code is
an agent with a live session. The bridge keeps them in lockstep:

  * Misura's tools are declared to Claude Code as SDK MCP tools; its own built-in
    tools are off.
  * When Claude calls a tool, the handler HOLDS. The bridge answers Misura's
    next() with those calls; Misura runs them through its own gates.
  * Misura's following next() carries the results; they release the held
    handlers and Claude carries on, until the next calls or a final text.
  * If Misura's history no longer fits a live session, a new session starts and
    the history is replayed as text.

    POST /next    {"model","role","system","tools":[...],"messages":[...]}
                  -> {"parts":[{"text":...}|{"call":{"id","name","args"}}], "usage":{...}}
    GET  /health  {"ok": true, "sessions": n}

Messages: {"role":"user"|"model","parts":[{"text"}|{"call":{id,name,args}}|{"result":{id,name,response}}]}
"""

import asyncio
import hashlib
import hmac
import json
import os
import time
from dataclasses import dataclass, field
from pathlib import Path

from aiohttp import web
from claude_agent_sdk import (
    AssistantMessage,
    ClaudeAgentOptions,
    ClaudeSDKClient,
    ResultMessage,
    SdkMcpTool,
    TextBlock,
    ToolUseBlock,
    create_sdk_mcp_server,
)

HERE = Path(__file__).resolve().parent
PORT = int(os.environ.get("MISURA_CC_PORT", "8766"))
CLI = os.path.expanduser(os.environ.get("MISURA_CC_CLI", "~/.local/bin/claude"))
TOKEN_FILE = Path(os.path.expanduser(os.environ.get("MISURA_CC_TOKEN", "~/.misura-bridge-token")))
EFFORT = {"main": os.environ.get("MISURA_CC_EFFORT_MAIN", "medium"),
          "hand": os.environ.get("MISURA_CC_EFFORT_HAND", "low")}
WAIT_S = {"main": 55.0, "hand": 27.0}        # a little under Misura's own read timeouts (60 s / 30 s)
MAX_SESSIONS = int(os.environ.get("MISURA_CC_MAX_SESSIONS", "4"))
HOLD_EXPIRE_S = 180.0                        # Misura went away mid-task: drop the session
WORKDIR = HERE / "empty-cwd"                 # no project files, no CLAUDE.md
PREFIX = "mcp__misura__"
LOG = HERE / "bridge.log"


def log(msg: str) -> None:
    line = f"{time.strftime('%H:%M:%S')} {msg}"
    print(line, flush=True)
    with LOG.open("a") as f:
        f.write(line + "\n")


def h(obj) -> str:
    return hashlib.sha256(json.dumps(obj, sort_keys=True).encode()).hexdigest()[:16]


@dataclass
class Pending:
    id: str
    name: str            # Misura's name, without the MCP prefix
    args: dict
    fut: asyncio.Future
    claimed: bool = False
    returned: bool = False


@dataclass
class Session:
    sid: int
    role: str
    model: str
    system_h: str
    first_h: str
    tool_names: tuple
    client: ClaudeSDKClient | None = None
    pump: asyncio.Task | None = None
    events: asyncio.Queue = field(default_factory=asyncio.Queue)
    calls: list = field(default_factory=list)      # Pending, in the order Claude made them
    seen: asyncio.Event = field(default_factory=asyncio.Event)
    text: list = field(default_factory=list)
    expect: int = 0          # Misura's message count once it has appended our last reply
    state: str = "new"       # new | holding | idle | dead
    lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    used: float = field(default_factory=time.time)
    usage: dict = field(default_factory=dict)
    system: str = ""
    busy: int = 0            # the request it's serving right now (0 = none): never evicted while set
    specs: list = field(default_factory=list)

    def pending_ids(self) -> list[str]:
        return [p.id for p in self.calls if p.returned and not p.fut.done()]


SESSIONS: dict[int, Session] = {}
SPARES: list[Session] = []       # connected, unused hand sessions, waiting for the next app step
SPARE_EXPIRE_S = 120.0
STARTING: dict[tuple, asyncio.Future] = {}   # spares still connecting, by key
_bg: set = set()                 # background tasks (asyncio keeps only weak refs)
_next_sid = 1
_next_req = 0


def bg(coro) -> None:
    t = asyncio.get_running_loop().create_task(coro)
    _bg.add(t)
    t.add_done_callback(_bg.discard)


def key_of(role, model, system_h, names) -> tuple:
    return (role, model, system_h, names)


def make_tools(sess: Session, specs: list[dict]) -> list[SdkMcpTool]:
    tools = []
    for spec in specs:
        name = spec["name"]

        async def handler(args, _name=name):
            # The assistant message naming this call may still be on its way through the pump.
            for _ in range(200):
                p = next((p for p in sess.calls if p.name == _name and not p.claimed and p.args == args), None)
                if p:
                    break
                sess.seen.clear()
                try:
                    await asyncio.wait_for(sess.seen.wait(), 0.05)
                except asyncio.TimeoutError:
                    pass
            else:
                return {"content": [{"type": "text", "text": json.dumps({"error": "bridge lost track of this call"})}], "is_error": True}
            p.claimed = True
            await sess.events.put(("handler", p.id))
            result = await p.fut
            return {"content": [{"type": "text", "text": json.dumps(result)}]}

        schema = spec.get("input_schema") or {"type": "object", "properties": {}}
        if "properties" not in schema:
            schema = {**schema, "properties": {}}
        tools.append(SdkMcpTool(name=name, description=spec.get("description", ""), input_schema=schema, handler=handler))
    return tools


async def open_session(role: str, model: str, system: str, specs: list[dict], first_h: str, spare: bool = False) -> Session:
    global _next_sid
    await evict()
    sess = Session(sid=_next_sid, role=role, model=model, system_h=h(system), first_h=first_h,
                   tool_names=tuple(sorted(s["name"] for s in specs)), system=system, specs=specs)
    _next_sid += 1
    server = create_sdk_mcp_server(name="misura", tools=make_tools(sess, specs))
    WORKDIR.mkdir(exist_ok=True)
    opts = ClaudeAgentOptions(
        cwd=str(WORKDIR),
        model=model,
        cli_path=CLI if os.path.exists(CLI) else None,
        system_prompt=system,                    # Misura's own prompt replaces Claude Code's
        tools=[],                                # no Bash, Read, Edit, web: only Misura's tools
        mcp_servers={"misura": server},
        strict_mcp_config=True,
        allowed_tools=[PREFIX + s["name"] for s in specs],
        setting_sources=[],
        effort=EFFORT.get(role, "medium"),
        max_buffer_size=16 * 1024 * 1024,
    )
    t0 = time.time()
    sess.client = ClaudeSDKClient(options=opts)
    await sess.client.connect()
    sess.pump = asyncio.create_task(pump(sess))
    if spare:
        SPARES.append(sess)
    else:
        SESSIONS[sess.sid] = sess
    log(f"[s{sess.sid}] {role} {'spare' if spare else 'session'} up in {time.time() - t0:.1f}s ({model}, {len(specs)} tools, sys {sess.system_h[:6]})")
    return sess


async def take_spare(role, model, system_h, names, first_h) -> Session | None:
    k = key_of(role, model, system_h, names)
    if not any(key_of(s.role, s.model, s.system_h, s.tool_names) == k for s in SPARES) and k in STARTING:
        try:
            await asyncio.wait_for(asyncio.shield(STARTING[k]), 6.0)   # nearly up: cheaper than starting another
        except Exception:
            pass
    for s in SPARES:
        if key_of(s.role, s.model, s.system_h, s.tool_names) == key_of(role, model, system_h, names):
            SPARES.remove(s)
            s.first_h, s.used = first_h, time.time()
            SESSIONS[s.sid] = s
            return s
    return None


async def warm_spare(like: Session) -> None:
    """Open the next app step's session now, while this step's model call runs."""
    k = key_of(like.role, like.model, like.system_h, like.tool_names)
    if k in STARTING or any(key_of(s.role, s.model, s.system_h, s.tool_names) == k for s in SPARES):
        return
    fut = asyncio.get_running_loop().create_future()
    STARTING[k] = fut
    try:
        await open_session(like.role, like.model, like.system, like.specs, "", spare=True)
    except Exception as e:
        log(f"[spare] failed: {e!r}")
    finally:
        STARTING.pop(k, None)
        fut.set_result(None)


async def pump(sess: Session) -> None:
    try:
        async for msg in sess.client.receive_messages():
            if isinstance(msg, AssistantMessage):
                if msg.usage:
                    for k, v in msg.usage.items():
                        if isinstance(v, int):
                            sess.usage[k] = sess.usage.get(k, 0) + v
                for b in msg.content:
                    if isinstance(b, TextBlock) and b.text.strip():
                        sess.text.append(b.text)
                    elif isinstance(b, ToolUseBlock) and b.name.startswith(PREFIX):
                        sess.calls.append(Pending(b.id, b.name[len(PREFIX):], b.input or {}, asyncio.get_running_loop().create_future()))
                        sess.seen.set()
                if msg.error:
                    await sess.events.put(("error", str(msg.error)))
            elif isinstance(msg, ResultMessage):
                await sess.events.put(("result", msg))
    except Exception as e:
        await sess.events.put(("error", repr(e)))


async def close(sess: Session, why: str) -> None:
    sess.state = "dead"
    SESSIONS.pop(sess.sid, None)
    if sess in SPARES:
        SPARES.remove(sess)
    for p in sess.calls:
        if not p.fut.done():
            p.fut.set_result({"error": "cancelled"})

    async def _shut():
        try:
            if sess.pump:
                sess.pump.cancel()
            if sess.client:
                await sess.client.disconnect()
        except Exception:
            pass
    bg(_shut())                    # shutting a Claude Code process takes seconds; nobody waits for it
    log(f"[s{sess.sid}] closed: {why}")


async def evict() -> None:
    now = time.time()
    for s in list(SESSIONS.values()):
        if s.state == "holding" and now - s.used > HOLD_EXPIRE_S:
            await close(s, "held too long")
    for s in list(SPARES):
        if now - s.used > SPARE_EXPIRE_S:
            await close(s, "spare unused")
    while len(SESSIONS) + len(SPARES) >= MAX_SESSIONS + 1:
        if SPARES:
            await close(SPARES[0], "room for a new session")
            continue
        idle = [s for s in SESSIONS.values() if not s.busy]
        if not idle:
            break                    # everything is mid-request: run one over the limit rather than cut one off
        # Misura rebuilds each app step's prompt, so hand sessions never continue: drop them before the main conversation.
        oldest = min(idle, key=lambda s: (s.role != "hand", s.state == "holding", s.used))
        await close(oldest, "room for a new session")


def transcript(messages: list[dict]) -> str:
    lines = []
    for m in messages:
        who = "User" if m["role"] == "user" else "You"
        for p in m["parts"]:
            if "text" in p:
                lines.append(f"{who}: {p['text']}")
            elif "call" in p:
                c = p["call"]
                lines.append(f"You called {c['name']} {json.dumps(c.get('args', {}))}")
            elif "result" in p:
                r = p["result"]
                lines.append(f"Result of {r['name']}: {json.dumps(r.get('response'))}")
    return "\n".join(lines)


def user_text(m: dict) -> str | None:
    if m["role"] != "user" or any("text" not in p for p in m["parts"]):
        return None
    return "\n".join(p["text"] for p in m["parts"])


def results_of(m: dict) -> dict | None:
    if m["role"] != "user" or not m["parts"] or any("result" not in p for p in m["parts"]):
        return None
    return {p["result"]["id"]: p["result"].get("response") for p in m["parts"]}


async def answer(sess: Session, wait: float, allow_empty: bool = False) -> dict:
    """Read the session until Claude makes calls (return them) or finishes (return its text)."""
    deadline = time.time() + wait
    while True:
        left = deadline - time.time()
        if left <= 0:
            return web.Response(status=504, text=json.dumps({"error": "timeout"}), content_type="application/json")
        try:
            kind, val = await asyncio.wait_for(sess.events.get(), left)
        except asyncio.TimeoutError:
            continue
        if kind == "handler":
            fresh = [p for p in sess.calls if not p.returned]
            if not fresh:
                continue                     # a later handler of a batch Misura already answered
            for p in fresh:
                p.returned = True
            parts = [{"text": t} for t in sess.text] + [{"call": {"id": p.id, "name": p.name, "args": p.args}} for p in fresh]
            sess.text.clear()
            sess.state = "holding"
            return {"parts": parts}
        if kind == "error":
            await close(sess, f"error {val}")
            code = 429 if "rate" in val.lower() else 502
            return web.Response(status=code, text=json.dumps({"error": val}), content_type="application/json")
        if kind == "result":
            msg: ResultMessage = val
            if msg.is_error:
                await close(sess, f"result error {msg.subtype}")
                return web.Response(status=502, text=json.dumps({"error": msg.subtype}), content_type="application/json")
            text = "".join(sess.text).strip()
            sess.text.clear()
            sess.state = "idle"
            if not text and not allow_empty:
                return web.Response(status=502, text=json.dumps({"error": "empty"}), content_type="application/json")
            return {"parts": [{"text": text}]}


async def handle_next(request: web.Request) -> web.StreamResponse:
    t0 = time.time()
    body = await request.json()
    role = body.get("role", "main")
    model = body["model"]
    system = body["system"]
    specs = body.get("tools", [])
    msgs = body["messages"]
    if not msgs:
        return web.Response(status=400, text="no messages")
    first_h = h(msgs[0])
    names = tuple(sorted(s["name"] for s in specs))
    last = msgs[-1]

    # 1. A live session this request continues?
    sess, how = None, ""
    for s in SESSIONS.values():
        if s.role != role or s.first_h != first_h or s.model != model or s.state == "dead":
            continue
        if s.system_h != h(system) or s.tool_names != names:
            continue
        # A turn that ended on a view call (answer, ask): its result and the user's next words arrive together.
        if s.state == "holding" and len(msgs) == s.expect + 2 and user_text(last) is not None:
            res = results_of(msgs[-2])
            if res is not None and set(res) == set(s.pending_ids()):
                sess, how = s, "results+follow-up"
                break
        if len(msgs) != s.expect + 1:
            continue
        res = results_of(last)
        if s.state == "holding" and res is not None and set(res) == set(s.pending_ids()):
            sess, how = s, "results"
            break
        if s.state == "idle" and user_text(last) is not None:
            sess, how = s, "follow-up"
            break

    global _next_req
    _next_req += 1
    req = _next_req
    if sess is not None:
        sess.busy = req
    try:
        return await serve(sess, how, role, model, system, specs, msgs, names, first_h, last, t0, req)
    finally:
        for s in list(SESSIONS.values()):
            if s.busy == req:
                s.busy = 0


async def serve(sess, how, role, model, system, specs, msgs, names, first_h, last, t0, req):
    if sess is not None and how == "results+follow-up":
        async with sess.lock:
            for p in sess.calls:
                r = results_of(msgs[-2])
                if p.id in r and not p.fut.done():
                    p.fut.set_result(r[p.id] if r[p.id] is not None else {})
            # Let Claude close the old turn (it usually just stops), then it takes the new words.
            settled = await answer(sess, 20.0, allow_empty=True)
            if isinstance(settled, web.Response) or any("call" in q for q in settled["parts"]):
                await close(sess, "did not settle after its last view call")
                sess = None
            else:
                how = "follow-up"

    if sess is None:
        # 2. New session. Replay anything before the last message as text.
        sess = await take_spare(role, model, h(system), names, first_h)
        how = "spare" if sess else "new"
        if sess is None:
            sess = await open_session(role, model, system, specs, first_h)
        sess.busy = req
        if role == "hand":
            bg(warm_spare(sess))           # the next app step's session starts while this one thinks
        async with sess.lock:
            earlier = transcript(msgs[:-1])
            now = user_text(last)
            if now is None:
                prompt = f"Earlier in this conversation:\n{transcript(msgs)}\n\nContinue from those tool results."
            elif earlier:
                prompt = f"Earlier in this conversation:\n{earlier}\n\nUser: {now}"
            else:
                prompt = now
            await sess.client.query(prompt)
            out = await answer(sess, WAIT_S.get(role, 55.0))
    else:
        async with sess.lock:
            sess.used = time.time()
            if how == "results":
                r = results_of(last)
                for p in sess.calls:
                    if p.id in r and not p.fut.done():
                        p.fut.set_result(r[p.id] if r[p.id] is not None else {})
            else:
                await sess.client.query(user_text(last))
            out = await answer(sess, WAIT_S.get(role, 55.0))

    if isinstance(out, web.Response):
        log(f"[s{sess.sid}] {role} {how}: HTTP {out.status} in {time.time() - t0:.1f}s")
        return out
    sess.expect = len(msgs) + 1
    sess.used = time.time()
    if role == "hand" and how in ("new", "spare"):
        # Misura rebuilds every app step's prompt, so the step before this one will never continue.
        for s in list(SESSIONS.values()):
            if s is not sess and s.role == "hand" and s.system_h == sess.system_h:
                await close(s, "app step done")
    out["usage"] = {"input_tokens": sess.usage.get("input_tokens", 0), "output_tokens": sess.usage.get("output_tokens", 0),
                    "cache_read_input_tokens": sess.usage.get("cache_read_input_tokens", 0)}
    sess.usage = {}
    kinds = ",".join(p["call"]["name"] if "call" in p else "text" for p in out["parts"])
    log(f"[s{sess.sid}] {role} {how}: {kinds} in {time.time() - t0:.1f}s")
    return web.json_response(out)


async def handle_health(_: web.Request) -> web.Response:
    return web.json_response({"ok": True, "sessions": len(SESSIONS)})


@web.middleware
async def auth(request: web.Request, handler):
    want = TOKEN_FILE.read_text().strip()
    got = request.headers.get("Authorization", "").removeprefix("Bearer ").strip()
    if not want or not hmac.compare_digest(got, want):
        return web.Response(status=401, text="pairing token required")
    return await handler(request)


def main() -> None:
    if not TOKEN_FILE.exists():
        TOKEN_FILE.write_text(os.urandom(24).hex())
        TOKEN_FILE.chmod(0o600)
    app = web.Application(middlewares=[auth], client_max_size=16 * 1024 * 1024)
    app.add_routes([web.post("/next", handle_next), web.get("/health", handle_health)])
    log(f"bridge on 127.0.0.1:{PORT}")
    web.run_app(app, host="127.0.0.1", port=PORT, print=None)


if __name__ == "__main__":
    main()
