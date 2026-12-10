import CoreImage
import Foundation

/// IPv4 addresses the phone can try: LAN first, then Tailscale/CGNAT (100.64/10), then anything else.
func localAddresses() -> [String] {
    var result: [String] = []
    var ifaddr: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&ifaddr) == 0 else { return [] }
    defer { freeifaddrs(ifaddr) }
    var p = ifaddr
    while let a = p?.pointee {
        defer { p = a.ifa_next }
        let flags = Int32(a.ifa_flags)
        guard let sa = a.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET),
              flags & IFF_UP != 0, flags & IFF_LOOPBACK == 0 else { continue }
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        if getnameinfo(sa, socklen_t(sa.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
            result.append(String(cString: host))
        }
    }
    func rank(_ ip: String) -> Int {
        let o = ip.split(separator: ".").compactMap { Int($0) }
        guard o.count == 4 else { return 3 }
        if o[0] == 10 || (o[0] == 172 && (16...31).contains(o[1])) || (o[0] == 192 && o[1] == 168) { return 0 }
        if o[0] == 100 && (64...127).contains(o[1]) { return 1 }
        return 2
    }
    return Array(Set(result)).sorted { rank($0) < rank($1) }
}

/// Prints a QR code in the terminal (two modules per character row, black on white so it scans in dark themes too).
func printQR(_ text: String) {
    guard let filter = CIFilter(name: "CIQRCodeGenerator") else { return }
    filter.setValue(Data(text.utf8), forKey: "inputMessage")
    filter.setValue("L", forKey: "inputCorrectionLevel")
    guard let image = filter.outputImage else { return }
    let w = Int(image.extent.width), h = Int(image.extent.height)
    var px = [UInt8](repeating: 0, count: w * h * 4)
    CIContext().render(image, toBitmap: &px, rowBytes: w * 4, bounds: image.extent, format: .RGBA8, colorSpace: nil)

    let quiet = 2
    func dark(_ x: Int, _ y: Int) -> Bool {
        let (x, y) = (x - quiet, y - quiet)
        guard x >= 0, y >= 0, x < w, y < h else { return false }
        return px[(y * w + x) * 4] < 128
    }
    var out = ""
    for y in stride(from: 0, to: h + quiet * 2, by: 2) {
        out += "\u{1B}[47m\u{1B}[30m"
        for x in 0..<(w + quiet * 2) {
            switch (dark(x, y), dark(x, y + 1)) {
            case (true, true): out += "█"
            case (true, false): out += "▀"
            case (false, true): out += "▄"
            case (false, false): out += " "
            }
        }
        out += "\u{1B}[0m\n"
    }
    print(out)
}

/// MAC address of the interface that carries the LAN IPv4 (for Wake-on-LAN), "aa:bb:cc:dd:ee:ff".
func macAddress() -> String? {
    var ifaddr: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&ifaddr) == 0 else { return nil }
    defer { freeifaddrs(ifaddr) }
    let lan = localAddresses().first
    var lanInterface: String?
    var links: [String: String] = [:]
    var p = ifaddr
    while let a = p?.pointee {
        defer { p = a.ifa_next }
        guard let sa = a.ifa_addr else { continue }
        let name = String(cString: a.ifa_name)
        if sa.pointee.sa_family == UInt8(AF_INET) {
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(sa, socklen_t(sa.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0,
               String(cString: host) == lan { lanInterface = name }
        } else if sa.pointee.sa_family == UInt8(AF_LINK) {
            let raw = UnsafeRawPointer(sa)
            let dl = raw.assumingMemoryBound(to: sockaddr_dl.self).pointee
            guard dl.sdl_alen == 6, let offset = MemoryLayout<sockaddr_dl>.offset(of: \.sdl_data) else { continue }
            let bytes = (0..<6).map { raw.load(fromByteOffset: offset + Int(dl.sdl_nlen) + $0, as: UInt8.self) }
            links[name] = bytes.map { String(format: "%02x", $0) }.joined(separator: ":")
        }
    }
    return lanInterface.flatMap { links[$0] }
}

func pairingURL(name: String, addresses: [String], port: UInt16, secret: Data) -> String {
    var c = URLComponents()
    c.scheme = "macdesk"
    c.host = "pair"
    c.queryItems = [
        .init(name: "n", value: name),
        .init(name: "a", value: addresses.joined(separator: ",")),
        .init(name: "p", value: String(port)),
        .init(name: "t", value: secret.base64url),
    ] + (macAddress().map { [URLQueryItem(name: "m", value: $0)] } ?? [])
    return c.string ?? ""
}
