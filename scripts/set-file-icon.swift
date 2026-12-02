// Sets a custom Finder icon on a file (used for the .dmg itself, which jpackage leaves with a generic icon).
// Usage: swift scripts/set-file-icon.swift <icon.icns> <target-file>
import Cocoa

guard CommandLine.arguments.count == 3,
      let icon = NSImage(contentsOfFile: CommandLine.arguments[1]) else {
    FileHandle.standardError.write("usage: set-file-icon.swift <icon.icns> <target-file>\n".data(using: .utf8)!)
    exit(1)
}
exit(NSWorkspace.shared.setIcon(icon, forFile: CommandLine.arguments[2], options: []) ? 0 : 2)
