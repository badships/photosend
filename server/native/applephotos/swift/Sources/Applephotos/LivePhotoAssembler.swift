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
    case imageVerificationFailed(String)
    case movieVerificationFailed(String)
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
        case .imageVerificationFailed(let detail):
            return "Assembled image verification failed: \(detail)"
        case .movieVerificationFailed(let detail):
            return "Assembled movie verification failed: \(detail)"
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
/// - Injects `kCGImagePropertyMakerAppleDictionary["17"] = assetIdentifier`
///   without re-encoding pixels (direct JPEG APP1 EXIF/MakerNote binary patch
///   with ImageIO fallback; `CGImageDestinationAddImageFromSource` for HEIC).
/// - Re-muxes video (and optional audio) into a `.mov` container carrying
///   `com.apple.quicktime.content.identifier` and a timed metadata track for
///   `com.apple.quicktime.still-image-time`.
/// - Performs mandatory post-write readback verification of both outputs and
///   cleans up temporary files on any failure.
///
/// Zero `PHPhotoLibrary` dependency. Never mutates or deletes input files.
enum LivePhotoAssembler {
    static let contentIdentifierKey = "com.apple.quicktime.content.identifier"
    static let stillImageTimeKey = "com.apple.quicktime.still-image-time"
    private static let makerNoteContentIDKey = "17"
    private static let exifHeader = Array("Exif\0\0".utf8)
    private static let maxJPEGSegmentPayloadBytes = 65_533
    private static let exifIFDPointerTag: UInt16 = 0x8769
    private static let makerNoteTag: UInt16 = 0x927C
    private static let tiffTypeLong: UInt16 = 4
    private static let tiffTypeUndefined: UInt16 = 7
    private static let tiffTypeIFD: UInt16 = 13

    static func assemble(
        photoURL: URL,
        videoURL: URL,
        workingDirectory: URL,
        presentationTimestampUs: Int64? = nil,
        assetIdentifier: String = UUID().uuidString
    ) async throws -> AssembledLivePhoto {
        try await assemble(
            photoURL: photoURL,
            videoURL: videoURL,
            workingDirectory: workingDirectory,
            presentationTimestampUs: presentationTimestampUs,
            assetIdentifier: assetIdentifier,
            postAssembleVerifier: { outPhotoURL, outMovURL, expectedID in
                try await verifyAssembledLivePhoto(
                    photoURL: outPhotoURL,
                    videoURL: outMovURL,
                    assetIdentifier: expectedID
                )
            }
        )
    }

    static func assemble(
        photoURL: URL,
        videoURL: URL,
        workingDirectory: URL,
        presentationTimestampUs: Int64? = nil,
        assetIdentifier: String = UUID().uuidString,
        postAssembleVerifier: (_ photoURL: URL, _ videoURL: URL, _ assetIdentifier: String) async throws -> Void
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
                sourceURL: photoURL,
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

            try Task.checkCancellation()

            try await postAssembleVerifier(outPhotoURL, outMovURL, assetIdentifier)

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

    // MARK: - Post-Write Hard Verification

    static func verifyAssembledLivePhoto(
        photoURL: URL,
        videoURL: URL,
        assetIdentifier: String
    ) async throws {
        try verifyAssembledPhoto(photoURL: photoURL, assetIdentifier: assetIdentifier)
        try await verifyAssembledMovie(videoURL: videoURL, assetIdentifier: assetIdentifier)
    }

    private static func verifyAssembledPhoto(photoURL: URL, assetIdentifier: String) throws {
        guard let source = CGImageSourceCreateWithURL(photoURL as CFURL, nil) else {
            throw LivePhotoAssemblerError.imageVerificationFailed("unable to open output image for readback")
        }
        let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any]
        let makerApple = properties?[kCGImagePropertyMakerAppleDictionary] as? [String: Any]
        let actualID = makerApple?[makerNoteContentIDKey] as? String
        guard actualID == assetIdentifier else {
            throw LivePhotoAssemblerError.imageVerificationFailed(
                "MakerApple[\"17\"] mismatch: expected '\(assetIdentifier)', got '\(actualID ?? "<nil>")'"
            )
        }
    }

