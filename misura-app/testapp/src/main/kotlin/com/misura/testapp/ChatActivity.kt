package com.misura.testapp

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Fake chat screen built from classic views with resource ids, like WhatsApp's (id/entry, id/send).
 * testchat://chat/<name> opens that chat; no link shows the conversation list.
 */
class ChatActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); current = this; render(intent) }
    override fun onDestroy() { if (current === this) current = null; super.onDestroy() }

    /** What Enter does on the page in front (a form that submits on Enter, a search box); null = nothing. Wherever focus is. */
    private var onEnter: (() -> Unit)? = null
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val act = onEnter
        if (e.keyCode == KeyEvent.KEYCODE_ENTER && act != null) { if (e.action == KeyEvent.ACTION_UP) act(); return true }
        return super.dispatchKeyEvent(e)
    }
    /** The gate page's "Preview" button; [FlipReceiver] turns it into "Submit" in place, as a page can while the hand's model thinks. */
    private var flip: (() -> Unit)? = null
    /** Renames row A in place ([FlipReceiver] with swap=true), as a list can move another item under the same Delete. */
    private var swap: (() -> Unit)? = null
    /** Hides the open chat's status line in place ([FlipReceiver] with hush=true): the title re-centres in its bar, as WhatsApp's does. */
    private var hush: (() -> Unit)? = null
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); render(intent) }

    private fun render(i: Intent) {
        val name = i.data?.lastPathSegment
        if (name == null) showList() else showChat(name)
    }

    private fun showList() {
        city = "Berlin" // each run starts on the wrong city
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        col.addView(TextView(this).apply { text = "TestChat"; textSize = 22f })
        Chat.convs.values.forEach { c ->
            col.addView(TextView(this).apply { id = R.id.conv_name; text = c.sender; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showChat(c.sender) } })
        }
        // A plain page of things with photos, for the hand's item recording: two tiles, each a picture over a clickable block of words.
        col.addView(TextView(this).apply { text = "Shop"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showShop() } })
        // A scrolling list like a web shop's: photo left, words right, tiles run past the bottom of the screen. The twin page shows one title twice.
        col.addView(TextView(this).apply { text = "Tall shop"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showTall(false) } })
        col.addView(TextView(this).apply { text = "Tall shop twin"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showTall(true) } })
        // The approval gate's cases: buttons whose words change or run long, forms that act on Enter, two rows with the same Delete.
        col.addView(TextView(this).apply { text = "Gate page"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showGate() } })
        // A control whose node sits outside its parent's box, as Compose apps report (Spotify's play button under a 211 px top bar, 4 Dec).
        col.addView(TextView(this).apply { text = "Header page"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showHeader() } })
        col.addView(TextView(this).apply { text = "Note form"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showForm(search = false) } })
        col.addView(TextView(this).apply { text = "Search form"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showForm(search = true) } })
        // Browser-like cases: a field after 160 small labels, two forms with typed words, a table of numbered records.
        col.addView(TextView(this).apply { text = "Long form"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showLong() } })
        col.addView(TextView(this).apply { text = "Two forms"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showTwo() } })
        col.addView(TextView(this).apply { text = "Records"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showRecords() } })
        // A filter page like a sports-club app's: one filter sheet that changes nothing the goal needs, one that does.
        col.addView(TextView(this).apply { text = "Venues"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showVenues() } })
        onEnter = null; flip = null; swap = null
        setContentView(col)
    }

    /** "Status: …" says what the last effect was, so a test reads off the screen whether anything went out. */
    private fun status() = TextView(this).apply { id = R.id.status; text = "Status: none"; textSize = 16f; setPadding(0, 24, 0, 24) }

    /**
     * A short header whose node provider reports a "Shuffle" child far below the header's own box, like a Compose node outside its
     * parent's bounds. The finger lands on a plain view drawn there (kept out of the accessibility tree), which sets the status.
     */
    private fun showHeader() {
        val frame = android.widget.FrameLayout(this)
        val st = status()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 300, 32, 32); addView(st) }
        val pad = View(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { st.text = "Status: shuffled" }
        }
        val header = View(this)
        header.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun getAccessibilityNodeProvider(host: View) = object : android.view.accessibility.AccessibilityNodeProvider() {
                override fun createAccessibilityNodeInfo(id: Int): android.view.accessibility.AccessibilityNodeInfo? {
                    if (id == HOST_VIEW_ID) return android.view.accessibility.AccessibilityNodeInfo(host).also { host.onInitializeAccessibilityNodeInfo(it); it.addChild(host, 1) }
                    if (id != 1) return null
                    val at = IntArray(2).also { pad.getLocationOnScreen(it) }
                    return android.view.accessibility.AccessibilityNodeInfo(host, 1).apply {
                        setParent(host); packageName = this@ChatActivity.packageName; className = "android.view.View"
                        contentDescription = "Shuffle"; isClickable = true; isEnabled = true; isVisibleToUser = true
                        setBoundsInScreen(android.graphics.Rect(at[0], at[1], at[0] + pad.width, at[1] + pad.height))
                    }
                }
            }
        }
        frame.addView(header, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, 150))
        frame.addView(col, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        frame.addView(pad, android.widget.FrameLayout.LayoutParams(400, 200).apply { topMargin = 900; leftMargin = 300 })
        setContentView(frame)
    }

    private fun showGate() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        val st = status()
        col.addView(TextView(this).apply { text = "Gate"; textSize = 22f })
        val preview = Button(this).apply { text = "Preview"; isAllCaps = false; setOnClickListener { st.text = if (text == "Submit") "Status: submitted preview" else "Status: previewed" } }
        flip = { preview.text = "Submit" }
        col.addView(preview)
        // Words fill the first 120 characters; only the label says what it does.
        col.addView(Button(this).apply {
            text = "Read this whole line before you continue anywhere else on this page because it is long enough to fill every visible char"
            contentDescription = "Submit"; isAllCaps = false; setOnClickListener { st.text = "Status: submitted long" }
        })
        // A clickable labelled "Send invite" around a plain "Go"; a wordless clickable whose only words ("Share") sit left of its centre.
        col.addView(LinearLayout(this).apply {
            isClickable = true; contentDescription = "Send invite"; setPadding(0, 24, 0, 24); setOnClickListener { st.text = "Status: sent invite" }
            addView(TextView(context).apply { text = "Go"; textSize = 16f })
        })
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; isClickable = true; setPadding(0, 24, 0, 24); setOnClickListener { st.text = "Status: shared" }
            addView(TextView(context).apply { text = "Share"; textSize = 16f }); addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        listOf("A", "B").forEach { name ->
            col.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(TextView(context).apply { text = "Item $name"; textSize = 16f; if (name == "A") swap = { text = "Item C" } }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                // Pay goes out (asks first); Delete stays on the phone (no card since 1 Dec 2026).
                addView(Button(context).apply { text = "Pay"; isAllCaps = false; setOnClickListener { st.text = "Status: paid $name" } })
                addView(Button(context).apply { text = "Delete"; isAllCaps = false; setOnClickListener { st.text = "Status: deleted $name"; (parent as View).visibility = View.GONE } })
            })
        }
        col.addView(st)
        onEnter = null
        setContentView(col)
    }

    /** 160 small labels, then a focused field already holding words that Enter submits: past the hand's 150 screen lines. */
    private fun showLong() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        val st = status()
        val grid = android.widget.GridLayout(this).apply { columnCount = 16 }
        repeat(160) { k -> grid.addView(TextView(this).apply { text = "${k % 10}"; textSize = 8f; setPadding(6, 2, 6, 2) }) }
        col.addView(grid)
        val field = EditText(this).apply { id = R.id.note; hint = "Message"; isSingleLine = true; setText("DEMO") }
        col.addView(field); col.addView(st)
        onEnter = { st.text = "Status: submitted ${field.text}" }
        flip = null; swap = null
        setContentView(col)
        field.requestFocus()
    }

    /** Two forms, both with typed words; Enter submits the focused one. [FlipReceiver] moves focus to form B. */
    private fun showTwo() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        val st = status()
        col.addView(TextView(this).apply { text = "Replies"; textSize = 22f })
        val a = EditText(this).apply { hint = "Reply A"; isSingleLine = true; setText("yes to A") }
        val b = EditText(this).apply { hint = "Reply B"; isSingleLine = true; setText("yes to B") }
        // A focusable button: [FlipReceiver] swap=true moves focus onto it (Enter there would press it).
        val go = Button(this).apply { text = "Go on"; isAllCaps = false; isFocusableInTouchMode = true; setOnClickListener { st.text = "Status: went on" } }
        col.addView(a); col.addView(b); col.addView(go); col.addView(st)
        var sent = 0 // counts every submission, so a test sees one yes press Enter exactly once
        onEnter = { sent++; st.text = (if (b.hasFocus()) "Status: submitted B" else if (go.hasFocus()) "Status: went on" else "Status: submitted A") + " x$sent" }
        flip = { b.requestFocus() }; swap = { go.requestFocus() }
        setContentView(col)
        a.requestFocus()
    }

    /** Numbered records with a Delete each; [FlipReceiver] swap renames record 101 to 202 in place. */
    private fun showRecords() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        val st = status()
        col.addView(TextView(this).apply { text = "Records"; textSize = 22f })
        listOf("101", "102").forEach { n ->
            col.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                val label = TextView(context).apply { text = n; textSize = 16f }
                if (n == "101") swap = { label.text = "202" }
                addView(label, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(Button(context).apply { text = "Pay"; isAllCaps = false; setOnClickListener { st.text = "Status: paid ${label.text}" } })
            })
        }
        col.addView(st)
        onEnter = null; flip = null
        setContentView(col)
    }

    /** The category picked on the Venues page's Categories sheet (null = all). */
    private var category: String? = null
    /** The city the Venues page searches; starts somewhere else than the phone, as the account's city did. */
    private var city = "Berlin"

    /** Venues with two filter buttons. Workout Types opens a sheet whose Confirm comes straight back here, unchanged. */
    private fun showVenues() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        col.addView(TextView(this).apply { text = "Venues"; textSize = 22f })
        col.addView(TextView(this).apply { text = "Show gyms"; textSize = 14f; setOnClickListener { byDistance = false; showGyms() } }) // small, high: the page has no scroll
        // The city it searches, like a sports-club app stuck on the account's city: typing another one moves the list there.
        val where = TextView(this).apply { text = "Venues in $city"; textSize = 16f }
        col.addView(android.widget.EditText(this).apply { setText(city); hint = "City"; textSize = 16f; addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) { city = e.toString().trim(); where.text = "Venues in $city" }
            override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
        }) })
        col.addView(where)
        col.addView(TextView(this).apply { text = "Categories"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showSheet("Categories", listOf("Fitness", "Yoga"), checks = true) } })
        col.addView(TextView(this).apply { text = "Workout Types"; textSize = 18f; setPadding(0, 24, 0, 24); setOnClickListener { showSheet("Workout Types", listOf("On-site", "Live Online"), checks = false) } })
        col.addView(TextView(this).apply { id = R.id.status; text = "Status: ${category?.let { "$it only" } ?: "all venues"}"; textSize = 16f; setPadding(0, 24, 0, 24) })
        // A native switch: its on/off is the node's checked state, not part of its words.
        col.addView(android.widget.Switch(this).apply { text = "Open now"; textSize = 16f; setPadding(0, 24, 0, 24) })
        onEnter = null; flip = null; swap = null
        setContentView(col)
    }

    /**
     * A filter sheet built the way the sports-club app builds it: each row a wordless clickable around its title, with the state only in a
     * separate unclickable child's label; Confirm a wordless clickable around the word. Switch rows start on; check rows start unchecked.
     */
    private fun showSheet(title: String, rows: List<String>, checks: Boolean) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        col.addView(TextView(this).apply { text = title; textSize = 22f })
        val on = rows.associateWith { !checks }.toMutableMap()
        rows.forEach { name ->
            col.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; isClickable = true; setPadding(0, 24, 0, 24)
                val state = View(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }
                fun show() { state.contentDescription = if (checks) (if (on[name] == true) "Checked" else "Not checked") else "Filter is ${if (on[name] == true) "On" else "Off"}" }
                show()
                setOnClickListener { on[name] = on[name] != true; show() }
                addView(TextView(context).apply { text = name; textSize = 16f }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(state, LinearLayout.LayoutParams(96, 48))
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        col.addView(LinearLayout(this).apply {
            isClickable = true; setPadding(0, 24, 0, 24)
            setOnClickListener { if (checks) category = on.filterValues { it }.keys.firstOrNull(); showVenues() }
            addView(TextView(context).apply { text = "Confirm"; textSize = 16f })
        })
        onEnter = null; flip = null; swap = null
        setContentView(col)
    }

    /** One field that acts on Enter: a note form submits what was typed, a search box searches. */
    private fun showForm(search: Boolean) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        val st = status()
        col.addView(TextView(this).apply { text = if (search) "Find" else "Notes"; textSize = 22f })
        val field = EditText(this).apply { id = if (search) R.id.search_box else R.id.note; hint = if (search) "Search" else "Note"; isSingleLine = true }
        col.addView(field); col.addView(st)
        onEnter = { val t = field.text.toString(); if (t.isNotBlank()) { st.text = if (search) "Status: searched $t" else "Status: submitted $t"; if (!search) field.setText("") } }
        flip = null
        setContentView(col)
    }

    /**
     * A nearby list the way a sports-club app shows it: photo tiles with a distance, in the app's own order (not by distance), over about
     * four screens. The nearest one is on the second screen, one tile says two distances (which one is the user's is unknowable), one none.
     */
    private fun showGyms() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        val d = resources.displayMetrics.density
        col.addView(TextView(this).apply { text = "Gyms"; textSize = 22f; setPadding(0, 0, 0, 24) })
        // The app's own controls: a distance sort (the default order is not by distance) and "Near me", which asks Android for location
        // (a real permission question; the hand must never answer it). Small, on one row, so the first screen of tiles stays as it was.
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, 24)
            addView(TextView(context).apply { text = if (byDistance) "Sorted by distance" else "Sort: distance"; textSize = 14f; setPadding(0, 0, 48, 0); setOnClickListener { byDistance = true; showGyms() } })
            addView(TextView(context).apply { text = "Near me"; textSize = 14f; setOnClickListener { requestPermissions(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION), 1) } })
        })
        (if (byDistance) GYMS.sortedBy { (_, where) -> GYM_METRES[where] ?: Double.MAX_VALUE } else GYMS).forEachIndexed { k, (name, where) ->
            col.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(ImageView(context).apply { setBackgroundColor((0xFF224466 + k * 0x101010).toInt()); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }, LinearLayout.LayoutParams(MATCH_PARENT, (140 * d).toInt()))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL; isClickable = true
                    addView(TextView(context).apply { text = name; textSize = 16f }); addView(TextView(context).apply { text = where; textSize = 14f })
                })
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = (24 * d).toInt() })
        }
        onEnter = null; flip = null; swap = null
        setContentView(ScrollView(this).apply { addView(col) })
    }

    /** The Gyms page lists by distance after "Sort: distance" was tapped (until the page is opened afresh from Venues). */
    private var byDistance = false

    private fun showTall(twin: Boolean) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        val d = resources.displayMetrics.density
        col.addView(TextView(this).apply { text = "Lamps"; textSize = 22f; setPadding(0, 0, 0, 48) })
        // Fifth tile is "Gold lamp" too on the twin page. The sixth tile's photo runs past the bottom of the screen, its words do not.
        val lamps = listOf(Triple("Blue lamp", "12 €", 0xFF3355CC), Triple("Green lamp", "20 €", 0xFF33AA55), Triple("Red lamp", "30 €", 0xFFCC3333),
            Triple("Pink lamp", "40 €", 0xFFEE77AA), Triple(if (twin) "Gold lamp" else "Teal lamp", "45 €", 0xFF22AAAA), Triple("Gold lamp", "50 €", 0xFFDDAA22), Triple("Grey lamp", "60 €", 0xFF888888))
        lamps.forEach { (name, price, color) ->
            col.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(ImageView(context).apply { setBackgroundColor(color.toInt()); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }, LinearLayout.LayoutParams((120 * d).toInt(), (120 * d).toInt()))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL; isClickable = true; setPadding(24, 0, 0, 0)
                    addView(TextView(context).apply { text = name; textSize = 16f }); addView(TextView(context).apply { text = price; textSize = 14f })
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = (16 * d).toInt() })
        }
        setContentView(ScrollView(this).apply { addView(col) })
    }

    private fun showShop() {
        onEnter = null; flip = null
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        col.addView(TextView(this).apply { text = "Lamps"; textSize = 22f; setPadding(0, 0, 0, 48) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun tile(name: String, price: String, color: Int) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Without a label a plain picture is left out of the accessibility tree; real apps' photos are in it or not, per app.
            addView(ImageView(context).apply { setBackgroundColor(color); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }, LinearLayout.LayoutParams(MATCH_PARENT, (150 * resources.displayMetrics.density).toInt()))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; isClickable = true
                addView(TextView(context).apply { text = name; textSize = 16f }); addView(TextView(context).apply { text = price; textSize = 14f })
            })
        }
        row.addView(tile("Blue lamp", "12 €", 0xFF3355CC.toInt()), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = 24 })
        row.addView(tile("Red lamp", "30 €", 0xFFCC3333.toInt()), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = 24 })
        col.addView(row)
        setContentView(col)
    }

    companion object {
        /** Gyms page tiles, in the app's order. Nearest of the first screens is Gym Hall (400 m, fifth); Gym Twin says two distances; Gym Blank none; Gym Last (0.2 km) is past where a capped run looks. */
        val GYMS = listOf("Gym North" to "Fitness · 2.6 km", "Gym Park" to "Fitness · 1.8 km", "Gym Twin" to "Fitness · 1.2 km · 3 km to centre",
            "Gym River" to "Fitness · 3.4 km", "Gym Hall" to "Fitness · 400 m", "Gym Blank" to "Fitness", "Gym East" to "Fitness · 2,1 km",
            "Gym Tower" to "Fitness · 4.4 km", "Gym West" to "Fitness · 0.9 km", "Gym South" to "Fitness · 5 km", "Gym Lake" to "Fitness · 6.2 km",
            "Gym Hill" to "Fitness · 0.6 km", "Gym Far" to "Fitness · 7 km", "Gym Last" to "Fitness · 0.2 km")
        /** Each tile's distance in metres for the distance sort; a tile with two distances or none goes last, as an app can't place it either. */
        private val GYM_METRES = mapOf("Fitness · 2.6 km" to 2600.0, "Fitness · 1.8 km" to 1800.0, "Fitness · 3.4 km" to 3400.0, "Fitness · 400 m" to 400.0,
            "Fitness · 2,1 km" to 2100.0, "Fitness · 4.4 km" to 4400.0, "Fitness · 0.9 km" to 900.0, "Fitness · 5 km" to 5000.0, "Fitness · 6.2 km" to 6200.0,
            "Fitness · 0.6 km" to 600.0, "Fitness · 7 km" to 7000.0, "Fitness · 0.2 km" to 200.0)
        @Volatile var current: ChatActivity? = null; fun flipNow(rows: Boolean = false) { current?.let { a -> a.runOnUiThread { (if (rows) a.swap else a.flip)?.invoke() } } }
        fun hushNow() { current?.let { a -> a.runOnUiThread { a.hush?.invoke() } } } }

    private fun showChat(name: String) {
        onEnter = null; flip = null
        val conv = Chat.convs.values.firstOrNull { it.sender == name } ?: Chat.Conv(name, name).also { Chat.convs[name] = it }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 96, 32, 32) }
        val title = TextView(this).apply { id = R.id.conversation_title; text = name; textSize = 22f }
        hush = null
        val status = conv.status
        if (status == null) col.addView(title) else {
            // A title bar of fixed height, contents centred: when the status line goes, the title moves down to the middle.
            val sub = TextView(this).apply { text = status; textSize = 14f }
            col.addView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_VERTICAL; addView(title); addView(sub) },
                LinearLayout.LayoutParams(MATCH_PARENT, (64 * resources.displayMetrics.density).toInt()))
            hush = { conv.status = null; sub.visibility = View.GONE }
        }
        val msgs = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun fill() { msgs.removeAllViews(); conv.lines.forEach { l -> msgs.addView(TextView(this).apply { id = R.id.message_text; text = l.text; textSize = 16f }) } }
        fill()
        col.addView(ScrollView(this).apply { addView(msgs) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        // The unsent draft survives leaving the chat, as in WhatsApp: words left in the field are there next time.
        val entry = EditText(this).apply { id = R.id.entry; hint = "Message"; setText(conv.draft)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { conv.draft = s?.toString().orEmpty() }
            }) }
        val send = ImageButton(this).apply {
            id = R.id.send; contentDescription = "Send"; setImageResource(android.R.drawable.ic_menu_send)
            setOnClickListener {
                val t = entry.text.toString()
                if (t.isBlank()) return@setOnClickListener
                Chat.replied(this@ChatActivity, conv.key, t)
                entry.setText(""); fill()
            }
        }
        col.addView(LinearLayout(this).apply {
            addView(entry, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)); addView(send, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(col)
    }
}
