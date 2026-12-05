package com.ideasdeveloper.bms.modules.clientes

import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import java.sql.Connection

/**
 * The texts a company writes for the custom fields of Clientes (names of fields, options of lists, names of sections) in more than one
 * language (0.16.0).
 *
 * - What is stored in `label`, `options` and `name` is always the text in the BASE language: Spanish ([I18n.Source]), whatever the default
 *   language of the company is. It is the value the customers store (options), the identifier a person sees and what uniqueness is checked on.
 * - Somebody who writes with the interface in another language is translated to the base language on save, without asking, and what was
 *   written is kept as the manual translation of that language (`label_translations`, `options_translations`, `name_translations`).
 * - Who reads sees the manual translation of their language, else the automatic one (Core's TextTranslation, with cache, taking Spanish as
 *   the source), else the base text ([Viewer]).
 *
 * Clientes has no provider of its own: the translation goes through Core's TextTranslation, which asks the provider some other module
 * registered (the CRM). Only a label, an option or the name of a section is sent, never the values of the customers. And of the fields, only
 * what the staff wrote in the field editor: the label and the options of a field made by an import (a column heading, the values of its rows,
 * which may be names of customers), by an extension or by an agent are never sent ([ClientesField.labelTranslatable],
 * [ClientesField.translatableOptions]); their manual translations still work.
 */
object ClientesFieldTexts {
    /**
     * Machine translation of short texts written by the staff, for the editors. Returns the texts in [to] (same size and order) with null
     * where there is no translation: no provider or key, the provider is resting after a failure, or it failed.
     */
    fun interface Translator {
        fun translate(texts: List<String>, from: String, to: String): List<String?>
    }

    /** The translator of Core for the company [companyCode] (never throws; null per text when there is no answer). */
    fun coreTranslator(access: ModuleAccessService, tenant: Connection, companyCode: String): Translator = Translator { texts, from, to ->
        runCatching { access.textTranslation.translateNow(companyCode, texts, from, to) }.getOrDefault(texts.map { null })
    }

    /** Where the translator comes from; tests replace it (restoring it afterwards). */
    @Volatile
    var translatorOf: (ModuleAccessService, Connection, String) -> Translator = { access, tenant, company -> coreTranslator(access, tenant, company) }

    /** Where the automatic translation to the language of the request comes from (base texts -> that language); tests replace it. */
    @Volatile
    var autoOf: (ModuleAccessService, Connection, String, List<String>) -> List<String> = { access, tenant, company, texts -> autoLabels(access, tenant, company, texts) }

    /**
     * Who writes and for whom: the [language] of the person (interface language of the request), the [base] language, the [translator] and
     * [auto], the automatic translation of base texts into [language] (what the person sees, cache included).
     */
    class Env(
        val language: String,
        val base: String,
        val translator: Translator,
        val auto: (List<String>) -> List<String> = { it },
    ) {
        val writesInBase get() = language == base
    }

    /** The environment of the request for the company [companyCode] whose database is [tenant]. */
    fun env(access: ModuleAccessService, tenant: Connection, companyCode: String): Env = Env(
        I18n.language(), I18n.Source, translatorOf(access, tenant, companyCode),
        auto = { texts -> autoOf(access, tenant, companyCode, texts) },
    )

    /**
     * [texts] (Spanish) in the language of the request: from the cache of Core, asking the provider for the misses (one batch, in the
     * background, a short wait). Without provider, or on failure, the texts come back as they are.
     */
    fun autoLabels(access: ModuleAccessService, tenant: Connection, companyCode: String, texts: List<String>): List<String> {
        val target = I18n.language()
        if (texts.isEmpty() || target == I18n.Source || target !in I18n.Languages) return texts
        return runCatching { access.textTranslation.translateFrom(companyCode, tenant, texts, I18n.Source, target) }.getOrDefault(texts)
    }

