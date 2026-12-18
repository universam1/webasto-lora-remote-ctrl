package dev.webasto.app

import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.VerticalDivider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import webasto.protocol.Trip

enum class AppTab(@StringRes val label: Int, val icon: ImageVector) {
    Overview(R.string.tab_overview, WebastoIcons.Home),
    Climate(R.string.tab_climate, WebastoIcons.Climate),
    Trips(R.string.tab_trips, WebastoIcons.Route),
    History(R.string.tab_history, WebastoIcons.Chart),
    Settings(R.string.tab_settings, WebastoIcons.Gear),
}

/** Landscape: the tabs move into a rail at the start edge and the title is left out, so the height goes to the content. */
@Composable
fun isLandscape(): Boolean {
    val c = LocalConfiguration.current
    return c.screenWidthDp > c.screenHeightDp
}

// Shell: title, the active tab and the tab bar (bottom in portrait, a rail at the start edge in landscape). The tab is
// plain state, no navigation library. The draft of the settings lives in AppViewModel, so a rotation keeps it.
@Composable
fun AppScreen(
    setup: SetupState,
    visit: VisitEntity?,
    trips: List<Trip>,
    onSaveKey: (String) -> Unit,
    onPermissions: () -> Unit,
    onAssociate: () -> Unit,
    onExport: (List<Trip>) -> Unit,
    draft: SettingsDraft,
    onSaveForwarding: (ForwardingForm, Boolean) -> Unit,
    onSendNow: () -> Unit,
    theme: ThemeChoice = ThemeChoice.System,
    onTheme: (ThemeChoice) -> Unit = {},
) {
    val fmt = remember { TripFormat() }
    var tab by rememberSaveable { mutableStateOf(AppTab.Overview) }
    val lists = AppTab.entries.associateWith { rememberLazyListState() }

    WebastoTheme(theme) {
        val landscape = isLandscape()
        val content: @Composable () -> Unit = {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                val wide = landscape && tab in wideTabs
                Column(Modifier.widthIn(max = if (wide) WebastoDims.wideContentWidth else WebastoDims.contentWidth).fillMaxSize()) {
                    // A detail page of Einstellungen has its own top bar with the back arrow.
                    val detail = tab == AppTab.Settings && SettingsController.of(LocalContext.current).nav.page != SettingsPage.Home
                    if (!detail && !landscape) Text(
                        stringResource(R.string.shell_title), style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(start = WebastoDims.screenPadding, end = WebastoDims.screenPadding, top = 10.dp, bottom = 4.dp),
                    )
                    val list = lists.getValue(tab)
                    when (tab) {
                        AppTab.Overview -> OverviewScreen(visit, fmt, list)
                        AppTab.Climate -> ClimateScreen(list)
                        AppTab.Trips -> TripsScreen(trips, fmt, onExport, list)
                        AppTab.History -> HistoryScreen(list)
                        AppTab.Settings -> SettingsScreen(
                            setup, draft, onSaveKey, onPermissions, onAssociate, onSaveForwarding, onSendNow, theme, onTheme, list,
                        )
                    }
                }
            }
        }
        if (landscape) {
            Row(Modifier.fillMaxSize().background(WebastoColors.current.bg)) {
                TabRail(tab) { tab = it }
                Box(Modifier.weight(1f).fillMaxHeight().windowInsetsPadding(contentInsetsLandscape)) { content() }
            }
        } else {
            Scaffold(
                containerColor = WebastoColors.current.bg,
                contentWindowInsets = WindowInsets.statusBars,
                bottomBar = { TabBar(tab) { tab = it } },
            ) { pad ->
                Box(Modifier.padding(pad).fillMaxSize()) { content() }
            }
        }
    }
}

// Tabs whose content uses two columns in landscape (Übersicht, Klima) or profits from the width (Verlauf).
private val wideTabs = setOf(AppTab.Overview, AppTab.Climate, AppTab.History)

// The rail takes the start edge with its insets; the content keeps clear of the other bars and the cutout.
private val contentInsetsLandscape: WindowInsets
    @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.End + WindowInsetsSides.Bottom)

// Tab rail (landscape): card color, border at the end, accent bar at the start of the active tab.
@Composable
private fun TabRail(current: AppTab, onSelect: (AppTab) -> Unit) {
    val c = WebastoColors.current
    val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Start + WindowInsetsSides.Vertical)
    Row(Modifier.fillMaxHeight().background(c.card).windowInsetsPadding(insets)) {
        Column(
            Modifier.width(WebastoDims.railWidth).fillMaxHeight().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.Center,
        ) {
            for (t in AppTab.entries) RailItem(t, t == current) { onSelect(t) }
        }
        VerticalDivider(color = c.border)
    }
}

@Composable
private fun RailItem(tab: AppTab, selected: Boolean, onClick: () -> Unit) {
    val c = WebastoColors.current
    val color = if (selected) c.accent else c.muted
    val bar by animateFloatAsState(if (selected) 1f else 0f, label = "railBar")
    Box(
        Modifier.fillMaxWidth().heightIn(min = WebastoDims.railItemHeight).selectable(selected, role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier.width(3.dp).fillMaxHeight(.6f).graphicsLayer { scaleY = bar }
                .background(c.accent, RoundedCornerShape(topEnd = 3.dp, bottomEnd = 3.dp)),
        )
        Column(
            Modifier.fillMaxWidth().heightIn(min = WebastoDims.railItemHeight).padding(horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(tab.icon, contentDescription = null, tint = color)
            Text(stringResource(tab.label), color = color, style = WebastoType.tab, maxLines = 1)
        }
    }
}

// Tab bar: card color, border on top, accent bar above the active tab.
@Composable
private fun TabBar(current: AppTab, onSelect: (AppTab) -> Unit) {
    val c = WebastoColors.current
    Column(Modifier.fillMaxWidth().background(c.card).navigationBarsPadding()) {
        HorizontalDivider(color = c.border)
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Row(Modifier.widthIn(max = WebastoDims.contentWidth).fillMaxWidth()) {
                for (t in AppTab.entries) TabItem(t, t == current, Modifier.weight(1f)) { onSelect(t) }
            }
        }
    }
}

@Composable
private fun TabItem(tab: AppTab, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = WebastoColors.current
    val color = if (selected) c.accent else c.muted
    val bar by animateFloatAsState(if (selected) 1f else 0f, label = "tabBar")
    Box(modifier.heightIn(min = WebastoDims.tabHeight).selectable(selected, role = Role.Tab, onClick = onClick), contentAlignment = Alignment.TopCenter) {
        Box(
            Modifier.fillMaxWidth(.4f).height(3.dp).graphicsLayer { scaleX = bar }
                .background(c.accent, RoundedCornerShape(bottomStart = 3.dp, bottomEnd = 3.dp)),
        )
        Column(
            Modifier.fillMaxWidth().heightIn(min = WebastoDims.tabHeight),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(tab.icon, contentDescription = null, tint = color)
            Text(stringResource(tab.label), color = color, style = WebastoType.tab, maxLines = 1)
        }
    }
}
