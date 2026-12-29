import CoreLocation
import Foundation
import ImageIO
import Photos
import UniformTypeIdentifiers

// MARK: - Error Types

enum PhotoKitImportStage: String, Sendable {
    case prepareInput = "prepare_input"
    case motionPhotoParse = "motion_photo_parse"
    case assembleLivePhoto = "assemble_live_photo"
    case performChanges = "perform_changes"
    case fallbackStaticPhoto = "fallback_static_photo"
}

/// Structured `LocalizedError` carrying the failing stage and underlying
/// `NSError` details so MyGo FFI forwards the real error message to Go instead
/// of collapsing it to a bare `ApplephotosError.importFailed`.
struct PhotoKitImportError: Error, LocalizedError, Sendable {
    let stage: PhotoKitImportStage
    let detail: String
    let fallbackDetail: String?

    init(stage: PhotoKitImportStage, detail: String, fallbackDetail: String? = nil) {
        self.stage = stage
        self.detail = detail
        self.fallbackDetail = fallbackDetail
    }

    init(stage: PhotoKitImportStage, underlying: Error) {
        self.stage = stage
        self.detail = Self.describeError(underlying)
        self.fallbackDetail = nil
    }

    var errorDescription: String? {
        if let fallbackDetail {
            return "[\(stage.rawValue)] \(detail); [\(PhotoKitImportStage.fallbackStaticPhoto.rawValue)] \(fallbackDetail)"
        }
        return "[\(stage.rawValue)] \(detail)"
    }

    static func describeError(_ error: Error) -> String {
        if let importError = error as? PhotoKitImportError, let desc = importError.errorDescription {
            return desc
        }
        let nsError = error as NSError
        var description = nsError.localizedDescription
        if let localizedError = error as? LocalizedError,
           let locDesc = localizedError.errorDescription,
           !locDesc.isEmpty {
            description = locDesc
        }
        return "domain=\(nsError.domain) code=\(nsError.code) description=\(description)"
    }

    static func isPermissionDeniedError(_ error: Error) -> Bool {
        if case ApplephotosError.permissionDenied = error {
            return true
        }
        if let photosError = error as? PHPhotosError {
            return photosError.code == .accessUserDenied || photosError.code == .accessRestricted
        }
        let nsError = error as NSError
        if nsError.domain == PHPhotosError.errorDomain {
            return nsError.code == PHPhotosError.Code.accessUserDenied.rawValue
                || nsError.code == PHPhotosError.Code.accessRestricted.rawValue
        }
        return false
    }
}

// MARK: - Media Type & Extension Resolution

enum MediaRole: String, Sendable {
    case image
    case video
}

struct ResolvedMediaType: Equatable, Sendable {
    let fileExtension: String
    let uniformTypeIdentifier: String
}

enum MediaTypeResolver {
    private static let maxHeaderBytes = 64

    static func resolve(
        sourceURL: URL,
        hintFilename: String,
        role: MediaRole
    ) throws -> ResolvedMediaType {
        if let fromHint = resolveFromFilename(hintFilename, role: role) {
            return fromHint
        }
        if let fromContent = detectFromContent(fileURL: sourceURL, role: role) {
            return fromContent
        }
        throw PhotoKitImportError(
            stage: .prepareInput,
            detail: "unable to determine valid \(role.rawValue) media type for '\(hintFilename)' (source extension: '.\(sourceURL.pathExtension)')"
        )
    }

    static func resolveFromFilename(_ filename: String, role: MediaRole) -> ResolvedMediaType? {
        let ext = URL(fileURLWithPath: filename).pathExtension.lowercased()
        guard !ext.isEmpty,
              let utType = UTType(filenameExtension: ext),
              !utType.isDynamic,
              matches(utType: utType, role: role) else {
            return nil
        }
        return ResolvedMediaType(
            fileExtension: ext,
            uniformTypeIdentifier: utType.identifier
        )
    }

    static func detectFromContent(fileURL: URL, role: MediaRole) -> ResolvedMediaType? {
        switch role {
        case .image:
            if let fromImageIO = detectImageWithImageIO(fileURL: fileURL) {
                return fromImageIO
            }
            return detectFromMagicBytes(fileURL: fileURL, role: .image)
        case .video:
            return detectFromMagicBytes(fileURL: fileURL, role: .video)
        }
    }

