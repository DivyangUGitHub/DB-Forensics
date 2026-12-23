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
                    boolean allowPrivateTargets, Replay replay, Policy policy, Security security) {
    /** The throwaway PostgreSQL instance that replays run in. Blank means replay is switched off. */
    public record Replay(String url, String user, String password) {}

    /** engine: builtin (default) or opa; opaUrl is the OPA server's base URL, e.g. http://localhost:8181. */
    public record Policy(String engine, String opaUrl) {}

    /** requireDbTls: refuse to start unless the metadata database URL verifies the server certificate. */
    public record Security(boolean requireDbTls) {}
}
