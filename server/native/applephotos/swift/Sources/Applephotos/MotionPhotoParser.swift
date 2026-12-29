import Foundation

/// Result of parsing a single-file Android Motion Photo container.
enum MotionPhotoParseResult: Equatable {
    case parsed(MotionPhotoLayout)
    case unknown(reason: String)
}

/// Verified byte ranges for the primary still image and embedded video inside
/// a Motion Photo file.
struct MotionPhotoLayout: Equatable {
    enum Format: String, Equatable {
        case microVideo = "micro_video"
        case motionPhotoV1 = "motion_photo_v1"
    }

    enum PrimaryContainer: String, Equatable {
        case jpeg
        case heic
    }

    let format: Format
    let primaryContainer: PrimaryContainer
    let primaryRange: Range<Int64>
    let videoRange: Range<Int64>
    let presentationTimestampUs: Int64?

    var primaryFileExtension: String {
        switch primaryContainer {
        case .jpeg: return "jpg"
        case .heic: return "heic"
        }
    }
}

/// Extracted temporary files created from a parsed Motion Photo.
/// The caller owns `primaryURL` and `videoURL` (located inside its working dir)
/// and must clean up the working directory when done.
struct ExtractedMotionPhoto: Equatable {
    let layout: MotionPhotoLayout
    let primaryURL: URL
    let videoURL: URL
}

/// Result of parsing and extracting a Motion Photo container while retaining
/// the parser's concrete reason when recognition fails.
enum MotionPhotoExtractResult: Equatable {
    case extracted(ExtractedMotionPhoto)
    case unknown(reason: String)
}

/// Pure offline parser for single-file Android Motion Photos.
///
/// Supports:
/// - Google MicroVideo (`GCamera:MicroVideo="1"` + `GCamera:MicroVideoOffset`)
/// - Standard Motion Photo 1.0/2.0 (`GCamera:MotionPhoto="1"` + `Container:Directory`)
///   for both JPEG and HEIC/ISO BMFF primary containers.
///
/// Zero `PHPhotoLibrary` dependency. Never mutates the input file.
enum MotionPhotoParser {
    private static let xmpSignature = Array("http://ns.adobe.com/xap/1.0/\0".utf8)
    private static let adobeXMPUUID: [UInt8] = [
        0xBE, 0x7A, 0xCF, 0xCB, 0x97, 0xA9, 0x42, 0xE8,
        0x9C, 0x71, 0x99, 0x94, 0x91, 0xE3, 0xAF, 0xAC,
    ]
    private static let maxXMPBytes = 4 * 1024 * 1024
    private static let maxMetaBoxBytes = 8 * 1024 * 1024
    private static let maxTopLevelBoxes = 4096
    private static let copyBufferSize = 64 * 1024

    static func parse(fileURL: URL) -> MotionPhotoParseResult {
        guard let handle = try? FileHandle(forReadingFrom: fileURL) else {
            return .unknown(reason: "unreadable_file")
        }
        defer { try? handle.close() }

        let fileSize: Int64
        do {
            let end = try handle.seekToEnd()
            guard end <= UInt64(Int64.max) else {
                return .unknown(reason: "file_too_large")
            }
            fileSize = Int64(end)
        } catch {
            return .unknown(reason: "seek_failed")
        }

        guard fileSize >= 20 else {
            return .unknown(reason: "file_too_small")
        }

        guard let header = readBytes(handle: handle, offset: 0, count: min(16, Int(fileSize))) else {
            return .unknown(reason: "header_read_failed")
        }

        let container: MotionPhotoLayout.PrimaryContainer
        let xmpPackets: [Data]
        if isJPEGHeader(header) {
            container = .jpeg
            xmpPackets = extractJPEGXMPPackets(handle: handle, fileSize: fileSize)
        } else if isISOFTYPHeader(header, maxLength: fileSize) {
            container = .heic
            xmpPackets = extractBMFFXMPPackets(handle: handle, fileSize: fileSize)
        } else {
            return .unknown(reason: "unsupported_container")
        }

        guard !xmpPackets.isEmpty else {
            return .unknown(reason: "missing_xmp")
        }

        for packet in xmpPackets {
            let parser = XMPMotionPhotoMetadataParser()
            guard let metadata = parser.parse(data: packet) else {
                continue
            }
            if let layout = resolveLayout(
                metadata: metadata,
                container: container,
                handle: handle,
                fileSize: fileSize
            ) {
                return .parsed(layout)
            }
        }

        return .unknown(reason: "unrecognized_or_invalid_motion_photo_metadata")
    }

