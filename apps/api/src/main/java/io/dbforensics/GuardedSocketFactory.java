package io.dbforensics;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import javax.net.SocketFactory;

/**
 * Socket factory for connections to monitored databases. It checks the exact IP address a socket is about to connect to,
 * after the driver has resolved the host name, so a DNS answer that changes between validation and connection (DNS
 * rebinding) cannot steer DBForensics to cloud metadata or internal addresses. The PostgreSQL driver instantiates it through
 * the {@code socketFactory} connection property; {@code socketFactoryArg} is "private" when private targets are allowed.
 */
public final class GuardedSocketFactory extends SocketFactory {
    private final boolean allowPrivate;

    public GuardedSocketFactory() { this(null); }

    public GuardedSocketFactory(String arg) { this.allowPrivate = "private".equals(arg); }

    @Override
    public Socket createSocket() { return new Guarded(allowPrivate); }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return connected(new InetSocketAddress(host, port));
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        Socket s = new Guarded(allowPrivate);
        s.bind(new InetSocketAddress(localHost, localPort));
        s.connect(new InetSocketAddress(host, port));
        return s;
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return connected(new InetSocketAddress(host, port));
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        Socket s = new Guarded(allowPrivate);
        s.bind(new InetSocketAddress(localAddress, localPort));
        s.connect(new InetSocketAddress(address, port));
        return s;
    }

    private Socket connected(SocketAddress to) throws IOException {
        Socket s = new Guarded(allowPrivate);
        s.connect(to);
        return s;
    }

    /** A socket that refuses to connect to an address the target policy does not allow. */
    static final class Guarded extends Socket {
        private final boolean allowPrivate;

        Guarded(boolean allowPrivate) { this.allowPrivate = allowPrivate; }

        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            if (!(endpoint instanceof InetSocketAddress isa) || isa.isUnresolved() || isa.getAddress() == null) {
                throw new IOException("target address could not be resolved");
            }
            try {
                TargetValidator.checkAddress(isa.getAddress(), allowPrivate);
            } catch (IllegalArgumentException e) {
                throw new IOException("target address is not allowed", e);
            }
            super.connect(endpoint, timeout);
        }
    }
}
