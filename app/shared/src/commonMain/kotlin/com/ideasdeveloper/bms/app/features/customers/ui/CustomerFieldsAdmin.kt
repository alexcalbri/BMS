package com.ideasdeveloper.bms.app.features.customers.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.app.core.i18n.AppLanguage
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.app.features.modules.data.CreateCustomerFieldRequest
import com.ideasdeveloper.bms.app.features.modules.data.CustomerFieldResponse
import com.ideasdeveloper.bms.app.features.modules.data.CustomerFieldSectionResponse
import com.ideasdeveloper.bms.app.features.modules.data.ModuleApi
import com.ideasdeveloper.bms.app.features.modules.data.ModuleException
import com.ideasdeveloper.bms.app.features.modules.data.SaveCustomerFieldSectionRequest
import com.ideasdeveloper.bms.app.features.modules.data.UpdateCustomerFieldRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Gestion de los campos de Clientes y de sus secciones (crear, renombrar, ordenar y borrar secciones; crear, editar y borrar campos y elegir su
 * seccion). Los campos se muestran agrupados por seccion: no hay un bloque «Campos personalizados». Los nombres de campos y secciones llegan del
 * servidor ya en el idioma de quien mira y se pintan tal cual (sin tr). Solo se compone cuando se puede escribir (en «Ver como» no se llama).
 *
 * [onResult] recibe el mensaje de exito o el de error; [onReload] vuelve a pedir campos y secciones y termina cuando ya los tiene
 * (la accion sigue ocupada hasta entonces: no hay botones activos con indices viejos ni mutaciones en paralelo).
 *
 * [scope] es el de la pantalla que lo contiene, no el del editor: plegar la seccion o desplazar la lista saca el editor de la composicion y
 * cancelaria la peticion y la recarga a medias. Los textos a medio escribir se guardan con rememberSaveable.
 */
