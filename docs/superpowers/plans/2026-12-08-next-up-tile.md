# Next-up Tile Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A temporary tile under Home's clock that shows the next trip, call or place from the owner's calendar and opens the right app in one tap.

**Architecture:** Pure rules in `core` (classify an event, pick the one to show, choose its tap target) fed by an app-side calendar reader; a tile composable drawn from look tokens; Home reads the calendar while resumed (minute tick + calendar observer) and fits the tile into the space it already has, the tile yielding first. Taps go through the existing `ShortcutLauncher` with three new reviewed `LinkTemplate`s.

**Tech Stack:** Kotlin, Jetpack Compose, `CalendarContract`, JUnit/kotest (core), Robolectric (app JVM), connected tests on the emulator.

**Spec:** `docs/superpowers/specs/2026-12-08-next-up-tile-design.md` (owner-approved 8 Dec, Sol + Astra reviewed).

## Global Constraints

- No model call anywhere in this feature.
- A tap only opens; never sends, books, joins or starts navigation by itself.
- No tile when nothing qualifies; calendar permission denied/revoked → no tile, Home unchanged.
- Only the owner's own calendars (calendar `OWNER_ACCOUNT` = `ACCOUNT_NAME`, `VISIBLE` = 1); declined events, all-day events out.
- Every supported phrasing is matched regardless of the phone's locale; start with English + German.
- Both looks from the start; differences via tokens or an in-component branch listed in design-system §13.
- Public repo: fixtures use generic places/titles, no personal data; commits as `The Misura Authors <noreply@invalid>`.
- Every PR: `python3 scripts/check-oss.py` and `./gradlew :core:test :app:testDebugUnitTest` (from `misura-app/`).

## Review Focus

1. **A non-trip title that looks like one** ("Q4 2026 review", "2026 → 2027 planning", "School pickup", "Re: 2 things") → no tile. Pinned in Task 2 `nonTripsStayQuiet`.
2. **Two events at once** (a call during a train ride; a connection 20 min after arrival) → the next to start shows, the ride comes back after. Task 2 `upcomingBeatsOngoing`.
3. **Broken event times** (end ≤ start) → no "On the way", tile until start + 30 min; a valid 10-min call ends on time. Task 2 `brokenEndFallsBackOnlyWhenInvalid`.
4. **Rail app missing or its link not handled** → tap still opens something sensible (app home, else the calendar event), never nothing. Task 5 `trainTapFallsBackToApp`.
5. **Large text / short window** → the tile disappears before clock, date, tasks or shortcuts lose space. Task 5 `tileYieldsFirst`.

---

### Task 1: Three reviewed link templates

**Files:**
- Modify: `misura-app/core/src/main/kotlin/com/misura/core/shortcut/Shortcut.kt` (`LinkTemplate`, `uri`, `Target.pkg`)
- Modify: `misura-app/app/src/main/kotlin/com/misura/phone/shortcut/ShortcutTool.kt:145-154` (exhaustive `when`)
- Test: `misura-app/core/src/test/kotlin/com/misura/core/shortcut/ShortcutRulesTest.kt`

