package com.ideasdeveloper.bms.modules.tareas

import com.ideasdeveloper.bms.modules.tareas.api.*
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.texts.ThreadShown
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiTimeline
import com.ideasdeveloper.bms.ui.UiTimelineEntry

/** The comments of a task as the reader sees them: each one in the reader's language (or the original of the client) with where it was written ([ThreadShown]). */
internal object TareasCommentsCard {
    fun card(context: TareasScreens.Context, task: Task, comments: List<TaskComment>, thread: ThreadShown?, canWork: Boolean): UiNode {
        val children = buildList<UiNode> {
            add(
                UiTimeline(
                    comments.map { UiTimelineEntry(it.authorName, thread?.texts?.get(it.id) ?: it.body, listOf(TareasScreens.stamp(it.createdAt, context.zone), thread?.caption(it.id).orEmpty()).filter { part -> part.isNotBlank() }.joinToString(" - ")) },
                    emptyText = tr("Aún no hay comentarios."),
                ),
            )
            if (canWork) {
                add(
                    UiForm(
                        id = "comment",
                        fields = listOf(UiField("body", tr("Comentario"), type = "textarea", required = true)),
                        submit = UiButton(tr("Comentar"), TareasScreens.taskRequest("comment", task, formId = "comment"), style = "secondary"),
                    ),
                )
            }
        }
        return UiCard(children, title = tr("Comentarios ({0})", comments.size))
    }
}
