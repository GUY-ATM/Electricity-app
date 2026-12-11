package com.electry.myapplication.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.electry.myapplication.Esp32SettingsStore
import com.electry.myapplication.ble.BleProtocol
import com.sukisu.ultra.ui.component.material.ExpressiveDialog
import com.sukisu.ultra.ui.component.material.TonalCard

/**
 * 「WiFi 网络」卡片（2026-12-08）。
 *
 * 背景：固件原来把 SSID / 密码写死在 `battery_data.h` 的
 * `BATTERY_WIFI_SSID` / `BATTERY_WIFI_PASS` 里，换个路由器就得重新烧录。
 * 这张卡把两个值挪到运行时可填：填完下发 -> 固件写 NVS -> 立刻断开重连。
 *
 * 收起态只有一行（和页内其他行同高），显示设备当前连的网络名；
 * 点开是个两框对话框 —— 和「房间号」一样，这类自由文本用输入框比列选项省事。
 *
 * @param ssid     设备当前连的 SSID（未连接时是 App 本地记的那个），空 = 未设置
 * @param onApply  用户点「下发」后回调，由调用方写本地并尝试发蓝牙
 */
@Composable
fun WifiNetworkCard(
    ssid: String,
    onApply: (ssid: String, pass: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var dialog by remember { mutableStateOf(false) }

    TonalCard(modifier = modifier) {
        OptionRow(
            title = "WiFi 网络",
            icon = Icons.Rounded.Wifi,
            onClick = { dialog = true },
            trailing = {
                Text(
                    text = ssid.ifBlank { "未设置" },
                    style = MaterialTheme.typography.labelLarge,
                    color = if (ssid.isBlank()) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    // 长 SSID 不换行：这一行是"当前值回显"，撑高会把整页推下去
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            },
        )
    }

    if (dialog) {
        WifiInputDialog(
            initialSsid = ssid,
            initialPass = Esp32SettingsStore.wifiPass,
            onDismiss = { dialog = false },
            onConfirm = { s, p ->
                dialog = false
                onApply(s, p)
            },
        )
    }
}

/**
 * 两个输入框 + 一句说明。
 *
 * 密码仅在用户确认时下发给设备；设备不会回传密码。
 */
@Composable
private fun WifiInputDialog(
    initialSsid: String,
    initialPass: String,
    onDismiss: () -> Unit,
    onConfirm: (ssid: String, pass: String) -> Unit,
) {
    var ssid by remember { mutableStateOf(initialSsid) }
    var pass by remember { mutableStateOf(initialPass) }
    val valid = ssid.trim().isNotEmpty()

    ExpressiveDialog(
        onDismissRequest = onDismiss,
        title = { Text("WiFi 网络") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = ssid,
                    // 按协议上限（字节）截断：固件缓冲就是 32 字节，多打的字符会被静默丢掉，
                    // 不如当场截，让界面显示的与设备收到的一致（中文按字节算，见 takeUtf8Bytes）
                    onValueChange = {
                        ssid = BleProtocol.takeUtf8Bytes(it, BleProtocol.WIFI_SSID_MAX)
                    },
                    singleLine = true,
                    label = { Text("网络名称（SSID）") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = pass,
                    onValueChange = {
                        pass = BleProtocol.takeUtf8Bytes(it, BleProtocol.WIFI_PASS_MAX)
                    },
                    singleLine = true,
                    label = { Text("密码") },
                    placeholder = { Text("留空表示开放网络") },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "请使用 2.4 GHz Wi-Fi。首次使用时，还需要下发「查询房间」；" +
                        "设备收到两项配置并联网后，才会查询电量。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(ssid.trim(), pass.trim()) },
                enabled = valid,
            ) { Text("下发") }
        },
    )
}