**Interfaces:**
- Produces: `LinkTemplate.DB_JOURNEYS` (param `""`), `LinkTemplate.MAPS_NAV` (param = location text), `LinkTemplate.CALL_JOIN` (param = https URL); `fun callHost(url: String): String?` (provider name for a call URL, null if not allowlisted).

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun nextUpTemplates() {
    LinkTemplate.DB_JOURNEYS.uri("") shouldBe "dbnav://dbnavigator.bahn.de/reisen/details"
    LinkTemplate.DB_JOURNEYS.uri("x") shouldBe null
    LinkTemplate.MAPS_NAV.uri("Hauptstraße 5, 10115 Berlin") shouldBe
        "https://www.google.com/maps/dir/?api=1&destination=Hauptstra%C3%9Fe+5%2C+10115+Berlin"
    LinkTemplate.MAPS_NAV.uri("") shouldBe null
    LinkTemplate.MAPS_NAV.uri("a".repeat(201)) shouldBe null
    LinkTemplate.CALL_JOIN.uri("https://meet.google.com/abc-defg-hij") shouldBe "https://meet.google.com/abc-defg-hij"
    LinkTemplate.CALL_JOIN.uri("https://us02web.zoom.us/j/123") shouldBe "https://us02web.zoom.us/j/123"
    LinkTemplate.CALL_JOIN.uri("http://meet.google.com/x") shouldBe null
    LinkTemplate.CALL_JOIN.uri("https://evil.example/meet.google.com") shouldBe null
    Target.Link(LinkTemplate.DB_JOURNEYS, "").pkg shouldBe "de.hafas.android.db"
    Target.Link(LinkTemplate.MAPS_NAV, "x").pkg shouldBe "com.google.android.apps.maps"
    Target.Link(LinkTemplate.CALL_JOIN, "https://meet.google.com/x").pkg shouldBe null
    callHost("https://teams.microsoft.com/l/meetup-join/x") shouldBe "Teams"
}
```

- [ ] **Step 2: Run** `./gradlew :core:test --tests '*ShortcutRulesTest*'` — Expected: FAIL (unresolved references).

- [ ] **Step 3: Implement** in `Shortcut.kt`. CALL_JOIN allowlist (host equals or ends with `.` + entry): `meet.google.com`→Meet, `zoom.us`→Zoom, `teams.microsoft.com`/`teams.live.com`→Teams, `webex.com`→Webex, `whereby.com`→Whereby; scheme must be `https`, parse with `java.net.URI`. MAPS_NAV: non-blank, ≤ 200 chars, `URLEncoder.encode(param, UTF_8)`. `Target.pkg` for CALL_JOIN = null (`ShortcutLauncher.linkIntent` must then not call `setPackage`; check line 80–83 handles a null pkg, change it if not). In `ShortcutTool.kt` add the three branches to the snapshot `when` (labels: "Journeys", "Navigate to <param>", "Join call"); the tool's `"route"` parser stays the only way the agent makes links (unchanged).

- [ ] **Step 4: Run** `./gradlew :core:test --tests '*ShortcutRulesTest*' && ./gradlew :app:testDebugUnitTest --tests '*Shortcut*'` — Expected: PASS.

- [ ] **Step 5: Commit** `git commit -m "Add reviewed links for the next-up tile: DB journeys, Maps route, call join"`

---

### Task 2: The rules (core, pure)

**Files:**
- Create: `misura-app/core/src/main/kotlin/com/misura/core/nextup/NextUp.kt`
- Test: `misura-app/core/src/test/kotlin/com/misura/core/nextup/NextUpRulesTest.kt`

**Interfaces:**
- Consumes: Task 1 templates, `callHost`.
- Produces:

```kotlin
data class CalEvent(val id: Long, val title: String, val location: String, val description: String,
    val begin: Long, val end: Long)                    // reader already dropped all-day, declined, others' calendars
enum class NextKind { TRAIN, FLIGHT, CAR, CALL, PLACE }
sealed interface NextOpen { data class Link(val target: Target) : NextOpen; data class Event(val id: Long) : NextOpen }
data class NextUp(val eventId: Long, val begin: Long, val kind: NextKind, val onTheWay: Boolean,
    val label: String, val title: String, val detail: String, val progress: Float?, // 0..1 only when onTheWay
    val action: String, val open: NextOpen, val fallbackPkg: String?)
