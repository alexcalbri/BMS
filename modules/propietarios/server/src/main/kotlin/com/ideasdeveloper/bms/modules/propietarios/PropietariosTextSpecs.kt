package com.ideasdeveloper.bms.modules.propietarios

import com.ideasdeveloper.bms.modules.propietarios.api.PropietariosModule
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordValues

/**
 * The free text of Propietarios in the common mechanism of the Core (TRADUCCION_FASES_FINALES.md F-E): the notes of a development, of a lot and of an ownership.
 * The names, locations, the property of a lot, the register number and the history of ownership (text of the system) are never translated. The job `text-intake`
 * runs [all]. What is hidden from the translator before a text goes out is the data of the place and of the people (one query for the whole batch).
 */
object PropietariosTextSpecs {
    // The owners of a lot (current and past: anybody the text may name), hidden as names; their contacts and codes, hidden whole. Each list is read up to
    // RecordValues.Cut owners: with more than RecordValues.MaxItems the record is never sent (RecordValues.complete).
    private const val LotOwners = "FROM propietarios_ownerships x JOIN customers c ON c.id = x.customer_id WHERE x.lot_id = l.id LIMIT ${RecordValues.Cut}"
    private const val LotOwnerNames = "ARRAY(SELECT c.display_name $LotOwners)"
    private const val LotOwnerContacts = "ARRAY(SELECT c.primary_email $LotOwners), ARRAY(SELECT c.primary_phone $LotOwners), ARRAY(SELECT c.customer_code $LotOwners)"

    val Development: RecordTextSpec = RecordTextSpec(
        moduleId = PropietariosModule.id, entity = "development", table = "propietarios_developments", columns = listOf("notes"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT d.id, creator.display_name, ARRAY(SELECT c.display_name FROM propietarios_lots l JOIN propietarios_ownerships o ON o.lot_id = l.id " +
                    "JOIN customers c ON c.id = o.customer_id WHERE l.development_id = d.id LIMIT ${RecordValues.Cut}), d.name, d.location " +
                    "FROM propietarios_developments d LEFT JOIN application_users creator ON creator.id = d.created_by WHERE d.id = ANY(?)",
                ids, nameColumns = 2,
            )
        },
    )

    val Lot: RecordTextSpec = RecordTextSpec(
        moduleId = PropietariosModule.id, entity = "lot", table = "propietarios_lots", columns = listOf("notes"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT l.id, creator.display_name, $LotOwnerNames, l.lot_number, l.register_number, l.property_name, l.property_type, d.name, d.location, " +
                    "$LotOwnerContacts FROM propietarios_lots l JOIN propietarios_developments d ON d.id = l.development_id " +
                    "LEFT JOIN application_users creator ON creator.id = l.created_by WHERE l.id = ANY(?)",
                ids, nameColumns = 2,
            )
        },
    )

    val Ownership: RecordTextSpec = RecordTextSpec(
        moduleId = PropietariosModule.id, entity = "ownership", table = "propietarios_ownerships", columns = listOf("notes"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT o.id, c.display_name, creator.display_name, $LotOwnerNames, c.primary_email, c.primary_phone, c.customer_code, " +
                    "l.lot_number, l.register_number, l.property_name, d.name, d.location, $LotOwnerContacts " +
                    "FROM propietarios_ownerships o JOIN customers c ON c.id = o.customer_id JOIN propietarios_lots l ON l.id = o.lot_id " +
                    "JOIN propietarios_developments d ON d.id = l.development_id LEFT JOIN application_users creator ON creator.id = o.created_by WHERE o.id = ANY(?)",
                ids, nameColumns = 3,
            )
        },
    )

    /** What the job `text-intake` of Propietarios evaluates. */
    val all: List<RecordTextSpec> = listOf(Development, Lot, Ownership)
}
