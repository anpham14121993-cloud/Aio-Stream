@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.account

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.tvhybrid.Button
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatTimestamp(ts: Long?): String {
    if (ts == null || ts <= 0L) return "—"
    return runCatching {
        SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(ts))
    }.getOrDefault("—")
}

@Composable
fun AccountSettingsContent(
    uiState: AccountUiState,
    viewModel: AccountViewModel,
    onNavigateToAuthQrSignIn: () -> Unit = {},
    initialFocusRequester: FocusRequester? = null
) {
    var showConfirmSignOut by remember { mutableStateOf(false) }

    if (showConfirmSignOut) {
        AccountSignOutConfirmationDialog(
            onConfirm = {
                showConfirmSignOut = false
                viewModel.signOut()
            },
            onDismiss = { showConfirmSignOut = false }
        )
    }

    LazyColumn(
        modifier = if (com.nuvio.tv.ui.v2.appearance.LocalV2Appearance.current != null)
            Modifier.fillMaxWidth() else Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = NuvioTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (uiState.authState is AuthState.FullAccount) {
            item(key = "account_card") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0x220F172A))
                        .border(1.dp, Color(0x3394A3B8), RoundedCornerShape(14.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = Color(0xFF22C55E),
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = uiState.accountLabel.ifBlank { "Tài khoản đang hoạt động" },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = NuvioTheme.colors.TextPrimary
                        )
                    }

                    Text(
                        text = "Mã tài khoản: ${uiState.accountCode.ifBlank { "—" }}",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        color = Color(0xFF7DD3FC)
                    )

                    Text(
                        text = "Hạn sử dụng: ${uiState.accountExpiresAt?.let(::formatTimestamp) ?: "Vô thời hạn"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = NuvioTheme.colors.TextSecondary
                    )

                    Text(
                        text = "Đồng bộ gần nhất: ${if (uiState.lastSyncAtMs > 0L) formatTimestamp(uiState.lastSyncAtMs) else "Chưa đồng bộ"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = NuvioTheme.colors.TextSecondary
                    )
                }
            }

            uiState.connectedStats?.let { stats ->
                item(key = "account_stats") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        StatChip("Addon", stats.addons.toString(), Modifier.weight(1f))
                        StatChip("Thư viện", stats.library.toString(), Modifier.weight(1f))
                        StatChip("Đang xem", stats.watchProgress.toString(), Modifier.weight(1f))
                        StatChip("Đã xem", stats.watchedItems.toString(), Modifier.weight(1f))
                    }
                }
            }

            if (!uiState.infoMessage.isNullOrBlank()) {
                item(key = "account_info") {
                    Text(
                        text = uiState.infoMessage.orEmpty(),
                        color = Color(0xFF86EFAC),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            if (!uiState.error.isNullOrBlank()) {
                item(key = "account_error") {
                    Text(
                        text = uiState.error.orEmpty(),
                        color = Color(0xFFFCA5A5),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            item(key = "account_sync_now") {
                Button(
                    onClick = { viewModel.syncNow() },
                    enabled = !uiState.isSyncing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .let { if (initialFocusRequester != null) it.focusRequester(initialFocusRequester) else it },
                    shape = ButtonDefaults.shape(RoundedCornerShape(12.dp))
                ) {
                    Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (uiState.isSyncing) "Đang đồng bộ..." else "Đồng bộ ngay")
                }
            }

            item(key = "account_sign_out") {
                Button(
                    onClick = { showConfirmSignOut = true },
                    enabled = !uiState.isLoading,
                    modifier = Modifier.fillMaxWidth(),
                    shape = ButtonDefaults.shape(RoundedCornerShape(12.dp)),
                    colors = ButtonDefaults.colors(
                        containerColor = Color(0x28EF4444),
                        contentColor = Color(0xFFFECACA),
                        focusedContainerColor = Color(0xFFDC2626),
                        focusedContentColor = Color.White
                    )
                ) {
                    Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Đổi mã tài khoản / Đăng xuất")
                }
            }
        } else {
            item(key = "account_login_prompt") {
                Button(
                    onClick = onNavigateToAuthQrSignIn,
                    modifier = Modifier
                        .fillMaxWidth()
                        .let { if (initialFocusRequester != null) it.focusRequester(initialFocusRequester) else it },
                    shape = ButtonDefaults.shape(RoundedCornerShape(12.dp))
                ) {
                    Icon(Icons.Default.VpnKey, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Nhập mã tài khoản")
                }
            }
        }
    }
}

@Composable
private fun StatChip(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0x220F172A))
            .border(1.dp, Color(0x2694A3B8), RoundedCornerShape(10.dp))
            .padding(vertical = 10.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = value,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp,
            color = Color.White
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = NuvioTheme.colors.TextSecondary
        )
    }
}
