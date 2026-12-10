// A file-scope wrapper, so that a type with its own `write` method (the registry store, the atomic file helper) can still reach the C function without a module qualifier
// that differs between Glibc and Darwin.
import Foundation

@inline(__always)
func sysWrite(_ fd: Int32, _ base: UnsafeRawPointer, _ count: Int) -> Int { write(fd, base, count) }