    static func normalizedFilename(from hint: String, resolvedExtension: String) -> String {
        let baseName = URL(fileURLWithPath: hint).lastPathComponent
        guard !baseName.isEmpty, baseName != "/" else {
            return "media.\(resolvedExtension)"
        }
        let currentExt = URL(fileURLWithPath: baseName).pathExtension.lowercased()
        if currentExt == resolvedExtension {
            return baseName
        }
        let stem = URL(fileURLWithPath: baseName).deletingPathExtension().lastPathComponent
        let safeStem = stem.isEmpty ? "media" : stem
        return "\(safeStem).\(resolvedExtension)"
    }

    static func utiForURL(_ url: URL, fallback: String) -> String {
        let ext = url.pathExtension.lowercased()
        if !ext.isEmpty, let utType = UTType(filenameExtension: ext), !utType.isDynamic {
            return utType.identifier
        }
        return fallback
    }

    private static func matches(utType: UTType, role: MediaRole) -> Bool {
        switch role {
        case .image:
            return utType.conforms(to: .image)
        case .video:
            return utType.conforms(to: .movie)
        }
    }

    private static func detectImageWithImageIO(fileURL: URL) -> ResolvedMediaType? {
        guard let source = CGImageSourceCreateWithURL(fileURL as CFURL, nil),
              let typeCF = CGImageSourceGetType(source),
              let utType = UTType(typeCF as String),
              !utType.isDynamic,
              utType.conforms(to: .image) else {
            return nil
        }
        let ext = preferredExtension(for: utType)
        guard !ext.isEmpty else { return nil }
        return ResolvedMediaType(
            fileExtension: ext,
            uniformTypeIdentifier: utType.identifier
        )
    }

    private static func preferredExtension(for utType: UTType) -> String {
        if utType == .jpeg { return "jpg" }
        if let ext = utType.preferredFilenameExtension?.lowercased(), !ext.isEmpty {
            return ext
        }
        switch utType.identifier {
        case "public.heic": return "heic"
        case "public.heif": return "heif"
        case "public.avif": return "avif"
        case "public.png": return "png"
        case "com.compuserve.gif": return "gif"
        case "org.webmproject.webp": return "webp"
        case "public.tiff": return "tiff"
        case "com.microsoft.bmp": return "bmp"
        default: return ""
        }
    }

    private static func detectFromMagicBytes(fileURL: URL, role: MediaRole) -> ResolvedMediaType? {
        guard let handle = try? FileHandle(forReadingFrom: fileURL) else {
            return nil
        }
        defer { try? handle.close() }
        guard let data = try? handle.read(upToCount: maxHeaderBytes), !data.isEmpty else {
            return nil
        }
        let bytes = [UInt8](data)

        if role == .image {
            if bytes.count >= 3 && bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF {
                return ResolvedMediaType(fileExtension: "jpg", uniformTypeIdentifier: UTType.jpeg.identifier)
            }
            if bytes.count >= 8
                && bytes[0] == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47
                && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A {
                return ResolvedMediaType(fileExtension: "png", uniformTypeIdentifier: UTType.png.identifier)
            }
            if bytes.count >= 6
                && bytes[0] == 0x47 && bytes[1] == 0x49 && bytes[2] == 0x46 && bytes[3] == 0x38
                && (bytes[4] == 0x37 || bytes[4] == 0x39) && bytes[5] == 0x61 {
                return ResolvedMediaType(fileExtension: "gif", uniformTypeIdentifier: UTType.gif.identifier)
            }
            if bytes.count >= 12
                && ascii(bytes, 0..<4) == "RIFF" && ascii(bytes, 8..<12) == "WEBP" {
                return ResolvedMediaType(fileExtension: "webp", uniformTypeIdentifier: UTType.webP.identifier)
            }
            if bytes.count >= 4
                && ((bytes[0] == 0x49 && bytes[1] == 0x49 && bytes[2] == 0x2A && bytes[3] == 0x00)
                    || (bytes[0] == 0x4D && bytes[1] == 0x4D && bytes[2] == 0x00 && bytes[3] == 0x2A)) {
                return ResolvedMediaType(fileExtension: "tiff", uniformTypeIdentifier: UTType.tiff.identifier)
            }
            if bytes.count >= 2 && bytes[0] == 0x42 && bytes[1] == 0x4D {
                return ResolvedMediaType(fileExtension: "bmp", uniformTypeIdentifier: UTType.bmp.identifier)
            }
        }

        return detectISOFTYP(bytes, role: role)
    }

