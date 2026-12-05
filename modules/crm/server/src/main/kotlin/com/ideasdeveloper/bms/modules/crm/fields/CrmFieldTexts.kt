package com.ideasdeveloper.bms.modules.crm.fields

import com.ideasdeveloper.bms.modules.crm.CrmFieldSection
import com.ideasdeveloper.bms.modules.crm.CrmFieldSections
import com.ideasdeveloper.bms.modules.crm.CrmHttp
import com.ideasdeveloper.bms.modules.crm.CrmJavaHttp
import com.ideasdeveloper.bms.modules.crm.CrmTranslate

import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.customers.CrmCustomerEvents
import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.TextTranslation
import com.ideasdeveloper.bms.server.i18n.tr
import java.sql.Connection

/**
 * The texts a company writes in the lead form (names of fields, options of lists, names of its own sections) in more than one language
 * (CRM 0.45.0).
 *
 * - What is stored in `label`, `options` and `name` is always the text in the BASE language: Spanish, the language the app is written in,
 *   whatever the default language of the company is. It stays the value, the key and what the leads keep.
 * - Somebody who writes with the interface in another language is translated to the base language on save, without asking, and what was
 *   written is kept as the manual translation of that language (`label_translations`, `options_translations`, `name_translations`).
 * - Who reads sees the manual translation of their language, else the automatic one (the provider of the CRM through Core, with cache), else
 *   the base text ([Viewer]).
 *
 * Only a label, an option or the name of a section goes to the provider, never the values of the leads. And of the fields, only the texts the
 * staff wrote in the field editor: the label and the options of a field created by an import (the heading of a column, the values of its rows,
 * which may be names of customers), by an extension or by an agent are never sent ([CrmField.labelTranslatable], [CrmField.translatableOptions]);
 * their manual translations still work.
 */
object CrmFieldTexts {
    /**
     * Machine translation of short texts written by the staff, for the editors. Returns the texts in [to] (same size and order) with null
     * where there is no translation: no provider or key, the provider is resting after a failure, or it failed.
     */
    fun interface Translator {
        fun translate(texts: List<String>, from: String, to: String): List<String?>
    }

    /**
     * The translator of the company through Core's [TextTranslation.translateNow] (CRM 0.45.0): its own connection to the company's database, the
     * texts to the provider in small chunks, and a TOTAL time (6 s) after which what is pending stays untranslated. The provider is the one the CRM
     * registered with Core (Configuracion > Integraciones). Never throws.
     */
    fun coreTranslator(service: TextTranslation, companyCode: String): Translator = Translator { texts, from, to ->
        runCatching { service.translateNow(companyCode, texts, from, to) }.getOrDefault(texts.map { null })
    }

    /**
     * The translator of the company without Core's service (tests, before the module is started): its CRM provider, never failing, one text at a
     * time and none after [budgetMillis] in total.
     */
    fun providerTranslator(tenant: Connection, http: CrmHttp = CrmJavaHttp, budgetMillis: Long = TextTranslation.SaveBudgetMillis): Translator = Translator { texts, from, to ->
        val settings = runCatching { CrmTranslate.load(tenant) }.getOrNull()
        val provider = settings?.let { CrmTranslate.translator(it, http) }
        if (settings == null || provider == null || CrmTranslate.coolingDown(settings)) return@Translator texts.map { null }
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(budgetMillis)
        var failed = false
        val answers = texts.map { text ->
            if (failed || System.nanoTime() - deadline >= 0) return@map null
            try {
                provider.translate(".", text, false, from, to).second.trim().ifEmpty { null }
            } catch (failure: Exception) {
                // The same cooldown as the templates: one failure does not make every field wait for the provider.
                CrmTranslate.markFailed(settings)
                failed = true
                null
            }
        }
        if (!failed) CrmTranslate.markWorking(settings)
        answers
    }

