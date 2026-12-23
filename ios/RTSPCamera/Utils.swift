import Foundation
import Darwin
import os.log

private let IFF_UP = Int32(0x1)
private let IFF_LOOPBACK = Int32(0x8)

enum Utils {
    struct Address: Identifiable {
        let name: String
        let ip: String
        var id: String { ip }
        var label: String { "\(name)  ·  \(ip)" }
    }

    static func addresses() -> [Address] {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let first = head else { return [] }
        defer { freeifaddrs(first) }
        var result: [Address] = []
        var cursor = head
        while let item = cursor?.pointee {
            cursor = item.ifa_next
            let flags = Int32(item.ifa_flags)
            guard flags & IFF_UP != 0, flags & IFF_LOOPBACK == 0,
                  let addr = item.ifa_addr, addr.pointee.sa_family == AF_INET else { continue }
            let name = String(cString: item.ifa_name)
            guard name.hasPrefix("en") || name.hasPrefix("bridge") else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            guard getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count),
                              nil, 0, NI_NUMERICHOST) == 0 else { continue }
            result.append(Address(name: name, ip: String(cString: host)))
        }
        return result.sorted { $0.name < $1.name }
    }

    static func getIPAddress() -> String {
        addresses().first?.ip ?? "127.0.0.1"
    }
}

public func print(_ items: Any..., separator: String = " ", terminator: String = "\n") {
    let output = items.map { String(describing: $0) }.joined(separator: separator)
    #if DEBUG
    Swift.print(output, terminator: terminator)
    #endif
    
    // Split by newline and log each line separately using os_log and NSLog.
    // This prevents NSLog/os_log from truncating or redacting the multiline strings.
    let lines = output.components(separatedBy: "\n")
    for line in lines {
        if #available(iOS 10.0, *) {
            os_log("%{public}@", log: OSLog.default, type: .default, "[RTSPCamera] \(line)")
        } else {
            NSLog("[RTSPCamera] %@", line)
        }
    }
}
