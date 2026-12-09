# Next-up tile — design (8 Dec 2026)

## Why

On a train trip the owner wants the train, the platform and the ticket without hunting through apps. The same holds for any calendar event that comes with something to do: a call to join, a place to get to, a flight. iOS shows "suggested actions" like this; Misura's Home has the empty space for it (owner, 8 Dec: "lower part feels busy vs so much space at the top").

Success: on a travel day the tile shows the right trip from before departure to arrival, one tap opens the journeys list in the rail app (DB Navigator: Journeys, ticket one more tap), and on a normal day Home looks exactly like today.

## Goals

- One temporary **next-up tile** on Home, under the clock and date, filled from the calendar.
- Covers trips (train, plane, car), calls (video link) and places (an address).
- One tap opens the right thing in the right app.
- Both looks (Misura, Nothing) from the start (standing rule, see "Two looks").

## Non-goals (v1)

- Location as a source (Payback near Edeka). The tile is shaped so a second source can feed it later; nothing location-based is built now.
- Opening the exact ticket (needs the booking number, which is only in the Gmail confirmation).
- Live data: delays, platform changes, gate numbers, travel time / "leave by". The tile shows what the calendar event holds. Phase 2 (owner asked 8 Dec, see "Next: filling in details").
- More than one tile, or changes to the kept shortcuts (still at most 3, still at the bottom).
- A model call of any kind.

## Anti-goals

- **A tile that acts.** A tap only opens an app or a link that shows something. Never sends, books, joins without the app's own screen, or starts navigation without the user seeing Maps.
- **A guessing Home.** No tile when nothing qualifies; never a filler suggestion. (Owner 24 Nov called context guessing a "recipe for disaster"; this design is calendar-driven and time-boxed for that reason.)
- **A Bahn-only feature.** Owner, 7 Dec: "i wouldn't want it to be just for bahn." Every rule is per *kind* of event, not per provider.
- **Overfitting to the owner's calendar.** The rules must hold for other people's calendars and languages (Astra reviews this, see "Review").

## Constraints

- Calendar is read through `CalendarContract` (`READ_CALENDAR` is optional at setup; `hands/Calendar.kt` reads it today). Denied or revoked → no tile, Home unchanged. No account sign-in, no network.
- Home's refresh is signal-driven (SYSTEM 2 Dec: Room invalidation + shortcut counter, reads only while RESUMED). The tile needs its own signals: a calendar `ContentObserver` and a time tick at the next window edge.
- Home's header already yields clock/date/headline when space is short (`HomeScreen.kt` ~990–1030). The tile joins that fitting order and is the first thing to yield.
- Links that open other apps go through the reviewed `LinkTemplate` path in `core/shortcut` (v2 decision 27 Nov: no free-form links; each template reviewed).
- Design-system card rules: ≤ 3 roles + button; actions are verb buttons; one-line title/detail; card radius per §2 (Misura) / §13 (Nothing).

## Approaches considered

| | How Misura decides what goes in the tile | Trade-off |
|---|---|---|
| **A · Fixed rules (picked)** | Code reads the next 24 h of events and matches simple patterns per kind; each kind has a fixed target. | Instant, free, exactly testable. Misses events whose words it doesn't know (a hand-typed "Zug Hamburg") — they show no tile (quiet miss, never a wrong tile). |
| B · Model reads each event once | Model decides kind, app and link; cached. | Handles any wording/language; costs a call per event, can invent links, every made-up link needs a safety review. |
| C · Rules, then model for leftovers | A, plus a model limited to the known kinds for unmatched events. | Best coverage; more parts. Natural step after A if quiet misses are common. |

Owner picked **A** (8 Dec), with an Astra review against overfitting.

## What it does

### Which events qualify (rules, in order)

For each event instance in [now − 12 h, now + 24 h], not all-day, not declined by the owner:

