package com.phonedive.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private class Colors(night: Boolean) {
        val sky = Color.parseColor(if (night) "#0B1A33" else "#CFE5FB")
        val ground = Color.parseColor(if (night) "#13233F" else "#F4F9FE")
        val card = Color.parseColor(if (night) "#1C3054" else "#FFFFFF")
        val ink = Color.parseColor(if (night) "#EDF4FC" else "#12233D")
        val soft = Color.parseColor(if (night) "#A9BCD6" else "#4A5F7E")
        val edge = Color.parseColor(if (night) "#34507F" else "#C3D5E8")
        val action = Color.parseColor("#2563EB")
        val stop = Color.parseColor("#C2371C")
    }

    private lateinit var c: Colors
    private lateinit var guide: ParachuteView
    private lateinit var headline: TextView
    private lateinit var lastView: TextView
    private lateinit var setupBox: LinearLayout
    private lateinit var taskInput: EditText
    private lateinit var speakBtn: TextView
    private lateinit var startBtn: TextView
    private lateinit var keyInput: EditText
    private lateinit var urlInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var aiBox: LinearLayout
    private lateinit var scroll: ScrollView
    private var shownSetup = ""
    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 500) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        c = Colors(night)
        Prefs.updateDefaults(this)

        val col = column().apply { setPadding(dp(20), dp(20), dp(20), dp(32)) }

        // The guide shows the same face here as it does over other apps
        guide = ParachuteView(this, lively = true)
        col.addView(guide, LinearLayout.LayoutParams(dp(148), dp(148)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        headline = text("", 26f, c.ink, bold = true).apply { gravity = Gravity.CENTER_HORIZONTAL }
        col.addView(headline, wide(top = 8))
        lastView = text("", 15f, c.soft).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setTextIsSelectable(true)
        }
        col.addView(lastView, wide(top = 6))

        setupBox = column()
        col.addView(setupBox, wide(top = 16))

        // ---- Task ----
        taskInput = field("Open YouTube and search for Telugu Ramayana").apply {
            minLines = 2
            gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        col.addView(taskInput, wide(top = 16))

        val row = LinearLayout(this)
        speakBtn = button("Speak", filled = false) { onSpeak() }
        startBtn = button("Start", filled = true) { onStartTapped() }
        row.addView(speakBtn, LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(10) })
        row.addView(startBtn, LinearLayout.LayoutParams(0, dp(52), 1f))
        col.addView(row, wide(top = 10))

        // ---- Which language to listen for ----
        val langs = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        langs.addView(text("I speak", 15f, c.soft), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) })
        val langButtons = listOf("English" to "en-IN", "తెలుగు / Teglish" to "te-IN").map { (name, code) ->
            text(name, 15f, c.ink, bold = true).apply {
                gravity = Gravity.CENTER
                tag = code
                setPadding(dp(14), 0, dp(14), 0)
            }
        }
        fun showLang() {
            val now = Prefs.get(this, Prefs.KEY_VOICE, "en-IN")
            for (b in langButtons) {
                val on = b.tag == now
                b.background = if (on) pressable(c.action, 24) else pressable(c.card, 24, c.edge)
                b.setTextColor(if (on) Color.WHITE else c.ink)
                b.isSelected = on
            }
        }
        for (b in langButtons) {
            b.setOnClickListener { Prefs.set(this, Prefs.KEY_VOICE, b.tag as String); showLang() }
            langs.addView(b, LinearLayout.LayoutParams(-2, dp(48)).apply { marginEnd = dp(8) })
        }
        showLang()
        col.addView(langs, wide(top = 12))

        chips = LinearLayout(this)
        col.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }, wide(top = 12))

        // ---- Your own shortcuts ----
        col.addView(heading("My shortcuts"), wide(top = 28))
        col.addView(text("Give a long task a short name. Then just say the name.", 14f, c.soft), wide(top = 2))
        shortcutBox = column()
        col.addView(shortcutBox, wide(top = 4))
        val addBox = column()
        val nameInput = field("Name, like \"study mode\"").apply {
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val whatInput = field("Task, like \"turn on Do Not Disturb and open my notes app\"").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        addBox.addView(nameInput, wide(top = 8))
        addBox.addView(whatInput, wide(top = 8))
        addBox.addView(button("Save shortcut", filled = true) {
            val n = nameInput.text.toString().trim()
            val t = whatInput.text.toString().trim()
            if (n.isEmpty() || t.isEmpty()) toast("Fill in both boxes") else {
                Prefs.saveShortcuts(this, Prefs.shortcuts(this).filter { !it.first.equals(n, true) } + (n to t))
                nameInput.setText("")
                whatInput.setText("")
                addBox.visibility = View.GONE
                buildShortcuts()
            }
        }, wide(top = 8, height = 52))
        addBox.visibility = View.GONE
        col.addView(button("Add a shortcut", filled = false) {
            addBox.visibility = if (addBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }, wide(top = 8, height = 48))
        col.addView(addBox, wide())
        buildShortcuts()

        // ---- How it behaves ----
        col.addView(heading("How it behaves"), wide(top = 28))
        col.addView(toggle("Listen for \"Dive\"",
            "Say \"Dive\", wait until the parachute turns red, then say your task. Works in any app while " +
                "the phone is unlocked. Uses more battery.",
            Prefs.KEY_HANDS_FREE) { DiveService.instance?.setHandsFree(it) }, wide(top = 8))
        wakeView = text("", 14f, c.ink).apply { setPadding(dp(16), 0, dp(16), 0) }
        col.addView(wakeView, wide(top = 6))
        col.addView(toggle("Show the parachute",
            "Tap it and speak. Tap it again to stop. Drag to move it, hold to open this app.",
            Prefs.KEY_BUBBLE) { on ->
            DiveService.instance?.let { if (on) it.showBubble() else it.hideBubble() }
        }, wide(top = 8))
        col.addView(toggle("Say answers out loud",
            "Off: PhoneDive works silently, and answers to questions show on screen.",
            Prefs.KEY_SPEAK) {}, wide(top = 8))

        // ---- AI settings, folded away once they work ----
        aiBox = column()
        keyInput = field("Paste your Gemini API key").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.get(this@MainActivity, Prefs.KEY_API))
        }
        urlInput = field(Prefs.DEF_URL).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(Prefs.url(this@MainActivity))
        }
        modelInput = field(Prefs.DEF_MODEL).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(Prefs.model(this@MainActivity))
        }
        aiBox.addView(text("API key (stored only on this phone)", 14f, c.soft), wide(top = 8))
        aiBox.addView(keyInput, wide(top = 4))
        aiBox.addView(text("The two boxes below are already filled in for Gemini. Change them only for another AI service.",
            14f, c.soft), wide(top = 12))
        aiBox.addView(text("Server (any OpenAI-compatible address)", 14f, c.soft), wide(top = 12))
        aiBox.addView(urlInput, wide(top = 4))
        aiBox.addView(text("Model (must understand images)", 14f, c.soft), wide(top = 12))
        aiBox.addView(modelInput, wide(top = 4))
        aiBox.addView(button("Save", filled = true) { save(); toast("Saved"); refresh() }, wide(top = 12, height = 52))
        val speedView = text("", 14f, c.soft)
        aiBox.addView(button("Test AI speed", filled = false) { testSpeed(speedView) }, wide(top = 8, height = 52))
        aiBox.addView(speedView, wide(top = 6))
        aiBox.visibility = View.GONE

        val aiHead = heading("AI settings  ▾").apply {
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { showAi(aiBox.visibility != View.VISIBLE) }
        }
        aiHeading = aiHead
        col.addView(aiHead, wide(top = 16))
        col.addView(aiBox, wide())

        col.addView(text(
            "PhoneDive asks before it sends, pays or deletes, and never types passwords or OTPs. " +
                "While a task runs, screenshots go to the AI server set above.\n\n" +
                "Tip: add the PhoneDive tile to your quick settings to start it from anywhere.",
            14f, c.soft), wide(top = 20))

        scroll = ScrollView(this).apply {
            isFillViewport = true
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(c.sky, c.ground))
            addView(col)
        }
        setContentView(scroll)
        window.statusBarColor = c.sky
        window.navigationBarColor = c.ground
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.decorView.post {
            window.insetsController?.setSystemBarsAppearance(if (night) 0 else light, light)
        }
    }

    private lateinit var chips: LinearLayout
    private lateinit var shortcutBox: LinearLayout
    private var shownChips = ""
    private lateinit var wakeView: TextView
    private lateinit var aiHeading: TextView

    override fun onResume() {
        super.onResume()
        ui.post(tick)
    }

    override fun onPause() {
        ui.removeCallbacks(tick)
        super.onPause()
    }

    // ---------------- What the screen shows ----------------

    /** Optional, and asked only once. */
    private fun wantsContacts() = !People.allowed(this) && Prefs.get(this, Prefs.KEY_CONTACTS_ASKED).isEmpty()

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun refresh() {
        val svc = DiveService.instance
        val key = Prefs.get(this, Prefs.KEY_API).isNotBlank()
        val left = listOf(key, hasMic(), svc != null).count { !it }
        val running = svc?.isRunning == true
        val listening = svc?.isListening == true
        val last = Prefs.get(this, Prefs.KEY_LAST)

        val mood = when {
            running -> Mood.THINKING
            listening -> Mood.LISTENING
            left == 0 && last.startsWith("✅") -> Mood.DONE
            else -> Mood.IDLE
        }
        if (guide.mood != mood) guide.mood = mood
        put(headline, when {
            running -> "Working on it"
            listening -> "Listening"
            left > 0 -> if (left == 1) "One step left" else "$left steps to set up"
            else -> "What should I do?"
        })
        val stats = Prefs.get(this, Prefs.KEY_STATS)
        put(lastView, if (left > 0) "" else if (stats.isEmpty() || running) last else "$last\n$stats")
        lastView.visibility = if (lastView.text.isEmpty()) View.GONE else View.VISIBLE
        val startText = if (running) "Stop" else "Start"
        if (startBtn.text.toString() != startText) {
            startBtn.text = startText
            startBtn.background = pressable(if (running) c.stop else c.action, 16)
        }
        put(speakBtn, if (listening) "Listening…" else "Speak")

        put(wakeView, svc?.wakeStatus.orEmpty())
        wakeView.visibility = if (wakeView.text.isEmpty()) View.GONE else View.VISIBLE
        if (guide.painter.awake != !svc?.wakeStatus.isNullOrEmpty()) guide.painter.awake = !guide.painter.awake

        buildChips()

        val now = "$key ${hasMic()} ${svc != null} ${wantsContacts()}"
        if (now != shownSetup) { shownSetup = now; buildSetup(key, svc != null) }
    }

    private fun put(v: TextView, t: String) { if (v.text.toString() != t) v.text = t }

    /** Your recent tasks first, then examples. Tap one to put it in the task box. */
    private fun buildChips() {
        val examples = listOf(
            "What's on my screen?", "Turn on dark mode", "Set an alarm for 6 am",
            "Search biryani recipe on YouTube", "Turn on the torch"
        )
        val all = (Prefs.recent(this).take(5) + examples).distinctBy { it.lowercase() }
        if (all.toString() == shownChips) return
        shownChips = all.toString()
        chips.removeAllViews()
        for (t in all) {
            chips.addView(text(if (t.length > 40) t.take(38) + "…" else t, 14f, c.ink).apply {
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = pressable(c.card, 24, c.edge)
                setOnClickListener { taskInput.setText(t); taskInput.setSelection(t.length) }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
    }

    private fun buildShortcuts() {
        shortcutBox.removeAllViews()
        for ((name, task) in Prefs.shortcuts(this)) {
            val words = column()
            words.addView(text(name, 16f, c.ink, bold = true))
            words.addView(text(task, 14f, c.soft))
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(8), dp(12))
                background = pressable(c.card, 16, c.edge)
                setOnClickListener { begin(name) }
            }
            row.addView(words, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(text("Remove", 14f, c.soft).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener {
                    Prefs.saveShortcuts(this@MainActivity, Prefs.shortcuts(this@MainActivity).filter { it.first != name })
                    buildShortcuts()
                }
            }, LinearLayout.LayoutParams(-2, dp(48)))
            shortcutBox.addView(row, wide(top = 8))
        }
    }

    /** Only the steps that are still missing. */
    private fun buildSetup(key: Boolean, on: Boolean) {
        setupBox.removeAllViews()
        if (!key) step("Add your AI key", "Get a free Gemini key at aistudio.google.com/apikey, then paste it here.", "Add key") {
            showAi(true)
            scroll.post { scroll.smoothScrollTo(0, aiHeading.top) }
            keyInput.requestFocus()
        }
        if (!hasMic()) step("Allow the microphone", "So you can speak your tasks.", "Allow") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 9)
        }
        if (!on) {
            step("Turn on PhoneDive in Accessibility", "This lets it see the screen and tap for you.", "Open") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            step("Is that switch greyed out?", "In App info, tap ⋮, then Allow restricted settings.", "App info") {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
        if (key && on && hasMic() && wantsContacts())
            step("Faster WhatsApp messages (optional)", "Allow contacts to open the right chat at once. The list stays on this phone.", "Allow") {
                requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 10)
            }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 10) {
            if (results.isEmpty()) return // closed without an answer
            Prefs.set(this, Prefs.KEY_CONTACTS_ASKED, "1")
            if (!People.allowed(this)) toast("OK. You can still allow Contacts later in App info.")
            return
        }
        if (hasMic()) {
            DiveService.instance?.setHandsFree(Prefs.get(this, Prefs.KEY_HANDS_FREE, "1") == "1")
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            // Android won't ask again: send the user to the right page
            toast("Allow Microphone under Permissions")
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun showAi(on: Boolean) {
        aiBox.visibility = if (on) View.VISIBLE else View.GONE
        aiHeading.text = if (on) "AI settings  ▴" else "AI settings  ▾"
    }

    // ---------------- Actions ----------------

    private fun ready(needMic: Boolean): DiveService? {
        val svc = DiveService.instance
        val missing = when {
            Prefs.get(this, Prefs.KEY_API).isBlank() -> "Add your AI key first"
            needMic && !hasMic() -> "Allow the microphone first"
            svc == null -> "Turn on PhoneDive in Accessibility first"
            else -> return svc
        }
        toast(missing)
        scroll.smoothScrollTo(0, 0)
        return null
    }

    private fun onSpeak() {
        save()
        ready(needMic = true)?.listenNow()
    }

    private fun onStartTapped() {
        val running = DiveService.instance
        if (running?.isRunning == true) { running.stopTask(); return }
        save()
        val task = taskInput.text.toString().trim()
        if (task.isEmpty()) { toast("Type a task, or tap Speak"); return }
        begin(task)
    }

    private fun begin(task: String) {
        val svc = ready(needMic = false) ?: return
        val onlyAnswered = svc.startTask(task)
        if (!onlyAnswered) moveTaskToBack(true) // get out of the way so PhoneDive can use other apps
    }

    /** Times the AI models on this phone's internet and switches to a clearly faster one. */
    private fun testSpeed(out: TextView) {
        if (testing) return
        save()
        val key = Prefs.get(this, Prefs.KEY_API)
        if (key.isBlank()) { toast("Add your AI key first"); return }
        testing = true
        val url = Prefs.url(this)
        val mine = Prefs.model(this)
        val others = when {
            url.contains("googleapis.com") -> listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
            url.contains("openrouter.ai") -> listOf("google/gemini-3.5-flash-lite", "google/gemini-3.1-flash-lite")
            else -> emptyList()
        }
        out.text = "Testing… this takes up to a minute."
        Thread {
            val times = (listOf(mine) + others).distinct().map { it to LlmClient.timeOne(url, key, it) }
            ui.post {
                testing = false
                val lines = times.joinToString("\n") { (m, ms) ->
                    if (ms == null) "$m: didn't answer" else "$m: %.1f seconds per step".format(ms / 1000.0)
                }
                val now = times.first().second
                val best = times.filter { it.second != null }.minByOrNull { it.second!! }
                val better = best != null && best.first != mine && (now == null || best.second!! < now * 0.75)
                if (better) {
                    modelInput.setText(best!!.first)
                    save()
                }
                out.text = lines + "\n" + when {
                    best == null -> "None of them answered. Check your key and internet, or wait a minute."
                    better -> "Switched to ${best.first}, the fastest one."
                    else -> "You're already using the best choice."
                }
            }
        }.start()
    }

    private var testing = false

    private fun save() {
        Prefs.saveAi(this, keyInput.text.toString(), urlInput.text.toString(), modelInput.text.toString())
        // Show what was really saved, in case the server was matched to the key
        if (urlInput.text.toString() != Prefs.url(this)) urlInput.setText(Prefs.url(this))
        if (modelInput.text.toString() != Prefs.model(this)) modelInput.setText(Prefs.model(this))
    }

    // ---------------- Building blocks ----------------

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun wide(top: Int = 0, height: Int = -2) =
        LinearLayout.LayoutParams(-1, if (height > 0) dp(height) else height).apply { topMargin = dp(top) }

    private fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
        setLineSpacing(0f, 1.12f)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun heading(t: String) = text(t, 18f, c.ink, bold = true)

    private fun shape(color: Int, radius: Int, edge: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (edge != null) setStroke(dp(1), edge)
    }

    private fun pressable(color: Int, radius: Int, edge: Int? = null) =
        RippleDrawable(ColorStateList.valueOf(0x33808080), shape(color, radius, edge), null)

    private fun button(t: String, filled: Boolean, onClick: () -> Unit) =
        text(t, 17f, if (filled) Color.WHITE else c.ink, bold = true).apply {
            gravity = Gravity.CENTER
            background = if (filled) pressable(c.action, 16) else pressable(c.card, 16, c.edge)
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun field(hintText: String) = EditText(this).apply {
        hint = hintText
        textSize = 17f
        setTextColor(c.ink)
        setHintTextColor(c.soft)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = shape(c.card, 16, c.edge)
    }

    private fun step(title: String, why: String, action: String, onClick: () -> Unit) {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(12), dp(12))
            background = shape(c.card, 16, c.edge)
        }
        val words = column()
        words.addView(text(title, 16f, c.ink, bold = true))
        words.addView(text(why, 14f, c.soft))
        row.addView(words, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button(action, filled = true, onClick).apply {
            textSize = 15f
            setPadding(dp(16), 0, dp(16), 0)
        }, LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(12) })
        setupBox.addView(row, wide(top = 8))
    }

    private fun toggle(title: String, why: String, key: String, onChange: (Boolean) -> Unit): View {
        val sw = Switch(this).apply {
            isChecked = Prefs.get(this@MainActivity, key, if (key == Prefs.KEY_SPEAK) "0" else "1") == "1"
            contentDescription = title
            setOnCheckedChangeListener { _, on ->
                Prefs.set(this@MainActivity, key, if (on) "1" else "0")
                onChange(on)
            }
        }
        val words = column()
        words.addView(text(title, 16f, c.ink, bold = true))
        words.addView(text(why, 14f, c.soft))
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = pressable(c.card, 16, c.edge)
            addView(words, LinearLayout.LayoutParams(0, -2, 1f))
            addView(sw, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
            setOnClickListener { sw.toggle() }
        }
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
}
