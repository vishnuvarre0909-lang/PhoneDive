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
    data class Alarm(val hour: Int, val minute: Int, val tomorrow: Boolean = false) : Quick()
    data class Timer(val seconds: Int) : Quick()
    data class Button(val which: String) : Quick() // home, back, recents, notifications, screenshot, lock
    /** A note with [text], or "" to write down what is said next ([here] = in the text box that is open now). */
    data class Note(val text: String, val here: Boolean = false) : Quick()
    object Battery : Quick()
    object Time : Quick()
}

object QuickCommands {

    private const val CHEY = "(?:che+yy?|che+yy?[iu]|che+yy?andi)" // "do it": chey, cheyi, cheyandi
    private const val VETUKU = "(?:search $CHEY|vet+h?uku|vet+h?[au]kandi|vet+h?iki pettu)" // "search for it"
    private const val PETTU = "(?:pettu|pettandi|set $CHEY)"
    private const val GO = "(?: ?k[iu])? (?:vell?u|vell?andi|po|pondi)"

    /** The command in English letters, word by word, while remembering the words as they were said. */
    private class Said(task: String) {
        val words: List<String>
        val latin: String

        init {
            val clean = task.lowercase().trim()
                .replace('\u200C', ' ')
                .replace(Regex("\\b([ap])\\. ?m\\.?"), "$1m")
                .replace(Regex("[.!?,]+(?=\\s|$)"), "")
                .replace(Regex("^(please|hey|ok) "), "").replace(Regex(" please$"), "")
            // "youtubelo" → "youtube lo"
            words = clean.split(Regex("\\s+")).filter { it.isNotEmpty() }.flatMap { w ->
                val l = Telugu.word(w)
                if (l == "youtubelo" || l == "googlelo") listOf(l.dropLast(2), "lo") else listOf(w)
            }
            latin = words.joinToString(" ") { Telugu.word(it) }
        }

        fun m(p: String) = Regex("^(?:$p)$").find(latin)?.groups

        /** The original words of a matched part, so a Telugu search stays in Telugu. */
        fun original(g: MatchGroup): String {
            val from = latin.take(g.range.first).count { it == ' ' }
            return words.drop(from).take(g.value.count { it == ' ' } + 1).joinToString(" ")
        }
    }

    // Two jobs in one sentence need the AI
    private fun one(s: String) = s.isNotBlank() && !Regex("\\b(and|then|chesi|mariyu)\\b").containsMatchIn(s)

