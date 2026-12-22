package studio.recap.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import studio.recap.android.core.AlignedSegment
import studio.recap.android.core.AspectRatio
import studio.recap.android.media.ThermalState

private val StudioCanvas = Color(0xFF0B0D10)
private val StudioSurface = Color(0xFF14181F)
private val StudioBorder = Color(0xFF2A3240)
private val StudioTextPrimary = Color(0xFFF3F4F6)
private val StudioTextSecondary = Color(0xFF9CA3AF)
private val StudioCrimson = Color(0xFFE11D48)

@Composable
fun RecapStudioScreen(
    title: String,
    sourceSummary: String,
    aspectRatio: AspectRatio,
    thermalState: ThermalState,
    segments: List<AlignedSegment>,
    onStartLocalExport: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(StudioCanvas)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        // Header (Anti-AI-Slop: crisp solid surfaces, Material vector icon, zero emojis)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                color = StudioCrimson,
                shape = RoundedCornerShape(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Movie,
                    contentDescription = "RecapStudio",
                    tint = Color.White,
                    modifier = Modifier.padding(8.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = StudioTextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = sourceSummary,
                    color = StudioTextSecondary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Hardware & Thermal Status Bar
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = StudioSurface,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, StudioBorder),
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Shield,
                        contentDescription = null,
                        tint = StudioCrimson,
                    )
                    Text(
                        text = "MediaCodec 4K • ${aspectRatio.width}x${aspectRatio.height}",
                        color = StudioTextPrimary,
                        fontSize = 12.sp,
                    )
                }
                Text(
                    text = if (thermalState == ThermalState.THROTTLE_REQUIRED) "Cooling Pause" else "Thermal OK",
                    color = StudioTextSecondary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Unified Scrollable Script Segment List
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(segments, key = { it.sequenceIndex }) { seg ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = StudioSurface,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, StudioBorder),
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "#${seg.sequenceIndex} • ${seg.ttsDurationMs / 1000.0}s",
                            color = StudioTextSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = seg.narrationText,
                            color = StudioTextPrimary,
                            fontSize = 14.sp,
                            lineHeight = 23.sp, // Generous Myanmar Unicode glyph clearance
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Primary 48dp+ Touch Target Export Action
        Button(
            onClick = onStartLocalExport,
            enabled = thermalState != ThermalState.THROTTLE_REQUIRED,
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = StudioCrimson,
                contentColor = Color.White,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Download,
                contentDescription = null,
                modifier = Modifier.padding(end = 8.dp),
            )
            Text(text = "Export Local 4K Recap", fontWeight = FontWeight.Medium)
        }
    }
}
