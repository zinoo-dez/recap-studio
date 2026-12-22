import CoreGraphics
import Foundation

public enum AspectRatio: String, Codable, Sendable {
    case landscape16x9 = "16:9"
    case portrait9x16 = "9:16"

    public var renderSize: CGSize {
        switch self {
        case .landscape16x9:
            return CGSize(width: 1920, height: 1080)
        case .portrait9x16:
            return CGSize(width: 1080, height: 1920)
        }
    }
}

public enum IngestMode: String, Codable, Sendable {
    case srtAudio = "srt_audio"
    case visualProxy = "visual_proxy"
}

public struct RenderClip: Codable, Sendable, Equatable {
    public let clipId: String
    public let segmentSequenceIndex: Int
    public let subCutIndex: Int
    public let sourceStartMs: Int64
    public let sourceEndMs: Int64
    public let outputStartMs: Int64
    public let outputEndMs: Int64
    public let playbackSpeed: Double
    public let horizontalFlip: Bool
    public let zoomFactor: Double
    public let brightnessShift: Double
    public let sourceAudioGainDb: Double

    enum CodingKeys: String, CodingKey {
        case clipId = "clip_id"
        case segmentSequenceIndex = "segment_sequence_index"
        case subCutIndex = "sub_cut_index"
        case sourceStartMs = "source_start_ms"
        case sourceEndMs = "source_end_ms"
        case outputStartMs = "output_start_ms"
        case outputEndMs = "output_end_ms"
        case playbackSpeed = "playback_speed"
        case horizontalFlip = "horizontal_flip"
        case zoomFactor = "zoom_factor"
        case brightnessShift = "brightness_shift"
        case sourceAudioGainDb = "source_audio_gain_db"
    }
}

public struct AlignedSegment: Codable, Sendable, Identifiable, Equatable {
    public var id: Int { sequenceIndex }
    public let sequenceIndex: Int
    public let sourceStartMs: Int64
    public let sourceEndMs: Int64
    public let outputStartMs: Int64
    public let outputEndMs: Int64
    public let ttsDurationMs: Int64
    public let audioRef: String
    public let narrationText: String

    enum CodingKeys: String, CodingKey {
        case sequenceIndex = "sequence_index"
        case sourceStartMs = "source_start_ms"
        case sourceEndMs = "source_end_ms"
        case outputStartMs = "output_start_ms"
        case outputEndMs = "output_end_ms"
        case ttsDurationMs = "tts_duration_ms"
        case audioRef = "audio_ref"
        case narrationText = "narration_text"
    }
}

public struct AlignedTimeline: Codable, Sendable, Equatable {
    public let title: String
    public let language: String
    public let totalSourceDurationMs: Int64
    public let totalOutputDurationMs: Int64
    public let segments: [AlignedSegment]

    enum CodingKeys: String, CodingKey {
        case title
        case language
        case totalSourceDurationMs = "total_source_duration_ms"
        case totalOutputDurationMs = "total_output_duration_ms"
        case segments
    }
}

public struct RenderPlan: Codable, Sendable, Equatable {
    public let timeline: AlignedTimeline
    public let renderClips: [RenderClip]
    public let subtitleContent: String

    enum CodingKeys: String, CodingKey {
        case timeline
        case renderClips = "render_clips"
        case subtitleContent = "subtitle_content"
    }
}

public enum RecapCoreBridge {
    public static func decodeRenderPlan(from jsonData: Data) throws -> RenderPlan {
        try JSONDecoder().decode(RenderPlan.self, from: jsonData)
    }

    public static func estimateCredits(mode: IngestMode, sourceDurationMs: Int64) -> Int64 {
        guard sourceDurationMs > 0 else { return 0 }
        let mins = (sourceDurationMs + 59_999) / 60_000
        switch mode {
        case .srtAudio:
            return max(5, (mins + 4) / 5)
        case .visualProxy:
            return max(10, (mins + 1) / 2)
        }
    }
}
