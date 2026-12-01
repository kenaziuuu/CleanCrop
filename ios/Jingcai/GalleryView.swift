import Photos
import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

private struct GalleryFrames: PreferenceKey {
    static var defaultValue: [String: CGRect] = [:]
    static func reduce(value: inout [String: CGRect], nextValue: () -> [String: CGRect]) {
        value.merge(nextValue(), uniquingKeysWith: { _, next in next })
    }
}

struct PhotoThumbnail: View {
    let input: PhotoInput
    var pixels = 320
    @State private var image: UIImage?

    var body: some View {
        Rectangle()
            .fill(JingcaiStyle.panel)
            .overlay {
                if let image {
                    Image(uiImage: image).resizable().scaledToFill()
                } else {
                    Image(systemName: "photo").foregroundStyle(.secondary)
                }
            }
            .clipped()
            .task(id: input.id) {
                image = nil
                let thumbnail = await ImagePipeline.galleryImage(input, pixels: pixels)
                if !Task.isCancelled { image = thumbnail }
            }
    }
}

struct GalleryView: View {
    private enum Scope: String, CaseIterable {
        case all = "全部图片", screenshots = "截屏", imported = "导入"
    }

    private struct Preview: Identifiable {
        let id = UUID()
        let items: [PhotoInput]
        let startingAt: String
        let selectedOnly: Bool
    }

    @ObservedObject var model: JingcaiModel
    let onContinue: () -> Void
    @Environment(\.scenePhase) private var scenePhase
    @State private var scope = Scope.all
    @State private var preview: Preview?
    @State private var importItems: [PhotosPickerItem] = []
    @State private var frames: [String: CGRect] = [:]
    @State private var lastPaintPoint: CGPoint?
    @State private var railWasVisible = false
    @State private var limitShown = false
    @GestureState private var swiping = false

    private var visible: [PhotoInput] {
        switch scope {
        case .all:
            let imports = Set(model.imports.map(\.id))
            return model.imports + model.photos.filter { !imports.contains($0.id) }
        case .screenshots: return model.photos.filter(\.isScreenshot)
        case .imported: return model.imports
        }
    }

