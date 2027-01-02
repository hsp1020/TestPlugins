/*
 * Narrow provider chooser adapter based on CloudStream f2ffe6a HomeScreen.SelectAPIDialog
 * (GPL-3.0). The stock view model still owns query/filter/pin/selection actions.
 */
package com.hsp1020.homecompose

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import androidx.compose.ui.window.DialogProperties
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.ui.home.HomeScreen.FilterSelection
import com.lagradost.cloudstream3.ui.settings.SettingsFragmentScreen
import com.lagradost.cloudstream3.ui.settings.extensions.ExtensionsScreen.contentTypes
import com.lagradost.cloudstream4.compose.FocusIconButton
import com.lagradost.cloudstream4.compose.rounded
import com.lagradost.cloudstream4.generated.resources.Res
import com.lagradost.cloudstream4.generated.resources.no_results_found
import com.lagradost.cloudstream4.viewmodels.HomeAction
import com.lagradost.cloudstream4.viewmodels.ImmutableAPI
import com.lagradost.cloudstream4.viewmodels.SelectAPIDialog
import com.mihon.material.padding
import com.mihon.presentation.secondaryItemAlpha

/** Owner-provided, lowered Compose callback crossing only host/Kotlin types. */
object ProviderDialog {
    fun renderer(rank: (String) -> Int?, save: (List<String>) -> Unit): Any {
        val callback: HomeProviderDialogRenderer = { dialog, selected, action ->
            BridgeProviderDialog(dialog, selected, action, rank, save)
        }
        return callback
    }
}

/** Keep stock pin priority and matching order while allowing custom ordering
 * within each visible pin group. Synthetic/non-provider entries never move. */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