fun classify(e: CalEvent): NextKind?
fun nextUp(events: List<CalEvent>, now: Long, installed: Set<String>, zone: java.time.ZoneId): NextUp?
const val LOOK_BACK_MS = 12 * 3_600_000L; const val LOOK_AHEAD_MS = 24 * 3_600_000L
```

- [ ] **Step 1: Write the failing tests** (times relative to a fixed `now`, zone `Europe/Berlin`):

```kotlin
@Test fun tripsByPhrasingInEveryLanguage() {
    classify(ev("Train to Hamburg Hbf")) shouldBe TRAIN; classify(ev("Zug nach Hamburg Hbf")) shouldBe TRAIN
    classify(ev("ICE 1007")) shouldBe TRAIN; classify(ev("TGV 6611 Paris → Lyon")) shouldBe TRAIN
    classify(ev("Flight to Lisbon (LH 1172)")) shouldBe FLIGHT; classify(ev("Flug nach Lissabon")) shouldBe FLIGHT
    classify(ev("LH 1172 → Lisbon")) shouldBe FLIGHT; classify(ev("U2 5121 to Rome")) shouldBe FLIGHT
    classify(ev("Car rental pickup")) shouldBe CAR; classify(ev("Mietwagen Abholung")) shouldBe CAR
}
@Test fun nonTripsStayQuiet() {
    classify(ev("Q4 2026 review")) shouldBe null; classify(ev("2026 → 2027 planning")) shouldBe null
    classify(ev("School pickup")) shouldBe null; classify(ev("Re: 2 things")) shouldBe null
    classify(ev("Standup", location = "Online")) shouldBe null
    classify(ev("Standup", location = "https://example.com/room")) shouldBe null
}
@Test fun callsAndPlaces() {
    classify(ev("Weekly", description = "Join: https://meet.google.com/abc-defg-hij")) shouldBe CALL
    classify(ev("Dentist", location = "Hauptstraße 5, 10115 Berlin")) shouldBe PLACE
    classify(ev("Sync", location = "Room 2")) shouldBe PLACE           // accepted limit
    classify(ev("Train to Hamburg Hbf", location = "Berlin Hbf")) shouldBe TRAIN   // trip beats place
}
@Test fun windows() {
    nextUp(listOf(train(startsIn = 121.min)), now, db, zone) shouldBe null
    nextUp(listOf(train(startsIn = 119.min)), now, db, zone)!!.label shouldBe "Next · train"
    nextUp(listOf(call(startsIn = 11.min)), now, none, zone) shouldBe null
    nextUp(listOf(call(startsIn = 9.min)), now, none, zone)!!.action shouldBe "Join"
    nextUp(listOf(place(startsIn = 59.min)), now, none, zone)!!.action shouldBe "Navigate"
    nextUp(listOf(place(startedAgo = 1.min)), now, none, zone) shouldBe null   // place shows until start
}
@Test fun onTheWay() {
    val t = nextUp(listOf(train(startedAgo = 60.min, lasts = 240.min, title = "Train to Hamburg Hbf")), now, db, zone)!!
    t.onTheWay shouldBe true; t.label shouldBe "On the way"; t.progress shouldBe 0.25f
    t.detail shouldStartWith "arrives "                                    // "arrives HH:mm · 3 h left"
}
@Test fun upcomingBeatsOngoing() {
    val ride = train(startedAgo = 60.min, lasts = 240.min); val c = call(startsIn = 5.min)
    nextUp(listOf(ride, c), now, db, zone)!!.kind shouldBe CALL
    nextUp(listOf(ride), now, db, zone)!!.kind shouldBe TRAIN
}
@Test fun brokenEndFallsBackOnlyWhenInvalid() {
    val broken = train(startedAgo = 20.min, lasts = 0.min)
    nextUp(listOf(broken), now, db, zone)!!.onTheWay shouldBe false
    nextUp(listOf(train(startedAgo = 31.min, lasts = 0.min)), now, db, zone) shouldBe null
    nextUp(listOf(call(startedAgo = 11.min, lasts = 10.min)), now, none, zone) shouldBe null   // valid short call ended
}
@Test fun sameMinuteTripWins() { nextUp(listOf(call(startsIn = 5.min), train(startsIn = 5.min)), now, db, zone)!!.kind shouldBe TRAIN }
@Test fun targets() {
    nextUp(listOf(train(startsIn = 30.min)), now, db, zone)!!.open shouldBe NextOpen.Link(Target.Link(LinkTemplate.DB_JOURNEYS, ""))
    nextUp(listOf(train(startsIn = 30.min, id = 7)), now, none, zone)!!.open shouldBe NextOpen.Event(7)
    nextUp(listOf(flight(startsIn = 60.min, id = 8)), now, none, zone)!!.open shouldBe NextOpen.Event(8)
    nextUp(listOf(place(startsIn = 30.min)), now, none, zone)!!.open shouldBe NextOpen.Link(Target.Link(LinkTemplate.MAPS_NAV, "Hauptstraße 5, 10115 Berlin"))
}
```

`db = setOf("de.hafas.android.db")`, `none = emptySet()`; helpers `ev/train/flight/call/place` build `CalEvent`s with generic titles.

- [ ] **Step 2: Run** `./gradlew :core:test --tests '*NextUpRulesTest*'` — Expected: FAIL.

- [ ] **Step 3: Implement `classify` and `nextUp`** in `NextUp.kt`. Values pinned by the spec:
  - Phrasings (case-insensitive, title starts with): train `Train to `, `Zug nach `; flight `Flight to `, `Flug nach `; car `Car rental`, `Rental car`, `Mietwagen`.
  - Train number (case-sensitive, title or location): `\b(ICE|IC|EC|EN|RE|RB|IR|RJ|NJ|TGV|FR|EST)\s?\d{1,5}\b`.
  - Flight number (case-sensitive): designator `[A-Z]{2}|[A-Z][0-9]|[0-9][A-Z]` + optional space + `\d{1,4}`, **and** the title has `→`, `->`, ` to ` or ` nach `.
  - Call: first URL in location then description for which `callHost` is non-null.
  - Place: location not a URL, contains a letter and a digit.
  - Order of checks: train, flight, car, call, place.
  - Windows (before start → until): TRAIN 120 min → end; FLIGHT 180 min → end; CAR 60 min → start; CALL 10 min → end; PLACE 60 min → start. Invalid end (end ≤ start): until start + 30 min, never "On the way".
  - Pick: open windows; any with `begin > now` → earliest `begin` (same minute: TRAIN/FLIGHT/CAR > CALL > PLACE); else ongoing → latest `begin`.
  - Copy: label `Next · train|flight|car` / `On the way` (trips, now in [begin, end)) / `Next · HH:mm` (calls, places); title for trips = `[number ]HH:mm → <destination>` (destination = title after the phrasing, else title), calls/places = event title; detail: trip before = `<location> · in N min` (location as written; `in N min` alone if blank), on the way = `arrives HH:mm · X h Y min left`, call = `<callHost> · in N min` (`now` once started), place/car = location.
  - Actions: TRAIN with DB installed `Open trip` (Link DB_JOURNEYS, fallbackPkg DB), otherwise `Open event`; FLIGHT `Open event`; CAR `Navigate` (MAPS_NAV) when location non-blank else `Open event`; CALL `Join`; PLACE `Navigate`.

- [ ] **Step 4: Run** `./gradlew :core:test --tests '*NextUpRulesTest*'` — Expected: PASS.

- [ ] **Step 5: Commit** `git commit -m "Next-up rules: classify calendar events and pick the one to show"`

---

### Task 3: Calendar reader (own calendars only)

**Files:**
- Create: `misura-app/app/src/main/kotlin/com/misura/phone/nextup/NextUpCalendar.kt`
- Test: `misura-app/app/src/test/kotlin/com/misura/phone/nextup/NextUpCalendarTest.kt` (Robolectric with a fake `ContentProvider` registered for `CalendarContract.AUTHORITY`)

**Interfaces:**
- Produces: `class NextUpCalendar(ctx: Context) { fun events(now: Long): List<CalEvent>; fun observe(onChange: () -> Unit): () -> Unit }` (returns an unregister function).

- [ ] **Step 1: Failing tests:** `deniedPermissionGivesNothing` (no grant → `events` = empty, no exception); `onlyOwnCalendars` (calendar with `OWNER_ACCOUNT ≠ ACCOUNT_NAME` dropped; `VISIBLE=0` dropped); `declinedAndAllDayDropped` (self attendee `STATUS_DECLINED`, `ALL_DAY=1` dropped); `rangeIsLookBackAndAhead` (query `Instances` with [now − LOOK_BACK_MS, now + LOOK_AHEAD_MS]); `descriptionIsRead`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*NextUpCalendarTest*'` — Expected: FAIL.
- [ ] **Step 3: Implement.** Query `CalendarContract.Instances` (projection: `EVENT_ID, TITLE, EVENT_LOCATION, DESCRIPTION, BEGIN, END, ALL_DAY, CALENDAR_ID, SELF_ATTENDEE_STATUS`); own calendars from `Calendars` (`OWNER_ACCOUNT = ACCOUNT_NAME AND VISIBLE = 1`); permission checked like `hands/Calendar.kt:66`; any `SecurityException` → empty. `observe` registers a `ContentObserver` on `CalendarContract.CONTENT_URI` (descendants).
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Read the owner's own calendar for the next-up tile"`