    /**
     * The [env] ready for a transaction: every text that [plan] would send to the translator is translated NOW, in one call (the provider is
     * not waited for with a row locked, and its failure cannot abort the transaction), and the automatic translations that [plan] reads are
     * kept. [plan] is run once on a copy of [env] that only records the texts; it must not write anything. If it fails (invalid request), the
     * result translates nothing: the real pass raises the same error.
     */
    fun prefetched(env: Env, plan: (Env) -> Unit): Env {
        val wanted = LinkedHashSet<String>()
        val remembered = HashMap<String, String>()
        val auto: (List<String>) -> List<String> = { texts ->
            val missing = texts.filter { it !in remembered }.distinct()
            if (missing.isNotEmpty()) {
                val answers = env.auto(missing)
                if (answers.size == missing.size) missing.zip(answers).forEach { (text, answer) -> remembered[text] = answer }
            }
            texts.map { remembered[it] ?: it }
        }
        val recorder = Env(env.language, env.base, Translator { texts, _, _ -> wanted += texts; texts.map { null } }, auto)
        try {
            plan(recorder)
        } catch (_: Exception) {
            return Env(env.language, env.base, Translator { texts, _, _ -> texts.map { null } }, auto)
        }
        val list = wanted.toList()
        val answers = if (list.isEmpty()) emptyList() else runCatching { env.translator.translate(list, env.language, env.base) }.getOrNull()?.takeIf { it.size == list.size } ?: list.map { null }
        val byText = list.zip(answers).toMap()
        return Env(env.language, env.base, Translator { texts, _, _ -> texts.map { byText[it] } }, auto)
    }

    /** The visible note when a text could not be translated to the base language; what was written is saved as the base text. */
    fun untranslatedNote(): String = tr("No se pudo traducir al idioma base; revísalo.")

    /** What is saved for a text: the text in the base language, its translations by language and whether the translation to the base failed. */
    data class Written(val base: String, val translations: Map<String, String>, val untranslated: Boolean = false)

    /** What a text is now, for the editor: the base text, its manual translations and what the person saw in their language. */
    data class Existing(val base: String, val translations: Map<String, String>, val shown: String)

    /**
     * The text saved for what the person wrote in [written] (their language) and in [others] (the other languages of the form, by code; a
     * language that is not in the map keeps what [existing] has).
     *
     * - Writing in the base language: it is the base text and each other language is its manual translation (blank: none).
     * - Writing in another language: it is kept as the manual translation of that language and translated to the base language, unless the
     *   person wrote the base text themselves (their base field differs from what was saved) or did not touch the text.
     */
    fun resolve(written: String, others: Map<String, String>, env: Env, existing: Existing?, max: Int): Written {
        val given = others.filterKeys { it != env.language }.mapValues { it.value.trim() }
        val retained = existing?.translations.orEmpty().filterKeys { it != env.language && it != env.base && it !in given }
        val middle = given.filterKeys { it != env.base }.filterValues { it.isNotEmpty() } + retained
        if (env.writesInBase) return Written(written.take(max), middle)
        val explicit = given[env.base].orEmpty()
        val explicitChange = explicit.isNotEmpty() && explicit != existing?.base
        val untouched = existing != null && (written == existing.shown || written == existing.base || written == existing.translations[env.language])
        if (untouched) {
            val kept = existing!!.translations[env.language]?.let { mapOf(env.language to it) }.orEmpty()
            return Written(if (explicitChange) explicit.take(max) else existing.base, middle + kept)
        }
        val translations = middle + (env.language to written)
        if (explicitChange) return Written(explicit.take(max), translations)
        val translated = env.translator.translate(listOf(written), env.language, env.base).singleOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        return if (translated != null) Written(translated.take(max), translations) else Written(written.take(max), translations, untranslated = true)
    }

    /** What the options of a list are now: base options, manual translations by base option and what the person saw in their language. */
    data class ExistingOptions(val options: List<String>, val translations: Map<String, Map<String, String>>, val shown: List<String>)

    data class WrittenOptions(val options: List<String>, val translations: Map<String, Map<String, String>>, val untranslated: Boolean = false)

