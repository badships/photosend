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

    // MARK: - F-01 Vendor JPEG / HEIC MakerApple["17"] Regression Tests

    private struct TIFFTestEntry {
        let tag: UInt16
        let type: UInt16
        let count: UInt32
        let data: [UInt8] // raw bytes for value; inline if <= 4 bytes else placed out-of-line
    }

    private func writeU16(_ v: UInt16, littleEndian: Bool, into buf: inout [UInt8]) {
        if littleEndian {
            buf.append(UInt8(v & 0xFF))
            buf.append(UInt8((v >> 8) & 0xFF))
        } else {
            buf.append(UInt8((v >> 8) & 0xFF))
            buf.append(UInt8(v & 0xFF))
        }
    }

    private func writeU32(_ v: UInt32, littleEndian: Bool, into buf: inout [UInt8]) {
        if littleEndian {
            buf.append(UInt8(v & 0xFF))
            buf.append(UInt8((v >> 8) & 0xFF))
            buf.append(UInt8((v >> 16) & 0xFF))
            buf.append(UInt8((v >> 24) & 0xFF))
        } else {
            buf.append(UInt8((v >> 24) & 0xFF))
            buf.append(UInt8((v >> 16) & 0xFF))
            buf.append(UInt8((v >> 8) & 0xFF))
            buf.append(UInt8(v & 0xFF))
        }
    }

    private func setU32(_ v: UInt32, littleEndian: Bool, at offset: Int, in buf: inout [UInt8]) {
        if littleEndian {
            buf[offset] = UInt8(v & 0xFF)
            buf[offset + 1] = UInt8((v >> 8) & 0xFF)
            buf[offset + 2] = UInt8((v >> 16) & 0xFF)
            buf[offset + 3] = UInt8((v >> 24) & 0xFF)
        } else {
            buf[offset] = UInt8((v >> 24) & 0xFF)
            buf[offset + 1] = UInt8((v >> 16) & 0xFF)
            buf[offset + 2] = UInt8((v >> 8) & 0xFF)
            buf[offset + 3] = UInt8(v & 0xFF)
        }
    }

    private func readU32(_ bytes: [UInt8], at offset: Int, littleEndian: Bool) -> UInt32 {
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

    private func readU16(_ bytes: [UInt8], at offset: Int, littleEndian: Bool) -> UInt16 {
        if littleEndian {
            return UInt16(bytes[offset]) | (UInt16(bytes[offset + 1]) << 8)
        }
        return (UInt16(bytes[offset]) << 8) | UInt16(bytes[offset + 1])
    }

    private func appendIFD(
        _ entries: [TIFFTestEntry],
        nextIFDOffset: UInt32,
        littleEndian: Bool,
        into buf: inout [UInt8]
    ) -> Int {
        if buf.count % 2 != 0 { buf.append(0) }
        let ifdOffset = buf.count
        let sorted = entries.sorted { $0.tag < $1.tag }
        writeU16(UInt16(sorted.count), littleEndian: littleEndian, into: &buf)
        var patchOffsets: [(slotOffset: Int, data: [UInt8])] = []
        for entry in sorted {
            writeU16(entry.tag, littleEndian: littleEndian, into: &buf)
            writeU16(entry.type, littleEndian: littleEndian, into: &buf)
            writeU32(entry.count, littleEndian: littleEndian, into: &buf)
            if entry.data.count <= 4 {
                buf.append(contentsOf: entry.data)
                if entry.data.count < 4 {
                    buf.append(contentsOf: repeatElement(UInt8(0), count: 4 - entry.data.count))
                }
            } else {
                let slot = buf.count
                writeU32(0, littleEndian: littleEndian, into: &buf)
                patchOffsets.append((slot, entry.data))
            }
        }
        writeU32(nextIFDOffset, littleEndian: littleEndian, into: &buf)
        for patch in patchOffsets {
            if buf.count % 2 != 0 { buf.append(0) }
            let dataOff = UInt32(buf.count)
            buf.append(contentsOf: patch.data)
            setU32(dataOff, littleEndian: littleEndian, at: patch.slotOffset, in: &buf)
        }
        return ifdOffset
    }

    private func makeRational(_ num: UInt32, _ den: UInt32, littleEndian: Bool) -> [UInt8] {
        var b: [UInt8] = []
        writeU32(num, littleEndian: littleEndian, into: &b)
        writeU32(den, littleEndian: littleEndian, into: &b)
        return b
    }

    private func makeShortBytes(_ v: UInt16, littleEndian: Bool) -> [UInt8] {
        var b: [UInt8] = []
        writeU16(v, littleEndian: littleEndian, into: &b)
        return b
    }

    private func makeLongBytes(_ v: UInt32, littleEndian: Bool) -> [UInt8] {
        var b: [UInt8] = []
        writeU32(v, littleEndian: littleEndian, into: &b)
        return b
    }

    private func makeVendorEXIFFieldTIFF(
        littleEndian: Bool,
        includeExifIFD: Bool = true,
        existingMakerNote: [UInt8]? = nil,
        includeIFD1Thumbnail: Bool = true
    ) -> Data {
        var buf: [UInt8] = littleEndian ? [0x49, 0x49] : [0x4D, 0x4D]
        writeU16(0x002A, littleEndian: littleEndian, into: &buf)
        writeU32(8, littleEndian: littleEndian, into: &buf) // IFD0 at offset 8

        let makeBytes = Array("GenericVendor\0".utf8)
        let modelBytes = Array("Model X\0".utf8)
        let gpsOffsetPlaceholderIndex: Int
        let exifOffsetPlaceholderIndex: Int?
        let ifd1OffsetPlaceholderIndex: Int

        var ifd0Entries: [TIFFTestEntry] = [
            TIFFTestEntry(tag: 0x010F, type: 2, count: UInt32(makeBytes.count), data: makeBytes),
            TIFFTestEntry(tag: 0x0110, type: 2, count: UInt32(modelBytes.count), data: modelBytes),
            TIFFTestEntry(tag: 0x0112, type: 3, count: 1, data: makeShortBytes(6, littleEndian: littleEndian)),
            TIFFTestEntry(tag: 0x8825, type: 4, count: 1, data: makeLongBytes(0, littleEndian: littleEndian)),
        ]
        if includeExifIFD {
            ifd0Entries.append(
                TIFFTestEntry(tag: 0x8769, type: 4, count: 1, data: makeLongBytes(0, littleEndian: littleEndian))
            )
        }
        ifd0Entries.sort { $0.tag < $1.tag }

        writeU16(UInt16(ifd0Entries.count), littleEndian: littleEndian, into: &buf)
        var dataPatches: [(slot: Int, data: [UInt8])] = []
        var exifSlot: Int?
        var gpsSlot = 0
        for entry in ifd0Entries {
            writeU16(entry.tag, littleEndian: littleEndian, into: &buf)
            writeU16(entry.type, littleEndian: littleEndian, into: &buf)
            writeU32(entry.count, littleEndian: littleEndian, into: &buf)
            if entry.data.count <= 4 {
                if entry.tag == 0x8769 { exifSlot = buf.count }
                if entry.tag == 0x8825 { gpsSlot = buf.count }
                buf.append(contentsOf: entry.data)
                if entry.data.count < 4 {
                    buf.append(contentsOf: repeatElement(UInt8(0), count: 4 - entry.data.count))
                }
            } else {
                let slot = buf.count
                writeU32(0, littleEndian: littleEndian, into: &buf)
                dataPatches.append((slot, entry.data))
            }
        }
        ifd1OffsetPlaceholderIndex = buf.count
        writeU32(0, littleEndian: littleEndian, into: &buf)
        exifOffsetPlaceholderIndex = exifSlot
        gpsOffsetPlaceholderIndex = gpsSlot

        for patch in dataPatches {
            if buf.count % 2 != 0 { buf.append(0) }
            let off = UInt32(buf.count)
            buf.append(contentsOf: patch.data)
            setU32(off, littleEndian: littleEndian, at: patch.slot, in: &buf)
        }

        // ExifIFD
        if includeExifIFD, let eSlot = exifOffsetPlaceholderIndex {
            let dtBytes = Array("2026:01:02 15:04:05\0".utf8)
            var exifEntries: [TIFFTestEntry] = [
                TIFFTestEntry(tag: 0x9003, type: 2, count: UInt32(dtBytes.count), data: dtBytes),
                TIFFTestEntry(tag: 0xA002, type: 4, count: 1, data: makeLongBytes(64, littleEndian: littleEndian)),
                TIFFTestEntry(tag: 0xA003, type: 4, count: 1, data: makeLongBytes(48, littleEndian: littleEndian)),
            ]
            if let existingMakerNote {
                exifEntries.append(
                    TIFFTestEntry(tag: 0x927C, type: 7, count: UInt32(existingMakerNote.count), data: existingMakerNote)
                )
            }
            let exifOff = appendIFD(exifEntries, nextIFDOffset: 0, littleEndian: littleEndian, into: &buf)
            setU32(UInt32(exifOff), littleEndian: littleEndian, at: eSlot, in: &buf)
        }

        // GPS IFD
        var latBytes: [UInt8] = []
        latBytes.append(contentsOf: makeRational(35, 1, littleEndian: littleEndian))
        latBytes.append(contentsOf: makeRational(40, 1, littleEndian: littleEndian))
        latBytes.append(contentsOf: makeRational(5232, 100, littleEndian: littleEndian))
        var lonBytes: [UInt8] = []
        lonBytes.append(contentsOf: makeRational(139, 1, littleEndian: littleEndian))
        lonBytes.append(contentsOf: makeRational(46, 1, littleEndian: littleEndian))
        lonBytes.append(contentsOf: makeRational(156, 100, littleEndian: littleEndian))
        let gpsEntries: [TIFFTestEntry] = [
            TIFFTestEntry(tag: 0x0001, type: 2, count: 2, data: Array("N\0".utf8)),
            TIFFTestEntry(tag: 0x0002, type: 5, count: 3, data: latBytes),
            TIFFTestEntry(tag: 0x0003, type: 2, count: 2, data: Array("E\0".utf8)),
            TIFFTestEntry(tag: 0x0004, type: 5, count: 3, data: lonBytes),
        ]
        let gpsOff = appendIFD(gpsEntries, nextIFDOffset: 0, littleEndian: littleEndian, into: &buf)
        setU32(UInt32(gpsOff), littleEndian: littleEndian, at: gpsOffsetPlaceholderIndex, in: &buf)

        // Minimal IFD1 sentinel entry to verify IFD1 pointer preservation when IFD0 is relocated.
        if includeIFD1Thumbnail {
            let ifd1Entries: [TIFFTestEntry] = [
                TIFFTestEntry(tag: 0x0103, type: 3, count: 1, data: makeShortBytes(6, littleEndian: littleEndian)),
            ]
            let ifd1Off = appendIFD(ifd1Entries, nextIFDOffset: 0, littleEndian: littleEndian, into: &buf)
            setU32(UInt32(ifd1Off), littleEndian: littleEndian, at: ifd1OffsetPlaceholderIndex, in: &buf)
        }

        return Data(buf)
    }

    private func makePlainJPEGWithoutMetadata(width: Int = 64, height: Int = 48) -> Data {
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
        context.setFillColor(red: 0.3, green: 0.7, blue: 0.4, alpha: 1.0)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        let cgImage = context.makeImage()!

        let out = NSMutableData()
        let dest = CGImageDestinationCreateWithData(out, UTType.jpeg.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(dest, cgImage, nil)
        XCTAssertTrue(CGImageDestinationFinalize(dest))
        return out as Data
    }

    private func stripAPP1AndAPP2AndAPP13(from jpegData: Data) -> Data {
        let bytes = [UInt8](jpegData)
        var out = Data([0xFF, 0xD8])
        var i = 2
        while i + 4 <= bytes.count && bytes[i] == 0xFF {
            let marker = bytes[i + 1]
            if marker == 0xDA {
                out.append(contentsOf: bytes[i...])
                break
            }
            let segLen = (Int(bytes[i + 2]) << 8) | Int(bytes[i + 3])
            let segEnd = i + 2 + segLen
            if marker != 0xE1 && marker != 0xE2 && marker != 0xED {
                out.append(contentsOf: bytes[i..<segEnd])
            }
            i = segEnd
        }
        return out
    }

    private func makeJPEGSegment(marker: UInt8, payload: Data) -> Data {
        let segLen = UInt16(payload.count + 2)
        var out = Data([0xFF, marker, UInt8(segLen >> 8), UInt8(segLen & 0xFF)])
        out.append(payload)
        return out
    }

    private func makeIPTCSegment(objectName: String = "Model X Shot", caption: String = "GenericVendor sample") -> Data {
        var iptc = Data([0x1C, 0x01, 0x5A, 0x00, 0x03, 0x1B, 0x25, 0x47]) // UTF-8 coding
        let nameBytes = Data(objectName.utf8)
        iptc.append(contentsOf: [0x1C, 0x02, 0x05, UInt8(nameBytes.count >> 8), UInt8(nameBytes.count & 0xFF)])
        iptc.append(nameBytes)
        let capBytes = Data(caption.utf8)
        iptc.append(contentsOf: [0x1C, 0x02, 0x78, UInt8(capBytes.count >> 8), UInt8(capBytes.count & 0xFF)])
        iptc.append(capBytes)

        var payload = Data("Photoshop 3.0\0".utf8)
        payload.append(contentsOf: "8BIM".utf8)
        payload.append(contentsOf: [0x04, 0x04, 0x00, 0x00]) // resource ID 0x0404 + empty pascal name
        var sizeBE = UInt32(iptc.count).bigEndian
        withUnsafeBytes(of: &sizeBE) { payload.append(contentsOf: $0) }
        payload.append(iptc)
        if iptc.count % 2 != 0 { payload.append(0) }
        return makeJPEGSegment(marker: 0xED, payload: payload)
    }

    private func makeMPFSegment() -> Data {
        // Minimal APP2 MPF segment marker payload so byte-for-byte preservation can be asserted.
        var payload = Data("MPF\0".utf8)
        payload.append(contentsOf: [0x4D, 0x4D, 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08])
        payload.append(contentsOf: [0x00, 0x01, 0xB0, 0x00, 0x00, 0x07, 0x00, 0x00, 0x00, 0x04])
        payload.append(contentsOf: Array("0100".utf8))
        payload.append(contentsOf: [0x00, 0x00, 0x00, 0x00])
        return makeJPEGSegment(marker: 0xE2, payload: payload)
    }

    private func injectJPEGSegmentsAfterSOI(jpegData: Data, segments: [Data]) -> Data {
        var out = Data(jpegData[0..<2])
        for seg in segments {
            out.append(seg)
        }
        out.append(jpegData[2...])
        return out
    }

    private func extractJPEGSegmentPayloads(from jpegData: Data, marker targetMarker: UInt8) -> [Data] {
        let bytes = [UInt8](jpegData)
        var result: [Data] = []
        var i = 2
        while i + 4 <= bytes.count && bytes[i] == 0xFF {
            let marker = bytes[i + 1]
            if marker == 0xDA || marker == 0xD9 { break }
            let segLen = (Int(bytes[i + 2]) << 8) | Int(bytes[i + 3])
            let segEnd = i + 2 + segLen
            guard segLen >= 2, segEnd <= bytes.count else { break }
            if marker == targetMarker {
                result.append(Data(bytes[(i + 4)..<segEnd]))
            }
            i = segEnd
        }
        return result
    }

    private func extractFirstExifIFD1Offset(from jpegData: Data) -> (littleEndian: Bool, ifd1Offset: UInt32)? {
        for payload in extractJPEGSegmentPayloads(from: jpegData, marker: 0xE1) {
            let prefix = Array("Exif\0\0".utf8)
            guard payload.count >= prefix.count + 8, Array(payload.prefix(prefix.count)) == prefix else {
                continue
            }
            let tiff = Array(payload.dropFirst(prefix.count))
            let littleEndian: Bool
            if tiff[0] == 0x49 && tiff[1] == 0x49 {
                littleEndian = true
            } else if tiff[0] == 0x4D && tiff[1] == 0x4D {
                littleEndian = false
            } else {
                return nil
            }
            let ifd0Offset = Int(readU32(tiff, at: 4, littleEndian: littleEndian))
            guard ifd0Offset + 2 <= tiff.count else { return nil }
            let count = Int(readU16(tiff, at: ifd0Offset, littleEndian: littleEndian))
            let nextOffPos = ifd0Offset + 2 + count * 12
            guard nextOffPos + 4 <= tiff.count else { return nil }
            return (littleEndian, readU32(tiff, at: nextOffPos, littleEndian: littleEndian))
        }
        return nil
    }

    func testVendorJPEGEXIFPatchVariantsPreserveMetadataMPFAndScanBytes() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let mp4URL = dir.appendingPathComponent("clip.mp4")
        try await makeTestMP4(to: mp4URL)
        let baseCleanJPEG = stripAPP1AndAPP2AndAPP13(from: makePlainJPEGWithoutMetadata())
        let iptcSeg = makeIPTCSegment()
        let mpfSeg = makeMPFSegment()
        let expectedMPFPayload = extractJPEGSegmentPayloads(from: Data([0xFF, 0xD8]) + mpfSeg + Data([0xFF, 0xDA, 0x00, 0x02]), marker: 0xE2).first!

        struct Case {
            let name: String
            let littleEndian: Bool
            let hasExifSegment: Bool
            let includeExifIFD: Bool
            let existingMakerNote: [UInt8]?
            let assetID: String
            let expectSameSize: Bool
            let expectVendorMetadata: Bool
        }

        let cases: [Case] = [
            Case(
                name: "le_large_vendor_makernote_inplace",
                littleEndian: true,
                hasExifSegment: true,
                includeExifIFD: true,
                existingMakerNote: Array("GenericVendorMakerNote".utf8) + Array(repeating: 0x42, count: 140),
                assetID: "12345678-1234-4234-8234-1234567890AB",
                expectSameSize: true,
                expectVendorMetadata: true
            ),
            Case(
                name: "be_short_vendor_makernote_append",
                littleEndian: false,
                hasExifSegment: true,
                includeExifIFD: true,
                existingMakerNote: Array("GV\0\u{01}SHORT_MN_12".utf8),
                assetID: "SHORT-ID-9",
                expectSameSize: false,
                expectVendorMetadata: true
            ),
            Case(
                name: "le_inline_vendor_makernote_append",
                littleEndian: true,
                hasExifSegment: true,
                includeExifIFD: true,
                existingMakerNote: [0x01, 0x02, 0x03],
                assetID: "INLINE-MN-ID",
                expectSameSize: false,
                expectVendorMetadata: true
            ),
            Case(
                name: "le_exif_ifd_without_makernote",
                littleEndian: true,
                hasExifSegment: true,
                includeExifIFD: true,
                existingMakerNote: nil,
                assetID: "CUSTOM-NON-UUID-ID-VALUE-12345",
                expectSameSize: false,
                expectVendorMetadata: true
            ),
            Case(
                name: "be_exif_without_exif_ifd_preserves_ifd1",
                littleEndian: false,
                hasExifSegment: true,
                includeExifIFD: false,
                existingMakerNote: nil,
                assetID: "PHONE-X-LIVE-ID-77",
                expectSameSize: false,
                expectVendorMetadata: true
            ),
            Case(
                name: "jpeg_without_exif_segment",
                littleEndian: false,
                hasExifSegment: false,
                includeExifIFD: false,
                existingMakerNote: nil,
                assetID: "NO-EXIF-CUSTOM-ID",
                expectSameSize: false,
                expectVendorMetadata: false
            ),
        ]

        for tc in cases {
            var segments: [Data] = [iptcSeg, mpfSeg]
            var origIFD1Offset: UInt32?
            if tc.hasExifSegment {
                let tiff = makeVendorEXIFFieldTIFF(
                    littleEndian: tc.littleEndian,
                    includeExifIFD: tc.includeExifIFD,
                    existingMakerNote: tc.existingMakerNote,
                    includeIFD1Thumbnail: true
                )
                var exifPayload = Data("Exif\0\0".utf8)
                exifPayload.append(tiff)
                segments.insert(makeJPEGSegment(marker: 0xE1, payload: exifPayload), at: 0)
            }
            let srcJPEG = injectJPEGSegmentsAfterSOI(jpegData: baseCleanJPEG, segments: segments)
            if tc.hasExifSegment {
                origIFD1Offset = extractFirstExifIFD1Offset(from: srcJPEG)?.ifd1Offset
                XCTAssertNotNil(origIFD1Offset)
                XCTAssertGreaterThan(origIFD1Offset ?? 0, 0)
            }

            let srcURL = dir.appendingPathComponent("\(tc.name).jpg")
            try srcJPEG.write(to: srcURL)
            let workDir = dir.appendingPathComponent("work-\(tc.name)", isDirectory: true)
            let assembled = try await LivePhotoAssembler.assemble(
                photoURL: srcURL,
                videoURL: mp4URL,
                workingDirectory: workDir,
                assetIdentifier: tc.assetID
            )

            let outJPEG = try Data(contentsOf: assembled.photoURL)
            XCTAssertEqual(
                jpegScanPayload(srcJPEG),
                jpegScanPayload(outJPEG),
                "Scan payload must remain byte-for-byte identical for \(tc.name)"
            )
            XCTAssertEqual(
                extractJPEGSegmentPayloads(from: outJPEG, marker: 0xE2).first,
                expectedMPFPayload,
                "APP2 MPF payload must remain byte-for-byte identical for \(tc.name)"
            )
            if tc.expectSameSize {
                XCTAssertEqual(outJPEG.count, srcJPEG.count, "In-place MakerNote overwrite must keep file size unchanged for \(tc.name)")
            }

            let imgSource = try XCTUnwrap(CGImageSourceCreateWithURL(assembled.photoURL as CFURL, nil))
            let props = try XCTUnwrap(CGImageSourceCopyPropertiesAtIndex(imgSource, 0, nil) as? [CFString: Any])
            let makerApple = props[kCGImagePropertyMakerAppleDictionary] as? [String: Any]
            XCTAssertEqual(makerApple?["17"] as? String, tc.assetID, "MakerApple[17] mismatch for \(tc.name)")

            if tc.expectVendorMetadata {
                let tiff = try XCTUnwrap(props[kCGImagePropertyTIFFDictionary] as? [CFString: Any], "TIFF missing for \(tc.name)")
                XCTAssertEqual(tiff[kCGImagePropertyTIFFMake] as? String, "GenericVendor", "Make mismatch for \(tc.name)")
                XCTAssertEqual(tiff[kCGImagePropertyTIFFModel] as? String, "Model X", "Model mismatch for \(tc.name)")
                XCTAssertEqual(props[kCGImagePropertyOrientation] as? Int, 6, "Orientation mismatch for \(tc.name)")

                let gps = try XCTUnwrap(props[kCGImagePropertyGPSDictionary] as? [CFString: Any], "GPS missing for \(tc.name)")
                XCTAssertEqual(gps[kCGImagePropertyGPSLatitude] as? Double ?? 0, 35.6812, accuracy: 0.01)

                if tc.includeExifIFD {
                    let exif = try XCTUnwrap(props[kCGImagePropertyExifDictionary] as? [CFString: Any], "Exif missing for \(tc.name)")
                    XCTAssertEqual(exif[kCGImagePropertyExifDateTimeOriginal] as? String, "2026:01:02 15:04:05")
                }

                let iptc = try XCTUnwrap(props[kCGImagePropertyIPTCDictionary] as? [CFString: Any], "IPTC missing for \(tc.name)")
                XCTAssertEqual(iptc[kCGImagePropertyIPTCObjectName] as? String, "Model X Shot", "IPTC ObjectName missing for \(tc.name)")
                XCTAssertEqual(iptc[kCGImagePropertyIPTCCaptionAbstract] as? String, "GenericVendor sample", "IPTC Caption missing for \(tc.name)")

                let outIFD1Offset = extractFirstExifIFD1Offset(from: outJPEG)?.ifd1Offset
                XCTAssertEqual(outIFD1Offset, origIFD1Offset, "IFD1 thumbnail pointer must be preserved for \(tc.name)")
            }
        }
    }

    func testVendorJPEGMotionPhotoMicroVideoAndV1AndPairPreserveMakerApple17() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let mp4URL = dir.appendingPathComponent("clip.mp4")
        try await makeTestMP4(to: mp4URL)
        let mp4Data = try Data(contentsOf: mp4URL)

        let baseCleanJPEG = stripAPP1AndAPP2AndAPP13(from: makePlainJPEGWithoutMetadata())
        let vendorTIFF = makeVendorEXIFFieldTIFF(
            littleEndian: true,
            includeExifIFD: true,
            existingMakerNote: Array("GenericVendorMN_".utf8) + Array(repeating: 0x33, count: 96),
            includeIFD1Thumbnail: true
        )
        var exifPayload = Data("Exif\0\0".utf8)
        exifPayload.append(vendorTIFF)
        let vendorJPEG = injectJPEGSegmentsAfterSOI(
            jpegData: baseCleanJPEG,
            segments: [
                makeJPEGSegment(marker: 0xE1, payload: exifPayload),
                makeIPTCSegment(),
                makeMPFSegment(),
            ]
        )

        // 1. MicroVideo
        let microXMP = """
        <x:xmpmeta xmlns:x="adobe:ns:meta/">
          <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
              GCamera:MicroVideo="1"
              GCamera:MicroVideoOffset="\(mp4Data.count)"
              GCamera:MicroVideoPresentationTimestampUs="20000"/>
          </rdf:RDF>
        </x:xmpmeta>
        """
        var microBytes = injectJPEGXMP(jpegData: vendorJPEG, xmpXML: microXMP)
        microBytes.append(mp4Data)
        let microURL = dir.appendingPathComponent("vendor_micro.jpg")
        try microBytes.write(to: microURL)

        let microWork = dir.appendingPathComponent("work-vendor-micro", isDirectory: true)
        let microExtracted = try XCTUnwrap(try MotionPhotoParser.parseAndExtract(fileURL: microURL, workingDirectory: microWork))
        let microAssembled = try await LivePhotoAssembler.assemble(
            photoURL: microExtracted.primaryURL,
            videoURL: microExtracted.videoURL,
            workingDirectory: microWork,
            presentationTimestampUs: microExtracted.layout.presentationTimestampUs,
            assetIdentifier: "GV-MICRO-123"
        )
        XCTAssertEqual(jpegScanPayload(try Data(contentsOf: microExtracted.primaryURL)), jpegScanPayload(try Data(contentsOf: microAssembled.photoURL)))
        let microProps = try XCTUnwrap(CGImageSourceCopyPropertiesAtIndex(CGImageSourceCreateWithURL(microAssembled.photoURL as CFURL, nil)!, 0, nil) as? [CFString: Any])
        XCTAssertEqual((microProps[kCGImagePropertyMakerAppleDictionary] as? [String: Any])?["17"] as? String, "GV-MICRO-123")
        XCTAssertEqual((microProps[kCGImagePropertyTIFFDictionary] as? [CFString: Any])?[kCGImagePropertyTIFFMake] as? String, "GenericVendor")

        // 2. MotionPhoto v1
        let v1XMP = """
        <x:xmpmeta xmlns:x="adobe:ns:meta/">
          <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
              xmlns:Container="http://ns.google.com/photos/1.0/container/"
              xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
              GCamera:MotionPhoto="1"
              GCamera:MotionPhotoVersion="1">
              <Container:Directory>
                <rdf:Seq>
                  <rdf:li rdf:parseType="Resource">
                    <Container:Item Item:Semantic="Primary" Item:Mime="image/jpeg"/>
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
        var v1Bytes = injectJPEGXMP(jpegData: vendorJPEG, xmpXML: v1XMP)
        v1Bytes.append(mp4Data)
        let v1URL = dir.appendingPathComponent("vendor_v1.jpg")
        try v1Bytes.write(to: v1URL)

        let v1Work = dir.appendingPathComponent("work-vendor-v1", isDirectory: true)
        let v1Extracted = try XCTUnwrap(try MotionPhotoParser.parseAndExtract(fileURL: v1URL, workingDirectory: v1Work))
        let v1Assembled = try await LivePhotoAssembler.assemble(
            photoURL: v1Extracted.primaryURL,
            videoURL: v1Extracted.videoURL,
            workingDirectory: v1Work,
            assetIdentifier: "GV-V1-456"
        )
        XCTAssertEqual(jpegScanPayload(try Data(contentsOf: v1Extracted.primaryURL)), jpegScanPayload(try Data(contentsOf: v1Assembled.photoURL)))
        let v1Props = try XCTUnwrap(CGImageSourceCopyPropertiesAtIndex(CGImageSourceCreateWithURL(v1Assembled.photoURL as CFURL, nil)!, 0, nil) as? [CFString: Any])
        XCTAssertEqual((v1Props[kCGImagePropertyMakerAppleDictionary] as? [String: Any])?["17"] as? String, "GV-V1-456")
        XCTAssertEqual((v1Props[kCGImagePropertyTIFFDictionary] as? [CFString: Any])?[kCGImagePropertyTIFFModel] as? String, "Model X")

        // 3. Live Photo Pair
        let pairPhotoURL = dir.appendingPathComponent("PhoneX_01.jpg")
        try vendorJPEG.write(to: pairPhotoURL)
        let pairWork = dir.appendingPathComponent("work-vendor-pair", isDirectory: true)
        let pairPlan = try await MediaImportPlanner.prepare(
            req: IngestRequest(
                mediaType: .mediaTypeLivePhotoPair,
                filename: "PhoneX_01.jpg",
                primaryTempPath: pairPhotoURL.path,
                companionFilename: "PhoneX_01.mp4",
                companionTempPath: mp4URL.path,
                takenAt: Date(),
                gps: nil,
                strippedStatic: false
            ),
            workingDirectory: pairWork
        )
        XCTAssertFalse(pairPlan.degradedStatic)
        guard case .livePhoto(let outPhoto, _, _, let outMov, _, _) = pairPlan.kind else {
            return XCTFail("Expected .livePhoto plan for vendor JPEG pair")
        }
        let pairID = outPhoto.deletingPathExtension().lastPathComponent.replacingOccurrences(of: "live-", with: "")
        let pairProps = try XCTUnwrap(CGImageSourceCopyPropertiesAtIndex(CGImageSourceCreateWithURL(outPhoto as CFURL, nil)!, 0, nil) as? [CFString: Any])
        XCTAssertEqual((pairProps[kCGImagePropertyMakerAppleDictionary] as? [String: Any])?["17"] as? String, pairID)
        XCTAssertEqual((pairProps[kCGImagePropertyTIFFDictionary] as? [CFString: Any])?[kCGImagePropertyTIFFMake] as? String, "GenericVendor")
        XCTAssertEqual(jpegScanPayload(vendorJPEG), jpegScanPayload(try Data(contentsOf: outPhoto)))
        let movAsset = AVURLAsset(url: outMov)
        let movMeta = try await movAsset.load(.metadata)
        let movIDItem = try XCTUnwrap(movMeta.first { ($0.key as? String) == LivePhotoAssembler.contentIdentifierKey })
        let movID = try await movIDItem.load(.stringValue)
        XCTAssertEqual(movID, pairID)
    }

    func testVendorHEICPreservesMetadataAndMakerApple17() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let heicURL = dir.appendingPathComponent("vendor.heic")
        let mp4URL = dir.appendingPathComponent("clip.mp4")
        try await makeTestMP4(to: mp4URL)

        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB)!
        let context = CGContext(
            data: nil,
            width: 64,
            height: 48,
            bitsPerComponent: 8,
            bytesPerRow: 64 * 4,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        )!
        context.setFillColor(red: 0.8, green: 0.3, blue: 0.2, alpha: 1.0)
        context.fill(CGRect(x: 0, y: 0, width: 64, height: 48))
        let cgImage = context.makeImage()!

        let destination = CGImageDestinationCreateWithURL(heicURL as CFURL, UTType.heic.identifier as CFString, 1, nil)!
        let props: [CFString: Any] = [
            kCGImagePropertyOrientation: 6,
            kCGImagePropertyTIFFDictionary: [
                kCGImagePropertyTIFFMake: "GenericVendor",
                kCGImagePropertyTIFFModel: "Phone X",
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
        XCTAssertTrue(CGImageDestinationFinalize(destination))

        let workDir = dir.appendingPathComponent("work-vendor-heic", isDirectory: true)
        let heicID = "12345678-1234-4234-8234-HEICVENDOR01"
        let assembled = try await LivePhotoAssembler.assemble(
            photoURL: heicURL,
            videoURL: mp4URL,
            workingDirectory: workDir,
            assetIdentifier: heicID
        )
        let outProps = try XCTUnwrap(CGImageSourceCopyPropertiesAtIndex(CGImageSourceCreateWithURL(assembled.photoURL as CFURL, nil)!, 0, nil) as? [CFString: Any])
        XCTAssertEqual((outProps[kCGImagePropertyMakerAppleDictionary] as? [String: Any])?["17"] as? String, heicID)
        let tiff = try XCTUnwrap(outProps[kCGImagePropertyTIFFDictionary] as? [CFString: Any])
        XCTAssertEqual(tiff[kCGImagePropertyTIFFMake] as? String, "GenericVendor")
        XCTAssertEqual(tiff[kCGImagePropertyTIFFModel] as? String, "Phone X")
        XCTAssertEqual(outProps[kCGImagePropertyOrientation] as? Int, 6)
        XCTAssertNotNil(outProps[kCGImagePropertyGPSDictionary])
        XCTAssertEqual((outProps[kCGImagePropertyExifDictionary] as? [CFString: Any])?[kCGImagePropertyExifDateTimeOriginal] as? String, "2026:01:02 15:04:05")
    }

    // MARK: - F-02 Post-Write Hard Verification & Cleanup Tests

    func testAssembleVerificationFailureThrowsAndCleansOutputs() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let jpegURL = dir.appendingPathComponent("src.jpg")
        let mp4URL = dir.appendingPathComponent("src.mp4")
        try makeTestImage(uti: .jpeg, to: jpegURL)
        try await makeTestMP4(to: mp4URL)

        let workDir = dir.appendingPathComponent("work-verify-fail", isDirectory: true)
        let testID = "VERIFY-FAIL-ID-01"
        let expectedPhoto = workDir.appendingPathComponent("live-\(testID).jpeg")
        let expectedPhotoJPG = workDir.appendingPathComponent("live-\(testID).jpg")
        let expectedMov = workDir.appendingPathComponent("live-\(testID).mov")

        do {
            _ = try await LivePhotoAssembler.assemble(
                photoURL: jpegURL,
                videoURL: mp4URL,
                workingDirectory: workDir,
                assetIdentifier: testID,
                postAssembleVerifier: { _, _, _ in
                    throw LivePhotoAssemblerError.imageVerificationFailed("simulated MakerApple[17] mismatch")
                }
            )
            XCTFail("Expected LivePhotoAssemblerError.imageVerificationFailed")
        } catch let error as LivePhotoAssemblerError {
            guard case .imageVerificationFailed(let detail) = error else {
                return XCTFail("Unexpected error: \(error)")
            }
            XCTAssertTrue(detail.contains("MakerApple"))
        }

        XCTAssertFalse(FileManager.default.fileExists(atPath: expectedPhoto.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: expectedPhotoJPG.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: expectedMov.path))
        let leftovers = (try? FileManager.default.contentsOfDirectory(atPath: workDir.path)) ?? []
        XCTAssertTrue(leftovers.isEmpty, "Temporary output files must be deleted on verification failure, got \(leftovers)")
    }

    func testVerifyAssembledLivePhotoRejectsMismatchedPhotoAndMovie() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let jpegURL = dir.appendingPathComponent("src.jpg")
        let mp4URL = dir.appendingPathComponent("src.mp4")
        try makeTestImage(uti: .jpeg, to: jpegURL)
        try await makeTestMP4(to: mp4URL)

        let workDir = dir.appendingPathComponent("work-verify-good", isDirectory: true)
        let assembled = try await LivePhotoAssembler.assemble(
            photoURL: jpegURL,
            videoURL: mp4URL,
            workingDirectory: workDir,
            assetIdentifier: "GOOD-ID-42"
        )

        // 1. Mismatched image MakerApple["17"] (including plain image without MakerNote)
        do {
            try await LivePhotoAssembler.verifyAssembledLivePhoto(
                photoURL: jpegURL,
                videoURL: assembled.videoURL,
                assetIdentifier: "GOOD-ID-42"
            )
            XCTFail("Expected image verification failure for image without MakerApple[17]")
        } catch let error as LivePhotoAssemblerError {
            guard case .imageVerificationFailed = error else {
                return XCTFail("Expected imageVerificationFailed, got \(error)")
            }
        }

        // 2. Mismatched asset identifier against assembled photo
        do {
            try await LivePhotoAssembler.verifyAssembledLivePhoto(
                photoURL: assembled.photoURL,
                videoURL: assembled.videoURL,
                assetIdentifier: "DIFFERENT-ID"
            )
            XCTFail("Expected image verification failure for mismatched ID")
        } catch let error as LivePhotoAssemblerError {
            guard case .imageVerificationFailed(let detail) = error else {
                return XCTFail("Expected imageVerificationFailed, got \(error)")
            }
            XCTAssertTrue(detail.contains("GOOD-ID-42"))
        }

        // 3. Movie missing content.identifier & still-image-time
        do {
            try await LivePhotoAssembler.verifyAssembledLivePhoto(
                photoURL: assembled.photoURL,
                videoURL: mp4URL,
                assetIdentifier: "GOOD-ID-42"
            )
            XCTFail("Expected movie verification failure for raw MP4")
        } catch let error as LivePhotoAssemblerError {
            guard case .movieVerificationFailed = error else {
                return XCTFail("Expected movieVerificationFailed, got \(error)")
            }
        }
    }

    func testJPEGMakerNoteBinaryLayoutAndInPlaceFallback() throws {
        // Short ID (<= 4 bytes including NUL) is inlined at offset 24..27.
        let inlineMN = LivePhotoAssembler.buildAppleMakerNote(assetIdentifier: "AB")
        XCTAssertEqual(Array(inlineMN[0..<10]), Array("Apple iOS\0".utf8))
        XCTAssertEqual(Array(inlineMN[10..<12]), [0x00, 0x01])
        XCTAssertEqual(Array(inlineMN[12..<14]), [0x4D, 0x4D])
        XCTAssertEqual(Array(inlineMN[14..<16]), [0x00, 0x01])
        XCTAssertEqual(Array(inlineMN[16..<18]), [0x00, 0x11])
        XCTAssertEqual(Array(inlineMN[18..<20]), [0x00, 0x02])
        XCTAssertEqual(Array(inlineMN[20..<24]), [0x00, 0x00, 0x00, 0x03]) // "AB\0"
        XCTAssertEqual(Array(inlineMN[24..<28]), [0x41, 0x42, 0x00, 0x00])
        XCTAssertEqual(Array(inlineMN[28..<32]), [0x00, 0x00, 0x00, 0x00])
        XCTAssertEqual(inlineMN.count, 32)

        // Longer ID (> 4 bytes including NUL) uses offset 0x20 relative to "Apple iOS\0".
        let longID = "MODEL-X-123"
        let longMN = LivePhotoAssembler.buildAppleMakerNote(assetIdentifier: longID)
        let expectedLen = longID.utf8.count + 1
        XCTAssertEqual(Array(longMN[20..<24]), [0x00, 0x00, 0x00, UInt8(expectedLen)])
        XCTAssertEqual(Array(longMN[24..<28]), [0x00, 0x00, 0x00, 0x20])
        XCTAssertEqual(Array(longMN[32...]), Array((longID + "\0").utf8))
    }

    // MARK: - F-03 Two-Stage degradeReason Tests

    func testDegradeReasonCapturedAcrossPlannerCommitterAndImporter() async throws {
        let dir = try makeTempDir()
        defer { try? FileManager.default.removeItem(at: dir) }

        let jpegURL = dir.appendingPathComponent("plain.jpg")
        try makeTestImage(uti: .jpeg, to: jpegURL)

        // 1. motion_photo_parse stage preserves concrete parser reason (missing_xmp).
        let parsePlan = try await MediaImportPlanner.prepare(
            req: IngestRequest(
                mediaType: .mediaTypeMotionPhoto,
                filename: "plain.jpg",
                primaryTempPath: jpegURL.path,
                companionFilename: "",
                companionTempPath: "",
                takenAt: Date(),
                gps: nil,
                strippedStatic: false
            ),
            workingDirectory: dir.appendingPathComponent("work-parse-reason", isDirectory: true)
        )
        XCTAssertTrue(parsePlan.degradedStatic)
        let parseReason = try XCTUnwrap(parsePlan.degradeReason)
        XCTAssertTrue(parseReason.contains("[motion_photo_parse]"), "Got: \(parseReason)")
        XCTAssertTrue(parseReason.contains("missing_xmp"), "Parser reason must be forwarded, got: \(parseReason)")

        // 2. stripped_static == true must NOT record degradeReason.
        let strippedPlan = try await MediaImportPlanner.prepare(
            req: IngestRequest(
                mediaType: .mediaTypeMotionPhoto,
                filename: "stripped.jpg",
                primaryTempPath: jpegURL.path,
                companionFilename: "",
                companionTempPath: "",
                takenAt: Date(),
                gps: nil,
                strippedStatic: true
            ),
            workingDirectory: dir.appendingPathComponent("work-stripped-reason", isDirectory: true)
        )
        XCTAssertFalse(strippedPlan.degradedStatic)
        XCTAssertNil(strippedPlan.degradeReason)

        // 3. assemble_live_photo stage (live_photo_pair with corrupt video).
        let badVideoURL = dir.appendingPathComponent("corrupt.mp4")
        try Data("not a valid movie".utf8).write(to: badVideoURL)
        let pairPlan = try await MediaImportPlanner.prepare(
            req: IngestRequest(
                mediaType: .mediaTypeLivePhotoPair,
                filename: "plain.jpg",
                primaryTempPath: jpegURL.path,
                companionFilename: "corrupt.mp4",
                companionTempPath: badVideoURL.path,
                takenAt: Date(),
                gps: nil,
                strippedStatic: false
            ),
            workingDirectory: dir.appendingPathComponent("work-assemble-reason", isDirectory: true)
        )
        XCTAssertTrue(pairPlan.degradedStatic)
        let assembleReason = try XCTUnwrap(pairPlan.degradeReason)
        XCTAssertTrue(assembleReason.contains("[assemble_live_photo]"), "Got: \(assembleReason)")

        // 4. perform_changes stage (PhotoKit createAsset fails on live photo, fallback static succeeds).
        let movURL = dir.appendingPathComponent("live.mov")
        try Data("mov".utf8).write(to: movURL)
        let mockCommitFail = MockPhotoLibraryClient(createBehavior: { attempt, _ in
            if attempt == 1 {
                throw NSError(domain: "PHPhotosErrorDomain", code: 3301, userInfo: [
                    NSLocalizedDescriptionKey: "Live photo rejected by Photos",
                ])
            }
            return "LOCAL-ID-DEGRADED"
        })
        let committer = PhotoKitCommitter(albumTitle: PhotoKitImporter.albumTitle, client: mockCommitFail)
        let livePlan = MediaImportPlanner.ImportPlan(
            kind: .livePhoto(
                photoURL: jpegURL,
                photoFilename: "live.jpg",
                photoUTI: UTType.jpeg.identifier,
                videoURL: movURL,
                videoFilename: "live.mov",
                videoUTI: UTType.quickTimeMovie.identifier
            ),
            degradedStatic: false,
            fallbackStaticPhoto: MediaImportPlanner.StagedInput(
                url: jpegURL,
                originalFilename: "live.jpg",
                uniformTypeIdentifier: UTType.jpeg.identifier
            )
        )
        let req = IngestRequest(
            mediaType: .mediaTypeLivePhotoPair,
            filename: "live.jpg",
            primaryTempPath: jpegURL.path,
            companionFilename: "live.mov",
            companionTempPath: movURL.path,
            takenAt: Date(),
            gps: nil,
            strippedStatic: false
        )
        let commitResult = try await committer.commit(plan: livePlan, req: req)
        XCTAssertTrue(commitResult.degradedStatic)
        let commitReason = try XCTUnwrap(commitResult.degradeReason)
        XCTAssertTrue(commitReason.contains("[perform_changes]"), "Got: \(commitReason)")
        XCTAssertTrue(commitReason.contains("Live photo rejected by Photos"), "Got: \(commitReason)")

        // 5. Committer forwards prepare-stage degradeReason verbatim.
        let mockOK = MockPhotoLibraryClient(createBehavior: { _, _ in "LOCAL-ID-PLAN-DEGRADED" })
        let passThroughCommitter = PhotoKitCommitter(albumTitle: PhotoKitImporter.albumTitle, client: mockOK)
        let passResult = try await passThroughCommitter.commit(
            plan: parsePlan,
            req: IngestRequest(
                mediaType: .mediaTypeMotionPhoto,
                filename: "plain.jpg",
                primaryTempPath: jpegURL.path,
                companionFilename: "",
                companionTempPath: "",
                takenAt: Date(),
                gps: nil,
                strippedStatic: false
            )
        )
        XCTAssertTrue(passResult.degradedStatic)
        XCTAssertEqual(passResult.degradeReason, parseReason)

        // 6. Importer end-to-end returns IngestResponse.degradeReason.
        let importer = PhotoKitImporter(client: mockOK)
        let degradedResp = try await importer.ingest(req: IngestRequest(
            mediaType: .mediaTypeMotionPhoto,
            filename: "plain.jpg",
            primaryTempPath: jpegURL.path,
            companionFilename: "",
            companionTempPath: "",
            takenAt: Date(),
            gps: nil,
            strippedStatic: false
        ))
        XCTAssertTrue(degradedResp.degradedStatic)
        XCTAssertTrue(degradedResp.degradeReason.contains("[motion_photo_parse]"))
        XCTAssertTrue(degradedResp.degradeReason.contains("missing_xmp"))

        let cleanResp = try await importer.ingest(req: IngestRequest(
            mediaType: .mediaTypePhoto,
            filename: "plain.jpg",
            primaryTempPath: jpegURL.path,
            companionFilename: "",
            companionTempPath: "",
            takenAt: Date(),
            gps: nil,
            strippedStatic: false
        ))
        XCTAssertFalse(cleanResp.degradedStatic)
        XCTAssertEqual(cleanResp.degradeReason, "")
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
