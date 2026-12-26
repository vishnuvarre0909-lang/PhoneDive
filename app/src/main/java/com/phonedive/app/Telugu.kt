package com.phonedive.app

/** Reads Telugu script by sound, so "వాట్సాప్ ఓపెన్ చేయి" and "WhatsApp open cheyi" mean the same. */
object Telugu {

    fun has(s: String) = s.any { it in '\u0C00'..'\u0C7F' }

    private val consonants = mapOf(
        'క' to "k", 'ఖ' to "kh", 'గ' to "g", 'ఘ' to "gh", 'ఙ' to "n", 'చ' to "ch", 'ఛ' to "ch", 'జ' to "j",
        'ఝ' to "jh", 'ఞ' to "n", 'ట' to "t", 'ఠ' to "t", 'డ' to "d", 'ఢ' to "d", 'ణ' to "n", 'త' to "t",
        'థ' to "th", 'ద' to "d", 'ధ' to "dh", 'న' to "n", 'ప' to "p", 'ఫ' to "f", 'బ' to "b", 'భ' to "bh",
        'మ' to "m", 'య' to "y", 'ర' to "r", 'ఱ' to "r", 'ల' to "l", 'ళ' to "l", 'వ' to "v", 'శ' to "sh",
        'ష' to "sh", 'స' to "s", 'హ' to "h"
    )
    private val vowels = mapOf(
        'అ' to "a", 'ఆ' to "a", 'ఇ' to "i", 'ఈ' to "i", 'ఉ' to "u", 'ఊ' to "u", 'ఋ' to "ru", 'ఎ' to "e",
        'ఏ' to "e", 'ఐ' to "ai", 'ఒ' to "o", 'ఓ' to "o", 'ఔ' to "au"
    )
    private val signs = mapOf(
        '\u0C3E' to "a", '\u0C3F' to "i", '\u0C40' to "i", '\u0C41' to "u", '\u0C42' to "u", '\u0C43' to "ru",
        '\u0C46' to "e", '\u0C47' to "e", '\u0C48' to "ai", '\u0C4A' to "o", '\u0C4B' to "o", '\u0C4C' to "au",
        '\u0C4D' to "" // no vowel
    )

    /** One word in Telugu script → its sound in English letters. */
    fun sound(word: String): String {
        val out = StringBuilder()
        val s = word.filter { it != '\u200C' && it != '\u200D' }
        for ((i, ch) in s.withIndex()) {
            val next = s.getOrNull(i + 1)
            when {
                ch in consonants -> {
                    out.append(consonants[ch])
                    if (next == null || next !in signs) out.append('a')
                }
                ch in vowels -> out.append(vowels[ch])
                ch in signs -> out.append(signs[ch])
                ch == '\u0C02' -> out.append(if (next == null || next in "పఫబభమ") "m" else "n") // ం
                ch in '\u0C66'..'\u0C6F' -> out.append(ch - '\u0C66') // Telugu digits
                ch == '\u0C03' -> out.append('h')
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    // English words the way they sound in Telugu script
    private val english = mapOf(
        "opan" to "open", "an" to "on", "af" to "off", "aph" to "off", "tarch" to "torch", "tarchi" to "torch",
        "lait" to "light", "yutyub" to "youtube", "yutub" to "youtube", "gugul" to "google", "serch" to "search",
        "valyum" to "volume", "volyum" to "volume", "alaram" to "alarm", "taimar" to "timer",
        "taim" to "time", "byatari" to "battery", "byatri" to "battery", "batari" to "battery", "hom" to "home",
        "byak" to "back", "myut" to "mute", "skrin" to "screen", "shat" to "shot", "skrinshat" to "screenshot",
        "skrinshot" to "screenshot", "flashlait" to "flashlight", "lak" to "lock", "fon" to "phone", "yap" to "app",
        "ple" to "play", "plis" to "please", "krom" to "chrome", "jimeyil" to "gmail", "jimail" to "gmail",
        "jimel" to "gmail", "saund" to "sound", "taip" to "type", "nots" to "notes", "not" to "note",
        "notpyad" to "notepad", "pyad" to "pad", "notpad" to "notepad", "stap" to "stop",
        "vatsap" to "whatsapp", "vatsapp" to "whatsapp", "vatsyap" to "whatsapp", "mesej" to "message", "meseji" to "message", "sendu" to "send"
    )

    fun word(w: String): String {
        if (!has(w)) return w
        val s = sound(w)
        english[s]?.let { return it }
        // "in YouTube" is often written as one word
        if (s.endsWith("lo")) english[s.dropLast(2)]?.let { return it + "lo" }
        return s
    }

    /** Only the consonant sounds, for comparing app names: WhatsApp and వాట్సాప్ both become "vtsp". */
    fun skeleton(name: String): String {
        val telugu = has(name)
        var s = (if (telugu) name.split(" ").joinToString("") { sound(it) } else name).lowercase()
        if (!telugu) s = s.replace("ck", "k").replace("ph", "f").replace("x", "ks").replace("w", "v")
            .replace("z", "j").replace("q", "k").replace("ch", "C").replace(Regex("c(?=[eiy])"), "s")
            .replace("c", "k").replace(Regex("(?<!g)g(?=[eiy])"), "j")
        else s = s.replace("ch", "C")
        return s.filter { it.isLetterOrDigit() && it !in "aeiouyh" }.replace(Regex("(.)\\1+"), "$1")
    }
}
