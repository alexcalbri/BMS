package com.ideasdeveloper.bms.modules.crm.routes

import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiAutosave
import com.ideasdeveloper.bms.ui.UiAutosaveProtocol
import com.ideasdeveloper.bms.ui.UiFormSaved
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNotice
import io.ktor.http.HttpStatusCode

/** What the automatic save of a form decided (AUTOGUARDADO_CONTRATO.md §2), before it is turned into an HTTP answer. */
sealed interface CrmAutosaveResult {
    /** 200: [saved] is false when there was nothing to change. [conflicts]: fields somebody else changed, with the value the server kept. */
    data class Saved(
        val saved: Boolean,
        val values: Map<String, String>,
        val conflicts: Map<String, String> = emptyMap(),
        val autosave: UiAutosave? = null,
        val location: UiNavigate? = null,
        val notice: UiNotice? = null,
    ) : CrmAutosaveResult

    /** 422: nothing was saved; [errors] by field key ("" = the whole form). */
    data class Invalid(val errors: Map<String, String>) : CrmAutosaveResult

    /** 404: the record is gone or the user no longer sees it. */
    data class Gone(val message: String = tr("Ese lead ya no esta disponible.")) : CrmAutosaveResult

    /** 423: another request is creating the record with this key. */
    data object Busy : CrmAutosaveResult

    /** 409: the key belongs to another user or module. */
    data object KeyTaken : CrmAutosaveResult

    /** 400: this route does not save by itself (an app that sent the header by mistake). */
    data object Unsupported : CrmAutosaveResult
}

/** The HTTP answer: a [UiFormSaved] for 200 and 422, the module's `{code, message}` for the rest. */
sealed interface CrmAutosaveReply {
    data class Form(val status: HttpStatusCode, val body: UiFormSaved) : CrmAutosaveReply

    data class Refused(val status: HttpStatusCode, val code: String, val message: String) : CrmAutosaveReply
}

object CrmAutosaveReplies {
    const val Unsupported = "UI_AUTOSAVE_UNSUPPORTED"

    fun of(result: CrmAutosaveResult): CrmAutosaveReply = when (result) {
        is CrmAutosaveResult.Saved -> CrmAutosaveReply.Form(
            HttpStatusCode.OK,
            UiFormSaved(result.saved, result.values, conflicts = result.conflicts, autosave = result.autosave, location = result.location, notice = result.notice),
        )
        is CrmAutosaveResult.Invalid -> CrmAutosaveReply.Form(HttpStatusCode.UnprocessableEntity, UiFormSaved(saved = false, errors = result.errors))
        is CrmAutosaveResult.Gone -> CrmAutosaveReply.Refused(HttpStatusCode.NotFound, UiAutosaveProtocol.CodeGone, result.message)
        CrmAutosaveResult.Busy -> CrmAutosaveReply.Refused(HttpStatusCode.Locked, UiAutosaveProtocol.CodeBusy, tr("Se esta creando este lead. Espera un momento."))
        CrmAutosaveResult.KeyTaken -> CrmAutosaveReply.Refused(HttpStatusCode.Conflict, UiAutosaveProtocol.CodeKeyTaken, tr("Ese borrador pertenece a otra persona."))
        CrmAutosaveResult.Unsupported -> CrmAutosaveReply.Refused(HttpStatusCode.BadRequest, Unsupported, tr("Esta pantalla no se guarda sola."))
    }
}