---

### Task 4: The tile, both looks

**Files:**
- Create: `misura-app/app/src/main/kotlin/com/misura/phone/screen/NextUpTile.kt`
- Modify: `misura-app/app/src/main/kotlin/com/misura/phone/cards/CardViews.kt` (tokens only if a needed one is missing: tile label colour = `text-2` in Misura / accent red in Nothing; tile corner)
- Test: `misura-app/app/src/test/kotlin/com/misura/phone/screen/NextUpTileTest.kt` (Robolectric, native graphics as in `NothingCardsTest`)

**Interfaces:**
- Consumes: `NextUp` (Task 2).
- Produces: `@Composable fun NextUpTile(n: NextUp, mark: (@Composable () -> Unit)?, onOpen: () -> Unit, modifier: Modifier = Modifier)`.

- [ ] **Step 1: Failing tests:** `drawsInBothLooks` (for each `Look`: label, title, detail and the action button text are on screen; Nothing label upper-case, Misura not); `nothingLabelIsAccent` (Nothing: label colour = accent red; Misura: `text-2`); `progressHasANowMarker` (on the way: strip shown, exactly one accent segment); `oneLineEachAt130PercentText` (long destination and detail each stay one line with "…", tile height equal for short and long text, as `NothingCardsTest` checks cards).
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*NextUpTileTest*'` — Expected: FAIL.
- [ ] **Step 3: Implement** per spec "What it looks like": card surface + card radius of the look (`MisuraSurface` rules), top row label + mark, title (Misura `T.who`/Jost 17/700; Nothing Geist 600), bottom row detail or progress + `MButton(action, Kind.Forward)`; progress = done `text`, remaining dark, now = accent; the whole tile is not clickable, the button is.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Draw the next-up tile in both looks"`

