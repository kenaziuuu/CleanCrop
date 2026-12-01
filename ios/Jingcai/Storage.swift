import Foundation

struct SaveFolder: Codable, Equatable, Identifiable {
    let id: String
    let title: String
    let bookmark: Data?

    static let local = SaveFolder(id: "local", title: "文件 › 在我的 iPhone › 净裁 › 净裁", bookmark: nil)

    static func fromPicker(_ url: URL) throws -> SaveFolder {
        guard url.startAccessingSecurityScopedResource() else { throw StorageProblem.folder }
        defer { url.stopAccessingSecurityScopedResource() }
        return SaveFolder(id: UUID().uuidString, title: url.lastPathComponent,
                          bookmark: try url.bookmarkData(options: .minimalBookmark))
    }

    func withDirectory<Result>(_ action: (URL) throws -> Result) throws -> Result {
        if let bookmark {
            var stale = false
            let url = try URL(resolvingBookmarkData: bookmark, options: .withoutUI,
                              relativeTo: nil, bookmarkDataIsStale: &stale)
            guard !stale, url.startAccessingSecurityScopedResource() else { throw StorageProblem.folder }
            defer { url.stopAccessingSecurityScopedResource() }
            return try action(url)
        }
        let documents = try FileManager.default.url(for: .documentDirectory, in: .userDomainMask,
                                                    appropriateFor: nil, create: true)
        let directory = documents.appendingPathComponent("净裁", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return try action(directory)
    }
}

struct ExportedImage: Codable, Identifiable {
    let filename: String
    let folder: SaveFolder
    let crop: PixelRect
    var id: String { filename }
}

enum StorageProblem: LocalizedError {
    case folder
    var errorDescription: String? { "无法访问所选文件夹，请重新选择保存位置。" }
}

enum Storage {
    static func write(_ png: Data, filename: String, folder: SaveFolder) throws {
        try folder.withDirectory { base in
            let output = base.appendingPathComponent(filename)
            if folder.bookmark == nil {
                try png.write(to: output, options: .atomic)
                return
            }
            var coordinationError: NSError?
            var writeError: Error?
            NSFileCoordinator().coordinate(writingItemAt: output, options: .forReplacing,
                                         error: &coordinationError) { destination in
                do { try png.write(to: destination, options: .atomic) }
                catch { writeError = error }
            }
            if let error = coordinationError { throw error }
            if let error = writeError { throw error }
        }
    }

    static func read(_ item: ExportedImage) throws -> Data {
        try item.folder.withDirectory { base in
            let url = base.appendingPathComponent(item.filename)
            if item.folder.bookmark == nil { return try Data(contentsOf: url) }
            var coordinationError: NSError?
            var result: Result<Data, Error>?
            NSFileCoordinator().coordinate(readingItemAt: url, options: [],
                                         error: &coordinationError) { source in
                result = Result { try Data(contentsOf: source) }
            }
            if let coordinationError { throw coordinationError }
            guard let result else { throw StorageProblem.folder }
            return try result.get()
        }
    }

    static func temporaryCopy(of result: ExportedImage, data: Data) throws -> URL {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("JingcaiShare", isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let url = folder.appendingPathComponent(result.filename)
        try data.write(to: url, options: .atomic)
        return url
    }
}
