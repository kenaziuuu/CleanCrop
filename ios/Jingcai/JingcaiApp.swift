import Photos
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

enum JingcaiStyle {
    static let background = Color(red: 17 / 255, green: 21 / 255, blue: 22 / 255)
    static let panel = Color(red: 26 / 255, green: 32 / 255, blue: 32 / 255)
    static let accent = Color(red: 183 / 255, green: 243 / 255, blue: 151 / 255)
}

struct CropJob: Identifiable {
    enum Decision { case pending, keep, skip }
    let input: PhotoInput
    var automatic: PixelRect?
    var crop: PixelRect?
    var focus: PixelRect?
    var decision = Decision.pending
    var failed = false
    var saved = false
    var id: String { input.id }
}

@MainActor
final class JingcaiModel: ObservableObject {
    static let selectionLimit = 99
    @Published private(set) var photos: [PhotoInput] = []
    @Published private(set) var imports: [PhotoInput] = []
    @Published private(set) var selected: [PhotoInput] = []
    @Published private(set) var authorization = PHPhotoLibrary.authorizationStatus(for: .readWrite)
    @Published var jobs: [CropJob] = []
    @Published var current = 0
    @Published var status: String?
    @Published var error: String?
    @Published private(set) var destinations: [SaveFolder] = []
    @Published private(set) var defaultFolder = SaveFolder.local
    @Published var batchFolder = SaveFolder.local
    @Published private(set) var results: [ExportedImage] = []
    private var batch = ""
    private let defaults = UserDefaults.standard

    init() {
        if let data = defaults.data(forKey: "folderPresets"),
           let saved = try? JSONDecoder().decode([SaveFolder].self, from: data) {
            destinations = saved
        }
        defaultFolder = destinations.first { $0.id == defaults.string(forKey: "defaultFolder") } ?? .local
        if let data = defaults.data(forKey: "exportHistory"),
           let saved = try? JSONDecoder().decode([ExportedImage].self, from: data) {
            results = saved
        }
    }

    func refreshLibrary(ask: Bool) async {
        var state = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        if ask && state == .notDetermined {
            state = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        }
        authorization = state
        guard state == .authorized || state == .limited else {
            photos = []
            return
        }
        photos = await Task.detached(priority: .userInitiated) { ImagePipeline.fetchLibrary() }.value
    }

    func newSelection() {
        for input in imports {
            if case .file(let url) = input.source { try? FileManager.default.removeItem(at: url) }
        }
        selected.removeAll()
        imports.removeAll()
    }

    func order(_ id: String) -> Int? {
        selected.firstIndex { $0.id == id }.map { $0 + 1 }
    }

    @discardableResult
    func add(_ input: PhotoInput, reportLimit: Bool = true) -> Bool {
        if order(input.id) != nil { return true }
        guard selected.count < Self.selectionLimit else {
            if reportLimit { error = "最多选择 99 张截图。" }
            return false
        }
        selected.append(input)
        return true
    }

    func toggle(_ input: PhotoInput) {
        if let index = selected.firstIndex(where: { $0.id == input.id }) {
            selected.remove(at: index)
        } else {
            add(input)
        }
    }

    func place(_ input: PhotoInput, before anchor: String?) {
        if let index = selected.firstIndex(where: { $0.id == input.id }) {
            if anchor == input.id { return }
            selected.remove(at: index)
        } else if selected.count >= Self.selectionLimit {
            error = "最多选择 99 张截图。"
            return
        }
        let index = anchor.flatMap { id in selected.firstIndex { $0.id == id } } ?? selected.count
        selected.insert(input, at: index)
    }

    func importPhotos(_ items: [PhotosPickerItem]) async {
        guard status == nil else { return }
        status = "正在导入图片…"
        defer { status = nil }
        var failures = 0
        for item in items {
            if selected.count >= Self.selectionLimit {
                error = "最多选择 99 张截图。"
                break
            }
            if let id = item.itemIdentifier,
               let known = (photos + imports).first(where: { $0.id == id }) {
                add(known)
                continue
            }
            do {
                guard let data = try await item.loadTransferable(type: Data.self) else {
                    throw ImageProblem.unreadable
                }
                let url = FileManager.default.temporaryDirectory.appendingPathComponent("photo-" + UUID().uuidString)
                try data.write(to: url, options: .atomic)
                let input = PhotoInput(file: url, id: item.itemIdentifier ?? url.lastPathComponent)
                imports.append(input)
                add(input)
            } catch { failures += 1 }
        }
        if failures > 0 { error = "\(failures) 张图片无法导入。" }
    }

