package com.sovereign.protocol.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.sovereign.protocol.R
import com.sovereign.protocol.engine.ApiCredentialsConfig
import com.sovereign.protocol.ui.theme.SovereignColors

@Composable
fun ApiSettingsDialog(
    initialConfig: ApiCredentialsConfig,
    onDismiss: () -> Unit,
    onApply: (ApiCredentialsConfig) -> Unit,
) {
    var apiKey by remember { mutableStateOf(initialConfig.apiKey) }
    var apiSecret by remember { mutableStateOf(initialConfig.apiSecret) }
    var enableLive by remember { mutableStateOf(!initialConfig.paperTrading) }

    val hasValidCreds = apiKey.isNotBlank() && apiSecret.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SovereignColors.BgCard,
        title = {
            Text(
                text = stringResource(R.string.dialog_api_title),
                style = MaterialTheme.typography.headlineMedium,
                color = SovereignColors.TextPrimary,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.dialog_api_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = SovereignColors.TextSecondary,
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text(stringResource(R.string.hint_api_key)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("api_key_input"),
                )
                OutlinedTextField(
                    value = apiSecret,
                    onValueChange = { apiSecret = it },
                    label = { Text(stringResource(R.string.hint_api_secret)) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("api_secret_input"),
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.label_enable_live),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (hasValidCreds) SovereignColors.TextPrimary else SovereignColors.TextMuted,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    Switch(
                        checked = enableLive && hasValidCreds,
                        enabled = hasValidCreds,
                        onCheckedChange = { enableLive = it },
                        modifier = Modifier.testTag("enable_live_switch"),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onApply(
                        ApiCredentialsConfig(
                            apiKey = apiKey.trim(),
                            apiSecret = apiSecret.trim(),
                            paperTrading = !(enableLive && hasValidCreds),
                        )
                    )
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (enableLive && hasValidCreds) SovereignColors.Emerald else SovereignColors.Cyan,
                    contentColor = SovereignColors.BgCanvas,
                ),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("apply_api_credentials_button"),
            ) {
                Text(stringResource(R.string.action_apply_credentials))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = {
                        onApply(ApiCredentialsConfig(apiKey = apiKey.trim(), apiSecret = apiSecret.trim(), paperTrading = true))
                        onDismiss()
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("switch_paper_button"),
                ) {
                    Text(stringResource(R.string.action_switch_paper))
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("cancel_api_dialog_button"),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        },
    )
}
