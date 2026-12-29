import AVFoundation
import CoreGraphics
import CoreMedia
import CoreVideo
import Foundation
import ImageIO
import Photos
import UniformTypeIdentifiers
import XCTest

@testable import Applephotos

final class ApplephotosTests: XCTestCase {
    private func makeTempDir() throws -> URL {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("photosend-swift-test-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    // MARK: - Fixture Builders

    private func makeTestImage(
        uti: UTType,
        to url: URL,
        width: Int = 64,
        height: Int = 48
    ) throws {
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB)!
        let context = CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        )!
        context.setFillColor(red: 0.2, green: 0.6, blue: 0.9, alpha: 1.0)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        let cgImage = context.makeImage()!

        let destination = CGImageDestinationCreateWithURL(url as CFURL, uti.identifier as CFString, 1, nil)!
        let props: [CFString: Any] = [
            kCGImagePropertyOrientation: 6,
            kCGImagePropertyTIFFDictionary: [
                kCGImagePropertyTIFFMake: "PhotoSendCam",
                kCGImagePropertyTIFFModel: "FixtureOne",
            ],
            kCGImagePropertyExifDictionary: [
                kCGImagePropertyExifDateTimeOriginal: "2026:01:02 15:04:05",
            ],
            kCGImagePropertyGPSDictionary: [
                kCGImagePropertyGPSLatitudeRef: "N",
                kCGImagePropertyGPSLatitude: 35.6812,
                kCGImagePropertyGPSLongitudeRef: "E",
                kCGImagePropertyGPSLongitude: 139.7671,
            ],
        ]
        CGImageDestinationAddImage(destination, cgImage, props as CFDictionary)
        XCTAssertTrue(CGImageDestinationFinalize(destination), "Failed to finalize test image \(uti.identifier)")
    }