    /** Understands a command only when ALL of it matches. Anything else goes to the AI. */
    fun parse(task: String): Quick? {
        val said = Said(task)
        val t = said.latin
        val torch = "(?:torch(?: ?light)?|flash ?light|light)"
        when {
            said.m("(?:turn |switch )?(?:the )?(?:torch|flash ?light)(?: light)? on|(?:turn|switch) on (?:the |my )?(?:torch|flash ?light)|$torch on $CHEY") != null ->
                return Quick.Torch(true)
            said.m("(?:turn |switch )?(?:the )?(?:torch|flash ?light)(?: light)? off|(?:turn|switch) off (?:the |my )?(?:torch|flash ?light)|$torch off $CHEY") != null ->
                return Quick.Torch(false)
            said.m("volume up|(?:increase|raise|turn up) (?:the )?volume|(?:volume|sound) (?:penchu|penchandi)|volume (?:increase|up) $CHEY") != null -> return Quick.Volume(1)
            said.m("volume down|(?:decrease|reduce|lower|turn down) (?:the )?volume|(?:volume|sound) t[ah]gg?inch(?:u|andi)|volume (?:decrease|down) $CHEY") != null -> return Quick.Volume(-1)
            said.m("mute|mute (?:the |my )?(?:phone|volume|sound)|(?:(?:phone|volume|sound) )?mute $CHEY") != null -> return Quick.Volume(0)
            said.m("(?:go )?home|go to (?:the )?home(?: screen)?|home(?: screen)?$GO") != null -> return Quick.Button("home")
            said.m("(?:go )?back|venakk?i (?:vell?u|vell?andi|po)|back$GO") != null -> return Quick.Button("back")
            said.m("(?:open |show )?recent(?: apps|s)") != null -> return Quick.Button("recents")
            said.m("(?:open|show) (?:my |the )?notifications") != null -> return Quick.Button("notifications")
            said.m("(?:take )?(?:a )?screen ?shot|screen ?shot (?:t[ie]+yy?(?:i|andi)?|$CHEY)") != null -> return Quick.Button("screenshot")
            said.m("lock(?: (?:the|my))?(?: phone| screen)|(?:phone|screen) lock $CHEY") != null -> return Quick.Button("lock")
            said.m("(?:what(?:'s| is) )?(?:my |the )?battery(?: percentage| level)?|how much battery (?:is left|do i have|left)|battery enth?a(?: undi)?") != null -> return Quick.Battery
            said.m("what(?:'s| is) the time|what time is it|time enth?a(?: ?y?a?y?y?indi)?") != null -> return Quick.Time
        }

        alarm(said)?.let { return it }
        note(task, said)?.let { return it }
        (said.m("(?:set |start )?(?:an? )?timer (?:for |of )?(\\d{1,3}) ?(second|sec|minute|min|hour)s?")
            ?: said.m("(?:set |start )?(?:an? )?(\\d{1,3}) ?-?(second|sec|minute|min|hour)s? timer")
            ?: said.m("(\\d{1,3}) (sekan|second|nimish|minute|ganta)\\w*(?: ki)? timer $PETTU"))?.let { g ->
            val s = g[1]!!.value.toInt() * when (g[2]!!.value[0]) { 'h', 'g' -> 3600; 'm', 'n' -> 60; else -> 1 }
            return if (s in 1..86400) Quick.Timer(s) else null
        }

        (said.m("open youtube and (?:search|look|find) (?:for )?(.+)")
            ?: said.m("(?:search|look|find) (?:for )?(.+) (?:on|in) youtube")
            ?: said.m("search youtube for (.+)")
            ?: said.m("youtube (?:lo|open chesi) (.+) $VETUKU"))?.let { g ->
            return if (one(g[1]!!.value)) Quick.YouTube(said.original(g[1]!!)) else null
        }
        (said.m("(?:search|look) (?:for )?(.+) (?:on|in) google") ?: said.m("search google for (.+)")
            ?: said.m("google (?:lo|open chesi) (.+) $VETUKU"))?.let { g ->
            return if (one(g[1]!!.value)) Quick.Google(said.original(g[1]!!)) else null
        }
        // "google maps" and "google pay open chey" are about apps, not searches
        if (!Regex("\\bopen\\b").containsMatchIn(t)) said.m("google (.+)")?.let { g ->
            return if (g[1]!!.value.split(" ").size >= 3 && !t.startsWith("google lo ") && one(g[1]!!.value))
                Quick.Google(said.original(g[1]!!)) else null
        }

        (said.m("(?:open|launch|start) (?:the |my )?(.+?)(?: app)?(?: $CHEY)?")
            ?: said.m("(.+?)(?: app)?(?: n[iu])? (?:open $CHEY|teruvu|teravandi)"))?.let { g ->
            return if (one(g[1]!!.value)) Quick.OpenApp(said.original(g[1]!!)) else null
        }
        return null
    }

    private const val PAD = "(?:my |the |a |an? new )?(?:note ?pad|notes?|google keep|keep notes?|keep|memo)(?: app)?"
    private const val WRITE = "(?:type|write|note|rayi|rayandi|rasuko|rayu)(?: down)?"
    private const val MY_WORDS = "(?:the words |the thing |things )?(?:what ?ever|what|that|which|everything|all)? ?(?:i am|i'm|im|i) (?:telling|tell|saying|say|speaking|speak|talking|going to say)(?: (?:now|to you|you|here|in it|in that))*"
    private const val NENU = "(?:nenu |nen )?(?:chep+edi|chep+indi|chep+ina(?:di|vi)?|che[bp]+utunn?a?di|chept[hu]*unn?a?di|matladedi)"

    /** "Open notepad and type what I say", "open notes and type buy milk". */
    private fun note(task: String, said: Said): Quick? {
        val t = said.latin
        if (said.m("(?:open |start )?(?:up )?$PAD,? (?:and |then )*(?:start )?$WRITE $MY_WORDS") != null ||
            said.m("(?:open |start )?$PAD(?: lo| open chesi)? $NENU $WRITE(?: $CHEY)?") != null ||
            said.m("(?:take|make|write|start|create|open)(?: down)? (?:a |an? new )?(?:note|notes)|new note|note $WRITE") != null && t != "open notes" && t != "open note")
            return Quick.Note("")
        if (said.m("(?:start )?$WRITE $MY_WORDS|start (?:typing|dictation|writing)") != null ||
            said.m("$NENU $WRITE(?: $CHEY)?") != null) return Quick.Note("", here = true)
        val g = said.m("(?:open |start )?(?:up )?$PAD,? (?:and |then )*(?:type|write|note|add)(?: down)?(?: that| this)? (.+)")
            ?: said.m("(?:write|make|take|add|create)(?: down)? (?:a |an? new )?note(?: that| saying| to| about| and (?:type|write))? (.+)")
            ?: said.m("note down(?: that| this)? (.+)") ?: return null
        val text = g[1]!!.value
        // "…and send it to Ravi" is more than a note
        if (Regex("\\b(?:and|then) (?:then )?(?:send|share|open|call|set|close|go|delete|post|forward|play)\\b").containsMatchIn(text)) return null
        // Taken from what was really said, to keep the capital letters and commas
        val raw = task.trim().split(Regex("\\s+")).let { if (it.last().trim('.', '!').equals("please", true)) it.dropLast(1) else it }
        return Quick.Note(raw.takeLast(text.split(" ").size).joinToString(" ").replaceFirstChar { it.uppercase() })
    }