    /**
     * The options saved for the lines the person wrote ([written], in their language) and the lines of the other languages ([others], by code,
     * line by line in the same order; a language that is not there keeps what [existing] has).
     *
     * An option of the list that is written again as it was (in the base language, as translated by hand or as shown) stays the same option; a
     * new one is translated to the base language, or takes the base line when the person wrote it. Options are never renamed in the customers.
     */
    fun resolveOptions(written: List<String>, others: Map<String, List<String>>, env: Env, existing: ExistingOptions?, max: Int): WrittenOptions {
        val rows = written.mapIndexedNotNull { index, line -> line.trim().takeIf { it.isNotEmpty() }?.let { index to it } }
        val baseLines = others[env.base].orEmpty()
        val known = rows.associate { (index, text) ->
            index to existing?.let { current ->
                current.options.indices.firstOrNull { k ->
                    val option = current.options[k]
                    text == option || text == current.shown.getOrNull(k) || text == current.translations[option]?.get(env.language)
                }?.let { current.options[it] }
            }
        }
        val pending = if (env.writesInBase) emptyList() else rows.filter { (index, _) -> known[index] == null && baseLines.getOrNull(index)?.trim().isNullOrEmpty() }
        val translated = if (pending.isEmpty()) emptyList() else env.translator.translate(pending.map { it.second }, env.language, env.base)
        var untranslated = false
        val byIndex = pending.map { it.first }.zip(translated).toMap()
        val entries = rows.map { (index, text) ->
            val keptOption = known[index]
            val explicit = baseLines.getOrNull(index)?.trim().orEmpty()
            val option = when {
                env.writesInBase -> text
                keptOption != null -> keptOption
                explicit.isNotEmpty() -> explicit
                else -> (byIndex[index]?.trim()?.takeIf { it.isNotEmpty() } ?: text.also { untranslated = true })
            }.take(max)
            val manual = linkedMapOf<String, String>()
            if (!env.writesInBase) {
                val previous = existing?.translations?.get(option)?.get(env.language)
                if (keptOption != null) previous?.let { manual[env.language] = it } else manual[env.language] = text
            }
            others.forEach { (language, lines) ->
                if (language == env.language || language == env.base) return@forEach
                lines.getOrNull(index)?.trim()?.takeIf { it.isNotEmpty() }?.let { manual[language] = it }
            }
            existing?.translations?.get(option)?.forEach { (language, text) ->
                if (language != env.language && language != env.base && language !in others) manual.putIfAbsent(language, text)
            }
            option to manual.toMap()
        }
        val distinct = entries.distinctBy { it.first.lowercase() }
        return WrittenOptions(distinct.map { it.first }, distinct.filter { it.second.isNotEmpty() }.associate { it.first to it.second }, untranslated)
    }

    /**
     * What the people who read the fields see: the manual translation of their language, else the automatic one (Core, cached), else the base
     * text. The options carry their own labels ([optionLabels]), so they never go through the dictionary of the interface.
     */
    class Viewer(
        private val fields: List<ClientesField>,
        private val sections: List<ClientesFieldSection>,
        private val language: String,
        private val base: String,
        private val auto: (List<String>) -> List<String> = { it },
    ) {
        private fun manual(translations: Map<String, String>?): String? = translations?.get(language)?.takeIf { it.isNotBlank() }

        // One call for every text with no manual translation: the cache of Core answers it and the provider is asked once.
        private val translated: Map<String, String> by lazy {
            if (language == base) return@lazy emptyMap()
            val pending = buildList {
                fields.forEach { field ->
                    if (field.labelTranslatable && manual(field.labelTranslations) == null) add(field.label)
                    field.options.forEach { option -> if (option in field.translatableOptions && manual(field.optionTranslations[option]) == null) add(option) }
                }
                sections.filter { !it.isSystem && manual(it.translations) == null }.forEach { add(it.name) }
            }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val answers = runCatching { auto(pending) }.getOrNull()?.takeIf { it.size == pending.size } ?: return@lazy emptyMap()
            pending.zip(answers).toMap()
        }

        // [automatic]: the text may go to the provider (the staff wrote it); otherwise only a manual translation changes it.
        private fun text(text: String, translations: Map<String, String>?, automatic: Boolean = true): String =
            if (language == base) text else manual(translations) ?: (if (automatic) translated[text.trim()] else null) ?: text

        fun label(field: ClientesField): String = text(field.label, field.labelTranslations, field.labelTranslatable)

        fun option(field: ClientesField, option: String): String = text(option, field.optionTranslations[option], option in field.translatableOptions)

        /** What each option of a list shows (same order as the options), or empty for a field without options. */
        fun optionLabels(field: ClientesField): List<String> = field.options.map { option(field, it) }

        /** A section: the company's own as it wrote it; the system one from the catalog unless the company translated it. */
        fun section(section: ClientesFieldSection): String =
            if (section.isSystem) manual(section.translations) ?: tr(section.name) else text(section.name, section.translations)
    }
}
