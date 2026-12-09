package io.dbforensics;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** SSRF guard for database targets. Link-local (cloud metadata), wildcard and multicast are always refused. */
// shortcut: validated at registration and again at connect, but JDBC re-resolves the name, so DNS rebinding between
// check and connect is not closed; upgrade by connecting to the pinned IP once TLS hostname checks can use the name.
public final class TargetValidator {
    private TargetValidator() {}

    public static void check(String host, boolean allowPrivate) {
        InetAddress[] addrs;
        try {
            addrs = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("host does not resolve");
        }
        for (InetAddress a : addrs) {
            if (a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isMulticastAddress()) refuse();
            if (!allowPrivate && (a.isLoopbackAddress() || a.isSiteLocalAddress() || uniqueLocalOrCgnat(a))) refuse();
        }
    }

    private static boolean uniqueLocalOrCgnat(InetAddress a) {
        byte[] b = a.getAddress();
        if (b.length == 16) return (b[0] & 0xfe) == 0xfc;           // fc00::/7
        return (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;          // 100.64.0.0/10
    }

    private static void refuse() {
        throw new IllegalArgumentException("target address is not allowed");
    }
}

