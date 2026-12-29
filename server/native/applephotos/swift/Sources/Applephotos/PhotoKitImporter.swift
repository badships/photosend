import CoreLocation
import Foundation
import Photos

/// Pure offline planner that decides how an `IngestRequest` maps to PhotoKit
/// resources, performing Motion Photo parsing, lossless Live Photo assembly,
/// and safe static fallback without touching `PHPhotoLibrary`.
enum MediaImportPlanner {
    enum ImportKind {
        case staticPhoto(url: URL, filename: String)
        case video(url: URL, filename: String)
        case livePhoto(photoURL: URL, photoFilename: String, videoURL: URL, videoFilename: String)
    }

    struct ImportPlan {
        let kind: ImportKind
        let degradedStatic: Bool
    }

    static func prepare(req: IngestRequest, workingDirectory: URL) async throws -> ImportPlan {
        let primaryURL = URL(fileURLWithPath: req.primaryTempPath)

        switch req.mediaType {
        case .mediaTypePhoto:
            return ImportPlan(
                kind: .staticPhoto(url: primaryURL, filename: req.filename),
                degradedStatic: false
            )

        case .mediaTypeVideo:
            return ImportPlan(
                kind: .video(url: primaryURL, filename: req.filename),
                degradedStatic: false
            )

        case .mediaTypeMotionPhoto:
            if req.strippedStatic {
                return ImportPlan(
                    kind: .staticPhoto(url: primaryURL, filename: req.filename),
                    degradedStatic: false
                )
            }
            do {
                guard let extracted = try MotionPhotoParser.parseAndExtract(
                    fileURL: primaryURL,
                    workingDirectory: workingDirectory
                ) else {
                    return ImportPlan(
                        kind: .staticPhoto(url: primaryURL, filename: req.filename),
                        degradedStatic: true
                    )
                }
                let assembled = try await LivePhotoAssembler.assemble(
                    photoURL: extracted.primaryURL,
                    videoURL: extracted.videoURL,
                    workingDirectory: workingDirectory,
                    presentationTimestampUs: extracted.layout.presentationTimestampUs
                )
                return ImportPlan(
                    kind: .livePhoto(
                        photoURL: assembled.photoURL,
                        photoFilename: req.filename,
                        videoURL: assembled.videoURL,
                        videoFilename: pairedVideoFilename(from: req.filename)
                    ),
                    degradedStatic: false
                )
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                return ImportPlan(
                    kind: .staticPhoto(url: primaryURL, filename: req.filename),
                    degradedStatic: true
                )
            }

        case .mediaTypeLivePhotoPair:
            let companionURL = URL(fileURLWithPath: req.companionTempPath)
            do {
                let assembled = try await LivePhotoAssembler.assemble(
                    photoURL: primaryURL,
                    videoURL: companionURL,
                    workingDirectory: workingDirectory
                )
                return ImportPlan(
                    kind: .livePhoto(
                        photoURL: assembled.photoURL,
                        photoFilename: req.filename,
                        videoURL: assembled.videoURL,
                        videoFilename: pairedVideoFilename(from: req.companionFilename)
                    ),
                    degradedStatic: false
                )
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                return ImportPlan(
                    kind: .staticPhoto(url: primaryURL, filename: req.filename),
                    degradedStatic: true
                )
            }
        }
    }

    static func pairedVideoFilename(from name: String) -> String {
        let base = URL(fileURLWithPath: name).deletingPathExtension().lastPathComponent
        let stem = base.isEmpty ? "live" : base
        return "\(stem).mov"
    }
}

/// Silent PhotoKit importer that persists media into the system Photos library
/// and adds each imported asset to the `"PhotoSend"` custom album.
///
/// Never launches or activates `Photos.app` and never mutates or deletes the
/// caller's staged source files.
final class PhotoKitImporter: Importer {
    static let albumTitle = "PhotoSend"
    private let committer = PhotoKitCommitter(albumTitle: PhotoKitImporter.albumTitle)

