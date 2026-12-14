import AppKit
import CoreGraphics
import Foundation

let args = CommandLine.arguments
guard args.count >= 3 else {
    fputs("Usage: swift generate_icons.swift <raw-icon-image> <output-icons-dir>\n", stderr)
    exit(1)
}

let rawPath = args[1]
let outDir = URL(fileURLWithPath: args[2], isDirectory: true)
let fm = FileManager.default
try fm.createDirectory(at: outDir, withIntermediateDirectories: true)

guard let rawNSImage = NSImage(contentsOfFile: rawPath),
      let rawCG = rawNSImage.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
    fputs("Failed to load raw image at \(rawPath)\n", stderr)
    exit(1)
}

func makeContext(size: Int) -> CGContext {
    let cs = CGColorSpaceCreateDeviceRGB()
    guard let ctx = CGContext(
        data: nil,
        width: size,
        height: size,
        bitsPerComponent: 8,
        bytesPerRow: 0,
        space: cs,
        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
    ) else {
        fatalError("Could not create CGContext")
    }
    ctx.interpolationQuality = .high
    return ctx
}

func savePNG(_ image: CGImage, to url: URL) throws {
    let rep = NSBitmapImageRep(cgImage: image)
    guard let data = rep.representation(using: .png, properties: [:]) else {
        throw NSError(domain: "IconGen", code: 1)
    }
    try data.write(to: url)
}

func pngData(_ image: CGImage) -> Data {
    let rep = NSBitmapImageRep(cgImage: image)
    return rep.representation(using: .png, properties: [:])!
}

/// Renders a macOS HIG squircle icon (1024x1024 canvas with 824x824 rounded tile, drop shadow & subtle glass rim).
func renderMacOSSquircle(from source: CGImage, canvasSize: Int, includePadding: Bool) -> CGImage {
    let ctx = makeContext(size: canvasSize)
    let s = CGFloat(canvasSize)
    let pad = includePadding ? s * (100.0 / 1024.0) : s * (32.0 / 1024.0)
    let tile = s - pad * 2.0
    let radius = tile * 0.2237
    let rect = CGRect(x: pad, y: pad, width: tile, height: tile)
    let squircle = CGPath(roundedRect: rect, cornerWidth: radius, cornerHeight: radius, transform: nil)

    // Subtle soft drop shadow beneath the tile
    ctx.saveGState()
    ctx.setShadow(
        offset: CGSize(width: 0, height: -s * 0.014),
        blur: s * 0.028,
        color: CGColor(red: 0, green: 0, blue: 0, alpha: 0.45)
    )
    ctx.addPath(squircle)
    ctx.setFillColor(CGColor(red: 0.08, green: 0.085, blue: 0.10, alpha: 1.0))
    ctx.fillPath()
    ctx.restoreGState()

    // Clip to squircle and draw artwork slightly zoomed so mug fills nicely
    ctx.saveGState()
    ctx.addPath(squircle)
    ctx.clip()
    let zoom: CGFloat = 1.08
    let drawW = tile * zoom
    let drawH = tile * zoom
    let drawRect = CGRect(
        x: rect.midX - drawW / 2.0,
        y: rect.midY - drawH / 2.0 - tile * 0.015,
        width: drawW,
        height: drawH
    )
    ctx.draw(source, in: drawRect)
    ctx.restoreGState()

    // Crisp subtle glass rim highlight matching macOS 26 dark icons
    ctx.saveGState()
    ctx.addPath(squircle)
    ctx.setStrokeColor(CGColor(red: 1.0, green: 1.0, blue: 1.0, alpha: 0.16))
    ctx.setLineWidth(max(1.0, s * (2.5 / 1024.0)))
    ctx.strokePath()
    ctx.restoreGState()

    return ctx.makeImage()!
}

func resize(_ image: CGImage, to size: Int) -> CGImage {
    let ctx = makeContext(size: size)
    ctx.draw(image, in: CGRect(x: 0, y: 0, width: size, height: size))
    return ctx.makeImage()!
}

