package com.mosaed.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mosaed.app.data.ChatMessage

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(vm: ChatViewModel, onOpenSettings: () -> Unit, onOpenSuggest: () -> Unit) {
    val messages by vm.messages.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val canRetry by vm.canRetry.collectAsStateWithLifecycle()
    var input by rememberSaveable { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    // نلحق آخر الرد أثناء الكتابة، بس إذا المستخدم أصلاً تحت (ما منشدّه إذا عم يقرأ فوق)
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            last == null || last.index >= info.totalItemsCount - 1
        }
    }
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }
    val lastLen = messages.lastOrNull()?.text?.length ?: 0
    LaunchedEffect(lastLen) {
        if (messages.isNotEmpty() && atBottom) listState.scrollToItem(messages.size - 1, Int.MAX_VALUE)
    }

    if (confirmClear) {
        ConfirmClearDialog(onConfirm = { vm.clearChat(); confirmClear = false }, onDismiss = { confirmClear = false })
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("مساعدي") },
                actions = {
                    Switch(checked = settings.enabled, onCheckedChange = { vm.setEnabled(it) })
                    IconButton(onClick = onOpenSuggest) { Icon(Icons.Filled.Edit, "صياغة رد") }
                    IconButton(onClick = { confirmClear = true }, enabled = messages.isNotEmpty()) {
                        Icon(Icons.Filled.Delete, "مسح المحادثة")
                    }
                    IconButton(onClick = onOpenSettings) { Icon(Icons.Filled.Settings, "الإعدادات") }
                },
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Row(
                    Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text(if (settings.enabled) "اكتب رسالتك..." else "المساعد موقّف") },
                        enabled = settings.enabled,
                        maxLines = 5,
                        shape = RoundedCornerShape(24.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    if (loading) {
                        FilledTonalIconButton(onClick = vm::stop) { Icon(Icons.Filled.Close, "إيقاف الرد") }
                    } else {
                        FilledIconButton(
                            onClick = { if (vm.send(input)) input = "" },
                            enabled = settings.enabled && input.isNotBlank(),
                        ) { Icon(Icons.AutoMirrored.Filled.Send, "إرسال") }
                    }
                }
            }
        },
    ) { padding ->
        BoxWithConstraints(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            // على التابلت والشاشات العريضة: عمود بالنص بعرض مريح للقراءة
            val bubbleMax = minOf(maxWidth * 0.8f, 560.dp)
            Column(Modifier.widthIn(max = 840.dp).fillMaxSize()) {
                if (messages.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text(
                            "أهلين! احكيلي شو بدك 👋\n\nوإذا وصلتك رسالة بأي تطبيق وبدك ترد عليها، اضغط ✏️ فوق، أو حدد النص وختار «صياغة رد».",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(messages, key = { it.id }) { MessageBubble(it, bubbleMax) }
                    }
                }
                error?.let { ErrorCard(it, onRetry = if (canRetry) vm::retry else null) }
            }
        }
    }
}

@Composable
private fun MessageBubble(m: ChatMessage, maxWidth: Dp) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (m.fromUser) Arrangement.Start else Arrangement.End,
    ) {
        Surface(
            shape = RoundedCornerShape(
                topStart = 18.dp, topEnd = 18.dp,
                bottomStart = if (m.fromUser) 4.dp else 18.dp,
                bottomEnd = if (m.fromUser) 18.dp else 4.dp,
            ),
            color = if (m.fromUser) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.widthIn(max = maxWidth),
        ) {
            if (m.pending && m.text.isEmpty()) {
                TypingDots()
            } else {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    // ضغطة مطوّلة لتحديد ونسخ النص
                    SelectionContainer { Text(m.text, style = MaterialTheme.typography.bodyLarge) }
                    if (m.failed) {
                        Text(
                            "⚠️ الرد ما كمل",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}
