package io.dbforensics;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("dbf")
public record Props(String jwtSecret, String encryptionKey, boolean allowPrivateTargets, Replay replay) {
    /** The throwaway PostgreSQL instance that replays run in. Blank means replay is switched off. */
    public record Replay(String url, String user, String password) {}
}
