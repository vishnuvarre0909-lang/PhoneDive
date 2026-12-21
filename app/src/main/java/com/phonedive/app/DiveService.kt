package com.phonedive.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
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
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        stopTask()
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
        main.post {
            showOverlay()
            allowBtn?.visibility = View.GONE
            stopBtn?.text = "Stop"
            statusText?.text = "Starting: $task"
        }
        a.start()
    }

    fun stopTask() {
        answerConfirm(false)
        agent?.cancel()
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
        val a = agent
        if (a != null && a.isAlive) {
            a.cancel()
            statusText?.text = "Stopping…"
        } else {
            hideOverlay()
        }
    }

    fun setStatus(text: String) = main.post {
        showOverlay()
        statusText?.text = text
    }

    fun finish(text: String) = main.post {
        showOverlay()
        allowBtn?.visibility = View.GONE
        stopBtn?.text = "Close"
        statusText?.text = text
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
        main.post { allowBtn?.visibility = View.GONE }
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
    fun ghost(on: Boolean) = runOnMainAndWait {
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
