package dev.jwise.rhubarb.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.jwise.rhubarb.agent.PI_THINKING_DESCRIPTIONS
import dev.jwise.rhubarb.agent.PiCommand
import dev.jwise.rhubarb.agent.PiCommandFilter
import dev.jwise.rhubarb.agent.PiConfig
import dev.jwise.rhubarb.agent.PiEffectiveState
import dev.jwise.rhubarb.agent.PiModel
import dev.jwise.rhubarb.agent.PiModelFilter
import dev.jwise.rhubarb.agent.PiSessionStats
import dev.jwise.rhubarb.agent.PiSessionSummary
import dev.jwise.rhubarb.agent.PiSettings
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class PiSheetTab(val label: String, val icon: ImageVector) {
    Model("Model", Sym.AutoAwesome),
    Thinking("Thinking", Sym.Speed),
    Commands("Commands", Sym.Code),
    Session("Session", Sym.Info),
    Settings("Settings", Sym.Tune),
}

enum class ThinkingApplyScope(val label: String) {
    Session("Session"),
    ModelDefault("This model"),
    GlobalDefault("Global"),
}

/**
 * Native Material 3 controls sheet for Pi:
 * - **Model**: searchable catalog, provider/scope filters, scoped/favorites manager, default toggle
 * - **Thinking**: per-model supported levels, per-model & global defaults, Shift+Tab cycle
 * - **Commands**: searchable prompts, skills, and slash commands (insert in composer or run now)
 * - **Session**: live stats (messages, tokens, cache hit %, cost), quick actions, recent sessions
 * - **Settings**: Pi settings editor backed by `rex-sidecar pi-set` + `/reload` banner
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PiControlsSheet(
    initialTab: PiSheetTab,
    state: PiEffectiveState,
    config: PiConfig?,
    loading: Boolean,
    saving: Boolean,
    error: String?,
    working: Boolean,
    needsReload: Boolean,
    onRefresh: () -> Unit,
    onSelectModel: (provider: String?, modelId: String, saveAsDefault: Boolean) -> Unit,
    onSelectThinking: (level: String, scope: ThinkingApplyScope) -> Unit,
    onClearModelThinkingOverride: (modelKey: String) -> Unit,
    onCycleThinking: () -> Unit,
    onRunCommand: (String) -> Unit,
    onPrefillCommand: (String) -> Unit,
    onUpdateSettings: (JsonObject) -> Unit,
    onReloadPi: () -> Unit,
    onOpenTerminalCommand: (String) -> Unit,
    onOpenSessionInNewTab: (PiSessionSummary) -> Unit,
    onRenameSession: () -> Unit,
    onCompactWithInstructions: () -> Unit,
    onDismiss: () -> Unit,
) {
    var tab by remember(initialTab) { mutableStateOf(initialTab) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val tabListState = rememberLazyListState()
    LaunchedEffect(tab) {
        tabListState.animateScrollToItem(tab.ordinal)
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
            // Header: title + live model/thinking summary + refresh
            Row(
                Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Pi controls", style = MaterialTheme.typography.headlineSmall)
                    val summary = listOfNotNull(
                        state.modelDisplay,
                        state.thinkingLevel?.let { "thinking $it" },
                        state.contextUsage,
                    ).joinToString(" · ")
                    Text(
                        summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onRefresh, enabled = !loading && !saving) {
                    Icon(Sym.RestartAlt, "Refresh Pi data")
                }
            }

            // Scrollable M3 tab chips: Model | Thinking | Commands | Session | Settings
            LazyRow(
                state = tabListState,
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(PiSheetTab.entries, key = { it.name }) { t ->
                    FilterChip(
                        selected = tab == t,
                        onClick = { tab = t },
                        label = { Text(t.label, maxLines = 1) },
                        leadingIcon = { Icon(t.icon, null, Modifier.size(18.dp)) },
                    )
                }
            }

            if (loading || saving) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp))
            } else {
                Spacer(Modifier.height(6.dp))
            }

            when (tab) {
                PiSheetTab.Model -> PiModelTab(
                    state = state,
                    config = config,
                    loading = loading,
                    saving = saving,
                    error = error,
                    working = working,
                    needsReload = needsReload,
                    onRefresh = onRefresh,
                    onSelectModel = onSelectModel,
                    onUpdateEnabledModels = { enabled ->
                        onUpdateSettings(buildJsonObject {
                            put("enabled_models", buildJsonArray { enabled.forEach { add(JsonPrimitive(it)) } })
                        })
                    },
                    onReloadPi = onReloadPi,
                    onOpenTerminal = { onDismiss(); onOpenTerminalCommand("/model") },
                )
                PiSheetTab.Thinking -> PiThinkingTab(
                    state = state,
                    config = config,
                    saving = saving,
                    onSelectThinking = onSelectThinking,
                    onClearModelThinkingOverride = onClearModelThinkingOverride,
                    onCycleThinking = onCycleThinking,
                    onOpenTerminal = { onDismiss(); onOpenTerminalCommand("/thinking") },
                )
                PiSheetTab.Commands -> PiCommandsTab(
                    config = config,
                    loading = loading,
                    error = error,
                    onRefresh = onRefresh,
                    onRunCommand = { cmd -> onDismiss(); onRunCommand(cmd) },
                    onPrefillCommand = { text -> onDismiss(); onPrefillCommand(text) },
                )
                PiSheetTab.Session -> PiSessionTab(
                    state = state,
                    config = config,
                    loading = loading,
                    onRenameSession = onRenameSession,
                    onCompactWithInstructions = onCompactWithInstructions,
                    onRunCommand = { cmd -> onDismiss(); onRunCommand(cmd) },
                    onOpenTerminalCommand = { cmd -> onDismiss(); onOpenTerminalCommand(cmd) },
                    onOpenSessionInNewTab = { sess -> onDismiss(); onOpenSessionInNewTab(sess) },
                )
                PiSheetTab.Settings -> PiSettingsTab(
                    config = config,
                    loading = loading,
                    saving = saving,
                    error = error,
                    working = working,
                    needsReload = needsReload,
                    onRefresh = onRefresh,
                    onUpdateSettings = onUpdateSettings,
                    onReloadPi = onReloadPi,
                    onRenameSession = onRenameSession,
                    onCompactWithInstructions = onCompactWithInstructions,
                    onOpenTerminal = { onDismiss(); onOpenTerminalCommand("/settings") },
                )
            }
        }
    }
}

@Composable
private fun PiReloadBanner(working: Boolean, saving: Boolean, onReloadPi: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Saved to settings.json",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Text(
                    if (working) "Wait for Pi to finish before reloading."
                    else "Reload Pi to apply changes to this session.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                )
            }
            Button(onClick = onReloadPi, enabled = !working && !saving) {
                Text("Reload")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PiModelTab(
    state: PiEffectiveState,
    config: PiConfig?,
    loading: Boolean,
    saving: Boolean,
    error: String?,
    working: Boolean,
    needsReload: Boolean,
    onRefresh: () -> Unit,
    onSelectModel: (provider: String?, modelId: String, saveAsDefault: Boolean) -> Unit,
    onUpdateEnabledModels: (List<String>) -> Unit,
    onReloadPi: () -> Unit,
    onOpenTerminal: () -> Unit,
) {
    val models = config?.models.orEmpty()
    val scopedPatterns = config?.scopedModels.orEmpty()
    val enabledModels = config?.settings?.enabledModels.orEmpty()
    val modelThinkingOverrides = config?.settings?.modelThinkingLevels.orEmpty()
    val defaultProvider = config?.settings?.defaultProvider
    val defaultModel = config?.settings?.defaultModel

    var query by rememberSaveable { mutableStateOf("") }
    var providerFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var scopedOnly by rememberSaveable { mutableStateOf(false) }
    var saveAsDefault by rememberSaveable { mutableStateOf(false) }
    var managingScoped by rememberSaveable { mutableStateOf(false) }

    val providers = remember(models, state.provider, defaultProvider) {
        PiModelFilter.orderedProviders(models, state.provider, defaultProvider)
    }
    val scopedCount = remember(models, scopedPatterns) {
        if (scopedPatterns.isEmpty()) 0 else models.count { PiModelFilter.matchesAnyScope(it, scopedPatterns) }
    }
    val filtered = remember(
        models, query, providerFilter, scopedOnly, scopedPatterns,
        state.provider, state.modelId, defaultProvider, defaultModel,
    ) {
        PiModelFilter.filterAndSort(
            models = models,
            query = query,
            providerFilter = providerFilter,
            scopedOnly = scopedOnly,
            scopedPatterns = scopedPatterns,
            activeProvider = state.provider,
            activeModelId = state.modelId,
            defaultProvider = defaultProvider,
            defaultModelId = defaultModel,
        )
    }

    Column(Modifier.fillMaxWidth()) {
        if (needsReload && managingScoped) {
            PiReloadBanner(working = working, saving = saving, onReloadPi = onReloadPi)
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search models or provider/id") },
            singleLine = true,
            leadingIcon = { Icon(Sym.Search, null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) { Icon(Sym.Close, "Clear search") }
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onSearch = {
                if (!managingScoped) {
                    val first = filtered.firstOrNull()
                    if (first != null) {
                        onSelectModel(first.provider, first.id, saveAsDefault)
                    } else if (query.isNotBlank()) {
                        val (p, m) = PiEffectiveState.splitProviderModel(query)
                        if (m != null) onSelectModel(p, m, saveAsDefault)
                    }
                }
            }),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        )

        if (providers.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = providerFilter == null && !scopedOnly,
                    onClick = { providerFilter = null; scopedOnly = false },
                    label = { Text("All (${models.size})") },
                )
                if (scopedCount > 0) {
                    FilterChip(
                        selected = scopedOnly,
                        onClick = { scopedOnly = !scopedOnly; if (scopedOnly) providerFilter = null },
                        label = { Text("Scoped ($scopedCount)") },
                    )
                }
                providers.forEach { prov ->
                    FilterChip(
                        selected = providerFilter == prov,
                        onClick = {
                            providerFilter = if (providerFilter == prov) null else prov
                            scopedOnly = false
                        },
                        label = { Text(prov) },
                    )
                }
            }
        }

        if (config != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = managingScoped,
                    onClick = { managingScoped = !managingScoped },
                    label = { Text(if (managingScoped) "Done scoping" else "Manage scoped") },
                    leadingIcon = { Icon(if (managingScoped) Sym.Check else Sym.SelectAll, null, Modifier.size(16.dp)) },
                )
                if (!managingScoped) {
                    Spacer(Modifier.weight(1f))
                    Text(
                        "Set default",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Switch(checked = saveAsDefault, onCheckedChange = { saveAsDefault = it }, enabled = !saving)
                } else {
                    Spacer(Modifier.weight(1f))
                    if (enabledModels.isNotEmpty()) {
                        TextButton(onClick = { onUpdateEnabledModels(emptyList()) }, enabled = !saving) {
                            Text("Clear all")
                        }
                    }
                }
            }
            if (managingScoped) {
                Text(
                    "Check models to include in Pi's scoped list & Ctrl+P cycling (${enabledModels.size} selected).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp),
                )
            }
        }

        if (error != null && models.isEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onRefresh) { Text("Retry") }
                        FilledTonalButton(onClick = onOpenTerminal) { Text("Open /model in terminal") }
                    }
                }
            }
        } else if (loading && models.isEmpty()) {
            Column(
                Modifier.fillMaxWidth().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LoadingIndicator()
                Text("Loading available Pi models…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            val trimmedQuery = query.trim()
            val showDirectApply = !managingScoped && trimmedQuery.isNotEmpty() && filtered.none {
                it.key.equals(trimmedQuery, ignoreCase = true) || it.id.equals(trimmedQuery, ignoreCase = true)
            }
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = if (needsReload && managingScoped) 280.dp else 360.dp),
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                if (showDirectApply) {
                    item(key = "direct-apply") {
                        val (p, m) = PiEffectiveState.splitProviderModel(trimmedQuery)
                        GroupItem(
                            index = 0,
                            count = 1,
                            onClick = { if (m != null) onSelectModel(p, m, saveAsDefault) },
                            headline = { Text("Switch to \"$trimmedQuery\"", fontFamily = FontFamily.Monospace) },
                            supporting = { Text("Run /model $trimmedQuery directly") },
                            leading = { Icon(Sym.Send, null, tint = MaterialTheme.colorScheme.primary) },
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                }
                if (filtered.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            if (models.isEmpty()) "No models found. Type provider/model above or open /model in terminal."
                            else "No models match \"$trimmedQuery\".",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        )
                    }
                } else {
                    itemsIndexed(filtered, key = { _, m -> m.key }) { index, model ->
                        val isActive = model.id.equals(state.modelId, ignoreCase = true) &&
                            (state.provider == null || model.provider.equals(state.provider, ignoreCase = true))
                        val isDefault = model.id.equals(defaultModel, ignoreCase = true) &&
                            model.provider.equals(defaultProvider, ignoreCase = true)
                        val isScoped = PiModelFilter.matchesAnyScope(model, enabledModels)
                        val thinkingOverride = modelThinkingOverrides[model.key]
                        PiModelRow(
                            index = index,
                            count = filtered.size,
                            model = model,
                            active = isActive,
                            isDefault = isDefault,
                            thinkingOverride = thinkingOverride,
                            managingScoped = managingScoped,
                            scopedChecked = isScoped,
                            enabled = !saving,
                            onClick = {
                                if (managingScoped) {
                                    val next = if (enabledModels.any { it.equals(model.key, ignoreCase = true) }) {
                                        enabledModels.filterNot { it.equals(model.key, ignoreCase = true) }
                                    } else {
                                        enabledModels + model.key
                                    }
                                    onUpdateEnabledModels(next)
                                } else {
                                    onSelectModel(model.provider, model.id, saveAsDefault)
                                }
                            },
                        )
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = onOpenTerminal) {
                Icon(Sym.Terminal, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Open /model in terminal")
            }
        }
    }
}

@Composable
private fun PiModelRow(
    index: Int,
    count: Int,
    model: PiModel,
    active: Boolean,
    isDefault: Boolean,
    thinkingOverride: String?,
    managingScoped: Boolean,
    scopedChecked: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val meta = buildList {
        add(model.provider)
        model.contextWindow?.let { add("$it ctx") }
        if (model.reasoning) add("thinking")
        if (model.images) add("images")
    }.joinToString(" · ")

    GroupItem(
        index = index,
        count = count,
        selected = if (managingScoped) scopedChecked else active,
        onClick = if (enabled) onClick else null,
        headline = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    model.id,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isDefault) SmallPill("Default")
                if (thinkingOverride != null) SmallPill("⚡ $thinkingOverride")
            }
        },
        supporting = {
            Column {
                model.name?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(
                    meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        trailing = {
            when {
                managingScoped -> Checkbox(checked = scopedChecked, onCheckedChange = { onClick() }, enabled = enabled)
                active -> Icon(Sym.Check, "Active model", tint = MaterialTheme.colorScheme.primary)
            }
        },
    )
}

@Composable
private fun PiThinkingTab(
    state: PiEffectiveState,
    config: PiConfig?,
    saving: Boolean,
    onSelectThinking: (level: String, scope: ThinkingApplyScope) -> Unit,
    onClearModelThinkingOverride: (modelKey: String) -> Unit,
    onCycleThinking: () -> Unit,
    onOpenTerminal: () -> Unit,
) {
    val levels = state.availableThinkingLevels
    val globalDefault = config?.settings?.defaultThinkingLevel
    val activeKey = if (state.provider != null && state.modelId != null) "${state.provider}/${state.modelId}" else null
    val modelOverride = activeKey?.let { config?.settings?.modelThinkingLevels?.get(it) }
    val noReasoning = state.activeModel?.reasoning == false
    var applyScope by rememberSaveable { mutableStateOf(ThinkingApplyScope.Session) }

    Column(Modifier.fillMaxWidth()) {
        if (noReasoning) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Text(
                    "${state.modelId ?: "The active model"} does not support reasoning.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(14.dp),
                )
            }
        }

        if (config != null && !noReasoning) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text("Apply to", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (activeKey != null && modelOverride != null) {
                        TextButton(
                            onClick = { onClearModelThinkingOverride(activeKey) },
                            enabled = !saving,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text("Clear model override ($modelOverride)", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    ThinkingApplyScope.entries.forEachIndexed { idx, sc ->
                        val enabledOpt = sc != ThinkingApplyScope.ModelDefault || activeKey != null
                        SegmentedButton(
                            selected = applyScope == sc,
                            enabled = enabledOpt && !saving,
                            onClick = { applyScope = sc },
                            shape = SegmentedButtonDefaults.itemShape(idx, ThinkingApplyScope.entries.size),
                            label = { Text(sc.label, maxLines = 1) },
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
            levels.forEachIndexed { idx, level ->
                val selected = level.equals(state.thinkingLevel, ignoreCase = true)
                val isModelOverride = level.equals(modelOverride, ignoreCase = true)
                val isGlobalDefault = level.equals(globalDefault, ignoreCase = true)
                val title = when (level) {
                    "xhigh" -> "XHigh"
                    else -> level.replaceFirstChar { it.uppercase() }
                }
                GroupItem(
                    index = idx,
                    count = levels.size,
                    selected = selected,
                    onClick = { onSelectThinking(level, applyScope) },
                    headline = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(title, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                            if (isModelOverride) SmallPill("Model default")
                            else if (isGlobalDefault) SmallPill("Default")
                        }
                    },
                    supporting = {
                        Text(
                            PI_THINKING_DESCRIPTIONS[level] ?: level,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    trailing = {
                        if (selected) Icon(Sym.Check, "Current thinking level", tint = MaterialTheme.colorScheme.primary)
                    },
                )
            }
        }

        Spacer(Modifier.height(6.dp))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!noReasoning) {
                OutlinedButton(onClick = onCycleThinking) {
                    Text("Cycle (⇧Tab)")
                }
            } else {
                Spacer(Modifier.width(1.dp))
            }
            TextButton(onClick = onOpenTerminal) {
                Icon(Sym.Terminal, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Open /thinking in terminal")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PiCommandsTab(
    config: PiConfig?,
    loading: Boolean,
    error: String?,
    onRefresh: () -> Unit,
    onRunCommand: (String) -> Unit,
    onPrefillCommand: (String) -> Unit,
) {
    val allCommands = config?.commands.orEmpty()
    var query by rememberSaveable { mutableStateOf("") }
    var kindFilter by rememberSaveable { mutableStateOf<String?>(null) }

    val promptCount = remember(allCommands) { allCommands.count { it.kind == "prompt" } }
    val skillCount = remember(allCommands) { allCommands.count { it.kind == "skill" } }
    val builtinCount = remember(allCommands) { allCommands.count { it.kind == "builtin" } }

    val filtered = remember(allCommands, query, kindFilter) {
        PiCommandFilter.filter(allCommands, query, kindFilter)
    }

    Column(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search prompts & skills", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            singleLine = true,
            leadingIcon = { Icon(Sym.Search, null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) { Icon(Sym.Close, "Clear search") }
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        )

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(
                selected = kindFilter == null,
                onClick = { kindFilter = null },
                label = { Text("All (${allCommands.size})") },
            )
            if (promptCount > 0) {
                FilterChip(
                    selected = kindFilter == "prompt",
                    onClick = { kindFilter = if (kindFilter == "prompt") null else "prompt" },
                    label = { Text("Prompts ($promptCount)") },
                )
            }
            if (skillCount > 0) {
                FilterChip(
                    selected = kindFilter == "skill",
                    onClick = { kindFilter = if (kindFilter == "skill") null else "skill" },
                    label = { Text("Skills ($skillCount)") },
                )
            }
            if (builtinCount > 0) {
                FilterChip(
                    selected = kindFilter == "builtin",
                    onClick = { kindFilter = if (kindFilter == "builtin") null else "builtin" },
                    label = { Text("Built-in ($builtinCount)") },
                )
            }
        }

        if (loading && allCommands.isEmpty()) {
            Column(
                Modifier.fillMaxWidth().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LoadingIndicator()
                Text("Loading Pi prompts and skills…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else if (error != null && allCommands.isEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = onRefresh) { Text("Retry") }
                }
            }
        } else {
            Text(
                "Tap to insert in message box, or tap send to run now.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp),
            )
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 380.dp),
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                if (filtered.isEmpty()) {
                    item(key = "empty-cmds") {
                        Text(
                            "No commands match \"${query.trim()}\".",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        )
                    }
                } else {
                    itemsIndexed(filtered, key = { _, c -> c.command }) { index, cmd ->
                        PiCommandRow(
                            index = index,
                            count = filtered.size,
                            cmd = cmd,
                            onTap = {
                                if (cmd.prefersComposer) onPrefillCommand("${cmd.command} ")
                                else onRunCommand(cmd.command)
                            },
                            onRunNow = { onRunCommand(cmd.command) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PiCommandRow(
    index: Int,
    count: Int,
    cmd: PiCommand,
    onTap: () -> Unit,
    onRunNow: () -> Unit,
) {
    val badge = when (cmd.kind) {
        "prompt" -> "Prompt"
        "skill" -> "Skill"
        else -> null
    }
    GroupItem(
        index = index,
        count = count,
        onClick = onTap,
        headline = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    cmd.command,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (badge != null) SmallPill(badge)
            }
        },
        supporting = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                cmd.description?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                cmd.argumentHint?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        trailing = {
            if (cmd.prefersComposer) {
                IconButton(onClick = onRunNow) {
                    Icon(Sym.Send, "Run ${cmd.command} now", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun PiSessionTab(
    state: PiEffectiveState,
    config: PiConfig?,
    loading: Boolean,
    onRenameSession: () -> Unit,
    onCompactWithInstructions: () -> Unit,
    onRunCommand: (String) -> Unit,
    onOpenTerminalCommand: (String) -> Unit,
    onOpenSessionInNewTab: (PiSessionSummary) -> Unit,
) {
    val stats = config?.sessionStats
    val recent = config?.recentSessions.orEmpty()

    Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
        // Session summary & token stats card
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            state.sessionName ?: "Unnamed session",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val sub = listOfNotNull(
                            stats?.sessionId?.take(8)?.let { "ID $it" },
                            state.contextUsage?.let { "Context $it" },
                        ).joinToString(" · ")
                        if (sub.isNotEmpty()) {
                            Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    IconButton(onClick = onRenameSession) {
                        Icon(Sym.Edit, "Rename session")
                    }
                }

                if (stats != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatTile(
                            label = "Messages",
                            value = "${stats.totalMessages}",
                            detail = "${stats.userMessages}u · ${stats.assistantMessages}a · ${stats.toolCalls} tools",
                            modifier = Modifier.weight(1f),
                        )
                        StatTile(
                            label = "Tokens",
                            value = PiSessionStats.formatTokens(stats.totalTokens),
                            detail = "↑${PiSessionStats.formatTokens(stats.inputTokens + stats.cacheReadTokens + stats.cacheWriteTokens)} ↓${PiSessionStats.formatTokens(stats.outputTokens)}",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatTile(
                            label = "Cache hit",
                            value = stats.cacheHitPercent?.let { "%.1f%%".format(it) } ?: "—",
                            detail = if (stats.cacheReadTokens > 0) "${PiSessionStats.formatTokens(stats.cacheReadTokens)} cached" else "No cache hits yet",
                            modifier = Modifier.weight(1f),
                        )
                        StatTile(
                            label = "Cost",
                            value = if (stats.costUsd > 0.0) "$%.3f".format(stats.costUsd) else "$0.000",
                            detail = if (stats.compactions > 0) "${stats.compactions} compactions" else "No compactions",
                            modifier = Modifier.weight(1f),
                        )
                    }
                } else if (loading) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.Center) {
                        LoadingIndicator(Modifier.size(24.dp))
                    }
                } else {
                    Text(
                        "Stats appear once a message is recorded in this session.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        SectionHeader("Actions")
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SessionActionChip("Compact", Sym.ClearAll) { onCompactWithInstructions() }
            SessionActionChip("Copy last", Sym.ContentCopy) { onRunCommand("/copy") }
            SessionActionChip("Clone", Sym.Add) { onRunCommand("/clone") }
            SessionActionChip("Export HTML", Sym.Download) { onRunCommand("/export") }
            SessionActionChip("Share", Sym.Share) { onRunCommand("/share") }
            SessionActionChip("Tree", Sym.AccountTree) { onOpenTerminalCommand("/tree") }
            SessionActionChip("Fork", Sym.SubdirectoryArrowRight) { onOpenTerminalCommand("/fork") }
            SessionActionChip("Full /session", Sym.Terminal) { onOpenTerminalCommand("/session") }
        }

        SectionHeader("Recent sessions in this folder")
        if (recent.isEmpty()) {
            Text(
                "No saved sessions found for this folder yet.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
        } else {
            recent.forEachIndexed { idx, sess ->
                val detail = buildList {
                    if (sess.messageCount > 0) add(plural(sess.messageCount, "msg"))
                    sess.model?.substringAfterLast('/')?.let { add(it) }
                    if (sess.updatedAtMs > 0L) add(relativeTime(sess.updatedAtMs))
                }.joinToString(" · ")
                GroupItem(
                    index = idx,
                    count = recent.size,
                    selected = sess.isCurrent,
                    onClick = if (sess.isCurrent) null else ({ onOpenSessionInNewTab(sess) }),
                    headline = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                sess.displayTitle,
                                fontWeight = if (sess.isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (sess.isCurrent) SmallPill("Current")
                        }
                    },
                    supporting = {
                        Column {
                            if (sess.name != null && sess.preview != null) {
                                Text(sess.preview, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (detail.isNotEmpty()) {
                                Text(detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    },
                    trailing = {
                        if (!sess.isCurrent) {
                            Icon(Sym.OpenInNew, "Open session in new tab", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                    },
                )
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = { onOpenTerminalCommand("/resume") }) {
                Icon(Sym.Terminal, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Open /resume in terminal")
            }
        }
    }
}

@Composable
private fun StatTile(label: String, value: String, detail: String, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SessionActionChip(label: String, icon: ImageVector, onClick: () -> Unit) {
    AssistChip(
        onClick = onClick,
        label = { Text(label) },
        leadingIcon = { Icon(icon, null, Modifier.size(AssistChipDefaults.IconSize)) },
        shape = CircleShape,
        border = null,
        colors = AssistChipDefaults.assistChipColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            leadingIconContentColor = MaterialTheme.colorScheme.primary,
        ),
    )
}

private fun relativeTime(epochMs: Long): String {
    val diffSec = ((System.currentTimeMillis() - epochMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60 -> "just now"
        diffSec < 3600 -> "${diffSec / 60}m ago"
        diffSec < 86_400 -> "${diffSec / 3600}h ago"
        else -> "${diffSec / 86_400}d ago"
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun PiSettingsTab(
    config: PiConfig?,
    loading: Boolean,
    saving: Boolean,
    error: String?,
    working: Boolean,
    needsReload: Boolean,
    onRefresh: () -> Unit,
    onUpdateSettings: (JsonObject) -> Unit,
    onReloadPi: () -> Unit,
    onRenameSession: () -> Unit,
    onCompactWithInstructions: () -> Unit,
    onOpenTerminal: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
        if (needsReload) {
            PiReloadBanner(working = working, saving = saving, onReloadPi = onReloadPi)
        }

        if (config == null) {
            if (loading) {
                Column(
                    Modifier.fillMaxWidth().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LoadingIndicator()
                    Text("Loading Pi settings…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            error ?: "Could not load Pi settings from rex-sidecar.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = onRefresh) { Text("Retry") }
                            FilledTonalButton(onClick = onOpenTerminal) { Text("Open /settings in terminal") }
                        }
                    }
                }
            }
        } else {
            val s: PiSettings = config.settings
            fun patchBool(key: String, value: Boolean) = onUpdateSettings(buildJsonObject { put(key, value) })
            fun patchStr(key: String, value: String) = onUpdateSettings(buildJsonObject { put(key, value) })

            if (error != null) {
                Text(
                    error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }

            SectionHeader("Behavior", Modifier.padding(top = 8.dp))
            PiToggleRow(
                index = 0, count = 5,
                title = "Auto-compact",
                subtitle = "Automatically compact context when it gets large",
                checked = s.autoCompact,
                enabled = !saving,
                onCheckedChange = { patchBool("auto_compact", it) },
            )
            PiToggleRow(
                index = 1, count = 5,
                title = "Hide thinking blocks",
                subtitle = "Hide reasoning blocks in Pi's terminal output",
                checked = s.hideThinkingBlock,
                enabled = !saving,
                onCheckedChange = { patchBool("hide_thinking_block", it) },
            )
            PiChoiceRow(
                index = 2, count = 5,
                title = "Steering mode",
                subtitle = "How messages sent while streaming are delivered",
                selected = s.steeringMode,
                options = listOf("one-at-a-time", "all"),
                enabled = !saving,
                onSelect = { patchStr("steering_mode", it) },
            )
            PiChoiceRow(
                index = 3, count = 5,
                title = "Follow-up mode",
                subtitle = "How queued follow-up messages are delivered",
                selected = s.followUpMode,
                options = listOf("one-at-a-time", "all"),
                enabled = !saving,
                onSelect = { patchStr("follow_up_mode", it) },
            )
            PiChoiceRow(
                index = 4, count = 5,
                title = "Cache warming",
                subtitle = "Keep prompt caches warm during or between runs",
                selected = s.cacheWarming,
                options = listOf("off", "streaming", "idle"),
                enabled = !saving,
                onSelect = { patchStr("cache_warming", it) },
            )

            SectionHeader("Network & images")
            PiChoiceRow(
                index = 0, count = 3,
                title = "Transport",
                subtitle = "Preferred transport for providers that support multiple",
                selected = s.transport,
                options = listOf("auto", "sse", "websocket", "websocket-cached"),
                enabled = !saving,
                onSelect = { patchStr("transport", it) },
            )
            PiToggleRow(
                index = 1, count = 3,
                title = "Auto-resize images",
                subtitle = "Resize large images to 2000×2000 max",
                checked = s.autoResizeImages,
                enabled = !saving,
                onCheckedChange = { patchBool("auto_resize_images", it) },
            )
            PiToggleRow(
                index = 2, count = 3,
                title = "Block images",
                subtitle = "Prevent images from being sent to providers",
                checked = s.blockImages,
                enabled = !saving,
                onCheckedChange = { patchBool("block_images", it) },
            )

            SectionHeader("Workspace & TUI")
            PiToggleRow(
                index = 0, count = 6,
                title = "Skill commands",
                subtitle = "Register skills as /skill:name commands",
                checked = s.enableSkillCommands,
                enabled = !saving,
                onCheckedChange = { patchBool("enable_skill_commands", it) },
            )
            PiChoiceRow(
                index = 1, count = 6,
                title = "Default project trust",
                subtitle = "Fallback when no saved project trust decision exists",
                selected = s.defaultProjectTrust,
                options = listOf("ask", "always", "never"),
                enabled = !saving,
                onSelect = { patchStr("default_project_trust", it) },
            )
            PiChoiceRow(
                index = 2, count = 6,
                title = "Double-escape action",
                subtitle = "Action when pressing Esc twice with an empty editor",
                selected = s.doubleEscapeAction,
                options = listOf("tree", "fork", "none"),
                enabled = !saving,
                onSelect = { patchStr("double_escape_action", it) },
            )
            PiChoiceRow(
                index = 3, count = 6,
                title = "Tree filter mode",
                subtitle = "Default filter when opening /tree",
                selected = s.treeFilterMode,
                options = listOf("default", "no-tools", "user-only", "labeled-only", "all"),
                enabled = !saving,
                onSelect = { patchStr("tree_filter_mode", it) },
            )
            PiToggleRow(
                index = 4, count = 6,
                title = "Terminal progress",
                subtitle = "Show OSC 9;4 progress indicators in the tab bar",
                checked = s.showTerminalProgress,
                enabled = !saving,
                onCheckedChange = { patchBool("show_terminal_progress", it) },
            )
            PiChoiceRow(
                index = 5, count = 6,
                title = "Quiet startup",
                subtitle = "Reduce verbose startup output",
                selected = s.quietStartup,
                options = listOf("false", "header", "true"),
                enabled = !saving,
                onSelect = { patchStr("quiet_startup", it) },
            )
        }

        SectionHeader("More")
        GroupItem(
            index = 0, count = 3,
            onClick = onRenameSession,
            leading = { Icon(Sym.Edit, null) },
            headline = { Text("Rename session") },
            supporting = { Text(config?.sessionName?.let { "Current: $it" } ?: "Set a display name (/name)") },
        )
        GroupItem(
            index = 1, count = 3,
            onClick = onCompactWithInstructions,
            leading = { Icon(Sym.ClearAll, null) },
            headline = { Text("Compact context") },
            supporting = { Text("Run /compact with optional focus instructions") },
        )
        GroupItem(
            index = 2, count = 3,
            onClick = onOpenTerminal,
            leading = { Icon(Sym.Terminal, null) },
            headline = { Text("Open full /settings in terminal") },
            supporting = { Text("Themes, padding, and advanced toggles") },
        )
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun PiToggleRow(
    index: Int,
    count: Int,
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    GroupItem(
        index = index,
        count = count,
        onClick = if (enabled) ({ onCheckedChange(!checked) }) else null,
        headline = { Text(title) },
        supporting = { Text(subtitle, style = MaterialTheme.typography.bodySmall) },
        trailing = { Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PiChoiceRow(
    index: Int,
    count: Int,
    title: String,
    subtitle: String,
    selected: String,
    options: List<String>,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    Surface(
        shape = groupShape(index, count),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 1.dp),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                options.forEach { opt ->
                    FilterChip(
                        selected = opt == selected,
                        enabled = enabled,
                        onClick = { if (opt != selected) onSelect(opt) },
                        label = { Text(opt) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SmallPill(text: String) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.tertiaryContainer,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

/** Dialog for Pi's `/name <name>` command. */
@Composable
fun PiRenameSessionDialog(
    currentName: String?,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember(currentName) { mutableStateOf(currentName.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename Pi session") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(120) },
                label = { Text("Session name") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    val trimmed = name.trim()
                    if (trimmed.isNotEmpty()) onConfirm(trimmed)
                }),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val trimmed = name.trim()
                    if (trimmed.isNotEmpty()) onConfirm(trimmed)
                },
                enabled = name.trim().isNotEmpty(),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Dialog for Pi's `/compact [instructions]` command. */
@Composable
fun PiCompactDialog(
    onConfirm: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var instructions by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Compact context") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Summarize earlier conversation history to free up context window.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = instructions,
                    onValueChange = { instructions = it.take(400) },
                    label = { Text("Focus instructions (optional)") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(instructions.trim().ifEmpty { null }) }) {
                Text("Compact")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Build a JSON patch clearing a single model's per-model thinking override. */
fun clearModelThinkingPatch(modelKey: String): JsonObject = buildJsonObject {
    put("model_thinking_levels", buildJsonObject { put(modelKey, JsonNull) })
}
