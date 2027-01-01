package com.chatvault.app

import android.app.Application
import com.chatvault.app.data.ChatVaultDatabase
import com.chatvault.app.data.ChatVaultRepository
import com.chatvault.app.util.CrashLogger

class ChatVaultApp : Application() {
    val database: ChatVaultDatabase by lazy { ChatVaultDatabase.getInstance(this) }
    val repository: ChatVaultRepository by lazy { ChatVaultRepository(database) }

    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
    }
}
