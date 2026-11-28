package com.sovereign.protocol.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.sovereign.protocol.R
import com.sovereign.protocol.engine.ApiCredentialsConfig
import com.sovereign.protocol.ui.theme.InterFamily
import com.sovereign.protocol.ui.theme.JetBrainsMonoFamily
import com.sovereign.protocol.ui.theme.PlayfairDisplayFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import com.sovereign.protocol.ui.theme.SovereignShapeTokens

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

    Dialog(onDismissRequest = onDismiss) {
        GlassCard(
            modifier = Modifier.fillMaxWidth(),
            borderBrush = SovereignColors.BorderGlassBrush,
            glowColor = SovereignColors.EmeraldGlow,
        ) {
            Text(
                text = stringResource(R.string.dialog_api_title),
                fontFamily = PlayfairDisplayFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 20.sp,
                color = SovereignColors.Champagne,
                style = TextStyle(textDirection = TextDirection.Ltr),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.dialog_api_subtitle),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = InterFamily,
                    fontSize = 12.sp,
                    textDirection = TextDirection.Ltr,
                ),
                color = SovereignColors.TextSecondary,
            )
            Spacer(Modifier.height(14.dp))

            val fieldColors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = SovereignColors.Emerald,
                unfocusedBorderColor = SovereignColors.BorderSubtle,
                focusedContainerColor = SovereignColors.SurfaceRaised,
                unfocusedContainerColor = SovereignColors.SurfaceRaised,
                focusedLabelColor = SovereignColors.Emerald,
                unfocusedLabelColor = SovereignColors.TextSecondary,
                focusedTextColor = SovereignColors.TextPrimary,
                unfocusedTextColor = SovereignColors.TextPrimary,
                cursorColor = SovereignColors.Emerald,
            )

            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text(stringResource(R.string.hint_api_key), fontFamily = InterFamily) },
                singleLine = true,
                shape = SovereignShapeTokens.RaisedItemShape,
                colors = fieldColors,
                textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, textDirection = TextDirection.Ltr),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("api_key_input"),
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = apiSecret,
                onValueChange = { apiSecret = it },
                label = { Text(stringResource(R.string.hint_api_secret), fontFamily = InterFamily) },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                shape = SovereignShapeTokens.RaisedItemShape,
                colors = fieldColors,
                textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, textDirection = TextDirection.Ltr),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("api_secret_input"),
            )
            Spacer(Modifier.height(12.dp))

            RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.label_enable_live),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = InterFamily,
                            fontSize = 12.sp,
                            textDirection = TextDirection.Ltr,
                        ),
                        color = if (hasValidCreds) SovereignColors.TextPrimary else SovereignColors.TextMuted,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp),
                    )
                    Switch(
                        checked = enableLive && hasValidCreds,
                        enabled = hasValidCreds,
                        onCheckedChange = { enableLive = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = SovereignColors.Emerald,
                            uncheckedThumbColor = SovereignColors.TextMuted,
                            uncheckedTrackColor = SovereignColors.SwitchTrackOff,
                            uncheckedBorderColor = SovereignColors.BorderSubtle,
                        ),
                        modifier = Modifier.testTag("enable_live_switch"),
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            GoldButton(
                onClick = {
                    onApply(
                        ApiCredentialsConfig(
                            apiKey = apiKey.trim(),
                            apiSecret = apiSecret.trim(),
                            paperTrading = !(enableLive && hasValidCreds),
                        ),
                    )
                    onDismiss()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("apply_api_credentials_button"),
            ) {
                Text(
                    text = stringResource(R.string.action_apply_credentials),
                    fontFamily = InterFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = SovereignColors.TextOnGold,
                )
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedEmeraldButton(
                    onClick = {
                        onApply(ApiCredentialsConfig(apiKey = apiKey.trim(), apiSecret = apiSecret.trim(), paperTrading = true))
                        onDismiss()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("switch_paper_button"),
                ) {
                    Text(
                        text = stringResource(R.string.action_switch_paper),
                        fontFamily = InterFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 12.sp,
                        color = SovereignColors.Emerald,
                    )
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("cancel_api_dialog_button"),
                ) {
                    Text(
                        text = stringResource(R.string.action_cancel),
                        fontFamily = InterFamily,
                        fontSize = 12.sp,
                        color = SovereignColors.TextMuted,
                    )
                }
            }
        }
    }
}
