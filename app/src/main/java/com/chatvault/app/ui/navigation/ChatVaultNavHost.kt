package com.chatvault.app.ui.navigation

import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.chatvault.app.data.ChatVaultRepository
import com.chatvault.app.ui.screens.HomeScreen
import com.chatvault.app.ui.screens.SessionScreen
import com.chatvault.app.ui.screens.SetupScreen

@Composable
fun ChatVaultNavHost(repository: ChatVaultRepository) {
    val navController = rememberNavController()

    NavHost(
        navController = navController,
        startDestination = "home"
    ) {
        composable("home") {
            HomeScreen(
                repository = repository,
                onOpenSession = { sessionId -> navController.navigate("session/$sessionId") },
                onOpenSetup = { navController.navigate("setup") }
            )
        }
        composable(
            route = "session/{sessionId}",
            arguments = listOf(navArgument("sessionId") { type = NavType.LongType })
        ) { backStackEntry ->
            val sessionId = backStackEntry.arguments?.getLong("sessionId") ?: return@composable
            SessionScreen(
                sessionId = sessionId,
                repository = repository,
                onBack = { navController.popBackStack() }
            )
        }
        composable("setup") {
            SetupScreen(onBack = { navController.popBackStack() })
        }
    }
}
