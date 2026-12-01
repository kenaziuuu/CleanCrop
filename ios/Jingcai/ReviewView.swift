import SwiftUI

struct ReviewView: View {
    @ObservedObject var model: JingcaiModel
    let onFinish: () -> Void
    @State private var local = false
    @State private var showPending = false

    var body: some View {
        Group {
            if model.jobs.indices.contains(model.current) {
                ReviewItemView(model: model, index: model.current, local: $local, onDecision: decide)
                    .id(model.jobs[model.current].id)
            }
        }
        .padding(.horizontal, 14)
        .background(JingcaiStyle.background)
        .navigationTitle(local ? "框选局部" : "检查裁剪")
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(local || model.status != nil)
        .toolbar {
            if !local {
                ToolbarItemGroup(placement: .topBarTrailing) {
                    Button("全部确认") {
                        Task {
                            await model.confirmPending()
                            onFinish()
                        }
                    }
                    .disabled(model.status != nil)
                    Button("\(model.current + 1) / \(model.jobs.count)") { showPending = true }
                        .accessibilityLabel("查看待确认截图")
                        .disabled(model.status != nil)
                }
            }
        }
        .sheet(isPresented: $showPending) {
            pendingSheet
        }
        .overlay {
            if let status = model.status {
                ProgressView(status).padding(20).background(.regularMaterial, in: RoundedRectangle(cornerRadius: 12))
            }
        }
    }

    private var pendingSheet: some View {
        let pending = model.jobs.indices.filter { model.jobs[$0].decision == .pending }
        return NavigationStack {
            if pending.isEmpty {
                ContentUnavailableView("没有待确认的截图", systemImage: "checkmark.circle")
                    .navigationTitle("待确认")
                    .toolbar { Button("关闭") { showPending = false } }
            } else {
                ScrollView {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 90), spacing: 6)], spacing: 6) {
                        ForEach(pending, id: \.self) { index in
                            Button {
                                model.current = index
                                showPending = false
                            } label: {
                                PhotoThumbnail(input: model.jobs[index].input)
                                    .aspectRatio(1, contentMode: .fit)
                                    .overlay(alignment: .bottomLeading) {
                                        Text("\(index + 1)").font(.footnote.bold()).padding(5)
                                            .background(.black.opacity(0.6), in: RoundedRectangle(cornerRadius: 4))
                                            .padding(4)
                                    }
                                    .clipShape(RoundedRectangle(cornerRadius: 8))
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel("待确认第 \(index + 1) 张")
                        }
                    }.padding(14)
                }
                .navigationTitle("待确认 · \(pending.count) 张")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { Button("关闭") { showPending = false } }
            }
        }
    }

    private func decide(_ decision: CropJob.Decision) {
        model.jobs[model.current].decision = decision
        if let next = model.nextPending(after: model.current) { model.current = next }
        else { onFinish() }
    }
}

private struct ReviewItemView: View {
    @ObservedObject var model: JingcaiModel
    let index: Int
    @Binding var local: Bool
    let onDecision: (CropJob.Decision) -> Void

    @State private var image: CGImage?
    @State private var focusedImage: CGImage?
    @State private var rough: PixelRect?
    @State private var showResult = false
    @State private var precision: CropEdges?
    @State private var loadError: String?
    @State private var taskID = UUID()

    private var job: CropJob { model.jobs[index] }

    var body: some View {
        VStack(spacing: 9) {
            if local {
                Text("从一个角拖到对角，框住目标和少量周围背景。")
                    .font(.footnote).foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
            } else {
                Picker("预览方式", selection: $showResult) {
                    Text("裁剪框").tag(false)
                    Text("裁剪效果").tag(true)
                }
                .pickerStyle(.segmented)
            }
            board.frame(minHeight: 170, maxHeight: .infinity)
            if local {
                HStack {
                    Spacer()
                    Text(rough?.sizeLabel ?? " ").foregroundStyle(.secondary).font(.footnote)
                }
                HStack {
                    Button("取消") { local = false; rough = nil }.buttonStyle(.bordered)
                    Button {
                        Task { await recognizeRegion() }
                    } label: {
                        Text("放大并识别").frame(maxWidth: .infinity)
                    }.buttonStyle(.borderedProminent).disabled(rough == nil)
                }
            } else {
                reviewControls
            }
        }
        .padding(.bottom, 7)
        .disabled(model.status != nil)
        .task(id: taskID) { await load() }
    }