    static func parseAndExtract(
        fileURL: URL,
        workingDirectory: URL
    ) throws -> ExtractedMotionPhoto? {
        switch try parseAndExtractWithReason(fileURL: fileURL, workingDirectory: workingDirectory) {
        case .extracted(let extracted):
            return extracted
        case .unknown:
            return nil
        }
    }

    static func parseAndExtractWithReason(
        fileURL: URL,
        workingDirectory: URL
    ) throws -> MotionPhotoExtractResult {
        let layout: MotionPhotoLayout
        switch parse(fileURL: fileURL) {
        case .parsed(let parsed):
            layout = parsed
        case .unknown(let reason):
            return .unknown(reason: reason)
        }

        let fm = FileManager.default
        try fm.createDirectory(at: workingDirectory, withIntermediateDirectories: true)

        let id = UUID().uuidString
        let primaryURL = workingDirectory.appendingPathComponent("primary-\(id).\(layout.primaryFileExtension)")
        let videoURL = workingDirectory.appendingPathComponent("motion-\(id).mp4")

        do {
            try copySlice(from: fileURL, range: layout.primaryRange, to: primaryURL)
            try copySlice(from: fileURL, range: layout.videoRange, to: videoURL)
        } catch {
            try? fm.removeItem(at: primaryURL)
            try? fm.removeItem(at: videoURL)
            throw error
        }

        return .extracted(ExtractedMotionPhoto(layout: layout, primaryURL: primaryURL, videoURL: videoURL))
    }

    private static func copySlice(from sourceURL: URL, range: Range<Int64>, to destURL: URL) throws {
        guard range.lowerBound >= 0, range.upperBound >= range.lowerBound else {
            throw NSError(
                domain: "MotionPhotoParser",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "Invalid slice range"]
            )
        }

        let reader = try FileHandle(forReadingFrom: sourceURL)
        defer { try? reader.close() }

        let fm = FileManager.default
        if fm.fileExists(atPath: destURL.path) {
            try fm.removeItem(at: destURL)
        }
        guard fm.createFile(atPath: destURL.path, contents: nil) else {
            throw NSError(
                domain: "MotionPhotoParser",
                code: 2,
                userInfo: [NSLocalizedDescriptionKey: "Failed to create output file"]
            )
        }

        let writer = try FileHandle(forWritingTo: destURL)
        defer { try? writer.close() }

