package io.github.mangi.eta.ui.screens.subagent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.SubagentModelGroup
import io.github.mangi.eta.data.model.SubagentModelRouting
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ModelPickerSheetContent
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.model.AgentModelPickerUiState
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.UUID

internal enum class RoutingNumberField(val titleRes: Int, val range: IntRange) {
    CONCURRENCY(R.string.subagent_settings_concurrency, 1..64),
    ATTEMPTS(R.string.subagent_settings_retries, 1..10),
}

internal class SubagentRoutingEditorState {
    var groupId: String? by mutableStateOf(null)
        private set
    var numberField: RoutingNumberField? by mutableStateOf(null)
        private set
    var showEditor by mutableStateOf(false)
        private set
    var showModelPicker by mutableStateOf(false)
    val text = TextFieldState()
    var modelIds by mutableStateOf<List<String>>(emptyList())

    fun openGroup(group: SubagentModelGroup?) {
        groupId = group?.id
        numberField = null
        text.edit { replace(0, length, group?.name.orEmpty()) }
        modelIds = group?.modelIds.orEmpty()
        showEditor = true
    }

    fun openNumber(field: RoutingNumberField, value: Int) {
        groupId = null
        numberField = field
        text.edit { replace(0, length, value.toString()) }
        showEditor = true
    }

    fun closeEditor() {
        showModelPicker = false
        showEditor = false
    }

    fun moveModel(from: Int, to: Int) {
        if (from !in modelIds.indices || to !in modelIds.indices) return
        modelIds = modelIds.toMutableList().apply { add(to, removeAt(from)) }
    }
}

@Composable
internal fun SubagentRoutingPreferences(
    routing: SubagentModelRouting,
    enabled: Boolean,
    editor: SubagentRoutingEditorState,
    updateRouting: ((SubagentModelRouting) -> SubagentModelRouting) -> Unit,
) {
    SmallTitle(stringResource(R.string.subagent_settings_group_routing))
    Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
        ArrowPreference(
            title = stringResource(R.string.subagent_settings_add_group),
            summary = stringResource(R.string.subagent_settings_no_groups).takeIf { routing.groups.isEmpty() },
            enabled = enabled,
            onClick = { editor.openGroup(null) },
        )
        routing.groups.forEach { group ->
            ArrowPreference(
                title = group.name,
                summary = stringResource(R.string.subagent_settings_group_model_count, group.modelIds.size),
                enabled = enabled,
                onClick = { editor.openGroup(group) },
            )
        }
        SwitchPreference(
            title = stringResource(R.string.subagent_settings_automatic),
            summary = stringResource(R.string.subagent_settings_automatic_summary),
            checked = routing.automatic,
            enabled = enabled,
            onCheckedChange = { checked -> updateRouting { it.copy(automatic = checked) } },
        )
        if (routing.automatic) {
            routing.groups.forEach { group ->
                SwitchPreference(
                    title = stringResource(R.string.subagent_settings_allow_group, group.name),
                    checked = group.id in routing.allowedGroupIds,
                    enabled = enabled,
                    onCheckedChange = { checked ->
                        updateRouting { current ->
                            val allowedIds = if (checked) {
                                (current.allowedGroupIds + group.id).distinct()
                            } else {
                                current.allowedGroupIds - group.id
                            }
                            current.copy(allowedGroupIds = allowedIds)
                        }
                    },
                )
            }
        } else {
            GlassDropdownPreference(
                title = stringResource(R.string.subagent_settings_manual_group),
                items = listOf(stringResource(R.string.subagent_settings_none)) + routing.groups.map { it.name },
                selectedIndex = routing.groups.indexOfFirst { it.id == routing.manualGroupId } + 1,
                backdrop = currentGlassOverlayBackdrop(),
                enabled = enabled && routing.groups.isNotEmpty(),
                onSelectedIndexChange = { index ->
                    val groupId = routing.groups.getOrNull(index - 1)?.id
                    updateRouting { current ->
                        current.copy(manualGroupId = groupId?.takeIf { id -> current.groups.any { it.id == id } })
                    }
                },
            )
        }
        SwitchPreference(
            title = stringResource(R.string.subagent_settings_cross_provider),
            summary = stringResource(R.string.subagent_settings_cross_provider_summary),
            checked = routing.allowCrossProvider,
            enabled = enabled,
            onCheckedChange = { checked -> updateRouting { it.copy(allowCrossProvider = checked) } },
        )
        SwitchPreference(
            title = stringResource(R.string.subagent_settings_ai_reorder),
            summary = stringResource(R.string.subagent_settings_ai_reorder_summary),
            checked = routing.aiMayReorder,
            enabled = enabled,
            onCheckedChange = { checked -> updateRouting { it.copy(aiMayReorder = checked) } },
        )
        ArrowPreference(
            title = stringResource(R.string.subagent_settings_concurrency),
            summary = routing.maxConcurrent.toString(),
            enabled = enabled,
            onClick = { editor.openNumber(RoutingNumberField.CONCURRENCY, routing.maxConcurrent) },
        )
        ArrowPreference(
            title = stringResource(RoutingNumberField.ATTEMPTS.titleRes),
            summary = routing.maxAttempts.toString(),
            enabled = enabled,
            onClick = { editor.openNumber(RoutingNumberField.ATTEMPTS, routing.maxAttempts) },
        )
    }
}