    private static func detectISOFTYP(_ bytes: [UInt8], role: MediaRole) -> ResolvedMediaType? {
        guard bytes.count >= 12, ascii(bytes, 4..<8) == "ftyp" else {
            return nil
        }
        let boxSize32 = (UInt32(bytes[0]) << 24)
            | (UInt32(bytes[1]) << 16)
            | (UInt32(bytes[2]) << 8)
            | UInt32(bytes[3])
        guard boxSize32 == 0 || boxSize32 == 1 || boxSize32 >= 16 else {
            return nil
        }
        let limit: Int
        if boxSize32 >= 16 {
            limit = min(bytes.count, Int(boxSize32))
        } else {
            limit = bytes.count
        }
        let major = ascii(bytes, 8..<12)
        var compatible: [String] = []
        var offset = 16
        while offset + 4 <= limit {
            compatible.append(ascii(bytes, offset..<(offset + 4)))
            offset += 4
        }

        let heicBrands: Set<String> = ["heic", "heix", "hevc", "hevx", "heim", "heis", "hevm", "hevs"]
        let heifContainerBrands: Set<String> = ["heif", "mif1", "msf1"]
        let avifBrands: Set<String> = ["avif", "avis"]
        let m4vBrands: Set<String> = ["M4V ", "M4VP"]
        let mp4Brands: Set<String> = [
            "isom", "iso2", "iso3", "iso4", "iso5", "iso6",
            "mp41", "mp42", "avc1", "hvc1", "hev1", "av01",
            "f4v ", "mmp4", "dash", "mp71", "3gp4", "3gp5", "3gp6", "3g2a",
        ]

        switch role {
        case .image:
            if heicBrands.contains(major) {
                return ResolvedMediaType(fileExtension: "heic", uniformTypeIdentifier: UTType.heic.identifier)
            }
            if avifBrands.contains(major) {
                let uti = UTType("public.avif")?.identifier ?? "public.avif"
                return ResolvedMediaType(fileExtension: "avif", uniformTypeIdentifier: uti)
            }
            if heifContainerBrands.contains(major) {
                if compatible.contains(where: { heicBrands.contains($0) }) {
                    return ResolvedMediaType(fileExtension: "heic", uniformTypeIdentifier: UTType.heic.identifier)
                }
                if compatible.contains(where: { avifBrands.contains($0) }) {
                    let uti = UTType("public.avif")?.identifier ?? "public.avif"
                    return ResolvedMediaType(fileExtension: "avif", uniformTypeIdentifier: uti)
                }
                return ResolvedMediaType(fileExtension: "heif", uniformTypeIdentifier: UTType.heif.identifier)
            }
            if compatible.contains(where: { heicBrands.contains($0) }) {
                return ResolvedMediaType(fileExtension: "heic", uniformTypeIdentifier: UTType.heic.identifier)
            }
            if compatible.contains(where: { avifBrands.contains($0) }) {
                let uti = UTType("public.avif")?.identifier ?? "public.avif"
                return ResolvedMediaType(fileExtension: "avif", uniformTypeIdentifier: uti)
            }
            if compatible.contains(where: { heifContainerBrands.contains($0) }) {
                return ResolvedMediaType(fileExtension: "heif", uniformTypeIdentifier: UTType.heif.identifier)
            }
            return nil

        case .video:
            if major == "qt  " {
                return ResolvedMediaType(fileExtension: "mov", uniformTypeIdentifier: UTType.quickTimeMovie.identifier)
            }
            if m4vBrands.contains(major) {
                let uti = UTType("com.apple.m4v-video")?.identifier ?? UTType.mpeg4Movie.identifier
                return ResolvedMediaType(fileExtension: "m4v", uniformTypeIdentifier: uti)
            }
            if mp4Brands.contains(major) {
                return ResolvedMediaType(fileExtension: "mp4", uniformTypeIdentifier: UTType.mpeg4Movie.identifier)
            }
            if compatible.contains(where: { mp4Brands.contains($0) }) {
                return ResolvedMediaType(fileExtension: "mp4", uniformTypeIdentifier: UTType.mpeg4Movie.identifier)
            }
            if compatible.contains("qt  ") {
                return ResolvedMediaType(fileExtension: "mov", uniformTypeIdentifier: UTType.quickTimeMovie.identifier)
            }
            return nil
        }
    }

    private static func ascii(_ bytes: [UInt8], _ range: Range<Int>) -> String {
        String(bytes: bytes[range], encoding: .ascii) ?? ""
    }
}

// MARK: - Import Planning

