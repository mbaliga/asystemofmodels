// Empty plug points for later steps. Comments only: no behaviour, nothing here does I/O.

/// Step 2 plug point: apple/AsomEngine will provide the on-device engine behind this protocol.
protocol Engine: Sendable {}

/// Step 3 plug point: the apple/AsomMesh requester lane will be bound here.
enum MeshPlaceholder {}

/// Step 4 plug point: bound later to AsomBenchCore.
enum BenchPlaceholder {}
