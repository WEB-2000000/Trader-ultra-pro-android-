package com.sovereign.protocol.ui

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sovereign.protocol.R
import com.sovereign.protocol.ui.components.ApiSettingsDialog
import com.sovereign.protocol.ui.components.ControlsTab
import com.sovereign.protocol.ui.components.ExecutionsTab
import com.sovereign.protocol.ui.components.MatrixTab
import com.sovereign.protocol.ui.components.OverviewTab
import com.sovereign.protocol.ui.components.StatusPill
import com.sovereign.protocol.ui.theme.SovereignColors

private data class NavTabSpec(
    val titleRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SovereignTerminalScreen(
    viewModel: MainViewModel,
) {
    val snapshot by viewModel.snapshotFlow.collectAsStateWithLifecycle()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showApiDialog by remember { mutableStateOf(false) }

    val tabs = remember {
        listOf(
            NavTabSpec(R.string.tab_overview, Icons.Filled.Dashboard, Icons.Outlined.Dashboard, "nav_tab_overview"),
            NavTabSpec(R.string.tab_matrix, Icons.Filled.GridView, Icons.Outlined.GridView, "nav_tab_matrix"),
            NavTabSpec(R.string.tab_executions, Icons.AutoMirrored.Filled.ReceiptLong, Icons.AutoMirrored.Outlined.ReceiptLong, "nav_tab_executions"),
            NavTabSpec(R.string.tab_controls, Icons.Filled.Tune, Icons.Outlined.Tune, "nav_tab_controls"),
        )
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 840.dp

        Scaffold(
            containerColor = SovereignColors.BgCanvas,
            contentWindowInsets = WindowInsets.navigationBars,
            topBar = {
                TopAppBar(
                    modifier = Modifier.statusBarsPadding(),
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = SovereignColors.BgSurface,
                        titleContentColor = SovereignColors.TextPrimary,
                    ),
                    title = {
                        Column {
                            Text(
                                text = stringResource(R.string.app_name),
                                style = MaterialTheme.typography.headlineMedium,
                                color = SovereignColors.TextPrimary,
                            )
                            Text(
                                text = stringResource(R.string.subtitle_halal_spot),
                                style = MaterialTheme.typography.bodySmall,
                                color = SovereignColors.Cyan,
                            )
                        }
                    },
                    actions = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(end = 4.dp),
                        ) {
                            StatusPill(
                                text = stringResource(if (snapshot.paperTrading) R.string.mode_paper else R.string.mode_live),
                                textColor = if (snapshot.paperTrading) SovereignColors.Cyan else SovereignColors.Emerald,
                                bgColor = if (snapshot.paperTrading) SovereignColors.CyanDim else SovereignColors.EmeraldDim,
                            )
                            Icon(
                                imageVector = if (snapshot.connected) Icons.Outlined.Wifi else Icons.Outlined.WifiOff,
                                contentDescription = stringResource(R.string.cd_connection_status),
                                tint = if (snapshot.connected) SovereignColors.Emerald else SovereignColors.Amber,
                                modifier = Modifier.size(18.dp),
                            )
                            IconButton(
                                onClick = { showApiDialog = true },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("top_bar_api_settings_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Settings,
                                    contentDescription = stringResource(R.string.cd_settings_icon),
                                    tint = SovereignColors.TextSecondary,
                                )
                            }
                        }
                    },
                )
            },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(
                        containerColor = SovereignColors.BgSurface,
                        windowInsets = WindowInsets.navigationBars,
                    ) {
                        tabs.forEachIndexed { idx, tab ->
                            val selected = selectedTab == idx
                            NavigationBarItem(
                                selected = selected,
                                onClick = { selectedTab = idx },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.titleRes),
                                    )
                                },
                                label = { Text(stringResource(tab.titleRes), style = MaterialTheme.typography.bodySmall) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = SovereignColors.Emerald,
                                    selectedTextColor = SovereignColors.Emerald,
                                    indicatorColor = SovereignColors.EmeraldDim,
                                    unselectedIconColor = SovereignColors.TextSecondary,
                                    unselectedTextColor = SovereignColors.TextSecondary,
                                ),
                                modifier = Modifier.testTag(tab.testTag),
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = SovereignColors.BgSurface,
                        modifier = Modifier.fillMaxHeight(),
                    ) {
                        tabs.forEachIndexed { idx, tab ->
                            val selected = selectedTab == idx
                            NavigationRailItem(
                                selected = selected,
                                onClick = { selectedTab = idx },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.titleRes),
                                    )
                                },
                                label = { Text(stringResource(tab.titleRes), style = MaterialTheme.typography.bodySmall) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = SovereignColors.Emerald,
                                    selectedTextColor = SovereignColors.Emerald,
                                    indicatorColor = SovereignColors.EmeraldDim,
                                    unselectedIconColor = SovereignColors.TextSecondary,
                                    unselectedTextColor = SovereignColors.TextSecondary,
                                ),
                                modifier = Modifier.testTag(tab.testTag),
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    val contentModifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 1100.dp)
                    Crossfade(
                        targetState = selectedTab,
                        label = "tab_crossfade",
                        modifier = contentModifier,
                    ) { tabIdx ->
                        when (tabIdx) {
                            0 -> OverviewTab(snapshot = snapshot, modifier = Modifier.fillMaxSize())
                            1 -> MatrixTab(snapshot = snapshot, modifier = Modifier.fillMaxSize())
                            2 -> ExecutionsTab(snapshot = snapshot, modifier = Modifier.fillMaxSize())
                            else -> ControlsTab(
                                snapshot = snapshot,
                                onToggleHalt = viewModel::setHalted,
                                onToggleForceTrade = viewModel::setForceTradeMode,
                                onRecalibrateBrain = viewModel::recalibrateBrain,
                                onClearQuarantines = viewModel::clearAllQuarantines,
                                onResetCapital = viewModel::resetCapital,
                                onResetCircuitBreaker = viewModel::resetCircuitBreaker,
                                onEmergencyFlatten = viewModel::emergencyFlatten,
                                onOpenApiSettings = { showApiDialog = true },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showApiDialog) {
        ApiSettingsDialog(
            initialConfig = viewModel.getCurrentApiConfig(),
            onDismiss = { showApiDialog = false },
            onApply = { cfg -> viewModel.applyApiCredentials(cfg) },
        )
    }
}
