package dev.webasto.app

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

// Klima: placeholder until the climate controller is ported.
@Composable
fun ClimateScreen(state: LazyListState) = ScreenList(state) {
    item {
        WebastoCard {
            CardTitle(stringResource(R.string.climate_title))
            MutedText(stringResource(R.string.climate_placeholder))
        }
    }
}
