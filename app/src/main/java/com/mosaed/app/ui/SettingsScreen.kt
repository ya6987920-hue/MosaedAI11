package com.mosaed.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mosaed.app.autoreply.LicenseManager
import com.mosaed.app.data.DEFAULT_PERSONA
import com.mosaed.app.data.PERSONA_PRESETS
import com.mosaed.app.data.ReplyStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: ChatViewModel, onBack: () -> Unit, onOpenAutoReply: () -> Unit = {}) {
    BackHandler(onBack = onBack)
    val settings by vm.settings.collectAsStateWithLifecycle()
    val messages by vm.messages.collectAsStateWithLifecycle()
    var persona by rememberSaveable(settings.persona) { mutableStateOf(settings.persona) }
    var confirmClear by remember { mutableStateOf(false) }
    var showOwnerPin by remember { mutableStateOf(false) }
    var showOwnerGen by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }

    if (confirmClear) {
        ConfirmClearDialog(onConfirm = { vm.clearChat(); confirmClear = false }, onDismiss = { confirmClear = false })
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("الإعدادات") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "رجوع") }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).imePadding().widthIn(max = 720.dp)
                .verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("تشغيل المساعد", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked = settings.enabled, onCheckedChange = { vm.setEnabled(it) })
            }
            HorizontalDivider()

            Text("طول الرد", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ReplyStyle.entries.forEach { style ->
                    FilterChip(
                        selected = settings.style == style,
                        onClick = { vm.setStyle(style) },
                        label = { Text(style.label) },
                    )
                }
            }
            HorizontalDivider()

            Text("شخصية المساعد وأسلوبه", style = MaterialTheme.typography.titleMedium)
            Text(
                "اختار شخصية جاهزة وعدّل عليها، أو اكتب يلي بدك ياه. اضغط «حفظ» بعدها.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PERSONA_PRESETS.forEach { (name, text) ->
                    FilterChip(
                        selected = persona == text,
                        onClick = { persona = text; saved = false },
                        label = { Text(name) },
                    )
                }
            }
            OutlinedTextField(
                value = persona,
                onValueChange = { persona = it.take(2000); saved = false },
                modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { vm.setPersona(persona); saved = true }) { Text("حفظ") }
                OutlinedButton(onClick = { persona = DEFAULT_PERSONA; vm.setPersona(DEFAULT_PERSONA); saved = true }) {
                    Text("رجّع الافتراضي")
                }
                if (saved) Text("انحفظ ✓", color = MaterialTheme.colorScheme.primary)
            }
            HorizontalDivider()

            Text("الرد التلقائي على الإشعارات", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = onOpenAutoReply, modifier = Modifier.fillMaxWidth()) {
                Text("إعدادات الرد التلقائي (SoulChill وغيره)")
            }
            HorizontalDivider()

            Text("الخصوصية", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = { confirmClear = true }, enabled = messages.isNotEmpty()) {
                Text("مسح سجل المحادثة")
            }
            Text(
                "المحادثة محفوظة مؤقتاً بس (حتى ما تضيع إذا النظام سكّر التطبيق بالخلفية)، " +
                "وبتنمسح بزر المسح أو لما تسكّر التطبيق من قائمة التطبيقات الأخيرة. " +
                "ما في أي قراءة لرسائل تطبيقات تانية؛ إنت بتختار شو تلصق أو تشارك. " +
                "الرسائل بتنبعت لسيرفرك ومنه لمزوّد الذكاء الصنعي لتوليد الرد فقط.",
                style = MaterialTheme.typography.bodySmall,
            )
            HorizontalDivider()
            val ctx = androidx.compose.ui.platform.LocalContext.current
            Text("الترخيص: ${LicenseManager.expiryLabel(ctx)}", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { showOwnerPin = true }, modifier = Modifier.fillMaxWidth()) {
                Text("إدارة أكواد التفعيل (للمالك)")
            }
        }
    }
    if (showOwnerPin) {
        OwnerPinDialog(
            onDismiss = { showOwnerPin = false },
            onVerified = { showOwnerPin = false; showOwnerGen = true },
        )
    }
    if (showOwnerGen) {
        OwnerGeneratorDialog(onDismiss = { showOwnerGen = false })
    }
}
