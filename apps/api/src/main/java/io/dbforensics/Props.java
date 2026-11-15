package io.dbforensics;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("dbf")
public record Props(String jwtSecret, String encryptionKey, boolean allowPrivateTargets) {}
