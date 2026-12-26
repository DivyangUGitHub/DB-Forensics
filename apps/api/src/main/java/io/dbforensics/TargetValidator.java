package io.dbforensics;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** SSRF guard for database targets. Link-local (cloud metadata), wildcard and multicast are always refused. */
// Checked at registration, before connecting, and again on the exact address the socket connects to
// (GuardedSocketFactory), so a DNS answer that changes between check and connect is still refused.
public final class TargetValidator {
    private TargetValidator() {}

    public static void check(String host, boolean allowPrivate) {
        InetAddress[] addrs;
        try {
            addrs = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("host does not resolve");
        }
        for (InetAddress a : addrs) checkAddress(a, allowPrivate);
    }

    /** The same rules for one already-resolved address. IPv4-mapped IPv6 addresses are checked as the IPv4 address. */
    public static void checkAddress(InetAddress a, boolean allowPrivate) {
        byte[] b = a.getAddress();
        // IPv6 forms that carry an IPv4 address: v4-mapped ::ffff:a.b.c.d, NAT64 64:ff9b::a.b.c.d, 6to4 2002:AABB:CCDD::.
        byte[] v4 = null;
        if (b.length == 16 && isV4Mapped(b)) v4 = java.util.Arrays.copyOfRange(b, 12, 16);
        else if (b.length == 16 && nat64(b)) v4 = java.util.Arrays.copyOfRange(b, 12, 16);
        else if (b.length == 16 && (b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x02) v4 = java.util.Arrays.copyOfRange(b, 2, 6);
        if (v4 != null) {
            try {
                a = InetAddress.getByAddress(v4);
            } catch (UnknownHostException e) {
                refuse();
            }
            b = v4;
        }
        if (b.length == 4 && ((b[0] & 0xff) == 0 || ((b[0] & 0xff) == 255 && (b[1] & 0xff) == 255 && (b[2] & 0xff) == 255 && (b[3] & 0xff) == 255)))
            refuse(); // 0.0.0.0/8 "this network" and the limited broadcast address
        if (a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isMulticastAddress()) refuse();
        if (!allowPrivate && (a.isLoopbackAddress() || a.isSiteLocalAddress() || uniqueLocalOrCgnat(a))) refuse();
    }

    private static boolean nat64(byte[] b) {
        int[] prefix = {0x00, 0x64, 0xff, 0x9b};
        for (int i = 0; i < 4; i++) if ((b[i] & 0xff) != prefix[i]) return false;
        for (int i = 4; i < 12; i++) if (b[i] != 0) return false;
        return true;
    }

    private static boolean isV4Mapped(byte[] b) {
        for (int i = 0; i < 10; i++) if (b[i] != 0) return false;
        return (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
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

