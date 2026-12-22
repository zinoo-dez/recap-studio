import SwiftUI
import UniformTypeIdentifiers

/// SwiftUI iOS App Shell integrating security-scoped 4K file import, thermal monitoring,
/// and `AVHardwareEngine` Virtual Splitting export.
public struct RecapStudioAppShell: View {
    @State private var showFileImporter = false
    @State private var selectedMovieURL: URL?
    @State private var statusText = "Tap Export to Pick Local 4K Movie"

    private let engine = AVHardwareEngine()
    private let sampleSegments: [AlignedSegment] = [
        AlignedSegment(
            sequenceIndex: 1,
            sourceStartMs: 120_000,
            sourceEndMs: 132_400,
            outputStartMs: 0,
            outputEndMs: 12_400,
            ttsDurationMs: 12_400,
            audioRef: "seg_0001.aac",
            narrationText: "ဇာတ်လမ်းအစမှာပဲ အဓိကဇာတ်ကောင်ဟာ စွန့်ပစ်ဂိုဒေါင်ထဲ ဝင်လာပါတယ်။"
        ),
    ]

    public init() {}

    public var body: some View {
        RecapStudioView(
            title: "RecapStudio iOS",
            sourceSummary: statusText,
            aspectRatio: .portrait9x16,
            thermalState: engine.currentThermalState(),
            segments: sampleSegments,
            onStartExport: {
                if selectedMovieURL == nil {
                    showFileImporter = true
                } else {
                    statusText = "VideoToolbox 4K Virtual Export Ready"
                }
            }
        )
        .fileImporter(
            isPresented: $showFileImporter,
            allowedContentTypes: [.movie, .mpeg4Movie],
            allowsMultipleSelection: false
        ) { result in
            switch result {
            case .success(let urls):
                if let url = urls.first {
                    selectedMovieURL = url
                    statusText = "Selected: \(url.lastPathComponent)"
                }
            case .failure(let err):
                statusText = "Import failed: \(err.localizedDescription)"
            }
        }
    }
}
