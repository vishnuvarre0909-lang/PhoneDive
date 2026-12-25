package com.phonedive.app

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import java.text.DateFormat
import java.util.Date

/** Something simple enough to do at once, without asking the AI. */
sealed class Quick {
    data class OpenApp(val name: String) : Quick()
    data class YouTube(val query: String) : Quick()
    data class Google(val query: String) : Quick()
    data class Torch(val on: Boolean) : Quick()
    data class Volume(val change: Int) : Quick() // 1 up, -1 down, 0 mute
    data class Alarm(val hour: Int, val minute: Int) : Quick()
    data class Timer(val seconds: Int) : Quick()
    data class Button(val which: String) : Quick() // home, back, recents, notifications, screenshot, lock
    object Battery : Quick()
    object Time : Quick()
}

object QuickCommands {

    private const val CHEY = "(?:che+yy?|che+yy?[iu]|che+yy?andi)" // Teglish "do it": chey, cheyi, cheyandi

    /** Understands a command only when ALL of it matches. Anything else goes to the AI. */
    fun parse(task: String): Quick? {
        val t = task.lowercase().trim()
            .replace(Regex("\\b([ap])\\. ?m\\.?"), "$1m")
            .replace(Regex("[.!?]+$"), "")
            .replace(Regex("^(please|hey|ok) "), "").replace(Regex(" please$"), "")
            .replace(Regex("\\s+"), " ").trim()
        // Two jobs in one sentence need the AI, except "open youtube and search for ..."
        fun one(s: String) = s.isNotBlank() && !Regex("\\b(and|then|chesi)\\b").containsMatchIn(s)
        fun m(p: String) = Regex("^(?:$p)$").find(t)?.groupValues

        when {
            m("(?:turn |switch )?(?:the )?(?:torch|flash ?light)(?: light)? on|(?:turn|switch) on (?:the |my )?(?:torch|flash ?light)|(?:torch|flash ?light) on $CHEY") != null ->
                return Quick.Torch(true)
            m("(?:turn |switch )?(?:the )?(?:torch|flash ?light)(?: light)? off|(?:turn|switch) off (?:the |my )?(?:torch|flash ?light)|(?:torch|flash ?light) off $CHEY") != null ->
                return Quick.Torch(false)
            m("volume up|(?:increase|raise|turn up) (?:the )?volume|volume penchu|volume (?:increase|up) $CHEY") != null -> return Quick.Volume(1)
            m("volume down|(?:decrease|reduce|lower|turn down) (?:the )?volume|volume tagginchu|volume (?:decrease|down) $CHEY") != null -> return Quick.Volume(-1)
            m("mute|mute (?:the |my )?(?:phone|volume|sound)") != null -> return Quick.Volume(0)
            m("(?:go )?home|go to (?:the )?home(?: screen)?") != null -> return Quick.Button("home")
            m("(?:go )?back") != null -> return Quick.Button("back")
            m("(?:open |show )?recent(?: apps|s)") != null -> return Quick.Button("recents")
            m("(?:open|show) (?:my |the )?notifications") != null -> return Quick.Button("notifications")
            m("(?:take )?(?:a )?screenshot|screenshot (?:tiyyi|teeyi|tiyi|$CHEY)") != null -> return Quick.Button("screenshot")
            m("lock(?: (?:the|my))?(?: phone| screen)") != null -> return Quick.Button("lock")
            m("(?:what(?:'s| is) )?(?:my |the )?battery(?: percentage| level)?|how much battery (?:is left|do i have|left)|battery entha undi") != null -> return Quick.Battery
            m("what(?:'s| is) the time|what time is it|time entha") != null -> return Quick.Time
        }

        m("(?:set |create )?(?:an? |the )?alarm (?:for |at )?(\\d{1,2})(?:[:. ](\\d{2}))? ?(am|pm)")?.let { g ->
            val h = g[1].toInt()
            val min = g[2].ifEmpty { "0" }.toInt()
            return if (h in 1..12 && min < 60) Quick.Alarm(h % 12 + if (g[3] == "pm") 12 else 0, min) else null
        }
        (m("(?:set |start )?(?:an? )?timer (?:for |of )?(\\d{1,3}) ?(second|sec|minute|min|hour)s?")
            ?: m("(?:set |start )?(?:an? )?(\\d{1,3}) ?-?(second|sec|minute|min|hour)s? timer"))?.let { g ->
            val s = g[1].toInt() * when (g[2][0]) { 'h' -> 3600; 'm' -> 60; else -> 1 }
            return if (s in 1..86400) Quick.Timer(s) else null
        }

        (m("open youtube and (?:search|look|find) (?:for )?(.+)")
            ?: m("(?:search|look|find) (?:for )?(.+) (?:on|in) youtube")
            ?: m("search youtube for (.+)")
            ?: m("youtube lo (.+) (?:search $CHEY|vethuku|vetuku)"))?.let { g ->
            return if (one(g[1])) Quick.YouTube(g[1]) else null
        }
        (m("(?:search|look) (?:for )?(.+) (?:on|in) google") ?: m("search google for (.+)") ?: m("google (.+)")
            ?: m("google lo (.+) (?:search $CHEY|vethuku|vetuku)"))?.let { g ->
            // "google maps" or "google pay" are apps, not searches
            if (t.startsWith("google ") && !t.startsWith("google lo ") && g[1].split(" ").size < 3) return null
            return if (one(g[1])) Quick.Google(g[1]) else null
        }

        (m("(?:open|launch|start) (?:the |my )?(.+?)(?: app)?") ?: m("(.+?)(?: app)? open $CHEY"))?.let { g ->
            return if (one(g[1])) Quick.OpenApp(g[1]) else null
        }
        return null
    }

