package studio.recap.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import studio.recap.android.core.AspectRatio
import studio.recap.android.core.BurmeseVoice
import studio.recap.android.core.ExportQuality
import studio.recap.android.core.PartWindow
import studio.recap.android.core.RecapCoreBridge
import studio.recap.android.core.RecapMode
import studio.recap.android.media.ThermalState

private val PART_PRESETS = listOf(2, 5, 10, 20, 30)

@Composable
fun RecapStudioScreen(
    state: RecapUiState,
    onPickLocalMovie: () -> Unit,
    onYouTubeInputChange: (String) -> Unit,
    onValidateYouTube: () -> Unit,
    onCancelYouTube: () -> Unit = {},
    onSelectPartCount: (Int) -> Unit,
    onSelectAspectRatio: (AspectRatio) -> Unit,
    onSelectQuality: (ExportQuality) -> Unit,
    onSelectRecapMode: (RecapMode) -> Unit,
    onToggleAiNarration: (Boolean) -> Unit,
    onSelectVoice: (BurmeseVoice) -> Unit,
    onTogglePartBadge: (Boolean) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
    onToggleTheme: () -> Unit,
    onStartExport: () -> Unit,
    onCancelExport: () -> Unit,
) {
    val palette = LocalStudioPalette.current

    Scaffold(
        containerColor = palette.canvas,
        topBar = {
            StudioTopBar(
                thermalState = state.thermalState,
                isDarkTheme = state.isDarkTheme,
                onToggleTheme = onToggleTheme,
            )
        },
        bottomBar = {
            ExportBottomBar(
                state = state,
                onPickLocalMovie = onPickLocalMovie,
                onStartExport = onStartExport,
                onCancelExport = onCancelExport,
            )
        },
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            val isExpanded = maxWidth >= 600.dp
            if (isExpanded) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .weight(1.1f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(bottom = 16.dp),
                    ) {
                        item(key = "source_card") {
                            SourceInputCard(
                                state = state,
                                onPickLocalMovie = onPickLocalMovie,
                                onYouTubeInputChange = onYouTubeInputChange,
                                onValidateYouTube = onValidateYouTube,
                                onCancelYouTube = onCancelYouTube,
                            )
                        }
                        item(key = "part_card") {
                            PartCountCard(
                                state = state,
                                onSelectPartCount = onSelectPartCount,
                            )
                        }
                        item(key = "format_card") {
                            FormatQualityCard(
                                state = state,
                                onSelectAspectRatio = onSelectAspectRatio,
                                onSelectQuality = onSelectQuality,
                                onSelectRecapMode = onSelectRecapMode,
                            )
                        }
                        item(key = "ai_card") {
                            BurmeseAiCard(
                                state = state,
                                onToggleAiNarration = onToggleAiNarration,
                                onSelectVoice = onSelectVoice,
                                onTogglePartBadge = onTogglePartBadge,
                                onSaveApiKey = onSaveApiKey,
                                onClearApiKey = onClearApiKey,
                            )
                        }
                    }

                    LazyColumn(
                        modifier = Modifier
                            .weight(0.9f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(bottom = 16.dp),
                    ) {
                        item(key = "status_card") {
                            ExportStatusBanner(state = state)
                        }
                        item(key = "timeline_header") {
                            TimelineHeader(
                                partCount = state.partWindows.size,
                                aspectRatio = state.aspectRatio,
                                quality = state.quality,
                            )
                        }
                        if (state.partWindows.isEmpty() && state.youtubeRecapParts.isEmpty()) {
                            item(key = "timeline_empty") {
                                EmptyTimelineCard()
                            }
                        } else if (state.youtubeRecapParts.isNotEmpty()) {
                            items(state.youtubeRecapParts, key = { it.partNumber }) { ytPart ->
                                YouTubeRecapPartRow(part = ytPart, totalParts = state.youtubeRecapParts.size)
                            }
                        } else {
                            items(state.partWindows, key = { it.partNumber }) { part ->
                                PartWindowRow(
                                    part = part,
                                    partBadgeEnabled = state.partBadgeEnabled,
                                    aiEnabled = state.aiNarrationEnabled,
                                )
                            }
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                ) {
                    if (state.statusBanner != null || state.exportState !is ExportUiState.Idle) {
                        Spacer(modifier = Modifier.height(10.dp))
                        ExportStatusBanner(state = state)
                    }
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(vertical = 12.dp),
                    ) {
                        item(key = "source_card") {
                            SourceInputCard(
                                state = state,
                                onPickLocalMovie = onPickLocalMovie,
                                onYouTubeInputChange = onYouTubeInputChange,
                                onValidateYouTube = onValidateYouTube,
                                onCancelYouTube = onCancelYouTube,
                            )
                        }
                        item(key = "part_card") {
                            PartCountCard(
                                state = state,
                                onSelectPartCount = onSelectPartCount,
                            )
                        }
                        item(key = "format_card") {
                            FormatQualityCard(
                                state = state,
                                onSelectAspectRatio = onSelectAspectRatio,
                                onSelectQuality = onSelectQuality,
                                onSelectRecapMode = onSelectRecapMode,
                            )
                        }
                        item(key = "ai_card") {
                            BurmeseAiCard(
                                state = state,
                                onToggleAiNarration = onToggleAiNarration,
                                onSelectVoice = onSelectVoice,
                                onTogglePartBadge = onTogglePartBadge,
                                onSaveApiKey = onSaveApiKey,
                                onClearApiKey = onClearApiKey,
                            )
                        }
                        item(key = "timeline_header") {
                            TimelineHeader(
                                partCount = state.partWindows.size,
                                aspectRatio = state.aspectRatio,
                                quality = state.quality,
                            )
                        }
                        if (state.partWindows.isEmpty() && state.youtubeRecapParts.isEmpty()) {
                            item(key = "timeline_empty") {
                                EmptyTimelineCard()
                            }
                        } else if (state.youtubeRecapParts.isNotEmpty()) {
                            items(state.youtubeRecapParts, key = { it.partNumber }) { ytPart ->
                                YouTubeRecapPartRow(part = ytPart, totalParts = state.youtubeRecapParts.size)
                            }
                        } else {
                            items(state.partWindows, key = { it.partNumber }) { part ->
                                PartWindowRow(
                                    part = part,
                                    partBadgeEnabled = state.partBadgeEnabled,
                                    aiEnabled = state.aiNarrationEnabled,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioTopBar(
    thermalState: ThermalState,
    isDarkTheme: Boolean,
    onToggleTheme: () -> Unit,
) {
    val palette = LocalStudioPalette.current
    Surface(
        color = palette.surface,
        border = BorderStroke(1.dp, palette.border),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                color = palette.accent,
                shape = RoundedCornerShape(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Movie,
                    contentDescription = "RecapStudio",
                    tint = Color.White,
                    modifier = Modifier
                        .padding(7.dp)
                        .size(20.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "RecapStudio",
                    color = palette.textPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "4K Virtual Splitting • MediaCodec",
                    color = palette.textSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }

            Surface(
                color = palette.elevated,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, palette.border),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val thermalColor = when (thermalState) {
                        ThermalState.NOMINAL -> palette.success
                        ThermalState.MODERATE -> palette.warning
                        ThermalState.THROTTLE_REQUIRED -> palette.danger
                    }
                    Icon(
                        imageVector = Icons.Outlined.Shield,
                        contentDescription = null,
                        tint = thermalColor,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = when (thermalState) {
                            ThermalState.NOMINAL -> "Thermal OK"
                            ThermalState.MODERATE -> "Warm"
                            ThermalState.THROTTLE_REQUIRED -> "Cooldown"
                        },
                        color = palette.textPrimary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            IconButton(onClick = onToggleTheme) {
                Icon(
                    imageVector = if (isDarkTheme) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
                    contentDescription = "Toggle theme",
                    tint = palette.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun SourceInputCard(
    state: RecapUiState,
    onPickLocalMovie: () -> Unit,
    onYouTubeInputChange: (String) -> Unit,
    onValidateYouTube: () -> Unit,
    onCancelYouTube: () -> Unit,
) {
    val palette = LocalStudioPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = palette.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, palette.border),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = state.selectedVideo?.displayName ?: "ဗီဒီယိုဖိုင် ရွေးချယ်ပါ",
                        color = palette.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val metaLine = state.selectedVideo?.let {
                        "${RecapCoreBridge.formatDuration(it.durationMs)} • ${it.fileSizeDisplay} • ${it.width}x${it.height}"
                    } ?: "4K MP4/MKV (Zero-copy SAF stream)"
                    Text(
                        text = metaLine,
                        color = palette.textSecondary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                OutlinedButton(
                    onClick = onPickLocalMovie,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, palette.border),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    if (state.isInspectingVideo) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = palette.accent,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.FolderOpen,
                            contentDescription = null,
                            tint = palette.textPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (state.selectedVideo == null) "ဖိုင်ရွေးမယ်" else "ပြောင်းမယ်",
                        color = palette.textPrimary,
                        fontSize = 13.sp,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = state.youtubeInput,
                    onValueChange = onYouTubeInputChange,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = {
                        Text(
                            text = "Paste YouTube link (https://youtu.be/...)",
                            fontSize = 12.sp,
                            color = palette.textSecondary,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Link,
                            contentDescription = null,
                            tint = palette.textSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    isError = state.youtubeError != null,
                    shape = RoundedCornerShape(8.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = palette.accent,
                        unfocusedBorderColor = palette.border,
                        focusedTextColor = palette.textPrimary,
                        unfocusedTextColor = palette.textPrimary,
                    ),
                )
                Button(
                    onClick = if (state.isDownloadingYouTube) onCancelYouTube else onValidateYouTube,
                    enabled = !state.isAnalyzingYouTube,
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (state.isDownloadingYouTube) palette.danger else palette.elevated,
                        contentColor = if (state.isDownloadingYouTube) Color.White else palette.textPrimary,
                    ),
                    border = BorderStroke(1.dp, if (state.isDownloadingYouTube) palette.danger else palette.border),
                    modifier = Modifier.height(52.dp),
                ) {
                    Text(
                        text = if (state.isDownloadingYouTube) "Stop" else "Load",
                        fontSize = 13.sp,
                    )
                }
            }

            if (state.isDownloadingYouTube) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp),
                    color = palette.accent,
                    trackColor = palette.elevated,
                )
            }

            if (!state.youtubeTitle.isNullOrBlank()) {
                Text(
                    text = "${state.youtubeTitle} • ${state.youtubeAuthor ?: "YouTube"}",
                    color = palette.success,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (state.youtubeError != null && state.exportState !is ExportUiState.Failed) {
                Text(
                    text = state.youtubeError,
                    color = palette.danger,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
            } else if (state.validatedYouTube != null && state.youtubeTitle.isNullOrBlank() && state.exportState !is ExportUiState.Failed) {
                Text(
                    text = "Verified YouTube ID: ${state.validatedYouTube.videoId}",
                    color = palette.success,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PartCountCard(
    state: RecapUiState,
    onSelectPartCount: (Int) -> Unit,
) {
    val palette = LocalStudioPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = palette.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, palette.border),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "ဒီဇာတ်ကားကို ဘယ်နှပိုင်း ထုတ်ချင်လဲ?",
                    color = palette.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = 22.sp,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        color = palette.elevated,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, palette.border),
                        modifier = Modifier
                            .size(36.dp)
                            .clickable { onSelectPartCount(state.partCount - 1) },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Outlined.Remove,
                                contentDescription = "Decrease parts",
                                tint = palette.textPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Text(
                        text = state.partCount.toString(),
                        color = palette.textPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 6.dp),
                    )
                    Surface(
                        color = palette.elevated,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, palette.border),
                        modifier = Modifier
                            .size(36.dp)
                            .clickable { onSelectPartCount(state.partCount + 1) },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Outlined.Add,
                                contentDescription = "Increase parts",
                                tint = palette.textPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PART_PRESETS.forEach { preset ->
                    val selected = state.partCount == preset
                    SelectableChip(
                        label = "$preset ပိုင်း",
                        selected = selected,
                        onClick = { onSelectPartCount(preset) },
                    )
                }
            }

            val perPartText = if (state.perPartDurationMs > 0L) {
                "တစ်ပိုင်းလျှင် ${RecapCoreBridge.formatDuration(state.perPartDurationMs)} စာကို Virtual Splitting ဖြင့် အလိုအလျောက် ထုတ်ပေးပါမည်။"
            } else {
                "ဗီဒီယိုဖိုင် ရွေးလိုက်တာနဲ့ အပိုင်းအရေအတွက် အလိုအလျောက် တွက်ချက်ပေးပါမည်။"
            }
            Text(
                text = perPartText,
                color = palette.textSecondary,
                fontSize = 12.sp,
                lineHeight = 20.sp,
            )
        }
    }
}

@Composable
private fun FormatQualityCard(
    state: RecapUiState,
    onSelectAspectRatio: (AspectRatio) -> Unit,
    onSelectQuality: (ExportQuality) -> Unit,
    onSelectRecapMode: (RecapMode) -> Unit,
) {
    val palette = LocalStudioPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = palette.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, palette.border),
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
                Text(text = "Format", color = palette.textSecondary, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AspectRatio.entries.forEach { ratio ->
                        SelectableChip(
                            label = ratio.label,
                            selected = state.aspectRatio == ratio,
                            onClick = { onSelectAspectRatio(ratio) },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "Quality", color = palette.textSecondary, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ExportQuality.entries.forEach { quality ->
                        SelectableChip(
                            label = quality.label,
                            selected = state.quality == quality,
                            onClick = { onSelectQuality(quality) },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "Mode", color = palette.textSecondary, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RecapMode.entries.forEach { mode ->
                        SelectableChip(
                            label = mode.label,
                            selected = state.recapMode == mode,
                            onClick = { onSelectRecapMode(mode) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BurmeseAiCard(
    state: RecapUiState,
    onToggleAiNarration: (Boolean) -> Unit,
    onSelectVoice: (BurmeseVoice) -> Unit,
    onTogglePartBadge: (Boolean) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
) {
    val palette = LocalStudioPalette.current
    var apiKeyDraft by rememberSaveable { mutableStateOf("") }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = palette.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, palette.border),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.GraphicEq,
                        contentDescription = null,
                        tint = palette.accent,
                        modifier = Modifier.size(18.dp),
                    )
                    Column {
                        Text(
                            text = "မြန်မာစကားပြော + စာတန်းထိုး (AI)",
                            color = palette.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Android Keystore AES-256-GCM • Myanmar SRT",
                            color = palette.textSecondary,
                            fontSize = 11.sp,
                        )
                    }
                }
                Switch(
                    checked = state.aiNarrationEnabled,
                    onCheckedChange = onToggleAiNarration,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = palette.accent,
                    ),
                )
            }

            if (state.aiNarrationEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BurmeseVoice.entries.forEach { voice ->
                        SelectableChip(
                            label = voice.label,
                            selected = state.burmeseVoice == voice,
                            onClick = { onSelectVoice(voice) },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Subtitles,
                            contentDescription = null,
                            tint = palette.textSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Part Badge (အပိုင်း ၁)",
                            color = palette.textPrimary,
                            fontSize = 13.sp,
                        )
                    }
                    Switch(
                        checked = state.partBadgeEnabled,
                        onCheckedChange = onTogglePartBadge,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = palette.accent,
                        ),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = apiKeyDraft,
                        onValueChange = { apiKeyDraft = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.Key,
                                contentDescription = null,
                                tint = palette.textSecondary,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        placeholder = {
                            Text(
                                text = if (state.hasSavedGeminiKey) "Stored in Keystore (enter to replace)" else "Gemini API Key",
                                fontSize = 12.sp,
                                color = palette.textSecondary,
                            )
                        },
                        shape = RoundedCornerShape(8.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = palette.accent,
                            unfocusedBorderColor = palette.border,
                            focusedTextColor = palette.textPrimary,
                            unfocusedTextColor = palette.textPrimary,
                        ),
                    )
                    Button(
                        onClick = {
                            onSaveApiKey(apiKeyDraft)
                            apiKeyDraft = ""
                        },
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.elevated,
                            contentColor = palette.textPrimary,
                        ),
                        border = BorderStroke(1.dp, palette.border),
                        modifier = Modifier.height(52.dp),
                    ) {
                        Text("Save", fontSize = 13.sp)
                    }
                    if (state.hasSavedGeminiKey) {
                        IconButton(onClick = onClearApiKey) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Clear key",
                                tint = palette.textSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExportStatusBanner(state: RecapUiState) {
    val palette = LocalStudioPalette.current
    when (val exp = state.exportState) {
        is ExportUiState.Running -> {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = palette.surface,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, palette.accent),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = when {
                                exp.stageLabel.isNotBlank() -> exp.stageLabel
                                exp.percent < 0 -> "Gemini AI က YouTube ဗီဒီယိုကို ကြည့်ရှုနေပါသည်..."
                                else -> "Exporting Part ${exp.currentPart} / ${exp.totalParts}"
                            },
                            color = palette.textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (exp.percent < 0) {
                                if (exp.elapsedSeconds > 0) "AI • ${exp.elapsedSeconds}s" else "AI"
                            } else {
                                "${exp.percent}%"
                            },
                            color = palette.accent,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    if (exp.percent < 0) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp),
                            color = palette.accent,
                            trackColor = palette.elevated,
                        )
                    } else {
                        LinearProgressIndicator(
                            progress = { (exp.percent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp),
                            color = palette.accent,
                            trackColor = palette.elevated,
                        )
                    }
                }
            }
        }

        is ExportUiState.Succeeded -> {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = palette.surface,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, palette.success),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        tint = palette.success,
                    )
                    Column {
                        Text(
                            text = "ပြီးပါပြီ! ${exp.totalParts} ပိုင်းလုံး သိမ်းပြီးပါပြီ။",
                            color = palette.textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = exp.outputDir,
                            color = palette.textSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        is ExportUiState.Failed -> {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = palette.surface,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, palette.danger),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ErrorOutline,
                        contentDescription = null,
                        tint = palette.danger,
                    )
                    Text(
                        text = exp.message,
                        color = palette.textPrimary,
                        fontSize = 12.sp,
                        lineHeight = 19.sp,
                    )
                }
            }
        }

        ExportUiState.Idle -> {
            state.statusBanner?.let { msg ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = palette.elevated,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, palette.border),
                ) {
                    Text(
                        text = msg,
                        color = palette.textPrimary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TimelineHeader(
    partCount: Int,
    aspectRatio: AspectRatio,
    quality: ExportQuality,
) {
    val palette = LocalStudioPalette.current
    val (w, h) = aspectRatio.dimensions(quality)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Virtual Split Plan ($partCount parts)",
            color = palette.textPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = "${w}x${h}",
            color = palette.textSecondary,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun EmptyTimelineCard() {
    val palette = LocalStudioPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = palette.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, palette.border),
    ) {
        Text(
            text = "4K ဗီဒီယိုဖိုင် ရွေးချယ်လိုက်တာနဲ့ Zero-Storage Virtual Split အပိုင်းတွေ ဒီနေရာမှာ ပေါ်လာပါမည်။",
            color = palette.textSecondary,
            fontSize = 13.sp,
            lineHeight = 22.sp,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@Composable
private fun PartWindowRow(
    part: PartWindow,
    partBadgeEnabled: Boolean,
    aiEnabled: Boolean,
) {
    val palette = LocalStudioPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = palette.surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, palette.border),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = if (partBadgeEnabled) "အပိုင်း (${part.partNumber}/${part.totalParts})" else "Part ${part.partNumber}",
                    color = palette.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "${RecapCoreBridge.formatDuration(part.startMs)} -> ${RecapCoreBridge.formatDuration(part.endMs)}",
                    color = palette.textSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Text(
                text = if (aiEnabled) "MP4 + MY SRT" else "MP4 Cut",
                color = palette.textSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun YouTubeRecapPartRow(
    part: studio.recap.android.data.YouTubeRecapPart,
    totalParts: Int,
) {
    val palette = LocalStudioPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = palette.surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, palette.border),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "အပိုင်း (${part.partNumber}/$totalParts)",
                    color = palette.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${part.startTime} -> ${part.endTime}",
                    color = palette.textSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            if (part.hook.isNotBlank()) {
                Text(
                    text = part.hook,
                    color = palette.accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 20.sp,
                )
            }
            Text(
                text = part.narration,
                color = palette.textPrimary,
                fontSize = 13.sp,
                lineHeight = 21.sp,
            )
        }
    }
}

@Composable
private fun SelectableChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalStudioPalette.current
    Surface(
        color = if (selected) palette.accentMuted else palette.elevated,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, if (selected) palette.accent else palette.border),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = if (selected) palette.textPrimary else palette.textSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun ExportBottomBar(
    state: RecapUiState,
    onPickLocalMovie: () -> Unit,
    onStartExport: () -> Unit,
    onCancelExport: () -> Unit,
) {
    val palette = LocalStudioPalette.current
    Surface(
        color = palette.surface,
        border = BorderStroke(1.dp, palette.border),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.exportState is ExportUiState.Running) {
                Button(
                    onClick = onCancelExport,
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.danger,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 6.dp),
                    )
                    Text(
                        text = if (state.exportState.percent < 0) {
                            if (state.exportState.elapsedSeconds > 0) {
                                "Stop AI Analysis (${state.exportState.elapsedSeconds}s)"
                            } else {
                                "Stop AI Analysis"
                            }
                        } else {
                            "Stop Export (${state.exportState.percent}%)"
                        },
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            } else {
                val hasVideo = state.selectedVideo != null
                val hasYouTube = state.validatedYouTube != null
                val actionReady = hasVideo || hasYouTube
                Button(
                    onClick = if (actionReady) onStartExport else onPickLocalMovie,
                    enabled = if (actionReady) state.canStartExport else true,
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accent,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                ) {
                    Icon(
                        imageVector = if (actionReady) Icons.Outlined.Download else Icons.Outlined.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text(
                        text = when {
                            hasVideo -> "Auto Create ${state.partCount} Parts"
                            hasYouTube -> "Generate YouTube Recap (${state.partCount} Parts)"
                            else -> "Pick 4K Movie (SAF)"
                        },
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}
