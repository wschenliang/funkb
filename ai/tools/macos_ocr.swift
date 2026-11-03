import AppKit
import Foundation
import Vision

let args = CommandLine.arguments
guard args.count == 2 else {
    fputs("usage: macos_ocr <image>\n", stderr)
    exit(2)
}

let url = URL(fileURLWithPath: args[1])
guard let image = NSImage(contentsOf: url) else {
    fputs("cannot read image\n", stderr)
    exit(3)
}
var rect = NSRect(origin: .zero, size: image.size)
guard let cg = image.cgImage(forProposedRect: &rect, context: nil, hints: nil) else {
    fputs("cannot decode image\n", stderr)
    exit(3)
}

let request = VNRecognizeTextRequest()
request.recognitionLevel = .accurate
request.recognitionLanguages = ["zh-Hans", "en-US"]
request.usesLanguageCorrection = true
let handler = VNImageRequestHandler(cgImage: cg, options: [:])
do {
    try handler.perform([request])
} catch {
    fputs("\(error)\n", stderr)
    exit(4)
}

let lines = (request.results ?? [])
    .sorted { $0.boundingBox.origin.y > $1.boundingBox.origin.y }
    .compactMap { $0.topCandidates(1).first?.string }
print(lines.joined(separator: "\n"))