    private val STOP = Regex("^(?:(?:ok |okay )?(?:stop|stop it|stop now|that's all|that is all|i am done|i'm done|aapu|apu|apeyi|apandi|chalu|stap))$")
    private val STOP_END = Regex("(?:^|[ ,.])(?:stop typing|stop writing|stop listening|that's all|that is all|స్టాప్ టైపింగ్)[ .!]*$", RegexOption.IGNORE_CASE)

    /** While writing down speech: the words without a closing "stop typing", and whether it was said. */
    fun untilStop(words: String): Pair<String, Boolean> = when {
        STOP.matches(Said(words).latin) -> "" to true
        STOP_END.containsMatchIn(words) -> words.replace(STOP_END, "").trim() to true
        else -> words.trim() to false
    }

    private val TOMORROW = Regex("\\b(?:for |on )?(?:tomorrow|repu)\\b")
    private val PART_OF_DAY = Regex(" (?:in the |at )?(morning|afternoon|evening|night)\\b")

    /** The alarm, whichever way round it was said: "for 7 am tomorrow", "tomorrow morning at 7". */
    private fun alarm(said: Said): Quick? {
        if (!Regex("\\balarm\\b|^wake me").containsMatchIn(said.latin)) return null
        val tomorrow = TOMORROW.containsMatchIn(said.latin)
        var t = said.latin.replace(TOMORROW, " ").replace(Regex(" o ?'?clock"), "").replace(Regex("\\s+"), " ").trim()
        // "7 in the morning" → "7 am"
        val part = PART_OF_DAY.find(t)?.groupValues?.get(1)
        if (part != null) {
            t = t.replace(PART_OF_DAY, "").replace(Regex("\\s+"), " ").trim()
            if (!Regex("[ap]m\\b").containsMatchIn(t)) {
                val h = Regex("\\d{1,2}").find(t)?.value?.toInt() ?: return null
                val pm = when (part) { "morning" -> false; "night" -> h in 6..11; "afternoon" -> h != 11; else -> true }
                t = t.replace(Regex("(\\d{1,2}(?:[:. ]\\d{2})?)"), if (pm) "$1 pm" else "$1 am")
            }
        }
        return alarmIn(t)?.copy(tomorrow = tomorrow)
    }

    private fun alarmIn(t: String): Quick.Alarm? {
        fun m(p: String) = Regex("^(?:$p)$").find(t)?.groups
        val time = "(\\d{1,2})(?:[:. ](\\d{2}))? ?(am|pm)"
        (m("(?:(?:set|create|put|keep|add) )?(?:up )?(?:an? |the |my )?alarm (?:for |at )*$time")
            ?: m("(?:(?:set|create|put|keep|add) )?(?:an? )?$time alarm(?: $PETTU)?")
            ?: m("$time(?: ?k[iu])? alarm $PETTU")
            ?: m("wake me(?: up)? (?:at |by )?$time"))?.let { g ->
            return alarmAt(g[1]!!.value.toInt(), g[2]?.value?.toInt() ?: 0, g[3]!!.value == "pm")
        }
        // "udayam 6 gantalaku alarm pettu"
        m("(udayam|poddunn?a?|poddunne|madhyahnam|sayantram|ratri) (\\d{1,2})(?:[:. ](\\d{2}))?(?: ?gantala?ku| ?gantalaki| ?ki| ?ku)? alarm $PETTU")?.let { g ->
            val h = g[2]!!.value.toInt()
            val pm = when (g[1]!!.value) {
                "madhyahnam" -> h != 11
                "sayantram" -> true
                "ratri" -> h in 6..11 // "ratri 2" is 2 in the morning
                else -> false
            }
            return alarmAt(h, g[3]?.value?.toInt() ?: 0, pm)
        }
        return null
    }

