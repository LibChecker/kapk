import Foundation
import Kapk

@main
struct Smoke {
    static func main() async throws {
        let path = CommandLine.arguments[1]
        let apk = try await Apk.shared.open(path: path, options: Apk.shared.defaultOptions)
        defer { apk.close() }
        let result = try await apk.readManifest(query: ManifestQuery.companion.Full)
        guard let manifest = try result.getOrThrow() as? ApkManifest else {
            fatalError("Missing manifest")
        }
        precondition(manifest.identity.packageName == "dev.kapk.fixture")
        precondition(manifest.components?.count == 5)
        let value = try await apk.resources.resolveString(id: 0x7f020001, locale: "fr", fallback: true)
        let label = try value.getOrThrow() as? String
        precondition(label == "Application")
        #if KAPK_LIBDEFLATE
        let large = try await Apk.shared.open(path: CommandLine.arguments[2], options: Apk.shared.defaultOptions)
        defer { large.close() }
        let entry = try await large.readEntry(name: "classes.dex")
        _ = try entry.getOrThrow()
        precondition(Libdeflate.shared.decodedEntries == 1)
        print("Swift libdeflate count", Libdeflate.shared.decodedEntries)
        #endif
        do {
            _ = try await Apk.shared.open(path: path + ".missing", options: Apk.shared.defaultOptions)
            fatalError("Expected an error for a missing file")
        } catch {
            print("Swift validated the manifest, resource alias and missing-file error.")
        }
    }
}
