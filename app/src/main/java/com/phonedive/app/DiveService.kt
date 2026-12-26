package com.phonedive.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.GestureDescription
import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One thing on screen the AI can refer to by number. */
data class El(
    val id: Int,
    val node: AccessibilityNodeInfo,
    val rect: Rect,
    val label: String,
    val kind: String
)

/**
 * The accessibility service: it can see the screen (screenshot + UI tree),
 * tap/type/scroll in other apps, and shows a floating status bar with Stop.
 */
class DiveService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: DiveService? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var overlay: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var statusText: TextView? = null
    private var allowBtn: Button? = null
    private var stopBtn: Button? = null

    @Volatile private var agent: DiveAgent? = null
    @Volatile private var confirmLatch: CountDownLatch? = null
    @Volatile private var confirmAnswer = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        buildOverlay()
        if (Prefs.get(this, Prefs.KEY_BUBBLE, "1") == "1") showBubble()
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, f, Context.RECEIVER_EXPORTED)
            else registerReceiver(screenReceiver, f)
        } catch (_: Exception) {}
        setUpVoice()
        screenOn = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive && !isLocked()
        setHandsFree(Prefs.get(this, Prefs.KEY_HANDS_FREE, "1") == "1")
    }

    private fun isLocked() = (getSystemService(KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    // Hands-free listening pauses while the screen is off (saves battery)
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    if (asking) { dictation = null; hideOverlay() } else endDictation()
                    stopListening()
                }
                // Without a lock (or still unlocked), Android sends only SCREEN_ON
                Intent.ACTION_SCREEN_ON -> if (!isLocked()) { screenOn = true; resumeHandsFree() }
                Intent.ACTION_USER_PRESENT -> { screenOn = true; resumeHandsFree() } // unlocked
            }
        }
    }

    @Volatile private var lastChange = 0L
    @Volatile private var lastWindow = 0L // when another screen last appeared
    @Volatile private var openedAt = 0L   // when PhoneDive last opened something

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName == packageName) return
        lastChange = SystemClock.uptimeMillis()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) lastWindow = lastChange
    }

    /** Screen-change events are only needed during a task; otherwise they would waste battery. */
    fun watchScreen(on: Boolean) = main.post {
        try {
            serviceInfo = serviceInfo?.apply {
                eventTypes = if (on) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_SCROLLED
                else AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            } ?: return@post
        } catch (_: Exception) {}
    }

    /** Waits until the screen has been still for a moment: at least [min] ms, at most [max] ms. */
    fun settle(min: Long, max: Long) {
        val start = SystemClock.uptimeMillis()
        Thread.sleep(min)
        while (SystemClock.uptimeMillis() - start < max && SystemClock.uptimeMillis() - lastChange < 180) Thread.sleep(30)
    }

    /** Waits for the app that was just opened to show up (the old screen stays for a moment), then to be still. */
    fun settleOpened() {
        val end = openedAt + 1800
        while (lastWindow < openedAt && SystemClock.uptimeMillis() < end) Thread.sleep(30)
        settle(150, 1000)
    }

    private fun open(i: Intent) {
        openedAt = SystemClock.uptimeMillis()
        startActivity(i)
    }

    fun isCurrent(a: DiveAgent) = agent === a

    /** True when a newer task has taken over from [a]. */
    fun isReplaced(a: DiveAgent) = agent != null && agent !== a

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        stopTask()
        handsFree = false
        stopListening()
        resetRecognizer()
        hush()
        tts?.shutdown()
        tts = null
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        hideBubble()
        removeOverlay()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    // ---------------- Task control ----------------

    private var quickTask = ""
    @Volatile private var lastTask = ""
    @Volatile private var lastResult = ""
    @Volatile private var lastEnded = 0L

    /** Starts listening for a task right away (used by the app's Speak button and the quick tile). */
    fun listenNow(delayMs: Long = 0) {
        main.postDelayed({ if (!isRunning) startListening(direct = true) }, delayMs)
    }

    val isListening: Boolean get() = listening && directMode

    val isRunning: Boolean get() = agent?.isAlive == true || worker?.isAlive == true

    /** Returns true if it only answered a question, so the app can stay open to show it. */
    fun startTask(said: String, needsAi: Boolean = false): Boolean {
        agent?.cancel()
        worker?.interrupt()
        worker = null
        dictation = null
        Prefs.addRecent(this, said)
        Prefs.set(this, Prefs.KEY_STATS, "")
        val task = Prefs.expand(this, said) // your own shortcuts
        // Simple things are done right here, without the AI
        val quick = if (needsAi) null else QuickCommands.parse(task)
        if (quick is Quick.Note) {
            agent = null
            quickTask = task
            main.post { hush(); if (quick.text.isEmpty()) startDictation(quick.here) else writeNote(quick.text) }
            return false
        }
        if (quick is Quick.Message && whatsApp() != null) {
            agent = null
            quickTask = task
            Prefs.set(this, Prefs.KEY_LAST, "▶ $task")
            main.post { hush(); hideOverlay(); stopListening() }
            work { messageTo(quick, task) }
            return false
        }
        val answer = quick?.let { QuickCommands.answer(this, task, it) }
        main.post { hideOverlay() } // an answer that is still showing
        if (answer != null) {
            agent = null
            hush()
            stopListening()
            quickTask = task
            Prefs.set(this, Prefs.KEY_STATS, "Done on your phone, without AI")
            finish("✅ $answer")
            return quick == Quick.Battery || quick == Quick.Time
        }
        // Remember the last task for a few minutes, so "now play the first one" makes sense
        val recent = lastTask.isNotBlank() && SystemClock.elapsedRealtime() - lastEnded < 5 * 60_000L
        // Open the app (or the search) right now, so the AI starts on the right screen
        val first = if (!needsAi) QuickCommands.headStart(task)
            else if (QuickCommands.message(task) != null) Quick.OpenApp("whatsapp") else null
        val begun = first?.takeIf { canDo(it) }?.let { q ->
            QuickCommands.answer(this, task, q)?.let {
                when (q) {
                    is Quick.YouTube -> "Opened YouTube search results for \"${q.query}\""
                    is Quick.OpenApp -> "Opened the app ${q.name}"
                    else -> null
                }
            }
        }.orEmpty()
        val a = DiveAgent(this, task, if (recent) "$lastTask → $lastResult" else "", begun)
        agent = a
        main.post { hush(); stopListening() } // don't talk or listen while working
        Prefs.set(this, Prefs.KEY_LAST, "▶ $task")
        main.post { setBubbleState(Mood.THINKING) }
        a.start()
        return false
    }

    /** False when a command names an app that isn't on this phone. */
    private fun canDo(q: Quick) = when (q) {
        is Quick.OpenApp -> findApp(q.name) != null
        is Quick.Message -> q.who.isBlank() || People.find(People.all(this), q) != null
        else -> true
    }

    fun stopTask() {
        answerConfirm(false)
        agent?.cancel()
        worker?.interrupt()
    }

    // ---------------- WhatsApp messages, without the AI ----------------

    /** PhoneDive's own background work, which Stop ends like an AI task. */
    private class Worker(work: Runnable) : Thread(work, "Worker")

    @Volatile private var worker: Worker? = null

    private fun work(block: () -> Unit) {
        worker?.interrupt()
        val w = Worker {
            try { block() }
            catch (_: InterruptedException) { finish("⏹ Stopped.") }
            catch (e: Exception) { finish("That didn't work: ${e.message ?: e.javaClass.simpleName}") }
        }
        worker = w
        main.post { setBubbleState(Mood.THINKING) }
        w.start()
    }

    private fun whatsApp() = listOf("com.whatsapp", "com.whatsapp.w4b")
        .firstOrNull { packageManager.getLaunchIntentForPackage(it) != null }

    // Who the message being asked for is for
    private var toPerson = People.Person("", "")

    private fun messageTo(q: Quick.Message, task: String) {
        if (q.who.isBlank()) { main.post { askFor(Dictation.WHO) }; return }
        val found = People.find(People.all(this), q)
        if (found == null) {
            // A group, a name that isn't in the contacts, or contacts aren't allowed: the AI looks in WhatsApp
            val name = q.said.ifEmpty { q.who }
            if (q.text.isBlank() && name.count { it == ' ' } < 2) main.post { toPerson = People.Person(name, ""); askFor(Dictation.TEXT) }
            else main.post { startTask(task, needsAi = true) }
            return
        }
        val (people, text) = found
        if (people.size > 5) { finish("${people.size} of your contacts match that name. Say the full name."); return }
        val to = if (people.size == 1) people[0]
            else people.getOrNull(choose("Who is it for?", people.map { "${it.name} · …${it.number.takeLast(4)}" }))
        when {
            to == null -> finish("⏹ Stopped.")
            text.isBlank() -> main.post { toPerson = to; askFor(Dictation.TEXT) }
            else -> sendTo(to, text)
        }
    }

    /** Opens the chat with the words filled in, asks you, presses Send, and checks that the message left the box. */
    private fun sendTo(to: People.Person, text: String) {
        val app = whatsApp() ?: run { finish("WhatsApp isn't on this phone."); return }
        try {
            // CLEAR_TASK: an old chat or pop-up must not be in the way
            open(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/${to.number}?text=${Uri.encode(text)}"))
                .setPackage(app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        } catch (_: android.content.ActivityNotFoundException) {
            finish("WhatsApp couldn't open the chat with ${to.name}."); return
        }
        fun ready() = messageBox(app)?.takeIf { !it.isShowingHintText && plain(it.text) == plain(text) }
        if (waitFor(8000) { ready() } == null) {
            finish(if (plain(messageBox(app)?.text).contains(plain(text))) "There's an older unsent message in that chat, so I didn't send. Check it and tap Send there."
                else "I couldn't open the WhatsApp chat with ${to.name}, so nothing was sent.")
            return
        }
        // The same words may still be in someone else's chat from before
        if (waitFor(2500) { true.takeIf { otherChat(app, to) == null } } == null) {
            finish("The open chat says \"${otherChat(app, to)}\", not ${to.name}, so I didn't send. If it's the right one, tap Send there.")
            return
        }
        if (!askUser("Send this to ${to.name} on WhatsApp?\n\n${text.take(300)}", "Send")) { finish("⏹ Stopped."); return }
        // Another chat or other words by now: that isn't what you said yes to
        when (if (ready() == null || otherChat(app, to) != null) null else pressSend(app)) {
            null -> finish("I didn't send it. The message is in the chat: tap Send there.")
            false -> finish("I pressed Send, but the message still seems to be in the box. Check the chat.")
            true -> {
                Prefs.set(this, Prefs.KEY_STATS, "Done on your phone, without AI")
                finish("✅ Sent to ${to.name}.")
            }
        }
    }

    /** The name at the top of the open WhatsApp chat when it is clearly not [to]'s chat, or null. */
    private fun otherChat(app: String, to: People.Person): String? {
        val title = nodeIn(app, "conversation_contact_name") { false }?.text?.toString().orEmpty()
        val t = plain(title).lowercase()
        val name = plain(to.name).lowercase()
        return title.takeIf { t.isNotEmpty() && !t.contains(name) && !name.contains(t) && t.filter { it.isDigit() } != to.number }
    }

    /** True when a chat app has words waiting in its message box. */
    fun hasDraft(app: String) = messageBox(app)?.let { !it.isShowingHintText && !it.text.isNullOrBlank() } == true

    fun isSendButton(label: String) = sendName.matches(plain(label.substringBefore('|')).lowercase())

    private fun plain(s: CharSequence?) = s?.filterNot { it.isWhitespace() }?.toString().orEmpty()

    private val sendName = Regex("send(?:sms|mms|message|encryptedmessage|rcsmessage)?|పంపు|పంపండి|పంపించు|పంపించండి|भेजें|भेजो")

    /** The box a chat app's message is written in. */
    private fun messageBox(app: String): AccessibilityNodeInfo? =
        findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable && it.packageName?.toString() == app }
            ?: nodeIn(app, "entry") { it.isEditable }

    /**
     * Presses a chat's own Send button. Never Enter: in WhatsApp that only starts a new line.
     * True once the words have left the box, false if they are still there, null if there is no Send button.
     */
    fun pressSend(app: String): Boolean? {
        val words = plain(messageBox(app)?.text)
        val button = waitFor(1500) { nodeIn(app, "send") { it.isClickable && sendName.matches(plain(it.contentDescription ?: it.text).lowercase()) } } ?: return null
        val r = Rect().also { button.getBoundsInScreen(it) }
        ripple(r.exactCenterX(), r.exactCenterY())
        if (!button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) tap(r.exactCenterX(), r.exactCenterY())
        return waitFor(3000) { messageBox(app)?.takeIf { it.isShowingHintText || plain(it.text) != words } } != null
    }

    private fun <T : Any> waitFor(ms: Long, look: () -> T?): T? {
        val end = SystemClock.uptimeMillis() + ms
        while (true) {
            look()?.let { return it }
            if (SystemClock.uptimeMillis() > end) return null
            Thread.sleep(60)
        }
    }

    /** Something on the screen of [app]: by its id, or else the first one that [fits]. */
    private fun nodeIn(app: String, id: String, fits: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? = try {
        fun search(n: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (depth > 45 || !n.isVisibleToUser) return null
            if (fits(n)) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { c -> search(c, depth + 1) }?.let { return it }
            return null
        }
        val roots = windows.orEmpty().mapNotNull { it.root }.filter { it.packageName?.toString() == app }
        roots.firstNotNullOfOrNull { r -> r.findAccessibilityNodeInfosByViewId("$app:id/$id").firstOrNull { it.isVisibleToUser } }
            ?: roots.firstNotNullOfOrNull { search(it, 0) }
    } catch (_: Exception) { null }

    /** Asks for the missing name or words, and listens for them. */
    private fun askFor(what: Dictation) {
        dictation = what
        dictated.clear()
        silences = 0
        showDictation("")
        listenOn()
    }

    private val asking get() = dictation == Dictation.WHO || dictation == Dictation.TEXT

    private fun answered(words: String, cancelled: Boolean) {
        val what = dictation
        dictation = null
        hideOverlay()
        val to = toPerson
        when {
            words.isEmpty() -> finish(if (cancelled) "⏹ Stopped." else if (what == Dictation.WHO) "I didn't hear a name." else "I didn't hear a message.")
            what == Dictation.WHO -> startTask("Send a WhatsApp message to " + words.replace(Regex("^to ", RegexOption.IGNORE_CASE), ""))
            to.number.isEmpty() -> startTask("Send a WhatsApp message to ${to.name} saying $words", needsAi = true)
            else -> work { sendTo(to, words.replaceFirstChar { it.uppercase() }) }
        }
    }

    // ---------------- Writing down what you say ----------------
    // Keeps listening, sentence after sentence, until "stop typing", a tap, or a long silence.

    private enum class Dictation { NOTE, BOX, WHO, TEXT } // a note, the open text box, or a missing part of a message
    @Volatile private var dictation: Dictation? = null
    private val dictated = StringBuilder()
    private var silences = 0

    private fun focusedBox(): AccessibilityNodeInfo? = try {
        findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable && !it.isPassword && it.packageName != packageName }
    } catch (_: Exception) { null }

    /** [here]: type into the text box that is open now, if there is one. Otherwise make a note. */
    private fun startDictation(here: Boolean) {
        val box = here && focusedBox() != null
        if (!box) {
            val app = notesApp()
            if (app == null) { finish(NO_NOTES); return }
            openExactApp(app.first)
        }
        dictation = if (box) Dictation.BOX else Dictation.NOTE
        dictated.clear()
        silences = 0
        showDictation("")
        listenOn()
    }

    private fun listenOn() {
        if (dictation == null) return
        startListening(direct = true)
        if (!listening) { dictation = null; hideOverlay() } // no microphone: startListening said why
    }

    private fun showDictation(now: String) {
        val words = (dictated.toString() + " " + now).trim()
        main.removeCallbacks(cardOver)
        allowBtn?.visibility = View.GONE
        stopBtn?.text = "Done"
        statusText?.text = if (words.isEmpty()) when (dictation) {
                Dictation.WHO -> "🎤 Who should I message on WhatsApp?"
                Dictation.TEXT -> "🎤 What should I write to ${toPerson.name}?"
                else -> "🎤 Speak now. Say \"stop typing\" or tap Done to finish."
            }
            else if (words.length > 200) "…" + words.takeLast(200) else words
        showOverlay()
    }

    private fun addDictated(said: String) {
        val (words, stop) = QuickCommands.untilStop(said)
        if (asking) { answered(words, stop); return }
        if (words.isNotEmpty()) {
            silences = 0
            if (dictated.isNotEmpty()) dictated.append(' ')
            dictated.append(words)
            if (dictation == Dictation.BOX) {
                val box = focusedBox()
                val old = if (box == null || box.isShowingHintText) "" else box.text?.toString().orEmpty()
                if (box == null || !typeInto(box, if (old.isBlank()) words else "$old $words").startsWith("Typed")) {
                    dictation = null
                    finish("The text box closed, so I stopped typing.")
                    return
                }
            }
        } else if (!stop && ++silences >= 2) { endDictation(); return }
        if (stop) endDictation() else {
            showDictation("")
            main.postDelayed({ listenOn() }, 120)
        }
    }

    private fun endDictation() {
        val mode = dictation ?: return
        // Tapped Done in the middle of a sentence: keep those words too
        val rest = QuickCommands.untilStop(partial).first
        stopListening()
        if (asking) { answered(rest, cancelled = true); return }
        if (rest.isNotEmpty()) {
            if (mode == Dictation.BOX) focusedBox()?.let { b ->
                val old = if (b.isShowingHintText) "" else b.text?.toString().orEmpty()
                typeInto(b, "$old $rest".trim())
            }
            dictated.append(' ').append(rest)
        }
        dictation = null
        hideOverlay()
        val text = dictated.toString().trim()
        when {
            text.isEmpty() -> finish("I didn't hear anything to write.")
            mode == Dictation.BOX -> finish("✅ Typed what you said.")
            else -> writeNote(text)
        }
    }

    /** The phone's notes app (label to package). */
    private fun notesApp(): Pair<String, String>? = findNotes()?.takeIf { packageManager.getLaunchIntentForPackage(it.second) != null } ?: run {
        appsCachedAt = 0L // it may have been installed or removed just now
        appsCache = emptyList()
        findNotes()
    }

    private fun findNotes(): Pair<String, String>? {
        val apps = launchableApps()
        val known = listOf("com.samsung.android.app.notes", "com.miui.notes", "com.coloros.note", "com.oneplus.note",
            "com.android.notes", "com.google.android.keep", "com.motorola.notes", "com.microsoft.office.onenote")
        return known.firstNotNullOfOrNull { k -> apps.firstOrNull { it.second == k } }
            ?: apps.firstOrNull { Regex("(?:^|.* )(?:notes?|note ?pad|notebook|memo)(?: .*|$)").matches(it.first.lowercase()) }
    }

    /** Hands the words to the notes app as a new note; if it can't take them, the AI types them in. */
    private fun writeNote(text: String) {
        stopListening()
        val app = notesApp()
        if (app == null) { finish(NO_NOTES); return }
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).setPackage(app.second)
        val to = packageManager.queryIntentActivities(send, 0).firstOrNull()?.activityInfo
        val sent = to != null && try {
            open(send.setClassName(to.packageName, to.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
        } catch (_: Exception) { false }
        if (!sent) {
            startTask("Open the app ${app.first}, make a new note and type exactly this into it: $text", needsAi = true)
            return
        }
        Prefs.set(this, Prefs.KEY_STATS, "Done on your phone, without AI")
        Thread({
            settleOpened()
            // Some notes apps show the note first and wait for "Save"
            readScreen().firstOrNull { it.node.packageName == app.second && it.node.isClickable &&
                it.label.trim().lowercase() in setOf("save", "సేవ్", "సేవ్ చేయి") }
                ?.node?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            finish("✅ Put your note in ${app.first}.")
        }, "Note").start()
    }

    private val NO_NOTES = "There's no notes app on this phone. Install one, like Google Keep, from the Play Store."

    // ---------------- The parachute guide ----------------
    // Stays on screen as long as PhoneDive's accessibility service is on.
    // Tap = speak a task (starts right away). Tap while running = stop.
    // Drag = move it. Long-press = open the PhoneDive app.

    private var bubble: ParachuteView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleState = Mood.IDLE
    private var recognizer: SpeechRecognizer? = null   // created once and reused
    @Volatile private var listening = false
    private var directRetried = false
    private var homeX = 0   // where the guide rests between tasks
    private var homeY = 0
    private var flight: ValueAnimator? = null
    @Volatile private var hidden = false    // invisible while a screenshot is taken
    @Volatile private var guiding = false   // gliding or tapping: touches pass through it

    private val guideSize get() = dp(72)

    fun showBubble() = main.post {
        if (bubble != null) return@post
        val size = guideSize
        val b = ParachuteView(this).apply { contentDescription = "PhoneDive: tap and speak a task" }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        val screen = screenSize()
        homeX = Prefs.get(this, Prefs.KEY_BUBBLE_X, "").toIntOrNull() ?: (screen.width() - size - dp(4))
        homeY = Prefs.get(this, Prefs.KEY_BUBBLE_Y, "").toIntOrNull() ?: (screen.height() / 2)
        keepHomeOnScreen()
        lp.x = homeX
        lp.y = homeY
        b.setOnTouchListener(BubbleTouch(lp))
        try {
            wm.addView(b, lp)
            bubble = b
            bubbleParams = lp
            setBubbleState(if (isRunning) Mood.THINKING else Mood.IDLE)
            measureShift()
            showAwake(wakeWord != null)
        } catch (_: Exception) {
        }
    }

    fun hideBubble() = main.post {
        flight?.cancel()
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubble = null
        bubbleParams = null
    }

    private fun setBubbleState(st: Mood) {
        bubbleState = st
        bubble?.mood = st
    }

    /** The agent tells the guide what it is doing, so its face matches. */
    fun setMood(st: Mood) = main.post { if (isRunning) setBubbleState(st) }

    private fun keepHomeOnScreen() {
        val s = screenSize()
        homeX = homeX.coerceIn(0, (s.width() - guideSize).coerceAtLeast(0))
        homeY = homeY.coerceIn(dp(32), (s.height() - guideSize - dp(32)).coerceAtLeast(dp(32)))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        keepHomeOnScreen()
        if (!isRunning) flyHome()
        measureShift()
    }

    // ---------------- Gliding to what it taps ----------------

    /** Applies "hidden" and "touches pass through" to the guide's window. Main thread only. */
    private fun applyBubble() {
        val b = bubble ?: return
        val lp = bubbleParams ?: return
        b.alpha = if (hidden) 0f else 1f
        val through = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        lp.flags = if (hidden || guiding) lp.flags or through else lp.flags and through.inv()
        try { wm.updateViewLayout(b, lp) } catch (_: Exception) {}
    }

    private fun fly(toX: Int, toY: Int, ms: Long, onEnd: () -> Unit = {}) {
        flight?.cancel()
        val b = bubble
        val lp = bubbleParams
        if (b == null || lp == null) { onEnd(); return }
        val fromX = lp.x
        val fromY = lp.y
        val dx = toX - fromX
        val dy = toY - fromY
        val dist = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
        val lift = (dist * 0.12f).coerceAtMost(dp(48).toFloat()) // a gentle arc, like drifting down
        b.painter.lookX = dx / dist
        b.painter.lookY = dy / dist
        flight = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                val arc = 4f * f * (1f - f)
                lp.x = (fromX + dx * f).toInt()
                lp.y = (fromY + dy * f - lift * arc).toInt()
                b.painter.tilt = dx / dist * 12f * arc
                b.invalidate()
                try { wm.updateViewLayout(b, lp) } catch (_: Exception) {}
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    b.painter.tilt = 0f
                    onEnd()
                }
            })
            start()
        }
    }

    /** Some phones shift overlay windows (camera cutout). Measured while the guide is at rest. */
    private var shiftX = 0
    private var shiftY = 0

    private fun measureShift() {
        val b = bubble ?: return
        b.postDelayed({
            val lp = bubbleParams
            if (lp != null && b.isLaidOut && flight?.isRunning != true && !guiding) {
                val loc = IntArray(2)
                b.getLocationOnScreen(loc)
                shiftX = loc[0] - lp.x
                shiftY = loc[1] - lp.y
            }
        }, 900)
    }

    /** Window position that puts the guide's point exactly on (x, y). */
    private fun spotFor(x: Float, y: Float): Pair<Int, Int> {
        val b = bubble ?: return 0 to 0
        val size = guideSize
        val flip = y < size + dp(8) // no room above: hang from below
        b.painter.upsideDown = flip
        val tipY = if (flip) 100f - ParachutePainter.TIP_Y else ParachutePainter.TIP_Y
        return (x - size * ParachutePainter.TIP_X / 100f - shiftX).toInt() to
            (y - size * tipY / 100f - shiftY).toInt()
    }

    /** Glides to a point and waits there. Called by the agent just before it taps. */
    fun guideTo(x: Float, y: Float) {
        if (bubble == null) return
        val start = SystemClock.uptimeMillis()
        val latch = CountDownLatch(1)
        main.post {
            guiding = true
            applyBubble()
            setBubbleState(Mood.ACTING)
            val lp = bubbleParams
            if (lp == null) { latch.countDown(); return@post }
            val (tx, ty) = spotFor(x, y)
            val dist = Math.hypot((tx - lp.x).toDouble(), (ty - lp.y).toDouble())
            val ms = (120 + dist / resources.displayMetrics.density * 0.25).toLong().coerceAtMost(180)
            fly(tx, ty, ms) { latch.countDown() }
        }
        latch.await(900, TimeUnit.MILLISECONDS)
        // Even with animations turned off, give Android time to let touches through the guide
        val left = 100 - (SystemClock.uptimeMillis() - start)
        if (left > 0) Thread.sleep(left)
    }

    /** Moves along with a scroll gesture. */
    fun guideAlong(x: Float, y: Float, ms: Long) = main.post {
        if (bubble != null) spotFor(x, y).let { (tx, ty) -> fly(tx, ty, ms) }
    }

    /** The tap or scroll is over: the guide can be touched again (tap it to stop). */
    fun guideDone() = main.post {
        guiding = false
        applyBubble()
    }

    fun ripple(x: Float, y: Float) = main.post {
        if (bubble == null) return@post
        val size = dp(84)
        val v = RippleView(this)
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        lp.x = (x - size / 2f).toInt() - shiftX
        lp.y = (y - size / 2f).toInt() - shiftY
        try { wm.addView(v, lp) } catch (_: Exception) { return@post }
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320
            addUpdateListener { v.progress = it.animatedValue as Float }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    try { wm.removeView(v) } catch (_: Exception) {}
                }
            })
            start()
        }
    }

    private fun flyHome() {
        val b = bubble ?: return
        val lp = bubbleParams ?: return
        guiding = false
        applyBubble()
        b.painter.upsideDown = false
        if (lp.x == homeX && lp.y == homeY) return
        fly(homeX, homeY, 450) {
            b.painter.lookX = 0f
            b.painter.lookY = 0f
            b.invalidate()
        }
    }

    // ---------------- Speaking the answer ----------------

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    @Volatile private var speaking = false
    private val speakingTimeout = Runnable { speechOver() }

    private fun setUpVoice() {
        tts = TextToSpeech(this) { status -> ttsReady = status == TextToSpeech.SUCCESS }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { main.post { speechOver() } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { main.post { speechOver() } }
        })
    }

    private fun speechOver() {
        main.removeCallbacks(speakingTimeout)
        if (!speaking) return
        speaking = false
        resumeHandsFree()
    }

    private fun hush() {
        main.removeCallbacks(speakingTimeout)
        speaking = false
        try { tts?.stop() } catch (_: Exception) {}
    }

    /** Says it out loud, unless the phone is on silent or vibrate. */
    private fun say(message: String) {
        if (!ttsReady || Prefs.get(this, Prefs.KEY_SPEAK, "0") != "1") return
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        val text = message.trim().trimStart('✅', '⚠', ' ').take(400)
        if (text.isBlank()) return
        val lang = when {
            text.any { it in '\u0C00'..'\u0C7F' } -> Locale("te", "IN")
            text.any { it in '\u0900'..'\u097F' } -> Locale("hi", "IN")
            else -> Locale("en", "IN")
        }
        stopListening() // so it doesn't hear itself
        try {
            tts?.language = lang
            speaking = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "answer") == TextToSpeech.SUCCESS
        } catch (_: Exception) {
            speaking = false
        }
        if (speaking) main.postDelayed(speakingTimeout, 4000L + text.length * 130L)
    }

    private inner class BubbleTouch(val lp: WindowManager.LayoutParams) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(this@DiveService).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false
        private var longPressed = false
        private val longPress = Runnable {
            longPressed = true
            openPhoneDive()
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    flight?.cancel()
                    downX = e.rawX; downY = e.rawY
                    startX = lp.x; startY = lp.y
                    dragging = false; longPressed = false
                    main.postDelayed(longPress, 650)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                        dragging = true
                        main.removeCallbacks(longPress)
                    }
                    if (dragging) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        try { wm.updateViewLayout(v, lp) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    if (dragging) {
                        snapToEdge(v)
                    } else if (!longPressed) {
                        if (!isRunning) flyHome() // in case the touch caught it mid-flight
                        onBubbleTap()
                    }
                }
                MotionEvent.ACTION_CANCEL -> main.removeCallbacks(longPress)
            }
            return true
        }

        private fun snapToEdge(v: View) {
            val w = screenSize().width()
            lp.x = if (lp.x + v.width / 2 < w / 2) dp(4) else w - v.width - dp(4)
            homeX = lp.x
            homeY = lp.y
            keepHomeOnScreen()
            bubble?.painter?.upsideDown = false
            fly(homeX, homeY, 180)
            Prefs.set(this@DiveService, Prefs.KEY_BUBBLE_X, homeX.toString())
            Prefs.set(this@DiveService, Prefs.KEY_BUBBLE_Y, homeY.toString())
        }
    }

    private fun openPhoneDive() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { startActivity(i) } catch (_: Exception) {}
    }

    private fun onBubbleTap() {
        when (bubbleState) {
            Mood.THINKING, Mood.ACTING -> if (isRunning) stopTask() else setBubbleState(Mood.IDLE)
            Mood.LISTENING -> if (dictation != null) endDictation() else {
                stopListening()
                setBubbleState(Mood.IDLE)
                resumeHandsFree()
            }
            else -> startListening(direct = true)
        }
    }

    // ---------------- Hands-free: say "Dive, open YouTube" ----------------

    @Volatile private var handsFree = false
    private var screenOn = true
    private var directMode = false
    private val wake = Regex("\\b(?:hey |ok |okay |hi )?(?:phone ?dive|dive|dyve)\\b[\\s,.:!-]*(.*)", RegexOption.IGNORE_CASE)

    fun setHandsFree(on: Boolean) = main.post {
        handsFree = on
        if (on) resumeHandsFree() else if (!directMode) stopListening()
    }

    private fun resumeHandsFree() {
        if (!handsFree || !screenOn || isRunning || listening || speaking || dictation != null || wakeWord != null) return
        main.postDelayed({
            if (!handsFree || !screenOn || isRunning || listening || speaking || dictation != null || wakeWord != null) return@postDelayed
            if (wakeWorks && WakeWord.isBundled(this)) startWakeWord() else startListening(direct = false)
        }, 250)
    }

    // ---- The on-phone "Dive" detector (WakeWord.kt) ----

    private var wakeWord: WakeWord? = null
    private var wakeWorks = true // false if it can't run on this phone: Google's voice service is used instead

    /** Shown in the app under the "Listen for Dive" switch. */
    @Volatile var wakeStatus = ""
        private set

    private fun startWakeWord() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            wakeStatus = "Allow the microphone first."
            return
        }
        var me: WakeWord? = null
        val w = WakeWord(this,
            onStatus = { if (wakeWord === me) wakeStatus = it },
            onWake = {
                main.post {
                    if (wakeWord === me) { // ignore it if a tap or a task got there first
                        wakeWord = null
                        buzz()
                        startListening(direct = true)
                    }
                }
            },
            onBroken = {
                main.post {
                    if (wakeWord === me) {
                        wakeWord = null
                        wakeWorks = false
                        wakeStatus = "Using Google's voice service (less reliable on this phone)."
                        showAwake(false)
                        resumeHandsFree()
                    }
                }
            })
        me = w
        wakeWord = w
        showAwake(true)
        w.start()
    }

    private fun stopWakeWord() {
        wakeWord?.finish()
        wakeWord = null
        wakeStatus = ""
        showAwake(false)
    }

    /** The parachute's point is red while it waits for "Dive". */
    private fun showAwake(on: Boolean) {
        bubble?.painter?.awake = on
        bubble?.invalidate()
    }

    private fun buzz() {
        try {
            @Suppress("DEPRECATION")
            (getSystemService(VIBRATOR_SERVICE) as Vibrator)
                .vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }

    /** Returns the command after the wake word, "" if only the wake word was said, null if not said. */
    private fun commandAfterWake(text: String): String? {
        val m = wake.find(text) ?: return null
        return m.groupValues[1].trim()
    }

    // Google's start/stop beeps: muted briefly, but only when no music/video is playing
    private fun muteBeep() {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (am.isMusicActive) return
        try {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            main.postDelayed({
                try { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
            }, 700)
        } catch (_: Exception) {}
    }

    /**
     * Listens quietly: no voice popup.
     * direct = true: whatever you say next is the task (after a bubble tap or after "Dive").
     * direct = false: hands-free background listening that waits for the word "Dive".
     */
    private fun startListening(direct: Boolean, soFar: String = "") {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (direct) {
                // One-time: the app asks for the microphone, then everything works silently
                flash(Mood.ERROR, "Allow the microphone for PhoneDive")
                openPhoneDive()
            }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            if (direct) flash(Mood.ERROR, "Voice input isn't available. Turn on Google voice typing.")
            return
        }
        if (direct) {
            hush()
            LlmClient.warmUp(Prefs.url(this))
            Thread { try { launchableApps(); People.all(this) } catch (_: Exception) {} }.start()
        }
        stopListening()
        directMode = direct
        heardBefore = soFar
        if (direct) directRetried = false
        val r = recognizer ?: makeRecognizer().also { recognizer = it }
        listening = true
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                if (!directMode) return
                // The parachute fills with your voice
                bubble?.painter?.let { it.voice += (rmsdB.coerceIn(0f, 10f) / 10f - it.voice) * 0.5f }
                // Still talking: the words arrive a little later than the sound
                if (rmsdB > 6f && partial.isNotEmpty()) waitForMore()
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() = muteBeep()
            override fun onPartialResults(partialResults: Bundle?) {
                if (!directMode) return
                val now = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (now.isEmpty()) return
                val said = joined(now)
                if (said == partial) return
                partial = said
                if (dictation != null) showDictation(said)
                patience = if (asking) 2000L else if (dictation != null) 3000L else QuickCommands.patience(stripWake(said))
                waitForMore()
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onResults(results: Bundle?) {
                val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    .map { it.trim() }.filter { it.isNotEmpty() }.map { joined(it) }
                val before = heardBefore
                // Google offers several guesses: prefer one that is a command this phone can do
                val said = (if (directMode) heard.firstOrNull { h ->
                    QuickCommands.parse(stripWake(h))?.let { canDo(it) } == true
                } else null) ?: heard.firstOrNull().orEmpty()
                val wasDirect = directMode
                stopListening()
                if (dictation != null) { addDictated(heard.firstOrNull().orEmpty()); return }
                if (wasDirect) {
                    when {
                        said.isBlank() && before.isEmpty() -> { setBubbleState(Mood.IDLE); resumeHandsFree() }
                        said.isBlank() -> startTask(stripWake(before))
                        // Google stopped in the middle of a sentence: keep listening for the rest, once
                        before.isEmpty() && QuickCommands.unfinished(stripWake(said)) ->
                            startListening(direct = true, soFar = said)
                        else -> startTask(stripWake(said))
                    }
                    return
                }
                val cmd = commandAfterWake(said)
                when {
                    cmd == null -> resumeHandsFree()                 // not for us: keep waiting
                    cmd.isEmpty() -> startListening(direct = true)  // "Dive" alone: listen for the task
                    else -> startTask(cmd)                           // "Dive, open YouTube"
                }
            }

            override fun onError(error: Int) {
                val wasDirect = directMode
                val before = heardBefore
                val unfinished = partial
                stopListening()
                if (dictation != null) {
                    if (error == 11 || error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) resetRecognizer()
                    if (unfinished.isEmpty() && error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) silences++
                    addDictated(unfinished)
                    return
                }
                if (wasDirect && before.isNotEmpty()) { // nothing more was said
                    if (error == 11 || error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) resetRecognizer()
                    startTask(stripWake(before))
                    return
                }
                // The speech service dropped us (11), got confused (5) or is busy (8):
                // throw this listener away and build a fresh one
                val broken = error == 11 || error == SpeechRecognizer.ERROR_CLIENT ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                if (broken) resetRecognizer()
                if (wasDirect && broken && !directRetried) {
                    directRetried = true
                    main.postDelayed({ startListening(direct = true); directRetried = true }, 600)
                    return
                }
                if (!wasDirect) {
                    // Background listening: quietly start again
                    val wait = when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> return
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                        SpeechRecognizer.ERROR_CLIENT, 11 -> 800L
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1500L
                        else -> 4000L // network etc.
                    }
                    main.postDelayed({ resumeHandsFree() }, wait)
                    return
                }
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                    SpeechRecognizer.ERROR_CLIENT -> setBubbleState(Mood.IDLE)
                    12, 13 -> flash(Mood.ERROR, "Google's voice service doesn't have this language. " +
                        "Update the Google app, or choose English in PhoneDive.")
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        flash(Mood.ERROR, "Allow the microphone for PhoneDive")
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        flash(Mood.ERROR, "Voice input needs internet")
                    11 -> flash(Mood.ERROR, "Speech service disconnected. Tap the mic again; " +
                        "if it keeps happening, update the Google app and set it as voice input.")
                    else -> flash(Mood.ERROR, "Voice input error $error")
                }
                resumeHandsFree()
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, direct)
            // Asks Google not to cut in while you take a breath (some phones ignore this)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        if (direct) {
            // Telugu mode also understands the English words people mix in
            val lang = Prefs.get(this, Prefs.KEY_VOICE, "en-IN")
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
        }
        if (direct) setBubbleState(Mood.LISTENING)
        muteBeep()
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            stopListening()
            resetRecognizer()
            if (direct) flash(Mood.ERROR, "Couldn't start voice input")
        }
    }

    // What you've said so far, and what to do when you've clearly finished
    private var partial = ""
    private var heardBefore = ""  // the first half, when Google stopped too early
    private var patience = 2200L

    private fun joined(s: String) = if (heardBefore.isEmpty() || s.isEmpty()) s else "$heardBefore $s"

    private fun waitForMore() {
        main.removeCallbacks(saidEnough)
        main.postDelayed(saidEnough, patience)
    }

    private val saidEnough = Runnable {
        val said = partial
        if (listening && directMode && said.isNotEmpty() && dictation != null) {
            stopListening()
            addDictated(said)
        } else if (listening && directMode && said.isNotEmpty()) {
            stopListening()
            startTask(stripWake(said))
        }
    }

    private fun stripWake(text: String): String {
        val c = commandAfterWake(text)
        return if (!c.isNullOrEmpty() && wake.find(text)?.range?.first == 0) c else text
    }

    /** Stops listening but keeps the listener for next time (recreating it each time breaks MIUI). */
    private fun stopListening() {
        stopWakeWord()
        main.removeCallbacks(saidEnough)
        partial = ""
        heardBefore = ""
        if (listening) {
            try { recognizer?.cancel() } catch (_: Exception) {}
        }
        listening = false
        directMode = false
        bubble?.painter?.voice = 0f
    }

    private fun resetRecognizer() {
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }

    /** Prefers Google's speech service (MIUI's own one often disconnects). */
    private fun makeRecognizer(): SpeechRecognizer {
        val google = android.content.ComponentName(
            "com.google.android.googlequicksearchbox",
            "com.google.android.voicesearch.serviceapi.GoogleRecognitionService"
        )
        val hasGoogle = try {
            packageManager.getServiceInfo(google, 0); true
        } catch (_: Exception) { false }
        return if (hasGoogle) SpeechRecognizer.createSpeechRecognizer(this, google)
        else SpeechRecognizer.createSpeechRecognizer(this)
    }

    // ---------------- Shortcuts the AI can use ----------------

    fun openUri(u: String): Boolean {
        if (u.isBlank()) return false
        val fixed = if (!u.contains("://") && !u.startsWith("market:") && !u.startsWith("tel:")) "https://$u" else u
        if (fixed.startsWith("tel:")) return false // calls go through the dialer with the user's OK
        return try {
            open(Intent(Intent.ACTION_VIEW, Uri.parse(fixed)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) { false }
    }

    fun openSettings(page: String): Boolean {
        val action = when (page.lowercase().trim()) {
            "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display", "brightness" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "volume" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "about", "about phone" -> Settings.ACTION_DEVICE_INFO_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "notifications" -> Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "date", "time" -> Settings.ACTION_DATE_SETTINGS
            "language" -> Settings.ACTION_LOCALE_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return try {
            // CLEAR_TASK: otherwise Android may bring back the Settings page that was open before
            open(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)); true
        } catch (_: Exception) {
            try { open(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }
            catch (_: Exception) { false }
        }
    }

    /** Shows ✓ or ⚠ on the bubble for a moment, then goes back to the mic. Message is kept for the app. */
    private fun flash(st: Mood, message: String) {
        Prefs.set(this, Prefs.KEY_LAST, message)
        setBubbleState(st)
        main.postDelayed({ if (bubbleState == st) setBubbleState(Mood.IDLE) }, 1800)
    }

    // ---------------- Floating overlay ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildOverlay() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EE0F172A"))
                cornerRadius = dp(18).toFloat()
            }
            visibility = View.GONE
        }
        val status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 6
        }
        val several = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val allow = Button(this).apply {
            text = "Allow"
            visibility = View.GONE
            setOnClickListener { answerConfirm(true) }
        }
        val stop = Button(this).apply {
            text = "Stop"
            setOnClickListener { onStopPressed() }
        }
        row.addView(allow)
        row.addView(stop)
        box.addView(status)
        box.addView(several)
        box.addView(row)
        choices = several

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP
        lp.y = dp(36)
        lp.horizontalMargin = 0.03f

        try {
            wm.addView(box, lp)
            overlay = box
            params = lp
            statusText = status
            allowBtn = allow
            stopBtn = stop
        } catch (_: Exception) {
        }
    }

    private var choices: LinearLayout? = null
    @Volatile private var chosen = -1

    /** Shows one button for each option and waits. Returns its number, or -1 for Stop. */
    private fun choose(title: String, options: List<String>): Int {
        chosen = -1
        main.post {
            choices?.removeAllViews()
            for ((i, o) in options.withIndex()) choices?.addView(Button(this).apply {
                text = o
                isAllCaps = false
                setOnClickListener { chosen = i; answerConfirm(true) }
            })
        }
        val ok = askUser(title, yes = null)
        main.post { choices?.removeAllViews() }
        return if (ok) chosen else -1
    }

    private fun removeOverlay() {
        overlay?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        overlay = null
    }

    private fun showOverlay() { overlay?.visibility = View.VISIBLE }
    private fun hideOverlay() { main.removeCallbacks(cardOver); overlay?.visibility = View.GONE }

    private val cardOver = Runnable { overlay?.visibility = View.GONE }

    /** Shows a few silent lines on screen, then goes away by itself. */
    private fun showCard(text: String) {
        if (overlay == null || confirmLatch != null) return
        statusText?.text = text
        allowBtn?.visibility = View.GONE
        stopBtn?.text = "Close"
        showOverlay()
        main.removeCallbacks(cardOver)
        main.postDelayed(cardOver, 7000)
    }

    // Finished tasks stay quiet. Only a question gets its answer on screen.
    private val question = Regex("^(?:what|who|when|where|which|why|how|is|are|does|do i|read|tell me)\\b|^(?:my )?battery(?: percentage| level)?$|" +
        "\\b(?:enti|enta|entha|emundi|chaduvu)\\b|ఏంటి|ఎంత|ఏముంది|ఏమి|చదువు", RegexOption.IGNORE_CASE)

    private fun onStopPressed() {
        if (dictation != null) { endDictation(); return }
        if (confirmLatch != null) answerConfirm(false)
        agent?.cancel()
        worker?.interrupt()
        hideOverlay()
    }

    fun finish(text: String) {
        // Ignore the last words of an older task that was replaced by a new one
        val a = agent
        if (Thread.currentThread() is DiveAgent && Thread.currentThread() !== a) return
        if (Thread.currentThread() is Worker && Thread.currentThread() !== worker) return
        lastTask = a?.task ?: quickTask
        lastResult = text.take(300)
        lastEnded = SystemClock.elapsedRealtime()
        main.post { finishOnMain(text) }
    }

    private fun finishOnMain(text: String) {
        ghostNow(false) // in case it was stopped in the middle of a screenshot
        hideOverlay()
        flyHome()
        when {
            text.startsWith("⏹") -> {}
            !text.startsWith("✅") -> { showCard(text); say(text) }        // something went wrong
            question.containsMatchIn(lastTask) -> { showCard(text.removePrefix("✅ ")); say(text) }
        }
        main.postDelayed({ resumeHandsFree() }, 800)
        when {
            text.startsWith("⏹") -> { Prefs.set(this, Prefs.KEY_LAST, text); setBubbleState(Mood.IDLE) }
            text.startsWith("✅") -> flash(Mood.DONE, text)
            else -> flash(Mood.ERROR, text)
        }
    }

    private fun answerConfirm(ok: Boolean) {
        confirmAnswer = ok
        confirmLatch?.countDown()
    }

    /** Blocks the working thread until the user taps [yes] or Stop. Null: there is no yes button. */
    fun askUser(message: String, yes: String? = "Allow"): Boolean {
        val latch = CountDownLatch(1)
        confirmAnswer = false
        confirmLatch = latch
        main.post {
            main.removeCallbacks(cardOver)
            showOverlay()
            statusText?.text = if (yes == "Allow") "⚠ $message" else message
            allowBtn?.text = yes
            allowBtn?.visibility = if (yes == null) View.GONE else View.VISIBLE
            stopBtn?.text = "Stop"
            say(message)
        }
        try {
            latch.await()
        } catch (_: InterruptedException) {
            confirmAnswer = false
        }
        confirmLatch = null
        main.post { allowBtn?.visibility = View.GONE; hideOverlay(); hush() }
        return confirmAnswer
    }

    private fun runOnMainAndWait(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block(); return
        }
        val l = CountDownLatch(1)
        main.post { try { block() } finally { l.countDown() } }
        l.await(2, TimeUnit.SECONDS)
    }

    /** Makes the overlay invisible + untouchable so it isn't in screenshots or in the way of taps. */
    /** Returns true if something of PhoneDive's was on screen (so the caller can wait a moment). */
    fun ghost(on: Boolean): Boolean {
        val visible = bubble != null || overlay?.visibility == View.VISIBLE
        if (!visible) return false
        ghostNow(on)
        return true
    }

    private fun ghostNow(on: Boolean) = runOnMainAndWait {
        hidden = on
        applyBubble()
        val v = overlay ?: return@runOnMainAndWait
        val p = params ?: return@runOnMainAndWait
        v.alpha = if (on) 0f else 1f
        p.flags = if (on) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        try { wm.updateViewLayout(v, p) } catch (_: Exception) {}
    }

    // ---------------- Seeing the screen ----------------

    fun capture(): Bitmap? {
        repeat(4) { attempt ->
            var error = 0
            val latch = CountDownLatch(1)
            var bmp: Bitmap? = null
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle()
                    } catch (_: Exception) {
                    } finally {
                        result.hardwareBuffer.close()
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    error = errorCode
                    latch.countDown()
                }
            })
            latch.await(5, TimeUnit.SECONDS)
            if (bmp != null) return bmp
            // An app that blocks screenshots will keep blocking them: don't waste time on it
            if (error != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && attempt > 0) return null
            Thread.sleep(350) // Android allows about three screenshots per second
        }
        return null
    }

    fun readScreen(): List<El> {
        val out = ArrayList<El>()
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            val tall = screenSize().height() / 6
            windows?.forEach { w ->
                // Keyboard keys and the status bar only make the AI slower
                val b = Rect().also { w.getBoundsInScreen(it) }
                val skip = w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                    (w.type == AccessibilityWindowInfo.TYPE_SYSTEM && b.height() < tall)
                if (!skip) w.root?.let { roots.add(it) }
            }
        } catch (_: Exception) {
        }
        if (roots.isEmpty()) rootInActiveWindow?.let { roots.add(it) }
        for (r in roots) {
            if (r.packageName?.toString() == packageName) continue // skip PhoneDive itself
            walk(r, out, 0)
        }
        // Some chat apps leave their message box out of the list: add the one being typed in
        try {
            val box = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (box != null && box.isEditable && out.none { it.node == box }) {
                val r = Rect().also { box.getBoundsInScreen(it) }
                val label = if (box.isPassword) "(hidden)" else (box.text ?: box.hintText)?.toString().orEmpty()
                out.add(El(out.size, box, r, label.replace('\n', ' ').take(80), if (box.isPassword) "password-box" else "text-box"))
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** The words inside a button that has no name of its own ("Send" next to an icon, a row in a list). */
    private fun wordsInside(n: AccessibilityNodeInfo, into: MutableList<String>, depth: Int = 0) {
        if (depth > 6) return
        for (i in 0 until n.childCount) {
            if (into.size >= 4) return
            val c = n.getChild(i) ?: continue
            if (!c.isVisibleToUser || c.isClickable || c.isEditable || c.isCheckable) continue // listed on its own
            val t = (c.text ?: c.contentDescription)?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) into.add(t)
            wordsInside(c, into, depth + 1)
        }
    }

    private fun walk(n: AccessibilityNodeInfo, out: MutableList<El>, depth: Int, said: List<String> = emptyList()) {
        if (out.size >= 120 || depth > 45) return
        if (!n.isVisibleToUser) return
        val r = Rect()
        n.getBoundsInScreen(r)
        val text = (n.text?.toString() ?: "").trim()
        val desc = (n.contentDescription?.toString() ?: "").trim()
        val hint = (n.hintText?.toString() ?: "").trim()
        val interactive = n.isClickable || n.isEditable || n.isScrollable || n.isCheckable || n.isLongClickable
        // One item per button: its words become its name instead of a second item
        var told = if (interactive) emptyList() else said
        val inside = ArrayList<String>()
        if (n.isClickable && !n.isEditable && text.isEmpty() && desc.isEmpty()) {
            wordsInside(n, inside)
            told = inside
        }
        val repeated = !interactive && (text.isNotEmpty() || desc.isNotEmpty()) && (n.text ?: n.contentDescription)?.toString()?.trim() in said
        if (!repeated && (interactive || text.isNotEmpty() || desc.isNotEmpty()) && r.width() > 0 && r.height() > 0) {
            val kinds = ArrayList<String>()
            if (n.isEditable) kinds.add(if (n.isPassword) "password-box" else "text-box")
            if (n.isClickable) kinds.add("button")
            if (n.isScrollable) kinds.add("scrollable")
            if (n.isCheckable) kinds.add(if (n.isChecked) "on" else "off")
            if (kinds.isEmpty()) kinds.add("text")
            var label = (listOf(text, desc, hint) + inside).filter { it.isNotEmpty() }.distinct().joinToString(" | ")
            if (n.isPassword) label = "(hidden)"
            out.add(El(out.size, n, r, label.replace('\n', ' ').take(80), kinds.joinToString(",")))
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            walk(c, out, depth + 1, told)
        }
    }

    fun screenSize(): Rect = wm.currentWindowMetrics.bounds

    // ---------------- Acting on the screen ----------------

    fun gesture(path: Path, durationMs: Long): Boolean {
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val latch = CountDownLatch(1)
        var ok = false
        val dispatched = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok = true; latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, null)
        if (!dispatched) return false
        latch.await(durationMs + 3000, TimeUnit.MILLISECONDS)
        return ok
    }

    fun tap(x: Float, y: Float, longPress: Boolean = false): Boolean {
        val p = Path().apply { moveTo(x.coerceAtLeast(0f), y.coerceAtLeast(0f)) }
        return gesture(p, if (longPress) 800 else 60)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val p = Path().apply {
            moveTo(x1.coerceAtLeast(0f), y1.coerceAtLeast(0f))
            lineTo(x2.coerceAtLeast(0f), y2.coerceAtLeast(0f))
        }
        return gesture(p, 400)
    }

    fun typeInto(node: AccessibilityNodeInfo?, text: String): String {
        val target = node ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return "No text box is focused. Tap a text box first."
        if (target.isPassword) return "Refused: that's a password box. The user must type it."
        if (!target.isEditable) return "That element is not a text box."
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "Typed the text."
        else "Typing failed."
    }

    fun pressEnter(node: AccessibilityNodeInfo?): String {
        val t = node ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return "No focused text box."
        return if (t.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) "Pressed enter."
        else "Enter isn't supported here; tap the search/send button instead."
    }

    @Volatile private var appsCache: List<Pair<String, String>> = emptyList()
    @Volatile private var appsCachedAt = 0L

    /** Label to package. Reading the labels is slow, so the list is kept for a few minutes. */
    fun launchableApps(): List<Pair<String, String>> {
        if (appsCache.isNotEmpty() && SystemClock.elapsedRealtime() - appsCachedAt < 5 * 60_000L) return appsCache
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val apps = packageManager.queryIntentActivities(i, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .filter { it.second != packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
        appsCache = apps
        appsCachedAt = SystemClock.elapsedRealtime()
        return apps
    }

    /** The installed app with this name (label to package), or null when it isn't certain which one is meant. */
    fun findApp(name: String): Pair<String, String>? {
        fun plain(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        val latin = name.split(" ").joinToString("") { Telugu.word(it) }
        val want = when (val p = plain(latin)) { "insta" -> "instagram"; "yt" -> "youtube"; "googleplay" -> "playstore"; else -> p }
        if (want.isEmpty()) return null
        val apps = launchableApps()
        apps.firstOrNull { plain(it.first) == want }?.let { return it }
        if (want in setOf("notepad", "notes", "note", "mynotes", "mynotepad")) return notesApp()
        // Names in Telugu script are compared by sound, and only accepted when exactly one app fits
        val sound = Telugu.skeleton(name)
        if (sound.length < 3) return null
        return apps.filter { (Telugu.has(name) || Telugu.has(it.first)) && Telugu.skeleton(it.first) == sound }.singleOrNull()
    }

    fun openExactApp(name: String): String? {
        val hit = findApp(name) ?: return null
        val i = packageManager.getLaunchIntentForPackage(hit.second) ?: return null
        open(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        return hit.first
    }

    fun openApp(name: String): Boolean {
        val q = name.trim().lowercase()
        if (q.isEmpty()) return false
        val apps = launchableApps()
        val hit = apps.firstOrNull { it.first.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase().contains(q) }
            ?: findApp(name)
            ?: apps.firstOrNull { it.second.lowercase().contains(q) }
            ?: return false
        val intent = packageManager.getLaunchIntentForPackage(hit.second) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            open(intent); true
        } catch (_: Exception) {
            false
        }
    }
}
