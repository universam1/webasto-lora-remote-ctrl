package dev.webasto.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

// Building blocks of the tab Einstellungen: grouped list, detail page, choice controls.

// The keyboard covers the tab bar, so the page gives up only the part of the keyboard above it.
private val keyboardOverTabBar: WindowInsets
    @Composable get() = WindowInsets.ime.exclude(WindowInsets.navigationBars).exclude(WindowInsets(bottom = WebastoDims.tabHeight + 1.dp))

private val rowHeight = 56.dp
private val rowPadding = 16.dp

class GroupScope {
    internal val rows = mutableListOf<@Composable () -> Unit>()
    fun row(content: @Composable () -> Unit) { rows += content }
}

/** One rounded container with its rows below a small title; the rows are divided by an inset line. */
@Composable
fun SettingsGroup(title: String?, content: GroupScope.() -> Unit) {
    val c = WebastoColors.current
    val shape = RoundedCornerShape(WebastoDims.cardRadius)
    val rows = GroupScope().apply(content).rows
    if (rows.isEmpty()) return
    Column {
        if (title != null) Text(
            title, Modifier.padding(start = rowPadding, bottom = 6.dp), color = c.muted, style = MaterialTheme.typography.labelMedium,
        )
        Column(
            Modifier.fillMaxWidth()
                .shadow(c.cardElevation, shape, ambientColor = c.shadow.copy(alpha = .3f), spotColor = c.shadow.copy(alpha = .3f))
                .background(c.card, shape)
                .border(1.dp, c.border, shape)
                .clip(shape),
        ) {
            rows.forEachIndexed { i, r ->
                if (i > 0) HorizontalDivider(Modifier.padding(start = rowPadding + 22.dp + rowPadding), color = c.border)
                r()
            }
        }
    }
}

/** A row that opens a page: leading icon, title, one line summary, chevron. */
@Composable
fun SettingsRow(icon: ImageVector, title: String, summary: String?, summaryColor: Color = Color.Unspecified, onClick: () -> Unit) {
    val c = WebastoColors.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = rowHeight).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = rowPadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(rowPadding),
    ) {
        Icon(icon, contentDescription = null, tint = c.accent)
        RowText(title, summary, summaryColor, Modifier.weight(1f))
        Icon(WebastoIcons.Chevron, contentDescription = null, tint = c.muted)
    }
}

/** A row that is a pure toggle: the switch sits inline and the whole row switches it. */
@Composable
fun SettingsSwitchRow(icon: ImageVector, title: String, summary: String?, checked: Boolean, onChecked: (Boolean) -> Unit) {
    val c = WebastoColors.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = rowHeight).toggleable(checked, role = Role.Switch, onValueChange = onChecked)
            .padding(horizontal = rowPadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(rowPadding),
    ) {
        Icon(icon, contentDescription = null, tint = c.accent)
        RowText(title, summary, Color.Unspecified, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, colors = webastoSwitchColors())
    }
}

/** A row without a destination that holds a control, e.g. the choice of the unit. */
@Composable
fun SettingsControlRow(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().padding(rowPadding), verticalArrangement = Arrangement.spacedBy(8.dp), content = content,
)

@Composable
private fun RowText(title: String, summary: String?, summaryColor: Color, modifier: Modifier) {
    val c = WebastoColors.current
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = c.text)
        if (summary != null) Text(
            summary, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (summaryColor == Color.Unspecified) c.muted else summaryColor,
        )
    }
}

/** A detail page: top bar with the back arrow and the title, then the scrolling content. Only this page is composed. */
@Composable
fun SettingsDetail(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack, Modifier.size(WebastoDims.buttonHeight)) {
                Icon(WebastoIcons.Back, contentDescription = stringResource(R.string.settings_back), tint = WebastoColors.current.text)
            }
            Text(title, Modifier.padding(end = 12.dp), style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(keyboardOverTabBar).verticalScroll(rememberScrollState())
                .padding(PaddingValues(start = WebastoDims.screenPadding, end = WebastoDims.screenPadding, top = 8.dp, bottom = WebastoDims.screenPadding)),
            verticalArrangement = Arrangement.spacedBy(WebastoDims.gap),
            content = content,
        )
    }
}

/** A card of a detail page whose body folds away; the header is one touch target. */
@Composable
fun CollapsibleSection(title: String, expanded: Boolean, onToggle: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    WebastoCard(spacing = 8.dp) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = WebastoDims.buttonHeight).clickable(role = Role.Button, onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Icon(
                WebastoIcons.Expand, contentDescription = stringResource(if (expanded) R.string.settings_collapse else R.string.settings_expand),
                Modifier.rotate(if (expanded) 180f else 0f), tint = WebastoColors.current.muted,
            )
        }
        if (expanded) content()
    }
}

/** 2 to 4 options on one line. Nothing is selected when [selected] is null. */
@Composable
fun <T> SegmentedChoice(options: List<Pair<T, String>>, selected: T?, modifier: Modifier = Modifier, enabled: Boolean = true, onSelect: (T) -> Unit) {
    val c = WebastoColors.current
    val off = .45f
    val colors = SegmentedButtonDefaults.colors(
        activeContainerColor = c.accent, activeContentColor = c.accentText, activeBorderColor = c.accent,
        inactiveContainerColor = c.card, inactiveContentColor = c.text, inactiveBorderColor = c.border,
        disabledActiveContainerColor = c.accent.copy(alpha = off), disabledActiveContentColor = c.accentText.copy(alpha = off),
        disabledActiveBorderColor = c.accent.copy(alpha = off),
        disabledInactiveContainerColor = c.card, disabledInactiveContentColor = c.text.copy(alpha = off), disabledInactiveBorderColor = c.border,
    )
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth()) {
        options.forEachIndexed { i, (value, label) ->
            SegmentedButton(
                selected = value == selected, onClick = { onSelect(value) }, enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(i, options.size), colors = colors, icon = {},
                modifier = Modifier.heightIn(min = WebastoDims.buttonHeight),
            ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium) }
        }
    }
}

/** Dialog with a radio list for a longer choice; picking an entry applies it and closes the dialog. */
@Composable
fun <T> PickerDialog(title: String, options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, onDismiss: () -> Unit) {
    val c = WebastoColors.current
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = c.card, titleContentColor = c.text, textContentColor = c.text,
        title = { Text(title) },
        text = {
            Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                for ((value, label) in options) RadioRow(value == selected, label) { onSelect(value); onDismiss() }
            }
        },
        confirmButton = { GhostButton(stringResource(R.string.settings_cancel), onClick = onDismiss) },
    )
}

/** Fold state of a section: open at first when it has [content], always open while [force] holds (a field in error). */
@Composable
fun rememberFold(content: Boolean, force: Boolean): Pair<Boolean, () -> Unit> {
    var user by remember { mutableStateOf<Boolean?>(null) }
    val expanded = force || (user ?: content)
    return expanded to { user = !expanded }
}
