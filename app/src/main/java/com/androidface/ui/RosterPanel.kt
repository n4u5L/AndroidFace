package com.androidface.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.androidface.recognition.RecognitionController

private data class EnrollmentChoice(val identity: RecognitionController.Entry?)
private data class Removal(val identity: RecognitionController.Entry, val template: Int?, val withdraw: Boolean)

@Composable
internal fun RosterPanel(controller: RecognitionController, onCapture: () -> Unit) {
    var choice by remember { mutableStateOf<EnrollmentChoice?>(null) }
    var removal by remember { mutableStateOf<Removal?>(null) }
    var eraseUnreadable by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf<String?>(null) }
    val rosterScroll = rememberScrollState()
    val pending = choice
    if (pending != null) {
        EnrollmentForm(controller, pending, onCancel = { choice = null }, onCapture = onCapture)
        return
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rosterScroll).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("本地身份名册", style = MaterialTheme.typography.headlineSmall)
        Text("模板在本机加密保存，不保留照片或裁片。识别仅作应用内提示，不验证活体，不用于身份认证。")
        if (controller.evaluation) Text("个人评估 · 阈值未标定，请勿分发", color = MaterialTheme.colorScheme.error)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("本次前台会话开启识别", Modifier.weight(1f))
            Switch(controller.enabled, onCheckedChange = controller::toggleIdentification, enabled = controller.canIdentify)
        }
        Text(controller.message, style = MaterialTheme.typography.bodyMedium)
        if (controller.notice.isNotEmpty()) Text(controller.notice, color = MaterialTheme.colorScheme.primary)
        if (controller.canRetryRoster) {
            TextButton(onClick = controller::load) { Text("重试读取名册") }
            TextButton(onClick = { eraseUnreadable = true }) { Text("移除无法读取的名册") }
        }
        controller.conflict?.let { result ->
            if (result.candidates.isNotEmpty()) Text("请核对候选身份；界面不会自动合并或保存。")
            result.candidates.forEach { candidate ->
                TextButton(onClick = { choice = EnrollmentChoice(candidate) }, enabled = controller.canEnroll) {
                    Text("选择 ${candidate.name}（${candidate.id.take(8)}）并重新采集")
                }
            }
            TextButton(onClick = controller::clearConflict) { Text("关闭冲突详情") }
        }
        Button(onClick = { choice = EnrollmentChoice(null) },
            enabled = controller.canEnroll && controller.enrollment == null) { Text("新注册") }
        if (controller.entries.isEmpty()) Text("没有已保存的身份")
        controller.entries.forEach { identity ->
            HorizontalDivider()
            Text("${identity.name} · ${identity.id.take(8)} · ${identity.templates} 个模板")
            if (!identity.compatible) Text("工件或同意版本不兼容，需重新录入才能识别")
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                TextButton(onClick = { choice = EnrollmentChoice(identity) },
                    enabled = controller.canEnroll && controller.enrollment == null) {
                    Text(if (identity.compatible) "更新" else "重录")
                }
                TextButton(onClick = { expanded = if (expanded == identity.id) null else identity.id },
                    enabled = !controller.saving) { Text("删除模板") }
                TextButton(onClick = { removal = Removal(identity, null, true) }, enabled = !controller.saving) {
                    Text("撤回同意")
                }
            }
            if (expanded == identity.id) {
                TextButton(onClick = { removal = Removal(identity, null, false) }, enabled = !controller.saving) {
                    Text("删除此身份的全部模板")
                }
                repeat(identity.templates) { index ->
                    TextButton(onClick = { removal = Removal(identity, index, false) }, enabled = !controller.saving) {
                        Text("删除模板 ${index + 1}")
                    }
                }
            }
        }
    }
    removal?.let { item ->
        AlertDialog(onDismissRequest = { removal = null },
            title = { Text(if (item.withdraw) "撤回同意" else "确认删除模板") },
            text = {
                Text(if (item.template == null) "删除 ${item.identity.name}（${item.identity.id.take(8)}）的全部模板。此身份将不再匹配。"
                    else "删除 ${item.identity.name} 的模板 ${item.template + 1}。如果这是最后一个模板，也会移除该身份。")
            },
            confirmButton = { Button(onClick = {
                controller.remove(item.identity.id, item.template, item.withdraw)
                removal = null
            }, enabled = !controller.saving) { Text("确认") } },
            dismissButton = { TextButton(onClick = { removal = null }) { Text("取消") } })
    }
    if (eraseUnreadable) {
        AlertDialog(onDismissRequest = { eraseUnreadable = false }, title = { Text("移除整个本地名册？") },
            text = { Text("此操作将永久移除无法读取的加密名册。若名册已恢复可读，则不会移除。") },
            confirmButton = { Button(onClick = {
                controller.eraseUnreadable()
                eraseUnreadable = false
            }) { Text("确认移除") } },
            dismissButton = { TextButton(onClick = { eraseUnreadable = false }) { Text("取消") } })
    }
}

@Composable
private fun EnrollmentForm(
    controller: RecognitionController,
    choice: EnrollmentChoice,
    onCancel: () -> Unit,
    onCapture: () -> Unit
) {
    var name by remember(choice) { mutableStateOf(choice.identity?.name.orEmpty()) }
    var consent by remember(choice) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(if (choice.identity == null) "本人同意与注册" else "本人同意并更新所选身份",
            style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(name, { if (it.length <= 40) name = it }, label = { Text("显示姓名（允许重名）") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        Text("仅在这台设备上使用人脸模板提示身份。可在名册中删除模板或撤回同意。取消或未确认保存不会建立模板。")
        if (choice.identity != null) Text("确认保存会替换所选身份的全部旧模板。")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(consent, onCheckedChange = { consent = it })
            Text("我本人同意为此用途采集人脸并保存模板")
        }
        if (controller.notice.isNotEmpty()) Text(controller.notice, color = MaterialTheme.colorScheme.primary)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onCancel) { Text("取消") }
            Button(onClick = {
                if (controller.startEnrollment(name, choice.identity?.id, consent)) onCapture()
            }, enabled = consent && name.isNotBlank() && controller.canEnroll) { Text("开始采集") }
        }
    }
}

@Composable
internal fun EnrollmentControls(controller: RecognitionController, modifier: Modifier) {
    val enrollment = controller.enrollment
    if (enrollment == null && controller.notice.isEmpty() && !controller.enabled) return
    Surface(modifier, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            if (enrollment == null) {
                Text(controller.notice.ifEmpty { controller.message }, style = MaterialTheme.typography.bodySmall)
                if (controller.conflict != null) Text("打开名册查看冲突详情。", style = MaterialTheme.typography.bodySmall)
            } else {
                Text("${enrollment.name} · ${enrollment.samples}/${enrollment.target} · ${controller.message}")
                Row {
                    TextButton(onClick = controller::cancelEnrollment) { Text("取消采集") }
                    if (enrollment.ready) Button(onClick = controller::confirmEnrollment) { Text("确认保存") }
                }
            }
        }
    }
}
