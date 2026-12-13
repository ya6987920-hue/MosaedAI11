package com.mosaed.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mosaed.app.autoreply.LicenseManager
import com.mosaed.app.data.IncomingIntents
import com.mosaed.app.data.IncomingMessage
import com.mosaed.app.ui.AutoReplyScreen
import com.mosaed.app.ui.ChatScreen
import com.mosaed.app.ui.ChatViewModel
import com.mosaed.app.ui.LicenseGateScreen
import com.mosaed.app.ui.SettingsScreen
import com.mosaed.app.ui.SuggestScreen

enum class Screen { CHAT, SUGGEST, SETTINGS, AUTO_REPLY }

class MainActivity : ComponentActivity() {
    private val incoming = mutableStateOf<IncomingMessage?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) incoming.value = parseIncoming(intent)
        setContent {
            val dark = isSystemInDarkTheme()
            val ctx = LocalContext.current
            val colors = when {
                Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(ctx)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(ctx)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(colorScheme = colors) {
                    var licensed by remember { mutableStateOf(LicenseManager.isActivated(ctx)) }
                    if (!licensed) {
                        LicenseGateScreen(onUnlocked = { licensed = true })
                    } else {
                    val vm: ChatViewModel = viewModel()
                    var screen by rememberSaveable { mutableStateOf(Screen.CHAT) }
                    val msg = incoming.value
                    LaunchedEffect(msg) {
                        if (msg != null) {
                            vm.receiveIncoming(msg)
                            screen = Screen.SUGGEST
                            incoming.value = null
                        }
                    }
                    when (screen) {
                        Screen.CHAT -> ChatScreen(
                            vm,
                            onOpenSettings = { screen = Screen.SETTINGS },
                            onOpenSuggest = { screen = Screen.SUGGEST },
                        )
                        Screen.SUGGEST -> SuggestScreen(vm, onBack = { screen = Screen.CHAT })
                        Screen.SETTINGS -> SettingsScreen(
                            vm,
                            onBack = { screen = Screen.CHAT },
                            onOpenAutoReply = { screen = Screen.AUTO_REPLY },
                        )
                        Screen.AUTO_REPLY -> AutoReplyScreen(onBack = { screen = Screen.SETTINGS })
                    }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parseIncoming(intent)?.let { incoming.value = it }
    }

    // referrer بيعطي اسم حزمة التطبيق يلي شارك النص (إذا النظام سمح) — للعرض فقط
    private fun parseIncoming(intent: Intent?): IncomingMessage? =
        IncomingIntents.parse(intent, referrer?.host)
}
