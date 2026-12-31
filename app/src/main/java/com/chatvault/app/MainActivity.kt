package com.chatvault.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.chatvault.app.ui.navigation.ChatVaultNavHost
import com.chatvault.app.ui.theme.ChatVaultTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val repository = (application as ChatVaultApp).repository
        setContent {
            ChatVaultTheme {
                ChatVaultNavHost(repository = repository)
            }
        }
    }
}
