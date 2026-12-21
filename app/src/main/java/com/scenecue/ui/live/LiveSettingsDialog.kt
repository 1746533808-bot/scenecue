package com.scenecue.ui.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.scenecue.data.live.LiveSettings

@Composable
fun LiveSettingsDialog(
    settings: LiveSettings,
    apiTesting: Boolean,
    apiTestMessage: String?,
    onDismiss: () -> Unit,
    onSave: (baseUrl: String, model: String, planningModel: String, apiKeyInput: String, useMock: Boolean) -> Unit,
    onTest: (baseUrl: String, model: String, apiKeyInput: String, useMock: Boolean) -> Unit,
    onClearKey: () -> Unit,
    onOpenArProbe: (() -> Unit)? = null
) {
    var baseUrl by remember { mutableStateOf(settings.baseUrl) }
    var model by remember { mutableStateOf(settings.model) }
    var planningModel by remember { mutableStateOf(settings.planningModel) }
    var apiKeyInput by remember { mutableStateOf("") }
    var useMock by remember { mutableStateOf(settings.useMock) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("API 设置（手机直连 DeepSeek）") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "当前 API Key：${settings.maskedKey}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("实时看图模型（建议低延迟视觉模型）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = planningModel,
                    onValueChange = { planningModel = it },
                    label = { Text("规划/对话模型（可选，留空同上）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    label = { Text("API Key（留空保持不变）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = useMock, onCheckedChange = { useMock = it })
                    Spacer(Modifier.width(8.dp))
                    Text("使用离线模拟（不调用真实 API）")
                }
                OutlinedButton(
                    onClick = { onTest(baseUrl, model, apiKeyInput, useMock) },
                    enabled = !apiTesting,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (apiTesting) "正在测试连接…" else "测试连接")
                }
                apiTestMessage?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (message.startsWith("连接成功")) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                    )
                }
                Text(
                    text = "应用直接通过手机网络访问 Base URL，不需要连接电脑；保存后立即生效。Key 只保存在本机应用私有存储，不写入日志或仓库。未配置 Key 时自动使用离线模拟。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (settings.hasApiKey) {
                    TextButton(onClick = onClearKey) {
                        Text("清除已保存的 Key")
                    }
                }
                onOpenArProbe?.let { openProbe ->
                    OutlinedButton(
                        onClick = openProbe,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("打开 ARCore 空间能力探针（G2-A）")
                    }
                    Text(
                        text = "检测本机 ARCore 可用性、Depth API、真实位姿/内参与相机配置；报告保存在应用私有目录 ar_probe_report.txt。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(baseUrl, model, planningModel, apiKeyInput, useMock) }) {
                Text("保存并应用")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}
