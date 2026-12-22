package studio.recap.android

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.util.UnstableApi
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import studio.recap.android.core.AlignedSegment
import studio.recap.android.core.AspectRatio
import studio.recap.android.media.HardwareMediaEngine
import studio.recap.android.media.RecapExportWorker
import studio.recap.android.ui.RecapStudioScreen

@UnstableApi
class MainActivity : ComponentActivity() {

    private lateinit var mediaEngine: HardwareMediaEngine
    private var selectedVideoUri by mutableStateOf<Uri?>(null)
    private var sourceSummary by mutableStateOf("Tap Export or Pick Local 4K Movie (SAF)")

    private val openMovieLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
            selectedVideoUri = uri
            sourceSummary = "SAF Stream: ${uri.lastPathSegment ?: "4K_Movie.mkv"}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mediaEngine = HardwareMediaEngine(applicationContext)

        val sampleSegments = listOf(
            AlignedSegment(
                sequenceIndex = 1,
                sourceStartMs = 120_000L,
                sourceEndMs = 132_400L,
                outputStartMs = 0L,
                outputEndMs = 12_400L,
                ttsDurationMs = 12_400L,
                audioRef = "seg_0001.aac",
                narrationText = "ဇာတ်လမ်းအစမှာပဲ အဓိကဇာတ်ကောင်ဟာ စွန့်ပစ်ဂိုဒေါင်ထဲ ဝင်လာပါတယ်။",
            ),
        )

        setContent {
            RecapStudioScreen(
                title = "RecapStudio Mobile",
                sourceSummary = sourceSummary,
                aspectRatio = AspectRatio.PORTRAIT_9X16,
                thermalState = mediaEngine.checkThermalState(),
                segments = sampleSegments,
                onStartLocalExport = {
                    val uri = selectedVideoUri
                    if (uri == null) {
                        openMovieLauncher.launch(arrayOf("video/*"))
                    } else {
                        enqueueLocalVirtualExport(uri)
                    }
                },
            )
        }
    }

    private fun enqueueLocalVirtualExport(sourceUri: Uri) {
        val request = OneTimeWorkRequestBuilder<RecapExportWorker>()
            .setInputData(
                workDataOf(
                    RecapExportWorker.KEY_SOURCE_URI to sourceUri.toString(),
                    RecapExportWorker.KEY_ASPECT_RATIO to AspectRatio.PORTRAIT_9X16.name,
                ),
            )
            .build()

        WorkManager.getInstance(applicationContext)
            .enqueueUniqueWork(
                "recap_local_virtual_export",
                ExistingWorkPolicy.KEEP,
                request,
            )
        sourceSummary = "Background 4K Virtual Export Enqueued"
    }
}
