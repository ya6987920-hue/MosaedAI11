package com.mosaed.app.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.mosaed.app.autoreply.AutoReplyDecider
import com.mosaed.app.autoreply.AutoReplyStore
import com.mosaed.app.autoreply.InAppAutoReplyAccessibilityService
import com.mosaed.app.autoreply.SOULCHILL_PKG
import com.mosaed.app.autoreply.SOULCHILL_SUPPORT_EMAIL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AppEntry(val pkg: String, val label: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AutoReplyScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val store = remember { AutoReplyStore(ctx) }
    var cfg by remember { mutableStateOf(store.config()) }
    var hasAccess by remember { mutableStateOf(false) }
    var hasAccessibility by remember { mutableStateOf(false) }
    var canNotify by remember { mutableStateOf(true) }
    var seen by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    var logs by remember { mutableStateOf(emptyList<String>()) }
    var text by rememberSaveable { mutableStateOf(cfg.text) }
    var query by rememberSaveable { mutableStateOf("") }
    var label by rememberSaveable { mutableStateOf(cfg.label) }

    LifecycleResumeEffect(Unit) {
        hasAccess = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
        hasAccessibility = isAccessibilityEnabled(ctx)
        canNotify = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        seen = store.seenApps(); logs = store.logs(); cfg = store.config()
        onPauseOrDispose { }
    }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { canNotify = it }
    val apps by produceState(initialValue = emptyList<AppEntry>()) {
        value = withContext(Dispatchers.IO) { loadLauncherApps(ctx) }
    }
    val shown = remember(apps, query, cfg.targets) {
        apps.filter { query.isBlank() || it.label.contains(query, true) || it.pkg.contains(query, true) }
            .sortedWith(
                compareByDescending<AppEntry> { it.pkg in cfg.targets }
                    .thenByDescending { it.label.contains("soul", true) || it.pkg.contains("soul", true) }
                    .thenBy { it.label.lowercase() }
            )
    }
    fun update(block: () -> Unit) { block(); cfg = store.config() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("الرد التلقائي") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "رجوع") } },
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("١) الرد التلقائي جوا SoulChill مباشرة", style = MaterialTheme.typography.titleSmall)
                        if (!hasAccessibility) {
                            Text(
                                "فعّل «مساعدي - الرد جوا SoulChill» من إمكانية الوصول ليرد عالناس جوا الدردشة لحالو فوراً.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Button(onClick = { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                                Text("افتح إمكانية الوصول للتفعيل")
                            }
                            Text(
                                "ملاحظة لسامسونج/أندرويد 13+: إذا طلع الخيار مقفول، افتح معلومات التطبيق > ⋮ > «السماح بالإعدادات المقيدة».",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        } else {
                            Text("✓ الرد جوا SoulChill مفعّل وجاهز", color = MaterialTheme.colorScheme.primary)
                        }

                        HorizontalDivider()

                        if (!hasAccess) {
                            Text("٢) إذن الإشعارات (للرد عند وصول إشعار)", style = MaterialTheme.typography.titleSmall)
                            OutlinedButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) {
                                Text("افتح إعدادات الوصول للإشعارات")
                            }
                            TextButton(onClick = {
                                ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
                            }) { Text("معلومات التطبيق") }
                        } else {
                            Text("✓ إذن الوصول للإشعارات مفعّل", color = MaterialTheme.colorScheme.primary)
                        }
                        if (!canNotify && Build.VERSION.SDK_INT >= 33) {
                            Text("٣) اسمح لمساعدي يطلّع إشعارات", style = MaterialTheme.typography.titleSmall)
                            OutlinedButton(onClick = { notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("اسمح بالإشعارات") }
                        }
                    }
                }
            }
            item { SoulChillCard(ctx, store, cfg.targets, hasAccess, hasAccessibility, onSelect = { update { store.setTargets(cfg.targets + SOULCHILL_PKG) } }) }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("تفعيل الرد التلقائي", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Switch(checked = cfg.enabled, onCheckedChange = { v -> update { store.setEnabled(v) } })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("الرد جوا شاشة الدردشة (SoulChill)", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = cfg.inAppEnabled, onCheckedChange = { v -> update { store.setInAppEnabled(v) } })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("وضع السهر (افتح المحادثة الجديدة، رد، وارجع)", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "إذا تارك الموبايل على قائمة المحادثات، بيفوت عالرسالة الجديدة لحالو وبيرد وبيرجع للقائمة.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(checked = cfg.autoOpenUnread, onCheckedChange = { v -> update { store.setAutoOpenUnread(v) } })
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("نصوص الرد (اكتب رسالة بكل سطر، وبيرسلهم بالترتيب)", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(value = text, onValueChange = { text = it.take(2500) }, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { update { store.setText(text.trim()) } }, enabled = text.isNotBlank()) { Text("حفظ النص") }
                        if (text.trim() == cfg.text) Text("محفوظ ✓", color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("رد ذكي حسب الرسالة", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "الذكاء الصنعي بيقرأ الرسالة وبيكتب رد قصير مناسب (بيحتاج سيرفر). إذا مو مفعّل، بينبعت النص الثابت فوق فوراً.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(checked = cfg.aiMode, onCheckedChange = { v -> update { store.setAiMode(v) } })
                    }
                    OutlinedTextField(
                        value = label, onValueChange = { label = it.take(40) }, singleLine = true,
                        label = { Text("علامة بآخر الرد (اختياري - اتركه فاضي لإرسال الرد صافي)") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { update { store.setLabel(label.trim()) } }) { Text("حفظ العلامة") }
                        Text(
                            "شكل الرد: " + AutoReplyDecider.composeReply("…", label),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("مهمة الرسائل (سقف الردود لكل شخص)", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "بس يخلص العدد مع شخص معيّن، مساعدي بيوقف يرد عليه لحالو وبيركّز عالباقي. (بدون أي سقف بالساعة)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(10 to "10 ردود", 20 to "20 رد", 0 to "بلا حد").forEach { (limit, lbl) ->
                            FilterChip(
                                selected = cfg.maxRepliesPerChat == limit,
                                onClick = { update { store.setMaxRepliesPerChat(limit) } },
                                label = { Text(lbl) },
                            )
                        }
                    }
                    OutlinedButton(onClick = { store.resetQuestCounts(); logs = store.logs() }) {
                        Text("تصفير عداد المهمة (بدء يوم جديد)")
                    }

                    Spacer(Modifier.height(4.dp))
                    Text("المهلة بين رسالتين من نفس الشخص:", style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            5_000L to "فوري (5 ث)",
                            60_000L to "1 د",
                            600_000L to "10 د",
                            3_600_000L to "ساعة",
                        ).forEach { (ms, lbl) ->
                            FilterChip(
                                selected = cfg.cooldownMs == ms,
                                onClick = { update { store.setCooldownMs(ms) } },
                                label = { Text(lbl) },
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("بس الإشعارات المصنّفة رسائل", Modifier.weight(1f))
                        Switch(checked = cfg.strict, onCheckedChange = { v -> update { store.setStrict(v) } })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("إذا ما في رد مباشر: طلّعلي تنبيه «انسخ وافتح»", Modifier.weight(1f))
                        Switch(checked = cfg.fallback, onCheckedChange = { v -> update { store.setFallback(v) } })
                    }
                }
            }
            item {
                Text("التطبيقات المستهدفة", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    placeholder = { Text("دوّر (مثلاً SoulChill)") }, modifier = Modifier.fillMaxWidth(),
                )
                if (apps.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            }
            items(shown, key = { it.pkg }) { app ->
                val selected = app.pkg in cfg.targets
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = selected, onCheckedChange = { c ->
                        update { store.setTargets(if (c) cfg.targets + app.pkg else cfg.targets - app.pkg) }
                    })
                    Column(Modifier.weight(1f)) {
                        Text(app.label)
                        val status = when (seen[app.pkg]) {
                            true -> "✅ بيدعم الرد المباشر"
                            false -> if (app.pkg == SOULCHILL_PKG) "✅ مدعوم جوا التطبيق (Accessibility) + وضع السهر"
                            else "⚠️ ما بيدعم رد مباشر: رح يطلع تنبيه «انسخ وافتح»"
                            null -> if (selected) "⏳ بانتظار أول إشعار أو فتح الدردشة" else app.pkg
                        }
                        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item {
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("السجل", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { store.clearLogs(); logs = emptyList() }) { Text("مسح") }
                }
                if (logs.isEmpty()) Text("لسا ما صار شي.", style = MaterialTheme.typography.bodySmall)
                logs.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.height(8.dp))
                Text(
                    "تنبيه: الرد التلقائي جوا التطبيق بيقرأ نص آخر رسالة ظاهرة بشاشة الدردشة ليبعت الرد. استعمله على مسؤوليتك.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun SoulChillCard(
    ctx: Context,
    store: AutoReplyStore,
    targets: Set<String>,
    hasAccess: Boolean,
    hasAccessibility: Boolean,
    onSelect: () -> Unit,
) {
    val installed = remember { ctx.packageManager.getLaunchIntentForPackage(SOULCHILL_PKG) != null }
    val cap = store.capability(SOULCHILL_PKG)
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("حالة SoulChill", style = MaterialTheme.typography.titleMedium)
            Text(if (installed) "✅ SoulChill مثبّت ($SOULCHILL_PKG)" else "❌ SoulChill مو مثبّت على هالجهاز")
            Text(if (hasAccessibility) "✅ خدمة الرد جوا التطبيق شغّالة" else "⏳ فعّل إمكانية الوصول فوق ليشتغل الرد جوا التطبيق")
            if (installed && SOULCHILL_PKG !in targets) Button(onClick = onSelect) { Text("اختار SoulChill للرد التلقائي") }
            when {
                cap != null -> cap.summary().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                !hasAccess -> Text("فعّل إذن الإشعارات فوق لفحص الإشعارات بالخلفية أيضاً.", style = MaterialTheme.typography.bodySmall)
                SOULCHILL_PKG in targets -> Text("• SoulChill مختار جاهز للرد التلقائي.", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = {
                val mail = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$SOULCHILL_SUPPORT_EMAIL"))
                    .putExtra(Intent.EXTRA_SUBJECT, "Developer API / auto-reply integration request")
                    .putExtra(
                        Intent.EXTRA_TEXT,
                        "Hello SoulChill team,\n\nI have many followers and would like to send clearly-labelled automatic " +
                            "first replies (e.g. \"🤖 auto-reply\") when I'm busy. Do you offer an official API, " +
                            "a creator tool, or a reply action in notifications that I could use?\n\nThanks."
                    )
                runCatching { ctx.startActivity(mail) }
            }) { Text("راسل دعم SoulChill لطلب API") }
        }
    }
}

private fun isAccessibilityEnabled(ctx: Context): Boolean {
    val expected = ComponentName(ctx, InAppAutoReplyAccessibilityService::class.java).flattenToString()
    val enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
    return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
}

private fun loadLauncherApps(ctx: Context): List<AppEntry> {
    val pm = ctx.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    @Suppress("DEPRECATION")
    return pm.queryIntentActivities(intent, 0)
        .map { AppEntry(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
        .filter { it.pkg != ctx.packageName }
        .distinctBy { it.pkg }
}
