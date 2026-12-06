package com.ideasdeveloper.bms.server.i18n

/**
 * A cheap guess of the language of a free text, to avoid sending Spanish (or too little text) to the provider
 * (TRADUCCION_DATOS_DISENO.md §3.3). Counts frequent words of six languages; it only says "confident" when one clearly wins.
 */
object TextLanguageGuess {
    /** [language] is the best candidate (null when there is nothing to judge); [confident] only when it clearly wins. */
    data class Guess(val language: String?, val confident: Boolean)

    private const val MinWords = 4

    private fun words(list: String) = list.split(' ').filter { it.isNotEmpty() }.toSet()

    private val lists: Map<String, Set<String>> = mapOf(
        "es" to words("el la los las un una unos unas de del al y o que en con por para es son esta este estoy estamos quiero quisiera hola mi tu su me te se lo le nos muy mas pero como cuando donde hay tengo tiene gracias buenos dias favor"),
        "en" to words("the a an and or of to in on at for with from by is are was were be been am i you he she it we they my your his her our their this that these those would like have has had do does will can hello not but if so what when where there about"),
        "pt" to words("o os as um uma uns umas de do da dos das no na nos nas e ou que em com por para pelo pela eu voce ele ela nos eles minha meu seu sua nao sim obrigado obrigada ola gostaria quero tenho tem sao esta estou muito mais mas como quando onde"),
        "fr" to words("le la les un une des du de et ou que qui dans avec pour sur par est sont suis nous vous je tu il elle ils elles mon ma mes ton ta votre notre ce cette ces ne pas oui non bonjour merci voudrais aurais avez avons plus mais comme quand"),
        "de" to words("der die das ein eine einen und oder von zu in mit fur auf ist sind bin ich du er sie es wir ihr mein meine dein nicht ja nein hallo danke mochte hatte haben wir aber wie wenn wo bitte auch noch dass"),
        "it" to words("il lo la i gli le un uno una di del della dei delle e o che in con per su da e sono sei siamo io tu lui lei noi voi loro mio mia tuo tua non si no ciao grazie vorrei ho ha abbiamo ma come quando dove anche molto"),
    )

    private val markers = Regex("⟦\\p{Nd}+⟧")
    private val links = Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE)
    private val numbers = Regex("\\p{Nd}+([.,]\\p{Nd}+)*")
    private val letters = Regex("\\p{L}+")
    private val accents = Regex("\\p{M}+")
    private val frequent: Set<String> by lazy { lists.values.flatten().toSet() }

    /** Whether [word] (lower case, without accents) is one of the frequent words of a language: it is never taken as a part of a name alone. */
    fun isFrequentWord(word: String): Boolean = word in frequent

    fun guess(text: String): Guess {
        val clean = text.replace(markers, " ")
            .replace(links, " ")
            .replace(numbers, " ")
            .lowercase()
        val all = letters.findAll(clean).map { it.value }.toList()
        if (all.size < MinWords) return Guess(null, false)
        val folded = all.map { stripAccents(it) }
        val scores = lists.mapValues { (language, list) ->
            var score = folded.count { it in list }
            if (language == "es") score += if (clean.any { it == 'ñ' || it == '¿' || it == '¡' }) 2 else 0
            if (language == "pt") score += if (clean.any { it == 'ã' || it == 'õ' || it == 'ç' }) 2 else 0
            score
        }
        val ranking = scores.entries.sortedByDescending { it.value }
        val best = ranking[0]
        val second = ranking[1].value
        if (best.value == 0) return Guess(null, false)
        val confident = best.value >= 2 && best.value >= 2 * second && best.value >= all.size * 0.15
        return Guess(best.key, confident)
    }

    private fun stripAccents(word: String): String =
        java.text.Normalizer.normalize(word, java.text.Normalizer.Form.NFD).replace(accents, "")
}