    func ingest(req: IngestRequest) async throws -> IngestResponse {
        try Task.checkCancellation()
        try validateRequest(req)

        let status = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        guard status == .authorized || status == .limited else {
            throw ApplephotosError.permissionDenied
        }

        try Task.checkCancellation()

        let scratchDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("photosend-import-\(UUID().uuidString)", isDirectory: true)
        defer {
            try? FileManager.default.removeItem(at: scratchDir)
        }

        let plan = try await MediaImportPlanner.prepare(req: req, workingDirectory: scratchDir)
        try Task.checkCancellation()

        let localIdentifier = try await committer.commit(plan: plan, req: req)
        return IngestResponse(
            degradedStatic: plan.degradedStatic,
            assetLocalIdentifier: localIdentifier
        )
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

/// Serializes PhotoKit album lookup/creation and `performChanges` so concurrent
/// first-time imports never race to create duplicate `"PhotoSend"` albums.
private actor PhotoKitCommitter {
    private let albumTitle: String

    init(albumTitle: String) {
        self.albumTitle = albumTitle
    }

    func commit(plan: MediaImportPlanner.ImportPlan, req: IngestRequest) async throws -> String {
        let existingAlbum = fetchPhotoSendAlbum()
        let title = albumTitle
        var createdLocalID = ""

        do {
            try await PHPhotoLibrary.shared().performChanges {
                let request = PHAssetCreationRequest.forAsset()
                request.creationDate = req.takenAt
                if let gps = req.gps {
                    if let altitude = gps.altitude {
                        request.location = CLLocation(
                            coordinate: CLLocationCoordinate2D(latitude: gps.latitude, longitude: gps.longitude),
                            altitude: altitude,
                            horizontalAccuracy: 0,
                            verticalAccuracy: 0,
                            timestamp: req.takenAt
                        )
                    } else {
                        request.location = CLLocation(latitude: gps.latitude, longitude: gps.longitude)
                    }
                }

                switch plan.kind {
                case .staticPhoto(let url, let filename):
                    let opts = PHAssetResourceCreationOptions()
                    opts.shouldMoveFile = false
                    opts.originalFilename = filename
                    request.addResource(with: .photo, fileURL: url, options: opts)

                case .video(let url, let filename):
                    let opts = PHAssetResourceCreationOptions()
                    opts.shouldMoveFile = false
                    opts.originalFilename = filename
                    request.addResource(with: .video, fileURL: url, options: opts)

                case .livePhoto(let photoURL, let photoFilename, let videoURL, let videoFilename):
                    let photoOpts = PHAssetResourceCreationOptions()
                    photoOpts.shouldMoveFile = false
                    photoOpts.originalFilename = photoFilename
                    request.addResource(with: .photo, fileURL: photoURL, options: photoOpts)

                    let videoOpts = PHAssetResourceCreationOptions()
                    videoOpts.shouldMoveFile = false
                    videoOpts.originalFilename = videoFilename
                    request.addResource(with: .pairedVideo, fileURL: videoURL, options: videoOpts)
                }

                if let placeholder = request.placeholderForCreatedAsset {
                    createdLocalID = placeholder.localIdentifier
                    let albumRequest: PHAssetCollectionChangeRequest?
                    if let existingAlbum {
                        albumRequest = PHAssetCollectionChangeRequest(for: existingAlbum)
                    } else {
                        albumRequest = PHAssetCollectionChangeRequest.creationRequestForAssetCollection(
                            withTitle: title
                        )
                    }
                    albumRequest?.addAssets([placeholder] as NSArray)
                }
            }
        } catch let error as PHPhotosError {
            if error.code == .accessUserDenied || error.code == .accessRestricted {
                throw ApplephotosError.permissionDenied
            }
            throw ApplephotosError.importFailed
        } catch {
            throw ApplephotosError.importFailed
        }

        return createdLocalID
    }

    private func fetchPhotoSendAlbum() -> PHAssetCollection? {
        let options = PHFetchOptions()
        options.predicate = NSPredicate(format: "title = %@", albumTitle)
        options.fetchLimit = 1
        let collections = PHAssetCollection.fetchAssetCollections(
            with: .album,
            subtype: .albumRegular,
            options: options
        )
        return collections.firstObject
    }
}
