package com.phonedive.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val reqSpeech = 42
    private lateinit var statusView: TextView
    private lateinit var enableBtn: Button
    private lateinit var taskInput: EditText
    private lateinit var keyInput: EditText
    private lateinit var urlInput: EditText
    private lateinit var modelInput: EditText

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }

        col.addView(TextView(this).apply {
            text = "🪂 PhoneDive"
            textSize = 30f
            setTypeface(typeface, Typeface.BOLD)
        })
        col.addView(TextView(this).apply {
            text = "Say or type a task. PhoneDive looks at your screen and taps, types and scrolls for you. " +
                "Use the floating 🎤 button from any app."
            textSize = 15f
            setPadding(0, dp(6), 0, dp(14))
        })

        statusView = TextView(this).apply { textSize = 15f; setPadding(0, 0, 0, dp(6)) }
        col.addView(statusView)

        enableBtn = Button(this).apply {
            text = "Turn on PhoneDive in Accessibility"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        col.addView(enableBtn)

        taskInput = EditText(this).apply {
            hint = "e.g. Open YouTube and search for Telugu Ramayana"
            minLines = 3
            gravity = android.view.Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        col.addView(section("Task"))
        col.addView(taskInput)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val mic = Button(this).apply { text = "🎤 Speak"; setOnClickListener { startSpeech() } }
        val go = Button(this).apply { text = "Start ▶"; setOnClickListener { startDive() } }
        row.addView(mic, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(go, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(row)
        col.addView(Button(this).apply {
            text = "Stop current task"
            setOnClickListener { DiveService.instance?.stopTask(); toast("Stopping") }
        })

        col.addView(section("Hands-free"))
        col.addView(TextView(this).apply {
            textSize = 14f
            text = "Just say \"Dive\" and your task, e.g. \"Dive, open YouTube and search Ramayana\". " +
                "Or say \"Dive\", pause, then the task. Works in any app while the screen is on and unlocked. " +
                "Uses more battery and internet; Android shows its green mic dot while it listens."
        })
        col.addView(Switch(this).apply {
            text = "Always listen for \"Dive\""
            textSize = 16f
            setPadding(0, dp(8), 0, dp(4))
            isChecked = Prefs.get(this@MainActivity, Prefs.KEY_HANDS_FREE, "1") == "1"
            setOnCheckedChangeListener { _, on ->
                Prefs.set(this@MainActivity, Prefs.KEY_HANDS_FREE, if (on) "1" else "0")
                DiveService.instance?.setHandsFree(on)
            }
        })

        col.addView(section("Floating mic button"))
        col.addView(TextView(this).apply {
            textSize = 14f
            text = "A round 🎤 button that stays on top of every app while PhoneDive is on in Accessibility.\n" +
                "• Tap it and speak — no popups. It turns red 👂 while listening, orange ⏹ while working, " +
                "green ✓ when done (⚠ if something went wrong; see the result at the top of this app).\n" +
                "• Tap ⏹ while a task runs to stop it.\n" +
                "• Drag to move it, long-press to open this app."
        })
        col.addView(Switch(this).apply {
            text = "Show floating mic button (turn off for no button at all)"
            textSize = 16f
            setPadding(0, dp(8), 0, dp(4))
            isChecked = Prefs.get(this@MainActivity, Prefs.KEY_BUBBLE, "1") == "1"
            setOnCheckedChangeListener { _, on ->
                Prefs.set(this@MainActivity, Prefs.KEY_BUBBLE, if (on) "1" else "0")
                val svc = DiveService.instance
                if (on) svc?.showBubble() else svc?.hideBubble()
            }
        })

        col.addView(section("AI settings"))
        keyInput = EditText(this).apply {
            hint = "API key (e.g. OpenRouter sk-or-…)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.get(this@MainActivity, Prefs.KEY_API))
        }
        urlInput = EditText(this).apply {
            hint = "Server URL"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(Prefs.get(this@MainActivity, Prefs.KEY_URL, Prefs.DEF_URL))
        }
        modelInput = EditText(this).apply {
            hint = "Model (must support images)"
            setText(Prefs.model(this@MainActivity))
        }
        col.addView(label("API key")); col.addView(keyInput)
        col.addView(label("Server URL (any OpenAI-compatible API)")); col.addView(urlInput)
        col.addView(label("Model (needs vision)")); col.addView(modelInput)
        col.addView(Button(this).apply { text = "Save settings"; setOnClickListener { save(); toast("Saved") } })

        col.addView(TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(16), 0, 0)
            text = "Tips\n" +
                "• If the Accessibility switch is greyed out (Android 13+, installed from an APK): " +
                "Settings → Apps → PhoneDive → ⋮ → Allow restricted settings, then try again.\n" +
                "• PhoneDive asks before sending, paying or deleting anything, and never types passwords or OTPs.\n" +
                "• Banking and some payment apps block screenshots; PhoneDive will only see their text.\n" +
                "• Your API key is stored only on this phone."
        })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        // The floating mic listens quietly, so it needs the microphone once
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 9)
        }
    }

    private fun refreshStatus() {
        val on = DiveService.instance != null
        val last = Prefs.get(this, Prefs.KEY_LAST)
        statusView.text = (if (on) "● Ready — accessibility is on" else "○ Accessibility is off — turn it on to start") +
            if (last.isNotBlank()) "\nLast: $last" else ""
        enableBtn.visibility = if (on) View.GONE else View.VISIBLE
    }

    private fun section(t: String) = TextView(this).apply {
        text = t
        textSize = 18f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(18), 0, dp(4))
    }

    private fun label(t: String) = TextView(this).apply {
        text = t
        textSize = 13f
        setPadding(0, dp(8), 0, 0)
    }

    private fun save() {
        Prefs.set(this, Prefs.KEY_API, keyInput.text.toString().trim())
        Prefs.set(this, Prefs.KEY_URL, urlInput.text.toString().trim().ifEmpty { Prefs.DEF_URL })
        Prefs.set(this, Prefs.KEY_MODEL, modelInput.text.toString().trim().ifEmpty { Prefs.DEF_MODEL })
    }

    private fun startDive() {
        save()
        val task = taskInput.text.toString().trim()
        if (task.isEmpty()) { toast("Type or say a task first"); return }
        if (Prefs.get(this, Prefs.KEY_API).isBlank()) { toast("Add your API key in AI settings"); return }
        val svc = DiveService.instance
        if (svc == null) {
            toast("Turn on PhoneDive in Accessibility first")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        svc.startTask(task)
        moveTaskToBack(true) // get out of the way so PhoneDive can use other apps
    }

    private fun startSpeech() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Say a task for PhoneDive")
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, reqSpeech)
        } catch (_: ActivityNotFoundException) {
            toast("Voice input isn't available on this phone")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqSpeech && resultCode == RESULT_OK) {
            val said = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!said.isNullOrBlank()) taskInput.setText(said)
        }
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
}