    /** True when the sentence clearly isn't finished yet: "open WhatsApp and…", "set an alarm for…". */
    fun unfinished(task: String): Boolean = parse(task) == null &&
        Regex("(?:^| )(?:and|then|to|for|with|the|an?|at|of|my|please|chesi|lo|k[iu]|mariyu|alarm|timer|open|play|search|send|message|call|type|write|note down|add|saying|that)$")
            .containsMatchIn(Said(task).latin)

    /** How long to stay quiet before a command counts as finished. */
    fun patience(task: String): Long = when (parse(task)) {
        null -> if (unfinished(task)) 4000L else 2200L
        // These often go on: "open WhatsApp… and message Amma"
        is Quick.OpenApp, is Quick.YouTube, is Quick.Google -> 1900L
        is Quick.Note -> if ((parse(task) as Quick.Note).text.isEmpty()) 1200L else 2500L
        else -> 1200L
    }

    private fun alarmAt(h: Int, min: Int, pm: Boolean): Quick.Alarm? =
        if (h in 1..12 && min < 60) Quick.Alarm(h % 12 + if (pm) 12 else 0, min) else null

    /**
     * The part of a longer task that can be done at once, before the AI takes over:
     * "open YouTube and play ..." → YouTube is already open with the results when the AI starts.
     */
    fun headStart(task: String): Quick? {
        val said = Said(task)
        (said.m("(?:open youtube and )?play (?:the )?(.+?)(?: (?:on|in) youtube)")
            ?: said.m("open youtube and play (?:the )?(.+)")
            ?: said.m("youtube (?:lo|open chesi) (.+?) (?:play $CHEY|pettu|pettandi)"))?.let { g ->
            val q = g[1]!!.value
            // "play the first video" is not something to search for
            if (one(q) && !Regex("\\b(first|second|last|next|this|video|modati)\\b").containsMatchIn(q))
                return Quick.YouTube(said.original(g[1]!!))
        }
        (said.m("(?:open|launch) (?:the |my )?(.+?)(?: app)? (?:and|then) .+")
            ?: said.m("(.+?)(?: app)?(?: n[iu])? open chesi .+"))?.let { g ->
            if (one(g[1]!!.value)) return Quick.OpenApp(said.original(g[1]!!))
        }
        return null
    }

    /** Answers in Telugu when the command was in Telugu script. */
    fun answer(svc: DiveService, task: String, q: Quick): String? {
        val done = run(svc, q) ?: return null
        if (!Telugu.has(task)) return done
        return when (q) {
            is Quick.OpenApp -> "ఓపెన్ చేశాను."
            is Quick.YouTube -> "యూట్యూబ్‌లో వెతికాను."
            is Quick.Google -> "గూగుల్‌లో వెతికాను."
            is Quick.Torch -> if (q.on) "టార్చ్ ఆన్ చేశాను." else "టార్చ్ ఆఫ్ చేశాను."
            is Quick.Volume -> if (q.change > 0) "వాల్యూమ్ పెంచాను." else if (q.change < 0) "వాల్యూమ్ తగ్గించాను." else "మ్యూట్ చేశాను."
            is Quick.Alarm -> "అలారం క్లాక్ యాప్‌కి పంపాను."
            is Quick.Timer -> "టైమర్ క్లాక్ యాప్‌కి పంపాను."
            is Quick.Button, is Quick.Note -> "చేశాను."
            Quick.Battery -> done.filter { it.isDigit() } + " శాతం బ్యాటరీ ఉంది."
            Quick.Time -> "ఇప్పుడు టైమ్ " + done.removePrefix("It's ")
        }
    }

    /** Does it and returns the answer, or null to hand the task to the AI after all. */
    private fun run(svc: DiveService, q: Quick): String? = try {
        when (q) {
            is Quick.OpenApp -> svc.openExactApp(q.name)?.let { "Opened $it." }
            is Quick.YouTube ->
                if (svc.openUri("https://www.youtube.com/results?search_query=" + Uri.encode(q.query)))
                    "Searched YouTube for ${q.query}." else null
            is Quick.Google ->
                if (svc.openUri("https://www.google.com/search?q=" + Uri.encode(q.query)))
                    "Searched Google for ${q.query}." else null
            is Quick.Torch -> torch(svc, q.on)
            is Quick.Note -> null // DiveService does these itself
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
                // A clock app rings at the next 7:00. If that is still today, "tomorrow" needs the AI
                val now = java.util.Calendar.getInstance()
                val passed = now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE) >= q.hour * 60 + q.minute
                if (q.tomorrow && !passed) null else {
                svc.startActivity(Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, q.hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, q.minute)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                val h = if (q.hour % 12 == 0) 12 else q.hour % 12
                "Sent the alarm for %d:%02d %s to your clock app.".format(h, q.minute, if (q.hour < 12) "AM" else "PM")
                }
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
