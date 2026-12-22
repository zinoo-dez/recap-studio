import SwiftUI

public struct RecapStudioView: View {
    private let title: String
    private let sourceSummary: String
    private let aspectRatio: AspectRatio
    private let thermalState: ThermalPolicyState
    private let segments: [AlignedSegment]
    private let onStartExport: () -> Void

    private let studioCanvas = Color(red: 11 / 255, green: 13 / 255, blue: 16 / 255)
    private let studioSurface = Color(red: 20 / 255, green: 24 / 255, blue: 31 / 255)
    private let studioBorder = Color(red: 42 / 255, green: 50 / 255, blue: 64 / 255)
    private let studioCrimson = Color(red: 225 / 255, green: 29 / 255, blue: 72 / 255)

    public init(
        title: String,
        sourceSummary: String,
        aspectRatio: AspectRatio,
        thermalState: ThermalPolicyState,
        segments: [AlignedSegment],
        onStartExport: @escaping () -> Void
    ) {
        self.title = title
        self.sourceSummary = sourceSummary
        self.aspectRatio = aspectRatio
        self.thermalState = thermalState
        self.segments = segments
        self.onStartExport = onStartExport
    }

    public var body: some View {
        VStack(spacing: 12) {
            HStack(spacing: 12) {
                Image(systemName: "film")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(.white)
                    .frame(width: 36, height: 36)
                    .background(studioCrimson, in: RoundedRectangle(cornerRadius: 8))

                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(.white)
                        .lineLimit(1)
                    Text(sourceSummary)
                        .font(.system(size: 12, design: .monospaced))
                        .foregroundStyle(.gray)
                        .lineLimit(1)
                }
                Spacer()
            }

            HStack {
                Label(
                    "VideoToolbox 4K • \(Int(aspectRatio.renderSize.width))x\(Int(aspectRatio.renderSize.height))",
                    systemImage: "shield"
                )
                .font(.system(size: 12, weight: .medium))
                .foregroundStyle(.white)
                Spacer()
                Text(thermalState == .throttleRequired ? "Cooling Pause" : "Thermal OK")
                    .font(.system(size: 12, design: .monospaced))
                    .foregroundStyle(.gray)
            }
            .padding(12)
            .background(studioSurface, in: RoundedRectangle(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).stroke(studioBorder, lineWidth: 1))

            ScrollView {
                LazyVStack(spacing: 10) {
                    ForEach(segments) { seg in
                        VStack(alignment: .leading, spacing: 6) {
                            Text("#\(seg.sequenceIndex) • \(String(format: "%.1fs", Double(seg.ttsDurationMs) / 1000.0))")
                                .font(.system(size: 11, design: .monospaced))
                                .foregroundStyle(.gray)
                            Text(seg.narrationText)
                                .font(.system(size: 14))
                                .lineSpacing(6)
                                .foregroundStyle(.white)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .padding(12)
                        .background(studioSurface, in: RoundedRectangle(cornerRadius: 12))
                        .overlay(RoundedRectangle(cornerRadius: 12).stroke(studioBorder, lineWidth: 1))
                    }
                }
            }

            Button(action: onStartExport) {
                Label("Export Local 4K Recap", systemImage: "arrow.down.circle")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(.white)
                    .frame(maxWidth: .infinity)
                    .frame(height: 48)
                    .background(studioCrimson, in: RoundedRectangle(cornerRadius: 10))
            }
            .disabled(thermalState == .throttleRequired)
        }
        .padding(16)
        .background(studioCanvas.ignoresSafeArea())
    }
}
