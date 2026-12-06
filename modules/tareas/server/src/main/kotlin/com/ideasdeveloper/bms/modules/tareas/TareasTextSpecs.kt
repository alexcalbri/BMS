package com.ideasdeveloper.bms.modules.tareas

import com.ideasdeveloper.bms.modules.tareas.api.TareasModule
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordValues

/**
 * The free text of Tareas in the common mechanism of the Core (TRADUCCION_FASES_FINALES.md F-E): the detail of a task, the comments and the description of a
 * board. The titles, the names of boards and groups, the checklist and the activity are never translated. The job `text-intake` runs [all]. What is hidden from
 * the translator before a text goes out is the data of the customer of the task, the title of the task and the names of the people involved (one query for the
 * whole batch).
 */
object TareasTextSpecs {
    // The customer of a task (Clientes keeps it: a task only holds its id) and the people of the task: who created it, its reviewer and the assignees (with more than
    // RecordValues.MaxItems the task is never sent, RecordValues.complete).
    private const val TaskPeople = """
        c.display_name, creator.display_name, reviewer.display_name, completer.display_name,
        ARRAY(SELECT person.display_name FROM tareas_task_assignees ta JOIN application_users person ON person.id = ta.user_id WHERE ta.task_id = t.id LIMIT ${RecordValues.Cut})"""
    private const val TaskJoins = """
        LEFT JOIN customers c ON c.id = t.customer_id
        LEFT JOIN application_users creator ON creator.id = t.created_by
        LEFT JOIN application_users reviewer ON reviewer.id = t.reviewer_id
        LEFT JOIN application_users completer ON completer.id = t.completed_by"""

    val Task: RecordTextSpec = RecordTextSpec(
        moduleId = TareasModule.id, entity = "task", table = "tareas_tasks", columns = listOf("detail"),
        values = { tenant, ids ->
            RecordValues.read(tenant, "SELECT t.id, $TaskPeople, c.primary_email, c.primary_phone, c.customer_code, t.title FROM tareas_tasks t $TaskJoins WHERE t.id = ANY(?)", ids, nameColumns = 5)
        },
    )

    val Comment: RecordTextSpec = RecordTextSpec(
        moduleId = TareasModule.id, entity = "comment", table = "tareas_comments", columns = listOf("body"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT m.id, m.author_name, $TaskPeople, c.primary_email, c.primary_phone, c.customer_code, t.title FROM tareas_comments m JOIN tareas_tasks t ON t.id = m.task_id $TaskJoins WHERE m.id = ANY(?)",
                ids, nameColumns = 6,
            )
        },
    )

    val Board: RecordTextSpec = RecordTextSpec(
        moduleId = TareasModule.id, entity = "board", table = "tareas_boards", columns = listOf("description"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT b.id, creator.display_name, ARRAY(SELECT u.display_name FROM tareas_board_members m JOIN application_users u ON u.id = m.user_id WHERE m.board_id = b.id LIMIT ${RecordValues.Cut}), b.name " +
                    "FROM tareas_boards b LEFT JOIN application_users creator ON creator.id = b.created_by WHERE b.id = ANY(?)",
                ids, nameColumns = 2,
            )
        },
    )

    /** What the job `text-intake` of Tareas evaluates. */
    val all: List<RecordTextSpec> = listOf(Task, Comment, Board)
}