@Composable
internal fun BridgeProviderDialog(
    dialog: SelectAPIDialog,
    selectedAPIName: String?,
    onAction: (HomeAction) -> Unit,
    rank: (String) -> Int?,
    save: (List<String>) -> Unit,
) {
    val defaultFocusRequester = remember { FocusRequester() }
    val defaultHorizontalFocusRequester = remember { FocusRequester() }
    val textState = rememberTextFieldState()
    val query = textState.text.toString()
    // Existing query/filter/pin logic is native: only the blank query list
    // receives ordering controls. Keep native matching order while searching.
    LaunchedEffect(query) { onAction(HomeAction.SearchApi(query)) }
    val native = dialog.data.sorted.mapNotNull { dialog.data[it] }
    val rankByName = native.associate { it.name to rank(it.name) }
    fun groupOf(rows: List<ImmutableAPI>, pinned: Boolean) = rows.filter {
        it.isPinned == pinned && rankByName[it.name] != null
    }
    val initial = if (query.isNotBlank()) native else {
        val result = native.toMutableList()
        for (pinned in listOf(true, false)) {
            val positions = native.indices.filter { native[it].isPinned == pinned && rankByName[native[it].name] != null }
            val ordered = positions.map(native::get).sortedWith(
                compareBy<ImmutableAPI> { rankByName[it.name] ?: Int.MAX_VALUE }.thenBy { it.name.lowercase() }
            )
            positions.forEachIndexed { index, position -> result[position] = ordered[index] }
        }
        result
    }
    var rows by remember(native, query) { mutableStateOf(initial) }
    // Stock chooser has two header items. Use the displayed (custom-ranked)
    // rows rather than the stock sort order, and only initialize the scroll.
    val selectedIndex = rows.indexOfFirst { it.name == selectedAPIName }
    val selectedUuid = rows.getOrNull(selectedIndex)?.uuid
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = if (selectedIndex >= 0) selectedIndex + 2 else 0
    )
    // A filtered-out or scrolled-off lazy item has no attached FocusRequester.
    // Preserve normal focus restoration instead of requesting a missing node.
    val selectedVisible by remember(listState, selectedUuid) {
        derivedStateOf {
            selectedUuid != null && listState.layoutInfo.visibleItemsInfo.any { it.key == selectedUuid }
        }
    }
    fun move(api: ImmutableAPI, destination: Int, persist: Boolean) {
        if (query.isNotBlank()) return
        val group = groupOf(rows, api.isPinned)
        val from = group.indexOfFirst { it.uuid == api.uuid }
        if (from < 0 || group.isEmpty()) return
        val to = destination.coerceIn(0, group.lastIndex)
        if (from == to) return
        val changed = group.toMutableList().apply { add(to, removeAt(from)) }
        val positions = rows.indices.filter { rows[it].isPinned == api.isPinned && rankByName[rows[it].name] != null }
        rows = rows.toMutableList().also { result ->
            positions.forEachIndexed { index, position -> result[position] = changed[index] }
        }
        if (persist) save(changed.map { it.name })
    }

    val context = LocalContext.current
    fun drawable(name: String) = context.resources.getIdentifier(name, "drawable", context.packageName)
    fun stringId(name: String) = context.resources.getIdentifier(name, "string", context.packageName)

    AlertDialog(
        containerColor = MaterialTheme.colorScheme.background,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        onDismissRequest = { onAction(HomeAction.DismissDialog) },
        confirmButton = {},
        dismissButton = {},
        text = {
            LazyColumn(
                state = listState,
                modifier = Modifier.focusRestorer(
                    if (selectedVisible) defaultFocusRequester else FocusRequester.Default
                ),
            ) {
                item(key = null, contentType = null) {
                    SettingsFragmentScreen.SettingsSearch(textState)
                    Spacer(Modifier.height(MaterialTheme.padding.small))
                }
                item(key = null, contentType = null) {
                    LazyRow(
                        // Filters have an independent focus group and fallback.
                        modifier = Modifier.fillMaxWidth().focusGroup().focusRestorer(
                            if (contentTypes.any { (_, types) -> types.any(dialog.data.state::containsType) })
                                defaultHorizontalFocusRequester else FocusRequester.Default
                        ),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                        contentPadding = PaddingValues(horizontal = MaterialTheme.padding.small)
                    ) {
                        var first = true
                        for ((text, types) in contentTypes) {
                            if (types.none(dialog.data.state::containsType)) continue
                            val mod = if (first) Modifier.focusRequester(defaultHorizontalFocusRequester).also { first = false } else Modifier
                            item(key = text, contentType = null) {
                                FilterSelection(modifier = mod, filter = dialog.filter.tvTypes,
                                    text = text, types = types, onAction = onAction)
                            }
                        }
                    }
                    Spacer(Modifier.height(MaterialTheme.padding.small))
                }
                if (rows.isEmpty()) {
                    item(key = "no results found", contentType = null) {
                        Text(
                            text = org.jetbrains.compose.resources.stringResource(Res.string.no_results_found),
                            modifier = Modifier.secondaryItemAlpha().fillMaxWidth().padding(20.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                items(rows, key = { it.uuid }) { api ->
                    val isSelected = selectedAPIName == api.name
                    val (rowFocusRequester, button1FocusRequester, button2FocusRequester) = remember { FocusRequester.createRefs() }
                    val backgroundFocusRequester = if (api.uuid == selectedUuid) defaultFocusRequester else rowFocusRequester
                    val interactionSource = remember { MutableInteractionSource() }
                    var dragged by remember { mutableStateOf(false) }
                    var dragOffset by remember { mutableFloatStateOf(0f) }
                    // The lifted row follows the pointer directly. Once released,
                    // settle its remaining displacement without changing its order.
                    LaunchedEffect(dragged) {
                        if (!dragged && dragOffset != 0f) {
                            Animatable(dragOffset).animateTo(0f, spring(stiffness = 400f)) {
                                dragOffset = value
                            }
                            dragOffset = 0f
                        }
                    }
                    val lifted by remember { derivedStateOf { dragged || dragOffset != 0f } }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                            .animateItem(
                                fadeInSpec = null,
                                placementSpec = if (lifted) null else spring(
                                    stiffness = 400f, visibilityThreshold = IntOffset(1, 1)
                                ),
                                fadeOutSpec = null
                            )
                            .zIndex(if (lifted) 1f else 0f)
                            .graphicsLayer { translationY = dragOffset }
                            .rounded()
                            .then(if (lifted) Modifier.background(MaterialTheme.colorScheme.background) else Modifier)
                            .indication(interactionSource = interactionSource, indication = ripple())
                    ) {
                        val group = groupOf(rows, api.isPinned)
                        val position = group.indexOfFirst { it.uuid == api.uuid }
                        if (query.isBlank() && position >= 0) {
                            val currentGroup by rememberUpdatedState(group)
                            val currentPosition by rememberUpdatedState(position)
                            val currentMove by rememberUpdatedState<(Int, Boolean) -> Unit> { to, persist -> move(api, to, persist) }
                            val currentSave by rememberUpdatedState<() -> Unit> { save(groupOf(rows, api.isPinned).map { it.name }) }
                            val fallbackStep = with(LocalDensity.current) { 48.dp.toPx() }
                            // Native row height may vary with the theme/font. Use its
                            // actual measured LazyColumn item size for each gesture.
                            val rowStep = listState.layoutInfo.visibleItemsInfo
                                .firstOrNull { it.key == api.uuid }?.size?.toFloat()
                                ?.takeIf { it > 0f } ?: fallbackStep
                            val currentStep by rememberUpdatedState(rowStep)
                            // Focusable stock-styled button, drag on touch and D-pad movement on TV.
                            FocusIconButton(
                                transparent = true,
                                onClick = {},
                                modifier = Modifier
                                    .onPreviewKeyEvent { event ->
                                        val step = when (event.key) {
                                            Key.DirectionUp -> -1
                                            Key.DirectionDown -> 1
                                            else -> 0
                                        }
                                        val target = position + step
                                        if (event.type != KeyEventType.KeyDown || step == 0 || target !in group.indices) false
                                        else { currentMove(target, true); true }
                                    }
                                    .pointerInput(api.uuid) {
                                        var distance = 0f
                                        var changed = false
                                        var dragPosition = -1
                                        detectVerticalDragGestures(
                                            onDragStart = {
                                                distance = dragOffset
                                                changed = false
                                                dragPosition = currentPosition
                                                dragged = true
                                            },
                                            onDragCancel = {
                                                // Preserve a completed drag step even if Android cancels touch.
                                                if (changed) currentSave()
                                                dragged = false
                                            },
                                            onDragEnd = { if (changed) currentSave(); dragged = false },
                                        ) { change, delta ->
                                            change.consume()
                                            distance += delta
                                            while (kotlin.math.abs(distance) >= currentStep) {
                                                val step = if (distance > 0) 1 else -1
                                                val target = dragPosition + step
                                                if (target !in currentGroup.indices) {
                                                    distance = 0f
                                                    break
                                                }
                                                currentMove(target, false)
                                                dragPosition = target
                                                changed = true
                                                distance -= step * currentStep
                                            }
                                            dragOffset = distance
                                        }
                                    }
                            ) {
                                Text("≡", style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onBackground)
                            }
                            val ordinal = rows.filter { rankByName[it.name] != null }
                                .indexOfFirst { it.uuid == api.uuid }
                            val groupStart = ordinal - position
                            ProviderPositionField(ordinal + 1, enabled = !dragged) { target ->
                                currentMove(target - 1 - groupStart, true)
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f, fill = true)
                                .focusRequester(backgroundFocusRequester)
                                .focusProperties { end = button1FocusRequester }
                                .combinedClickable(
                                    indication = null,
                                    interactionSource = interactionSource,
                                    onClick = {
                                        onAction(HomeAction.SelectApi(if (isSelected) "None" else api.name))
                                        onAction(HomeAction.DismissDialog)
                                    },
                                    onLongClick = {
                                        onAction(if (api.isPinned) HomeAction.RemovePin(api.name) else HomeAction.AddPin(api.name))
                                    },
                                )
                                .rounded(),
                        ) {
                            val check = drawable("ic_baseline_check_24")
                            if (isSelected && check != 0) {
                                Icon(painter = painterResource(check), contentDescription = null,
                                    modifier = Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onBackground)
                            } else Spacer(Modifier.size(24.dp))
                            Text(api.name, style = MaterialTheme.typography.bodyLarge,
                                color = if (isSelected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(MaterialTheme.padding.medium))
                        }

                        val settings = (api.sourcePlugin?.let { PluginManager.plugins[it] } as? Plugin)?.openSettings
                        val tune = drawable("tune")
                        if (settings != null && tune != 0) {
                            FocusIconButton(
                                transparent = true,
                                onClick = { settings(context) },
                                modifier = Modifier.focusRequester(button1FocusRequester).focusProperties {
                                    start = backgroundFocusRequester
                                    end = button2FocusRequester
                                },
                            ) {
                                val title = stringId("title_settings")
                                Icon(painter = painterResource(tune),
                                    contentDescription = if (title != 0) stringResource(title) else "Settings")
                            }
                        }
                        val keep = drawable("keep")
                        if (api.isPinned && keep != 0) {
                            FocusIconButton(
                                transparent = true,
                                onClick = { onAction(HomeAction.RemovePin(api.name)) },
                                modifier = if (settings == null) {
                                    Modifier.focusRequester(button1FocusRequester).focusProperties {
                                        start = backgroundFocusRequester; end = button2FocusRequester
                                    }
                                } else {
                                    Modifier.focusRequester(button2FocusRequester).focusProperties { start = button1FocusRequester }
                                },
                            ) {
                                val fav = stringId("favorite")
                                Icon(painter = painterResource(keep),
                                    contentDescription = if (fav != 0) stringResource(fav) else "Favorite")
                            }
                        }
                    }
                }
            }
        },
        title = {},
    )
}

@Composable
private fun ProviderPositionField(position: Int, enabled: Boolean, commit: (Int) -> Unit) {
    val focus = LocalFocusManager.current
    var text by remember(position) { mutableStateOf(position.toString()) }
    var wasFocused by remember { mutableStateOf(false) }
    val action by rememberUpdatedState(commit)
    fun apply() {
        val value = text.toIntOrNull()
        text = position.toString()
        if (value != null && value != position) action(value)
    }
    BasicTextField(
        value = text,
        onValueChange = { if (it.length <= 5 && it.all(Char::isDigit)) text = it },
        enabled = enabled,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.onBackground),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { apply(); focus.clearFocus(force = false) }),
        modifier = Modifier.width(36.dp).onFocusChanged { state ->
            if (!state.isFocused && wasFocused) apply()
            wasFocused = state.isFocused
        },
    )
}
