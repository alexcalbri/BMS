package com.ideasdeveloper.bms.modules.membresia.api

import java.math.BigDecimal
import java.util.UUID

data class Plan(
    val id: UUID,
    val name: String,
    val description: String,
    val price: BigDecimal,
    val durationDays: Int,
    /** Visitas incluidas por periodo; null = ilimitadas. */
    val includedVisits: Int?,
    val guestPasses: Int,
    val wifiAccess: Boolean,
    val active: Boolean,
    val displayOrder: Int,
)
