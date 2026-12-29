import AVFoundation
import CoreMedia
import Foundation
import ImageIO
import UniformTypeIdentifiers

enum LivePhotoAssemblerError: Error, LocalizedError {
    case unreadableImageSource
    case unsupportedImageType
    case failedToCreateImageDestination
    case failedToPrepareImageMetadata
    case imageCopyFailed(String)
    case missingVideoTrack
    case failedToCreateMetadataFormat(OSStatus)
    case failedToStartReading(String)
    case failedToStartWriting(String)
    case transcodeFailed(String)

    var errorDescription: String? {
        switch self {
        case .unreadableImageSource:
            return "Unable to open primary image source"
        case .unsupportedImageType:
            return "Unsupported primary image container type"
        case .failedToCreateImageDestination:
            return "Unable to create ImageIO destination"
        case .failedToPrepareImageMetadata:
            return "Unable to prepare ImageIO MakerNote metadata"
        case .imageCopyFailed(let detail):
            return "Lossless ImageIO copy failed: \(detail)"
        case .missingVideoTrack:
            return "Companion video contains no video track"
        case .failedToCreateMetadataFormat(let status):
            return "Failed to create timed metadata format description (status \(status))"
        case .failedToStartReading(let detail):
            return "Failed to start AVAssetReader: \(detail)"
        case .failedToStartWriting(let detail):
            return "Failed to start AVAssetWriter: \(detail)"
        case .transcodeFailed(let detail):
            return "Failed to assemble Live Photo movie: \(detail)"
        }
    }
}

/// Output URLs and shared content identifier produced by `LivePhotoAssembler`.
struct AssembledLivePhoto: Equatable {
    let assetIdentifier: String
    let photoURL: URL
    let videoURL: URL
}

/// Pure offline lossless Live Photo assembler using `ImageIO` and `AVFoundation`.
///
/// - Injects `kCGImagePropertyMakerAppleDictionary["17"] = assetIdentifier` via
///   `CGImageDestinationCopyImageSource` without re-encoding pixels.
/// - Re-muxes video (and optional audio) into a `.mov` container carrying
///   `com.apple.quicktime.content.identifier` and a timed metadata track for
///   `com.apple.quicktime.still-image-time`.
///
/// Zero `PHPhotoLibrary` dependency. Never mutates or deletes input files.
enum LivePhotoAssembler {
    static let contentIdentifierKey = "com.apple.quicktime.content.identifier"
    static let stillImageTimeKey = "com.apple.quicktime.still-image-time"
    private static let makerNoteContentIDKey = "17"

    static func assemble(
        photoURL: URL,
        videoURL: URL,
        workingDirectory: URL,
        presentationTimestampUs: Int64? = nil,
        assetIdentifier: String = UUID().uuidString
    ) async throws -> AssembledLivePhoto {
        try Task.checkCancellation()

        let fm = FileManager.default
        try fm.createDirectory(at: workingDirectory, withIntermediateDirectories: true)

        guard let source = CGImageSourceCreateWithURL(photoURL as CFURL, nil) else {
            throw LivePhotoAssemblerError.unreadableImageSource
        }
        guard let sourceType = CGImageSourceGetType(source) else {
            throw LivePhotoAssemblerError.unsupportedImageType
        }

        let ext = preferredExtension(for: sourceType as String, fallbackURL: photoURL)
        let outPhotoURL = workingDirectory.appendingPathComponent("live-\(assetIdentifier).\(ext)")
        let outMovURL = workingDirectory.appendingPathComponent("live-\(assetIdentifier).mov")

        do {
            try injectAssetIdentifierLosslessly(
                source: source,
                sourceType: sourceType,
                destinationURL: outPhotoURL,
                assetIdentifier: assetIdentifier
            )

            try Task.checkCancellation()

            try await assembleLivePhotoMovie(
                sourceVideoURL: videoURL,
                destinationMovURL: outMovURL,
                assetIdentifier: assetIdentifier,
                presentationTimestampUs: presentationTimestampUs
            )

            return AssembledLivePhoto(
                assetIdentifier: assetIdentifier,
                photoURL: outPhotoURL,
                videoURL: outMovURL
            )
        } catch {
            try? fm.removeItem(at: outPhotoURL)
            try? fm.removeItem(at: outMovURL)
            throw error
        }
    }