    @ViewBuilder
    private var board: some View {
        if let image {
            let full = ImagePipeline.bounds(image)
            if local {
                CropBoard(image: image, viewport: full, crop: rough, mode: .region) { rough = $0 }
            } else {
                CropBoard(image: focusedImage ?? image, viewport: job.focus ?? full, crop: job.crop,
                          mode: showResult ? .result : .outline, highlight: precision ?? []) {
                    model.updateCrop(at: index, $0)
                }
            }
        } else {
            Group {
                if let loadError {
                    VStack(spacing: 12) {
                        Text(loadError).foregroundStyle(.secondary)
                        Button("重新读取") { taskID = UUID() }.buttonStyle(.bordered)
                    }
                } else {
                    ProgressView("正在读取截图…")
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(JingcaiStyle.panel, in: RoundedRectangle(cornerRadius: 15))
        }
    }

    private var reviewControls: some View {
        VStack(spacing: 8) {
            HStack {
                if let crop = job.crop {
                    Text(job.crop != job.automatic ? "已微调" : job.focus != nil ? "局部裁剪" : "裁剪范围")
                        .foregroundStyle(JingcaiStyle.accent)
                    Spacer()
                    Text(crop.sizeLabel).foregroundStyle(.secondary).monospacedDigit()
                }
            }.font(.footnote)
            if image != nil {
                HStack(spacing: 7) {
                    Button(precision == nil ? "微调边缘" : "收起微调") {
                        precision = precision == nil ? .top : nil
                        showResult = false
                    }
                    Button("重置") {
                        if let crop = job.automatic { model.updateCrop(at: index, crop) }
                    }
                    Spacer(minLength: 0)
                    if job.focus == nil {
                        Button("局部重识别") {
                            rough = nil
                            showResult = false
                            precision = nil
                            local = true
                        }
                    } else {
                        Button("查看全图") {
                            focusedImage = nil
                            model.jobs[index].focus = nil
                        }
                    }
                }.buttonStyle(.bordered).font(.subheadline)
                if let precision, let crop = job.crop, let image {
                    precisionPanel(precision, crop: crop, bounds: job.focus ?? ImagePipeline.bounds(image))
                }
            }
            HStack {
                if index > 0 {
                    Button("上一张") { model.current -= 1 }.buttonStyle(.bordered)
                }
                Button("跳过") { onDecision(.skip) }.buttonStyle(.bordered)
                Button {
                    onDecision(.keep)
                } label: {
                    Text("确认这张").frame(maxWidth: .infinity)
                }.buttonStyle(.borderedProminent).disabled(image == nil || job.crop == nil)
            }
        }
    }

    private func precisionPanel(_ edge: CropEdges, crop: PixelRect, bounds: PixelRect) -> some View {
        let edges: [(CropEdges, String, Int)] = [
            (.left, "左边", crop.left), (.top, "上边", crop.top),
            (.right, "右边", crop.right), (.bottom, "下边", crop.bottom)
        ]
        let coordinate = edges.first { $0.0 == edge }?.2 ?? 0
        return VStack(spacing: 5) {
            HStack {
                ForEach(edges.indices, id: \.self) { i in
                    Button(edges[i].1) { precision = edges[i].0 }
                        .tint(edge == edges[i].0 ? JingcaiStyle.accent : .secondary)
                }
            }
            HStack {
                ForEach([-5, -1, 0, 1, 5], id: \.self) { amount in
                    if amount == 0 {
                        Text("\(coordinate) px").monospacedDigit().frame(maxWidth: .infinity)
                    } else {
                        Button(amount > 0 ? "+\(amount)" : "\(amount)") {
                            let dx = edge.intersection(.horizontal).isEmpty ? 0 : amount
                            let dy = edge.intersection(.vertical).isEmpty ? 0 : amount
                            model.updateCrop(at: index, crop.adjusted(edge, dx: dx, dy: dy, in: bounds))
                        }
                    }
                }
            }
        }
        .font(.footnote)
        .buttonStyle(.bordered)
    }

    private func load() async {
        loadError = nil
        do {
            let data = try await ImagePipeline.rawData(job.input)
            let needsSuggestion = job.automatic == nil
            let area = job.focus
            let prepared = try await Task.detached(priority: .userInitiated) {
                let original = try ImagePipeline.decode(data)
                let localImage = try area.map { try ImagePipeline.slice(original, $0) }
                let suggestion = needsSuggestion ? try ImagePipeline.suggest(original) : nil
                return (original, localImage, suggestion)
            }.value
            guard !Task.isCancelled else { return }
            if let crop = prepared.2, model.jobs[index].automatic == nil {
                model.jobs[index].automatic = crop
                model.jobs[index].crop = crop
            }
            model.jobs[index].failed = false
            image = prepared.0
            focusedImage = prepared.1
        } catch {
            if !Task.isCancelled {
                model.jobs[index].failed = true
                loadError = error.localizedDescription
            }
        }
    }

    private func recognizeRegion() async {
        guard let image, let chosen = rough, model.status == nil else { return }
        model.status = "正在识别所选区域…"
        defer { model.status = nil }
        do {
            let result = try await Task.detached(priority: .userInitiated) {
                (try ImagePipeline.suggest(image, region: chosen), try ImagePipeline.slice(image, chosen))
            }.value
            model.jobs[index].automatic = result.0
            model.jobs[index].crop = result.0
            model.jobs[index].focus = chosen
            model.jobs[index].decision = .pending
            focusedImage = result.1
            local = false
            rough = nil
        } catch { model.error = error.localizedDescription }
    }
}

struct SaveReviewView: View {
    @ObservedObject var model: JingcaiModel
    let goToJob: (Int) -> Void
    let showResults: () -> Void
    @State private var choosingFolder = false

    private var confirmed: Int { model.jobs.filter { $0.decision == .keep }.count }
    private var saved: Int { model.jobs.filter(\.saved).count }
    private var remaining: Int { confirmed - saved }

    var body: some View {
        List {
            Section {
                Button {
                    choosingFolder = true
                } label: {
                    VStack(alignment: .leading, spacing: 5) {
                        Text("保存位置").font(.caption).foregroundStyle(.secondary)
                        Text(model.batchFolder.title)
                    }
                }
                Text("已确认 \(confirmed) 张 · 已保存 \(saved) 张")
            }
            Section {
                ForEach(model.jobs.indices, id: \.self) { index in
                    let item = model.jobs[index]
                    Button { goToJob(index) } label: {
                        HStack {
                            Text("截图 \(index + 1)").foregroundStyle(.primary)
                            Spacer()
                            Text(state(item)).foregroundStyle(.secondary)
                        }
                    }.disabled(item.saved)
                }
            }
        }
        .navigationTitle("确认保存")
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(model.status != nil)
        .disabled(model.status != nil)
        .safeAreaInset(edge: .bottom) {
            if let status = model.status {
                ProgressView(status).padding()
            } else if remaining > 0 {
                Button {
                    Task { await model.export() }
                } label: {
                    Text("开始保存 · \(remaining) 张").frame(maxWidth: .infinity).padding(.vertical, 6)
                }.buttonStyle(.borderedProminent).padding(.horizontal, 15).padding(.bottom, 6)
            } else if saved > 0 {
                Button("查看成果", action: showResults).buttonStyle(.borderedProminent).padding(.bottom, 6)
            }
        }
        .sheet(isPresented: $choosingFolder) { DestinationPicker(model: model, forBatch: true) }
    }

    private func state(_ item: CropJob) -> String {
        if item.saved { return "已保存" }
        if item.failed { return "读取失败" }
        switch item.decision {
        case .pending: return "待确认"
        case .skip: return "已跳过"
        case .keep: return item.crop?.sizeLabel ?? "已确认"
        }
    }
}

struct ResultsView: View {
    @ObservedObject var model: JingcaiModel

    var body: some View {
        Group {
            if model.results.isEmpty {
                ContentUnavailableView("还没有裁剪成果", systemImage: "photo.stack")
            } else {
                List(model.results) { item in
                    NavigationLink {
                        ResultPhotoView(item: item)
                    } label: {
                        HStack(spacing: 12) {
                            ResultThumbnail(item: item)
                                .frame(width: 54, height: 54)
                                .background(JingcaiStyle.panel)
                                .clipShape(RoundedRectangle(cornerRadius: 7))
                            VStack(alignment: .leading, spacing: 4) {
                                Text(item.filename).lineLimit(1)
                                Text(item.crop.sizeLabel).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("裁剪成果")
        .navigationBarTitleDisplayMode(.inline)
    }
}

private struct ResultThumbnail: View {
    let item: ExportedImage
    @State private var image: CGImage?

    var body: some View {
        Rectangle().fill(.clear).overlay {
            if let image { Image(decorative: image, scale: 1).resizable().scaledToFill() }
            else { Image(systemName: "photo").foregroundStyle(.secondary) }
        }
        .clipped()
        .task(id: item.id) {
            let preview = try? await Task.detached(priority: .utility) {
                try ImagePipeline.decode(Storage.read(item), limit: 160)
            }.value
            if !Task.isCancelled { image = preview }
        }
    }
}

private struct ResultPhotoView: View {
    let item: ExportedImage
    @State private var image: CGImage?
    @State private var shareURL: URL?
    @State private var error: String?

    var body: some View {
        Group {
            if let image {
                Image(decorative: image, scale: 1).resizable().scaledToFit()
            } else if let error {
                Text(error).foregroundStyle(.secondary)
            } else {
                ProgressView("正在读取…")
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(.black)
        .navigationTitle(item.crop.sizeLabel)
        .toolbar {
            if let shareURL {
                ShareLink(item: shareURL) { Image(systemName: "square.and.arrow.up") }
            }
        }
        .task {
            do {
                let result = try await Task.detached(priority: .userInitiated) {
                    let data = try Storage.read(item)
                    return (try ImagePipeline.decode(data, limit: 1920), try Storage.temporaryCopy(of: item, data: data))
                }.value
                image = result.0
                shareURL = result.1
            } catch { self.error = error.localizedDescription }
        }
    }
}