/// Pure offline planner that stages read-only source files with valid media
/// extensions, resolves explicit UTIs, performs Motion Photo parsing and
/// lossless Live Photo assembly, and prepares static fallback resources without
/// touching `PHPhotoLibrary`.
enum MediaImportPlanner {
    typealias FileLinker = (_ at: URL, _ to: URL) throws -> Void

    static let defaultFileLinker: FileLinker = { source, destination in
        try FileManager.default.linkItem(at: source, to: destination)
    }

    struct StagedInput: Equatable, Sendable {
        let url: URL
        let originalFilename: String
        let uniformTypeIdentifier: String
    }

    enum ImportKind: Equatable, Sendable {
        case staticPhoto(url: URL, filename: String, uniformTypeIdentifier: String)
        case video(url: URL, filename: String, uniformTypeIdentifier: String)
        case livePhoto(
            photoURL: URL,
            photoFilename: String,
            photoUTI: String,
            videoURL: URL,
            videoFilename: String,
            videoUTI: String
        )
    }

    struct ImportPlan: Equatable, Sendable {
        let kind: ImportKind
        let degradedStatic: Bool
        let degradeReason: String?
        let fallbackStaticPhoto: StagedInput?

        init(
            kind: ImportKind,
            degradedStatic: Bool,
            degradeReason: String? = nil,
            fallbackStaticPhoto: StagedInput?
        ) {
            self.kind = kind
            self.degradedStatic = degradedStatic
            self.degradeReason = degradeReason
            self.fallbackStaticPhoto = fallbackStaticPhoto
        }
    }

