package studio.recap.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.recap.android.core.ExportQuality
import studio.recap.android.media.ThermalState
import studio.recap.android.media.VideoMetadata
import studio.recap.android.security.SecretStore

private class FakeSecretStore : SecretStore {
    private var stored: String? = null
    override fun saveGeminiApiKey(apiKey: String) {
        stored = apiKey
    }
    override fun loadGeminiApiKey(): String? = stored
    override fun clearGeminiApiKey() {
        stored = null
    }
    override fun hasGeminiApiKey(): Boolean = stored != null
}

class RecapViewModelTest {

    @Test
    fun `default quality is 720p and thermal throttling blocks export`() {
        val vm = RecapViewModel(FakeSecretStore())
        assertEquals(ExportQuality.P720, vm.uiState.value.quality)
        assertFalse(vm.uiState.value.canStartExport)

        vm.onVideoSelected(
            VideoMetadata(
                uriString = "content://media/external/video/1",
                displayName = "2012_4K.mkv",
                durationMs = 9_420_000L,
                fileSizeBytes = 2_840_000_000L,
                width = 3840,
                height = 2160,
            ),
        )
        assertTrue(vm.uiState.value.canStartExport)
        assertEquals(12, vm.uiState.value.partCount)

        vm.updateThermalState(ThermalState.THROTTLE_REQUIRED)
        assertFalse(vm.uiState.value.canStartExport)
    }

    @Test
    fun `partCount clamps between 1 and 50`() {
        val vm = RecapViewModel(FakeSecretStore())
        vm.setPartCount(0)
        assertEquals(1, vm.uiState.value.partCount)
        vm.setPartCount(99)
        assertEquals(50, vm.uiState.value.partCount)
    }

    @Test
    fun `saveGeminiApiKey validates length and persists via SecretStore`() {
        val store = FakeSecretStore()
        val vm = RecapViewModel(store)

        vm.saveGeminiApiKey("too-short")
        assertFalse(vm.uiState.value.hasSavedGeminiKey)
        assertNull(store.loadGeminiApiKey())

        vm.saveGeminiApiKey("AIzaSyDummyProductionTestKey123456")
        assertTrue(vm.uiState.value.hasSavedGeminiKey)
        assertNotNull(store.loadGeminiApiKey())

        vm.clearGeminiApiKey()
        assertFalse(vm.uiState.value.hasSavedGeminiKey)
    }

    @Test
    fun `youTube analysis tracks separate loading state, elapsed seconds, and error recovery`() {
        val vm = RecapViewModel(FakeSecretStore())
        vm.onYouTubeInputChange("https://youtu.be/Ym0WvTtf8yY")
        assertNotNull(vm.validateYouTubeLink())
        assertTrue(vm.uiState.value.canStartExport)

        vm.onYouTubeAnalysisStarted(5)
        assertTrue(vm.uiState.value.isAnalyzingYouTube)
        assertFalse(vm.uiState.value.isDownloadingYouTube)
        assertFalse(vm.uiState.value.canStartExport)
        val running1 = vm.uiState.value.exportState as ExportUiState.Running
        assertEquals(-1, running1.percent)

        vm.onYouTubeAnalysisAttempt("gemini-3.5-flash-lite", 5)
        vm.onYouTubeAnalysisTick(12)
        val running2 = vm.uiState.value.exportState as ExportUiState.Running
        assertTrue(running2.stageLabel.contains("gemini-3.5-flash-lite"))
        assertEquals(12, running2.elapsedSeconds)

        vm.onYouTubeAnalysisFailed("Timeout error")
        assertFalse(vm.uiState.value.isAnalyzingYouTube)
        assertTrue(vm.uiState.value.exportState is ExportUiState.Failed)
        assertTrue(vm.uiState.value.canStartExport)

        // Editing URL clears Failed state
        vm.onYouTubeInputChange("https://youtu.be/dQw4w9WgXcQ")
        assertTrue(vm.uiState.value.exportState is ExportUiState.Idle)
        assertNull(vm.uiState.value.youtubeError)
    }
}
