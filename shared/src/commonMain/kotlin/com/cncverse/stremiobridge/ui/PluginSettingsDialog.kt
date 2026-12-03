package com.cncverse.stremiobridge.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.cncverse.stremiobridge.repo.getExtensionSetting
import com.cncverse.stremiobridge.repo.setExtensionSetting
import com.cncverse.stremiobridge.settings.PluginSettingSchema
import com.cncverse.stremiobridge.settings.PluginSettingsSchemaRegistry
import com.cncverse.stremiobridge.settings.SettingsPresentation

/**
 * Built-in plugin settings dialog.
 *
 * CloudStream plugins read their settings through CloudStreamApp.getKey/setKey;
 * every key they touch is discovered at runtime. This dialog renders those keys
 * with normal Material controls (D-pad focusable on Android TV) and writes values
 * back through the same shared settings store the plugin reads. It is a reliable
 * fallback for plugins whose own openSettings dialog cannot open on TV.
 */
@Composable
fun PluginSettingsDialog(
    pluginInternalName: String,
    pluginDisplayName: String,
    onDismiss: () -> Unit,
    onOpenNativeSettings: (() -> Unit)? = null,
) {
    val schemaUpdates by PluginSettingsSchemaRegistry.schemaUpdates.collectAsState()

    val settings = remember(pluginInternalName, pluginDisplayName, schemaUpdates) {
        PluginSettingsSchemaRegistry.getSettingsForPlugin(pluginInternalName, pluginDisplayName)
            .sortedWith(SettingsPresentation.settingsComparator)
    }

    // Raw values are stringified in the shared settings store.
    val currentValues = remember(pluginInternalName, schemaUpdates) {
        mutableStateMapOf<String, String?>().also { map ->
            settings.forEach { schema ->
                map[schema.storageKey] = getExtensionSetting(schema.storageKey)
            }
        }
    }
    var hasChanged by remember { mutableStateOf(false) }

    fun writeValue(schema: PluginSettingSchema, raw: String?) {
        currentValues[schema.storageKey] = raw
        hasChanged = true
        setExtensionSetting(schema.storageKey, raw)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = AmoledCard,
            border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.86f),
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(AmoledSurface)
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.Settings, contentDescription = null, tint = Violet400, modifier = Modifier.size(24.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("$pluginDisplayName Settings", color = TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text(
                            if (settings.isEmpty()) "No settings discovered yet" else "Select an option — changes save immediately",
                            color = TextMuted, fontSize = 11.sp,
                        )
                    }
                    onOpenNativeSettings?.let {
                        OutlinedButton(onClick = it, modifier = Modifier.heightIn(min = 32.dp)) {
                            Text("Plugin UI", fontSize = 11.sp)
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "Close", tint = TextSecondary)
                    }
                }

                HorizontalDivider(color = DividerColor)

                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
                        contentPadding = PaddingValues(vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (settings.isEmpty()) {
                            item {
                                Text(
                                    "This plugin has not exposed any options yet. They appear automatically " +
                                        "once it reads them. You can also try the plugin's own UI above.",
                                    color = TextSecondary, fontSize = 13.sp,
                                    modifier = Modifier.padding(vertical = 32.dp),
                                )
                            }
                        } else {
                            val grouped = settings.groupBy { SettingsPresentation.getCategory(it.key) }
                            grouped.keys.sortedBy { SettingsPresentation.categoryPriorities[it] ?: 4 }
                                .forEach { category ->
                                    item {
                                        Text(
                                            category.uppercase(), color = Violet400, fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp),
                                        )
                                        HorizontalDivider(color = Violet500.copy(alpha = 0.15f), thickness = 2.dp)
                                    }
                                    items(grouped[category]!!, key = { it.key }) { schema ->
                                        SettingCard(schema, currentValues[schema.storageKey]) { raw ->
                                            writeValue(schema, raw)
                                        }
                                    }
                                }
                        }
                    }
                }

                HorizontalDivider(color = DividerColor)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasChanged) {
                        Text("Saved", color = Violet200, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    }
                    Button(onClick = onDismiss, shape = RoundedCornerShape(10.dp)) {
                        Text("Apply & Close", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingCard(
    schema: PluginSettingSchema,
    rawValue: String?,
    onChanged: (String?) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(AmoledCard2)
            .border(1.dp, CardBorder.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            .padding(14.dp),
    ) {
        when {
            schema.options != null -> ListSetting(schema, rawValue, onChanged)
            schema.type == "StringSet" -> StringSetSetting(schema, rawValue, onChanged)
            SettingsPresentation.isBooleanLike(schema, rawValue) -> BooleanSetting(schema, rawValue, onChanged)
            else -> TextSetting(schema, rawValue, onChanged)
        }
    }
}

@Composable
private fun ListSetting(
    schema: PluginSettingSchema,
    rawValue: String?,
    onChanged: (String?) -> Unit,
) {
    val options = schema.options ?: emptyMap()
    val currentValue = rawValue ?: schema.defaultValue?.toString() ?: options.values.firstOrNull() ?: ""
    Text(SettingsPresentation.getFriendlyName(schema.key), color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    val desc = SettingsPresentation.getDescription(schema.key)
    if (desc.isNotEmpty()) Text(desc, color = TextSecondary, fontSize = 11.sp, modifier = Modifier.padding(bottom = 6.dp))
    options.forEach { (label, value) ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(
                selected = value == currentValue,
                onClick = { onChanged(value) },
                colors = RadioButtonDefaults.colors(selectedColor = Violet500, unselectedColor = TextSecondary),
            )
            Text(label, color = TextPrimary, fontSize = 13.sp, modifier = Modifier.padding(start = 6.dp))
        }
    }
}

@Composable
private fun BooleanSetting(
    schema: PluginSettingSchema,
    rawValue: String?,
    onChanged: (String?) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(SettingsPresentation.getFriendlyName(schema.key), color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            val desc = SettingsPresentation.getDescription(schema.key)
            if (desc.isNotEmpty()) Text(desc, color = TextSecondary, fontSize = 11.sp)
        }
        Switch(
            checked = rawValue == "true" ||
                (rawValue == null && (schema.defaultValue == true || schema.defaultValue == "true")),
            onCheckedChange = { checked -> onChanged(if (checked) "true" else "false") },
        )
    }
}

@Composable
private fun TextSetting(
    schema: PluginSettingSchema,
    rawValue: String?,
    onChanged: (String?) -> Unit,
) {
    Text(SettingsPresentation.getFriendlyName(schema.key), color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    val desc = SettingsPresentation.getDescription(schema.key)
    if (desc.isNotEmpty()) Text(desc, color = TextSecondary, fontSize = 11.sp, modifier = Modifier.padding(bottom = 8.dp))
    val isNumeric = schema.type in setOf("Int", "Long", "Float")
    OutlinedTextField(
        value = rawValue ?: schema.defaultValue?.toString() ?: "",
        onValueChange = { newValue ->
            val valid = !isNumeric || newValue.isEmpty() ||
                (if (schema.type == "Float") newValue.toFloatOrNull() != null else newValue.toLongOrNull() != null)
            if (valid) onChanged(newValue.ifEmpty { null })
        },
        singleLine = true,
        textStyle = TextStyle(color = TextPrimary, fontSize = 13.sp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Violet400,
            unfocusedBorderColor = CardBorder,
            cursorColor = Violet400,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun StringSetSetting(
    schema: PluginSettingSchema,
    rawValue: String?,
    onChanged: (String?) -> Unit,
) {
    val isDisabledKey = SettingsPresentation.isDisabledStyleKey(schema)
    val currentSet = SettingsPresentation.parseStoredSet(rawValue)
    val options = SettingsPresentation.stringSetOptions(schema, rawValue)

    Text(SettingsPresentation.getFriendlyName(schema.key), color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    val desc = SettingsPresentation.getDescription(schema.key)
    if (desc.isNotEmpty()) Text(desc, color = TextSecondary, fontSize = 11.sp, modifier = Modifier.padding(bottom = 8.dp))

    fun writeSet(next: Set<String>) = onChanged(next.joinToString("\n").ifEmpty { null })

    if (options.isNotEmpty()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { writeSet(if (isDisabledKey) emptySet() else options.toSet()) }, modifier = Modifier.weight(1f)) {
                Text(if (isDisabledKey) "Enable All" else "Select All", fontSize = 11.sp)
            }
            OutlinedButton(onClick = { writeSet(if (isDisabledKey) options.toSet() else emptySet()) }, modifier = Modifier.weight(1f)) {
                Text(if (isDisabledKey) "Disable All" else "Deselect All", fontSize = 11.sp)
            }
        }
        Spacer(Modifier.height(6.dp))
        options.chunked(2).forEach { rowSources ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                rowSources.forEach { source ->
                    val checked = if (isDisabledKey) source !in currentSet else source in currentSet
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { value ->
                                writeSet(
                                    if (isDisabledKey) {
                                        if (value) currentSet - source else currentSet + source
                                    } else {
                                        if (value) currentSet + source else currentSet - source
                                    },
                                )
                            },
                        )
                        Text(source.replace("API", "").replace("Api", ""), color = TextPrimary, fontSize = 12.sp)
                    }
                }
                if (rowSources.size < 2) Spacer(Modifier.weight(1f))
            }
        }
    } else {
        OutlinedTextField(
            value = currentSet.joinToString(", "),
            onValueChange = { newValue ->
                onChanged(newValue.split(",").map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n").ifEmpty { null })
            },
            singleLine = true,
            textStyle = TextStyle(color = TextPrimary, fontSize = 13.sp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Violet400,
                unfocusedBorderColor = CardBorder,
                cursorColor = Violet400,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