    var body: some View {
        VStack(spacing: 10) {
            HStack {
                Menu {
                    Picker("相册", selection: $scope) {
                        ForEach(Scope.allCases, id: \.self) { option in Text(option.rawValue).tag(option) }
                    }
                } label: {
                    Label(scope.rawValue, systemImage: "chevron.down")
                }
                Spacer()
                PhotosPicker(selection: $importItems,
                             maxSelectionCount: max(1, JingcaiModel.selectionLimit - model.selected.count),
                             selectionBehavior: .ordered, matching: .images,
                             preferredItemEncoding: .current) {
                    Text("系统选图")
                }
                .disabled(model.status != nil || model.selected.count == JingcaiModel.selectionLimit)
            }
            .buttonStyle(.bordered)
            .padding(.horizontal, 14)

            if visible.isEmpty {
                Spacer()
                ContentUnavailableView("没有可浏览的图片", systemImage: "photo.on.rectangle",
                                       description: Text("可以通过「系统选图」导入截图。"))
                Spacer()
            } else {
                Text("按住圆圈滑选，长按缩略图拖动。")
                    .font(.footnote).foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 14)
                HStack(alignment: .top, spacing: 6) {
                    if !model.selected.isEmpty && (lastPaintPoint == nil || railWasVisible) {
                        selectedRail
                    }
                    ScrollView {
                        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 5), count: 3), spacing: 5) {
                            ForEach(visible) { input in
                                tile(input)
                                    .background {
                                        GeometryReader { space in
                                            Color.clear.preference(key: GalleryFrames.self,
                                                                   value: [input.id: space.frame(in: .named("gallery"))])
                                        }
                                    }
                            }
                        }
                    }
                    .onPreferenceChange(GalleryFrames.self) { frames = $0 }
                }
                .coordinateSpace(name: "gallery")
                .padding(.horizontal, 8)
            }
            Button(action: onContinue) {
                Text("检查裁剪  \(model.selected.count) / 99").frame(maxWidth: .infinity).padding(.vertical, 7)
            }
            .buttonStyle(.borderedProminent)
            .disabled(model.selected.isEmpty || model.status != nil)
            .padding(.horizontal, 14)
            .padding(.bottom, 6)
        }
        .background(JingcaiStyle.background)
        .navigationTitle("选择截图")
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(model.status != nil)
        .task { await model.refreshLibrary(ask: true) }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { Task { await model.refreshLibrary(ask: false) } }
        }
        .onChange(of: importItems) { _, items in
            guard !items.isEmpty else { return }
            Task {
                await model.importPhotos(items)
                importItems.removeAll()
                scope = .all
            }
        }
        .onChange(of: swiping) { _, active in
            if !active { lastPaintPoint = nil; limitShown = false }
        }
        .fullScreenCover(item: $preview) { value in
            GalleryPreview(model: model, items: value.items, current: value.startingAt,
                           selectedOnly: value.selectedOnly)
        }
        .overlay {
            if let status = model.status {
                ProgressView(status).padding(22).background(.regularMaterial, in: RoundedRectangle(cornerRadius: 12))
            }
        }
    }

    private var selectedRail: some View {
        VStack(spacing: 6) {
            Text("已选").font(.caption.bold()).foregroundStyle(JingcaiStyle.accent)
            ScrollView {
                LazyVStack(spacing: 5) {
                    ForEach(model.selected) { input in
                        Button {
                            preview = Preview(items: model.selected, startingAt: input.id, selectedOnly: true)
                        } label: {
                            PhotoThumbnail(input: input, pixels: 150)
                                .aspectRatio(1, contentMode: .fit)
                                .overlay(alignment: .topLeading) {
                                    badge(model.order(input.id), size: 23).padding(4)
                                }
                                .clipShape(RoundedRectangle(cornerRadius: 7))
                        }
                        .buttonStyle(.plain)
                        .onDrag { NSItemProvider(object: input.id as NSString) }
                        .onDrop(of: [.plainText], isTargeted: nil) { providers in
                            drop(providers, before: input.id)
                        }
                        .accessibilityLabel("已选第 \(model.order(input.id) ?? 0) 张")
                    }
                    RoundedRectangle(cornerRadius: 7).fill(.clear).frame(height: 48)
                        .contentShape(Rectangle())
                        .onDrop(of: [.plainText], isTargeted: nil) { drop($0, before: nil) }
                }
            }
        }
        .padding(5)
        .frame(width: 76)
        .background(JingcaiStyle.panel, in: RoundedRectangle(cornerRadius: 12))
        .onDrop(of: [.plainText], isTargeted: nil) { drop($0, before: nil) }
    }

    private func tile(_ input: PhotoInput) -> some View {
        PhotoThumbnail(input: input)
            .aspectRatio(1, contentMode: .fit)
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .contentShape(Rectangle())
            .onDrag { NSItemProvider(object: input.id as NSString) }
            .overlay(alignment: .topLeading) {
                Button {
                    model.toggle(input)
                } label: {
                    badge(model.order(input.id), size: 30)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(model.order(input.id).map { "取消勾选，顺序 \($0)" } ?? "勾选图片")
                .highPriorityGesture(
                    DragGesture(minimumDistance: 6, coordinateSpace: .named("gallery"))
                        .updating($swiping) { _, phase, _ in phase = true }
                        .onChanged { value in paint(input, point: value.location, start: value.startLocation) }
                        .onEnded { _ in lastPaintPoint = nil; limitShown = false }
                )
                .padding(4)
            }
            .overlay(alignment: .bottomTrailing) {
                Button {
                    preview = Preview(items: visible, startingAt: input.id, selectedOnly: false)
                } label: {
                    Image(systemName: "arrow.up.left.and.arrow.down.right")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(.white)
                        .frame(width: 31, height: 31)
                        .background(.black.opacity(0.65), in: RoundedRectangle(cornerRadius: 6))
                }
                .buttonStyle(.plain)
                .accessibilityLabel("放大预览")
                .padding(4)
            }
    }

    private func badge(_ number: Int?, size: CGFloat) -> some View {
        Circle()
            .fill(number == nil ? .black.opacity(0.5) : JingcaiStyle.accent)
            .overlay {
                if let number {
                    Text("\(number)").font(.system(size: size * 0.48, weight: .semibold)).foregroundStyle(.black)
                } else {
                    Circle().strokeBorder(.white, lineWidth: 1.3)
                }
            }
            .frame(width: size, height: size)
    }

    private func paint(_ initial: PhotoInput, point: CGPoint, start: CGPoint) {
        if lastPaintPoint == nil {
            railWasVisible = !model.selected.isEmpty
            lastPaintPoint = start
            if !model.add(initial) { limitShown = true }
        }
        guard let previous = lastPaintPoint else { return }
        let dx = point.x - previous.x
        let dy = point.y - previous.y
        let steps = max(1, Int(ceil(hypot(dx, dy) / 10)))
        for step in 1...steps {
            let progress = CGFloat(step) / CGFloat(steps)
            let sample = CGPoint(x: previous.x + dx * progress, y: previous.y + dy * progress)
            if let id = frames.first(where: { $0.value.contains(sample) })?.key,
               let input = visible.first(where: { $0.id == id }),
               !model.add(input, reportLimit: !limitShown) {
                limitShown = true
            }
        }
        lastPaintPoint = point
    }

    private func drop(_ providers: [NSItemProvider], before anchor: String?) -> Bool {
        guard let provider = providers.first, provider.canLoadObject(ofClass: NSString.self) else { return false }
        _ = provider.loadObject(ofClass: NSString.self) { object, _ in
            guard let id = object as? String else { return }
            Task { @MainActor in
                if let input = (model.selected + model.imports + model.photos).first(where: { $0.id == id }) {
                    model.place(input, before: anchor)
                }
            }
        }
        return true
    }
}

struct GalleryPreview: View {
    @ObservedObject var model: JingcaiModel
    let items: [PhotoInput]
    @State var current: String
    let selectedOnly: Bool
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            TabView(selection: $current) {
                ForEach(items) { input in PreviewPhoto(input: input).tag(input.id) }
            }
            .tabViewStyle(.page(indexDisplayMode: .never))
            .background(.black)
            .navigationTitle("\((items.firstIndex { $0.id == current } ?? 0) + 1) / \(items.count)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
                ToolbarItem(placement: .primaryAction) {
                    if selectedOnly {
                        Text("已选图片").font(.footnote).foregroundStyle(.secondary)
                    } else if let input = items.first(where: { $0.id == current }) {
                        Button(model.order(input.id).map { "已选 \($0)" } ?? "勾选") { model.toggle(input) }
                    }
                }
            }
        }
    }
}

private struct PreviewPhoto: View {
    let input: PhotoInput
    @State private var image: CGImage?
    @State private var failed = false

    var body: some View {
        Group {
            if let image {
                Image(decorative: image, scale: 1).resizable().scaledToFit()
            } else if failed {
                Text("无法读取这张图片").foregroundStyle(.secondary)
            } else {
                ProgressView()
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .task(id: input.id) {
            do {
                let full = try await ImagePipeline.preview(input)
                if !Task.isCancelled { image = full }
            } catch {
                if !Task.isCancelled { failed = true }
            }
        }
    }
}
