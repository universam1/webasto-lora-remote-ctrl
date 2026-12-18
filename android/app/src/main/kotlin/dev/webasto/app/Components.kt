package dev.webasto.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Building blocks of the app look: card, primary button, plain button and ghost button.

@Composable
fun WebastoCard(modifier: Modifier = Modifier, spacing: Dp = 8.dp, content: @Composable ColumnScope.() -> Unit) {
    val c = WebastoColors.current
    val shape = RoundedCornerShape(WebastoDims.cardRadius)
    Column(
        modifier
            .fillMaxWidth()
            .shadow(c.cardElevation, shape, ambientColor = c.shadow.copy(alpha = .3f), spotColor = c.shadow.copy(alpha = .3f))
            .background(c.card, shape)
            .border(1.dp, c.border, shape)
            .padding(WebastoDims.cardPadding),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

@Composable
fun CardTitle(text: String) = Text(text, style = MaterialTheme.typography.titleMedium)

@Composable
fun MutedText(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, color = WebastoColors.current.muted, style = MaterialTheme.typography.bodyMedium)

private val buttonShape = RoundedCornerShape(WebastoDims.buttonRadius)
private val buttonSize = Modifier.heightIn(min = WebastoDims.buttonHeight)

@Composable
fun PrimaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val c = WebastoColors.current
    Button(
        onClick, buttonSize.then(modifier), enabled, buttonShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = c.accent, contentColor = c.accentText,
            disabledContainerColor = c.accent.copy(alpha = .45f), disabledContentColor = c.accentText.copy(alpha = .45f),
        ),
    ) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

@Composable
fun SecondaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val c = WebastoColors.current
    OutlinedButton(
        onClick, buttonSize.then(modifier), enabled, buttonShape,
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = c.card, contentColor = c.text, disabledContainerColor = c.card, disabledContentColor = c.text.copy(alpha = .45f),
        ),
        border = BorderStroke(1.dp, c.border),
    ) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

@Composable
fun GhostButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val c = WebastoColors.current
    TextButton(
        onClick, buttonSize.then(modifier), enabled, buttonShape,
        colors = ButtonDefaults.textButtonColors(contentColor = c.accent, disabledContentColor = c.accent.copy(alpha = .45f)),
    ) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

/** Switch in the app colors: accent track when on, border track and the knob color when off. */
@Composable
fun webastoSwitchColors() = WebastoColors.current.let { c ->
    SwitchDefaults.colors(
        checkedThumbColor = c.knob, checkedTrackColor = c.accent, checkedBorderColor = Color.Transparent,
        uncheckedThumbColor = c.knob, uncheckedTrackColor = c.border, uncheckedBorderColor = Color.Transparent,
    )
}

/** Scrolling column of a tab: 16 dp around, 12 dp between the cards, at most 720 dp wide (the parent centers it). */
/** Landscape: the two groups side by side; portrait: one below the other. */
@Composable
fun AdaptiveColumns(first: @Composable ColumnScope.() -> Unit, second: @Composable ColumnScope.() -> Unit) {
    val col = Arrangement.spacedBy(WebastoDims.gap)
    if (isLandscape()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(WebastoDims.gap)) {
            Column(Modifier.weight(1f), verticalArrangement = col, content = first)
            Column(Modifier.weight(1f), verticalArrangement = col, content = second)
        }
    } else {
        Column(Modifier.fillMaxWidth(), verticalArrangement = col) { first(); second() }
    }
}

@Composable
fun ScreenList(state: LazyListState, content: LazyListScope.() -> Unit) = LazyColumn(
    Modifier.fillMaxSize(),
    state = state,
    contentPadding = PaddingValues(start = WebastoDims.screenPadding, end = WebastoDims.screenPadding, top = 8.dp, bottom = WebastoDims.screenPadding),
    verticalArrangement = Arrangement.spacedBy(WebastoDims.gap),
    content = content,
)