/// Writes a valid multi-resolution Windows ICO file containing PNG frames.
func writeICO(images: [(Int, CGImage)], to url: URL) throws {
    var header = Data()
    func appendU16(_ v: UInt16) {
        var le = v.littleEndian
        header.append(Data(bytes: &le, count: 2))
    }
    func appendU32(_ v: UInt32) {
        var le = v.littleEndian
        header.append(Data(bytes: &le, count: 4))
    }

    appendU16(0) // reserved
    appendU16(1) // ICO type
    appendU16(UInt16(images.count))

    let payloads = images.map { pngData($0.1) }
    var offset = UInt32(6 + 16 * images.count)

    for (idx, item) in images.enumerated() {
        let dim = item.0 >= 256 ? UInt8(0) : UInt8(item.0)
        header.append(dim) // width
        header.append(dim) // height
        header.append(0)   // color palette
        header.append(0)   // reserved
        appendU16(1)       // color planes
        appendU16(32)      // bpp
        appendU32(UInt32(payloads[idx].count))
        appendU32(offset)
        offset += UInt32(payloads[idx].count)
    }

    for payload in payloads {
        header.append(payload)
    }
    try header.write(to: url)
}

/// Draws crisp 64x64 tray mug icons (awake = warm filled mug with amber steam, normal = muted outline mug).
func renderTrayMug(size: Int, awake: Bool) -> CGImage {
    let ctx = makeContext(size: size)
    let s = CGFloat(size)

    // Coordinates are bottom-left origin in CGContext
    let strokeW = max(1.6, s * 0.075)

    // Handle (clean right-side D-loop attached to outer right edge of mug body at x = 0.68)
    let handlePath = CGMutablePath()
    handlePath.move(to: CGPoint(x: s * 0.68, y: s * 0.56))
    handlePath.addLine(to: CGPoint(x: s * 0.76, y: s * 0.56))
    handlePath.addCurve(
        to: CGPoint(x: s * 0.76, y: s * 0.28),
        control1: CGPoint(x: s * 0.90, y: s * 0.56),
        control2: CGPoint(x: s * 0.90, y: s * 0.28)
    )
    handlePath.addLine(to: CGPoint(x: s * 0.68, y: s * 0.28))
    ctx.addPath(handlePath)
    ctx.setStrokeColor(awake
        ? CGColor(red: 1.0, green: 0.96, blue: 0.90, alpha: 1.0)
        : CGColor(red: 0.75, green: 0.78, blue: 0.84, alpha: 0.75))
    ctx.setLineWidth(strokeW)
    ctx.setLineCap(.round)
    ctx.setLineJoin(.round)
    ctx.strokePath()

    // Mug body
    let bodyRect = CGRect(x: s * 0.16, y: s * 0.18, width: s * 0.52, height: s * 0.48)
    let bodyPath = CGPath(roundedRect: bodyRect, cornerWidth: s * 0.10, cornerHeight: s * 0.10, transform: nil)

    if awake {
        ctx.addPath(bodyPath)
        ctx.setFillColor(CGColor(red: 1.0, green: 0.96, blue: 0.90, alpha: 1.0))
        ctx.fillPath()

        // Warm amber coffee band at top of mug
        let coffeeRect = CGRect(x: s * 0.21, y: s * 0.56, width: s * 0.42, height: s * 0.08)
        let coffeePath = CGPath(roundedRect: coffeeRect, cornerWidth: s * 0.04, cornerHeight: s * 0.04, transform: nil)
        ctx.addPath(coffeePath)
        ctx.setFillColor(CGColor(red: 1.0, green: 0.58, blue: 0.08, alpha: 1.0))
        ctx.fillPath()

        // Two amber rising steam waves
        ctx.setStrokeColor(CGColor(red: 1.0, green: 0.68, blue: 0.18, alpha: 1.0))
        ctx.setLineWidth(max(1.5, s * 0.068))
        ctx.setLineCap(.round)
        for bx in [s * 0.34, s * 0.50] {
            let p = CGMutablePath()
            p.move(to: CGPoint(x: bx, y: s * 0.72))
            p.addCurve(
                to: CGPoint(x: bx + s * 0.02, y: s * 0.92),
                control1: CGPoint(x: bx - s * 0.06, y: s * 0.79),
                control2: CGPoint(x: bx + s * 0.07, y: s * 0.85)
            )
            ctx.addPath(p)
            ctx.strokePath()
        }
    } else {
        ctx.addPath(bodyPath)
        ctx.setStrokeColor(CGColor(red: 0.72, green: 0.75, blue: 0.80, alpha: 0.68))
        ctx.setLineWidth(strokeW)
        ctx.strokePath()
    }

    // Saucer line
    let saucer = CGMutablePath()
    saucer.move(to: CGPoint(x: s * 0.12, y: s * 0.10))
    saucer.addLine(to: CGPoint(x: s * 0.74, y: s * 0.10))
    ctx.addPath(saucer)
    ctx.setStrokeColor(awake
        ? CGColor(red: 1.0, green: 0.68, blue: 0.18, alpha: 0.95)
        : CGColor(red: 0.72, green: 0.75, blue: 0.80, alpha: 0.55))
    ctx.setLineWidth(max(1.5, s * 0.065))
    ctx.setLineCap(.round)
    ctx.strokePath()

    return ctx.makeImage()!
}

