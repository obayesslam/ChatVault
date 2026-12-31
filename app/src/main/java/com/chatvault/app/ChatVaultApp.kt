package com.chatvault.app

import android.app.Application
import com.chatvault.app.data.ChatVaultDatabase
import com.chatvault.app.data.ChatVaultRepository

class ChatVaultApp : Application() {
    val database: ChatVaultDatabase by lazy { ChatVaultDatabase.getInstance(this) }
    val repository: ChatVaultRepository by lazy { ChatVaultRepository(database) }
}
