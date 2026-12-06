package com.ideasdeveloper.bms.extensions.inmobiliaria

import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordValues

/**
 * The free text of the extension Inmobiliaria in the common mechanism of the Core (TRADUCCION_FASES_FINALES.md F-E): the description and the notes of a property, the
 * comments of a deal, the notes of a party and the note of a price change. The code, the title, the zone, the development, the links and the name of a party are never
 * translated. The job `text-intake` of the extension runs [all]. What is hidden from the translator before a text goes out is what identifies the property and the
 * people (one query for the whole batch).
 */
object InmobiliariaTextSpecs {
    const val ModuleId = "inmobiliaria"

    private const val Properties = "ext_inmobiliaria__properties"
    private const val Deals = "ext_inmobiliaria__deals"
    private const val Parties = "ext_inmobiliaria__deal_parties"
    private const val PriceChanges = "ext_inmobiliaria__price_changes"

    // Every party of the deal `d`: its name, the name of its customer and of its agent (names, hidden part by part) and the contacts of its customer (hidden whole).
    // Each list reads RecordValues.Cut parties at most: with more the record is never sent (RecordValues.complete).
    private const val DealParties = "FROM $Parties y LEFT JOIN customers yc ON yc.id = y.customer_id LEFT JOIN application_users yu ON yu.id = y.user_id WHERE y.deal_id = d.id " +
        "LIMIT ${RecordValues.Cut}"
    private const val PartyNames = "ARRAY(SELECT y.name $DealParties), ARRAY(SELECT yc.display_name $DealParties), ARRAY(SELECT yu.display_name $DealParties)"
    private const val PartyContacts = "ARRAY(SELECT yc.primary_email $DealParties), ARRAY(SELECT yc.primary_phone $DealParties)"

    // Every person of the deals of the property `p`: the name of each party, its customer and its agent, the buyer and the customer of the lead (five columns of
    // names) and the contacts of the customers of the parties and of the buyers (hidden whole). Each list reads RecordValues.Cut at most.
    private const val PropertyParties = "FROM $Deals d JOIN $Parties x ON x.deal_id = d.id"
    private const val PropertyBuyers = "FROM $Deals d JOIN customers buyer ON buyer.id = d.buyer_customer_id WHERE d.property_id = p.id LIMIT ${RecordValues.Cut}"
    private const val PartyCustomers = "$PropertyParties JOIN customers xc ON xc.id = x.customer_id WHERE d.property_id = p.id LIMIT ${RecordValues.Cut}"
    private const val PropertyPeople = "ARRAY(SELECT x.name $PropertyParties WHERE d.property_id = p.id AND x.name <> '' LIMIT ${RecordValues.Cut}), " +
        "ARRAY(SELECT xc.display_name $PartyCustomers), " +
        "ARRAY(SELECT xu.display_name $PropertyParties JOIN application_users xu ON xu.id = x.user_id WHERE d.property_id = p.id LIMIT ${RecordValues.Cut}), " +
        "ARRAY(SELECT buyer.display_name $PropertyBuyers), " +
        "ARRAY(SELECT lc.display_name FROM $Deals d JOIN crm_leads l ON l.id = d.buyer_lead_id JOIN customers lc ON lc.id = l.customer_id WHERE d.property_id = p.id LIMIT ${RecordValues.Cut})"
    private const val PropertyContacts = "ARRAY(SELECT xc.primary_email $PartyCustomers), ARRAY(SELECT xc.primary_phone $PartyCustomers), " +
        "ARRAY(SELECT buyer.primary_email $PropertyBuyers), ARRAY(SELECT buyer.primary_phone $PropertyBuyers)"

    val Property: RecordTextSpec = RecordTextSpec(
        moduleId = ModuleId, entity = "property", table = Properties, columns = listOf("description", "notes"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT p.id, owner.display_name, agent.display_name, $PropertyPeople, " +
                    "p.code, p.title, p.zone, p.development, owner.primary_email, owner.primary_phone, $PropertyContacts FROM $Properties p " +
                    "LEFT JOIN customers owner ON owner.id = p.owner_customer_id LEFT JOIN application_users agent ON agent.id = p.listing_agent_id WHERE p.id = ANY(?)",
                // The owner, the agent and the five lists of the people of its deals: seven columns of names (the code comes after them).
                ids, nameColumns = 7,
            )
        },
    )

    val Deal: RecordTextSpec = RecordTextSpec(
        moduleId = ModuleId, entity = "deal", table = Deals, columns = listOf("comments"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT d.id, buyer.display_name, lead.display_name, $PartyNames, owner.display_name, agent.display_name, p.code, p.title, p.zone, p.development, " +
                    "buyer.primary_email, buyer.primary_phone, $PartyContacts FROM $Deals d JOIN $Properties p ON p.id = d.property_id " +
                    "LEFT JOIN customers owner ON owner.id = p.owner_customer_id LEFT JOIN application_users agent ON agent.id = p.listing_agent_id " +
                    "LEFT JOIN customers buyer ON buyer.id = d.buyer_customer_id LEFT JOIN crm_leads l ON l.id = d.buyer_lead_id LEFT JOIN customers lead ON lead.id = l.customer_id " +
                    "WHERE d.id = ANY(?)",
                // The buyer, the lead, the three lists of the parties, the owner and the agent: seven columns of names (the code comes after them).
                ids, nameColumns = 7,
            )
        },
    )

    val Party: RecordTextSpec = RecordTextSpec(
        moduleId = ModuleId, entity = "party", table = Parties, columns = listOf("notes"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                // The party and every other person of its deal: the other parties (their names, customers and agents), the buyer, the owner and the agent of the property.
                "SELECT x.id, x.name, customer.display_name, agent.display_name, $PartyNames, buyer.display_name, owner.display_name, listing.display_name, " +
                    "p.code, p.title, p.zone, p.development, customer.primary_email, customer.primary_phone, $PartyContacts FROM $Parties x " +
                    "JOIN $Deals d ON d.id = x.deal_id JOIN $Properties p ON p.id = d.property_id " +
                    "LEFT JOIN customers buyer ON buyer.id = d.buyer_customer_id LEFT JOIN customers owner ON owner.id = p.owner_customer_id " +
                    "LEFT JOIN application_users listing ON listing.id = p.listing_agent_id " +
                    "LEFT JOIN customers customer ON customer.id = x.customer_id LEFT JOIN application_users agent ON agent.id = x.user_id WHERE x.id = ANY(?)",
                ids, nameColumns = 9,
            )
        },
    )

    val PriceChange: RecordTextSpec = RecordTextSpec(
        moduleId = ModuleId, entity = "price_change", table = PriceChanges, columns = listOf("note"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT c.id, agent.display_name, owner.display_name, listing.display_name, $PropertyPeople, p.code, p.title, p.zone, p.development, " +
                    "owner.primary_email, owner.primary_phone, $PropertyContacts FROM $PriceChanges c " +
                    "JOIN $Properties p ON p.id = c.property_id LEFT JOIN application_users agent ON agent.id = c.changed_by " +
                    "LEFT JOIN customers owner ON owner.id = p.owner_customer_id LEFT JOIN application_users listing ON listing.id = p.listing_agent_id WHERE c.id = ANY(?)",
                // Who changed it, the owner, the agent and the five lists of the people of the deals of the property: eight columns of names.
                ids, nameColumns = 8,
            )
        },
    )

    /** What the job `text-intake` of the extension evaluates. */
    val all: List<RecordTextSpec> = listOf(Property, Deal, Party, PriceChange)
}
