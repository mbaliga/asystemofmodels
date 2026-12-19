// HELLO and HELLO_ACK negotiation as pure functions (requester side): no socket, no clock, no registry. The TLS-presented identity is passed in.

public enum AckDecision: Sendable {
    case established(v: Int, granted: Set<Scope>, limits: Limits, features: Set<Feature>)
    case refuse(MeshError)
}

public enum Handshake {
    private static func same(_ a: String, _ b: String) -> Bool { Hashes.constantTimeEquals(Array(a.utf8), Array(b.utf8)) }

    /// The client's decision on a received `HELLO_ACK`: the ack's `nodeId` must equal the server identity TLS authenticated, and its `v` must lie in the
    /// client's own range (an ack outside it is `VERSION_UNSUPPORTED`; the client never downgrades below its `minV`).
    public static func onAck(local: VersionRange, localFeatures: Set<Feature>, ack: HelloAck, tlsPeerNodeId: String) -> AckDecision {
        if !same(ack.nodeId, tlsPeerNodeId) { return .refuse(.protocolError) }
        if ack.v < local.minV || ack.v > local.maxV { return .refuse(.versionUnsupported) }
        return .established(v: ack.v, granted: ack.granted, limits: ack.limits, features: ack.features.intersection(localFeatures))
    }
}
