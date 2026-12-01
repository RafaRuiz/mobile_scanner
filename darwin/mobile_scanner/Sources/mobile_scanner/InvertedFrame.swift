//
//  InvertedFrame.swift
//  mobile_scanner
//
//  Fork (RafaRuiz/mobile_scanner): the colour-inverted frames of `alternateInvertedFrames`.
//

import Accelerate
import CoreGraphics
import CoreImage
import CoreVideo

/// One Core Image context for the whole plugin, without colour management, so CIColorInvert gives 255 - x on the
/// stored values, as the vImage path below does. Creating a context is expensive; CIContext is thread-safe. Lazy: only
/// a frame that is not BGRA uses it.
let sharedCIContext: CIContext = CIContext(options: [.workingColorSpace: NSNull(), .outputColorSpace: NSNull()])

/// Makes the colour-inverted copy of a camera frame, which Vision reads on every other analyzed frame
/// (`alternateInvertedFrames`: normal, inverted, normal, ...), so white-on-black codes such as laser-marked DataMatrix
/// are read as well as normal ones, without choosing one up front.
///
/// The inversion is 255 - x on every 8-bit value, done with a vImage table lookup on the CPU, straight from the frame
/// into a pixel buffer from a reused pool: no Core Image render and no allocation per frame once the pool exists.
/// A BGRA frame (what the plugin asks the camera for) inverts B, G and R and keeps alpha; a 4:2:0 bi-planar frame
/// inverts the luma and gets neutral chroma (Vision reads the luminance), as the Android side does. Any other format
/// goes through Core Image.
///
/// 255 - x and not CIColorInvert's linear-light table (128 -> 229), which the fork used with ML Kit: on the corpus,
/// Vision reads more white-on-black DataMatrix with 255 - x (446 vs 432 of 468 frames, none lost).
///
/// Not thread-safe: use it from one queue (the plugin uses the queue that delivers the camera frames).
final class InvertedFrameMaker {
    /// 255 - x for every 8-bit value.
    static let invertTable: [Pixel_8] = (0..<256).map { (value: Int) -> Pixel_8 in Pixel_8(255 - value) }

    private var pool: CVPixelBufferPool?
    private var poolFormat: OSType = 0
    private var poolWidth: Int = 0
    private var poolHeight: Int = 0

    /// The colour-inverted copy of `frame`, in a pixel buffer of the same size and format. Nil if it can't be made.
    func invertedCopy(of frame: CVPixelBuffer) -> CVPixelBuffer? {
        let format: OSType = CVPixelBufferGetPixelFormatType(frame)
        guard let output: CVPixelBuffer = makeBuffer(like: frame, format: format) else {
            return nil
        }
        let inverted: Bool
        switch format {
        case kCVPixelFormatType_32BGRA:
            inverted = invertBGRA(frame, into: output)
        case kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange:
            inverted = invertBiPlanar(frame, into: output)
        default:
            inverted = false
        }
        if inverted {
            return output
        }
        sharedCIContext.render(CIImage(cvPixelBuffer: frame).applyingFilter("CIColorInvert"), to: output)
        return output
    }

    /// BGRA in memory: B, G and R go through the table, alpha stays as it is.
    private func invertBGRA(_ frame: CVPixelBuffer, into output: CVPixelBuffer) -> Bool {
        return withLockedPlanes(frame, output) { () -> Bool in
            guard var source: vImage_Buffer = InvertedFrameMaker.buffer(frame, plane: nil),
                  var target: vImage_Buffer = InvertedFrameMaker.buffer(output, plane: nil) else {
                return false
            }
            // vImage names the channels A, R, G, B by position; in BGRA memory those are B, G, R, A. The first three
            // go through the table, the fourth (alpha) is kept.
            let error: vImage_Error = InvertedFrameMaker.invertTable.withUnsafeBufferPointer { (table: UnsafeBufferPointer<Pixel_8>) -> vImage_Error in
                vImageTableLookUp_ARGB8888(&source, &target, table.baseAddress, table.baseAddress, table.baseAddress, nil,
                                           vImage_Flags(kvImageNoFlags))
            }
            return error == kvImageNoError
        }
    }