    private static func verifyAssembledMovie(videoURL: URL, assetIdentifier: String) async throws {
        let asset = AVURLAsset(url: videoURL)
        let metadata = try await asset.load(.metadata)
        let idItems = metadata.filter { ($0.key as? String) == contentIdentifierKey }
        guard idItems.count == 1 else {
            throw LivePhotoAssemblerError.movieVerificationFailed(
                "expected exactly 1 \(contentIdentifierKey) item, got \(idItems.count)"
            )
        }
        let actualID = try await idItems[0].load(.stringValue)
        guard actualID == assetIdentifier else {
            throw LivePhotoAssemblerError.movieVerificationFailed(
                "\(contentIdentifierKey) mismatch: expected '\(assetIdentifier)', got '\(actualID ?? "<nil>")'"
            )
        }

        let metaTracks = try await asset.loadTracks(withMediaType: .metadata)
        guard !metaTracks.isEmpty else {
            throw LivePhotoAssemblerError.movieVerificationFailed("missing timed metadata track")
        }

        let reader: AVAssetReader
        do {
            reader = try AVAssetReader(asset: asset)
        } catch {
            throw LivePhotoAssemblerError.movieVerificationFailed(
                "failed to create AVAssetReader: \(error.localizedDescription)"
            )
        }
        let adaptors: [AVAssetReaderOutputMetadataAdaptor] = metaTracks.compactMap { track in
            let output = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
            guard reader.canAdd(output) else { return nil }
            reader.add(output)
            return AVAssetReaderOutputMetadataAdaptor(assetReaderTrackOutput: output)
        }
        guard !adaptors.isEmpty else {
            throw LivePhotoAssemblerError.movieVerificationFailed("unable to attach metadata track reader output")
        }
        guard reader.startReading() else {
            throw LivePhotoAssemblerError.movieVerificationFailed(
                "failed to read timed metadata track: \(reader.error?.localizedDescription ?? "unknown error")"
            )
        }
        defer { reader.cancelReading() }

        var foundStillImageTime = false
        for adaptor in adaptors {
            while let group = adaptor.nextTimedMetadataGroup() {
                for item in group.items {
                    guard (item.key as? String) == stillImageTimeKey else { continue }
                    let num = try await item.load(.numberValue)
                    guard let intVal = num?.int8Value else {
                        throw LivePhotoAssemblerError.movieVerificationFailed(
                            "\(stillImageTimeKey) is not a readable Int8 value"
                        )
                    }
                    guard intVal == 0 else {
                        throw LivePhotoAssemblerError.movieVerificationFailed(
                            "\(stillImageTimeKey) mismatch: expected 0, got \(intVal)"
                        )
                    }
                    foundStillImageTime = true
                    break
                }
                if foundStillImageTime { break }
            }
            if foundStillImageTime { break }
        }
        guard foundStillImageTime else {
            throw LivePhotoAssemblerError.movieVerificationFailed("missing \(stillImageTimeKey) timed metadata item")
        }
    }

    // MARK: - ImageIO / Lossless JPEG APP1 MakerNote Injection

    private static func injectAssetIdentifierLosslessly(
        sourceURL: URL,
        source: CGImageSource,
        sourceType: CFString,
        destinationURL: URL,
        assetIdentifier: String
    ) throws {
        let fm = FileManager.default
        if fm.fileExists(atPath: destinationURL.path) {
            try fm.removeItem(at: destinationURL)
        }

        if UTType(sourceType as String) == .jpeg {
            if let sourceData = try? Data(contentsOf: sourceURL),
               let patchedData = patchJPEGWithAppleMakerNote(jpegData: sourceData, assetIdentifier: assetIdentifier) {
                do {
                    try patchedData.write(to: destinationURL, options: .atomic)
                    if (try? verifyAssembledPhoto(photoURL: destinationURL, assetIdentifier: assetIdentifier)) != nil {
                        return
                    }
                } catch {
                    // Fall through to ImageIO fallback below.
                }
                try? fm.removeItem(at: destinationURL)
            }

            try writeImageWithPropertiesFallback(
                source: source,
                sourceType: sourceType,
                destinationURL: destinationURL,
                assetIdentifier: assetIdentifier,
                lossyQuality: 1.0
            )
            return
        }

        // HEIC/HEIF path: preserve all existing properties and inject MakerApple["17"].
        try writeImageWithPropertiesFallback(
            source: source,
            sourceType: sourceType,
            destinationURL: destinationURL,
            assetIdentifier: assetIdentifier,
            lossyQuality: nil
        )
    }