    private func makeTestMP4(to url: URL, width: Int = 64, height: Int = 48, frameCount: Int = 6) async throws {
        if FileManager.default.fileExists(atPath: url.path) {
            try FileManager.default.removeItem(at: url)
        }
        let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
        let settings: [String: Any] = [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: width,
            AVVideoHeightKey: height,
        ]
        let input = AVAssetWriterInput(mediaType: .video, outputSettings: settings)
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(
            assetWriterInput: input,
            sourcePixelBufferAttributes: [
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
                kCVPixelBufferWidthKey as String: width,
                kCVPixelBufferHeightKey as String: height,
            ]
        )
        writer.add(input)
        XCTAssertTrue(writer.startWriting())
        writer.startSession(atSourceTime: .zero)

        let frameDuration = CMTime(value: 1, timescale: 30)
        for i in 0..<frameCount {
            while !input.isReadyForMoreMediaData {
                try await Task.sleep(nanoseconds: 2_000_000)
            }
            var pixelBuffer: CVPixelBuffer?
            let status = CVPixelBufferCreate(
                kCFAllocatorDefault,
                width,
                height,
                kCVPixelFormatType_32BGRA,
                nil,
                &pixelBuffer
            )
            XCTAssertEqual(status, kCVReturnSuccess)
            let pb = pixelBuffer!
            CVPixelBufferLockBaseAddress(pb, [])
            if let base = CVPixelBufferGetBaseAddress(pb) {
                memset(base, Int32((i * 37) % 255), CVPixelBufferGetDataSize(pb))
            }
            CVPixelBufferUnlockBaseAddress(pb, [])
            let pts = CMTimeMultiply(frameDuration, multiplier: Int32(i))
            XCTAssertTrue(adaptor.append(pb, withPresentationTime: pts))
        }

        input.markAsFinished()
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            writer.finishWriting { cont.resume() }
        }
        XCTAssertEqual(writer.status, .completed, "Failed to write test MP4: \(String(describing: writer.error))")
    }

    private func injectJPEGXMP(jpegData: Data, xmpXML: String) -> Data {
        XCTAssertTrue(jpegData.count >= 2 && jpegData[0] == 0xFF && jpegData[1] == 0xD8)
        let header = Array("http://ns.adobe.com/xap/1.0/\0".utf8)
        let xmlBytes = Array(xmpXML.utf8)
        let payloadLen = header.count + xmlBytes.count
        let segLen = UInt16(payloadLen + 2)

        var out = Data()
        out.append(contentsOf: jpegData[0..<2])
        out.append(contentsOf: [0xFF, 0xE1, UInt8(segLen >> 8), UInt8(segLen & 0xFF)])
        out.append(contentsOf: header)
        out.append(contentsOf: xmlBytes)
        out.append(jpegData[2...])
        return out
    }

    private func makeBMFFBox(type: String, payload: Data) -> Data {
        let total = UInt32(8 + payload.count).bigEndian
        var out = Data()
        withUnsafeBytes(of: total) { out.append(contentsOf: $0) }
        out.append(contentsOf: type.utf8)
        out.append(payload)
        return out
    }

    private func makeAdobeXMPUUIDBox(xmpXML: String) -> Data {
        let uuid: [UInt8] = [
            0xBE, 0x7A, 0xCF, 0xCB, 0x97, 0xA9, 0x42, 0xE8,
            0x9C, 0x71, 0x99, 0x94, 0x91, 0xE3, 0xAF, 0xAC,
        ]
        var payload = Data(uuid)
        payload.append(Data(xmpXML.utf8))
        return makeBMFFBox(type: "uuid", payload: payload)
    }

    private func makeMetaBoxWithXMP(xmpXML: String, fileOffset: UInt32) -> Data {
        let xmlData = Data(xmpXML.utf8)

        // infe v2 item_ID=1, protection=0, item_type="mime", name="", content_type="application/rdf+xml"
        var infePayload = Data([2, 0, 0, 0]) // version 2, flags
        infePayload.append(contentsOf: [0, 1, 0, 0]) // item_ID=1, protection=0
        infePayload.append(contentsOf: "mime".utf8)
        infePayload.append(0) // empty item_name
        infePayload.append(contentsOf: "application/rdf+xml".utf8)
        infePayload.append(0)
        let infeBox = makeBMFFBox(type: "infe", payload: infePayload)

        var iinfPayload = Data([0, 0, 0, 0, 0, 1]) // version 0, flags, entry_count=1
        iinfPayload.append(infeBox)
        let iinfBox = makeBMFFBox(type: "iinf", payload: iinfPayload)

        // iloc v0: offset_size=4, length_size=4, base_offset_size=0, item_count=1
        var ilocPayload = Data([0, 0, 0, 0]) // version 0, flags
        ilocPayload.append(contentsOf: [0x44, 0x00]) // offset=4, len=4, base=0, rsv=0
        ilocPayload.append(contentsOf: [0, 1]) // item_count=1
        ilocPayload.append(contentsOf: [0, 1]) // item_ID=1
        ilocPayload.append(contentsOf: [0, 0]) // data_reference_index=0
        ilocPayload.append(contentsOf: [0, 1]) // extent_count=1
        var offBE = fileOffset.bigEndian
        var lenBE = UInt32(xmlData.count).bigEndian
        withUnsafeBytes(of: &offBE) { ilocPayload.append(contentsOf: $0) }
        withUnsafeBytes(of: &lenBE) { ilocPayload.append(contentsOf: $0) }
        let ilocBox = makeBMFFBox(type: "iloc", payload: ilocPayload)

        var metaPayload = Data([0, 0, 0, 0]) // fullbox version 0, flags
        metaPayload.append(iinfBox)
        metaPayload.append(ilocBox)
        return makeBMFFBox(type: "meta", payload: metaPayload)
    }

    private func verifyAssembledLivePhoto(_ assembled: AssembledLivePhoto) async throws {
        // 1. Read back MakerNote key "17" and verify EXIF/TIFF/GPS/Orientation preservation.
        guard let imageSource = CGImageSourceCreateWithURL(assembled.photoURL as CFURL, nil) else {
            return XCTFail("Unable to open assembled photo \(assembled.photoURL.path)")
        }
        let properties = CGImageSourceCopyPropertiesAtIndex(imageSource, 0, nil) as? [CFString: Any]
        XCTAssertNotNil(properties)

        let makerNote = properties?[kCGImagePropertyMakerAppleDictionary] as? [String: Any]
        XCTAssertEqual(makerNote?["17"] as? String, assembled.assetIdentifier, "MakerNote key 17 must match assetIdentifier")

        let exif = properties?[kCGImagePropertyExifDictionary] as? [CFString: Any]
        XCTAssertEqual(exif?[kCGImagePropertyExifDateTimeOriginal] as? String, "2026:01:02 15:04:05")
        if let exifWidth = exif?[kCGImagePropertyExifPixelXDimension] as? Int {
            XCTAssertNotEqual(exifWidth, 1, "Synthetic 1x1 EXIF width must not leak into output photo")
        }

        let tiff = properties?[kCGImagePropertyTIFFDictionary] as? [CFString: Any]
        XCTAssertEqual(tiff?[kCGImagePropertyTIFFMake] as? String, "PhotoSendCam")
        XCTAssertEqual(tiff?[kCGImagePropertyTIFFModel] as? String, "FixtureOne")

        XCTAssertEqual(properties?[kCGImagePropertyOrientation] as? Int, 6)

        let gps = properties?[kCGImagePropertyGPSDictionary] as? [CFString: Any]
        XCTAssertNotNil(gps)
        if let lat = gps?[kCGImagePropertyGPSLatitude] as? Double {
            XCTAssertEqual(lat, 35.6812, accuracy: 0.001)
        } else {
            XCTFail("GPS latitude missing")
        }

        // 2. Verify QuickTime movie content.identifier, still-image-time, and readable video track.
        let asset = AVURLAsset(url: assembled.videoURL)
        let metadata = try await asset.load(.metadata)
        let idItems = metadata.filter { ($0.key as? String) == LivePhotoAssembler.contentIdentifierKey }
        XCTAssertEqual(idItems.count, 1, "Expected exactly one content.identifier item")
        let movieID = try await idItems.first?.load(.stringValue)
        XCTAssertEqual(movieID, assembled.assetIdentifier, "Movie content.identifier must match photo MakerNote key 17")

        let videoTracks = try await asset.loadTracks(withMediaType: .video)
        XCTAssertFalse(videoTracks.isEmpty, "Assembled .mov must have a readable video track")

        let videoReader = try AVAssetReader(asset: asset)
        let videoOutput = AVAssetReaderTrackOutput(track: videoTracks[0], outputSettings: nil)
        XCTAssertTrue(videoReader.canAdd(videoOutput))
        videoReader.add(videoOutput)

        let metaTracks = try await asset.loadTracks(withMediaType: .metadata)
        XCTAssertFalse(metaTracks.isEmpty, "Assembled .mov must have a timed metadata track")
        let metaOutput = AVAssetReaderTrackOutput(track: metaTracks[0], outputSettings: nil)
        let metaAdaptor = AVAssetReaderOutputMetadataAdaptor(assetReaderTrackOutput: metaOutput)
        XCTAssertTrue(videoReader.canAdd(metaOutput))
        videoReader.add(metaOutput)

        XCTAssertTrue(videoReader.startReading())
        XCTAssertNotNil(videoOutput.copyNextSampleBuffer(), "Video track must yield sample buffers")

        var foundStillImageTime = false
        while let group = metaAdaptor.nextTimedMetadataGroup() {
            for item in group.items {
                if (item.key as? String) == LivePhotoAssembler.stillImageTimeKey {
                    let num = try await item.load(.numberValue)
                    XCTAssertEqual(num?.int8Value, 0)
                    foundStillImageTime = true
                }
            }
        }
        XCTAssertTrue(foundStillImageTime, "Timed metadata track must contain com.apple.quicktime.still-image-time")
    }

    // MARK: - Parser & Assembler Tests

    func testGoogleMicroVideoJPEGParseAndAssemble() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let jpegURL = dir.appendingPathComponent("base.jpg")
        let mp4URL = dir.appendingPathComponent("clip.mp4")
        try makeTestImage(uti: .jpeg, to: jpegURL)
        try await makeTestMP4(to: mp4URL)

        let baseJPEG = try Data(contentsOf: jpegURL)
        let mp4Data = try Data(contentsOf: mp4URL)

        let xmp = """
        <x:xmpmeta xmlns:x="adobe:ns:meta/">
          <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
              GCamera:MicroVideo="1"
              GCamera:MicroVideoOffset="\(mp4Data.count)"
              GCamera:MicroVideoPresentationTimestampUs="50000"/>
          </rdf:RDF>
        </x:xmpmeta>
        """
        let jpegWithXMP = injectJPEGXMP(jpegData: baseJPEG, xmpXML: xmp)
        var combined = jpegWithXMP
        combined.append(mp4Data)

        let motionURL = dir.appendingPathComponent("microvideo.jpg")
        try combined.write(to: motionURL)

        let result = MotionPhotoParser.parse(fileURL: motionURL)
        guard case .parsed(let layout) = result else {
            return XCTFail("Expected .parsed, got \(result)")
        }
        XCTAssertEqual(layout.format, .microVideo)
        XCTAssertEqual(layout.primaryContainer, .jpeg)
        XCTAssertEqual(layout.primaryRange, 0..<Int64(jpegWithXMP.count))
        XCTAssertEqual(layout.videoRange, Int64(jpegWithXMP.count)..<Int64(combined.count))
        XCTAssertEqual(layout.presentationTimestampUs, 50_000)

        let workDir = dir.appendingPathComponent("work", isDirectory: true)
        let extracted = try MotionPhotoParser.parseAndExtract(fileURL: motionURL, workingDirectory: workDir)!
        XCTAssertEqual(try Data(contentsOf: extracted.videoURL), mp4Data)

        let assembled = try await LivePhotoAssembler.assemble(
            photoURL: extracted.primaryURL,
            videoURL: extracted.videoURL,
            workingDirectory: workDir,
            presentationTimestampUs: extracted.layout.presentationTimestampUs
        )
        try await verifyAssembledLivePhoto(assembled)

        // Verify JPEG compressed scan bitstream was copied verbatim without re-encoding.
        XCTAssertEqual(
            jpegScanPayload(try Data(contentsOf: extracted.primaryURL)),
            jpegScanPayload(try Data(contentsOf: assembled.photoURL)),
            "JPEG scan payload must remain bit-for-bit identical"
        )

        // Source file must remain completely untouched.
        XCTAssertEqual(try Data(contentsOf: motionURL), combined)
    }

    private func jpegScanPayload(_ data: Data) -> Data? {
        let bytes = [UInt8](data)
        guard bytes.count >= 4, bytes[0] == 0xFF, bytes[1] == 0xD8 else { return nil }
        var i = 2
        while i + 4 <= bytes.count {
            guard bytes[i] == 0xFF else { return nil }
            let marker = bytes[i + 1]
            let segLen = (Int(bytes[i + 2]) << 8) | Int(bytes[i + 3])
            guard segLen >= 2, i + 2 + segLen <= bytes.count else { return nil }
            if marker == 0xDA {
                return Data(bytes[(i + 2 + segLen)...])
            }
            i += 2 + segLen
        }
        return nil
    }

    func testMotionPhotoV1JPEGWithContainerDirectoryAndPadding() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let jpegURL = dir.appendingPathComponent("base.jpg")
        let mp4URL = dir.appendingPathComponent("clip.mp4")
        try makeTestImage(uti: .jpeg, to: jpegURL)
        try await makeTestMP4(to: mp4URL)

        let baseJPEG = try Data(contentsOf: jpegURL)
        let mp4Data = try Data(contentsOf: mp4URL)
        let paddingBytes = Data(repeating: 0x00, count: 16)

        let xmp = """
        <x:xmpmeta xmlns:x="adobe:ns:meta/">
          <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
              xmlns:Container="http://ns.google.com/photos/1.0/container/"
              xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
              GCamera:MotionPhoto="1"
              GCamera:MotionPhotoVersion="1"
              GCamera:MotionPhotoPresentationTimestampUs="33333">
              <Container:Directory>
                <rdf:Seq>
                  <rdf:li rdf:parseType="Resource">
                    <Container:Item Item:Semantic="Primary" Item:Mime="image/jpeg" Item:Padding="\(paddingBytes.count)"/>
                  </rdf:li>
                  <rdf:li rdf:parseType="Resource">
                    <Container:Item Item:Semantic="MotionPhoto" Item:Mime="video/mp4" Item:Length="\(mp4Data.count)" Item:Padding="0"/>
                  </rdf:li>
                </rdf:Seq>
              </Container:Directory>
            </rdf:Description>
          </rdf:RDF>
        </x:xmpmeta>
        """
        let jpegWithXMP = injectJPEGXMP(jpegData: baseJPEG, xmpXML: xmp)
        var combined = jpegWithXMP
        combined.append(paddingBytes)
        combined.append(mp4Data)

        let motionURL = dir.appendingPathComponent("motion_v1.jpg")
        try combined.write(to: motionURL)

        let workDir = dir.appendingPathComponent("work", isDirectory: true)
        let extracted = try MotionPhotoParser.parseAndExtract(fileURL: motionURL, workingDirectory: workDir)!
        XCTAssertEqual(extracted.layout.format, .motionPhotoV1)
        XCTAssertEqual(extracted.layout.primaryContainer, .jpeg)
        XCTAssertEqual(extracted.layout.primaryRange.upperBound, Int64(jpegWithXMP.count))
        XCTAssertEqual(try Data(contentsOf: extracted.videoURL), mp4Data)

        let assembled = try await LivePhotoAssembler.assemble(
            photoURL: extracted.primaryURL,
            videoURL: extracted.videoURL,
            workingDirectory: workDir,
            presentationTimestampUs: extracted.layout.presentationTimestampUs
        )
        try await verifyAssembledLivePhoto(assembled)
    }

    func testMotionPhotoV1HEICUUIDBoxParseAndAssemble() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let heicURL = dir.appendingPathComponent("base.heic")
        let mp4URL = dir.appendingPathComponent("clip.mp4")
        try makeTestImage(uti: .heic, to: heicURL)
        try await makeTestMP4(to: mp4URL)

        let baseHEIC = try Data(contentsOf: heicURL)
        let mp4Data = try Data(contentsOf: mp4URL)
        let xmp = """
        <x:xmpmeta xmlns:x="adobe:ns:meta/">
          <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
              xmlns:Container="http://ns.google.com/photos/1.0/container/"
              xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
              GCamera:MotionPhoto="1">
              <Container:Directory>
                <rdf:Seq>
                  <rdf:li rdf:parseType="Resource">
                    <Container:Item Item:Semantic="Primary" Item:Mime="image/heic"/>
                  </rdf:li>
                  <rdf:li rdf:parseType="Resource">
                    <Container:Item Item:Semantic="MotionPhoto" Item:Mime="video/mp4" Item:Length="\(mp4Data.count)"/>
                  </rdf:li>
                </rdf:Seq>
              </Container:Directory>
            </rdf:Description>
          </rdf:RDF>
        </x:xmpmeta>
        """
        let uuidBox = makeAdobeXMPUUIDBox(xmpXML: xmp)
        var primaryHEIC = baseHEIC
        primaryHEIC.append(uuidBox)
        var combined = primaryHEIC
        combined.append(mp4Data)

        let motionURL = dir.appendingPathComponent("motion_v1.heic")
        try combined.write(to: motionURL)

        let workDir = dir.appendingPathComponent("work", isDirectory: true)
        let extracted = try MotionPhotoParser.parseAndExtract(fileURL: motionURL, workingDirectory: workDir)!
        XCTAssertEqual(extracted.layout.format, .motionPhotoV1)
        XCTAssertEqual(extracted.layout.primaryContainer, .heic)
        XCTAssertEqual(try Data(contentsOf: extracted.videoURL), mp4Data)

        let assembled = try await LivePhotoAssembler.assemble(
            photoURL: extracted.primaryURL,
            videoURL: extracted.videoURL,
            workingDirectory: workDir
        )
        XCTAssertEqual(assembled.photoURL.pathExtension.lowercased(), "heic")
        try await verifyAssembledLivePhoto(assembled)
    }

    func testMotionPhotoV1HEICMetaIINFIlocParse() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let heicURL = dir.appendingPathComponent("base.heic")
        let mp4URL = dir.appendingPathComponent("clip.mp4")
        try makeTestImage(uti: .heic, to: heicURL)
        try await makeTestMP4(to: mp4URL)

        let baseHEIC = try Data(contentsOf: heicURL)
        let mp4Data = try Data(contentsOf: mp4URL)
        let xmp = """
        <x:xmpmeta xmlns:x="adobe:ns:meta/">
          <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
              xmlns:Container="http://ns.google.com/photos/1.0/container/"
              xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
              GCamera:MotionPhoto="1">
              <Container:Directory>
                <rdf:Seq>
                  <rdf:li rdf:parseType="Resource">
                    <Container:Item Item:Semantic="Primary" Item:Mime="image/heic"/>
                  </rdf:li>
                  <rdf:li rdf:parseType="Resource">
                    <Container:Item Item:Semantic="MotionPhoto" Item:Mime="video/mp4" Item:Length="\(mp4Data.count)"/>
                  </rdf:li>
                </rdf:Seq>
              </Container:Directory>
            </rdf:Description>
          </rdf:RDF>
        </x:xmpmeta>
        """
        let xmlData = Data(xmp.utf8)
        let freePrefix = makeBMFFBox(type: "free", payload: xmlData)
        let xmlFileOffset = UInt32(baseHEIC.count + 8)
        let metaBox = makeMetaBoxWithXMP(xmpXML: xmp, fileOffset: xmlFileOffset)

        var combined = baseHEIC
        combined.append(freePrefix)
        combined.append(metaBox)
        combined.append(mp4Data)

        let motionURL = dir.appendingPathComponent("motion_meta.heic")
        try combined.write(to: motionURL)

        let result = MotionPhotoParser.parse(fileURL: motionURL)
        guard case .parsed(let layout) = result else {
            return XCTFail("Expected .parsed for HEIC meta/iinf/iloc XMP, got \(result)")
        }
        XCTAssertEqual(layout.format, .motionPhotoV1)
        XCTAssertEqual(layout.primaryContainer, .heic)
        XCTAssertEqual(layout.videoRange.upperBound - layout.videoRange.lowerBound, Int64(mp4Data.count))
    }

    func testLivePhotoPairAssembleAndPreservesOriginals() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let heicURL = dir.appendingPathComponent("IMG_001.heic")
        let mp4URL = dir.appendingPathComponent("IMG_001.mp4")
        try makeTestImage(uti: .heic, to: heicURL)
        try await makeTestMP4(to: mp4URL)

        let originalPhoto = try Data(contentsOf: heicURL)
        let originalVideo = try Data(contentsOf: mp4URL)

        let workDir = dir.appendingPathComponent("scratch", isDirectory: true)
        let req = IngestRequest(
            mediaType: .mediaTypeLivePhotoPair,
            filename: "IMG_001.heic",
            primaryTempPath: heicURL.path,
            companionFilename: "IMG_001.mp4",
            companionTempPath: mp4URL.path,
            takenAt: Date(),
            gps: nil,
            strippedStatic: false
        )
        let plan = try await MediaImportPlanner.prepare(req: req, workingDirectory: workDir)
        XCTAssertFalse(plan.degradedStatic)
        guard case .livePhoto(let photoURL, let photoName, let photoUTI, let movURL, let movName, let movUTI) = plan.kind else {
            return XCTFail("Expected .livePhoto plan")
        }
        XCTAssertEqual(photoName, "IMG_001.heic")
        XCTAssertEqual(photoUTI, UTType.heic.identifier)
        XCTAssertEqual(movName, "IMG_001.mov")
        XCTAssertEqual(movUTI, UTType.quickTimeMovie.identifier)

        let id = photoURL.deletingPathExtension().lastPathComponent.replacingOccurrences(of: "live-", with: "")
        try await verifyAssembledLivePhoto(AssembledLivePhoto(assetIdentifier: id, photoURL: photoURL, videoURL: movURL))

        // Cleanup removes scratch files while leaving source files intact.
        try FileManager.default.removeItem(at: workDir)
        XCTAssertFalse(FileManager.default.fileExists(atPath: workDir.path))
        XCTAssertEqual(try Data(contentsOf: heicURL), originalPhoto)
        XCTAssertEqual(try Data(contentsOf: mp4URL), originalVideo)
    }

    func testUnknownCorruptAndOutOfBoundsVariantsDegradeSafely() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let baseJPEGURL = dir.appendingPathComponent("plain.jpg")
        try makeTestImage(uti: .jpeg, to: baseJPEGURL)
        let baseJPEG = try Data(contentsOf: baseJPEGURL)

        let cases: [(name: String, data: Data)] = [
            ("plain_jpeg", baseJPEG),
            ("garbage_bytes", Data([0x01, 0x02, 0x03, 0x04, 0x05])),
            ("overflow_offset", injectJPEGXMP(jpegData: baseJPEG, xmpXML: """
                <x:xmpmeta xmlns:x="adobe:ns:meta/">
                  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                    <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                      GCamera:MicroVideo="1" GCamera:MicroVideoOffset="99999999"/>
                  </rdf:RDF>
                </x:xmpmeta>
                """)),
            ("negative_offset", injectJPEGXMP(jpegData: baseJPEG, xmpXML: """
                <x:xmpmeta xmlns:x="adobe:ns:meta/">
                  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                    <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                      GCamera:MicroVideo="1" GCamera:MicroVideoOffset="-10"/>
                  </rdf:RDF>
                </x:xmpmeta>
                """)),
            ("missing_ftyp", {
                let fakeTail = Data("NOT_A_VALID_MP4_HEADER_BYTES_123456".utf8)
                var d = injectJPEGXMP(jpegData: baseJPEG, xmpXML: """
                    <x:xmpmeta xmlns:x="adobe:ns:meta/">
                      <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                        <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                          GCamera:MicroVideo="1" GCamera:MicroVideoOffset="\(fakeTail.count)"/>
                      </rdf:RDF>
                    </x:xmpmeta>
                    """)
                d.append(fakeTail)
                return d
            }()),
            ("bad_directory_length", injectJPEGXMP(jpegData: baseJPEG, xmpXML: """
                <x:xmpmeta xmlns:x="adobe:ns:meta/">
                  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                    <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                      xmlns:Container="http://ns.google.com/photos/1.0/container/"
                      xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
                      GCamera:MotionPhoto="1">
                      <Container:Directory>
                        <rdf:Seq>
                          <rdf:li><Container:Item Item:Semantic="Primary" Item:Mime="image/jpeg"/></rdf:li>
                          <rdf:li><Container:Item Item:Semantic="MotionPhoto" Item:Mime="video/mp4" Item:Length="abc"/></rdf:li>
                        </rdf:Seq>
                      </Container:Directory>
                    </rdf:Description>
                  </rdf:RDF>
                </x:xmpmeta>
                """)),
        ]

        for tc in cases {
            let fileURL = dir.appendingPathComponent("\(tc.name).jpg")
            try tc.data.write(to: fileURL)

            let parseResult = MotionPhotoParser.parse(fileURL: fileURL)
            if case .parsed = parseResult {
                XCTFail("Expected .unknown for \(tc.name)")
            }

            let workDir = dir.appendingPathComponent("work-\(tc.name)", isDirectory: true)
            let req = IngestRequest(
                mediaType: .mediaTypeMotionPhoto,
                filename: "\(tc.name).jpg",
                primaryTempPath: fileURL.path,
                companionFilename: "",
                companionTempPath: "",
                takenAt: Date(),
                gps: nil,
                strippedStatic: false
            )
            let plan = try await MediaImportPlanner.prepare(req: req, workingDirectory: workDir)
            XCTAssertTrue(plan.degradedStatic, "Expected degradedStatic=true for \(tc.name)")
            XCTAssertEqual(try Data(contentsOf: fileURL), tc.data)
            if FileManager.default.fileExists(atPath: workDir.path) {
                try FileManager.default.removeItem(at: workDir)
            }
            XCTAssertFalse(FileManager.default.fileExists(atPath: workDir.path), "Scratch directory should clean up cleanly for \(tc.name)")
            XCTAssertEqual(try Data(contentsOf: fileURL), tc.data, "Source file must remain untouched for \(tc.name)")
        }

        // Stripped static motion_photo must NOT mark degradedStatic=true.
        let strippedReq = IngestRequest(
            mediaType: .mediaTypeMotionPhoto,
            filename: "stripped.jpg",
            primaryTempPath: baseJPEGURL.path,
            companionFilename: "",
            companionTempPath: "",
            takenAt: Date(),
            gps: nil,
            strippedStatic: true
        )
        let strippedPlan = try await MediaImportPlanner.prepare(
            req: strippedReq,
            workingDirectory: dir.appendingPathComponent("work-stripped", isDirectory: true)
        )
        XCTAssertFalse(strippedPlan.degradedStatic)

        // Corrupt companion video in live_photo_pair must degrade cleanly and leave sources intact.
        let badVideoURL = dir.appendingPathComponent("bad.mp4")
        let badVideoData = Data("not a real video".utf8)
        try badVideoData.write(to: badVideoURL)
        let pairWorkDir = dir.appendingPathComponent("work-bad-pair", isDirectory: true)
        let pairReq = IngestRequest(
            mediaType: .mediaTypeLivePhotoPair,
            filename: "plain.jpg",
            primaryTempPath: baseJPEGURL.path,
            companionFilename: "bad.mp4",
            companionTempPath: badVideoURL.path,
            takenAt: Date(),
            gps: nil,
            strippedStatic: false
        )
        let pairPlan = try await MediaImportPlanner.prepare(req: pairReq, workingDirectory: pairWorkDir)
        XCTAssertTrue(pairPlan.degradedStatic)
        try? FileManager.default.removeItem(at: pairWorkDir)
        XCTAssertFalse(FileManager.default.fileExists(atPath: pairWorkDir.path))
        XCTAssertEqual(try Data(contentsOf: baseJPEGURL), baseJPEG)
        XCTAssertEqual(try Data(contentsOf: badVideoURL), badVideoData)
    }

    // MARK: - Staging, Extension & UTI Tests (F-01)

    func testPartExtensionInputsStageWithRealExtensionAndUTI() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        // 1. Photo JPEG (.part)
        let jpgPart = dir.appendingPathComponent("upload-1.part")
        try makeTestImage(uti: .jpeg, to: jpgPart)
        let jpgData = try Data(contentsOf: jpgPart)
        let jpgWork = dir.appendingPathComponent("work-jpg", isDirectory: true)
        let jpgPlan = try await MediaImportPlanner.prepare(
            req: IngestRequest(
                mediaType: .mediaTypePhoto,
                filename: "IMG_1001.jpg",
                primaryTempPath: jpgPart.path,
                companionFilename: "",
                companionTempPath: "",
                takenAt: Date(),
                gps: nil,
                strippedStatic: false
            ),
            workingDirectory: jpgWork
        )
        guard case .staticPhoto(let stagedJPG, let jpgName, let jpgUTI) = jpgPlan.kind else {
            return XCTFail("Expected .staticPhoto for JPEG .part")
        }
        XCTAssertEqual(stagedJPG.pathExtension.lowercased(), "jpg")
        XCTAssertEqual(jpgName, "IMG_1001.jpg")
        XCTAssertEqual(jpgUTI, UTType.jpeg.identifier)
        XCTAssertEqual(try Data(contentsOf: stagedJPG), jpgData)
        XCTAssertEqual(try Data(contentsOf: jpgPart), jpgData)

        // 2. Photo HEIC (.part) with .part filename (content sniffing)
        let heicPart = dir.appendingPathComponent("upload-2.part")
        try makeTestImage(uti: .heic, to: heicPart)
        let heicData = try Data(contentsOf: heicPart)
        let heicWork = dir.appendingPathComponent("work-heic", isDirectory: true)
        let heicPlan = try await MediaImportPlanner.prepare(
            req: IngestRequest(
                mediaType: .mediaTypePhoto,
                filename: "upload-2.part",
                primaryTempPath: heicPart.path,
                companionFilename: "",
                companionTempPath: "",
                takenAt: Date(),
                gps: nil,
                strippedStatic: false
            ),
            workingDirectory: heicWork
        )
        guard case .staticPhoto(let stagedHEIC, let heicName, let heicUTI) = heicPlan.kind else {
            return XCTFail("Expected .staticPhoto for HEIC .part")
        }
        XCTAssertEqual(stagedHEIC.pathExtension.lowercased(), "heic")
        XCTAssertEqual(heicName, "upload-2.heic")
        XCTAssertEqual(heicUTI, UTType.heic.identifier)
        XCTAssertEqual(try Data(contentsOf: heicPart), heicData)

        // 3. Video MP4 (.part)
        let mp4Part = dir.appendingPathComponent("upload-3.part")
        try await makeTestMP4(to: mp4Part)
        let mp4Data = try Data(contentsOf: mp4Part)
        let mp4Work = dir.appendingPathComponent("work-mp4", isDirectory: true)
        let mp4Plan = try await MediaImportPlanner.prepare(
            req: IngestRequest(
                mediaType: .mediaTypeVideo,
                filename: "VID_2001.part",
                primaryTempPath: mp4Part.path,
                companionFilename: "",
                companionTempPath: "",
                takenAt: Date(),
                gps: nil,
                strippedStatic: false
            ),
            workingDirectory: mp4Work
        )
        guard case .video(let stagedMP4, let mp4Name, let mp4UTI) = mp4Plan.kind else {
            return XCTFail("Expected .video for MP4 .part")
        }
        XCTAssertEqual(stagedMP4.pathExtension.lowercased(), "mp4")
        XCTAssertEqual(mp4Name, "VID_2001.mp4")
        XCTAssertEqual(mp4UTI, UTType.mpeg4Movie.identifier)
        XCTAssertEqual(try Data(contentsOf: mp4Part), mp4Data)

        // 4. Embedded Motion Photo (.part)
        let baseJPEGURL = dir.appendingPathComponent("base-mp.jpg")
        try makeTestImage(uti: .jpeg, to: baseJPEGURL)
        let xmp = """
        <x:xmpmeta xmlns:x="adobe:ns:meta/">
          <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
              GCamera:MicroVideo="1"
              GCamera:MicroVideoOffset="\(mp4Data.count)"
              GCamera:MicroVideoPresentationTimestampUs="10000"/>
          </rdf:RDF>
        </x:xmpmeta>
        """
        var motionBytes = injectJPEGXMP(jpegData: try Data(contentsOf: baseJPEGURL), xmpXML: xmp)
        motionBytes.append(mp4Data)
        let motionPart = dir.appendingPathComponent("motion.part")
        try motionBytes.write(to: motionPart)
        let motionWork = dir.appendingPathComponent("work-motion", isDirectory: true)
        let motionPlan = try await MediaImportPlanner.prepare(
            req: IngestRequest(
                mediaType: .mediaTypeMotionPhoto,
                filename: "MVIMG_001.part",
                primaryTempPath: motionPart.path,
                companionFilename: "",
                companionTempPath: "",
                takenAt: Date(),
                gps: nil,
                strippedStatic: false
            ),
            workingDirectory: motionWork
        )
        XCTAssertFalse(motionPlan.degradedStatic)
        guard case .livePhoto(let mpPhotoURL, let mpPhotoName, let mpPhotoUTI, let mpMovURL, let mpMovName, let mpMovUTI) = motionPlan.kind else {
            return XCTFail("Expected .livePhoto for embedded motion_photo .part")
        }
        XCTAssertTrue(["jpg", "jpeg"].contains(mpPhotoURL.pathExtension.lowercased()), "Expected jpg/jpeg, got \(mpPhotoURL.pathExtension)")
        XCTAssertEqual(mpPhotoName, "MVIMG_001.jpg")
        XCTAssertEqual(mpPhotoUTI, UTType.jpeg.identifier)
        XCTAssertEqual(mpMovURL.pathExtension.lowercased(), "mov")
        XCTAssertEqual(mpMovName, "MVIMG_001.mov")
        XCTAssertEqual(mpMovUTI, UTType.quickTimeMovie.identifier)
        // Fallback must point to extracted clean primary photo (without appended video bytes).
        let fallback = try XCTUnwrap(motionPlan.fallbackStaticPhoto)
        XCTAssertEqual(fallback.url.pathExtension.lowercased(), "jpg")
        XCTAssertEqual(fallback.uniformTypeIdentifier, UTType.jpeg.identifier)
        XCTAssertLessThan(try Data(contentsOf: fallback.url).count, motionBytes.count)
        XCTAssertEqual(try Data(contentsOf: motionPart), motionBytes)

        // 5. Live Photo pair (.part + .part)
        let pairWork = dir.appendingPathComponent("work-pair", isDirectory: true)
        let pairPlan = try await MediaImportPlanner.prepare(
            req: IngestRequest(
                mediaType: .mediaTypeLivePhotoPair,
                filename: "PAIR_001.part",
                primaryTempPath: heicPart.path,
                companionFilename: "PAIR_001.part",
                companionTempPath: mp4Part.path,
                takenAt: Date(),
                gps: nil,
                strippedStatic: false
            ),
            workingDirectory: pairWork
        )
        XCTAssertFalse(pairPlan.degradedStatic)
        guard case .livePhoto(let pURL, let pName, let pUTI, let vURL, let vName, let vUTI) = pairPlan.kind else {
            return XCTFail("Expected .livePhoto for live_photo_pair .part")
        }
        XCTAssertEqual(pURL.pathExtension.lowercased(), "heic")
        XCTAssertEqual(pName, "PAIR_001.heic")
        XCTAssertEqual(pUTI, UTType.heic.identifier)
        XCTAssertEqual(vURL.pathExtension.lowercased(), "mov")
        XCTAssertEqual(vName, "PAIR_001.mov")
        XCTAssertEqual(vUTI, UTType.quickTimeMovie.identifier)
        let pairFallback = try XCTUnwrap(pairPlan.fallbackStaticPhoto)
        XCTAssertEqual(pairFallback.url.pathExtension.lowercased(), "heic")
        XCTAssertEqual(pairFallback.uniformTypeIdentifier, UTType.heic.identifier)
        XCTAssertEqual(try Data(contentsOf: heicPart), heicData)
        XCTAssertEqual(try Data(contentsOf: mp4Part), mp4Data)
    }

    func testMagicByteAndImageIODetectionForMissingAndInvalidExtensions() throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let jpgURL = dir.appendingPathComponent("img_jpg.tmp")
        try makeTestImage(uti: .jpeg, to: jpgURL)
        XCTAssertEqual(
            try MediaTypeResolver.resolve(sourceURL: jpgURL, hintFilename: "noext", role: .image),
            ResolvedMediaType(fileExtension: "jpg", uniformTypeIdentifier: UTType.jpeg.identifier)
        )

        let heicURL = dir.appendingPathComponent("img_heic.bin")
        try makeTestImage(uti: .heic, to: heicURL)
        XCTAssertEqual(
            try MediaTypeResolver.resolve(sourceURL: heicURL, hintFilename: "wrong.mp4", role: .image),
            ResolvedMediaType(fileExtension: "heic", uniformTypeIdentifier: UTType.heic.identifier)
        )

        let pngURL = dir.appendingPathComponent("img_png")
        try makeTestImage(uti: .png, to: pngURL)
        XCTAssertEqual(
            try MediaTypeResolver.resolve(sourceURL: pngURL, hintFilename: "", role: .image),
            ResolvedMediaType(fileExtension: "png", uniformTypeIdentifier: UTType.png.identifier)
        )

        // Synthetic MP4 ftyp header
        var mp4Header = Data([0x00, 0x00, 0x00, 0x18])
        mp4Header.append(contentsOf: "ftypisom".utf8)
        mp4Header.append(contentsOf: [0x00, 0x00, 0x02, 0x00])
        mp4Header.append(contentsOf: "isommp42".utf8)
        let mp4URL = dir.appendingPathComponent("vid_mp4.part")
        try mp4Header.write(to: mp4URL)
        XCTAssertEqual(
            try MediaTypeResolver.resolve(sourceURL: mp4URL, hintFilename: "clip.tmp", role: .video),
            ResolvedMediaType(fileExtension: "mp4", uniformTypeIdentifier: UTType.mpeg4Movie.identifier)
        )

        // Synthetic QuickTime MOV ftyp header
        var movHeader = Data([0x00, 0x00, 0x00, 0x14])
        movHeader.append(contentsOf: "ftypqt  ".utf8)
        movHeader.append(contentsOf: [0x00, 0x00, 0x00, 0x00])
        movHeader.append(contentsOf: "qt  ".utf8)
        let movURL = dir.appendingPathComponent("vid_mov.part")
        try movHeader.write(to: movURL)
        XCTAssertEqual(
            try MediaTypeResolver.resolve(sourceURL: movURL, hintFilename: "clip.jpg", role: .video),
            ResolvedMediaType(fileExtension: "mov", uniformTypeIdentifier: UTType.quickTimeMovie.identifier)
        )

        // Wrong role: MP4 passed as image with .part hint must throw prepare_input error.
        XCTAssertThrowsError(try MediaTypeResolver.resolve(sourceURL: mp4URL, hintFilename: "bad.part", role: .image)) { error in
            guard let importError = error as? PhotoKitImportError else {
                return XCTFail("Expected PhotoKitImportError, got \(error)")
            }
            XCTAssertEqual(importError.stage, .prepareInput)
            XCTAssertTrue(importError.errorDescription?.contains("prepare_input") == true)
        }

        // Unrecognized bytes with invalid extension must throw prepare_input error.
        let garbageURL = dir.appendingPathComponent("unknown.part")
        try Data("not media at all".utf8).write(to: garbageURL)
        XCTAssertThrowsError(try MediaTypeResolver.resolve(sourceURL: garbageURL, hintFilename: "unknown.part", role: .image)) { error in
            guard let importError = error as? PhotoKitImportError else {
                return XCTFail("Expected PhotoKitImportError, got \(error)")
            }
            XCTAssertEqual(importError.stage, .prepareInput)
            XCTAssertTrue(importError.errorDescription?.contains("prepare_input") == true)
        }
    }

    func testHardLinkFailureFallsBackToCopyItem() throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let srcURL = dir.appendingPathComponent("source.part")
        try makeTestImage(uti: .jpeg, to: srcURL)
        let srcData = try Data(contentsOf: srcURL)
        let workDir = dir.appendingPathComponent("work-copy", isDirectory: true)

        var linkCalled = false
        let staged = try MediaImportPlanner.stageInput(
            sourcePath: srcURL.path,
            hintFilename: "copy_test.part",
            role: .image,
            prefix: "input-primary",
            workingDirectory: workDir,
            fileLinker: { _, _ in
                linkCalled = true
                throw NSError(domain: NSPOSIXErrorDomain, code: Int(EXDEV), userInfo: [
                    NSLocalizedDescriptionKey: "Cross-device link",
                ])
            }
        )

        XCTAssertTrue(linkCalled)
        XCTAssertEqual(staged.url.pathExtension.lowercased(), "jpg")
        XCTAssertEqual(staged.uniformTypeIdentifier, UTType.jpeg.identifier)
        XCTAssertEqual(try Data(contentsOf: staged.url), srcData)
        XCTAssertEqual(try Data(contentsOf: srcURL), srcData)

        // Verify it is a separate copy (different inode), not a hard link.
        let srcInode = try FileManager.default.attributesOfItem(atPath: srcURL.path)[.systemFileNumber] as? NSNumber
        let dstInode = try FileManager.default.attributesOfItem(atPath: staged.url.path)[.systemFileNumber] as? NSNumber
        XCTAssertNotEqual(srcInode, dstInode)
    }

    // MARK: - Committer, Fallback, Album Fault Tolerance & Auth Tests (F-02, F-03, F-04)

    func testCommitterLivePhotoFallbackToStaticSucceeds() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let primaryURL = dir.appendingPathComponent("live-1.heic")
        let movURL = dir.appendingPathComponent("live-1.mov")
        let fallbackURL = dir.appendingPathComponent("clean-primary.heic")
        try Data("photo".utf8).write(to: primaryURL)
        try Data("mov".utf8).write(to: movURL)
        try Data("clean".utf8).write(to: fallbackURL)

        let mock = MockPhotoLibraryClient(createBehavior: { attempt, _ in
            if attempt == 1 {
                throw NSError(domain: "PHPhotosErrorDomain", code: -1, userInfo: [
                    NSLocalizedDescriptionKey: "Simulated live photo failure",
                ])
            }
            return "LOCAL-ID-FALLBACK"
        })
        let committer = PhotoKitCommitter(albumTitle: PhotoKitImporter.albumTitle, client: mock)
        let plan = MediaImportPlanner.ImportPlan(
            kind: .livePhoto(
                photoURL: primaryURL,
                photoFilename: "IMG_1.heic",
                photoUTI: UTType.heic.identifier,
                videoURL: movURL,
                videoFilename: "IMG_1.mov",
                videoUTI: UTType.quickTimeMovie.identifier
            ),
            degradedStatic: false,
            fallbackStaticPhoto: MediaImportPlanner.StagedInput(
                url: fallbackURL,
                originalFilename: "IMG_1.heic",
                uniformTypeIdentifier: UTType.heic.identifier
            )
        )
        let req = IngestRequest(
            mediaType: .mediaTypeMotionPhoto,
            filename: "IMG_1.heic",
            primaryTempPath: primaryURL.path,
            companionFilename: "",
            companionTempPath: "",
            takenAt: Date(timeIntervalSince1970: 1_700_000_000),
            gps: nil,
            strippedStatic: false
        )

        let result = try await committer.commit(plan: plan, req: req)
        XCTAssertTrue(result.degradedStatic)
        XCTAssertEqual(result.localIdentifier, "LOCAL-ID-FALLBACK")

        let createdSpecs = await mock.createdSpecs
        XCTAssertEqual(createdSpecs.count, 2)
        XCTAssertEqual(createdSpecs[0].resources.count, 2)
        XCTAssertEqual(createdSpecs[0].resources[0].shouldMoveFile, false)
        XCTAssertEqual(createdSpecs[0].resources[1].shouldMoveFile, false)
        XCTAssertEqual(createdSpecs[1].resources.count, 1)
        XCTAssertEqual(createdSpecs[1].resources[0].type, .photo)
        XCTAssertEqual(createdSpecs[1].resources[0].fileURL, fallbackURL)
        XCTAssertEqual(createdSpecs[1].resources[0].uniformTypeIdentifier, UTType.heic.identifier)
        XCTAssertEqual(createdSpecs[1].resources[0].shouldMoveFile, false)
    }

    func testCommitterDualFailureReportsBothStages() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let photoURL = dir.appendingPathComponent("live-1.jpg")
        let movURL = dir.appendingPathComponent("live-1.mov")
        let mock = MockPhotoLibraryClient(createBehavior: { attempt, _ in
            if attempt == 1 {
                throw NSError(domain: "PrimaryDomain", code: 3301, userInfo: [
                    NSLocalizedDescriptionKey: "primary boom",
                ])
            }
            throw NSError(domain: "FallbackDomain", code: 3302, userInfo: [
                NSLocalizedDescriptionKey: "fallback boom",
            ])
        })
        let committer = PhotoKitCommitter(albumTitle: PhotoKitImporter.albumTitle, client: mock)
        let plan = MediaImportPlanner.ImportPlan(
            kind: .livePhoto(
                photoURL: photoURL,
                photoFilename: "IMG_2.jpg",
                photoUTI: UTType.jpeg.identifier,
                videoURL: movURL,
                videoFilename: "IMG_2.mov",
                videoUTI: UTType.quickTimeMovie.identifier
            ),
            degradedStatic: false,
            fallbackStaticPhoto: MediaImportPlanner.StagedInput(
                url: photoURL,
                originalFilename: "IMG_2.jpg",
                uniformTypeIdentifier: UTType.jpeg.identifier
            )
        )
        let req = IngestRequest(
            mediaType: .mediaTypeLivePhotoPair,
            filename: "IMG_2.jpg",
            primaryTempPath: photoURL.path,
            companionFilename: "IMG_2.mov",
            companionTempPath: movURL.path,
            takenAt: Date(),
            gps: nil,
            strippedStatic: false
        )

        do {
            _ = try await committer.commit(plan: plan, req: req)
            XCTFail("Expected dual failure error")
        } catch let error as PhotoKitImportError {
            let desc = try XCTUnwrap(error.errorDescription)
            XCTAssertTrue(desc.contains("perform_changes"))
            XCTAssertTrue(desc.contains("PrimaryDomain"))
            XCTAssertTrue(desc.contains("3301"))
            XCTAssertTrue(desc.contains("primary boom"))
            XCTAssertTrue(desc.contains("fallback_static_photo"))
            XCTAssertTrue(desc.contains("FallbackDomain"))
            XCTAssertTrue(desc.contains("3302"))
            XCTAssertTrue(desc.contains("fallback boom"))
        }
    }

    func testCommitterAlbumFailureDoesNotRollbackMainAsset() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let photoURL = dir.appendingPathComponent("static.jpg")
        let mock = MockPhotoLibraryClient(
            createBehavior: { _, _ in "LOCAL-ASSET-OK" },
            albumError: NSError(domain: "AlbumDomain", code: 99, userInfo: [
                NSLocalizedDescriptionKey: "album write failed",
            ])
        )
        let committer = PhotoKitCommitter(albumTitle: PhotoKitImporter.albumTitle, client: mock)
        let plan = MediaImportPlanner.ImportPlan(
            kind: .staticPhoto(
                url: photoURL,
                filename: "static.jpg",
                uniformTypeIdentifier: UTType.jpeg.identifier
            ),
            degradedStatic: false,
            fallbackStaticPhoto: nil
        )
        let req = IngestRequest(
            mediaType: .mediaTypePhoto,
            filename: "static.jpg",
            primaryTempPath: photoURL.path,
            companionFilename: "",
            companionTempPath: "",
            takenAt: Date(),
            gps: nil,
            strippedStatic: false
        )

        let result = try await committer.commit(plan: plan, req: req)
        XCTAssertEqual(result.localIdentifier, "LOCAL-ASSET-OK")
        XCTAssertFalse(result.degradedStatic)
        let albumCalls = await mock.albumAdditions
        XCTAssertEqual(albumCalls, ["LOCAL-ASSET-OK"])
    }

    func testCommitterPermissionDeniedDoesNotFallback() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let photoURL = dir.appendingPathComponent("perm.heic")
        let movURL = dir.appendingPathComponent("perm.mov")
        let errors: [Error] = [
            PHPhotosError(.accessUserDenied),
            PHPhotosError(.accessRestricted),
            NSError(domain: PHPhotosError.errorDomain, code: PHPhotosError.Code.accessUserDenied.rawValue),
            NSError(domain: PHPhotosError.errorDomain, code: PHPhotosError.Code.accessRestricted.rawValue),
        ]

        for injectedError in errors {
            let mock = MockPhotoLibraryClient(createBehavior: { _, _ in throw injectedError })
            let committer = PhotoKitCommitter(albumTitle: PhotoKitImporter.albumTitle, client: mock)
            let plan = MediaImportPlanner.ImportPlan(
                kind: .livePhoto(
                    photoURL: photoURL,
                    photoFilename: "perm.heic",
                    photoUTI: UTType.heic.identifier,
                    videoURL: movURL,
                    videoFilename: "perm.mov",
                    videoUTI: UTType.quickTimeMovie.identifier
                ),
                degradedStatic: false,
                fallbackStaticPhoto: MediaImportPlanner.StagedInput(
                    url: photoURL,
                    originalFilename: "perm.heic",
                    uniformTypeIdentifier: UTType.heic.identifier
                )
            )
            let req = IngestRequest(
                mediaType: .mediaTypeLivePhotoPair,
                filename: "perm.heic",
                primaryTempPath: photoURL.path,
                companionFilename: "perm.mov",
                companionTempPath: movURL.path,
                takenAt: Date(),
                gps: nil,
                strippedStatic: false
            )

            do {
                _ = try await committer.commit(plan: plan, req: req)
                XCTFail("Expected ApplephotosError.permissionDenied for \(injectedError)")
            } catch let error as ApplephotosError {
                XCTAssertEqual(error, .permissionDenied)
            }
            let createdCount = await mock.createdSpecs.count
            XCTAssertEqual(createdCount, 1, "Permission denied must not trigger static fallback retry")
        }

        // Fallback hitting permission denied must also surface permissionDenied.
        let mockFallbackDenied = MockPhotoLibraryClient(createBehavior: { attempt, _ in
            if attempt == 1 {
                throw NSError(domain: "PrimaryDomain", code: 100, userInfo: [NSLocalizedDescriptionKey: "failed"])
            }
            throw NSError(domain: PHPhotosError.errorDomain, code: PHPhotosError.Code.accessUserDenied.rawValue)
        })
        let committer = PhotoKitCommitter(albumTitle: PhotoKitImporter.albumTitle, client: mockFallbackDenied)
        let plan = MediaImportPlanner.ImportPlan(
            kind: .livePhoto(
                photoURL: photoURL,
                photoFilename: "perm.heic",
                photoUTI: UTType.heic.identifier,
                videoURL: movURL,
                videoFilename: "perm.mov",
                videoUTI: UTType.quickTimeMovie.identifier
            ),
            degradedStatic: false,
            fallbackStaticPhoto: MediaImportPlanner.StagedInput(
                url: photoURL,
                originalFilename: "perm.heic",
                uniformTypeIdentifier: UTType.heic.identifier
            )
        )
        let req = IngestRequest(
            mediaType: .mediaTypeLivePhotoPair,
            filename: "perm.heic",
            primaryTempPath: photoURL.path,
            companionFilename: "perm.mov",
            companionTempPath: movURL.path,
            takenAt: Date(),
            gps: nil,
            strippedStatic: false
        )
        do {
            _ = try await committer.commit(plan: plan, req: req)
            XCTFail("Expected permissionDenied when fallback hits accessUserDenied")
        } catch let error as ApplephotosError {
            XCTAssertEqual(error, .permissionDenied)
        }
    }

    func testAuthorizationStatusFiveStateMapping() async throws {
        let cases: [(PHAuthorizationStatus, AuthorizationStatus)] = [
            (.notDetermined, .authorizationStatusNotDetermined),
            (.authorized, .authorizationStatusAuthorized),
            (.limited, .authorizationStatusLimited),
            (.denied, .authorizationStatusDenied),
            (.restricted, .authorizationStatusRestricted),
        ]

        for (phStatus, expected) in cases {
            let mock = MockPhotoLibraryClient(
                currentAuth: phStatus,
                requestedAuth: phStatus
            )
            let importer = PhotoKitImporter(client: mock)
            let checked = try await importer.authorizationStatus()
            let requested = try await importer.requestAuthorization()
            XCTAssertEqual(checked, expected)
            XCTAssertEqual(requested, expected)
        }
    }

    func testImporterIngestEndToEndCleansScratchAndPreservesSource() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let partURL = dir.appendingPathComponent("staged.part")
        try makeTestImage(uti: .jpeg, to: partURL)
        let original = try Data(contentsOf: partURL)

        let mock = MockPhotoLibraryClient(createBehavior: { _, _ in
            "LOCAL-E2E-1"
        })
        let importer = PhotoKitImporter(client: mock)

        let resp = try await importer.ingest(req: IngestRequest(
            mediaType: .mediaTypePhoto,
            filename: "holiday.part",
            primaryTempPath: partURL.path,
            companionFilename: "",
            companionTempPath: "",
            takenAt: Date(),
            gps: nil,
            strippedStatic: false
        ))

        XCTAssertEqual(resp.assetLocalIdentifier, "LOCAL-E2E-1")
        XCTAssertFalse(resp.degradedStatic)
        let createdSpecs = await mock.createdSpecs
        let tempURL = try XCTUnwrap(createdSpecs.first?.resources.first?.fileURL)
        XCTAssertEqual(tempURL.pathExtension.lowercased(), "jpg")
        XCTAssertFalse(FileManager.default.fileExists(atPath: tempURL.deletingLastPathComponent().path), "scratchDir must be removed after ingest")
        XCTAssertEqual(try Data(contentsOf: partURL), original)
    }
}

