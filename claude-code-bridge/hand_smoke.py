"""Fake app steps: Misura's hand loop sends a rebuilt prompt each step (same system, new first message)."""
import json, os, time, urllib.request
PORT = int(os.environ.get("MISURA_CC_PORT", "8766"))
TOKEN = open(os.path.expanduser(os.environ.get("MISURA_CC_TOKEN", "~/.misura-bridge-token"))).read().strip()
SYSTEM = "You operate an Android app from its screen text. Call tap with the label to press, or done when the goal is met."
TOOLS = [{"name": "tap", "description": "Tap a label.", "input_schema": {"type": "object", "properties": {"label": {"type": "string"}}, "required": ["label"]}},
         {"name": "done", "description": "Goal met.", "input_schema": {"type": "object", "properties": {}}}]
screens = ["Goal: start a 3 minute timer.\nScreen: [Alarm] [Timer] [Stopwatch]",
           "Goal: start a 3 minute timer.\nDone so far: tapped Timer.\nScreen: keypad [1][2][3] ... [Start]",
           "Goal: start a 3 minute timer.\nDone so far: tapped Timer, 3.\nScreen: 00:03:00 [Start]",
           "Goal: start a 3 minute timer.\nDone so far: tapped Timer, 3, Start.\nScreen: 2:59 running [Pause]"]
for i, sc in enumerate(screens):
    body = json.dumps({"model": "claude-sonnet-5-5", "role": "hand", "system": SYSTEM, "tools": TOOLS,
                       "messages": [{"role": "user", "parts": [{"text": sc}]}]}).encode()
    t = time.time()
    with urllib.request.urlopen(urllib.request.Request(f"http://127.0.0.1:{PORT}/next", body, {"Authorization": f"Bearer {TOKEN}"}), timeout=40) as r:
        out = json.load(r)
    print(f"step {i+1}: {time.time()-t:4.1f}s {json.dumps(out['parts'])[:110]}")
    time.sleep(1.0)   # Misura acting on the screen