---

### Task 5: Home wiring, fit, tap, swipe

**Files:**
- Modify: `misura-app/app/src/main/kotlin/com/misura/phone/HomeScreen.kt` (`Home(...)` ~960–1040: new `nextUp: NextUp?`, `onNextUp`, `onHideNextUp` params; tile after the date; host ~525 reads it)
- Create: `misura-app/app/src/main/kotlin/com/misura/phone/nextup/NextUpHidden.kt` (prefs set of `"$eventId:$begin"`, entries older than 2 days pruned on write)
- Test: `misura-app/app/src/androidTest/kotlin/com/misura/phone/screen/HomeNextUpTest.kt` (emulator, pattern of `HomeShortcutsTest`)

**Interfaces:**
- Consumes: `NextUpCalendar` (Task 3), `nextUp` (Task 2), `NextUpTile` (Task 4), `ShortcutLauncher.open(target, bringParked)`.

- [ ] **Step 1: Failing route tests** (real Home, a local calendar on the emulator inserted through `CalendarContract` as a sync adapter for `ACCOUNT_TYPE_LOCAL`, a recording launcher like `HomeShortcutsTest`):
  - `trainEventShowsTileAndOpensJourneys`: event "Train to Hamburg Hbf" in 60 min, DB package faked installed → tile shows "Next · train"; tap "Open trip" → launcher got `Target.Link(DB_JOURNEYS, "")`.
  - `trainTapFallsBackToApp`: link start fails → launcher then gets `Target.App("de.hafas.android.db")`; no DB installed → calendar event view intent for the event id.
  - `callShowsTenMinutesBefore`: event with a Meet link in 5 min → "Join" opens `CALL_JOIN`.
  - `nothingQualifiesHomeUnchanged`: only a plain event → no tile; Home's node tree equals the no-calendar case.
  - `swipeHidesForThatEventOnly`: swipe tile → gone, survives Home recreation; a second event's tile still shows.
  - `tileYieldsFirst`: font scale 1.3, small window with 3 shortcuts → tile hidden, clock/date/shortcuts as without a tile.
  - `permissionRevokedNoTile`.
