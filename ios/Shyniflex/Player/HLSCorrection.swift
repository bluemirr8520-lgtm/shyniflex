import AVFoundation
import CoreImage
import Metal
import SwiftUI

/// HLS cannot use AVPlayerItem.videoComposition. Read the same decoder's output
/// and draw only the video plane. AVPlayerLayer remains available underneath.
@MainActor
struct HLSCorrection: View {
    @ObservedObject var picture: PlaybackPicture
    @ObservedObject var captions: PlaybackCaptions
    let fill: Bool

    var body: some View {
        if let item = picture.hlsItem, !captions.showingEmbedded {
            HLSCanvas(item: item, tuning: picture.tuning, fill: fill, bypass: picture.bypass)
                .id(ObjectIdentifier(item))
        }
    }
}

private struct HLSCanvas: UIViewRepresentable {
    let item: AVPlayerItem
    let tuning: PictureTuning
    let fill: Bool
    let bypass: (AVPlayerItem) -> Void

    func makeUIView(context: Context) -> HLSFrameView {
        let view = HLSFrameView()
        view.start(item, bypass: bypass)
        return view
    }

    func updateUIView(_ view: HLSFrameView, context: Context) {
        view.tuning = tuning
        view.fill = fill
    }

    static func dismantleUIView(_ view: HLSFrameView, coordinator: ()) { view.stop() }
}

private final class HLSFrameView: UIView {
    var tuning = PictureTuning()
    var fill = false { didSet { if oldValue != fill { setNeedsLayout() } } }
    private let output = AVPlayerItemVideoOutput(pixelBufferAttributes: nil)
    private let metal = CAMetalLayer()
    private let capacity = DispatchSemaphore(value: 2)
    private let colorSpace = CGColorSpaceCreateDeviceRGB()
    private var item: AVPlayerItem?
    private var queue: MTLCommandQueue?
    private var context: CIContext?
    private var link: CADisplayLink?
    private var fallback: ((AVPlayerItem) -> Void)?
    private var recent: CIImage?
    private var rendered: PictureTuning?
    private var frameTime = CMTime.invalid
    private var waitingSince: CFTimeInterval?

    func start(_ item: AVPlayerItem, bypass: @escaping (AVPlayerItem) -> Void) {
        guard let device = MTLCreateSystemDefaultDevice(), let queue = device.makeCommandQueue() else {
            DispatchQueue.main.async { bypass(item) }
            return
        }
        self.item = item
        fallback = bypass
        self.queue = queue
        context = CIContext(mtlDevice: device, options: [.cacheIntermediates: false])
        clipsToBounds = true
        metal.device = device
        metal.framebufferOnly = false
        metal.opacity = 0
        layer.addSublayer(metal)
        item.add(output)
        let timer = CADisplayLink(target: self, selector: #selector(presentVideoFrame(_:)))
        timer.preferredFramesPerSecond = 60
        timer.add(to: .main, forMode: .common)
        link = timer
    }

    func stop() {
        link?.invalidate()
        link = nil
        item?.remove(output)
        item = nil
        recent = nil
        metal.removeFromSuperlayer()
        fallback = nil
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard let size = recent?.extent.size, size.width > 0, size.height > 0 else { return }
        let sx = bounds.width / size.width, sy = bounds.height / size.height
        let scale = fill ? max(sx, sy) : min(sx, sy)
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        metal.bounds = CGRect(origin: .zero, size: CGSize(width: scale * size.width, height: scale * size.height))
        metal.position = CGPoint(x: bounds.midX, y: bounds.midY)
        metal.drawableSize = size
        CATransaction.commit()
    }

    @objc private func presentVideoFrame(_ link: CADisplayLink) {
        guard let item, let context, let queue, window != nil, !bounds.isEmpty,
              UIApplication.shared.applicationState == .active, item.status == .readyToPlay else { return }
        let time = output.itemTime(forHostTime: link.targetTimestamp)
        guard time.isNumeric else { return }
        if output.hasNewPixelBuffer(forItemTime: time),
           let buffer = output.copyPixelBuffer(forItemTime: time, itemTimeForDisplay: nil) {
            if let transfer = CVBufferCopyAttachment(buffer, kCVImageBufferTransferFunctionKey, nil) as? String,
               transfer == (kCVImageBufferTransferFunction_ITU_R_2100_HLG as String) ||
               transfer == (kCVImageBufferTransferFunction_SMPTE_ST_2084_PQ as String) {
                fallback?(item)
                return
            }
            let frame = CIImage(cvPixelBuffer: buffer)
            if frame.extent.size != recent?.extent.size { setNeedsLayout() }
            recent = frame
            frameTime = time
            rendered = nil
            waitingSince = nil
        } else if !frameTime.isNumeric || abs(time.seconds - frameTime.seconds) > 0.35 {
            // Let the system layer show through during a seek or a stalled output.
            metal.opacity = 0
            if waitingSince == nil { waitingSince = time.seconds }
            if let start = waitingSince, time.seconds - start > 2 { fallback?(item) }
            return
        }
        guard let recent, rendered != tuning, capacity.wait(timeout: .now()) == .success else { return }
        layoutIfNeeded()
        guard let command = queue.makeCommandBuffer(), let drawable = metal.nextDrawable() else {
            capacity.signal()
            fallback?(item)
            return
        }
        let image = tuning.render(recent)
        context.render(image, to: drawable.texture, commandBuffer: command,
                       bounds: image.extent, colorSpace: colorSpace)
        command.present(drawable)
        command.addCompletedHandler { [weak self, capacity] result in
            capacity.signal()
            if result.status == .error {
                DispatchQueue.main.async { [weak self] in
                    if let self, let source = self.item { self.fallback?(source) }
                }
            }
        }
        command.commit()
        rendered = tuning
        if metal.opacity == 0 { metal.opacity = 1 }
    }
}
