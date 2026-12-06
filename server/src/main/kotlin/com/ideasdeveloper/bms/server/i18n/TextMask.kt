package com.ideasdeveloper.bms.server.i18n

import java.text.Normalizer

/**
 * Hides from the translation provider what must never reach it (names, addresses, emails, phones, numbers, dates and links of a record):
 * each piece is replaced by a marker ⟦n⟧ and put back in the translation by [unmask] (TRADUCCION_DATOS_DISENO.md §3.3).
 */
object TextMask {
    /** [text] with markers numbered by order of appearance; [values] are the hidden pieces (marker i is values[i]). */
    data class Masked(val text: String, val values: List<String>)

    private val literalMarker = Regex("⟦\\p{Nd}+⟧")
    private val marker = Regex("⟦(\\d+)⟧")
    private val url = Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE)
    // A bare domain: with a path (any TLD: miweb.com/oferta, bit.ly/abc, wa.me/34...) or with a known TLD and nothing after it (miweb.com).
    // "hola.como" is not a domain: "como" is not a TLD and there is no path.
    private val domain = Regex(
        "(?<![\\p{L}\\p{N}@._%+-])(?:[\\p{L}\\p{N}][\\p{L}\\p{N}-]*\\.)+(?:\\p{L}{2,}/\\S*|(?:" + KnownTlds + ")(?![\\p{L}\\p{N}])(?:/\\S*)?)",
        RegexOption.IGNORE_CASE,
    )
    // The same with a path only: what the answer check ([introducesData]) looks for. A bare "hotel.Es posible" (a missing space after a full stop)
    // is not a link; the links with a scheme or www, the domains with a path, the emails and the phones are still caught.
    private val domainWithPath = Regex(
        "(?<![\\p{L}\\p{N}@._%+-])(?:[\\p{L}\\p{N}][\\p{L}\\p{N}-]*\\.)+\\p{L}{2,}/\\S*",
        RegexOption.IGNORE_CASE,
    )
    // Also "ana @ x.com", "ana(at)x.com", "ana [at] x (dot) com".
    private val email = Regex(
        "[\\p{L}\\p{N}._%+-]+\\s*(?:@|\\(at\\)|\\[at\\])\\s*[\\p{L}\\p{N}-]+(?:(?:\\.|\\s*\\(dot\\)\\s*|\\s*\\[dot\\]\\s*)[\\p{L}\\p{N}-]+)*" +
            "(?:\\.|\\s*\\(dot\\)\\s*|\\s*\\[dot\\]\\s*)\\p{L}{2,}",
        RegexOption.IGNORE_CASE,
    )
    // \p{Nd}: any decimal digit, also the Arabic-Indic, Devanagari or full-width ones.
    private val phone = Regex("\\+?\\p{Nd}[\\p{Nd}\\s().-]{6,}\\p{Nd}")
    private val date = Regex("\\p{Nd}{1,4}[/.-]\\p{Nd}{1,2}[/.-]\\p{Nd}{1,4}")
    private val number = Regex("\\p{Nd}+([.,]\\p{Nd}+)*")
    private val word = Regex("[\\p{L}\\p{N}]+")
    private val nameGap = Regex("[\\s'’-]{1,3}")
    private val accents = Regex("\\p{M}+")
    private const val UrlTail = ".,;:!?)"

    // TLDs that are taken as a domain without a path. Words that are also common TLDs in prose (it, in, at, to, me, is) are left out;
    // wa.me and t.me are caught when they carry a path, like any other domain.
    private const val KnownTlds = "com|net|org|info|biz|io|co|ly|gl|gg|tv|app|dev|xyz|online|site|shop|store|link|page|club|pro|mobi|" +
        "es|mx|ar|cl|pe|uy|ve|ec|bo|py|br|pt|fr|de|uk|us|ca|eu|nl|be|ch|ru|cn|jp|au|nz|ie|se|dk|fi|pl|cz|gr|tr|ae|za|kr|hk|sg|tw|ai|cc|ws"

    // Particles of names: masked only next to a strong part of the same name ("de la Cruz"), never alone ("la casa de la playa").
    private val particles = setOf(
        "de", "del", "la", "las", "los", "da", "das", "do", "dos", "di", "du", "van", "von", "der", "den", "le", "y", "e", "el", "al",
        "bin", "ibn", "ben", "ter", "ten", "st",
    )

    // Words of everyday business text that a one-word value of the record can coincide with ("Yes", "Hotel", "Room", "Email", "casa"):
    // hiding them in every appearance would break the text; only values that are not one of them (and not a frequent word nor a particle) hide alone.
    private val commonWords = setOf(
        "yes", "no", "ok", "hotel", "hostal", "room", "rooms", "suite", "email", "mail", "phone", "name", "address", "home", "house", "casa", "hogar",
        "habitacion", "habitaciones", "reserva", "reservas", "booking", "bookings", "cliente", "client", "customer", "guest", "guests", "family", "familia",
        "madrid", "barcelona", "spain", "espana", "service", "servicio", "price", "precio", "night", "noche", "noches", "weekend", "breakfast", "desayuno",
        "si", "oui", "non", "ja", "nein", "sim", "nao", "mr", "mrs", "sr", "sra", "dr",
    )

    // Own values with more words than this are only hidden whole (a long note would hide every word of the text).
    private const val MaxSplitWords = 3

    private data class Span(val start: Int, val end: Int)

    /**
     * Hides the pieces of [text]. [own] are the values of the record (email, phone, code, fields...) hidden wherever they appear, whole and,
     * when they are short (up to three words), word by word. [names] are the names of the person, always split into parts. Both are
     * compared without accents nor case ("Muñoz" also hides "MUNOZ"), keeping the positions of [text].
     *
     * A part of a name (or of a short value) is "strong" with 3 or more letters and when it is not a frequent word of a language; "weak"
     * with 2 letters or when it is a particle (de, la, van...) or a frequent word. A strong part is hidden wherever it appears as a whole
     * word; a weak one only inside a run of parts of the record (separated by spaces, hyphens or apostrophes) that has a strong one: "Li Wei"
     * and "de la Cruz" are hidden, a loose "de", "la" or "Li" is not.
     */
    fun mask(text: String, own: Collection<String> = emptyList(), names: Collection<String> = emptyList()): Masked =
        maskNormalized(nfc(text), own.map(::nfc), names.map(::nfc), looseDomains = true)

    // [text] and the values arrive in NFC: a text in decomposed form ("n" + U+0303) must not slip past the comparison. The returned text and
    // the hidden values are those of the NFC text, so positions and [unmask] stay coherent.
    private fun maskNormalized(text: String, own: Collection<String>, names: Collection<String>, looseDomains: Boolean): Masked {
        val spans = ArrayList<Span>()
        literalMarker.findAll(text).forEach { spans += Span(it.range.first, it.range.last + 1) }
        val folded = fold(text)
        (own.map { fold(it.trim()) to false } + names.map { fold(it.trim()) to true }).filter { (value, isName) -> hidesAlone(value, isName) }.map { it.first }.toSet().forEach { value ->
            Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(value) + "(?![\\p{L}\\p{N}])").findAll(folded).forEach { spans += Span(it.range.first, it.range.last + 1) }
        }
        spans += nameRuns(folded, own, names)
        listOf(url, if (looseDomains) domain else domainWithPath).forEach { regex ->
            regex.findAll(text).forEach {
                var end = it.range.last + 1
                while (end > it.range.first + 1 && text[end - 1] in UrlTail) end--
                spans += Span(it.range.first, end)
            }
        }
        listOf(email, phone, date, number).forEach { regex ->
            regex.findAll(text).forEach { spans += Span(it.range.first, it.range.last + 1) }
        }
        // The one that starts first wins; at the same start, the longest; overlapping ones are dropped.
        val chosen = ArrayList<Span>()
        var covered = 0
        spans.sortedWith(compareBy<Span> { it.start }.thenByDescending { it.end }).forEach { span ->
            if (span.start >= covered) {
                chosen += span
                covered = span.end
            }
        }
        val out = StringBuilder()
        val values = ArrayList<String>()
        var position = 0
        chosen.forEach { span ->
            out.append(text, position, span.start).append("⟦").append(values.size).append("⟧")
            values += text.substring(span.start, span.end)
            position = span.end
        }
        out.append(text, position, text.length)
        return Masked(out.toString(), values)
    }

    /**
     * True when [translated] (still with its markers) carries a link, email, phone, date or number that is not a marker: everything of that
     * kind was hidden before sending, so it can only come from the provider (an injected instruction, an invented contact). The caller
     * then discards the translation.
     */
    fun introducesData(translated: String): Boolean = maskNormalized(nfc(translated), emptyList(), emptyList(), looseDomains = false).values.any { !literalMarker.matches(it) }

    private fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)

    /**
     * Whether a (folded) own value is hidden wherever it appears as a whole word. Several words: always (3+ characters). One word: only when
     * it is strong, like the parts of a name (3+ letters, not a frequent word nor a particle); a value that is not the name of the person also
     * needs 4+ letters and not to be a common word ("Yes", "Hotel", "Room"). A code with digits ("CL0042") is not a word: 3+ characters.
     */
    private fun hidesAlone(value: String, isName: Boolean): Boolean {
        if (value.length < 3) return false
        if (word.findAll(value).count() > 1 || value.any { it.isDigit() }) return true
        val letters = value.count { it.isLetter() }
        if (value in particles || TextLanguageGuess.isFrequentWord(value)) return false
        return if (isName) letters >= 3 else letters >= 4 && value !in commonWords
    }

    // Runs of parts of the record in the folded text: hidden when they have a strong part.
    private fun nameRuns(folded: String, own: Collection<String>, names: Collection<String>): List<Span> {
        val strong = HashSet<String>()
        val weak = HashSet<String>()
        val sources = names.map { it to true } + own.filter { value -> word.findAll(value).count() <= MaxSplitWords }.map { it to false }
        sources.forEach { (source, isName) ->
            val value = source
            // A one-word value of the record that is not strong (see [hidesAlone]) does not hide itself in the runs either.
            val single = !isName && word.findAll(value).count() == 1 && value.none { it.isDigit() }
            if (single && !hidesAlone(fold(value), false)) return@forEach
            word.findAll(fold(value)).map { it.value }.forEach { part ->
                val letters = part.count { it.isLetter() }
                when {
                    part in particles || (letters >= 2 && TextLanguageGuess.isFrequentWord(part)) -> weak += part
                    letters >= 3 -> strong += part
                    letters == 2 && part.length == 2 -> weak += part
                }
            }
        }
        weak.removeAll(strong)
        if (strong.isEmpty()) return emptyList()
        val runs = ArrayList<Span>()
        var runStart = -1
        var runEnd = -1
        var hasStrong = false
        fun close() {
            if (runStart >= 0 && hasStrong) runs += Span(runStart, runEnd)
            runStart = -1
            hasStrong = false
        }
        word.findAll(folded).forEach { token ->
            val part = token.value
            val isStrong = part in strong
            if (!isStrong && part !in weak) {
                close()
                return@forEach
            }
            val start = token.range.first
            if (runStart >= 0 && !nameGap.matches(folded.substring(runEnd, start))) close()
            if (runStart < 0) runStart = start
            runEnd = token.range.last + 1
            if (isStrong) hasStrong = true
        }
        close()
        return runs
    }

    /** [text] in lower case and without accents, with the same length (each character folds to one), so positions keep matching. */
    internal fun fold(text: String): String {
        val out = CharArray(text.length)
        for (index in text.indices) {
            val char = text[index]
            out[index] = if (char.code < 128) {
                char.lowercaseChar()
            } else {
                val base = Normalizer.normalize(char.toString(), Normalizer.Form.NFD).replace(accents, "")
                (if (base.length == 1) base[0] else char).lowercaseChar()
            }
        }
        return String(out)
    }

    /**
     * Puts the hidden pieces back into [translated]. Null when a marker is missing, repeated or unknown (the provider broke it): the caller
     * then keeps the original text.
     */
    fun unmask(translated: String, masked: Masked): String? {
        val seen = HashSet<Int>()
        for (match in marker.findAll(translated)) {
            val index = match.groupValues[1].toIntOrNull() ?: return null
            if (index !in masked.values.indices || !seen.add(index)) return null
        }
        if (seen.size != masked.values.size) return null
        return marker.replace(translated) { masked.values[it.groupValues[1].toInt()].let(Regex::escapeReplacement) }
    }
}
