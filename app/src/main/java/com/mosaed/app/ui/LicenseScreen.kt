package com.mosaed.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mosaed.app.autoreply.LicenseManager

@Composable
fun LicenseGateScreen(onUnlocked: () -> Unit) {
    val ctx = LocalContext.current
    val deviceCode = remember { LicenseManager.getDeviceCode(ctx) }
    var inputCode by remember { mutableStateOf("") }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var showOwnerPinDialog by remember { mutableStateOf(false) }
    var showOwnerPanel by remember { mutableStateOf(false) }

    Scaffold { pad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(24.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "تفعيل تطبيق مساعدي",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "التطبيق مقفول على جهاز واحد فقط. ابعت رمز جهازك للمالك لتحصل على كود التفعيل:",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(16.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text("رمز جهازك:", style = MaterialTheme.typography.labelMedium)
                        Text(deviceCode, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(onClick = {
                        copyText(ctx, "رمز الجهاز", deviceCode)
                    }) {
                        Text("نسخ الرمز")
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = inputCode,
                onValueChange = { inputCode = it; statusMsg = null },
                label = { Text("كود التفعيل") },
                placeholder = { Text("مثال: PERM-XXXXXXXX أو 20270112-XXXXXXXX") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = {
                    val (ok, msg) = LicenseManager.verifyAndActivate(ctx, inputCode)
                    statusMsg = msg
                    isError = !ok
                    if (ok) onUnlocked()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("تفعيل التطبيق")
            }

            if (statusMsg != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    statusMsg!!,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            Spacer(Modifier.height(32.dp))
            TextButton(onClick = { showOwnerPinDialog = true }) {
                Text("لوحة المالك (توليد الأكواد)")
            }
        }
    }

    if (showOwnerPinDialog) {
        OwnerPinDialog(
            onDismiss = { showOwnerPinDialog = false },
            onVerified = {
                showOwnerPinDialog = false
                showOwnerPanel = true
            },
        )
    }

    if (showOwnerPanel) {
        OwnerGeneratorDialog(
            showSelfActivate = true,
            onSelfActivated = {
                showOwnerPanel = false
                onUnlocked()
            },
            onDismiss = { showOwnerPanel = false },
        )
    }
}

@Composable
fun OwnerPinDialog(
    onDismiss: () -> Unit,
    onVerified: () -> Unit,
) {
    var pin by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("دخول المالك") },
        text = {
            Column {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it; wrong = false },
                    label = { Text("رمز المالك السري") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (wrong) {
                    Spacer(Modifier.height(6.dp))
                    Text("الرمز غير صحيح", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                if (pin.trim() == LicenseManager.OWNER_PIN) {
                    onVerified()
                } else {
                    wrong = true
                }
            }) { Text("دخول") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("إلغاء") }
        },
    )
}

@Composable
fun OwnerGeneratorDialog(
    showSelfActivate: Boolean = false,
    onSelfActivated: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    var targetDevice by remember { mutableStateOf("") }
    var selectedDays by remember { mutableStateOf(30) }
    var generatedCode by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("لوحة المالك — توليد الأكواد") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (showSelfActivate) {
                    Button(
                        onClick = {
                            LicenseManager.activateOwnerSelf(ctx)
                            Toast.makeText(ctx, "تم تفعيل جهازك بشكل دائم ✓", Toast.LENGTH_SHORT).show()
                            onSelfActivated()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("تفعيل جهازي أنا (دائم)")
                    }
                    HorizontalDivider()
                }

                Text("توليد كود تفعيل لزبون:", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = targetDevice,
                    onValueChange = { targetDevice = it; generatedCode = null },
                    label = { Text("رمز جهاز الزبون (مثال: MS-8A3F1C)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(7 to "7 أيام", 30 to "30 يوم", 0 to "دائم").forEach { (days, label) ->
                        FilterChip(
                            selected = selectedDays == days,
                            onClick = { selectedDays = days; generatedCode = null },
                            label = { Text(label) },
                        )
                    }
                }
                Button(
                    onClick = {
                        if (targetDevice.isNotBlank()) {
                            generatedCode = LicenseManager.generateCode(targetDevice, selectedDays)
                        }
                    },
                    enabled = targetDevice.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("توليد الكود")
                }

                if (generatedCode != null) {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(generatedCode!!, fontWeight = FontWeight.Bold)
                            TextButton(onClick = { copyText(ctx, "كود التفعيل", generatedCode!!) }) {
                                Text("نسخ")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("إغلاق") }
        },
    )
}

private fun copyText(ctx: Context, label: String, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(ctx, "تم النسخ ✓", Toast.LENGTH_SHORT).show()
}
