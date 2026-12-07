package com.ideasdeveloper.bms.app.features.shell.ui

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.wcagLuminance
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.features.notifications.ui.NotificationBell
import com.ideasdeveloper.bms.app.features.viewas.ui.LocalViewAsMenu
import com.ideasdeveloper.bms.app.features.viewas.viewAsVisibility

/** Apagado: el selector de empresa del titulo se sustituyo por el de la barra lateral. */
private const val TitleCompanyMenu = false

@Composable
// Renderiza la barra superior compartida por pantallas autenticadas.
fun AuthenticatedTopBar(
    title: String,
    primaryColor: Color,
    subtitle: String? = null,
    onReturnToDashboard: (() -> Unit)? = null,
    onSettings: () -> Unit,
    onLogout: () -> Unit,
    modifier: Modifier = Modifier,
    // Con opciones, tocar el titulo abre este menu (p. ej. las otras empresas del business owner).
    titleMenu: List<TopBarMenuItem> = emptyList(),
) {
    val colors = AppTheme.colors
    // El cambio de empresa vive en la barra lateral: aqui el titulo solo informa (dos selectores se desincronizaban).
    val shownTitleMenu = if (TitleCompanyMenu) titleMenu else emptyList()
    var titleMenuExpanded by remember { mutableStateOf(false) }
    // Controla el menu de acciones y anima el icono cuando se abre.
    var menuExpanded by remember { mutableStateOf(false) }
    val menuRotation = animateFloatAsState(
        // Cerrado parte de 270 grados y al abrirse gira 90 grados mas.
        targetValue = if (menuExpanded) 360f else 270f,
        label = "authenticated-menu-rotation",
    )

    // Sobre el degradado, el circulo va del tono opuesto al texto para no restarle contraste.
    val circleColor = remember(colors) {
        if (colors.brandBackground) {
            (if (colors.onScreen.wcagLuminance() > 0.5) Color.Black else Color.White).copy(alpha = 0.18f)
        } else {
            colors.onScreen.copy(alpha = 0.18f)
        }
    }
    // En pantallas estrechas con barra lateral, el menu que la abre va al principio de la barra.
    val sidebarToggle = LocalSidebarToggle.current
    // Con barra lateral, las pantallas de administracion de empresa y servidor viven en este menu.
    val adminMenu = LocalAdminMenu.current
    // «Ver como otro usuario»: la entrada solo con permiso y fuera de una observacion; durante ella se quitan las que el servidor rechaza.
    val viewAsMenu = LocalViewAsMenu.current
    val visibility = viewAsVisibility(observing = viewAsMenu?.observing == true, canStart = viewAsMenu?.canStart == true)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (sidebarToggle != null) {
            SidebarMenuButton(circleColor, colors.onScreen, sidebarToggle)
            Spacer(modifier = Modifier.width(12.dp))
        }
        // Muestra el logo provisional de la empresa o servidor.
        val logoBrush = remember(colors) {
            Brush.radialGradient(
                colors = listOf(colors.surface, colors.surfaceAlt),
                center = Offset(24f, 24f),
                radius = 30f,
            )
        }
        Box(
            modifier = Modifier
                .size(48.dp)
                .background(brush = logoBrush, shape = CircleShape)
        )

        Spacer(modifier = Modifier.width(14.dp))

        // Muestra titulo y subtitulo contextual de la pantalla actual.
        Column(modifier = Modifier.weight(1f)) {
            Box {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = if (shownTitleMenu.isEmpty()) Modifier else Modifier
                        .clickable(
                            onClickLabel = tr("Cambiar de empresa"),
                            role = Role.Button,
                        ) { titleMenuExpanded = true }
                        .semantics(mergeDescendants = true) { contentDescription = tr("{0}, abrir lista de empresas", title) },
                ) {
                    Text(
                        text = title,
                        color = colors.onScreen,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (shownTitleMenu.isNotEmpty()) {
                        Spacer(Modifier.width(6.dp))
                        // Indicador decorativo: lo describe el Row clicable.
                        Text("v", modifier = Modifier.clearAndSetSemantics {}, color = colors.onScreenMuted, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                }
                DropdownMenu(expanded = titleMenuExpanded, onDismissRequest = { titleMenuExpanded = false }) {
                    shownTitleMenu.forEach { item ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(item.label, fontWeight = if (item.current) FontWeight.Bold else FontWeight.Normal)
                                    item.caption?.let { Text(it, fontSize = 12.sp, color = colors.muted) }
                                }
                            },
                            enabled = !item.current,
                            onClick = {
                                titleMenuExpanded = false
                                item.onClick()
                            },
                        )
                    }
                }
            }
            subtitle?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = it,
                    color = colors.onScreenMuted,
                    fontSize = 13.sp,
                )
            }
        }

        // Centro de notificaciones: solo aparece con una sesion de empresa o del espacio del servidor.
        NotificationBell(circleColor = circleColor)
        Spacer(modifier = Modifier.width(8.dp))

        // Agrupa ajustes y cierre de sesion en un menu compacto.
        Box {
            IconButton(
                onClick = { menuExpanded = !menuExpanded },
                modifier = Modifier
                    .size(48.dp)
                    .background(circleColor, CircleShape)
                    .graphicsLayer { rotationZ = menuRotation.value }
                    .semantics { contentDescription = tr("Menú") },
            ) {
                // Engranaje dibujado (no depende de que la fuente traiga el glifo); gira al abrirse.
                // Es decorativo: la descripcion accesible la da el boton.
                GearGlyph(color = colors.onScreen, modifier = Modifier.size(22.dp).clearAndSetSemantics {})
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                onReturnToDashboard?.let { returnToDashboard ->
                    DropdownMenuItem(
                        text = { Text(tr("Volver al panel")) },
                        onClick = {
                            menuExpanded = false
                            returnToDashboard()
                        },
                    )
                }
                if (visibility.adminEntries) {
                    val (modules, system) = adminMenu?.entries.orEmpty().partition { it.module != null }
                    (system + modules).forEach { entry ->
                        // Los modulos del servidor van aparte, bajo «Módulos».
                        if (entry === modules.firstOrNull()) {
                            if (system.isNotEmpty()) HorizontalDivider()
                            Text(
                                tr("Módulos"),
                                style = androidx.compose.material3.MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(entry.title) },
                            onClick = {
                                menuExpanded = false
                                adminMenu?.onOpen?.invoke(entry)
                            },
                        )
                    }
                }
                if (visibility.startEntry) {
                    DropdownMenuItem(
                        text = { Text(tr("Ver como otro usuario")) },
                        onClick = {
                            menuExpanded = false
                            viewAsMenu?.onStart?.invoke()
                        },
                    )
                }
                if (visibility.settings) {
                    DropdownMenuItem(
                        text = { Text(tr("Ajustes")) },
                        onClick = {
                            menuExpanded = false
                            onSettings()
                        },
                    )
                }
                if (visibility.logout) {
                    DropdownMenuItem(
                        text = { Text(tr("Cerrar sesión")) },
                        onClick = {
                            menuExpanded = false
                            onLogout()
                        },
                    )
                }
            }
        }
    }
}

