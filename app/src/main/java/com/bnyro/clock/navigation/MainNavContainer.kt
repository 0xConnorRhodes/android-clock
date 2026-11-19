package com.bnyro.clock.navigation

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.compose.rememberNavController
import com.bnyro.clock.navigation.NotificationRouting.Target
import com.bnyro.clock.presentation.screens.settings.model.SettingsModel

@Composable
fun MainNavContainer(
    settingsModel: SettingsModel, initialTab: HomeRoutes,
    startDestination: String,
    routedTarget: NotificationRouting.Target? = null
) {
    val navController = rememberNavController()
    AppNavHost(
        navController,
        settingsModel,
        initialTab = initialTab,
        startDestination = startDestination,
        routedTarget = routedTarget,
        modifier = Modifier.fillMaxSize()
    )
}