    static func prepare(
        req: IngestRequest,
        workingDirectory: URL,
        fileLinker: @escaping FileLinker = defaultFileLinker
    ) async throws -> ImportPlan {
        let primaryRole: MediaRole = (req.mediaType == .mediaTypeVideo) ? .video : .image
        let stagedPrimary = try stageInput(
            sourcePath: req.primaryTempPath,
            hintFilename: req.filename,
            role: primaryRole,
            prefix: "input-primary",
            workingDirectory: workingDirectory,
            fileLinker: fileLinker
        )

        switch req.mediaType {
        case .mediaTypePhoto:
            return ImportPlan(
                kind: .staticPhoto(
                    url: stagedPrimary.url,
                    filename: stagedPrimary.originalFilename,
                    uniformTypeIdentifier: stagedPrimary.uniformTypeIdentifier
                ),
                degradedStatic: false,
                fallbackStaticPhoto: nil
            )

        case .mediaTypeVideo:
            return ImportPlan(
                kind: .video(
                    url: stagedPrimary.url,
                    filename: stagedPrimary.originalFilename,
                    uniformTypeIdentifier: stagedPrimary.uniformTypeIdentifier
                ),
                degradedStatic: false,
                fallbackStaticPhoto: nil
            )

        case .mediaTypeMotionPhoto:
            if req.strippedStatic {
                return ImportPlan(
                    kind: .staticPhoto(
                        url: stagedPrimary.url,
                        filename: stagedPrimary.originalFilename,
                        uniformTypeIdentifier: stagedPrimary.uniformTypeIdentifier
                    ),
                    degradedStatic: false,
                    degradeReason: nil,
                    fallbackStaticPhoto: nil
                )
            }
            let extracted: ExtractedMotionPhoto
            do {
                switch try MotionPhotoParser.parseAndExtractWithReason(
                    fileURL: stagedPrimary.url,
                    workingDirectory: workingDirectory
                ) {
                case .extracted(let parsed):
                    extracted = parsed
                case .unknown(let reason):
                    let degradeReason = PhotoKitImportError(
                        stage: .motionPhotoParse,
                        detail: reason
                    ).errorDescription
                    return ImportPlan(
                        kind: .staticPhoto(
                            url: stagedPrimary.url,
                            filename: stagedPrimary.originalFilename,
                            uniformTypeIdentifier: stagedPrimary.uniformTypeIdentifier
                        ),
                        degradedStatic: true,
                        degradeReason: degradeReason,
                        fallbackStaticPhoto: nil
                    )
                }
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                let degradeReason = PhotoKitImportError(
                    stage: .motionPhotoParse,
                    underlying: error
                ).errorDescription
                return ImportPlan(
                    kind: .staticPhoto(
                        url: stagedPrimary.url,
                        filename: stagedPrimary.originalFilename,
                        uniformTypeIdentifier: stagedPrimary.uniformTypeIdentifier
                    ),
                    degradedStatic: true,
                    degradeReason: degradeReason,
                    fallbackStaticPhoto: nil
                )
            }

            let extractedUTI: String = {
                switch extracted.layout.primaryContainer {
                case .jpeg: return UTType.jpeg.identifier
                case .heic: return UTType.heic.identifier
                }
            }()
            let extractedFilename = MediaTypeResolver.normalizedFilename(
                from: stagedPrimary.originalFilename,
                resolvedExtension: extracted.layout.primaryFileExtension
            )
            let fallback = StagedInput(
                url: extracted.primaryURL,
                originalFilename: extractedFilename,
                uniformTypeIdentifier: extractedUTI
            )

            do {
                let assembled = try await LivePhotoAssembler.assemble(
                    photoURL: extracted.primaryURL,
                    videoURL: extracted.videoURL,
                    workingDirectory: workingDirectory,
                    presentationTimestampUs: extracted.layout.presentationTimestampUs
                )
                let photoUTI = MediaTypeResolver.utiForURL(assembled.photoURL, fallback: extractedUTI)
                return ImportPlan(
                    kind: .livePhoto(
                        photoURL: assembled.photoURL,
                        photoFilename: extractedFilename,
                        photoUTI: photoUTI,
                        videoURL: assembled.videoURL,
                        videoFilename: pairedVideoFilename(from: extractedFilename),
                        videoUTI: UTType.quickTimeMovie.identifier
                    ),
                    degradedStatic: false,
                    degradeReason: nil,
                    fallbackStaticPhoto: fallback
                )
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                let degradeReason = PhotoKitImportError(
                    stage: .assembleLivePhoto,
                    underlying: error
                ).errorDescription
                return ImportPlan(
                    kind: .staticPhoto(
                        url: fallback.url,
                        filename: fallback.originalFilename,
                        uniformTypeIdentifier: fallback.uniformTypeIdentifier
                    ),
                    degradedStatic: true,
                    degradeReason: degradeReason,
                    fallbackStaticPhoto: nil
                )
            }

        case .mediaTypeLivePhotoPair:
            let stagedCompanion = try stageInput(
                sourcePath: req.companionTempPath,
                hintFilename: req.companionFilename,
                role: .video,
                prefix: "input-companion",
                workingDirectory: workingDirectory,
                fileLinker: fileLinker
            )
            do {
                let assembled = try await LivePhotoAssembler.assemble(
                    photoURL: stagedPrimary.url,
                    videoURL: stagedCompanion.url,
                    workingDirectory: workingDirectory
                )
                let photoUTI = MediaTypeResolver.utiForURL(
                    assembled.photoURL,
                    fallback: stagedPrimary.uniformTypeIdentifier
                )
                return ImportPlan(
                    kind: .livePhoto(
                        photoURL: assembled.photoURL,
                        photoFilename: stagedPrimary.originalFilename,
                        photoUTI: photoUTI,
                        videoURL: assembled.videoURL,
                        videoFilename: pairedVideoFilename(from: stagedCompanion.originalFilename),
                        videoUTI: UTType.quickTimeMovie.identifier
                    ),
                    degradedStatic: false,
                    degradeReason: nil,
                    fallbackStaticPhoto: stagedPrimary
                )
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                let degradeReason = PhotoKitImportError(
                    stage: .assembleLivePhoto,
                    underlying: error
                ).errorDescription
                return ImportPlan(
                    kind: .staticPhoto(
                        url: stagedPrimary.url,
                        filename: stagedPrimary.originalFilename,
                        uniformTypeIdentifier: stagedPrimary.uniformTypeIdentifier
                    ),
                    degradedStatic: true,
                    degradeReason: degradeReason,
                    fallbackStaticPhoto: nil
                )
            }
        }
    }