- [ ] **Step 2: Run** `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.misura.phone.screen.HomeNextUpTest` on `emulator-5554` — Expected: FAIL (never on the owner's phone: no instrumentation there).
- [ ] **Step 3: Implement.** Host: `produceState<NextUp?>` keyed on `now / 60_000`, the observer counter and the resumed lifecycle; reads on `Dispatchers.IO`; nothing while not resumed. In `Home`: show the tile only if `maxHeight − header − earlierReserve − visible lines − tileHeight ≥ 16.u` (tile measured with `heightOf` of label + title + detail + paddings); it never changes `homeFit` inputs. Tap: `open(link)`; if false and `fallbackPkg != null` → `open(Target.App(fallbackPkg))`; `NextOpen.Event(id)` → `Intent(ACTION_VIEW, ContentUris.withAppendedId(Events.CONTENT_URI, id))`. Swipe: reuse `TaskLine`'s swipe-to-remove gesture (extract the modifier if it is inline) → `NextUpHidden.hide(eventId, begin)`; hidden keys filtered before `nextUp`.
- [ ] **Step 4: Run** the connected test class (green) and `./gradlew :app:testDebugUnitTest` (no regressions, incl. `HomeRefreshTest`).
- [ ] **Step 5: Commit** `git commit -m "Show the next-up tile on Home under the clock"`

---

### Task 6: Docs, M0 task

**Files:**
- Modify: `docs/SYSTEM.md` (decision log entry 8 Dec + Home section: the tile, rules, limits), `docs/design/design-system.md` (§2 orange job "current position on a progress strip"; §13 Nothing red job "a widget's header label" and the tile component; §13 **two-looks rule**: new UI through tokens, per-look branches listed here, both looks in every mockup and test), `CLAUDE.md` (one line: "UI changes cover both looks; see design-system §13"), `docs/M0.md` (hand task 47).

- [ ] **Step 1: Write** the entries. M0 task 47: "Next-up tile (both looks)": add events in the phone's calendar: "Train to <any station>" starting in 90 min with a station as location, an event with a Meet link in 8 min, one with a street address in 45 min → Home shows only the call tile (next to start) with "Join"; after the call window the train tile with "Open trip" opening DB Navigator's Journeys (or the app if no journeys link); swipe hides it, the place tile then shows "Navigate"; switch Look and repeat the check; with the calendar permission off no tile.
- [ ] **Step 2: Run** `python3 scripts/build-mockups.py docs/design && python3 scripts/build-mockups.py docs/design 3a && python3 scripts/publish-system.py` — Expected: no errors; review `build/system.html` (not committed).
- [ ] **Step 3: Run** `python3 scripts/check-oss.py` — Expected: PASS.
- [ ] **Step 4: Commit** `git commit -m "Document the next-up tile, accent jobs and the two-looks rule"`

---

### Task 7: Independent review and phone

- [ ] **Step 1: Astra overfit review** of `core/nextup/NextUp.kt` + tests (owner asked 8 Dec): brief = product context, accepted limits from the spec, "judgment not guardrails"; triage findings into fixes (likely/harmful) or accepted limits in SYSTEM.md.
- [ ] **Step 2: Codex (Sol) review** of the branch diff; ask which production path the tests skip; fix, re-check.
- [ ] **Step 3: Full checks:** `./gradlew :core:test :app:testDebugUnitTest`, the connected class on the emulator, `check-oss.py`.
- [ ] **Step 4: Phone:** install, full `bash scripts/m0.sh` (compare with the last run), hand task 47 in both looks; record results and limits in SYSTEM.md.
- [ ] **Step 5: PR** (owner merges after his OK).
