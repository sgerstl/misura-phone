# Notes from Scott

Tarek, I said at Build Night I'd look at Misura running on a Claude subscription. This is what I found, plus a few things from testing Misura on my Pixel 7 (GrapheneOS, Android 17) between 2026-11-25 and 2026-11-27. Take what's useful and ignore the rest.

There are two branches on this fork:

| Branch | What's on it |
|---|---|
| `spike/claude-code-bridge` | Misura running on your own Claude Code. Write-up in [`claude-code-bridge/README.md`](../claude-code-bridge/README.md). |
| `approval-names-row` | One commit off your `main` (b86868f): the approval card says which button it means. Small enough to merge if you want it. |

## A Claude subscription instead of an API key

Misura can't offer a Claude login. Anthropic's terms for Claude Code (code.claude.com/docs/en/legal-and-compliance) don't let a third-party app offer Claude.ai sign-in, route requests through someone's plan on their behalf, or hold anyone's tokens.

They do allow a person signing in to the unmodified Claude Code with their own plan, so I built that as a spike. Claude Code runs in Ubuntu under Termux on the phone, and a small bridge on localhost lets Misura use it as a fifth provider, `CLAUDE_CODE`. Misura only holds a pairing token for the bridge and never touches the login. Your loop and your gates stay where they are, because the bridge hands every tool call back to Misura to run.

On my Pixel 7, on my Max plan, it set a timer in about 20 seconds and wrote an Easy Notes note in about 19. That's roughly what Gemini's free tier did on a good day, which was slower than I'd hoped, but it never hit the 503s and 429s that sank most of my free-tier runs.

There's still a gray area. Claude Code is acting as the brain for Misura's own loop, and plan limits "assume ordinary, individual usage." I'd ask Anthropic before offering it to users.

## The approval card says which button

When the gate stopped a tap in Clock, the card read "Clock: tap “DELETE / Delete”?", and nothing said what would go. In that run it turned out to be the timer keypad's backspace, which trips the delete gate on its label.

On `approval-names-row` the card adds the words beside the button, so deleting a test alarm asks "Clock: tap “Delete” beside “7:30 AM Alarm”?". It's display only, and the yes stays bound to the full row exactly as before.

| Before | After |
|---|---|
| <img src="approval-before.png" alt="Misura asking 'Clock: tap DELETE / Delete?' with no hint of what would be deleted" width="260"> | <img src="approval-after.png" alt="Misura asking 'Clock: tap Delete beside 7:30 AM Alarm?'" width="260"> |

All 316 unit tests pass. I added one line to `HiddenChatTest` expecting "testapp: tap “Delete” beside “Item A”?", but I haven't run the device tests.

## Three more from testing

**Prompt caching in `AnthropicBrain`.** It sends no `cache_control`, and an agent loop resends the whole transcript every step, so caching the system prompt, tools and earlier turns should cut the input bill a lot on multi-step runs. It already reads `cache_read_input_tokens`, so you'd see the saving in your own usage numbers.

**A "more detail" option on approval questions.** Even with clearer wording, sometimes I wanted to see the whole thing before saying yes. A secondary "Show details" under the question could open the app, the button exactly as the app shows it, what's on its row, what's typed, the goal, and the model's reason for the step. Later, a crop of the hidden screen with the button outlined would settle "which Delete?" faster than words.

**Stop sooner when taps change nothing.** In one Clock run the app loop tapped the keypad about 25 times while the display stayed at 00h 00m 00s, then gave up with an honest message. Stopping after two or three taps that leave the screen unchanged would save time and quota.

I have a longer list from testing too, mostly error wording on the Gemini free tier and voice input on de-Googled phones. Happy to write any of it up as issues if you'd like.

Scott