    static func stageInput(
        sourcePath: String,
        hintFilename: String,
        role: MediaRole,
        prefix: String,
        workingDirectory: URL,
        fileLinker: FileLinker = defaultFileLinker
    ) throws -> StagedInput {
        let sourceURL = URL(fileURLWithPath: sourcePath)
        let resolved = try MediaTypeResolver.resolve(
            sourceURL: sourceURL,
            hintFilename: hintFilename,
            role: role
        )
        let originalFilename = MediaTypeResolver.normalizedFilename(
            from: hintFilename,
            resolvedExtension: resolved.fileExtension
        )
        let destinationURL = workingDirectory
            .appendingPathComponent("\(prefix)-\(UUID().uuidString).\(resolved.fileExtension)")

        let fm = FileManager.default
        do {
            try fm.createDirectory(at: workingDirectory, withIntermediateDirectories: true)
        } catch {
            throw PhotoKitImportError(stage: .prepareInput, underlying: error)
        }

        if fm.fileExists(atPath: destinationURL.path) {
            try? fm.removeItem(at: destinationURL)
        }

        do {
            try fileLinker(sourceURL, destinationURL)
        } catch {
            if fm.fileExists(atPath: destinationURL.path) {
                try? fm.removeItem(at: destinationURL)
            }
            do {
                try fm.copyItem(at: sourceURL, to: destinationURL)
            } catch let copyError {
                throw PhotoKitImportError(
                    stage: .prepareInput,
                    detail: "link failed (\(PhotoKitImportError.describeError(error))); copy failed (\(PhotoKitImportError.describeError(copyError)))"
                )
            }
        }

        return StagedInput(
            url: destinationURL,
            originalFilename: originalFilename,
            uniformTypeIdentifier: resolved.uniformTypeIdentifier
        )
    }

    static func pairedVideoFilename(from name: String) -> String {
        let base = URL(fileURLWithPath: name).deletingPathExtension().lastPathComponent
        let stem = base.isEmpty ? "live" : base
        return "\(stem).mov"
    }
}

// MARK: - PhotoKit Client Abstraction

struct PhotoAssetResource: Equatable, Sendable {
    enum ResourceType: Equatable, Sendable {
        case photo
        case video
        case pairedVideo
    }

    let type: ResourceType
    let fileURL: URL
    let originalFilename: String
    let uniformTypeIdentifier: String
    let shouldMoveFile: Bool
}

struct PhotoAssetCreationSpec: Equatable, Sendable {
    let takenAt: Date
    let gps: GPS?
    let resources: [PhotoAssetResource]
}

struct PhotoCommitResult: Equatable, Sendable {
    let localIdentifier: String
    let degradedStatic: Bool
    let degradeReason: String?

    init(
        localIdentifier: String,
        degradedStatic: Bool,
        degradeReason: String? = nil
    ) {
        self.localIdentifier = localIdentifier
        self.degradedStatic = degradedStatic
        self.degradeReason = degradeReason
    }
}

protocol PhotoLibraryClient: Sendable {
    func authorizationStatus() -> PHAuthorizationStatus
    func requestAuthorization() async -> PHAuthorizationStatus
    func createAsset(_ spec: PhotoAssetCreationSpec) async throws -> String
    func addAsset(localIdentifier: String, toAlbumTitled title: String) async throws
}

final class SystemPhotoLibraryClient: PhotoLibraryClient {
    func authorizationStatus() -> PHAuthorizationStatus {
        PHPhotoLibrary.authorizationStatus(for: .readWrite)
    }

    func requestAuthorization() async -> PHAuthorizationStatus {
        await PHPhotoLibrary.requestAuthorization(for: .readWrite)
    }

    func createAsset(_ spec: PhotoAssetCreationSpec) async throws -> String {
        var createdLocalID = ""
        try await PHPhotoLibrary.shared().performChanges {
            let request = PHAssetCreationRequest.forAsset()
            request.creationDate = spec.takenAt
            if let gps = spec.gps {
                if let altitude = gps.altitude {
                    request.location = CLLocation(
                        coordinate: CLLocationCoordinate2D(latitude: gps.latitude, longitude: gps.longitude),
                        altitude: altitude,
                        horizontalAccuracy: 0,
                        verticalAccuracy: 0,
                        timestamp: spec.takenAt
                    )
                } else {
                    request.location = CLLocation(latitude: gps.latitude, longitude: gps.longitude)
                }
            }

            for resource in spec.resources {
                let opts = PHAssetResourceCreationOptions()
                opts.shouldMoveFile = resource.shouldMoveFile
                opts.originalFilename = resource.originalFilename
                opts.uniformTypeIdentifier = resource.uniformTypeIdentifier

                let phType: PHAssetResourceType
                switch resource.type {
                case .photo: phType = .photo
                case .video: phType = .video
                case .pairedVideo: phType = .pairedVideo
                }
                request.addResource(with: phType, fileURL: resource.fileURL, options: opts)
            }

            if let placeholder = request.placeholderForCreatedAsset {
                createdLocalID = placeholder.localIdentifier
            }
        }
        return createdLocalID
    }

