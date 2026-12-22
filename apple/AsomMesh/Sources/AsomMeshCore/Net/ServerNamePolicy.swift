// What a client-side `server_name` in the TLS metadata means (RFC 6066 section 3: a literal IP address is not a permitted HostName, so none is ever sent on the wire).
//
// Hosted run 156308391157 showed the verify block of the Apple dialer REJECTING a valid handshake: `sawServerName=true rejection=nil pin=false` (the block returned
// `complete(false)` from its own guard, before the chain verifier ran), and Network.framework then surfaced that as -9808. On the client, `sec_protocol_metadata_get_server_name`
// reports the name Network.framework holds for the connection, which for a connection to an IP literal is the literal itself. That is not an SNI we chose: we never call
// `sec_protocol_options_set_tls_server_name`. So a name equal to the dialled literal is the framework echoing the endpoint; any OTHER name is a refusal.
public enum ServerNamePolicy {
    /// True when the reported name (if any) is acceptable for a connection dialled to `dialedAddress` (an IP literal, without brackets).
    public static func acceptable(reported: String?, dialedAddress: String) -> Bool {
        guard let reported, !reported.isEmpty else { return true }
        return normalise(reported) == normalise(dialedAddress)
    }

    private static func normalise(_ s: String) -> String {
        var t = s.lowercased()
        if t.hasPrefix("["), t.hasSuffix("]") { t = String(t.dropFirst().dropLast()) }
        if let pct = t.firstIndex(of: "%") { t = String(t[..<pct]) }  // IPv6 zone id
        return t
    }
}