// 1. Render master macOS squircle (with Apple HIG padding) and cross-platform icon (tighter padding for Win/Linux)
let macMaster = renderMacOSSquircle(from: rawCG, canvasSize: 1024, includePadding: true)
let pcMaster = renderMacOSSquircle(from: rawCG, canvasSize: 1024, includePadding: false)

try savePNG(macMaster, to: outDir.appendingPathComponent("redeye-macos-1024.png"))
try savePNG(resize(pcMaster, to: 512), to: outDir.appendingPathComponent("redeye-512.png"))
try savePNG(resize(pcMaster, to: 256), to: outDir.appendingPathComponent("redeye-256.png"))
try savePNG(resize(pcMaster, to: 128), to: outDir.appendingPathComponent("redeye-128.png"))

// 2. Build macOS .iconset and .icns
let iconsetDir = outDir.appendingPathComponent("RedEye.iconset", isDirectory: true)
try? fm.removeItem(at: iconsetDir)
try fm.createDirectory(at: iconsetDir, withIntermediateDirectories: true)

let icnsSpecs: [(String, Int)] = [
    ("icon_16x16.png", 16),
    ("icon_16x16@2x.png", 32),
    ("icon_32x32.png", 32),
    ("icon_32x32@2x.png", 64),
    ("icon_128x128.png", 128),
    ("icon_128x128@2x.png", 256),
    ("icon_256x256.png", 256),
    ("icon_256x256@2x.png", 512),
    ("icon_512x512.png", 512),
    ("icon_512x512@2x.png", 1024),
]
for (name, px) in icnsSpecs {
    try savePNG(resize(macMaster, to: px), to: iconsetDir.appendingPathComponent(name))
}

let icnsURL = outDir.appendingPathComponent("redeye.icns")
let proc = Process()
proc.executableURL = URL(fileURLWithPath: "/usr/bin/iconutil")
proc.arguments = ["-c", "icns", iconsetDir.path, "-o", icnsURL.path]
try proc.run()
proc.waitUntilExit()
guard proc.terminationStatus == 0 else {
    fputs("iconutil failed\n", stderr)
    exit(1)
}
try? fm.removeItem(at: iconsetDir)

// 3. Build Windows multi-res .ico
let icoSizes = [16, 24, 32, 48, 64, 128, 256]
try writeICO(
    images: icoSizes.map { ($0, resize(pcMaster, to: $0)) },
    to: outDir.appendingPathComponent("redeye.ico")
)

// 4. Build tray icons (PNG for Linux + ICO for Windows)
let trayAwake64 = renderTrayMug(size: 64, awake: true)
let trayNormal64 = renderTrayMug(size: 64, awake: false)
try savePNG(trayAwake64, to: outDir.appendingPathComponent("tray-awake.png"))
try savePNG(trayNormal64, to: outDir.appendingPathComponent("tray-normal.png"))
try writeICO(
    images: [16, 24, 32, 48].map { ($0, renderTrayMug(size: $0, awake: true)) },
    to: outDir.appendingPathComponent("tray-awake.ico")
)
try writeICO(
    images: [16, 24, 32, 48].map { ($0, renderTrayMug(size: $0, awake: false)) },
    to: outDir.appendingPathComponent("tray-normal.ico")
)

print("Generated all RedEye icons in \(outDir.path)")