    func addAsset(localIdentifier: String, toAlbumTitled title: String) async throws {
        guard !localIdentifier.isEmpty else { return }
        let existingAlbum = fetchAlbum(titled: title)
        let assets = PHAsset.fetchAssets(withLocalIdentifiers: [localIdentifier], options: nil)
        guard let asset = assets.firstObject else { return }

        try await PHPhotoLibrary.shared().performChanges {
            let albumRequest: PHAssetCollectionChangeRequest?
            if let existingAlbum {
                albumRequest = PHAssetCollectionChangeRequest(for: existingAlbum)
            } else {
                albumRequest = PHAssetCollectionChangeRequest.creationRequestForAssetCollection(
                    withTitle: title
                )
            }
            albumRequest?.addAssets([asset] as NSArray)
        }
    }

    private func fetchAlbum(titled title: String) -> PHAssetCollection? {
        let options = PHFetchOptions()
        options.predicate = NSPredicate(format: "title = %@", title)
        options.fetchLimit = 1
        let collections = PHAssetCollection.fetchAssetCollections(
            with: .album,
            subtype: .albumRegular,
            options: options
        )
        return collections.firstObject
    }
}

// MARK: - Importer & Committer

/// Silent PhotoKit importer that persists media into the system Photos library
/// and adds each imported asset to the `"PhotoSend"` custom album.
///
/// Never launches or activates `Photos.app` and never mutates or deletes the
/// caller's staged source files.
final class PhotoKitImporter: Importer {
    static let albumTitle = "PhotoSend"

    private let client: any PhotoLibraryClient
    private let committer: PhotoKitCommitter
    private let fileLinker: MediaImportPlanner.FileLinker

    init(
        client: any PhotoLibraryClient = SystemPhotoLibraryClient(),
        fileLinker: @escaping MediaImportPlanner.FileLinker = MediaImportPlanner.defaultFileLinker
    ) {
        self.client = client
        self.committer = PhotoKitCommitter(albumTitle: Self.albumTitle, client: client)
        self.fileLinker = fileLinker
    }

    func authorizationStatus() async throws -> AuthorizationStatus {
        try Task.checkCancellation()
        return Self.mapAuthorizationStatus(client.authorizationStatus())
    }

    func requestAuthorization() async throws -> AuthorizationStatus {
        try Task.checkCancellation()
        return Self.mapAuthorizationStatus(await client.requestAuthorization())
    }

    func ingest(req: IngestRequest) async throws -> IngestResponse {
        try Task.checkCancellation()
        try validateRequest(req)

        let status = await client.requestAuthorization()
        guard status == .authorized || status == .limited else {
            throw ApplephotosError.permissionDenied
        }

        try Task.checkCancellation()

        let scratchDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("photosend-import-\(UUID().uuidString)", isDirectory: true)
        defer {
            try? FileManager.default.removeItem(at: scratchDir)
        }

        let plan = try await MediaImportPlanner.prepare(
            req: req,
            workingDirectory: scratchDir,
            fileLinker: fileLinker
        )
        try Task.checkCancellation()

        let result = try await committer.commit(plan: plan, req: req)
        return IngestResponse(
            degradedStatic: result.degradedStatic,
            degradeReason: result.degradedStatic ? (result.degradeReason ?? "") : "",
            assetLocalIdentifier: result.localIdentifier
        )
    }

    static func mapAuthorizationStatus(_ status: PHAuthorizationStatus) -> AuthorizationStatus {
        switch status {
        case .notDetermined:
            return .authorizationStatusNotDetermined
        case .authorized:
            return .authorizationStatusAuthorized
        case .limited:
            return .authorizationStatusLimited
        case .denied:
            return .authorizationStatusDenied
        case .restricted:
            return .authorizationStatusRestricted
        @unknown default:
            return .authorizationStatusDenied
        }
    }

    // MARK: - Validation

    private func validateRequest(_ req: IngestRequest) throws {
        guard !req.primaryTempPath.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw ApplephotosError.invalidInput
        }
        try ensureRegularFile(path: req.primaryTempPath)

        if req.mediaType == .mediaTypeLivePhotoPair {
            guard !req.companionTempPath.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  !req.companionFilename.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                throw ApplephotosError.invalidInput
            }
            try ensureRegularFile(path: req.companionTempPath)
        } else if !req.companionTempPath.isEmpty || !req.companionFilename.isEmpty {
            throw ApplephotosError.invalidInput
        }
    }

    private func ensureRegularFile(path: String) throws {
        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: path, isDirectory: &isDir), !isDir.boolValue else {
            throw ApplephotosError.invalidInput
        }
    }
}

