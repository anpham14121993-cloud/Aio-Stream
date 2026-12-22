package com.nuvio.tv.ui.screens.account

import androidx.compose.runtime.Composable

@Composable
fun AuthQrSignInScreen(
    onBackPress: () -> Unit,
    onContinue: () -> Unit = {}
) {
    AccountCodeGateScreen(
        onExitApp = onBackPress,
        onAuthenticated = onContinue
    )
}