    // MARK: - ImageIO Lossless MakerNote Injection

    private static func injectAssetIdentifierLosslessly(
        source: CGImageSource,
        sourceType: CFString,
        destinationURL: URL,
        assetIdentifier: String
    ) throws {
        let fm = FileManager.default
        if fm.fileExists(atPath: destinationURL.path) {
            try fm.removeItem(at: destinationURL)
        }

        guard let destination = CGImageDestinationCreateWithURL(
            destinationURL as CFURL,
            sourceType,
            1,
            nil
        ) else {
            throw LivePhotoAssemblerError.failedToCreateImageDestination
        }

        if UTType(sourceType as String) == .jpeg {
            // For JPEG, CGImageDestinationCopyImageSource preserves the compressed
            // scan bytes verbatim when given a CGImageMetadata carrying the binary
            // Apple MakerNote payload. We construct a minimal 1x1 JPEG in memory
            // solely to obtain that MakerNote container, remove dummy dimension/color
            // tags, and merge it into the source image.
            let makerNoteMeta = try makeMakerNoteMetadata(assetIdentifier: assetIdentifier)
            let options: [CFString: Any] = [
                kCGImageDestinationMetadata: makerNoteMeta,
                kCGImageDestinationMergeMetadata: true,
            ]
            var copyError: Unmanaged<CFError>?
            let copied = CGImageDestinationCopyImageSource(
                destination,
                source,
                options as CFDictionary,
                &copyError
            )
            guard copied else {
                let detail = copyError?.takeRetainedValue().localizedDescription ?? "unknown error"
                throw LivePhotoAssemblerError.imageCopyFailed(detail)
            }
            return
        }

        // On macOS ImageIO, CGImageDestinationCopyImageSource silently drops
        // kCGImagePropertyMakerAppleDictionary key "17" for HEIC/HEIF containers.
        // Use CGImageDestinationAddImageFromSource so MakerNote "17" and all
        // existing EXIF/TIFF/GPS/Orientation/color properties are written intact.
        var properties = (CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any]) ?? [:]
        var makerApple = (properties[kCGImagePropertyMakerAppleDictionary] as? [String: Any]) ?? [:]
        makerApple[makerNoteContentIDKey] = assetIdentifier
        properties[kCGImagePropertyMakerAppleDictionary] = makerApple