/// Splits primary asset creation from album membership and serializes album
/// lookup/creation so concurrent first-time imports never race to create
/// duplicate `"PhotoSend"` albums.
actor PhotoKitCommitter {
    private let albumTitle: String
    private let client: any PhotoLibraryClient
    private var albumQueueTail: Task<Void, Never>?

    init(albumTitle: String, client: any PhotoLibraryClient) {
        self.albumTitle = albumTitle
        self.client = client
    }

    func commit(plan: MediaImportPlanner.ImportPlan, req: IngestRequest) async throws -> PhotoCommitResult {
        let primarySpec = Self.makeSpec(kind: plan.kind, req: req)
        let localIdentifier: String
        var degradedOnCommit = false
        var degradeReason: String? = plan.degradedStatic ? plan.degradeReason : nil

        do {
            localIdentifier = try await client.createAsset(primarySpec)
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            if PhotoKitImportError.isPermissionDeniedError(error) {
                throw ApplephotosError.permissionDenied
            }
            if case .livePhoto = plan.kind, let fallback = plan.fallbackStaticPhoto {
                let fallbackSpec = PhotoAssetCreationSpec(
                    takenAt: req.takenAt,
                    gps: req.gps,
                    resources: [
                        PhotoAssetResource(
                            type: .photo,
                            fileURL: fallback.url,
                            originalFilename: fallback.originalFilename,
                            uniformTypeIdentifier: fallback.uniformTypeIdentifier,
                            shouldMoveFile: false
                        ),
                    ]
                )
                do {
                    localIdentifier = try await client.createAsset(fallbackSpec)
                    degradedOnCommit = true
                    degradeReason = PhotoKitImportError(
                        stage: .performChanges,
                        underlying: error
                    ).errorDescription
                } catch is CancellationError {
                    throw CancellationError()
                } catch let fallbackError {
                    if PhotoKitImportError.isPermissionDeniedError(fallbackError) {
                        throw ApplephotosError.permissionDenied
                    }
                    throw PhotoKitImportError(
                        stage: .performChanges,
                        detail: PhotoKitImportError.describeError(error),
                        fallbackDetail: PhotoKitImportError.describeError(fallbackError)
                    )
                }
            } else {
                throw PhotoKitImportError(stage: .performChanges, underlying: error)
            }
        }

        await enqueueAlbumAdd(localIdentifier: localIdentifier)

        let degradedStatic = plan.degradedStatic || degradedOnCommit
        return PhotoCommitResult(
            localIdentifier: localIdentifier,
            degradedStatic: degradedStatic,
            degradeReason: degradedStatic ? degradeReason : nil
        )
    }

    private func enqueueAlbumAdd(localIdentifier: String) async {
        let previous = albumQueueTail
        let title = albumTitle
        let client = self.client
        let task = Task<Void, Never> {
            if let previous {
                await previous.value
            }
            do {
                try await client.addAsset(localIdentifier: localIdentifier, toAlbumTitled: title)
            } catch {
                // Album membership is best-effort and must never fail or roll back
                // an asset already committed to the main Photos library.
            }
        }
        albumQueueTail = task
        await task.value
    }

    private static func makeSpec(kind: MediaImportPlanner.ImportKind, req: IngestRequest) -> PhotoAssetCreationSpec {
        let resources: [PhotoAssetResource]
        switch kind {
        case .staticPhoto(let url, let filename, let uti):
            resources = [
                PhotoAssetResource(
                    type: .photo,
                    fileURL: url,
                    originalFilename: filename,
                    uniformTypeIdentifier: uti,
                    shouldMoveFile: false
                ),
            ]
        case .video(let url, let filename, let uti):
            resources = [
                PhotoAssetResource(
                    type: .video,
                    fileURL: url,
                    originalFilename: filename,
                    uniformTypeIdentifier: uti,
                    shouldMoveFile: false
                ),
            ]
        case .livePhoto(let photoURL, let photoFilename, let photoUTI, let videoURL, let videoFilename, let videoUTI):
            resources = [
                PhotoAssetResource(
                    type: .photo,
                    fileURL: photoURL,
                    originalFilename: photoFilename,
                    uniformTypeIdentifier: photoUTI,
                    shouldMoveFile: false
                ),
                PhotoAssetResource(
                    type: .pairedVideo,
                    fileURL: videoURL,
                    originalFilename: videoFilename,
                    uniformTypeIdentifier: videoUTI,
                    shouldMoveFile: false
                ),
            ]
        }
        return PhotoAssetCreationSpec(takenAt: req.takenAt, gps: req.gps, resources: resources)
    }
}