| Kind | Matches when | Line | Tap target | Visible |
|---|---|---|---|---|
| **Train** | title starts with Google's trip phrasing for trains ("Train to …", and the same in the phone's locale) **or** the title/location names a train number pattern (ICE/IC/EC/RE/RB + digits, or similar per locale) | label "Next · train" / "On the way"; title "ICE 14:32 → München Hbf" (train number if present, departure time, destination); detail "in 42 min · <event location>" (time first so a narrow line cuts the location, phone check 8 Dec), location shown as written (Google puts the departure station there; the platform is not in the event, checked 8 Dec, so no platform in v1) | the installed rail app for the region: DB Navigator → `LinkTemplate.DB_JOURNEYS` (`dbnav://dbnavigator.bahn.de/reisen/details`, opens Journeys); if no known rail app: the event in the calendar app | 2 h before start → end |
| **Flight** | Google's "Flight to …" phrasing, or an airline flight number (a 2-character designator with at least one letter, e.g. LH, U2, + 1–4 digits); a bare number never makes a flight | "Next · flight"; "LH 1172 → Lisbon"; detail from the event (terminal/boarding) | the airline's app if installed and known; else Google Wallet; else the calendar event | 3 h before start → end |
| **Car / rental** | Google's rental-car phrasing ("Car rental …") or explicit rental words; never a bare "pickup" | "Next · car"; "Sixt pickup 9:00"; detail = place | the rental app if known; else Maps navigation to the event's location | 1 h before → start |
| **Call** | a Meet/Zoom/Teams/Webex/Whereby URL in location, description or conference data | "Next · 10:00"; title = event title; detail "in 8 min · Meet" | the call URL (opens the call app's own join screen) | 10 min before → end |
| **Place** | a non-URL location containing letters and a number (any order or script), and none of the above | "Next · 15:30"; title = event title; detail = location (one line) | Maps navigation (`LinkTemplate.MAPS_NAV`, shows the route; the user starts it) | 1 h before → start |

- **Which one shows:** among open windows, the next one to start wins (a connection or a call during a train ride takes over, the ride comes back after). An ongoing trip shows when nothing upcoming has an open window. Same start minute: trip > call > place.
- **No tile** when no window is open.
- **"On the way" state** (trips only, start ≤ now < end): label "On the way", detail "arrives 18:10 · 2 h 10 left", a progress strip (done / now / remaining) from start to end.
- **After the end** the tile goes; nothing lingers.
- Unknown app for a kind → the calendar event itself (never a guessed link).

### What it looks like

Mockups (owner-accepted direction) live in the private design folder (contextual-slot, round 4 + N1); they use a real phone screenshot, so they stay out of this repo.

- Under the date, full card width, above the empty middle; the bottom (task lines, kept shortcuts, Earlier/Notes, field) is unchanged.
- Anatomy: top row = label (left) + app mark (right); title; bottom row = detail or progress (left) + one verb button (right): "Open trip", "Show pass", "Join", "Navigate".
- **Misura look:** surface `#262423`, card-r 14 dp, label Hanken 11.5/500 `text-2`, title Jost 17/700, detail Hanken 14/400 `text-2`, button = forward (orange outline, 14/700), progress done `text` / remaining dark / **now** orange.
- **Nothing look (N1, owner pick 8 Dec):** surface `#1c1c1c`, corner ≥ 20 u, label NDot55Caps in **red** (the widget header, like Nothing's own widgets), title Geist 600, detail Geist 400 `text-2`, button = white outline pill, progress done white / remaining grey / **now** red.
- Accent jobs this adds (design-system update in the same PR): "the current position on a progress strip" (both looks); "a widget's header label" (Nothing look, red).
- The tile yields first when Home is short of space (large text, small window): tile → headline → clock, as today's fitting does.


### Builder-check answers (8 Dec; calls marked as mine where the owner didn't decide)

- **Calendars (my call, after review):** only the owner's own calendars (owner account = the calendar's account, visible). Shared calendars are out even when editable (a partner's or colleague's trip never takes the tile); read-only itinerary feeds are out too (accepted limit). Events the owner declined are out.
- **New reads (my call):** description and attendee status are new columns beside what `hands/Calendar.kt` reads; the call-URL rule reads location + description (conference data is not in `CalendarContract`).
- **Bad durations (my call, after review):** only end ≤ start is invalid (no "On the way" state, tile until start + 30 min). Any positive duration is honoured.
- **Flight and car targets (my call):** v1 ships the rules; the tap opens the event in the calendar app unless an app in the known-app table is installed. Only DB Navigator is proven; Wallet is unverified and not used until checked on the phone.
- **Call links (my call):** one reviewed `LinkTemplate.CALL_JOIN` with a host allowlist (meet.google.com, zoom.us, teams.microsoft.com, teams.live.com, webex.com, whereby.com); anything else is not a call.
- **Dismissal (my call):** swipe the tile away hides it for that event only (same gesture as a Home line); no settings toggle in v1.

### Accepted limits (review 8 Dec)

- The rail app opens on its journeys list; a trip booked elsewhere won't be listed there (the tap still opens the app; the calendar holds no booking source).
- Locations like "Room 2" count as places and get a Navigate tile; swipe hides it.
- Hand-typed trips in words the rules don't know show no tile (quiet miss).

### Two looks

Built once with look tokens (`M`/`T`/`ST`); differences are tokens or an in-component branch listed in design-system §13. Tests render the tile in both looks. (Standing rule, owner 7 Dec.)

## Decided by the owner

- One contextual slot, calendar first, location later (7 Dec).
- Tile under the clock, bottom stays as today (8 Dec, after "lower part feels busy").
- Grouped as a tile, both looks; Nothing = N1 red label (8 Dec).
- More accent than the strict reading; red label + red/orange now-marker (8 Dec).
- Approach A, Astra reviews later for overfitting (8 Dec).
- Trips = plane, train, car (7 Dec).
- Places: every event with an address gets a Navigate tile 1 h before (option a, 8 Dec).

## Left to the builder

- Exact window lengths (the table's numbers are starting values; one constant each).
- Phrasing lists for Google's trip titles (start with English + German); every supported language is matched regardless of the phone's locale.
- How the tile is refreshed (calendar observer + one alarm/tick at the next window edge, only while Home is resumed).
- Known-app table (rail, airline, rental): a small static map of package → template; DB Navigator is the only rail entry proven (8 Dec).
- Where in `HomeScreen` the tile composable lives and how it joins the header fitting.
- Test shape: rules as pure JVM tests over event fixtures (all kinds, both languages, edge times); Robolectric render in both looks; one route test from a fake calendar row to the opened link.

## Review

- **Astra overfit review** (owner, 8 Dec) on the rules before merge: do they hold for other people's calendars (other languages, hand-typed events, other rail/airline apps), and do they quietly fail rather than show a wrong tile? Brief Astra with product context + the "don't harden, judgment not guardrails" bar.
- Codex (Sol) reviews the diff as usual; phone M0 + a new hand task for the tile in both looks.

## Next: filling in details (phase 2, not v1)

Owner, 8 Dec: could Misura see the event and then check the relevant apps (DB app, mail…) for what's missing, e.g. the platform? Proposed order, cheapest first, each a general mechanism (not per provider):
1. **Notifications already on the phone.** The travel app's own notifications (delay, platform change) are read by Misura's existing listener and matched to the tile's event by time and destination. No model call, real time. First check what the rail app actually sends on a real trip.
2. **One read-only hand look.** If the tile still lacks a detail (platform, gate) about an hour before departure, the hand opens the owning app on the hidden screen and reads it, never taps anything that changes state. One model run per event.
3. **Mail** only for what neither has (booking number → opening the exact ticket); needs mail access, so it comes last.