        try reader.seek(toOffset: UInt64(range.lowerBound))
        var remaining = range.upperBound - range.lowerBound
        while remaining > 0 {
            let chunkSize = Int(min(Int64(copyBufferSize), remaining))
            guard let chunk = try reader.read(upToCount: chunkSize), !chunk.isEmpty else {
                throw NSError(
                    domain: "MotionPhotoParser",
                    code: 3,
                    userInfo: [NSLocalizedDescriptionKey: "Unexpected EOF while extracting Motion Photo slice"]
                )
            }
            try writer.write(contentsOf: chunk)
            remaining -= Int64(chunk.count)
        }
    }

    // MARK: - Container Header & Video Validation

    private static func isJPEGHeader(_ bytes: [UInt8]) -> Bool {
        bytes.count >= 2 && bytes[0] == 0xFF && bytes[1] == 0xD8
    }

    private static func isISOFTYPHeader(_ bytes: [UInt8], maxLength: Int64) -> Bool {
        guard bytes.count >= 12 else { return false }
        // bytes[4..<8] == "ftyp"
        guard bytes[4] == 0x66, bytes[5] == 0x74, bytes[6] == 0x79, bytes[7] == 0x70 else {
            return false
        }
        let size32 = readUInt32BE(bytes, offset: 0)
        if size32 == 1 {
            guard bytes.count >= 16 else { return false }
            let extSize = readUInt64BE(bytes, offset: 8)
            guard extSize >= 16, extSize <= UInt64(maxLength) else { return false }
            return true
        }
        guard size32 >= 16, Int64(size32) <= maxLength else { return false }
        return true
    }

    private static func validateVideoFTYP(handle: FileHandle, videoRange: Range<Int64>) -> Bool {
        let videoLength = videoRange.upperBound - videoRange.lowerBound
        guard videoLength >= 16 else { return false }
        guard let head = readBytes(handle: handle, offset: videoRange.lowerBound, count: 16) else {
            return false
        }
        return isISOFTYPHeader(head, maxLength: videoLength)
    }

    // MARK: - Layout Resolution

    private static func resolveLayout(
        metadata: XMPMotionPhotoMetadata,
        container: MotionPhotoLayout.PrimaryContainer,
        handle: FileHandle,
        fileSize: Int64
    ) -> MotionPhotoLayout? {
        // Prefer standard Motion Photo 1.0/2.0 Container:Directory first.
        if metadata.isMotionPhoto, !metadata.directoryItems.isEmpty {
            if let layout = resolveMotionPhotoDirectory(
                items: metadata.directoryItems,
                container: container,
                presentationTimestampUs: metadata.presentationTimestampUs,
                handle: handle,
                fileSize: fileSize
            ) {
                return layout
            }
        }

        // Fall back to Google MicroVideo offset format.
        if metadata.isMicroVideo, let offset = metadata.microVideoOffset {
            if offset > 0, offset < fileSize {
                let videoStart = fileSize - offset
                let primaryRange: Range<Int64> = 0..<videoStart
                let videoRange: Range<Int64> = videoStart..<fileSize
                if primaryRange.lowerBound < primaryRange.upperBound,
                   validateVideoFTYP(handle: handle, videoRange: videoRange) {
                    return MotionPhotoLayout(
                        format: .microVideo,
                        primaryContainer: container,
                        primaryRange: primaryRange,
                        videoRange: videoRange,
                        presentationTimestampUs: metadata.presentationTimestampUs
                    )
                }
            }
        }

        return nil
    }

    private static func resolveMotionPhotoDirectory(
        items: [XMPDirectoryItem],
        container: MotionPhotoLayout.PrimaryContainer,
        presentationTimestampUs: Int64?,
        handle: FileHandle,
        fileSize: Int64
    ) -> MotionPhotoLayout? {
        guard items.count >= 2 else { return nil }

        // Reject negative lengths or padding anywhere in the directory.
        for item in items {
            if let length = item.length, length < 0 { return nil }
            if item.padding < 0 { return nil }
        }

        let videoIndex = items.firstIndex(where: { $0.semantic.lowercased() == "motionphoto" })
            ?? items.firstIndex(where: { $0.mime.lowercased().hasPrefix("video/") })
        guard let vIdx = videoIndex, vIdx > 0 else {
            return nil
        }

        guard let videoLength = items[vIdx].length, videoLength >= 16 else {
            return nil
        }

        // Walk backward from EOF across any items after the video item.
        var trailingBytes = items[vIdx].padding
        if vIdx + 1 < items.count {
            for idx in (vIdx + 1)..<items.count {
                guard let len = items[idx].length else { return nil }
                guard let sum1 = addChecked(trailingBytes, len),
                      let sum2 = addChecked(sum1, items[idx].padding) else {
                    return nil
                }
                trailingBytes = sum2
            }
        }

        guard trailingBytes >= 0, trailingBytes < fileSize else { return nil }
        let videoEnd = fileSize - trailingBytes
        guard videoLength <= videoEnd else { return nil }
        let videoStart = videoEnd - videoLength

        // Determine primary image end offset.
        let primaryEnd: Int64
        if let explicitPrimaryLen = items[0].length, explicitPrimaryLen > 0 {
            primaryEnd = explicitPrimaryLen
        } else {
            var nonPrimaryTotal = items[0].padding
            for idx in 1..<items.count {
                guard let len = items[idx].length else { return nil }
                guard let sum1 = addChecked(nonPrimaryTotal, len),
                      let sum2 = addChecked(sum1, items[idx].padding) else {
                    return nil
                }
                nonPrimaryTotal = sum2
            }
            guard nonPrimaryTotal > 0, nonPrimaryTotal < fileSize else { return nil }
            primaryEnd = fileSize - nonPrimaryTotal
        }

        guard primaryEnd > 0, primaryEnd <= videoStart, videoEnd <= fileSize else {
            return nil
        }

        // For HEIC containers, ensure the primary slice still begins with a valid ftyp box.
        if container == .heic {
            guard let primaryHead = readBytes(handle: handle, offset: 0, count: Int(min(16, primaryEnd))),
                  isISOFTYPHeader(primaryHead, maxLength: primaryEnd) else {
                return nil
            }
        }

        let primaryRange: Range<Int64> = 0..<primaryEnd
        let videoRange: Range<Int64> = videoStart..<videoEnd
        guard validateVideoFTYP(handle: handle, videoRange: videoRange) else {
            return nil
        }

        return MotionPhotoLayout(
            format: .motionPhotoV1,
            primaryContainer: container,
            primaryRange: primaryRange,
            videoRange: videoRange,
            presentationTimestampUs: presentationTimestampUs
        )
    }

    private static func addChecked(_ a: Int64, _ b: Int64) -> Int64? {
        let (sum, overflow) = a.addingReportingOverflow(b)
        return overflow ? nil : sum
    }

    // MARK: - JPEG APP1 XMP Extraction

    private static func extractJPEGXMPPackets(handle: FileHandle, fileSize: Int64) -> [Data] {
        var packets: [Data] = []
        var offset: Int64 = 2

        while offset + 2 <= fileSize {
            guard let prefix = readBytes(handle: handle, offset: offset, count: 1) else { break }
            if prefix[0] != 0xFF {
                break
            }
            offset += 1

            // Skip JPEG fill bytes (0xFF).
            var marker: UInt8 = 0xFF
            while marker == 0xFF {
                guard offset < fileSize,
                      let next = readBytes(handle: handle, offset: offset, count: 1) else {
                    return packets
                }
                marker = next[0]
                offset += 1
            }

            // Start of Scan (0xDA) or End of Image (0xD9) ends header metadata.
            if marker == 0xDA || marker == 0xD9 {
                break
            }
            // Standalone markers with no length field.
            if marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7) || marker == 0x00 {
                continue
            }

            guard offset + 2 <= fileSize,
                  let lenBytes = readBytes(handle: handle, offset: offset, count: 2) else {
                break
            }
            let segLen = Int64(readUInt16BE(lenBytes, offset: 0))
            guard segLen >= 2 else { break }
            let payloadOffset = offset + 2
            let payloadLen = segLen - 2
            guard payloadOffset + payloadLen <= fileSize else { break }

            if marker == 0xE1,
               payloadLen >= Int64(xmpSignature.count),
               payloadLen <= Int64(maxXMPBytes) {
                if let sig = readBytes(handle: handle, offset: payloadOffset, count: xmpSignature.count),
                   sig == xmpSignature {
                    let xmlOffset = payloadOffset + Int64(xmpSignature.count)
                    let xmlLen = Int(payloadLen - Int64(xmpSignature.count))
                    if xmlLen > 0,
                       let xmlBytes = readBytes(handle: handle, offset: xmlOffset, count: xmlLen) {
                        packets.append(Data(xmlBytes))
                    }
                }
            }

            offset = payloadOffset + payloadLen
        }

        return packets
    }

    // MARK: - HEIC / ISO BMFF XMP Extraction

    private static func extractBMFFXMPPackets(handle: FileHandle, fileSize: Int64) -> [Data] {
        var packets: [Data] = []
        var offset: Int64 = 0
        var boxCount = 0

        while offset + 8 <= fileSize, boxCount < maxTopLevelBoxes {
            boxCount += 1
            guard let box = readBMFFBoxHeader(handle: handle, offset: offset, limit: fileSize) else {
                break
            }

            if box.type == "uuid" {
                let uuidOffset = box.payloadOffset
                let payloadLen = box.endOffset - uuidOffset
                if payloadLen >= 16, payloadLen - 16 <= Int64(maxXMPBytes) {
                    if let uuidBytes = readBytes(handle: handle, offset: uuidOffset, count: 16),
                       uuidBytes == adobeXMPUUID {
                        let xmlOffset = uuidOffset + 16
                        let xmlLen = Int(payloadLen - 16)
                        if xmlLen > 0,
                           let xmlBytes = readBytes(handle: handle, offset: xmlOffset, count: xmlLen) {
                            packets.append(Data(xmlBytes))
                        }
                    }
                }
            } else if box.type == "meta" {
                let metaPayloadLen = box.endOffset - box.payloadOffset
                if metaPayloadLen >= 4, metaPayloadLen <= Int64(maxMetaBoxBytes),
                   let metaBytes = readBytes(handle: handle, offset: box.payloadOffset + 4, count: Int(metaPayloadLen - 4)) {
                    let metaPackets = extractXMPFromMetaBox(metaBytes, handle: handle, fileSize: fileSize)
                    packets.append(contentsOf: metaPackets)
                }
            }

            guard box.endOffset > offset else { break }
            offset = box.endOffset
        }

        return packets
    }

    private struct BMFFBoxHeader {
        let type: String
        let payloadOffset: Int64
        let endOffset: Int64
    }

    private static func readBMFFBoxHeader(handle: FileHandle, offset: Int64, limit: Int64) -> BMFFBoxHeader? {
        guard offset >= 0, offset + 8 <= limit,
              let hdr = readBytes(handle: handle, offset: offset, count: 8) else {
            return nil
        }
        let size32 = readUInt32BE(hdr, offset: 0)
        let type = String(bytes: hdr[4..<8], encoding: .ascii) ?? ""

        let headerSize: Int64
        let boxSize: Int64
        if size32 == 1 {
            guard offset + 16 <= limit,
                  let ext = readBytes(handle: handle, offset: offset + 8, count: 8) else {
                return nil
            }
            let extSize = readUInt64BE(ext, offset: 0)
            guard extSize >= 16, extSize <= UInt64(Int64.max) else { return nil }
            headerSize = 16
            boxSize = Int64(extSize)
        } else if size32 == 0 {
            headerSize = 8
            boxSize = limit - offset
        } else {
            guard size32 >= 8 else { return nil }
            headerSize = 8
            boxSize = Int64(size32)
        }

        guard let endOffset = addChecked(offset, boxSize), endOffset <= limit else {
            return nil
        }
        return BMFFBoxHeader(type: type, payloadOffset: offset + headerSize, endOffset: endOffset)
    }

    private static func extractXMPFromMetaBox(
        _ metaBody: [UInt8],
        handle: FileHandle,
        fileSize: Int64
    ) -> [Data] {
        var xmpItemIDs = Set<UInt32>()
        var ilocSlice: ArraySlice<UInt8>?
        var idatSlice: ArraySlice<UInt8>?

        var pos = 0
        while pos + 8 <= metaBody.count {
            let size32 = readUInt32BE(metaBody, offset: pos)
            let type = String(bytes: metaBody[(pos + 4)..<(pos + 8)], encoding: .ascii) ?? ""

            let headerSize: Int
            let boxSize: Int
            if size32 == 1 {
                guard pos + 16 <= metaBody.count else { break }
                let extSize = readUInt64BE(metaBody, offset: pos + 8)
                guard extSize >= 16, extSize <= UInt64(metaBody.count - pos) else { break }
                headerSize = 16
                boxSize = Int(extSize)
            } else if size32 == 0 {
                headerSize = 8
                boxSize = metaBody.count - pos
            } else {
                guard size32 >= 8, Int(size32) <= metaBody.count - pos else { break }
                headerSize = 8
                boxSize = Int(size32)
            }

            let payloadStart = pos + headerSize
            let boxEnd = pos + boxSize
            let slice = metaBody[payloadStart..<boxEnd]

            if type == "iinf" {
                xmpItemIDs.formUnion(parseIINFForXMPItemIDs(Array(slice)))
            } else if type == "iloc" {
                ilocSlice = slice
            } else if type == "idat" {
                idatSlice = slice
            }

            pos = boxEnd
        }

        guard !xmpItemIDs.isEmpty, let iloc = ilocSlice else {
            return []
        }

        let locations = parseILOCLocations(Array(iloc), targetItemIDs: xmpItemIDs)
        var packets: [Data] = []
        for loc in locations {
            guard loc.length > 0, loc.length <= UInt64(maxXMPBytes) else { continue }
            if loc.constructionMethod == 0 {
                guard loc.offset <= UInt64(Int64.max),
                      let end = addChecked(Int64(loc.offset), Int64(loc.length)),
                      end <= fileSize,
                      let bytes = readBytes(handle: handle, offset: Int64(loc.offset), count: Int(loc.length)) else {
                    continue
                }
                packets.append(Data(bytes))
            } else if loc.constructionMethod == 1, let idat = idatSlice {
                guard loc.offset <= UInt64(idat.count),
                      loc.length <= UInt64(idat.count) - loc.offset else {
                    continue
                }
                let start = idat.startIndex + Int(loc.offset)
                let end = start + Int(loc.length)
                packets.append(Data(idat[start..<end]))
            }
        }
        return packets
    }

    private static func parseIINFForXMPItemIDs(_ data: [UInt8]) -> Set<UInt32> {
        var result = Set<UInt32>()
        guard data.count >= 4 else { return result }
        let version = data[0]
        var pos = 4
        let entryCount: Int
        if version == 0 {
            guard pos + 2 <= data.count else { return result }
            entryCount = Int(readUInt16BE(data, offset: pos))
            pos += 2
        } else {
            guard pos + 4 <= data.count else { return result }
            entryCount = Int(readUInt32BE(data, offset: pos))
            pos += 4
        }

        for _ in 0..<min(entryCount, 4096) {
            guard pos + 8 <= data.count else { break }
            let boxSize = Int(readUInt32BE(data, offset: pos))
            let type = String(bytes: data[(pos + 4)..<(pos + 8)], encoding: .ascii) ?? ""
            guard boxSize >= 8, pos + boxSize <= data.count else { break }
            defer { pos += boxSize }

            guard type == "infe", boxSize >= 12 else { continue }
            let infeStart = pos + 8
            let infeEnd = pos + boxSize
            let infeVersion = data[infeStart]
            var p = infeStart + 4

            let itemID: UInt32
            if infeVersion == 2 {
                guard p + 8 <= infeEnd else { continue }
                itemID = UInt32(readUInt16BE(data, offset: p))
                p += 4 // item_ID (2) + protection_index (2)
            } else if infeVersion == 3 {
                guard p + 10 <= infeEnd else { continue }
                itemID = readUInt32BE(data, offset: p)
                p += 6 // item_ID (4) + protection_index (2)
            } else {
                continue
            }

            let itemType = String(bytes: data[p..<(p + 4)], encoding: .ascii) ?? ""
            p += 4
            guard itemType == "mime" else { continue }

            // Skip null-terminated item_name.
            guard let nameEnd = data[p..<infeEnd].firstIndex(of: 0) else { continue }
            p = nameEnd + 1
            guard p < infeEnd else { continue }

            let contentTypeEnd = data[p..<infeEnd].firstIndex(of: 0) ?? infeEnd
            let contentType = String(bytes: data[p..<contentTypeEnd], encoding: .utf8) ?? ""
            if contentType.lowercased().hasPrefix("application/rdf+xml") {
                result.insert(itemID)
            }
        }
        return result
    }

    private struct ItemExtentLocation {
        let constructionMethod: UInt8
        let offset: UInt64
        let length: UInt64
    }

    private static func parseILOCLocations(_ data: [UInt8], targetItemIDs: Set<UInt32>) -> [ItemExtentLocation] {
        var result: [ItemExtentLocation] = []
        guard data.count >= 6 else { return result }
        let version = data[0]
        var pos = 4

        let offsetSize = Int((data[pos] >> 4) & 0x0F)
        let lengthSize = Int(data[pos] & 0x0F)
        pos += 1
        let baseOffsetSize = Int((data[pos] >> 4) & 0x0F)
        let indexSize = (version == 1 || version == 2) ? Int(data[pos] & 0x0F) : 0
        pos += 1

        let itemCount: Int
        if version < 2 {
            guard pos + 2 <= data.count else { return result }
            itemCount = Int(readUInt16BE(data, offset: pos))
            pos += 2
        } else {
            guard pos + 4 <= data.count else { return result }
            itemCount = Int(readUInt32BE(data, offset: pos))
            pos += 4
        }

        for _ in 0..<min(itemCount, 4096) {
            let itemID: UInt32
            if version < 2 {
                guard pos + 2 <= data.count else { break }
                itemID = UInt32(readUInt16BE(data, offset: pos))
                pos += 2
            } else {
                guard pos + 4 <= data.count else { break }
                itemID = readUInt32BE(data, offset: pos)
                pos += 4
            }

            var constructionMethod: UInt8 = 0
            if version == 1 || version == 2 {
                guard pos + 2 <= data.count else { break }
                constructionMethod = data[pos + 1] & 0x0F
                pos += 2
            }

            // data_reference_index
            guard pos + 2 <= data.count else { break }
            pos += 2

            guard let baseOffset = readUIntVarBE(data, offset: &pos, size: baseOffsetSize) else { break }
            guard pos + 2 <= data.count else { break }
            let extentCount = Int(readUInt16BE(data, offset: pos))
            pos += 2

            for _ in 0..<min(extentCount, 64) {
                if (version == 1 || version == 2) && indexSize > 0 {
                    guard pos + indexSize <= data.count else { return result }
                    pos += indexSize
                }
                guard let extOffset = readUIntVarBE(data, offset: &pos, size: offsetSize),
                      let extLen = readUIntVarBE(data, offset: &pos, size: lengthSize) else {
                    return result
                }
                if targetItemIDs.contains(itemID), extentCount == 1 {
                    let (totalOffset, overflow) = baseOffset.addingReportingOverflow(extOffset)
                    if !overflow {
                        result.append(ItemExtentLocation(
                            constructionMethod: constructionMethod,
                            offset: totalOffset,
                            length: extLen
                        ))
                    }
                }
            }
        }

        return result
    }

    // MARK: - Low-Level Safe Readers

    private static func readBytes(handle: FileHandle, offset: Int64, count: Int) -> [UInt8]? {
        guard offset >= 0, count >= 0 else { return nil }
        if count == 0 { return [] }
        do {
            try handle.seek(toOffset: UInt64(offset))
            guard let data = try handle.read(upToCount: count), data.count == count else {
                return nil
            }
            return [UInt8](data)
        } catch {
            return nil
        }
    }

    private static func readUInt16BE(_ bytes: [UInt8], offset: Int) -> UInt16 {
        (UInt16(bytes[offset]) << 8) | UInt16(bytes[offset + 1])
    }

    private static func readUInt32BE(_ bytes: [UInt8], offset: Int) -> UInt32 {
        (UInt32(bytes[offset]) << 24)
            | (UInt32(bytes[offset + 1]) << 16)
            | (UInt32(bytes[offset + 2]) << 8)
            | UInt32(bytes[offset + 3])
    }

    private static func readUInt64BE(_ bytes: [UInt8], offset: Int) -> UInt64 {
        (UInt64(readUInt32BE(bytes, offset: offset)) << 32)
            | UInt64(readUInt32BE(bytes, offset: offset + 4))
    }

    private static func readUIntVarBE(_ bytes: [UInt8], offset: inout Int, size: Int) -> UInt64? {
        guard size >= 0, size <= 8, offset + size <= bytes.count else { return nil }
        var value: UInt64 = 0
        for i in 0..<size {
            value = (value << 8) | UInt64(bytes[offset + i])
        }
        offset += size
        return value
    }
}

