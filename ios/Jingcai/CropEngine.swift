import Foundation

struct PixelRect: Codable, Equatable {
    var left: Int
    var top: Int
    var right: Int
    var bottom: Int

    init(_ left: Int, _ top: Int, _ right: Int, _ bottom: Int) {
        self.left = left
        self.top = top
        self.right = right
        self.bottom = bottom
    }

    var width: Int { right - left }
    var height: Int { bottom - top }
    var cgRect: CGRect { CGRect(x: left, y: top, width: width, height: height) }
    var sizeLabel: String { "\(width) × \(height) px" }

    func contains(_ other: PixelRect) -> Bool {
        other.width > 0 && other.height > 0 &&
            other.left >= left && other.top >= top && other.right <= right && other.bottom <= bottom
    }
}

struct CropEdges: OptionSet {
    let rawValue: Int
    static let left = CropEdges(rawValue: 1)
    static let top = CropEdges(rawValue: 2)
    static let right = CropEdges(rawValue: 4)
    static let bottom = CropEdges(rawValue: 8)
    static let move = CropEdges(rawValue: 16)
    static let horizontal: CropEdges = [.left, .right]
    static let vertical: CropEdges = [.top, .bottom]
}

extension PixelRect {
    func adjusted(_ edges: CropEdges, dx: Int, dy: Int, in bounds: PixelRect) -> PixelRect {
        func clamp(_ value: Int, _ min: Int, _ max: Int) -> Int { Swift.max(min, Swift.min(max, value)) }
        var next = self
        if edges == .move {
            let x = clamp(dx, bounds.left - left, bounds.right - right)
            let y = clamp(dy, bounds.top - top, bounds.bottom - bottom)
            return PixelRect(left + x, top + y, right + x, bottom + y)
        }
        if edges.contains(.left) { next.left = clamp(left + dx, bounds.left, right - 1) }
        if edges.contains(.right) { next.right = clamp(right + dx, left + 1, bounds.right) }
        if edges.contains(.top) { next.top = clamp(top + dy, bounds.top, bottom - 1) }
        if edges.contains(.bottom) { next.bottom = clamp(bottom + dy, top + 1, bounds.bottom) }
        return next
    }
}

enum CropEngine {
    static func detect(_ pixels: [UInt32], width: Int, height: Int, local: Bool) -> PixelRect {
        if local { return matteBounds(pixels, width: width, height: height) }
        let rows = Profile(pixels, width, height, rows: true, cross: 0..<width)
        var vertical = rows.select(minimum: max(height / 6, width / 3))
        let columns = Profile(pixels, width, height, rows: false, cross: vertical)
        var horizontal = columns.select(minimum: width / 2)
        if vertical != 0..<height { horizontal = columns.removeFringe(horizontal) }
        if horizontal != 0..<width {
            let inner = Profile(pixels, width, height, rows: true, cross: horizontal)
            vertical = inner.removeFringe(vertical)
        }
        return PixelRect(horizontal.lowerBound, vertical.lowerBound, horizontal.upperBound, vertical.upperBound)
    }

    private static func matteBounds(_ pixels: [UInt32], width: Int, height: Int) -> PixelRect {
        func inset(_ origin: Int, _ step: Int, _ depth: Int, _ span: Int, _ across: Int) -> Int {
            guard depth >= 8, span >= 8 else { return 0 }
            let samples = min(span, 192)
            let offsets = (0..<samples).map { $0 * (span - 1) / (samples - 1) * across }
            let candidates = [samples / 2, samples / 5, samples * 4 / 5]
            guard let reference = candidates.map({ pixels[origin + offsets[$0]] }).first(where: { color in
                offsets.filter { distance(color, pixels[origin + $0], alpha: true) <= 15 }.count * 100 >= samples * 88
            }) else { return 0 }
            let minimum = max(4, (samples * 14 + 99) / 100)
            let limit = min(depth - 8, depth * 4 / 5)
            guard limit > 0 else { return 0 }
            for line in 1...limit {
                let index = origin + line * step
                var changed = 0
                var sharp = 0
                for offset in offsets {
                    let sample = pixels[index + offset]
                    guard distance(reference, sample, alpha: true) >= 24 else { continue }
                    changed += 1
                    let before = pixels[index + offset - step]
                    let after = pixels[index + offset + step]
                    if distance(reference, before, alpha: true) <= 20 &&
                        distance(before, sample, alpha: true) >= 26 &&
                        distance(reference, after, alpha: true) >= 24 {
                        sharp += 1
                    }
                }
                if changed >= minimum { return sharp >= minimum ? line : 0 }
            }
            return 0
        }
        var left = inset(0, 1, width, height, width)
        var right = width - inset(width - 1, -1, width - left, height, width)
        let top = inset(left, width, height, right - left, 1)
        let bottom = height - inset((height - 1) * width + left, -width, height - top, right - left, 1)
        if top > 0 || bottom < height {
            let offset = top * width
            if left == 0 { left = inset(offset, 1, right, bottom - top, width) }
            if right == width { right -= inset(offset + width - 1, -1, width - left, bottom - top, width) }
        }
        return PixelRect(left, top, right, bottom)
    }

    private static func distance(_ a: UInt32, _ b: UInt32, alpha: Bool = false) -> Int {
        let r = abs(Int(a >> 16 & 255) - Int(b >> 16 & 255))
        let g = abs(Int(a >> 8 & 255) - Int(b >> 8 & 255))
        let blue = abs(Int(a & 255) - Int(b & 255))
        let rgb = max(r, g, blue)
        guard alpha else { return rgb }
        if a >> 24 == 0 && b >> 24 == 0 { return 0 }
        return max(rgb, abs(Int(a >> 24) - Int(b >> 24)))
    }