@Composable
internal fun SubagentRoutingOverlays(
    editor: SubagentRoutingEditorState,
    pickerState: AgentModelPickerUiState,
    updateRouting: ((SubagentModelRouting) -> SubagentModelRouting) -> Unit,
) {
    val backdrop = currentGlassOverlayBackdrop()
    val numberField = editor.numberField
    val groupId = editor.groupId
    val groupTitle = if (groupId == null) R.string.subagent_settings_add_group else R.string.subagent_settings_edit_group
    val availablePickerState = remember(pickerState, editor.modelIds) {
        val addedIds = editor.modelIds.toSet()
        pickerState.copy(
            providerGroups = pickerState.providerGroups.mapNotNull { provider ->
                val availableModels = provider.models.filterNot { it.id in addedIds }
                provider.copy(models = availableModels).takeIf { availableModels.isNotEmpty() }
            },
        )
    }
    val modelsById = remember(pickerState.providerGroups) {
        pickerState.providerGroups.flatMap { it.models }.associateBy { it.id }
    }

    GlassDialog(
        show = editor.showEditor,
        backdrop = backdrop,
        title = stringResource(numberField?.titleRes ?: groupTitle),
        onDismissRequest = editor::closeEditor,
    ) {
        val value = editor.text.text.toString().trim()
        val number = numberField?.let { field -> value.toIntOrNull()?.takeIf { it in field.range } }
        val error = when {
            numberField != null -> if (number == null) {
                stringResource(R.string.subagent_settings_number_invalid, numberField.range.first, numberField.range.last)
            } else {
                null
            }
            value.isEmpty() -> stringResource(R.string.subagent_settings_group_name_required)
            editor.modelIds.isEmpty() -> stringResource(R.string.subagent_settings_no_models)
            else -> null
        }
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassTextField(
                state = editor.text,
                lineLimits = TextFieldLineLimits.SingleLine,
                label = if (numberField == null) {
                    stringResource(R.string.subagent_settings_group_name)
                } else {
                    stringResource(R.string.subagent_settings_number_range, numberField.range.first, numberField.range.last)
                },
                keyboardOptions = if (numberField == null) KeyboardOptions.Default else KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            if (numberField == null) {
                editor.modelIds.forEachIndexed { index, id ->
                    val model = modelsById[id]
                    Column {
                        Text(
                            text = "${index + 1}. ${model?.displayName ?: id}",
                            style = MiuixTheme.textStyles.body2,
                        )
                        if (model != null) {
                            Text(text = model.providerName, style = MiuixTheme.textStyles.footnote1)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(
                                text = stringResource(R.string.subagent_settings_move_model_up),
                                enabled = index > 0,
                                onClick = { editor.moveModel(index, index - 1) },
                            )
                            TextButton(
                                text = stringResource(R.string.subagent_settings_move_model_down),
                                enabled = index < editor.modelIds.lastIndex,
                                onClick = { editor.moveModel(index, index + 1) },
                            )
                            TextButton(
                                text = stringResource(R.string.action_remove),
                                onClick = { editor.modelIds = editor.modelIds - id },
                            )
                        }
                    }
                }
                TextButton(
                    text = stringResource(R.string.subagent_settings_add_model),
                    onClick = { editor.showModelPicker = true },
                )
            }
            if (groupId != null) {
                TextButton(
                    text = stringResource(R.string.action_delete),
                    onClick = {
                        updateRouting { current ->
                            current.copy(
                                groups = current.groups.filterNot { it.id == groupId },
                                allowedGroupIds = current.allowedGroupIds - groupId,
                                manualGroupId = current.manualGroupId.takeUnless { it == groupId },
                            )
                        }
                        editor.closeEditor()
                    },
                )
            }
            if (error != null) {
                Text(text = error, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.error)
            }
            DialogActions(
                confirmText = stringResource(R.string.action_save),
                confirmEnabled = error == null,
                onCancel = editor::closeEditor,
                onConfirm = confirm@{
                    if (error != null) return@confirm
                    when (numberField) {
                        RoutingNumberField.CONCURRENCY -> {
                            val concurrent = number ?: return@confirm
                            updateRouting { it.copy(maxConcurrent = concurrent) }
                        }
                        RoutingNumberField.ATTEMPTS -> {
                            val attempts = number ?: return@confirm
                            updateRouting { it.copy(maxAttempts = attempts) }
                        }
                        null -> {
                            val group = SubagentModelGroup(
                                id = groupId ?: UUID.randomUUID().toString(),
                                name = value,
                                modelIds = editor.modelIds,
                            )
                            updateRouting { current ->
                                val groups = if (groupId == null) {
                                    current.groups + group
                                } else {
                                    current.groups.map { if (it.id == groupId) group else it }
                                }
                                current.copy(groups = groups)
                            }
                        }
                    }
                    editor.closeEditor()
                },
            )
        }
    }

    GlassBottomSheet(
        show = editor.showModelPicker,
        backdrop = backdrop,
        progressiveBlur = false,
        title = stringResource(R.string.subagent_settings_select_models),
        onDismissRequest = { editor.showModelPicker = false },
        insideMargin = DpSize(0.dp, 0.dp),
    ) { _ ->
        ModelPickerSheetContent(
            pickerState = availablePickerState,
            selectedModelId = null,
            followOption = null,
            onSelectModel = { id ->
                if (id != null && editor.showModelPicker) {
                    if (id !in editor.modelIds) editor.modelIds = editor.modelIds + id
                    editor.showModelPicker = false
                }
            },
        )
    }
}
