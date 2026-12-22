import CoreGraphics
import Foundation
import Testing
@testable import RecapStudioCore

@Test func decodesRecapCoreRenderPlanJsonAndComputesTransform() throws {
    let json = """
    {
      "timeline": {
        "title": "ညနက်သန်းခေါင်",
        "language": "my",
        "total_source_duration_ms": 10800000,
        "total_output_duration_ms": 3800,
        "segments": [
          {
            "sequence_index": 1,
            "source_start_ms": 120000,
            "source_end_ms": 123800,
            "output_start_ms": 0,
            "output_end_ms": 3800,
            "tts_duration_ms": 3800,
            "audio_ref": "seg_0001.aac",
            "narration_text": "ဇာတ်လမ်းအစမှာပဲ စိတ်ဝင်စားစရာ ဖြစ်လာပါတယ်။"
          }
        ]
      },
      "render_clips": [
        {
          "clip_id": "seg0001_cut00",
          "segment_sequence_index": 1,
          "sub_cut_index": 0,
          "source_start_ms": 120000,
          "source_end_ms": 123800,
          "output_start_ms": 0,
          "output_end_ms": 3800,
          "playback_speed": 1.0,
          "horizontal_flip": true,
          "zoom_factor": 1.04,
          "brightness_shift": 0.02,
          "source_audio_gain_db": -100.0
        }
      ],
      "subtitle_content": "[Script Info]"
    }
    """

    let plan = try RecapCoreBridge.decodeRenderPlan(from: Data(json.utf8))
    #expect(plan.timeline.segments.count == 1)
    #expect(plan.renderClips.count == 1)

    let engine = AVHardwareEngine()
    let clip = try #require(plan.renderClips.first)
    let range = try engine.timeRange(for: clip)
    #expect(range.duration.value == 3800)

    let tx = engine.copyrightSafeTransform(
        naturalSize: CGSize(width: 3840, height: 2160),
        targetSize: AspectRatio.portrait9x16.renderSize,
        clip: clip
    )
    // Horizontal flip must invert X axis (negative `a` component)
    #expect(tx.a < 0)
    #expect(tx.d > 0)
}

@Test func estimatesCreditsConsistentlyWithBackend() {
    // 2-hour movie (7,200,000 ms)
    #expect(RecapCoreBridge.estimateCredits(mode: .srtAudio, sourceDurationMs: 7_200_000) == 24)
    #expect(RecapCoreBridge.estimateCredits(mode: .visualProxy, sourceDurationMs: 7_200_000) == 60)
}

@Test func buildsAuthorizedIdempotentJobRequest() throws {
    let client = BackendApiClient(baseURL: try #require(URL(string: "https://api.recapstudio.example")))
    let req = try client.makeCreateJobRequest(
        accessToken: "jwt-token-123",
        idempotencyKey: "idem-ios-1",
        projectId: "proj-1",
        ingestMode: .srtAudio,
        proxyObjectKey: "tenants/t1/proxies/p1.aac",
        language: "my",
        sourceDurationMs: 7_200_000
    )
    #expect(req.httpMethod == "POST")
    #expect(req.value(forHTTPHeaderField: "Authorization") == "Bearer jwt-token-123")
    #expect(req.value(forHTTPHeaderField: "Idempotency-Key") == "idem-ios-1")
    #expect(req.url?.absoluteString == "https://api.recapstudio.example/v1/jobs")
}
