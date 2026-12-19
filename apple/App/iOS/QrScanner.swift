// The camera half of "scan a pairing link" (s3-apple-app). AVFoundation only: no Vision, no network, no analytics. The camera is used only while this sheet is
// open (the person tapped Scan), and the only thing read from it is the text of one QR code, which goes to the same preview as a pasted link.
//
// NEEDS-DEVICE-VALIDATION: a simulator has no camera, so this path is compiled in CI and never run. Pasting a link is the simulator path.
import AVFoundation
import SwiftUI
import UIKit

struct QrScannerSheet: View {
    let onFound: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var denied = false

    var body: some View {
        NavigationStack {
            ZStack {
                QrScannerRepresentable(onFound: { text in
                    onFound(text)
                    dismiss()
                }, onUnavailable: { denied = true })
                .ignoresSafeArea()
                if denied {
                    VStack(spacing: HyleSeam.space3) {
                        BodyText("No camera is available here, or the camera was not allowed. Paste the pairing link instead.")
                            .accessibilityIdentifier("mesh.scan.unavailable")
                        Button("Close") { dismiss() }
                            .accessibilityIdentifier("mesh.scan.close")
                    }
                    .padding(HyleSeam.space4)
                    .background(HyleSeam.surface)
                }
            }
            .navigationTitle("Scan")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } } }
        }
    }
}

private struct QrScannerRepresentable: UIViewControllerRepresentable {
    let onFound: (String) -> Void
    let onUnavailable: () -> Void

    func makeUIViewController(context: Context) -> ScannerViewController {
        let vc = ScannerViewController()
        vc.onFound = onFound
        vc.onUnavailable = onUnavailable
        return vc
    }

    func updateUIViewController(_ uiViewController: ScannerViewController, context: Context) {}
}

final class ScannerViewController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onFound: ((String) -> Void)?
    var onUnavailable: (() -> Void)?
    private let session = AVCaptureSession()
    private var preview: AVCaptureVideoPreviewLayer?
    private var delivered = false

    override func viewDidLoad() {
        super.viewDidLoad()
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized: configure()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] ok in
                DispatchQueue.main.async { if ok { self?.configure() } else { self?.onUnavailable?() } }
            }
        default: onUnavailable?()
        }
    }

    private func configure() {
        guard let device = AVCaptureDevice.default(for: .video), let input = try? AVCaptureDeviceInput(device: device), session.canAddInput(input) else {
            onUnavailable?()
            return
        }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else { onUnavailable?(); return }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]
        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = view.bounds
        view.layer.addSublayer(layer)
        preview = layer
        DispatchQueue.global(qos: .userInitiated).async { [session] in session.startRunning() }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        preview?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if session.isRunning { session.stopRunning() }
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject], from connection: AVCaptureConnection) {
        guard !delivered, let obj = metadataObjects.first as? AVMetadataMachineReadableCodeObject, obj.type == .qr, let text = obj.stringValue else { return }
        delivered = true
        session.stopRunning()
        onFound?(text)
    }
}