    /** Does it and returns the answer, or null to hand the task to the AI after all. */
    fun run(svc: DiveService, q: Quick): String? = try {
        when (q) {
            is Quick.OpenApp -> svc.openExactApp(q.name)?.let { "Opened $it." }
            is Quick.YouTube ->
                if (svc.openUri("https://www.youtube.com/results?search_query=" + Uri.encode(q.query)))
                    "Searched YouTube for ${q.query}." else null
            is Quick.Google ->
                if (svc.openUri("https://www.google.com/search?q=" + Uri.encode(q.query)))
                    "Searched Google for ${q.query}." else null
            is Quick.Torch -> torch(svc, q.on)
            is Quick.Volume -> {
                val am = svc.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val how = when (q.change) {
                    1 -> AudioManager.ADJUST_RAISE
                    -1 -> AudioManager.ADJUST_LOWER
                    else -> AudioManager.ADJUST_MUTE
                }
                repeat(if (q.change == 0) 1 else 2) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, how, AudioManager.FLAG_SHOW_UI)
                }
                if (q.change == 1) "Volume up." else if (q.change == -1) "Volume down." else "Media sound is muted."
            }
            is Quick.Alarm -> {
                svc.startActivity(Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, q.hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, q.minute)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                val h = if (q.hour % 12 == 0) 12 else q.hour % 12
                "Sent the alarm for %d:%02d %s to your clock app.".format(h, q.minute, if (q.hour < 12) "AM" else "PM")
            }
            is Quick.Timer -> {
                svc.startActivity(Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, q.seconds)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "Sent the timer to your clock app."
            }
            is Quick.Button -> {
                val id = when (q.which) {
                    "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                    "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                    "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                    "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                    "screenshot" -> AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT
                    else -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
                }
                if (svc.performGlobalAction(id)) "Done." else null
            }
            Quick.Battery -> {
                val bm = svc.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val p = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if (p in 0..100) "Your battery is at $p%" + (if (bm.isCharging) " and charging." else ".") else null
            }
            Quick.Time -> "It's " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date()) + "."
        }
    } catch (_: Exception) {
        null
    }

    private fun torch(svc: DiveService, on: Boolean): String? {
        val cm = svc.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return null
        cm.setTorchMode(id, on)
        return if (on) "Torch on." else "Torch off."
    }
}