    func beginReview() {
        jobs = selected.map { CropJob(input: $0) }
        current = 0
        batchFolder = defaultFolder
        let date = DateFormatter()
        date.locale = Locale(identifier: "en_US_POSIX")
        date.dateFormat = "yyyyMMdd_HHmmss"
        batch = date.string(from: Date()) + "_" + String(UUID().uuidString.prefix(8))
    }

    func updateCrop(at index: Int, _ crop: PixelRect) {
        guard jobs.indices.contains(index), jobs[index].crop != crop else { return }
        jobs[index].crop = crop
        jobs[index].decision = .pending
    }

    func nextPending(after index: Int) -> Int? {
        jobs.indices.first { $0 > index && jobs[$0].decision == .pending }
            ?? jobs.indices.first { jobs[$0].decision == .pending }
    }

    func confirmPending() async {
        guard status == nil else { return }
        defer { status = nil }
        let pending = jobs.indices.filter { jobs[$0].decision == .pending }
        for (offset, index) in pending.enumerated() {
            status = "正在确认 \(offset + 1) / \(pending.count) 张"
            do {
                if jobs[index].crop == nil {
                    let data = try await ImagePipeline.rawData(jobs[index].input)
                    let crop = try await Task.detached(priority: .userInitiated) {
                        try ImagePipeline.suggest(ImagePipeline.decode(data))
                    }.value
                    jobs[index].crop = crop
                    jobs[index].automatic = crop
                }
                jobs[index].failed = false
                jobs[index].decision = .keep
            } catch {
                jobs[index].failed = true
                jobs[index].decision = .skip
            }
        }
    }

    func useFolder(_ folder: SaveFolder, asDefault: Bool, forBatch: Bool) {
        var chosen = folder
        if let bookmark = folder.bookmark {
            if let same = destinations.first(where: { $0.bookmark == bookmark }) {
                chosen = same
            } else {
                destinations.append(folder)
                if let data = try? JSONEncoder().encode(destinations) {
                    defaults.set(data, forKey: "folderPresets")
                }
            }
        }
        if asDefault {
            defaultFolder = chosen
            defaults.set(chosen.id, forKey: "defaultFolder")
        }
        if forBatch { batchFolder = chosen }
    }

    func export() async {
        guard status == nil else { return }
        defer { status = nil }
        let indices = jobs.indices.filter { jobs[$0].decision == .keep && !jobs[$0].saved }
        let folder = batchFolder
        var failed = 0
        for (offset, index) in indices.enumerated() {
            status = "正在保存 \(offset + 1) / \(indices.count) 张"
            guard let crop = jobs[index].crop else { failed += 1; continue }
            let filename = String(format: "净裁_%@_%03d.png", batch, index + 1)
            do {
                let data = try await ImagePipeline.rawData(jobs[index].input)
                try await Task.detached(priority: .userInitiated) {
                    let png = try ImagePipeline.png(ImagePipeline.decode(data), crop: crop)
                    try Storage.write(png, filename: filename, folder: folder)
                }.value
                let result = ExportedImage(filename: filename, folder: folder, crop: crop)
                results.insert(result, at: 0)
                if let data = try? JSONEncoder().encode(results) {
                    defaults.set(data, forKey: "exportHistory")
                }
                jobs[index].saved = true
            } catch { failed += 1 }
        }
        if failed > 0 { error = "\(failed) 张保存失败。可以重试或选择其他目录。" }
    }
}

@main
struct JingcaiApp: App {
    var body: some Scene {
        WindowGroup {
            JingcaiHome()
                .preferredColorScheme(.dark)
                .tint(JingcaiStyle.accent)
        }
    }
}