    /** Where the translator comes from (the connection and the company code of the request); tests replace it (restoring it afterwards). */
    @Volatile
    var translatorOf: (Connection, String) -> Translator = { tenant, company -> textTranslationOf()?.let { coreTranslator(it, company) } ?: providerTranslator(tenant) }

    /**
     * Who writes and for whom: the [language] of the person (interface language of the request), the [base] language of the company, the
     * [translator] and [auto], the automatic translation of base texts into [language] (what the person sees, cache included).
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
    fun env(tenant: Connection, companyCode: String): Env = Env(
        I18n.language(), I18n.Source, translatorOf(tenant, companyCode),
        auto = { texts -> autoLabels(tenant, companyCode, texts) },
    )

    /**
     * The environment of an AUTOMATIC save (the autosave of the settings forms saves while the person types): the provider is never called, so a
     * text that is half written is not sent, translated and paid for. What was written is saved as it is (as the base text and as the translation
     * of the language of the author); the next explicit save translates it (see [resolve]).
     */
    fun envWithoutProvider(tenant: Connection, companyCode: String): Env =
        env(tenant, companyCode).let { Env(it.language, it.base, Translator { texts, _, _ -> texts.map { null } }, it.auto) }

    /** Where Core's translation service comes from; tests replace it (restoring it afterwards). */
    @Volatile
    var textTranslationOf: () -> TextTranslation? = { CrmCustomerEvents.access?.textTranslation }

    /**
     * [texts] (base language, Spanish) in the language of the request: from the cache of Core, asking the provider the CRM registered with
     * Core for the misses. Core takes Spanish as the source whatever the company's own language is ([TextTranslation.translateFrom]), so an
     * English reader of a company whose default language is English still sees the translation. Without Core access (tests), without
     * provider, in a read-only observation or on failure the texts come back as they are.
     */
    fun autoLabels(tenant: Connection, companyCode: String, texts: List<String>): List<String> {
        val target = I18n.language()
        if (texts.isEmpty() || target == I18n.Source || target !in I18n.Languages) return texts
        val service = textTranslationOf() ?: return texts
        return runCatching { service.translateFrom(companyCode, tenant, texts, I18n.Source, target) }.getOrNull()?.takeIf { it.size == texts.size } ?: texts
    }

