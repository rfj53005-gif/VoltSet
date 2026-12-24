package io.voltset.sm8850.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.voltset.sm8850.R
import io.voltset.sm8850.VoltSetUiState
import io.voltset.sm8850.core.ReleaseUpdateInfo
import io.voltset.sm8850.core.ReleaseUpdateParser
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun UpdateAvailableBanner(
    info: ReleaseUpdateInfo,
    onOpenDialog: () -> Unit,
    onDismiss: () -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        border = BorderStroke(0.5.dp, semantic.subtleBorder),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_download),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = "发现新版本 ${info.tagName}（当前 v${info.currentVersion}）",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) {
                Text("忽略")
            }
            TextButton(onClick = onOpenDialog) {
                Text("查看")
            }
        }
    }
}

@Composable
internal fun AppUpdateCard(
    state: VoltSetUiState,
    onToggleAutoCheck: (Boolean) -> Unit,
    onCheckNow: () -> Unit,
    onOpenDialog: () -> Unit,
    onOpenReleases: (String) -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    val info = state.updateInfo
    val statusText = when {
        state.updateChecking -> "正在检查 GitHub 最新 Release…"
        state.updateError != null -> "检查失败：${state.updateError}"
        info?.hasUpdate == true -> "发现新版本 ${info.tagName}"
        info != null -> "当前已是最新版本（${info.tagName}）"
        state.updateLastCheckedMs != null -> "尚未发现新版本"
        else -> "尚未检查更新"
    }
    val statusColor = when {
        state.updateError != null -> MaterialTheme.colorScheme.error
        info?.hasUpdate == true -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, semantic.subtleBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "版本与更新（GitHub）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "当前版本 v${state.appVersionName.ifBlank { "未知" }} · ${ReleaseUpdateParser.GITHUB_OWNER}/${ReleaseUpdateParser.GITHUB_REPO}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (state.updateChecking) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }

            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = statusColor,
                fontWeight = if (info?.hasUpdate == true) FontWeight.SemiBold else FontWeight.Normal,
            )
            state.updateLastCheckedMs?.let { ts ->
                Text(
                    text = "上次检查：${formatUpdateTime(ts)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "启动时自动检查更新",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "24 小时冷却，仅只读请求 GitHub，不上传任何设备数据",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = state.autoCheckUpdates,
                    onCheckedChange = onToggleAutoCheck,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (info?.hasUpdate == true) {
                    Button(
                        onClick = onOpenDialog,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("查看新版本 ${info.tagName}")
                    }
                } else {
                    Button(
                        onClick = onCheckNow,
                        enabled = !state.updateChecking,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (state.updateChecking) "检查中…" else "立即检查更新")
                    }
                }
                OutlinedButton(
                    onClick = { onOpenReleases(info?.htmlUrl ?: ReleaseUpdateParser.RELEASES_PAGE_URL) },
                ) {
                    Text("Releases")
                }
            }
            if (info?.hasUpdate == true) {
                TextButton(
                    onClick = onCheckNow,
                    enabled = !state.updateChecking,
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text("重新检查")
                }
            }
        }
    }
}

@Composable
internal fun UpdateReleaseDialog(
    state: VoltSetUiState,
    onDownloadAndInstall: () -> Unit,
    onCancelDownload: () -> Unit,
    onOpenBrowser: (String) -> Unit,
    onDismissBanner: () -> Unit,
    onDismiss: () -> Unit,
) {
    val info = state.updateInfo ?: return
    val apk = info.apkAsset
    val downloadedReady = state.updateDownloadedApkPath != null && !state.updateDownloading

    AlertDialog(
        onDismissRequest = {
            if (!state.updateDownloading) onDismiss()
        },
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_download),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Text(
                    text = if (info.hasUpdate) "发现新版本 ${info.tagName}" else info.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "当前 v${info.currentVersion} → 最新 ${info.tagName}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (apk != null) {
                    val sizeMb = apk.sizeBytes.takeIf { it > 0L }?.let {
                        String.format(Locale.US, " · %.2f MB", it / (1024.0 * 1024.0))
                    }.orEmpty()
                    val shaLine = apk.sha256?.let { "\nSHA-256: ${it.take(16)}…" }.orEmpty()
                    Text(
                        text = "APK：${apk.name}$sizeMb$shaLine",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 60.dp, max = 240.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = info.body.ifBlank { "无详细更新日志，请前往 GitHub Release 页面查看。" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                if (state.updateDownloading) {
                    val pct = state.updateDownloadProgress
                    Text(
                        text = if (pct != null) "正在下载并校验安装包… $pct%" else "正在下载并校验安装包…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (pct != null) {
                        LinearProgressIndicator(
                            progress = { pct / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                state.updateDownloadError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            if (state.updateDownloading) {
                Button(onClick = onCancelDownload) {
                    Text("取消下载")
                }
            } else if (apk != null) {
                Button(onClick = onDownloadAndInstall) {
                    Text(if (downloadedReady) "立即安装" else "下载并安装 APK")
                }
            } else {
                Button(onClick = { onOpenBrowser(info.htmlUrl) }) {
                    Text("浏览器打开")
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (apk != null && !state.updateDownloading) {
                    TextButton(onClick = { onOpenBrowser(info.htmlUrl) }) {
                        Text("浏览器")
                    }
                }
                if (info.hasUpdate && !state.updateDownloading) {
                    TextButton(onClick = {
                        onDismissBanner()
                        onDismiss()
                    }) {
                        Text("忽略")
                    }
                }
                if (!state.updateDownloading) {
                    TextButton(onClick = onDismiss) {
                        Spacer(Modifier.width(0.dp))
                        Text("稍后")
                    }
                }
            }
        },
    )
}

private fun formatUpdateTime(timestampMs: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(timestampMs))
