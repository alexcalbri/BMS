package com.ideasdeveloper.bms.app.features.viewas.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.ViewAsInfo
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.session.SessionStore
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.readableOver
import com.ideasdeveloper.bms.app.features.viewas.viewAsBannerText
import kotlinx.coroutines.delay

/**
 * Aviso fijo y permanente mientras se ve la app como otro usuario: arriba de todo, con el color de advertencia del tema, sin forma de
 * ocultarlo. El texto se ajusta en varias lineas (movil) y «Salir» no se mueve. La caducidad la cierra [SessionStore] (su temporizador
 * y el 401 del servidor); aqui solo se muestra la cuenta atras.
 */
@Composable
internal fun ViewAsBanner(
    info: ViewAsInfo,
    exiting: Boolean,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val ink = remember(colors.warning) { readableOver(listOf(colors.warning)) }
    var remainingSeconds by remember { mutableStateOf(SessionStore.remaining()?.inWholeSeconds) }
    LaunchedEffect(info) {
        while (true) {
            remainingSeconds = SessionStore.remaining()?.inWholeSeconds
            delay(1_000)
        }
    }
    val text = viewAsBannerText(info.targetName, remainingSeconds)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.warning)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = text,
            color = ink,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
        )
        Button(
            onClick = onExit,
            enabled = !exiting,
            colors = ButtonDefaults.buttonColors(containerColor = ink, contentColor = colors.warning),
            contentPadding = ButtonDefaults.ContentPadding,
        ) {
            Text(tr("Salir"))
        }
    }
}
