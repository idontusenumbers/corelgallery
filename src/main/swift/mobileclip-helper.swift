// The Neural Engine path for visual keywords (gallery.vision.MobileClip): runs one of Apple's MobileCLIP Core ML
// models for the Java app, which cannot call Core ML itself.  Built by Gradle on macOS (see build.gradle.kts); the
// models are downloaded by the app at runtime, never bundled.
//
// Usage: mobileclip-helper <model.mlpackage> [ane|gpu]
//   Compiles the package once (kept beside it as <name>.mlmodelc) and loads it for the Neural Engine (ane, the
//   default) or the GPU, with the CPU for what those cannot run.
//   Writes a header: int32 kind (1 image, 2 text), int32 size (image side in pixels, or tokens per text).
//   Then answers requests until stdin ends: int32 count, then count inputs (images: size*size*4 bytes BGRA;
//   texts: size int32 token ids), each answered with 512 float32 numbers.  All little-endian.
import CoreML
import CoreVideo
import Foundation

func fail(_ s: String) -> Never { FileHandle.standardError.write((s + "\n").data(using: .utf8)!); exit(1) }

guard (2...3).contains(CommandLine.arguments.count) else { fail("usage: mobileclip-helper <model.mlpackage> [ane|gpu]") }
let package = URL(fileURLWithPath: CommandLine.arguments[1])
let compiled = package.deletingPathExtension().appendingPathExtension("mlmodelc")
do {
    if !FileManager.default.fileExists(atPath: compiled.path) {
        let tmp = try MLModel.compileModel(at: package)
        try? FileManager.default.removeItem(at: compiled)
        try FileManager.default.moveItem(at: tmp, to: compiled)
    }
} catch { fail("cannot compile \(package.path): \(error)") }
let config = MLModelConfiguration()
config.computeUnits = CommandLine.arguments.count == 3 && CommandLine.arguments[2] == "gpu" ? .cpuAndGPU : .cpuAndNeuralEngine
guard let model = try? MLModel(contentsOf: compiled, configuration: config) else { fail("cannot load \(compiled.path)") }
let inputs = model.modelDescription.inputDescriptionsByName
let image = inputs["image"]?.imageConstraint
let kind: Int32 = image != nil ? 1 : 2
let size = Int(image?.pixelsWide ?? 77)

let input = FileHandle.standardInput, output = FileHandle.standardOutput
func readExactly(_ n: Int) -> Data? {
    var d = Data(capacity: n)
    while d.count < n {
        let chunk = input.readData(ofLength: n - d.count)
        if chunk.isEmpty { return nil }
        d.append(chunk)
    }
    return d
}
func int32(_ v: Int32) -> Data { withUnsafeBytes(of: v.littleEndian) { Data($0) } }
output.write(int32(kind) + int32(Int32(size)))

while let head = readExactly(4) {
    let count = Int(head.withUnsafeBytes { $0.loadUnaligned(as: Int32.self) }.littleEndian)
    // one pool per request: the pixel buffers, inputs and results it makes are freed when it is answered
    // (without it they were kept for the whole scan: 13 GB after two minutes)
    let reply: Data? = autoreleasepool {
        var features: [MLFeatureProvider] = []
        for _ in 0..<count {
            do {
                if kind == 1 {
                    guard let px = readExactly(size * size * 4) else { return nil }
                    var buffer: CVPixelBuffer?
                    CVPixelBufferCreate(nil, size, size, kCVPixelFormatType_32BGRA, nil, &buffer)
                    guard let pb = buffer else { fail("cannot make a pixel buffer") }
                    CVPixelBufferLockBaseAddress(pb, [])
                    let row = CVPixelBufferGetBytesPerRow(pb), base = CVPixelBufferGetBaseAddress(pb)!
                    px.withUnsafeBytes { src in
                        for y in 0..<size { memcpy(base + y * row, src.baseAddress! + y * size * 4, size * 4) }
                    }
                    CVPixelBufferUnlockBaseAddress(pb, [])
                    features.append(try MLDictionaryFeatureProvider(dictionary: ["image": MLFeatureValue(pixelBuffer: pb)]))
                } else {
                    guard let ids = readExactly(size * 4) else { return nil }
                    let a = try MLMultiArray(shape: [1, NSNumber(value: size)], dataType: .int32)
                    let dst = a.dataPointer.bindMemory(to: Int32.self, capacity: size)
                    ids.withUnsafeBytes { src in
                        for i in 0..<size { dst[i] = Int32(littleEndian: src.loadUnaligned(fromByteOffset: 4 * i, as: Int32.self)) }
                    }
                    features.append(try MLDictionaryFeatureProvider(dictionary: ["text": a]))
                }
            } catch { fail("bad input: \(error)") }
        }
        guard let results = try? model.predictions(fromBatch: MLArrayBatchProvider(array: features)) else { fail("prediction failed") }
        var out = Data(count: count * 512 * 4)
        out.withUnsafeMutableBytes { dst in
            for i in 0..<results.count {
                let a = results.features(at: i).featureValue(for: "final_emb_1")!.multiArrayValue!
                for j in 0..<512 {   // the result's own type (float32 or float16), read in place
                    let v = a.dataType == .float16 ? Float(a.dataPointer.assumingMemoryBound(to: Float16.self)[j])
                                                   : a.dataPointer.assumingMemoryBound(to: Float.self)[j]
                    dst.storeBytes(of: v.bitPattern.littleEndian, toByteOffset: 4 * (i * 512 + j), as: UInt32.self)
                }
            }
        }
        return out
    }
    guard let data = reply else { exit(0) }
    output.write(data)
}
