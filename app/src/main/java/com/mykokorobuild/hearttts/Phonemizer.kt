package com.mykokorobuild.hearttts

import android.content.Context
import org.json.JSONObject

class Word(val start: Int, val end: Int, val from: Int, val to: Int)
class Chunk(val ids: LongArray, val words: List<Word>)

/** Dictionary-based port of the core of misaki (US English). */
class Phonemizer(context: Context) {
    private fun load(c: Context, n: String) =
        JSONObject(c.assets.open(n).bufferedReader().use { it.readText() })

    private val gold = load(context, "us_gold.json")
    private val silver = load(context, "us_silver.json")
    private val vocab = load(context, "vocab.json")
    private val tokens = Regex("""\d+(?:,\d{3})*(?:\.\d+)?|\p{L}+(?:['’]\p{L}+)*|[;:,.!?—…"()“”]""")

    init { Espeak.init(context) }

    private fun entry(d: JSONObject, w: String): String? = when (val v = d.opt(w)) {
        is String -> v
        is JSONObject -> v.opt("DEFAULT") as? String
        else -> null
    }

    private fun lookup(w: String): String? {
        val forms = listOf(w, w.lowercase(), w.lowercase().replaceFirstChar { it.uppercase() })
        for (d in listOf(gold, silver)) for (f in forms) entry(d, f)?.let { return it }
        return null
    }

    private fun suffix(w: String): String? {
        val l = w.lowercase()
        fun first(vararg s: String) = s.filter { it.length > 1 }.firstNotNullOfOrNull { lookup(it) }
        fun undoubled(s: String) = if (s.length > 2 && s.last() == s[s.length - 2]) s.dropLast(1) else ""
        if (l.endsWith("'s") || (l.endsWith("s") && !l.endsWith("ss"))) {
            val p = when {
                l.endsWith("'s") -> first(l.dropLast(2))
                l.endsWith("ies") -> first(l.dropLast(3) + "y", l.dropLast(1))
                else -> first(l.dropLast(1), if (l.endsWith("es")) l.dropLast(2) else "")
            } ?: return null
            return p + when (p.last()) {
                in "ptkfθ" -> "s"
                in "szʃʒʧʤ" -> "ᵻz"
                else -> "z"
            }
        }
        if (l.endsWith("ed")) {
            val s = l.dropLast(2)
            val p = (if (l.endsWith("ied")) first(l.dropLast(3) + "y") else null)
                ?: first(l.dropLast(1), s, undoubled(s)) ?: return null
            return p + when (p.last()) {
                in "pkfθʃsʧ" -> "t"
                in "td" -> "ᵻd"
                else -> "d"
            }
        }
        if (l.endsWith("ing")) {
            val s = l.dropLast(3)
            return first(s, s + "e", undoubled(s))?.plus("ɪŋ")
        }
        return null
    }

    private fun spell(w: String) =
        w.filter { it.isLetter() }.mapNotNull { lookup(it.uppercase()) }.joinToString("")

    private fun word(raw: String, next: String): String {
        val w = raw.replace('’', '\'')
        val vowel = next.firstOrNull()?.lowercaseChar()?.let { it in "aeiou" } == true
        when (w.lowercase()) {
            "the" -> return if (vowel) "ði" else "ðə"
            "to" -> return if (vowel) "tʊ" else "tə"
            "a" -> return "ɐ"
            "an" -> return "ɐn"
        }
        lookup(w)?.let { return it }
        suffix(w)?.let { return it }
        // Compounds: split into two known words.
        for (i in w.length - 3 downTo 3) {
            val a = lookup(w.substring(0, i)) ?: continue
            val b = lookup(w.substring(i)) ?: continue
            return a + b
        }
        return Espeak.phonemes(w) ?: spell(w)
    }

    private val small = ("zero one two three four five six seven eight nine ten eleven twelve " +
        "thirteen fourteen fifteen sixteen seventeen eighteen nineteen").split(" ")
    private val tens = "x x twenty thirty forty fifty sixty seventy eighty ninety".split(" ")

    private fun say(n: Long): String {
        if (n < 20) return small[n.toInt()]
        if (n < 100) return tens[(n / 10).toInt()] + if (n % 10 > 0) " " + small[(n % 10).toInt()] else ""
        for ((v, name) in listOf(1_000_000_000L to "billion", 1_000_000L to "million",
            1000L to "thousand", 100L to "hundred")) {
            if (n >= v) return say(n / v) + " " + name + if (n % v > 0) " " + say(n % v) else ""
        }
        return ""
    }

    private fun number(t: String): String {
        val parts = t.replace(",", "").split(".")
        val i = parts[0]
        fun digits(s: String) = s.map { small[it - '0'] }.joinToString(" ")
        val n = i.toLongOrNull()
        var out = when {
            n == null || i.length > 12 || (i.length > 1 && i[0] == '0') -> digits(i)
            parts.size == 1 && t.length == 4 && (n in 1100..1999 || n in 2010..2099) ->
                say(n / 100) + " " + when {
                    n % 100 == 0L -> "hundred"
                    n % 100 < 10 -> "oh " + say(n % 100)
                    else -> say(n % 100)
                }
            else -> say(n)
        }
        if (parts.size > 1) out += " point " + digits(parts[1])
        return out.split(" ").joinToString(" ") { lookup(it) ?: "" }
    }

    fun chunks(text: String): Sequence<Chunk> = sequence {
        var ids = mutableListOf(0L)
        var words = mutableListOf<Word>()
        var lastEnd = 0
        fun add(s: String) {
            for (c in s) if (vocab.has(c.toString()) && ids.size <= 510) ids.add(vocab.getLong(c.toString()))
        }
        fun take(): Chunk {
            ids.add(0L)
            val chunk = Chunk(ids.toLongArray(), words)
            ids = mutableListOf(0L)
            words = mutableListOf()
            return chunk
        }
        val all = tokens.findAll(text).toList()
        for ((i, m) in all.withIndex()) {
            val t = m.value
            val isWord = t[0].isLetterOrDigit()
            val ph = when {
                t[0].isDigit() -> number(t)
                isWord -> word(t, all.getOrNull(i + 1)?.value ?: "")
                else -> t
            }.replace('ɾ', 'T').replace('ʔ', 't')
            if (ids.size + ph.length > 500 && ids.size > 1) yield(take())
            if (ids.size > 1 && m.range.first > lastEnd) add(" ")
            val from = ids.size
            add(ph)
            if (isWord) words.add(Word(m.range.first, m.range.last + 1, from, ids.size))
            lastEnd = m.range.last + 1
            val boundary = text.getOrNull(lastEnd)?.isWhitespace() ?: true
            if (boundary && (t in listOf(".", "!", "?") || (ids.size > 150 && t in listOf(",", ";", ":"))))
                yield(take())
        }
        if (ids.size > 1) yield(take())
    }
}