    private static func light(_ p: UInt32) -> Int {
        let r = Int(p >> 16 & 255)
        let g = Int(p >> 8 & 255)
        let b = Int(p & 255)
        return (3 * r + 6 * g + b) / 80
    }

    private static func quantile(_ histogram: [Int], _ target: Int) -> Int {
        var n = 0
        for (value, count) in histogram.enumerated() {
            n += count
            if n >= target { return value }
        }
        return histogram.count - 1
    }

    private struct Edge {
        let at: Int
        let score: Double
    }

    private struct Profile {
        let length: Int
        let interval: Int
        var texture: [Double]
        var jumps: [Int]
        var broad: [Int]

        init(_ pixels: [UInt32], _ width: Int, _ height: Int, rows: Bool, cross: Range<Int>) {
            length = rows ? height : width
            interval = max(3, length / 32)
            texture = Array(repeating: 0, count: length + 1)
            jumps = Array(repeating: 0, count: length)
            broad = Array(repeating: 0, count: length)
            let margin = cross.count / 18
            let start = cross.lowerBound + margin
            let extent = cross.count - margin * 2
            let samples = min(192, extent)
            let positions = (0..<samples).map { start + $0 * extent / samples }
            var previous = Array(repeating: UInt32(0), count: samples)
            let colors = Array(repeating: 0, count: 256)
            let lights = Array(repeating: 0, count: 32)
            for line in 0..<length {
                var histogram = colors
                var luminance = lights
                var step = 0
                var last: UInt32 = 0
                for (i, crossAxis) in positions.enumerated() {
                    let p = rows ? pixels[line * width + crossAxis] : pixels[crossAxis * width + line]
                    if i > 0 { step += min(distance(p, last), 36) }
                    if line > 0 { histogram[distance(p, previous[i])] += 1 }
                    last = p
                    previous[i] = p
                    luminance[light(p)] += 1
                }
                if line > 0 {
                    jumps[line] = quantile(histogram, (samples + 1) / 2)
                    broad[line] = quantile(histogram, (samples + 3) / 4)
                }
                let median = quantile(luminance, (samples + 1) / 2)
                let representative = previous.first { light($0) == median } ?? previous[samples / 2]
                histogram = colors
                for p in previous { histogram[distance(p, representative)] += 1 }
                let spread = min(45, quantile(histogram, (samples * 3 + 4) / 5))
                texture[line + 1] = texture[line] + 0.60 * Double(step) / Double(max(1, samples - 1))
                    + 0.45 * Double(spread)
            }
        }

        func select(minimum: Int) -> Range<Int> {
            let minimum = min(length, max(8, minimum))
            var result = 0..<length
            var best = 0.0
            let ends = candidates(starting: false)
            for start in candidates(starting: true) {
                for end in ends {
                    let size = end.at - start.at
                    guard size >= minimum else { continue }
                    let center = Double(start.at + end.at) / (2 * Double(length))
                    let score = start.score + end.score - 1.2 * abs(center - 0.5)
                        - 0.65 * (1 - Double(size) / Double(length))
                    if score > best {
                        result = start.at..<end.at
                        best = score
                    }
                }
            }
            return result
        }

        private func candidates(starting: Bool) -> [Edge] {
            var result = [Edge(at: starting ? 0 : length, score: 0)]
            guard length > 3 else { return result }
            var edges: [Edge] = []
            for at in 2..<(length - 1) {
                let jump = jumps[at]
                guard jump >= 8, jump >= jumps[at - 1], jump >= jumps[at + 1] else { continue }
                let before = mean(at - interval, at - 1)
                let after = mean(at + 1, at + interval + 1)
                let inside = starting ? after : before
                let outside = starting ? before : after
                guard inside >= outside * 1.45 + 0.75 else { continue }
                let near = max(3, interval / 5)
                let nearBefore = mean(at - near, at - 1)
                let nearAfter = mean(at + 1, at + near + 1)
                let contrast = (inside - outside) / (inside + outside + 3)
                let nearContrast = (starting ? nearAfter - nearBefore : nearBefore - nearAfter)
                    / (nearAfter + nearBefore + 3)
                let score = min(1.65, Double(jump) / 35) + min(1.05, Double(broad[at]) / 24)
                    + 2.1 * contrast + 0.8 * nearContrast - 1.15
                if score > 0.20 { edges.append(Edge(at: at, score: score)) }
            }
            for edge in edges.sorted(by: { $0.score == $1.score ? $0.at < $1.at : $0.score > $1.score }) {
                if !result.contains(where: { $0.score > 0 && abs($0.at - edge.at) < 4 }) {
                    result.append(edge)
                }
                if result.count == 13 { break }
            }
            return result
        }

        private func mean(_ start: Int, _ end: Int) -> Double {
            let from = max(0, start)
            let to = min(length, end)
            return (texture[to] - texture[from]) / Double(max(1, to - from))
        }

        func removeFringe(_ span: Range<Int>) -> Range<Int> {
            let limit = min(10, max(2, length / 100))
            var start = span.lowerBound
            var end = span.upperBound
            if start == 0, var edge = strongest(1, limit + 1) {
                while edge < limit && edge + 1 < length && jumps[edge + 1] >= 25 { edge += 1 }
                start = edge
            }
            if end == length, var edge = strongest(length - limit, length) {
                while edge > max(1, length - limit) && jumps[edge - 1] >= 25 { edge -= 1 }
                end = edge
            }
            return end - start >= min(8, length) ? start..<end : span
        }

        private func strongest(_ start: Int, _ end: Int) -> Int? {
            let from = max(1, start)
            let to = min(length, end)
            guard from < to else { return nil }
            var best: Int?
            for at in from..<to where jumps[at] > (best.map { jumps[$0] } ?? 35) { best = at }
            return best
        }
    }
}