// MARK: - XMP Metadata Parsing

private struct XMPDirectoryItem {
    var mime: String = ""
    var semantic: String = ""
    var length: Int64?
    var padding: Int64 = 0
}

private struct XMPMotionPhotoMetadata {
    var isMotionPhoto: Bool = false
    var isMicroVideo: Bool = false
    var microVideoOffset: Int64?
    var presentationTimestampUs: Int64?
    var directoryItems: [XMPDirectoryItem] = []
}

private final class XMPMotionPhotoMetadataParser: NSObject, XMLParserDelegate {
    private var metadata = XMPMotionPhotoMetadata()
    private var inDirectory = false
    private var currentItem: XMPDirectoryItem?
    private var currentElementLocalName: String?
    private var currentText = ""

    func parse(data: Data) -> XMPMotionPhotoMetadata? {
        let xmlParser = XMLParser(data: data)
        xmlParser.shouldProcessNamespaces = false
        xmlParser.delegate = self
        guard xmlParser.parse() else {
            return nil
        }
        if !metadata.isMotionPhoto && !metadata.isMicroVideo {
            return nil
        }
        return metadata
    }

    private static func localName(_ qName: String) -> String {
        if let idx = qName.lastIndex(of: ":") {
            return String(qName[qName.index(after: idx)...]).lowercased()
        }
        return qName.lowercased()
    }

