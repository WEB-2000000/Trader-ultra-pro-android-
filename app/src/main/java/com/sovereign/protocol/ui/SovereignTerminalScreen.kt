package com.sovereign.protocol.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sovereign.protocol.R
import com.sovereign.protocol.ui.components.ApiSettingsDialog
import com.sovereign.protocol.ui.components.ControlsTab
import com.sovereign.protocol.ui.components.ExecutionsTab
import com.sovereign.protocol.ui.components.FloatingNavBar
import com.sovereign.protocol.ui.components.FloatingNavItemSpec
import com.sovereign.protocol.ui.components.MatrixTab
import com.sovereign.protocol.ui.components.OverviewTab
import com.sovereign.protocol.ui.components.StatusPill
import com.sovereign.protocol.ui.theme.InterFamily
import com.sovereign.protocol.ui.theme.PlayfairDisplayFamily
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

    val navItems = tabs.map {
        FloatingNavItemSpec(
            title = stringResource(it.titleRes),
            selectedIcon = it.selectedIcon,
            unselectedIcon = it.unselectedIcon,
            testTag = it.testTag,
        )
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(SovereignColors.BgBase),
    ) {
        val useRail = maxWidth >= 840.dp

        // Ambient deep emerald & radial glow backdrop
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        SovereignColors.BgBase,
                        SovereignColors.BgDeep,
                        SovereignColors.BgBase,
                    ),
                ),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        SovereignColors.RadialGlow.copy(alpha = 0.16f),
                        SovereignColors.RadialGlow.copy(alpha = 0.06f),
                        Color.Transparent,
                    ),
                    center = Offset(size.width * 0.5f, size.height * 0.18f),
                    radius = size.width * 0.85f,
                ),
                center = Offset(size.width * 0.5f, size.height * 0.18f),
                radius = size.width * 0.85f,
            )
        }

        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                TopAppBar(
                    modifier = Modifier.statusBarsPadding(),
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        scrolledContainerColor = SovereignColors.BgDeep.copy(alpha = 0.90f),
                        titleContentColor = SovereignColors.Champagne,
                    ),
                    title = {
                        Column {
                            Text(
                                text = stringResource(R.string.app_name),
                                fontFamily = PlayfairDisplayFamily,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 22.sp,
                                color = SovereignColors.Champagne,
                                style = TextStyle(textDirection = TextDirection.Ltr),
                            )
                            Text(
                                text = stringResource(R.string.subtitle_halal_spot),
                                fontFamily = InterFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.sp,
                                color = SovereignColors.Emerald,
                                style = TextStyle(textDirection = TextDirection.Ltr),
                            )
                        }
                    },
                    actions = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(end = 6.dp),
                        ) {
                            StatusPill(
                                text = stringResource(if (snapshot.paperTrading) R.string.mode_paper else R.string.mode_live),
                                textColor = SovereignColors.Emerald,
                                pulsingDot = snapshot.connected,
                            )
                            Icon(
                                imageVector = if (snapshot.connected) Icons.Outlined.Wifi else Icons.Outlined.WifiOff,
                                contentDescription = stringResource(R.string.cd_connection_status),
                                tint = if (snapshot.connected) SovereignColors.Emerald else SovereignColors.Warning,
                                modifier = Modifier.size(19.dp),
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
                                    tint = SovereignColors.GoldSoft,
                                )
                            }
                        }
                    },
                )
            },
            bottomBar = {
                if (!useRail) {
                    FloatingNavBar(
                        items = navItems,
                        selectedIndex = selectedTab,
                        onSelect = { selectedTab = it },
                    )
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
                        containerColor = SovereignColors.BgDeep.copy(alpha = 0.85f),
                        modifier = Modifier
                            .fillMaxHeight()
                            .border(0.5.dp, SovereignColors.BorderSubtle),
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
                                label = {
                                    Text(
                                        text = stringResource(tab.titleRes),
                                        fontFamily = InterFamily,
                                        fontSize = 11.sp,
                                    )
                                },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = SovereignColors.NavActiveIcon,
                                    selectedTextColor = SovereignColors.Emerald,
                                    indicatorColor = SovereignColors.Emerald,
                                    unselectedIconColor = SovereignColors.TextMuted,
                                    unselectedTextColor = SovereignColors.TextMuted,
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
                    AnimatedContent(
                        targetState = selectedTab,
                        transitionSpec = {
                            val forward = targetState >= initialState
                            val slideOffset = { fullWidth: Int -> if (forward) fullWidth / 18 else -fullWidth / 18 }
                            val exitOffset = { fullWidth: Int -> if (forward) -fullWidth / 18 else fullWidth / 18 }
                            (fadeIn(tween(200)) + slideInHorizontally(tween(200), slideOffset)) togetherWith
                                (fadeOut(tween(160)) + slideOutHorizontally(tween(160), exitOffset))
                        },
                        label = "tab_slide_fade",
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
                                onToggleShadowMode = viewModel::setShadowModeEnabled,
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
