package com.phonedive.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.GestureDescription
import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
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
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, f, Context.RECEIVER_EXPORTED)
            else registerReceiver(screenReceiver, f)
        } catch (_: Exception) {}
        setHandsFree(Prefs.get(this, Prefs.KEY_HANDS_FREE, "1") == "1")
    }

    // Hands-free listening pauses while the screen is off (saves battery)
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.action) {
                Intent.ACTION_SCREEN_OFF -> { screenOn = false; stopListening() }
                Intent.ACTION_USER_PRESENT -> { screenOn = true; resumeHandsFree() } // unlocked
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        stopTask()
        handsFree = false
        stopListening()
        resetRecognizer()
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

    val isRunning: Boolean get() = agent?.isAlive == true

    fun startTask(task: String) {
        agent?.cancel()
        val a = DiveAgent(this, task)
        agent = a
        main.post { stopListening() } // don't listen while working
        Prefs.set(this, Prefs.KEY_LAST, "▶ $task")
        main.post { setBubbleState(BubbleState.RUNNING) }
        a.start()
    }

    fun stopTask() {
        answerConfirm(false)
        agent?.cancel()
    }

    // ---------------- Floating mic bubble ----------------
    // Stays on screen as long as PhoneDive's accessibility service is on.
    // Tap = speak a task (starts right away). Tap while running = stop.
    // Drag = move it. Long-press = open the PhoneDive app.

    private enum class BubbleState { IDLE, LISTENING, RUNNING, DONE, ERROR }

    private var bubble: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleState = BubbleState.IDLE
    private var recognizer: SpeechRecognizer? = null   // created once and reused
    @Volatile private var listening = false
    private var directRetried = false

    fun showBubble() = main.post {
        if (bubble != null) return@post
        val size = dp(58)
        val b = TextView(this).apply {
            text = "🎤"
            textSize = 24f
            gravity = Gravity.CENTER
            elevation = dp(6).toFloat()
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        val screen = screenSize()
        lp.x = Prefs.get(this, Prefs.KEY_BUBBLE_X, "").toIntOrNull() ?: (screen.width() - size - dp(12))
        lp.y = Prefs.get(this, Prefs.KEY_BUBBLE_Y, "").toIntOrNull() ?: (screen.height() / 2)
        b.setOnTouchListener(BubbleTouch(lp))
        try {
            wm.addView(b, lp)
            bubble = b
            bubbleParams = lp
            setBubbleState(if (isRunning) BubbleState.RUNNING else BubbleState.IDLE)
        } catch (_: Exception) {
        }
    }

    fun hideBubble() = main.post {
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubble = null
        bubbleParams = null
    }

    private fun setBubbleState(st: BubbleState) {
        bubbleState = st
        val b = bubble ?: return
        val (color, icon) = when (st) {
            BubbleState.IDLE -> "#FF2563EB" to "🎤"
            BubbleState.LISTENING -> "#FFDC2626" to "👂"
            BubbleState.RUNNING -> "#FFEA580C" to "⏹"
            BubbleState.DONE -> "#FF16A34A" to "✓"
            BubbleState.ERROR -> "#FF7F1D1D" to "⚠"
        }
        b.text = icon
        b.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(color))
            setStroke(dp(2), Color.WHITE)
        }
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
            lp.y = lp.y.coerceAtLeast(dp(40))
            try { wm.updateViewLayout(v, lp) } catch (_: Exception) {}
            Prefs.set(this@DiveService, Prefs.KEY_BUBBLE_X, lp.x.toString())
            Prefs.set(this@DiveService, Prefs.KEY_BUBBLE_Y, lp.y.toString())
        }
    }

    private fun openPhoneDive() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { startActivity(i) } catch (_: Exception) {}
    }

    private fun onBubbleTap() {
        when (bubbleState) {
            BubbleState.RUNNING -> if (isRunning) stopTask() else setBubbleState(BubbleState.IDLE)
            BubbleState.LISTENING -> {
                stopListening()
                setBubbleState(BubbleState.IDLE)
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
        if (!handsFree || !screenOn || isRunning || listening) return
        main.postDelayed({
            if (handsFree && screenOn && !isRunning && !listening) startListening(direct = false)
        }, 250)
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
    private fun startListening(direct: Boolean) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (direct) {
                // One-time: the app asks for the microphone, then everything works silently
                flash(BubbleState.ERROR, "Allow the microphone for PhoneDive")
                openPhoneDive()
            }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            if (direct) flash(BubbleState.ERROR, "Voice input isn't available. Turn on Google voice typing.")
            return
        }
        stopListening()
        directMode = direct
        if (direct) directRetried = false
        val r = recognizer ?: makeRecognizer().also { recognizer = it }
        listening = true
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                if (!directMode) return
                // Bubble pulses with your voice
                val scale = 1f + (rmsdB.coerceIn(0f, 10f) / 40f)
                bubble?.scaleX = scale
                bubble?.scaleY = scale
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() = muteBeep()
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onResults(results: Bundle?) {
                val said = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                val wasDirect = directMode
                stopListening()
                if (wasDirect) {
                    if (said.isBlank()) { setBubbleState(BubbleState.IDLE); resumeHandsFree() }
                    else startTask(stripWake(said))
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
                stopListening()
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
                    SpeechRecognizer.ERROR_CLIENT -> setBubbleState(BubbleState.IDLE)
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        flash(BubbleState.ERROR, "Allow the microphone for PhoneDive")
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        flash(BubbleState.ERROR, "Voice input needs internet")
                    11 -> flash(BubbleState.ERROR, "Speech service disconnected. Tap the mic again; " +
                        "if it keeps happening, update the Google app and set it as voice input.")
                    else -> flash(BubbleState.ERROR, "Voice input error $error")
                }
                resumeHandsFree()
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        if (direct) setBubbleState(BubbleState.LISTENING)
        muteBeep()
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            stopListening()
            resetRecognizer()
            if (direct) flash(BubbleState.ERROR, "Couldn't start voice input")
        }
    }

    private fun stripWake(text: String): String {
        val c = commandAfterWake(text)
        return if (!c.isNullOrEmpty() && wake.find(text)?.range?.first == 0) c else text
    }

    /** Stops listening but keeps the listener for next time (recreating it each time breaks MIUI). */
    private fun stopListening() {
        if (listening) {
            try { recognizer?.cancel() } catch (_: Exception) {}
        }
        listening = false
        directMode = false
        bubble?.scaleX = 1f
        bubble?.scaleY = 1f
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
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fixed)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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
            startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }
            catch (_: Exception) { false }
        }
    }

    /** Shows ✓ or ⚠ on the bubble for a moment, then goes back to the mic. Message is kept for the app. */
    private fun flash(st: BubbleState, message: String) {
        Prefs.set(this, Prefs.KEY_LAST, message)
        setBubbleState(st)
        main.postDelayed({ if (bubbleState == st) setBubbleState(BubbleState.IDLE) }, 1800)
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
        box.addView(row)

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

    private fun removeOverlay() {
        overlay?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        overlay = null
    }

    private fun showOverlay() { overlay?.visibility = View.VISIBLE }
    private fun hideOverlay() { overlay?.visibility = View.GONE }

    private fun onStopPressed() {
        if (confirmLatch != null) answerConfirm(false)
        agent?.cancel()
        hideOverlay()
    }

    /** Progress is shown only by the bubble's colour; no text box pops up. */
    fun setStatus(text: String) {}

    fun finish(text: String) {
        // Ignore the last words of an older task that was replaced by a new one
        val a = agent
        if (a != null && a.isAlive && Thread.currentThread() is DiveAgent && Thread.currentThread() !== a) return
        main.post { finishOnMain(text) }
    }

    private fun finishOnMain(text: String) {
        hideOverlay()
        main.postDelayed({ resumeHandsFree() }, 800)
        when {
            text.startsWith("⏹") -> { Prefs.set(this, Prefs.KEY_LAST, text); setBubbleState(BubbleState.IDLE) }
            text.startsWith("✅") -> flash(BubbleState.DONE, text)
            else -> flash(BubbleState.ERROR, text)
        }
    }

    private fun answerConfirm(ok: Boolean) {
        confirmAnswer = ok
        confirmLatch?.countDown()
    }

    /** Blocks the agent thread until the user taps Allow or Stop. */
    fun askUser(message: String): Boolean {
        val latch = CountDownLatch(1)
        confirmAnswer = false
        confirmLatch = latch
        main.post {
            showOverlay()
            statusText?.text = "⚠ $message"
            allowBtn?.visibility = View.VISIBLE
            stopBtn?.text = "Stop"
        }
        try {
            latch.await()
        } catch (_: InterruptedException) {
            confirmAnswer = false
        }
        confirmLatch = null
        main.post { allowBtn?.visibility = View.GONE; hideOverlay() }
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
        bubble?.let { b ->
            val bp = bubbleParams
            b.alpha = if (on) 0f else 1f
            if (bp != null) {
                bp.flags = if (on) bp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                else bp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                try { wm.updateViewLayout(b, bp) } catch (_: Exception) {}
            }
        }
        val v = overlay ?: return@runOnMainAndWait
        val p = params ?: return@runOnMainAndWait
        v.alpha = if (on) 0f else 1f
        p.flags = if (on) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        try { wm.updateViewLayout(v, p) } catch (_: Exception) {}
    }

    // ---------------- Seeing the screen ----------------

    fun capture(): Bitmap? {
        repeat(3) {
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
                    latch.countDown()
                }
            })
            latch.await(5, TimeUnit.SECONDS)
            if (bmp != null) return bmp
            Thread.sleep(1100) // Android limits screenshots to about one per second
        }
        return null
    }

    fun readScreen(): List<El> {
        val out = ArrayList<El>()
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            windows?.forEach { w -> w.root?.let { roots.add(it) } }
        } catch (_: Exception) {
        }
        if (roots.isEmpty()) rootInActiveWindow?.let { roots.add(it) }
        for (r in roots) {
            if (r.packageName?.toString() == packageName) continue // skip PhoneDive itself
            walk(r, out, 0)
        }
        return out
    }

    private fun walk(n: AccessibilityNodeInfo, out: MutableList<El>, depth: Int) {
        if (out.size >= 120 || depth > 45) return
        if (!n.isVisibleToUser) return
        val r = Rect()
        n.getBoundsInScreen(r)
        val text = (n.text?.toString() ?: "").trim()
        val desc = (n.contentDescription?.toString() ?: "").trim()
        val hint = (n.hintText?.toString() ?: "").trim()
        val interactive = n.isClickable || n.isEditable || n.isScrollable || n.isCheckable || n.isLongClickable
        if ((interactive || text.isNotEmpty() || desc.isNotEmpty()) && r.width() > 0 && r.height() > 0) {
            val kinds = ArrayList<String>()
            if (n.isEditable) kinds.add(if (n.isPassword) "password-box" else "text-box")
            if (n.isClickable) kinds.add("button")
            if (n.isScrollable) kinds.add("scrollable")
            if (n.isCheckable) kinds.add(if (n.isChecked) "on" else "off")
            if (kinds.isEmpty()) kinds.add("text")
            var label = listOf(text, desc, hint).filter { it.isNotEmpty() }.distinct().joinToString(" | ")
            if (n.isPassword) label = "(hidden)"
            out.add(El(out.size, n, r, label.replace('\n', ' ').take(80), kinds.joinToString(",")))
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            walk(c, out, depth + 1)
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

    fun launchableApps(): List<Pair<String, String>> {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        return packageManager.queryIntentActivities(i, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .filter { it.second != packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    fun openApp(name: String): Boolean {
        val q = name.trim().lowercase()
        if (q.isEmpty()) return false
        val apps = launchableApps()
        val hit = apps.firstOrNull { it.first.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase().contains(q) }
            ?: apps.firstOrNull { it.second.lowercase().contains(q) }
            ?: return false
        val intent = packageManager.getLaunchIntentForPackage(hit.second) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            startActivity(intent); true
        } catch (_: Exception) {
            false
        }
    }
}