    private static func writeImageWithPropertiesFallback(
        source: CGImageSource,
        sourceType: CFString,
        destinationURL: URL,
        assetIdentifier: String,
        lossyQuality: Double?
    ) throws {
        guard let destination = CGImageDestinationCreateWithURL(
            destinationURL as CFURL,
            sourceType,
            1,
            nil
        ) else {
            throw LivePhotoAssemblerError.failedToCreateImageDestination
        }

        var properties = (CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any]) ?? [:]
        var makerApple = (properties[kCGImagePropertyMakerAppleDictionary] as? [String: Any]) ?? [:]
        makerApple[makerNoteContentIDKey] = assetIdentifier
        properties[kCGImagePropertyMakerAppleDictionary] = makerApple
        if let lossyQuality {
            properties[kCGImageDestinationLossyCompressionQuality] = lossyQuality
        }

        CGImageDestinationAddImageFromSource(destination, source, 0, properties as CFDictionary)
        guard CGImageDestinationFinalize(destination) else {
            throw LivePhotoAssemblerError.imageCopyFailed("CGImageDestinationFinalize failed")
        }
    }

    // MARK: - Lossless JPEG APP1 EXIF / Apple MakerNote Binary Patcher

    /// Builds an Apple MakerNote binary payload with offsets relative to byte 0 of `"Apple iOS\0"`.
    static func buildAppleMakerNote(assetIdentifier: String) -> [UInt8] {
        var valueBytes = Array(assetIdentifier.utf8)
        valueBytes.append(0x00)
        let count = UInt32(valueBytes.count)

        var out: [UInt8] = []
        out.reserveCapacity(32 + (valueBytes.count > 4 ? valueBytes.count : 0))

        // 0..9: "Apple iOS\0"
        out.append(contentsOf: Array("Apple iOS\0".utf8))
        // 10..11: version 0x0001 (BE)
        out.append(contentsOf: [0x00, 0x01])
        // 12..13: byte order "MM" (BE)
        out.append(contentsOf: [0x4D, 0x4D])
        // 14..15: entry count = 1 (BE)
        out.append(contentsOf: [0x00, 0x01])
        // 16..27: IFD entry (tag=0x0011, type=ASCII(2), count=utf8.count+1, value/offset)
        appendU16(0x0011, littleEndian: false, into: &out)
        appendU16(0x0002, littleEndian: false, into: &out)
        appendU32(count, littleEndian: false, into: &out)
        if valueBytes.count <= 4 {
            out.append(contentsOf: valueBytes)
            if valueBytes.count < 4 {
                out.append(contentsOf: repeatElement(UInt8(0x00), count: 4 - valueBytes.count))
            }
        } else {
            // Offset 0x00000020 (32) relative to "Apple iOS\0" byte 0.
            appendU32(0x0000_0020, littleEndian: false, into: &out)
        }
        // 28..31: nextIFDOffset = 0
        appendU32(0x0000_0000, littleEndian: false, into: &out)
        // 32..: UTF-8 string + NUL when count > 4
        if valueBytes.count > 4 {
            out.append(contentsOf: valueBytes)
        }
        return out
    }

    private struct JPEGExifSegmentLocation {
        let segmentStart: Int
        let segmentEnd: Int
        let tiffStart: Int
        let tiffEnd: Int
    }

    private static func patchJPEGWithAppleMakerNote(jpegData: Data, assetIdentifier: String) -> Data? {
        let bytes = [UInt8](jpegData)
        guard bytes.count >= 4, bytes[0] == 0xFF, bytes[1] == 0xD8 else {
            return nil
        }

        let makerNote = buildAppleMakerNote(assetIdentifier: assetIdentifier)
        var firstExif: JPEGExifSegmentLocation?
        var insertOffsetAfterAPP0 = 2
        var sawFirstSegment = false
        var offset = 2

        while offset < bytes.count {
            guard bytes[offset] == 0xFF else {
                return nil
            }
            let segStart = offset
            offset += 1

            // Skip optional fill bytes (0xFF).
            var marker: UInt8 = 0xFF
            while marker == 0xFF {
                guard offset < bytes.count else { return nil }
                marker = bytes[offset]
                offset += 1
            }

            if marker == 0xDA || marker == 0xD9 {
                break
            }
            if marker == 0x00 {
                return nil
            }
            if marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7) {
                sawFirstSegment = true
                continue
            }

            guard offset + 2 <= bytes.count else { return nil }
            let segLen = (Int(bytes[offset]) << 8) | Int(bytes[offset + 1])
            guard segLen >= 2 else { return nil }
            let payloadStart = offset + 2
            let segEnd = payloadStart + segLen - 2
            guard segEnd <= bytes.count else { return nil }

            if !sawFirstSegment && marker == 0xE0 {
                insertOffsetAfterAPP0 = segEnd
            }
            sawFirstSegment = true

            if firstExif == nil,
               marker == 0xE1,
               segEnd - payloadStart >= exifHeader.count,
               Array(bytes[payloadStart..<(payloadStart + exifHeader.count)]) == exifHeader {
                firstExif = JPEGExifSegmentLocation(
                    segmentStart: segStart,
                    segmentEnd: segEnd,
                    tiffStart: payloadStart + exifHeader.count,
                    tiffEnd: segEnd
                )
                break
            }

            offset = segEnd
        }

        if let exif = firstExif {
            let sourceTIFF = Array(bytes[exif.tiffStart..<exif.tiffEnd])
            guard let patchedTIFF = patchTIFFWithAppleMakerNote(tiff: sourceTIFF, makerNote: makerNote) else {
                return nil
            }
            let newPayloadLen = exifHeader.count + patchedTIFF.count
            guard newPayloadLen <= maxJPEGSegmentPayloadBytes else {
                return nil
            }
            let segLen = UInt16(newPayloadLen + 2)
            var out = Data()
            out.reserveCapacity(bytes.count - (exif.segmentEnd - exif.segmentStart) + newPayloadLen + 4)
            out.append(contentsOf: bytes[0..<exif.segmentStart])
            out.append(contentsOf: [0xFF, 0xE1, UInt8(segLen >> 8), UInt8(segLen & 0xFF)])
            out.append(contentsOf: exifHeader)
            out.append(contentsOf: patchedTIFF)
            out.append(contentsOf: bytes[exif.segmentEnd..<bytes.count])
            return out
        }

        // Source JPEG has no APP1 Exif segment: insert a minimal valid one after SOI (or leading APP0).
        let minimalTIFF = buildMinimalExifTIFF(makerNote: makerNote)
        let newPayloadLen = exifHeader.count + minimalTIFF.count
        guard newPayloadLen <= maxJPEGSegmentPayloadBytes else {
            return nil
        }
        let segLen = UInt16(newPayloadLen + 2)
        var out = Data()
        out.reserveCapacity(bytes.count + newPayloadLen + 4)
        out.append(contentsOf: bytes[0..<insertOffsetAfterAPP0])
        out.append(contentsOf: [0xFF, 0xE1, UInt8(segLen >> 8), UInt8(segLen & 0xFF)])
        out.append(contentsOf: exifHeader)
        out.append(contentsOf: minimalTIFF)
        out.append(contentsOf: bytes[insertOffsetAfterAPP0..<bytes.count])
        return out
    }

    private struct TIFFEntry {
        let tag: UInt16
        var type: UInt16
        var count: UInt32
        var valueOrOffset: [UInt8] // always 4 bytes
        let fileOffset: Int
    }

    private struct ParsedIFD {
        let offset: Int
        let entries: [TIFFEntry]
        let nextIFDOffset: UInt32
    }

    private static func patchTIFFWithAppleMakerNote(tiff: [UInt8], makerNote: [UInt8]) -> [UInt8]? {
        guard tiff.count >= 8 else { return nil }
        let littleEndian: Bool
        if tiff[0] == 0x49 && tiff[1] == 0x49 {
            littleEndian = true
        } else if tiff[0] == 0x4D && tiff[1] == 0x4D {
            littleEndian = false
        } else {
            return nil
        }

        guard readU16(tiff, at: 2, littleEndian: littleEndian) == 0x002A else {
            return nil
        }
        let ifd0OffsetU32 = readU32(tiff, at: 4, littleEndian: littleEndian)
        guard let ifd0Offset = Int(exactly: ifd0OffsetU32),
              let ifd0 = parseIFD(tiff, at: ifd0Offset, littleEndian: littleEndian) else {
            return nil
        }

        var out = tiff

        if let exifPtrEntry = ifd0.entries.first(where: { $0.tag == exifIFDPointerTag }) {
            guard exifPtrEntry.count == 1,
                  exifPtrEntry.type == tiffTypeLong || exifPtrEntry.type == tiffTypeIFD else {
                return nil
            }
            let exifIFDOffsetU32 = readU32(exifPtrEntry.valueOrOffset, at: 0, littleEndian: littleEndian)
            guard let exifIFDOffset = Int(exactly: exifIFDOffsetU32),
                  let exifIFD = parseIFD(out, at: exifIFDOffset, littleEndian: littleEndian) else {
                return nil
            }

            if let makerEntry = exifIFD.entries.first(where: { $0.tag == makerNoteTag }) {
                let oldCount = makerEntry.count
                let oldOffsetU32 = readU32(makerEntry.valueOrOffset, at: 0, littleEndian: littleEndian)
                let oldUnitSize = tiffTypeUnitSize(makerEntry.type)
                let canOverwriteInPlace: Bool = {
                    guard oldUnitSize == 1,
                          oldCount > 4,
                          let oldOffset = Int(exactly: oldOffsetU32),
                          oldOffset >= 8 else {
                        return false
                    }
                    let (end, overflow) = oldOffset.addingReportingOverflow(Int(oldCount))
                    guard !overflow, end <= out.count else { return false }
                    return Int(oldCount) >= makerNote.count
                }()

                if canOverwriteInPlace {
                    let oldOffset = Int(oldOffsetU32)
                    out.replaceSubrange(oldOffset..<(oldOffset + makerNote.count), with: makerNote)
                    let remaining = Int(oldCount) - makerNote.count
                    if remaining > 0 {
                        out.replaceSubrange(
                            (oldOffset + makerNote.count)..<(oldOffset + Int(oldCount)),
                            with: repeatElement(UInt8(0), count: remaining)
                        )
                    }
                    writeU16(tiffTypeUndefined, littleEndian: littleEndian, at: makerEntry.fileOffset + 2, in: &out)
                    writeU32(UInt32(makerNote.count), littleEndian: littleEndian, at: makerEntry.fileOffset + 4, in: &out)
                    return out
                }

                // Append new MakerNote at TIFF tail and update existing 0x927C entry.
                alignEven(&out)
                guard let newMakerOffset = UInt32(exactly: out.count) else { return nil }
                out.append(contentsOf: makerNote)
                writeU16(tiffTypeUndefined, littleEndian: littleEndian, at: makerEntry.fileOffset + 2, in: &out)
                writeU32(UInt32(makerNote.count), littleEndian: littleEndian, at: makerEntry.fileOffset + 4, in: &out)
                writeU32(newMakerOffset, littleEndian: littleEndian, at: makerEntry.fileOffset + 8, in: &out)
                return out
            }

            // ExifIFD exists without 0x927C: append MakerNote + rebuilt sorted ExifIFD preserving nextIFDOffset.
            alignEven(&out)
            guard let makerOffset = UInt32(exactly: out.count) else { return nil }
            out.append(contentsOf: makerNote)

            var newExifEntries = exifIFD.entries
            newExifEntries.append(TIFFEntry(
                tag: makerNoteTag,
                type: tiffTypeUndefined,
                count: UInt32(makerNote.count),
                valueOrOffset: encodeU32(makerOffset, littleEndian: littleEndian),
                fileOffset: 0
            ))
            newExifEntries.sort { $0.tag < $1.tag }

            alignEven(&out)
            guard let newExifIFDOffset = UInt32(exactly: out.count) else { return nil }
            appendSerializedIFD(
                entries: newExifEntries,
                nextIFDOffset: exifIFD.nextIFDOffset,
                littleEndian: littleEndian,
                into: &out
            )
            writeU16(tiffTypeLong, littleEndian: littleEndian, at: exifPtrEntry.fileOffset + 2, in: &out)
            writeU32(1, littleEndian: littleEndian, at: exifPtrEntry.fileOffset + 4, in: &out)
            writeU32(newExifIFDOffset, littleEndian: littleEndian, at: exifPtrEntry.fileOffset + 8, in: &out)
            return out
        }

        // APP1 Exif exists without ExifIFD (0x8769): append MakerNote, new ExifIFD, and rebuilt sorted IFD0
        // while preserving IFD0's original nextIFDOffset (IFD1 thumbnail pointer).
        alignEven(&out)
        guard let makerOffset = UInt32(exactly: out.count) else { return nil }
        out.append(contentsOf: makerNote)

        let newExifEntry = TIFFEntry(
            tag: makerNoteTag,
            type: tiffTypeUndefined,
            count: UInt32(makerNote.count),
            valueOrOffset: encodeU32(makerOffset, littleEndian: littleEndian),
            fileOffset: 0
        )
        alignEven(&out)
        guard let newExifIFDOffset = UInt32(exactly: out.count) else { return nil }
        appendSerializedIFD(
            entries: [newExifEntry],
            nextIFDOffset: 0,
            littleEndian: littleEndian,
            into: &out
        )

        var newIFD0Entries = ifd0.entries
        newIFD0Entries.append(TIFFEntry(
            tag: exifIFDPointerTag,
            type: tiffTypeLong,
            count: 1,
            valueOrOffset: encodeU32(newExifIFDOffset, littleEndian: littleEndian),
            fileOffset: 0
        ))
        newIFD0Entries.sort { $0.tag < $1.tag }

        alignEven(&out)
        guard let newIFD0Offset = UInt32(exactly: out.count) else { return nil }
        appendSerializedIFD(
            entries: newIFD0Entries,
            nextIFDOffset: ifd0.nextIFDOffset,
            littleEndian: littleEndian,
            into: &out
        )
        writeU32(newIFD0Offset, littleEndian: littleEndian, at: 4, in: &out)
        return out
    }

    private static func buildMinimalExifTIFF(makerNote: [UInt8]) -> [UInt8] {
        var out: [UInt8] = [0x4D, 0x4D] // "MM" Big-Endian
        appendU16(0x002A, littleEndian: false, into: &out)
        appendU32(8, littleEndian: false, into: &out) // IFD0 offset = 8

        let exifIFDOffset: UInt32 = 26 // 8 + (2 + 12 + 4)
        let makerOffset: UInt32 = 44   // 26 + (2 + 12 + 4)

        appendSerializedIFD(
            entries: [
                TIFFEntry(
                    tag: exifIFDPointerTag,
                    type: tiffTypeLong,
                    count: 1,
                    valueOrOffset: encodeU32(exifIFDOffset, littleEndian: false),
                    fileOffset: 0
                ),
            ],
            nextIFDOffset: 0,
            littleEndian: false,
            into: &out
        )
        appendSerializedIFD(
            entries: [
                TIFFEntry(
                    tag: makerNoteTag,
                    type: tiffTypeUndefined,
                    count: UInt32(makerNote.count),
                    valueOrOffset: encodeU32(makerOffset, littleEndian: false),
                    fileOffset: 0
                ),
            ],
            nextIFDOffset: 0,
            littleEndian: false,
            into: &out
        )
        out.append(contentsOf: makerNote)
        return out
    }

    private static func parseIFD(_ bytes: [UInt8], at offset: Int, littleEndian: Bool) -> ParsedIFD? {
        guard offset >= 8 else { return nil }
        let (countEnd, overflow0) = offset.addingReportingOverflow(2)
        guard !overflow0, countEnd <= bytes.count else { return nil }
        let entryCount = Int(readU16(bytes, at: offset, littleEndian: littleEndian))
        let (entriesBytes, overflow1) = entryCount.multipliedReportingOverflow(by: 12)
        guard !overflow1 else { return nil }
        let (nextOffPos, overflow2) = countEnd.addingReportingOverflow(entriesBytes)
        guard !overflow2 else { return nil }
        let (ifdEnd, overflow3) = nextOffPos.addingReportingOverflow(4)
        guard !overflow3, ifdEnd <= bytes.count else { return nil }

        var entries: [TIFFEntry] = []
        entries.reserveCapacity(entryCount)
        for i in 0..<entryCount {
            let pos = countEnd + i * 12
            let tag = readU16(bytes, at: pos, littleEndian: littleEndian)
            let type = readU16(bytes, at: pos + 2, littleEndian: littleEndian)
            let count = readU32(bytes, at: pos + 4, littleEndian: littleEndian)
            let val = Array(bytes[(pos + 8)..<(pos + 12)])
            entries.append(TIFFEntry(tag: tag, type: type, count: count, valueOrOffset: val, fileOffset: pos))
        }
        let nextIFDOffset = readU32(bytes, at: nextOffPos, littleEndian: littleEndian)
        return ParsedIFD(offset: offset, entries: entries, nextIFDOffset: nextIFDOffset)
    }

    private static func appendSerializedIFD(
        entries: [TIFFEntry],
        nextIFDOffset: UInt32,
        littleEndian: Bool,
        into out: inout [UInt8]
    ) {
        appendU16(UInt16(entries.count), littleEndian: littleEndian, into: &out)
        for entry in entries {
            appendU16(entry.tag, littleEndian: littleEndian, into: &out)
            appendU16(entry.type, littleEndian: littleEndian, into: &out)
            appendU32(entry.count, littleEndian: littleEndian, into: &out)
            out.append(contentsOf: entry.valueOrOffset)
        }
        appendU32(nextIFDOffset, littleEndian: littleEndian, into: &out)
    }

    private static func tiffTypeUnitSize(_ type: UInt16) -> Int? {
        switch type {
        case 1, 2, 6, 7: return 1
        case 3, 8: return 2
        case 4, 9, 11, 13: return 4
        case 5, 10, 12: return 8
        default: return nil
        }
    }

    private static func alignEven(_ bytes: inout [UInt8]) {
        if bytes.count % 2 != 0 {
            bytes.append(0x00)
        }
    }

    private static func readU16(_ bytes: [UInt8], at offset: Int, littleEndian: Bool) -> UInt16 {
        if littleEndian {
            return UInt16(bytes[offset]) | (UInt16(bytes[offset + 1]) << 8)
        }
        return (UInt16(bytes[offset]) << 8) | UInt16(bytes[offset + 1])
    }

    private static func readU32(_ bytes: [UInt8], at offset: Int, littleEndian: Bool) -> UInt32 {
        if littleEndian {
            return UInt32(bytes[offset])
                | (UInt32(bytes[offset + 1]) << 8)
                | (UInt32(bytes[offset + 2]) << 16)
                | (UInt32(bytes[offset + 3]) << 24)
        }
        return (UInt32(bytes[offset]) << 24)
            | (UInt32(bytes[offset + 1]) << 16)
            | (UInt32(bytes[offset + 2]) << 8)
            | UInt32(bytes[offset + 3])
    }

    private static func encodeU32(_ value: UInt32, littleEndian: Bool) -> [UInt8] {
        if littleEndian {
            return [
                UInt8(value & 0xFF),
                UInt8((value >> 8) & 0xFF),
                UInt8((value >> 16) & 0xFF),
                UInt8((value >> 24) & 0xFF),
            ]
        }
        return [
            UInt8((value >> 24) & 0xFF),
            UInt8((value >> 16) & 0xFF),
            UInt8((value >> 8) & 0xFF),
            UInt8(value & 0xFF),
        ]
    }

    private static func appendU16(_ value: UInt16, littleEndian: Bool, into out: inout [UInt8]) {
        if littleEndian {
            out.append(UInt8(value & 0xFF))
            out.append(UInt8((value >> 8) & 0xFF))
        } else {
            out.append(UInt8((value >> 8) & 0xFF))
            out.append(UInt8(value & 0xFF))
        }
    }

    private static func appendU32(_ value: UInt32, littleEndian: Bool, into out: inout [UInt8]) {
        out.append(contentsOf: encodeU32(value, littleEndian: littleEndian))
    }

    private static func writeU16(_ value: UInt16, littleEndian: Bool, at offset: Int, in out: inout [UInt8]) {
        if littleEndian {
            out[offset] = UInt8(value & 0xFF)
            out[offset + 1] = UInt8((value >> 8) & 0xFF)
        } else {
            out[offset] = UInt8((value >> 8) & 0xFF)
            out[offset + 1] = UInt8(value & 0xFF)
        }
    }

    private static func writeU32(_ value: UInt32, littleEndian: Bool, at offset: Int, in out: inout [UInt8]) {
        let enc = encodeU32(value, littleEndian: littleEndian)
        out[offset] = enc[0]
        out[offset + 1] = enc[1]
        out[offset + 2] = enc[2]
        out[offset + 3] = enc[3]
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
