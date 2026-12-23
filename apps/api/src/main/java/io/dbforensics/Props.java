package io.dbforensics;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param jwtSecretPrevious     optional: tokens signed with the previous secret are still accepted, for one token
 *                              lifetime after a JWT secret rotation; new tokens are signed with jwtSecret only
 * @param encryptionKeysPrevious optional, comma-separated: older credential encryption keys. Rows under them are
 *                              re-encrypted with encryptionKey at startup, after which they can be removed
 */
@ConfigurationProperties("dbf")
public record Props(String jwtSecret, String jwtSecretPrevious, String encryptionKey, String encryptionKeysPrevious,
                    boolean allowPrivateTargets, Replay replay, Policy policy, Security security,
                    RateLimit rateLimit) {
    /** Requests per client IP and minute; null means the default (30 for /api/v1/auth, 600 for the rest of /api). */
    public record RateLimit(Integer authPerMinute, Integer apiPerMinute) {}

    /** The throwaway PostgreSQL instance that replays run in. Blank means replay is switched off. */
    public record Replay(String url, String user, String password) {}

    /** engine: builtin (default) or opa; opaUrl is the OPA server's base URL, e.g. http://localhost:8181. */
    public record Policy(String engine, String opaUrl) {}

    /**
     * requireDbTls: refuse to start unless the metadata database URL verifies the server certificate.
     * requireRls: refuse to start unless application connections run as the restricted dbf_app role under row-level
     * security (default on; set DBF_REQUIRE_RLS=false only for a database where that role cannot be created).
     */
    public record Security(boolean requireDbTls, Boolean requireRls) {}
}