    func parser(
        _ parser: XMLParser,
        didStartElement elementName: String,
        namespaceURI: String?,
        qualifiedName qName: String?,
        attributes attributeDict: [String: String] = [:]
    ) {
        let local = Self.localName(elementName)
        currentElementLocalName = local
        currentText = ""

        // Capture GCamera attributes on rdf:Description or any element.
        for (key, value) in attributeDict {
            applyAttribute(name: Self.localName(key), value: value.trimmingCharacters(in: .whitespacesAndNewlines))
        }

        if local == "directory" {
            inDirectory = true
        } else if inDirectory && local == "li" {
            currentItem = XMPDirectoryItem()
            for (key, value) in attributeDict {
                applyItemField(name: Self.localName(key), value: value.trimmingCharacters(in: .whitespacesAndNewlines))
            }
        } else if inDirectory && local == "item" {
            if currentItem == nil {
                currentItem = XMPDirectoryItem()
            }
            for (key, value) in attributeDict {
                applyItemField(name: Self.localName(key), value: value.trimmingCharacters(in: .whitespacesAndNewlines))
            }
        }
    }

    func parser(_ parser: XMLParser, foundCharacters string: String) {
        currentText.append(string)
    }

    func parser(
        _ parser: XMLParser,
        didEndElement elementName: String,
        namespaceURI: String?,
        qualifiedName qName: String?
    ) {
        let local = Self.localName(elementName)
        let trimmed = currentText.trimmingCharacters(in: .whitespacesAndNewlines)

        if !trimmed.isEmpty {
            if inDirectory && currentItem != nil {
                applyItemField(name: local, value: trimmed)
            } else {
                applyAttribute(name: local, value: trimmed)
            }
        }

        if inDirectory && local == "li" {
            if let item = currentItem, (!item.mime.isEmpty || !item.semantic.isEmpty || item.length != nil) {
                metadata.directoryItems.append(item)
            }
            currentItem = nil
        } else if local == "directory" {
            inDirectory = false
        }

        currentElementLocalName = nil
        currentText = ""
    }

    private func applyAttribute(name: String, value: String) {
        switch name {
        case "motionphoto":
            if value == "1" { metadata.isMotionPhoto = true }
        case "microvideo":
            if value == "1" { metadata.isMicroVideo = true }
        case "microvideooffset":
            if let v = Int64(value) { metadata.microVideoOffset = v }
        case "motionphotopresentationtimestampus", "microvideopresentationtimestampus":
            if let v = Int64(value), v >= 0 { metadata.presentationTimestampUs = v }
        default:
            break
        }
    }

    private func applyItemField(name: String, value: String) {
        guard var item = currentItem else { return }
        switch name {
        case "mime":
            item.mime = value
        case "semantic":
            item.semantic = value
        case "length":
            if let v = Int64(value) {
                item.length = v
            } else {
                // Non-numeric length marks the item invalid (negative sentinel rejected downstream).
                item.length = -1
            }
        case "padding":
            if let v = Int64(value) {
                item.padding = v
            } else {
                item.padding = -1
            }
        default:
            break
        }
        currentItem = item
    }
}