        CGImageDestinationAddImageFromSource(destination, source, 0, properties as CFDictionary)
        guard CGImageDestinationFinalize(destination) else {
            throw LivePhotoAssemblerError.imageCopyFailed("CGImageDestinationFinalize failed")
        }
    }

    private static func makeMakerNoteMetadata(assetIdentifier: String) throws -> CGImageMetadata {
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        guard let ctx = CGContext(
            data: nil,
            width: 1,
            height: 1,
            bitsPerComponent: 8,
            bytesPerRow: 4,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ), let pixel = ctx.makeImage() else {
            throw LivePhotoAssemblerError.failedToPrepareImageMetadata
        }

        let buf = NSMutableData()
        guard let dummyDest = CGImageDestinationCreateWithData(
            buf,
            UTType.jpeg.identifier as CFString,
            1,
            nil
        ) else {
            throw LivePhotoAssemblerError.failedToPrepareImageMetadata
        }

        CGImageDestinationAddImage(
            dummyDest,
            pixel,
            [kCGImagePropertyMakerAppleDictionary: [makerNoteContentIDKey: assetIdentifier]] as CFDictionary
        )
        guard CGImageDestinationFinalize(dummyDest),
              let dummySource = CGImageSourceCreateWithData(buf, nil),
              let rawMeta = CGImageSourceCopyMetadataAtIndex(dummySource, 0, nil),
              let mutableMeta = CGImageMetadataCreateMutableCopy(rawMeta) else {
            throw LivePhotoAssemblerError.failedToPrepareImageMetadata
        }

        // Remove synthetic 1x1 tags so the source image's own EXIF values are preserved.
        CGImageMetadataRemoveTagWithPath(mutableMeta, nil, "exif:PixelXDimension" as CFString)
        CGImageMetadataRemoveTagWithPath(mutableMeta, nil, "exif:PixelYDimension" as CFString)
        CGImageMetadataRemoveTagWithPath(mutableMeta, nil, "exif:ColorSpace" as CFString)
        return mutableMeta
    }

    private static func preferredExtension(for utiString: String, fallbackURL: URL) -> String {
        if let utType = UTType(utiString), let ext = utType.preferredFilenameExtension {
            return ext
        }
        let fallback = fallbackURL.pathExtension
        return fallback.isEmpty ? "jpg" : fallback.lowercased()
    }

    // MARK: - AVFoundation .mov Assembly

    private static func assembleLivePhotoMovie(
        sourceVideoURL: URL,
        destinationMovURL: URL,
        assetIdentifier: String,
        presentationTimestampUs: Int64?
    ) async throws {
        let fm = FileManager.default
        if fm.fileExists(atPath: destinationMovURL.path) {
            try fm.removeItem(at: destinationMovURL)
        }

        let asset = AVURLAsset(url: sourceVideoURL)
        let videoTracks = try await asset.loadTracks(withMediaType: .video)
        guard let videoTrack = videoTracks.first else {
            throw LivePhotoAssemblerError.missingVideoTrack
        }
        let audioTracks = try await asset.loadTracks(withMediaType: .audio)
        let assetDuration = try await asset.load(.duration)
        let videoTransform = try await videoTrack.load(.preferredTransform)
        let videoFormatDescriptions = try await videoTrack.load(.formatDescriptions)
        let existingMetadata = try await asset.load(.metadata)

        let reader = try AVAssetReader(asset: asset)
        let writer = try AVAssetWriter(outputURL: destinationMovURL, fileType: .mov)

        // Preserve non-conflicting QuickTime metadata and inject our content identifier.
        var topLevelMetadata: [AVMetadataItem] = []
        for item in existingMetadata {
            if let key = item.key as? String, key == contentIdentifierKey {
                continue
            }
            topLevelMetadata.append(item)
        }
        let identifierItem = AVMutableMetadataItem()
        identifierItem.key = contentIdentifierKey as NSString
        identifierItem.keySpace = .quickTimeMetadata
        identifierItem.value = assetIdentifier as NSString
        identifierItem.dataType = kCMMetadataBaseDataType_UTF8 as String
        topLevelMetadata.append(identifierItem)
        writer.metadata = topLevelMetadata

        // Video pass-through (zero re-encoding).
        let videoReaderOutput = AVAssetReaderTrackOutput(track: videoTrack, outputSettings: nil)
        videoReaderOutput.alwaysCopiesSampleData = false
        guard reader.canAdd(videoReaderOutput) else {
            throw LivePhotoAssemblerError.failedToStartReading("cannot add video track output")
        }
        reader.add(videoReaderOutput)

        let videoHint = videoFormatDescriptions.first
        let videoWriterInput = AVAssetWriterInput(
            mediaType: .video,
            outputSettings: nil,
            sourceFormatHint: videoHint
        )
        videoWriterInput.expectsMediaDataInRealTime = false
        videoWriterInput.transform = videoTransform
        guard writer.canAdd(videoWriterInput) else {
            throw LivePhotoAssemblerError.failedToStartWriting("cannot add video writer input")
        }
        writer.add(videoWriterInput)

        // Optional audio pass-through.
        var audioPipes: [(AVAssetReaderTrackOutput, AVAssetWriterInput)] = []
        for audioTrack in audioTracks {
            let audioFormatDescriptions = try await audioTrack.load(.formatDescriptions)
            let audioOutput = AVAssetReaderTrackOutput(track: audioTrack, outputSettings: nil)
            audioOutput.alwaysCopiesSampleData = false
            let audioInput = AVAssetWriterInput(
                mediaType: .audio,
                outputSettings: nil,
                sourceFormatHint: audioFormatDescriptions.first
            )
            audioInput.expectsMediaDataInRealTime = false
            if reader.canAdd(audioOutput) && writer.canAdd(audioInput) {
                reader.add(audioOutput)
                writer.add(audioInput)
                audioPipes.append((audioOutput, audioInput))
            }
        }

        // Timed metadata track carrying com.apple.quicktime.still-image-time.
        let metadataSpec: [String: Any] = [
            kCMMetadataFormatDescriptionMetadataSpecificationKey_Identifier as String:
                "mdta/\(stillImageTimeKey)",
            kCMMetadataFormatDescriptionMetadataSpecificationKey_DataType as String:
                kCMMetadataBaseDataType_SInt8 as String,
        ]
        var formatDesc: CMFormatDescription?
        let status = CMMetadataFormatDescriptionCreateWithMetadataSpecifications(
            allocator: kCFAllocatorDefault,
            metadataType: kCMMetadataFormatType_Boxed,
            metadataSpecifications: [metadataSpec] as CFArray,
            formatDescriptionOut: &formatDesc
        )
        guard status == noErr, let metadataFormatDesc = formatDesc else {
            throw LivePhotoAssemblerError.failedToCreateMetadataFormat(status)
        }

        let metadataWriterInput = AVAssetWriterInput(
            mediaType: .metadata,
            outputSettings: nil,
            sourceFormatHint: metadataFormatDesc
        )
        metadataWriterInput.expectsMediaDataInRealTime = false
        let metadataAdaptor = AVAssetWriterInputMetadataAdaptor(assetWriterInput: metadataWriterInput)
        guard writer.canAdd(metadataWriterInput) else {
            throw LivePhotoAssemblerError.failedToStartWriting("cannot add metadata writer input")
        }
        writer.add(metadataWriterInput)
        if metadataWriterInput.canAddTrackAssociation(
            withTrackOf: videoWriterInput,
            type: AVAssetTrack.AssociationType.metadataReferent.rawValue
        ) {
            metadataWriterInput.addTrackAssociation(
                withTrackOf: videoWriterInput,
                type: AVAssetTrack.AssociationType.metadataReferent.rawValue
            )
        }

        guard writer.startWriting() else {
            throw LivePhotoAssemblerError.failedToStartWriting(
                writer.error?.localizedDescription ?? "unknown error"
            )
        }
        guard reader.startReading() else {
            writer.cancelWriting()
            throw LivePhotoAssemblerError.failedToStartReading(
                reader.error?.localizedDescription ?? "unknown error"
            )
        }

        writer.startSession(atSourceTime: .zero)

        // Append the still-image-time timed metadata group.
        let stillTime = clampedStillTime(
            presentationTimestampUs: presentationTimestampUs,
            duration: assetDuration
        )
        let groupDuration = stillTimeDuration(start: stillTime, duration: assetDuration)
        let stillItem = AVMutableMetadataItem()
        stillItem.key = stillImageTimeKey as NSString
        stillItem.keySpace = .quickTimeMetadata
        stillItem.value = NSNumber(value: Int8(0))
        stillItem.dataType = kCMMetadataBaseDataType_SInt8 as String
        let group = AVTimedMetadataGroup(
            items: [stillItem],
            timeRange: CMTimeRange(start: stillTime, duration: groupDuration)
        )
        metadataAdaptor.append(group)
        metadataWriterInput.markAsFinished()

        // Drain video and audio tracks concurrently without blocking Swift's cooperative pool.
        let pipeItems: [(AVAssetReaderTrackOutput, AVAssetWriterInput, String)] =
            [(videoReaderOutput, videoWriterInput, "video")]
            + audioPipes.enumerated().map { ($0.element.0, $0.element.1, "audio-\($0.offset)") }
        let transferBox = _AVTransferBox(reader: reader, writer: writer, totalPipes: pipeItems.count)

        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            let completeIfDone: @Sendable () -> Void = {
                guard let outcome = transferBox.markPipeFinished() else { return }
                if let err = outcome {
                    transferBox.reader.cancelReading()
                    transferBox.writer.cancelWriting()
                    cont.resume(throwing: err)
                    return
                }
                if transferBox.reader.status == .failed {
                    transferBox.writer.cancelWriting()
                    cont.resume(throwing: LivePhotoAssemblerError.transcodeFailed(
                        transferBox.reader.error?.localizedDescription ?? "reader failed"
                    ))
                    return
                }
                transferBox.writer.finishWriting {
                    if transferBox.writer.status == .completed {
                        cont.resume()
                    } else {
                        cont.resume(throwing: LivePhotoAssemblerError.transcodeFailed(
                            transferBox.writer.error?.localizedDescription ?? "writer status \(transferBox.writer.status.rawValue)"
                        ))
                    }
                }
            }

            for (output, input, label) in pipeItems {
                let pipe = _AVPipeBox(output: output, input: input, label: label)
                let queue = DispatchQueue(label: "io.photosend.livephoto.\(label)")
                pipe.input.requestMediaDataWhenReady(on: queue) {
                    while pipe.input.isReadyForMoreMediaData {
                        if Task.isCancelled {
                            transferBox.recordError(CancellationError())
                            pipe.input.markAsFinished()
                            completeIfDone()
                            return
                        }
                        if let sampleBuffer = pipe.output.copyNextSampleBuffer() {
                            if !pipe.input.append(sampleBuffer) {
                                transferBox.recordError(LivePhotoAssemblerError.transcodeFailed(
                                    transferBox.writer.error?.localizedDescription ?? "append failed on \(pipe.label)"
                                ))
                                pipe.input.markAsFinished()
                                completeIfDone()
                                return
                            }
                        } else {
                            pipe.input.markAsFinished()
                            completeIfDone()
                            return
                        }
                    }
                }
            }
        }
    }

    private final class _AVPipeBox: @unchecked Sendable {
        let output: AVAssetReaderTrackOutput
        let input: AVAssetWriterInput
        let label: String
        init(output: AVAssetReaderTrackOutput, input: AVAssetWriterInput, label: String) {
            self.output = output
            self.input = input
            self.label = label
        }
    }

    private final class _AVTransferBox: @unchecked Sendable {
        let reader: AVAssetReader
        let writer: AVAssetWriter
        private let totalPipes: Int
        private let lock = NSLock()
        private var finishedCount = 0
        private var firstError: Error?

        init(reader: AVAssetReader, writer: AVAssetWriter, totalPipes: Int) {
            self.reader = reader
            self.writer = writer
            self.totalPipes = totalPipes
        }

        func recordError(_ error: Error) {
            lock.lock()
            if firstError == nil { firstError = error }
            lock.unlock()
        }

        /// Returns non-nil `Optional<Error>` once all pipes have completed.
        func markPipeFinished() -> Error?? {
            lock.lock()
            defer { lock.unlock() }
            finishedCount += 1
            guard finishedCount == totalPipes else { return nil }
            return .some(firstError)
        }
    }

    private static func clampedStillTime(presentationTimestampUs: Int64?, duration: CMTime) -> CMTime {
        guard let us = presentationTimestampUs, us > 0 else {
            return .zero
        }
        let candidate = CMTime(value: us, timescale: 1_000_000)
        guard duration.isValid && duration.isNumeric && duration > .zero else {
            return .zero
        }
        return candidate < duration ? candidate : .zero
    }

    private static func stillTimeDuration(start: CMTime, duration: CMTime) -> CMTime {
        let preferred = CMTime(value: 1, timescale: 600)
        guard duration.isValid && duration.isNumeric && duration > start else {
            return preferred
        }
        let remaining = duration - start
        return remaining < preferred ? remaining : preferred
    }
}
