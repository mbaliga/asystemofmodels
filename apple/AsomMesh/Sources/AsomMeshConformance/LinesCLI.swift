// asom-mesh-lines: the lane's own verdicts, one `<id> ok` or `<id> reject <CODE>` per vector it runs, for apple/ci/lane_diff.py.
//   asom-mesh-lines lines [W04,W05,W06,...]      verdict lines (stdout), the not-implemented list (stderr)
//   asom-mesh-lines check [W04,...]              the family lines with counts; non-zero exit on any failure
import AsomMeshCore
import Foundation

public enum LinesCLI {
    public static func main(_ args: [String], loopback: AddressPolicy? = nil) -> Int32 {
        guard args.count >= 2 else {
            FileHandle.standardError.write(Data("usage: asom-mesh-lines lines|check [FAMILIES]\n".utf8))
            return 2
        }
        let wanted = args.count > 2 ? Set(args[2].split(separator: ",").map(String.init)) : nil
        let fams = Runner.families(loopback: loopback).filter { wanted == nil || wanted!.contains($0.name) }
        var failed = false
        for fam in fams {
            do {
                let r = try Runner.run(fam)
                if args[1] == "lines" {
                    for l in r.lines.sorted() { print(l) }
                    for (id, why) in r.notImplementedIds { FileHandle.standardError.write(Data("NOT-IMPLEMENTED \(id) \(why)\n".utf8)) }
                } else {
                    print("family \(r.family): \(r.total) vectors, \(r.pass) pass, \(r.fail) fail, \(r.notImplemented) not-implemented, oracle: self")
                    for f in r.failures { print("  FAIL \(f)") }
                    if r.fail > 0 { failed = true }
                }
            } catch {
                FileHandle.standardError.write(Data("\(fam.name): \(error)\n".utf8))
                failed = true
            }
        }
        return failed ? 1 : 0
    }
}