// Boton redondo con tres rayas que abre el menu lateral; las rayas se dibujan (no dependen de la tipografia).
@Composable
private fun SidebarMenuButton(circleColor: Color, lineColor: Color, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(48.dp)
            .background(circleColor, CircleShape)
            .semantics { contentDescription = tr("Abrir el menú") },
    ) {
        Column(
            modifier = Modifier.clearAndSetSemantics {},
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            repeat(3) { Box(Modifier.width(18.dp).height(2.dp).background(lineColor, CircleShape)) }
        }
    }
}

// Opcion del menu del titulo; [current] se muestra marcada y no se puede elegir.
data class TopBarMenuItem(val label: String, val caption: String? = null, val current: Boolean = false, val onClick: () -> Unit)

// Convierte colores hex guardados por la empresa a Color de Compose.
fun String.toComposeColor(fallback: Color): Color {
    val hex = trim().removePrefix("#")
    if (hex.length != 6) return fallback
    return hex.toLongOrNull(16)?.let { Color((0xFF000000L or it).toInt()) } ?: fallback
}

/** Engranaje del menu de la cuenta: aro con ocho dientes, dibujado para verse igual en todas las plataformas. */
@Composable
private fun GearGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val side = size.minDimension
        val center = Offset(size.width / 2f, size.height / 2f)
        val tooth = Size(side * 0.2f, side * 0.24f)
        repeat(8) { index ->
            rotate(degrees = index * 45f, pivot = center) {
                drawRect(color = color, topLeft = Offset(center.x - tooth.width / 2f, center.y - side / 2f), size = tooth)
            }
        }
        drawCircle(color = color, radius = side * 0.27f, center = center, style = Stroke(width = side * 0.2f))
    }
}