struct JingcaiHome: View {
    private enum Page: Hashable { case gallery, review, summary, results }
    @StateObject private var model = JingcaiModel()
    @State private var path: [Page] = []
    @State private var choosingFolder = false

    var body: some View {
        NavigationStack(path: $path) {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    Text("截图裁剪").font(.largeTitle.bold())
                    Text("选中截图，确认边缘后批量保存。").foregroundStyle(.secondary)
                    HStack(spacing: 20) {
                        Image(systemName: "iphone").font(.system(size: 58))
                        Image(systemName: "arrow.right").font(.title)
                        Image(systemName: "viewfinder").font(.system(size: 58))
                    }
                    .foregroundStyle(JingcaiStyle.accent)
                    .frame(maxWidth: .infinity, minHeight: 180)
                    .background(JingcaiStyle.panel, in: RoundedRectangle(cornerRadius: 22))
                    Button {
                        model.newSelection()
                        path.append(.gallery)
                    } label: {
                        Label("选择截图", systemImage: "plus").frame(maxWidth: .infinity).padding(.vertical, 8)
                    }
                    .buttonStyle(.borderedProminent)
                    Button {
                        choosingFolder = true
                    } label: {
                        VStack(alignment: .leading, spacing: 5) {
                            Text("默认保存位置").font(.footnote).foregroundStyle(.secondary)
                            Text(model.defaultFolder.title)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(14)
                        .background(JingcaiStyle.panel, in: RoundedRectangle(cornerRadius: 13))
                    }
                }
                .padding(20)
            }
            .background(JingcaiStyle.background)
            .navigationTitle("净裁")
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("裁剪成果") { path.append(.results) }
                }
            }
            .navigationDestination(for: Page.self) { page in
                switch page {
                case .gallery:
                    GalleryView(model: model) {
                        model.beginReview()
                        path.append(.review)
                    }
                case .review:
                    ReviewView(model: model) {
                        if path.last == .review { path.append(.summary) }
                    }
                case .summary:
                    SaveReviewView(model: model, goToJob: { index in
                        model.current = index
                        if path.last == .summary { path.removeLast() }
                    }, showResults: { path = [.results] })
                case .results:
                    ResultsView(model: model)
                }
            }
        }
        .sheet(isPresented: $choosingFolder) { DestinationPicker(model: model, forBatch: false) }
        .alert("净裁", isPresented: Binding(get: { model.error != nil }, set: { if !$0 { model.error = nil } })) {
            Button("好", role: .cancel) {}
        } message: {
            Text(model.error ?? "")
        }
    }
}

struct DestinationPicker: View {
    @ObservedObject var model: JingcaiModel
    let forBatch: Bool
    @Environment(\.dismiss) private var dismiss
    @State private var folderImport = false
    @State private var selection = SaveFolder.local
    @State private var saveDefault = false
    @State private var failure: String?

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    ForEach([SaveFolder.local] + model.destinations) { folder in
                        Button {
                            selection = folder
                        } label: {
                            HStack {
                                Text(folder.title).foregroundStyle(.primary)
                                Spacer()
                                if selection.id == folder.id { Image(systemName: "checkmark") }
                            }
                        }
                    }
                    if selection != .local && !model.destinations.contains(selection) {
                        Label(selection.title, systemImage: "checkmark")
                    }
                    Button("选择新文件夹…") { folderImport = true }
                }
                if forBatch { Toggle("同时设为默认", isOn: $saveDefault) }
                if let failure { Text(failure).foregroundStyle(.orange) }
            }
            .navigationTitle(forBatch ? "本次保存位置" : "默认保存位置")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(forBatch ? "使用" : "设为默认") {
                        model.useFolder(selection, asDefault: saveDefault || !forBatch, forBatch: forBatch)
                        dismiss()
                    }
                }
            }
            .onAppear { selection = forBatch ? model.batchFolder : model.defaultFolder }
            .fileImporter(isPresented: $folderImport, allowedContentTypes: [.folder]) { result in
                do {
                    selection = try SaveFolder.fromPicker(result.get())
                    failure = nil
                } catch { failure = error.localizedDescription }
            }
        }
    }
}