    /// 4:2:0 bi-planar: the luma plane goes through the table, the chroma plane becomes neutral (128).
    private func invertBiPlanar(_ frame: CVPixelBuffer, into output: CVPixelBuffer) -> Bool {
        return withLockedPlanes(frame, output) { () -> Bool in
            guard CVPixelBufferGetPlaneCount(frame) == 2, CVPixelBufferGetPlaneCount(output) == 2,
                  var source: vImage_Buffer = InvertedFrameMaker.buffer(frame, plane: 0),
                  var target: vImage_Buffer = InvertedFrameMaker.buffer(output, plane: 0),
                  let chroma: UnsafeMutableRawPointer = CVPixelBufferGetBaseAddressOfPlane(output, 1) else {
                return false
            }
            let error: vImage_Error = InvertedFrameMaker.invertTable.withUnsafeBufferPointer { (table: UnsafeBufferPointer<Pixel_8>) -> vImage_Error in
                guard let base: UnsafePointer<Pixel_8> = table.baseAddress else {
                    return vImage_Error(kvImageNullPointerArgument)
                }
                return vImageTableLookUp_Planar8(&source, &target, base, vImage_Flags(kvImageNoFlags))
            }
            memset(chroma, 128, CVPixelBufferGetBytesPerRowOfPlane(output, 1) * CVPixelBufferGetHeightOfPlane(output, 1))
            return error == kvImageNoError
        }
    }

    /// Runs `body` with `frame` locked for reading and `output` for writing.
    private func withLockedPlanes(_ frame: CVPixelBuffer, _ output: CVPixelBuffer, _ body: () -> Bool) -> Bool {
        guard CVPixelBufferLockBaseAddress(frame, .readOnly) == kCVReturnSuccess else {
            return false
        }
        defer { CVPixelBufferUnlockBaseAddress(frame, .readOnly) }
        guard CVPixelBufferLockBaseAddress(output, []) == kCVReturnSuccess else {
            return false
        }
        defer { CVPixelBufferUnlockBaseAddress(output, []) }
        return body()
    }

    /// The vImage view of a locked pixel buffer, or of one of its planes.
    private static func buffer(_ pixelBuffer: CVPixelBuffer, plane: Int?) -> vImage_Buffer? {
        if let plane: Int = plane {
            guard let base: UnsafeMutableRawPointer = CVPixelBufferGetBaseAddressOfPlane(pixelBuffer, plane) else {
                return nil
            }
            return vImage_Buffer(data: base, height: vImagePixelCount(CVPixelBufferGetHeightOfPlane(pixelBuffer, plane)),
                                 width: vImagePixelCount(CVPixelBufferGetWidthOfPlane(pixelBuffer, plane)),
                                 rowBytes: CVPixelBufferGetBytesPerRowOfPlane(pixelBuffer, plane))
        }
        guard let base: UnsafeMutableRawPointer = CVPixelBufferGetBaseAddress(pixelBuffer) else {
            return nil
        }
        return vImage_Buffer(data: base, height: vImagePixelCount(CVPixelBufferGetHeight(pixelBuffer)),
                             width: vImagePixelCount(CVPixelBufferGetWidth(pixelBuffer)),
                             rowBytes: CVPixelBufferGetBytesPerRow(pixelBuffer))
    }

    /// A pixel buffer like `frame`, from a pool that is made again only when the frame size or format changes.
    private func makeBuffer(like frame: CVPixelBuffer, format: OSType) -> CVPixelBuffer? {
        let width: Int = CVPixelBufferGetWidth(frame)
        let height: Int = CVPixelBufferGetHeight(frame)
        if pool == nil || poolFormat != format || poolWidth != width || poolHeight != height {
            let attributes: [String: Any] = [
                kCVPixelBufferPixelFormatTypeKey as String: format,
                kCVPixelBufferWidthKey as String: width,
                kCVPixelBufferHeightKey as String: height,
                kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any](),
            ]
            var newPool: CVPixelBufferPool?
            guard CVPixelBufferPoolCreate(kCFAllocatorDefault, nil, attributes as CFDictionary, &newPool) == kCVReturnSuccess else {
                return nil
            }
            pool = newPool
            poolFormat = format
            poolWidth = width
            poolHeight = height
        }
        guard let pool: CVPixelBufferPool = pool else {
            return nil
        }
        var buffer: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &buffer) == kCVReturnSuccess else {
            return nil
        }
        return buffer
    }
}

extension CIImage {
    /// Fork: the image colour-inverted as 255 - x on its sRGB values, like ``InvertedFrameMaker``, inside a
    /// colour-managed Core Image pipeline (which would otherwise invert in linear light).
    func invertedForBarcodes() -> CIImage {
        return applyingFilter("CILinearToSRGBToneCurve")
            .applyingFilter("CIColorInvert")
            .applyingFilter("CISRGBToneCurveToLinear")
    }
}
