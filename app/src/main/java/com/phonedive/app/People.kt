package com.phonedive.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Data
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import java.util.Locale

/** Finds who you mean in the phone's contacts. The list stays on the phone: the AI never gets it. */
object People {

    /** [number] is digits with the country code, the way WhatsApp links want it: 919876543210. */
    data class Person(val name: String, val number: String)

    @Volatile private var cache: List<Person> = emptyList()
    @Volatile private var cachedAt = 0L

    fun allowed(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** Everyone with a number, or an empty list when contacts aren't allowed. */
    fun all(ctx: Context): List<Person> {
        if (!allowed(ctx)) return emptyList()
        if (cache.isNotEmpty() && SystemClock.elapsedRealtime() - cachedAt < 2 * 60_000L) return cache
        val out = LinkedHashSet<Person>()
        val onWhatsApp = HashSet<Long>()
        try {
            // WhatsApp marks its users in the contacts, with the exact number it knows them by
            ctx.contentResolver.query(
                Data.CONTENT_URI, arrayOf(Data.CONTACT_ID, Data.DISPLAY_NAME_PRIMARY, Data.DATA1),
                "${Data.MIMETYPE} = ?", arrayOf("vnd.android.cursor.item/vnd.com.whatsapp.profile"), null
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(2).orEmpty()
                    val number = id.substringBefore('@')
                    if (!id.endsWith("@s.whatsapp.net") || number.length < 8 || !number.all { it.isDigit() }) continue
                    out.add(Person(c.getString(1) ?: continue, number))
                    onWhatsApp.add(c.getLong(0))
                }
            }
        } catch (_: Exception) {
        }
        try {
            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            val country = listOf(tm?.simCountryIso, tm?.networkCountryIso, Locale.getDefault().country)
                .firstOrNull { !it.isNullOrBlank() }.orEmpty().uppercase(Locale.ROOT)
            ctx.contentResolver.query(
                Phone.CONTENT_URI,
                arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER, Phone.NORMALIZED_NUMBER), null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    if (c.getLong(0) in onWhatsApp) continue
                    val name = c.getString(1) ?: continue
                    val number = c.getString(2).orEmpty()
                    val full = c.getString(3) ?: PhoneNumberUtils.formatNumberToE164(number, country)
                        ?: number.takeIf { it.trim().startsWith("+") } ?: continue
                    val digits = full.filter { it.isDigit() }
                    if (digits.length >= 8) out.add(Person(name, digits))
                }
            }
        } catch (_: Exception) {
        }
        cache = out.toList()
        cachedAt = SystemClock.elapsedRealtime()
        return cache
    }

    private fun words(s: String) =
        s.lowercase().split(Regex("[^\\p{L}\\p{M}\\p{N}\u200C]+")).filter { it.isNotEmpty() }.map { Telugu.sound(it) }

    /** The people called [who]: the exact name first, then names that contain it, then names that sound the same. */
    fun match(all: List<Person>, who: String, bySound: Boolean = true): List<Person> {
        val w = words(who).let { if (it.size > 1 && it[0] == "my") it.drop(1) else it }
        if (w.isEmpty()) return emptyList()
        val named = all.map { it to words(it.name) }
        named.filter { it.second == w }.map { it.first }.let { if (it.isNotEmpty()) return it }
        named.filter { it.second.containsAll(w) }.map { it.first }.let { if (it.isNotEmpty()) return it }
        val sound = Telugu.skeleton(w.joinToString(""))
        if (!bySound || sound.length < 3) return emptyList()
        return named.filter { (_, n) -> Telugu.skeleton(n.joinToString("")) == sound || n.any { Telugu.skeleton(it) == sound } }
            .map { it.first }
    }

    // One word left over after a name is a message only if it looks like one. Otherwise it is a surname we don't know.
    private val SHORT = setOf("hi", "hii", "hiii", "hello", "hey", "ok", "okay", "yes", "no", "bye", "thanks", "thankyou", "sorry",
        "come", "wait", "done", "sure", "namaste", "sare", "avunu", "ledu", "haan", "congratulations", "congrats", "goodnight", "goodmorning")

    /** Who gets the message, and its words ("" when none were given). Null when nobody in the contacts fits. */
    fun find(all: List<Person>, q: Quick.Message): Pair<List<Person>, String>? {
        if (q.said.isEmpty()) return match(all, q.who).ifEmpty { null }?.let { it to q.text }
        // "Ravi Kumar I am late": the longest beginning that is a name is the name
        val who = q.who.split(" ")
        val said = q.said.split(" ")
        for (n in minOf(4, who.size) downTo 1) {
            val people = match(all, who.take(n).joinToString(" "), bySound = n == 1 || n == who.size)
            if (people.isEmpty()) continue
            val rest = said.drop(n)
            if (rest.size == 1 && who.last() !in SHORT) return null
            return people to rest.joinToString(" ").replaceFirstChar { it.uppercase() }
        }
        return null
    }
}
