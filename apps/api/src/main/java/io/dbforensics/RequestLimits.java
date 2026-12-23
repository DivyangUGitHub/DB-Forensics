package io.dbforensics;

import jakarta.servlet.Filter;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Request limits applied before authentication, so floods are cheap to refuse:
 * <ul>
 *   <li>per client IP and minute: {@code dbf.rate-limit.auth-per-minute} for /api/v1/auth (default 30) and
 *       {@code dbf.rate-limit.api-per-minute} for the rest of /api (default 600); over the limit answers 429 with Retry-After</li>
 *   <li>request bodies over 1 MiB are refused with 413, whether or not they declare a length</li>
 * </ul>
 * The client IP is the one Tomcat derives from X-Forwarded-For when the request comes through an internal proxy (the web
 * app or an ingress); a direct caller cannot choose it. Counters are per API replica, so with N replicas the effective
 * limit is up to N times higher.
 */
@Configuration
class RequestLimits {
    static final long MAX_BODY = 1 << 20;
    private static final int MAX_KEYS = 100_000;
    private static final Logger log = LoggerFactory.getLogger(RequestLimits.class);

    /** Fixed one-minute windows per key, bounded in size. */
    static final class Limiter {
        private record Window(long minute, AtomicInteger count) {}
        private final Map<String, Window> windows = new ConcurrentHashMap<>();

        /** Seconds to wait, or 0 when the request may proceed. */
        long acquire(String key, int perMinute, long nowMillis) {
            long minute = nowMillis / 60_000;
            if (windows.size() >= MAX_KEYS && !windows.containsKey(key)) {
                prune(minute);
                if (windows.size() >= MAX_KEYS) {
                    log.warn("rate limiter is full ({} keys); request allowed without counting", windows.size());
                    return 0;
                }
            }
            Window w = windows.compute(key, (k, old) -> old == null || old.minute() != minute ? new Window(minute, new AtomicInteger()) : old);
            if (w.count().incrementAndGet() <= perMinute) return 0;
            return Math.max(1, (minute + 1) * 60 - nowMillis / 1000);
        }

        void prune(long minute) {
            for (Iterator<Window> it = windows.values().iterator(); it.hasNext(); ) if (it.next().minute() < minute) it.remove();
        }

        int size() { return windows.size(); }
    }

    @Bean
    FilterRegistrationBean<Filter> requestLimitFilter(Props props) {
        Limiter limiter = new Limiter();
        int auth = props.rateLimit() == null || props.rateLimit().authPerMinute() == null ? 30 : props.rateLimit().authPerMinute();
        int api = props.rateLimit() == null || props.rateLimit().apiPerMinute() == null ? 600 : props.rateLimit().apiPerMinute();
        Filter f = (request, response, chain) -> {
            var req = (HttpServletRequest) request;
            var res = (HttpServletResponse) response;
            String path = req.getRequestURI();
            if (path.startsWith("/api/")) {
                boolean isAuth = path.startsWith("/api/v1/auth/");
                long wait = limiter.acquire((isAuth ? "auth:" : "api:") + req.getRemoteAddr(), isAuth ? auth : api, System.currentTimeMillis());
                if (wait > 0) {
                    res.setStatus(429);
                    res.setHeader("Retry-After", Long.toString(wait));
                    res.setContentType("application/problem+json");
                    res.getWriter().write("{\"status\":429,\"detail\":\"too many requests\"}");
                    return;
                }
            }
            if (req.getContentLengthLong() > MAX_BODY) {
                res.setStatus(413);
                res.setContentType("application/problem+json");
                res.getWriter().write("{\"status\":413,\"detail\":\"request body too large\"}");
                return;
            }
            chain.doFilter(new Bounded(req), response);
        };
        var reg = new FilterRegistrationBean<>(f);
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        reg.addUrlPatterns("/*");
        return reg;
    }

    /** Refuses to read more than MAX_BODY bytes, for bodies sent without a Content-Length (chunked). */
    static final class Bounded extends HttpServletRequestWrapper {
        Bounded(HttpServletRequest r) { super(r); }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            ServletInputStream in = super.getInputStream();
            return new ServletInputStream() {
                long read;

                private void count(long n) throws IOException {
                    if (n > 0 && (read += n) > MAX_BODY) throw new IOException("request body too large");
                }

                @Override public int read() throws IOException { int b = in.read(); if (b >= 0) count(1); return b; }
                @Override public int read(byte[] b, int off, int len) throws IOException { int n = in.read(b, off, len); count(n); return n; }
                @Override public boolean isFinished() { return in.isFinished(); }
                @Override public boolean isReady() { return in.isReady(); }
                @Override public void setReadListener(ReadListener l) { in.setReadListener(l); }
            };
        }
    }
}
