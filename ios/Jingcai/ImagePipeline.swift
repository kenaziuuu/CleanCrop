import Foundation
import CoreGraphics
import ImageIO
import Photos
import UIKit
import UniformTypeIdentifiers

struct PhotoInput: Identifiable {
    enum Source {
        case library(PHAsset)
        case file(URL)
    }

    let id: String
    let source: Source
    let isScreenshot: Bool

    init(_ asset: PHAsset) {
        id = asset.localIdentifier
        source = .library(asset)
        isScreenshot = asset.mediaSubtypes.contains(.photoScreenshot)
    }

    init(file: URL, id: String) {
        self.id = id
        source = .file(file)
        isScreenshot = false
    }
}

enum ImageProblem: LocalizedError {
    case unreadable
    case invalidCrop
    case encoding

    var errorDescription: String? {
        switch self {
        case .unreadable: return "无法读取原图。"
        case .invalidCrop: return "裁剪范围已超出原图。"
        case .encoding: return "无法生成 PNG 图片。"
        }
    }
}

enum ImagePipeline {
    private static let thumbnails = PHCachingImageManager()

    static func fetchLibrary() -> [PhotoInput] {
        let settings = PHFetchOptions()
        settings.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        let assets = PHAsset.fetchAssets(with: .image, options: settings)
        var input: [PhotoInput] = []
        input.reserveCapacity(assets.count)
        assets.enumerateObjects { asset, _, _ in input.append(PhotoInput(asset)) }
        return input
    }

    static func rawData(_ input: PhotoInput) async throws -> Data {
        switch input.source {
        case .file(let url):
            return try await Task.detached(priority: .userInitiated) { try Data(contentsOf: url) }.value
        case .library(let asset):
            return try await withCheckedThrowingContinuation { continuation in
                let settings = PHImageRequestOptions()
                settings.version = .current
                settings.deliveryMode = .highQualityFormat
                settings.isNetworkAccessAllowed = true
                PHImageManager.default().requestImageDataAndOrientation(for: asset, options: settings) {
                    data, _, _, info in
                    if info?[PHImageResultIsDegradedKey] as? Bool == true { return }
                    if let data { continuation.resume(returning: data) }
                    else { continuation.resume(throwing: info?[PHImageErrorKey] as? Error ?? ImageProblem.unreadable) }
                }
            }
        }
    }

    static func galleryImage(_ input: PhotoInput, pixels: Int) async -> UIImage? {
        switch input.source {
        case .file(let url):
            return try? await Task.detached(priority: .utility) {
                let data = try Data(contentsOf: url)
                return UIImage(cgImage: try decode(data, limit: pixels))
            }.value
        case .library(let asset):
            let size = CGSize(width: pixels, height: pixels)
            return await withCheckedContinuation { continuation in
                let options = PHImageRequestOptions()
                options.resizeMode = .fast
                options.deliveryMode = .highQualityFormat
                options.isNetworkAccessAllowed = true
                thumbnails.requestImage(for: asset, targetSize: size, contentMode: .aspectFill,
                                       options: options) { image, info in
                    if info?[PHImageResultIsDegradedKey] as? Bool == true { return }
                    continuation.resume(returning: image)
                }
            }
        }
    }

    static func preview(_ input: PhotoInput) async throws -> CGImage {
        let data = try await rawData(input)
        return try await Task.detached(priority: .userInitiated) { try decode(data, limit: 1920) }.value
    }

    static func decode(_ data: Data, limit: Int? = nil) throws -> CGImage {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int,
              let height = properties[kCGImagePropertyPixelHeight] as? Int,
              width > 0, height > 0 else { throw ImageProblem.unreadable }
        let size = min(limit ?? max(width, height), max(width, height))
        let options = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: size,
            kCGImageSourceShouldCacheImmediately: true
        ] as [CFString: Any]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
            throw ImageProblem.unreadable
        }
        return image
    }

    static func bounds(_ image: CGImage) -> PixelRect {
        PixelRect(0, 0, image.width, image.height)
    }

    static func slice(_ image: CGImage, _ area: PixelRect) throws -> CGImage {
        guard bounds(image).contains(area), let cropped = image.cropping(to: area.cgRect) else {
            throw ImageProblem.invalidCrop
        }
        return cropped
    }

    static func suggest(_ image: CGImage, region: PixelRect? = nil) throws -> PixelRect {
        let area = region ?? bounds(image)
        let target = try region.map { try slice(image, $0) } ?? image
        let factor = min(1, 2560.0 / Double(max(target.width, target.height)))
        let width = max(1, Int((Double(target.width) * factor).rounded()))
        let height = max(1, Int((Double(target.height) * factor).rounded()))
        var pixels = [UInt32](repeating: 0, count: width * height)
        let didDraw = pixels.withUnsafeMutableBytes { buffer -> Bool in
            guard let context = CGContext(data: buffer.baseAddress, width: width, height: height,
                                          bitsPerComponent: 8, bytesPerRow: width * 4,
                                          space: CGColorSpaceCreateDeviceRGB(),
                                          bitmapInfo: CGBitmapInfo.byteOrder32Little.rawValue |
                                            CGImageAlphaInfo.premultipliedFirst.rawValue) else { return false }
            context.interpolationQuality = .high
            context.draw(target, in: CGRect(x: 0, y: 0, width: width, height: height))
            return true
        }
        guard didDraw else { throw ImageProblem.unreadable }
        let rect = CropEngine.detect(pixels, width: width, height: height, local: region != nil)
        func scale(_ value: Int, _ from: Int, _ to: Int) -> Int {
            Int((Double(value) * Double(to) / Double(from)).rounded())
        }
        return PixelRect(area.left + scale(rect.left, width, area.width),
                         area.top + scale(rect.top, height, area.height),
                         area.left + scale(rect.right, width, area.width),
                         area.top + scale(rect.bottom, height, area.height))
    }

    static func png(_ image: CGImage, crop: PixelRect) throws -> Data {
        let cropped = try slice(image, crop)
        let output = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(
            output as CFMutableData, UTType.png.identifier as CFString, 1, nil
        ) else { throw ImageProblem.encoding }
        CGImageDestinationAddImage(destination, cropped, nil)
        guard CGImageDestinationFinalize(destination) else { throw ImageProblem.encoding }
        return output as Data
    }
}