    /**
     * The [env] with every text that [plan] would send to the translator already translated, in ONE call (one provider answer, one total time, not
     * one call per text): [plan] runs once on a copy of [env] that only records the texts and must not write anything. The automatic translations
     * that [plan] reads are kept too (one query to the cache). If [plan] fails (invalid request) nothing is translated: the real pass raises the same error.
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
        try {
            plan(Env(env.language, env.base, Translator { texts, _, _ -> wanted += texts; texts.map { null } }, auto))
        } catch (_: Exception) {
            return Env(env.language, env.base, Translator { texts, _, _ -> texts.map { null } }, auto)
        }
        val list = wanted.toList()
        val answers = if (list.isEmpty()) emptyList() else runCatching { env.translator.translate(list, env.language, env.base) }.getOrNull()?.takeIf { it.size == list.size } ?: list.map { null }
        val byText = list.zip(answers).toMap()
        return Env(env.language, env.base, Translator { texts, _, _ -> texts.map { byText[it] } }, auto)
    }

    /** The visible note when a text could not be translated to the base language; what was written is saved as the base text. */
    fun untranslatedNote(): String = tr("No se pudo traducir al idioma base; revisalo.")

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
        if (env.writesInBase) return Written(written, middle)
        val explicit = given[env.base].orEmpty()
        val explicitChange = explicit.isNotEmpty() && explicit != existing?.base
        // An automatic save keeps the text as written, as the base text AND as the translation of the author's language: it was never translated,
        // so an explicit save of that same text translates it now.
        val unfinished = existing != null && written == existing.base && existing.translations[env.language] == existing.base && !explicitChange
        val untouched = existing != null && !unfinished && (written == existing.shown || written == existing.base || written == existing.translations[env.language])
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
     * The options saved for the lines the person wrote ([written], in their language, one option per line) and the lines of the other languages
     * ([others], by code, line by line in the same order; a language that is not there keeps what [existing] has).
     *
     * An option of the list that is written again as it was (in the base language, as translated by hand or as shown) stays the same option; a
     * new one is translated to the base language, or takes the base line when the person wrote it. Options are never renamed in the leads.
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
            // Translations by language for this option: what was written in the person's language, and the other languages line by line.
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
     * What the people who read the form see: the manual translation of their language, else the automatic one (the provider of the CRM
     * through Core, which caches it), else the base text. The options carry their own labels, so they never go through the dictionary of the
     * interface (a company option "Alta" is not "Created").
     */
    class Viewer(
        private val fields: List<CrmField>,
        private val sections: List<CrmFieldSection>,
        private val language: String,
        private val base: String,
        private val auto: (List<String>) -> List<String> = { it },
    ) {
        private fun manual(translations: Map<String, String>?): String? = translations?.get(language)?.takeIf { it.isNotBlank() }

        // One call for every text of the form that has no manual translation: the cache of Core answers it and the provider is asked once.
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

        fun label(field: CrmField): String = text(field.label, field.labelTranslations, field.labelTranslatable)

        fun option(field: CrmField, option: String): String = text(option, field.optionTranslations[option], option in field.translatableOptions)

        /** [UiField.optionLabels] of a list: explicit, so the interface dictionary does not touch them; null for a field without options. */
        fun optionLabels(field: CrmField): List<String>? = field.options.takeIf { it.isNotEmpty() }?.map { option(field, it) }

        /** A section: the company's own as it wrote it; the built-in ones from the catalog unless the company translated them. */
        fun section(section: CrmFieldSection): String =
            if (section.isSystem) manual(section.translations) ?: tr(section.name) else text(section.name, section.translations)

        /** The section a field is in (the data of the lead for a field whose section is missing). */
        fun sectionOf(field: CrmField): String {
            val found = sections.firstOrNull { it.id == field.sectionId } ?: sections.firstOrNull { it.systemKey == CrmFieldSections.Customer }
            return found?.let(::section) ?: tr(CrmFieldSections.system.first { it.first == CrmFieldSections.Customer }.second)
        }

        companion object {
            /** The viewer of the request: the language of who looks, the company's base language and its translation cache. */
            fun of(tenant: Connection, companyCode: String, fields: List<CrmField>, sections: List<CrmFieldSection>): Viewer =
                Viewer(fields, sections, I18n.language(), I18n.Source) { texts -> autoLabels(tenant, companyCode, texts) }
        }
    }
}

/** Every text that names the field: its base label and its translations. */
fun CrmField.allLabels(): List<String> = listOf(label) + labelTranslations.values

/** Whether [text] is the label of the field in any language (base or translated), ignoring case: how imports, automations and agents find a field by name. */
fun CrmField.answersTo(text: String): Boolean = text.trim().let { wanted -> wanted.isNotEmpty() && allLabels().any { it.equals(wanted, ignoreCase = true) } }

/**
 * What of the field the staff wrote in the editor and so may go to the translator: with it, a copy of the field (the data class keeps this out
 * of its constructor). Without it nothing is sent (the default of a field made by an import, an extension or an agent).
 */
fun CrmField.withAutoTranslation(label: Boolean, options: Set<String>): CrmField =
    copy().also {
        it.labelTranslations = labelTranslations
        it.optionTranslations = optionTranslations
        it.labelTranslatable = label
        it.translatableOptions = options
    }

/** The field with its manual translations (the data class keeps them out of its constructor: the signatures of the extension API do not change). */
fun CrmField.withTranslations(labels: Map<String, String>, options: Map<String, Map<String, String>>): CrmField =
    copy().also {
        it.labelTranslations = labels
        it.optionTranslations = options
        it.labelTranslatable = labelTranslatable
        it.translatableOptions = translatableOptions
    }
