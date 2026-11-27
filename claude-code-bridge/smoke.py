"""Fake-Misura smoke test for the bridge: a tool call, its result, a follow-up, and a replay.

    python smoke.py            # bridge on 127.0.0.1:8766, token in ~/.misura-bridge-token
"""
import json
import os
import sys
import time
import urllib.request

PORT = int(os.environ.get("MISURA_CC_PORT", "8766"))
TOKEN = open(os.path.expanduser(os.environ.get("MISURA_CC_TOKEN", "~/.misura-bridge-token"))).read().strip()
MODEL = os.environ.get("MODEL", "claude-sonnet-5-5")

SYSTEM = ("You are a phone assistant. To set a timer call set_timer. To reply to the user call answer with one short line. "
          "Always finish by calling answer.")
TOOLS = [
    {"name": "set_timer", "description": "Set a countdown timer.",
     "input_schema": {"type": "object", "properties": {"minutes": {"type": "integer"}}, "required": ["minutes"]}},
    {"name": "answer", "description": "Say one line to the user. Ends the turn.",
     "input_schema": {"type": "object", "properties": {"text": {"type": "string"}}, "required": ["text"]}},
]


def nxt(messages, role="main"):
    body = json.dumps({"model": MODEL, "role": role, "system": SYSTEM, "tools": TOOLS, "messages": messages}).encode()
    req = urllib.request.Request(f"http://127.0.0.1:{PORT}/next", body, {"Authorization": f"Bearer {TOKEN}", "Content-Type": "application/json"})
    t = time.time()
    with urllib.request.urlopen(req, timeout=70) as r:
        out = json.load(r)
    print(f"  {time.time() - t:5.1f}s  {json.dumps(out['parts'])[:200]}")
    return {"role": "model", "parts": out["parts"]}


def results(model_turn, fn):
    return {"role": "user", "parts": [{"result": {"id": p["call"]["id"], "name": p["call"]["name"], "response": fn(p["call"])}}
                                      for p in model_turn["parts"] if "call" in p]}


def run_turn(msgs, label):
    print(label)
    while True:
        m = nxt(msgs)
        msgs.append(m)
        calls = [p["call"] for p in m["parts"] if "call" in p]
        if not calls or any(c["name"] == "answer" for c in calls):
            if calls:   # answer ends the turn; Misura records its result
                msgs.append(results(m, lambda c: {"ok": True}))
            return msgs
        msgs.append(results(m, lambda c: {"ok": True, "set": c["args"]}))


msgs = [{"role": "user", "parts": [{"text": "Set a timer for 5 minutes."}]}]
run_turn(msgs, "1. new session, tool call, result, answer")
msgs.append({"role": "user", "parts": [{"text": "Make it 10 instead."}]})
# After an 'answer' result the session is holding nothing Misura still owes; a follow-up text either continues or replays.
run_turn(msgs, "2. follow-up in the same conversation")
print("3. replay: the same history from a fresh first message hash")
alt = [{"role": "user", "parts": [{"text": "Hi! Set a timer for 2 minutes."}]}]
run_turn(alt, "   (new conversation)")
print("ok")