@Composable
internal fun CustomerFieldsAdmin(
    serverUrl: String,
    token: String,
    companyCode: String,
    fields: List<CustomerFieldResponse>,
    sections: List<CustomerFieldSectionResponse>,
    scope: CoroutineScope,
    busy: Boolean,
    onBusy: (Boolean) -> Unit,
    onResult: (message: String?, error: String?) -> Unit,
    onReload: suspend () -> Unit,
) {
    val language = AppLanguage.current
    val other = otherFieldLanguage(language)
    // Tipos de campo en el idioma actual y campos por seccion: se recalculan solo si cambian el idioma o los datos.
    val fieldTypes = remember(language) { customerFieldTypes() }
    val fieldsBySection = remember(fields) { fields.groupBy { it.sectionId } }

    var newSectionName by rememberSaveable { mutableStateOf("") }
    var newSectionOther by rememberSaveable { mutableStateOf("") }
    var editingSection by rememberSaveable { mutableStateOf<String?>(null) }
    var sectionName by rememberSaveable { mutableStateOf("") }
    var sectionOther by rememberSaveable { mutableStateOf("") }

    var newFieldKey by rememberSaveable { mutableStateOf("") }
    var newFieldLabel by rememberSaveable { mutableStateOf("") }
    var newFieldOther by rememberSaveable { mutableStateOf("") }
    var newFieldRequired by rememberSaveable { mutableStateOf(false) }
    var newFieldType by rememberSaveable { mutableStateOf("text") }
    var newFieldSection by rememberSaveable { mutableStateOf("") }
    var editingField by rememberSaveable { mutableStateOf<String?>(null) }
    var fieldName by rememberSaveable { mutableStateOf("") }
    var fieldOther by rememberSaveable { mutableStateOf("") }
    var fieldRequired by rememberSaveable { mutableStateOf(false) }
    var fieldSection by rememberSaveable { mutableStateOf("") }

    // Una llamada al servidor: avisa del resultado (con el aviso del servidor si no pudo traducir al idioma base) y recarga.
    // Marca local de accion en vuelo: dos pulsaciones seguidas (antes de que la recomposicion apague los botones) no lanzan dos peticiones.
    val inFlight = remember { BooleanArray(1) }

    fun act(success: String, call: suspend (ModuleApi) -> String) {
        if (inFlight[0] || busy) return
        inFlight[0] = true
        onBusy(true)
        scope.launch {
            var api: ModuleApi? = null
            try {
                api = ModuleApi(serverUrl)
                val notice = call(api)
                onResult(if (notice.isBlank()) success else "$success $notice", null)
                onReload()
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: ModuleException) {
                onResult(null, exception.message)
            } finally {
                api?.close()
                inFlight[0] = false
                onBusy(false)
            }
        }
    }

    val secondary = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.surfaceAlt, contentColor = AppTheme.colors.accentText)
    val danger = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.danger)

    Text(tr("Secciones de los campos"), color = AppTheme.colors.accentText, style = MaterialTheme.typography.titleSmall)
    Text(tr("Los campos se muestran en la ficha agrupados por sección."), color = AppTheme.colors.muted, style = MaterialTheme.typography.labelMedium)

    sections.forEachIndexed { index, section ->
        val sectionFields = fieldsBySection[section.id].orEmpty()
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                section.name + " (" + (if (sectionFields.size == 1) tr("1 campo") else tr("{0} campos", sectionFields.size)) + ")",
                color = AppTheme.colors.text,
                fontWeight = FontWeight.SemiBold,
            )
            if (!section.system) {
                if (editingSection == section.id) {
                    OutlinedTextField(sectionName, { sectionName = it }, label = { Text(tr("Nombre de la sección")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(sectionOther, { sectionOther = it }, label = { Text(otherLanguageLabel(other)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !busy && sectionName.isNotBlank(),
                            onClick = {
                                val request = SaveCustomerFieldSectionRequest(sectionName.trim(), otherNames(other, sectionOther))
                                act(tr("Sección guardada.")) { api -> api.saveCustomerFieldSection(token, companyCode, section.id, request).also { editingSection = null }.notice }
                            },
                            colors = accentButtonColors(),
                        ) { Text(tr("Guardar cambios")) }
                        Button(onClick = { editingSection = null }, colors = secondary) { Text(tr("Cancelar")) }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !busy && index > 1,
                            onClick = { act(tr("Sección movida.")) { api -> api.moveCustomerFieldSection(token, companyCode, section.id, up = true); "" } },
                            colors = secondary,
                        ) { Text(tr("Subir")) }
                        Button(
                            enabled = !busy && index < sections.lastIndex,
                            onClick = { act(tr("Sección movida.")) { api -> api.moveCustomerFieldSection(token, companyCode, section.id, up = false); "" } },
                            colors = secondary,
                        ) { Text(tr("Bajar")) }
                        Button(
                            enabled = !busy,
                            onClick = {
                                editingSection = section.id
                                sectionName = section.name
                                sectionOther = existingOtherName(section, other)
                            },
                            colors = secondary,
                        ) { Text(tr("Renombrar")) }
                        Button(
                            enabled = !busy,
                            onClick = { act(tr("Sección eliminada. Sus campos pasaron a la sección de datos del cliente.")) { api -> api.deleteCustomerFieldSection(token, companyCode, section.id); "" } },
                            colors = danger,
                        ) { Text(tr("Eliminar")) }
                    }
                }
            }
            sectionFields.forEach { field ->
                Column(modifier = Modifier.fillMaxWidth().padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        field.label + (if (field.required) " *" else "") + " · " + (fieldTypes.firstOrNull { it.first == field.fieldType }?.second ?: field.fieldType),
                        color = AppTheme.colors.text,
                    )
                    if (editingField == field.id) {
                        OutlinedTextField(fieldName, { fieldName = it }, label = { Text(tr("Nombre del campo")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(fieldOther, { fieldOther = it }, label = { Text(otherLanguageLabel(other)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Text(tr("Sección"), color = AppTheme.colors.muted, style = MaterialTheme.typography.labelMedium)
                        SectionPicker(sections, fieldSection) { fieldSection = it }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = fieldRequired, onCheckedChange = { fieldRequired = it })
                            Text(tr("Requerido"))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !busy && fieldName.isNotBlank(),
                                onClick = {
                                    val request = UpdateCustomerFieldRequest(fieldName.trim(), otherNames(other, fieldOther), fieldRequired, (sections.firstOrNull { it.id == fieldSection } ?: sections.firstOrNull())?.id)
                                    act(tr("Campo guardado.")) { api -> api.updateCustomerField(token, companyCode, field.id, request).also { editingField = null }.notice }
                                },
                                colors = accentButtonColors(),
                            ) { Text(tr("Guardar cambios")) }
                            Button(onClick = { editingField = null }, colors = secondary) { Text(tr("Cancelar")) }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !busy,
                                onClick = {
                                    editingField = field.id
                                    fieldName = field.label
                                    fieldOther = existingOtherName(field, other)
                                    fieldRequired = field.required
                                    fieldSection = field.sectionId
                                },
                                colors = secondary,
                            ) { Text(tr("Editar")) }
                            Button(
                                enabled = !busy,
                                onClick = { act(tr("Campo eliminado. Los valores de los clientes se conservan.")) { api -> api.deleteCustomerField(token, companyCode, field.id); "" } },
                                colors = danger,
                            ) { Text(tr("Eliminar")) }
                        }
                    }
                }
            }
        }
    }

    Text(tr("Nueva sección"), color = AppTheme.colors.accentText, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
    OutlinedTextField(newSectionName, { newSectionName = it }, label = { Text(tr("Nombre de la sección")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(newSectionOther, { newSectionOther = it }, label = { Text(otherLanguageLabel(other)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Button(
        enabled = !busy && newSectionName.isNotBlank(),
        onClick = {
            val request = SaveCustomerFieldSectionRequest(newSectionName.trim(), otherNames(other, newSectionOther))
            act(tr("Sección creada.")) { api ->
                api.saveCustomerFieldSection(token, companyCode, null, request).notice.also {
                    newSectionName = ""
                    newSectionOther = ""
                }
            }
        },
        colors = accentButtonColors(),
    ) { Text(tr("Crear sección")) }

    Text(tr("Nuevo campo"), color = AppTheme.colors.accentText, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
    OutlinedTextField(newFieldLabel, { newFieldLabel = it }, label = { Text(tr("Nombre del campo, ej: Dirección")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(newFieldOther, { newFieldOther = it }, label = { Text(otherLanguageLabel(other)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(newFieldKey, { newFieldKey = it }, label = { Text(tr("Clave (opcional, se genera del nombre)")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    var typeMenuOpen by remember { mutableStateOf(false) }
    Text(tr("Tipo de dato"), color = AppTheme.colors.muted, style = MaterialTheme.typography.labelMedium)
    Box {
        OutlinedButton(onClick = { typeMenuOpen = true }, modifier = Modifier.fillMaxWidth()) {
            Text(fieldTypes.firstOrNull { it.first == newFieldType }?.second ?: tr("Texto"), color = AppTheme.colors.text, modifier = Modifier.weight(1f))
            Text("v", color = AppTheme.colors.muted)
        }
        DropdownMenu(expanded = typeMenuOpen, onDismissRequest = { typeMenuOpen = false }) {
            fieldTypes.forEach { (type, name) ->
                DropdownMenuItem(text = { Text(name) }, onClick = { newFieldType = type; typeMenuOpen = false })
            }
        }
    }
    Text(tr("Sección"), color = AppTheme.colors.muted, style = MaterialTheme.typography.labelMedium)
    SectionPicker(sections, newFieldSection) { newFieldSection = it }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = newFieldRequired, onCheckedChange = { newFieldRequired = it })
        Text(tr("Requerido"))
    }
    Button(
        enabled = !busy && newFieldLabel.isNotBlank(),
        onClick = {
            val request = CreateCustomerFieldRequest(
                fieldKey = newFieldKey.trim(),
                label = newFieldLabel.trim(),
                fieldType = newFieldType,
                required = newFieldRequired,
                sectionId = (sections.firstOrNull { it.id == newFieldSection } ?: sections.firstOrNull())?.id,
                labelTranslations = otherNames(other, newFieldOther),
            )
            act(tr("Campo dinámico creado.")) { api ->
                api.createCustomerField(token, companyCode, request).notice.also {
                    newFieldKey = ""
                    newFieldLabel = ""
                    newFieldOther = ""
                    newFieldRequired = false
                    newFieldType = "text"
                    newFieldSection = ""
                }
            }
        },
        colors = accentButtonColors(),
    ) { Text(tr("Agregar campo")) }
}

// Elige la seccion de un campo; sin eleccion (o con una que ya no existe) es la primera: «Datos del cliente».
@Composable
private fun SectionPicker(sections: List<CustomerFieldSectionResponse>, selectedId: String, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val selected = sections.firstOrNull { it.id == selectedId } ?: sections.firstOrNull()
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(selected?.name.orEmpty(), color = AppTheme.colors.text, modifier = Modifier.weight(1f))
            Text("v", color = AppTheme.colors.muted)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            sections.forEach { section ->
                DropdownMenuItem(text = { Text(section.name) }, onClick = { onSelect(section.id); open = false })
            }
        }
    }
}
