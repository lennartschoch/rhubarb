package dev.jwise.rhubarb.ssh

/**
 * Parsed `ssh://[user@]host[:port]` target for tunneling Rex over `exec: rex __internal dial-stdio`.
 */
data class SshEndpoint(
    val user: String,
    val host: String,
    val port: Int = 22,
) {
    /** Canonical key for host-key pinning ("rex.lennart.codes:2297"). */
    val hostKeyId: String
        get() = if (host.contains(':') && !host.startsWith('[')) "[$host]:$port" else "$host:$port"

    /** Normalized URL stored in settings and shown in host lists. */
    val canonicalUrl: String
        get() {
            val h = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
            val p = if (port == 22) "" else ":$port"
            return if (user.isNotEmpty()) "ssh://$user@$h$p" else "ssh://$h$p"
        }

    /** Canonical case-normalized identifier for per-server settings (e.g. client SSH key binding). */
    val serverKey: String
        get() = canonicalUrl.lowercase()

    companion object {
        fun isSsh(url: String?): Boolean =
            url?.trim()?.startsWith("ssh://", ignoreCase = true) == true

        /** Canonical per-server key for an `ssh://` URL, or null if not a valid SSH endpoint. */
        fun serverKey(url: String?): String? = url?.let(::parse)?.serverKey

        /**
         * Parse `ssh://user@host[:port]` or `ssh://host[:port]` (also IPv6 `ssh://user@[::1]:2222`).
         * Returns null if malformed or port is out of range (1..65535).
         */
        fun parse(input: String): SshEndpoint? {
            val raw = input.trim().trimEnd('/')
            if (!raw.startsWith("ssh://", ignoreCase = true)) return null
            val authority = raw.substring(6).substringBefore('/')
            if (authority.isEmpty()) return null

            val at = authority.lastIndexOf('@')
            val user = if (at >= 0) authority.substring(0, at).trim() else ""
            val hostPort = if (at >= 0) authority.substring(at + 1).trim() else authority
            if (hostPort.isEmpty()) return null

            val host: String
            val port: Int
            if (hostPort.startsWith('[')) {
                val close = hostPort.indexOf(']')
                if (close < 0) return null
                host = hostPort.substring(1, close).trim()
                val rest = hostPort.substring(close + 1)
                port = when {
                    rest.isEmpty() -> 22
                    rest.startsWith(':') -> rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    else -> return null
                }
            } else {
                val colon = hostPort.lastIndexOf(':')
                if (colon > 0 && hostPort.indexOf(':') == colon) {
                    host = hostPort.substring(0, colon).trim()
                    port = hostPort.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                } else {
                    host = hostPort
                    port = 22
                }
            }
            if (host.isEmpty() || host.any { it.isWhitespace() }) return null
            return SshEndpoint(user = user, host = host, port = port)
        }
    }
}