private actor MockPhotoLibraryClient: PhotoLibraryClient {
    typealias CreateBehavior = @Sendable (_ attempt: Int, _ spec: PhotoAssetCreationSpec) async throws -> String

    nonisolated let currentAuth: PHAuthorizationStatus
    nonisolated let requestedAuth: PHAuthorizationStatus
    private let createBehavior: CreateBehavior
    private let albumError: Error?

    private(set) var createdSpecs: [PhotoAssetCreationSpec] = []
    private(set) var albumAdditions: [String] = []
    private var attemptCount = 0

    init(
        currentAuth: PHAuthorizationStatus = .authorized,
        requestedAuth: PHAuthorizationStatus = .authorized,
        createBehavior: @escaping CreateBehavior = { _, _ in "MOCK-LOCAL-ID" },
        albumError: Error? = nil
    ) {
        self.currentAuth = currentAuth
        self.requestedAuth = requestedAuth
        self.createBehavior = createBehavior
        self.albumError = albumError
    }

    nonisolated func authorizationStatus() -> PHAuthorizationStatus {
        currentAuth
    }

    func requestAuthorization() async -> PHAuthorizationStatus {
        requestedAuth
    }

    func createAsset(_ spec: PhotoAssetCreationSpec) async throws -> String {
        attemptCount += 1
        createdSpecs.append(spec)
        return try await createBehavior(attemptCount, spec)
    }

    func addAsset(localIdentifier: String, toAlbumTitled title: String) async throws {
        albumAdditions.append(localIdentifier)
        if let albumError {
            throw albumError
        }
    }
}
