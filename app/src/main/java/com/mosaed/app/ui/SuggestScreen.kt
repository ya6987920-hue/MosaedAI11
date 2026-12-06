package com.mosaed.app.ui

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.mosaed.app.data.Suggestion

/**
 * صياغة رد على رسالة وصلتك بـ SoulChill أو أي تطبيق.
 * الإرسال دايماً يدوي: نسخ، أو «مشاركة» وإنت بتختار التطبيق وبتضغط إرسال بنفسك.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SuggestScreen(vm: ChatViewModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var showExtra by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("صياغة رد") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "رجوع") }
                },
                actions = { TextButton(onClick = vm::clearSuggest) { Text("مسح") } },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 720.dp).fillMaxWidth().imePadding()
                    .verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "حدد الرسالة بـ SoulChill وختار «صياغة رد»، أو شاركها لـ «مساعدي»، أو انسخها والصقها هون.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                vm.incomingSource?.let { src ->
                    AssistChip(
                        onClick = {},
                        label = { Text("وصلت عن طريق: ${src.source.label}" + (src.fromPackage?.let { " • $it" } ?: "")) },
                    )
                }
                OutlinedTextField(
                    value = vm.incoming,
                    onValueChange = { vm.incoming = it.take(4000) },
                    label = { Text("الرسالة يلي وصلتك") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val text = clipboard.getText()?.text
                        if (text.isNullOrBlank()) Toast.makeText(context, "الحافظة فاضية", Toast.LENGTH_SHORT).show()
                        else vm.pasteIncoming(text)
                    }) { Text("لصق") }
                    TextButton(onClick = { showExtra = !showExtra }) {
                        Text(if (showExtra) "إخفاء التفاصيل" else "زيد هدف أو سياق")
                    }
                }
                if (showExtra) {
                    OutlinedTextField(
                        value = vm.goal,
                        onValueChange = { vm.goal = it.take(500) },
                        label = { Text("شو بدك توصل؟") },
                        placeholder = { Text("مثلاً: اعتذر بلطف، أو وافق وحدد موعد") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = vm.suggestContext,
                        onValueChange = { vm.suggestContext = it.take(2000) },
                        label = { Text("سياق المحادثة قبل (اختياري)") },
                        placeholder = { Text("مثلاً: هاد صاحبي، وكنا متفقين نطلع الخميس") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
                    )
                }
                if (vm.suggestLoading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    OutlinedButton(onClick = vm::cancelSuggest, modifier = Modifier.fillMaxWidth()) { Text("إلغاء") }
                } else {
                    Button(
                        onClick = vm::suggest,
                        enabled = vm.incoming.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (vm.suggestions.isEmpty()) "اقترح ردود" else "اقترح ردود جديدة") }
                }

                vm.suggestError?.let { ErrorCard(it, onRetry = vm::suggest) }

                vm.suggestions.forEach { s -> SuggestionCard(s, onCopy = {
                    clipboard.setText(AnnotatedString(s.text))
                    Toast.makeText(context, "انسخ ✓ روح الصقه وابعته", Toast.LENGTH_SHORT).show()
                }, onShare = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, s.text)
                    context.startActivity(Intent.createChooser(send, "ابعت الرد عن طريق"))
                }) }
            }
        }
    }
}

@Composable
private fun SuggestionCard(s: Suggestion, onCopy: () -> Unit, onShare: () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (s.tone.isNotBlank()) {
                Text(s.tone, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            Text(s.text, style = MaterialTheme.typography.bodyLarge)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onShare) { Text("مشاركة") }
                FilledTonalButton(onClick = onCopy) { Text("نسخ") }
            }
        }
    }
}
