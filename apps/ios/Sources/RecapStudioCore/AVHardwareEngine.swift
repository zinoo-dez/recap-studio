import AVFoundation
import CoreGraphics
import Foundation

public enum ThermalPolicyState: String, Sendable {
    case nominal
    case moderate
    case throttleRequired
}

public enum AVEngineError: Error, Equatable {
    case invalidSourceBounds
    case thermalThrottleActive
    case missingVideoTrack
}

/// Hardware-accelerated `AVFoundation` + `VideoToolbox` engine for local 2-5h 4K (7-12GB) files.
public struct AVHardwareEngine: Sendable {
    public init() {}

    public func currentThermalState() -> ThermalPolicyState {
        switch ProcessInfo.processInfo.thermalState {
        case .nominal:
            return .nominal
        case .fair:
            return .moderate
        case .serious, .critical:
            return .throttleRequired
        @unknown default:
            return .moderate
        }
    }

    /// Selects the optimal hardware `AVAssetExportSession` preset for tiny proxy extraction.
    public func proxyExportPreset(for mode: IngestMode) -> String {
        switch mode {
        case .srtAudio:
            return AVAssetExportPresetAppleM4A
        case .visualProxy:
            return AVAssetExportPreset640x480
        }
    }

    /// Computes a deterministic `CGAffineTransform` for copyright-safe framing (aspect fill,
    /// subtle zoom factor, and optional horizontal mirror flip).
    public func copyrightSafeTransform(
        naturalSize: CGSize,
        targetSize: CGSize,
        clip: RenderClip
    ) -> CGAffineTransform {
        let baseScale = max(
            targetSize.width / max(naturalSize.width, 1),
            targetSize.height / max(naturalSize.height, 1)
        )
        let zoom = CGFloat(max(1.0, min(1.25, clip.zoomFactor)))
        let finalScale = baseScale * zoom

        let scaledWidth = naturalSize.width * finalScale
        let scaledHeight = naturalSize.height * finalScale
        let dx = (targetSize.width - scaledWidth) / 2.0
        let dy = (targetSize.height - scaledHeight) / 2.0

        var transform = CGAffineTransform(scaleX: finalScale, y: finalScale)
        if clip.horizontalFlip {
            transform = transform.scaledBy(x: -1.0, y: 1.0)
            transform = transform.translatedBy(x: -naturalSize.width, y: 0)
        }
        return transform.concatenating(CGAffineTransform(translationX: dx, y: dy))
    }

    /// Builds a hardware-ready `CMTimeRange` from millisecond bounds with strict validation.
    public func timeRange(for clip: RenderClip) throws -> CMTimeRange {
        guard clip.sourceEndMs > clip.sourceStartMs, clip.sourceStartMs >= 0 else {
            throw AVEngineError.invalidSourceBounds
        }
        let start = CMTime(value: clip.sourceStartMs, timescale: 1000)
        let duration = CMTime(value: clip.sourceEndMs - clip.sourceStartMs, timescale: 1000)
        return CMTimeRange(start: start, duration: duration)
    }
}
