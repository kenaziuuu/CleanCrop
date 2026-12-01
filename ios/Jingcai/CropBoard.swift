import SwiftUI

struct CropBoard: View {
    enum Mode { case outline, result, region }

    let image: CGImage
    let viewport: PixelRect
    let crop: PixelRect?
    let mode: Mode
    var highlight: CropEdges = []
    let onChange: (PixelRect) -> Void

    private struct Drag {
        let initial: PixelRect
        var edges: CropEdges
        var point: CGPoint
        var unresolvedCorner: Bool
    }

    @State private var active: Drag?

    var body: some View {
        GeometryReader { proxy in
            let frame = fitted(viewport, into: proxy.size)
            if mode == .result {
                Canvas { context, size in
                    if let crop,
                       let cropped = image.cropping(to: crop.cgRect.offsetBy(
                        dx: -CGFloat(viewport.left), dy: -CGFloat(viewport.top)
                       )) {
                        context.draw(Image(decorative: cropped, scale: 1), in: fitted(crop, into: size))
                    }
                }
                .accessibilityLabel("裁剪效果预览")
            } else {
                Canvas { context, size in
                    let content = Image(decorative: image, scale: 1)
                    context.draw(content, in: frame)
                    guard let crop else { return }
                    let kept = projected(crop, in: frame)
                    shade(context, image: frame, kept: kept)
                    outline(context, kept)
                    let edges = active.map { $0.unresolvedCorner ? [] : $0.edges } ?? highlight
                    if mode == .outline, !edges.isEmpty, edges != .move {
                        drawLoupe(context, size: size, content: content, frame: frame, kept: kept, edges: edges)
                    }
                }
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { value in
                            if mode == .region { drawRegion(value, frame: frame) }
                            else { dragEdge(value, frame: frame) }
                        }
                        .onEnded { _ in active = nil }
                )
                .accessibilityLabel(mode == .region ? "局部选区，从一个角拖到对角" : "裁剪框")
            }
        }
        .background(.black.opacity(0.38), in: RoundedRectangle(cornerRadius: 15))
        .clipShape(RoundedRectangle(cornerRadius: 15))
    }

    private func fitted(_ pixels: PixelRect, into size: CGSize) -> CGRect {
        let scale = min(max(1, size.width - 24) / CGFloat(pixels.width),
                        max(1, size.height - 24) / CGFloat(pixels.height))
        let width = CGFloat(pixels.width) * scale
        let height = CGFloat(pixels.height) * scale
        return CGRect(x: (size.width - width) / 2, y: (size.height - height) / 2, width: width, height: height)
    }

    private func projected(_ rect: PixelRect, in frame: CGRect) -> CGRect {
        let scale = frame.width / CGFloat(viewport.width)
        return CGRect(x: frame.minX + CGFloat(rect.left - viewport.left) * scale,
                      y: frame.minY + CGFloat(rect.top - viewport.top) * scale,
                      width: CGFloat(rect.width) * scale, height: CGFloat(rect.height) * scale)
    }

    private func shade(_ context: GraphicsContext, image: CGRect, kept: CGRect) {
        var mask = Path(image)
        mask.addRect(kept)
        context.fill(mask, with: .color(.black.opacity(0.72)), style: FillStyle(eoFill: true))
    }

    private func outline(_ context: GraphicsContext, _ rect: CGRect) {
        let accent = GraphicsContext.Shading.color(JingcaiStyle.accent)
        context.stroke(Path(rect), with: accent, lineWidth: 1)
        let arm = min(12, rect.width / 2, rect.height / 2)
        var corners = Path()
        for (x, dx) in [(rect.minX, arm), (rect.maxX, -arm)] {
            for (y, dy) in [(rect.minY, arm), (rect.maxY, -arm)] {
                corners.move(to: CGPoint(x: x + dx, y: y))
                corners.addLine(to: CGPoint(x: x, y: y))
                corners.addLine(to: CGPoint(x: x, y: y + dy))
            }
        }
        context.stroke(corners, with: accent, style: StrokeStyle(lineWidth: 3, lineCap: .round, lineJoin: .round))
    }

    private func drawLoupe(_ context: GraphicsContext, size: CGSize, content: Image,
                           frame: CGRect, kept: CGRect, edges: CropEdges) {
        let side: CGFloat = 82
        guard size.width >= side * 2, size.height >= side * 2 else { return }
        var focus = active?.point ?? CGPoint(x: kept.midX, y: kept.midY)
        focus.x = min(max(focus.x, kept.minX), kept.maxX)
        focus.y = min(max(focus.y, kept.minY), kept.maxY)
        if edges.contains(.left) { focus.x = kept.minX }
        if edges.contains(.right) { focus.x = kept.maxX }
        if edges.contains(.top) { focus.y = kept.minY }
        if edges.contains(.bottom) { focus.y = kept.maxY }
        let slot = CGRect(x: focus.x > size.width / 2 ? 8 : size.width - side - 8,
                          y: focus.y > size.height * 0.45 ? 8 : size.height - side - 8,
                          width: side, height: side)
        let zoom = max(3, CGFloat(viewport.width) / frame.width)
        func enlarged(_ rect: CGRect) -> CGRect {
            CGRect(x: slot.midX + (rect.minX - focus.x) * zoom, y: slot.midY + (rect.minY - focus.y) * zoom,
                   width: rect.width * zoom, height: rect.height * zoom)
        }
        var glass = context
        glass.clip(to: Path(slot))
        glass.fill(Path(slot), with: .color(.black))
        glass.draw(content, in: enlarged(frame))
        shade(glass, image: enlarged(frame), kept: enlarged(kept))
        let accent = GraphicsContext.Shading.color(JingcaiStyle.accent)
        context.stroke(Path(slot), with: accent, lineWidth: 1)
        var guide = Path()
        if !edges.intersection(.horizontal).isEmpty {
            guide.move(to: CGPoint(x: slot.midX, y: slot.minY))
            guide.addLine(to: CGPoint(x: slot.midX, y: slot.maxY))
        }
        if !edges.intersection(.vertical).isEmpty {
            guide.move(to: CGPoint(x: slot.minX, y: slot.midY))
            guide.addLine(to: CGPoint(x: slot.maxX, y: slot.midY))
        }
        context.stroke(guide, with: accent, lineWidth: 1)
    }

    private func drawRegion(_ value: DragGesture.Value, frame: CGRect) {
        guard frame.contains(value.startLocation),
              abs(value.translation.width) >= 4, abs(value.translation.height) >= 4 else { return }
        func coordinate(_ point: CGPoint) -> (Int, Int) {
            let x = min(1, max(0, (point.x - frame.minX) / frame.width))
            let y = min(1, max(0, (point.y - frame.minY) / frame.height))
            return (viewport.left + Int((CGFloat(viewport.width) * x).rounded()),
                    viewport.top + Int((CGFloat(viewport.height) * y).rounded()))
        }
        let (x1, y1) = coordinate(value.startLocation)
        let (x2, y2) = coordinate(value.location)
        let next = PixelRect(min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2))
        if viewport.contains(next) { onChange(next) }
    }

    private func dragEdge(_ value: DragGesture.Value, frame: CGRect) {
        if active == nil, let crop {
            let edges = hit(value.startLocation, projected(crop, in: frame))
            if !edges.isEmpty {
                active = Drag(initial: crop, edges: edges, point: value.startLocation, unresolvedCorner:
                    !edges.intersection(.horizontal).isEmpty && !edges.intersection(.vertical).isEmpty)
            }
        }
        guard var state = active else { return }
        state.point = value.location
        let dx = value.translation.width
        let dy = value.translation.height
        if state.unresolvedCorner {
            guard hypot(dx, dy) >= 3 else { return }
            if abs(dx) >= abs(dy) * 1.6 { state.edges.formIntersection(.horizontal) }
            else if abs(dy) >= abs(dx) * 1.6 { state.edges.formIntersection(.vertical) }
            state.unresolvedCorner = false
        }
        active = state
        let scale = frame.width / CGFloat(viewport.width)
        onChange(state.initial.adjusted(state.edges, dx: Int((dx / scale).rounded()),
                                        dy: Int((dy / scale).rounded()), in: viewport))
    }

    private func hit(_ point: CGPoint, _ rect: CGRect) -> CropEdges {
        let reach: CGFloat = 19
        guard rect.insetBy(dx: -reach, dy: -reach).contains(point) else { return [] }
        let left = abs(point.x - rect.minX), right = abs(point.x - rect.maxX)
        let top = abs(point.y - rect.minY), bottom = abs(point.y - rect.maxY)
        let horizontal: CropEdges = left <= right ? .left : .right
        let vertical: CropEdges = top <= bottom ? .top : .bottom
        let x = min(left, right), y = min(top, bottom)
        let corner = min(8, min(rect.width, rect.height) / 4)
        if x <= corner && y <= corner { return horizontal.union(vertical) }
        if x <= reach && x <= y { return horizontal }
        if y <= reach { return vertical }
        return .move
    }
}
