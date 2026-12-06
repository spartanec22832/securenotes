package com.sfedu.securenotes.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.sfedu.securenotes.R
import com.sfedu.securenotes.ui.theme.SecureNotesTheme

private const val HOME_ROUTE = "home"
private const val DEMO_ROUTE = "navigation-demo"

@Composable
internal fun SecureNotesApp() {
    val navController = rememberNavController()

    SecureNotesTheme {
        Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
            NavHost(
                navController = navController,
                startDestination = HOME_ROUTE,
                modifier = Modifier
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
            ) {
                composable(HOME_ROUTE) {
                    HomeScreen(onOpenDemo = {
                        navController.navigate(DEMO_ROUTE) {
                            launchSingleTop = true
                        }
                    })
                }
                composable(DEMO_ROUTE) {
                    NavigationDemoScreen(onBack = {
                        navController.popBackStack(HOME_ROUTE, inclusive = false)
                    })
                }
            }
        }
    }
}

@Composable
private fun HomeScreen(onOpenDemo: () -> Unit) {
    NavigationPlaceholder(
        title = stringResource(R.string.app_name),
        actionLabel = stringResource(R.string.open_navigation_demo),
        onAction = onOpenDemo
    )
}

@Composable
private fun NavigationDemoScreen(onBack: () -> Unit) {
    NavigationPlaceholder(
        title = stringResource(R.string.navigation_demo_title),
        actionLabel = stringResource(R.string.navigation_demo_back),
        onAction = onBack
    )
}

@Composable
private fun NavigationPlaceholder(title: String, actionLabel: String, onAction: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { heading() }
        )
        Button(onClick = onAction) {
            Text(actionLabel)
        }
    }
}
