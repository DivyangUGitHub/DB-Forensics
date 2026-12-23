package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Properties;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

/**
 * The metadata-database connection over mutual TLS, as the TLS compose overlay and the Helm chart configure it: the
 * server accepts only TLS connections that present a client certificate signed by the deployment CA, with the
 * certificate's CN as the database user, and the client verifies the server certificate and host name.
 */
class TlsTest {
    static final String USER = "dbf_tls";
    static Path dir;
    static GenericContainer<?> pg;
    static String host;

    record Issued(KeyPair keys, X509Certificate cert) {}

    static KeyPair rsa() throws Exception {
        var g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        return g.generateKeyPair();
    }

    static Issued issue(String cn, Issued ca, boolean isCa, String... dnsNames) throws Exception {
        KeyPair kp = rsa();
        Instant now = Instant.now();
        var issuer = ca == null ? new X500Name("CN=" + cn) : new X500Name(ca.cert().getSubjectX500Principal().getName());
        var b = new JcaX509v3CertificateBuilder(issuer, BigInteger.valueOf(now.toEpochMilli()), Date.from(now.minusSeconds(60)),
            Date.from(now.plus(Duration.ofDays(1))), new X500Name("CN=" + cn), kp.getPublic());
        b.addExtension(Extension.basicConstraints, true, new BasicConstraints(isCa));
        if (isCa) b.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
        if (dnsNames.length > 0) {
            GeneralName[] names = new GeneralName[dnsNames.length];
            for (int i = 0; i < dnsNames.length; i++)
                names[i] = new GeneralName(dnsNames[i].matches("[0-9.]+") ? GeneralName.iPAddress : GeneralName.dNSName, dnsNames[i]);
            b.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(names));
        }
        var signer = new JcaContentSignerBuilder("SHA256withRSA").build(ca == null ? kp.getPrivate() : ca.keys().getPrivate());
        return new Issued(kp, new JcaX509CertificateConverter().getCertificate(b.build(signer)));
    }

    static String pem(Object o) throws Exception {
        var w = new StringWriter();
        try (var p = new JcaPEMWriter(w)) { p.writeObject(o); }
        return w.toString();
    }

    @BeforeAll
    static void start() throws Exception {
        host = DockerClientFactory.instance().dockerHostIpAddress();
        Issued ca = issue("dbforensics-test-ca", null, true);
        Issued otherCa = issue("some-other-ca", null, true);
        Issued server = issue("meta-db", ca, false, host, "localhost");
        Issued client = issue(USER, ca, false);
        Issued rogue = issue(USER, otherCa, false); // right name, wrong issuer

        dir = Files.createTempDirectory("dbf-tls");
        Files.writeString(dir.resolve("ca.crt"), pem(ca.cert()));
        Files.writeString(dir.resolve("other-ca.crt"), pem(otherCa.cert()));
        Files.writeString(dir.resolve("client.crt"), pem(client.cert()));
        Files.write(dir.resolve("client.pk8"), client.keys().getPrivate().getEncoded()); // PKCS#8 DER, as pgjdbc reads it
        Files.writeString(dir.resolve("rogue.crt"), pem(rogue.cert()));
        Files.write(dir.resolve("rogue.pk8"), rogue.keys().getPrivate().getEncoded());
        for (String k : new String[] {"client.pk8", "rogue.pk8"}) { // the driver refuses keys others can read
            try {
                Files.setPosixFilePermissions(dir.resolve(k), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException notPosix) { /* Windows: ACLs, not checked by the driver */ }
        }

        String hba = "local all all trust\nhostssl all all all cert\n"; // no plain 'host' line: unencrypted TCP is refused
        pg = new GenericContainer<>("postgres:18")
            .withEnv("POSTGRES_USER", USER).withEnv("POSTGRES_PASSWORD", "unused-password-123")
            .withCopyToContainer(Transferable.of(pem(ca.cert()), 0644), "/certs/ca.crt")
            .withCopyToContainer(Transferable.of(pem(server.cert()), 0644), "/certs/server.crt")
            .withCopyToContainer(Transferable.of(pem(server.keys().getPrivate()), 0600), "/certs/server.key")
            .withCopyToContainer(Transferable.of(hba.getBytes(StandardCharsets.UTF_8), 0644), "/certs/pg_hba.conf")
            .withCreateContainerCmdModifier(c -> c.withEntrypoint("bash", "-c",
                "install -o postgres -g postgres -m 0600 /certs/server.key /var/lib/postgresql/server.key"
                    + " && exec docker-entrypoint.sh postgres -c ssl=on -c ssl_cert_file=/certs/server.crt"
                    + " -c ssl_key_file=/var/lib/postgresql/server.key -c ssl_ca_file=/certs/ca.crt"
                    + " -c hba_file=/certs/pg_hba.conf -c ssl_min_protocol_version=TLSv1.2"))
            .withExposedPorts(5432)
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2)
                .withStartupTimeout(Duration.ofMinutes(2)));
        pg.start();
    }

    @AfterAll
    static void stop() {
        if (pg != null) pg.stop();
    }

    static String url(String h) { return "jdbc:postgresql://" + h + ":" + pg.getMappedPort(5432) + "/" + USER; }

    static Properties props(String mode, String rootCert, String cert, String key) {
        var p = new Properties();
        p.setProperty("user", USER);
        p.setProperty("sslmode", mode);
        p.setProperty("connectTimeout", "10");
        if (rootCert != null) p.setProperty("sslrootcert", dir.resolve(rootCert).toString());
        // Point at files that do not exist rather than letting the driver fall back to ~/.postgresql defaults.
        p.setProperty("sslcert", dir.resolve(cert == null ? "none.crt" : cert).toString());
        p.setProperty("sslkey", dir.resolve(key == null ? "none.pk8" : key).toString());
        return p;
    }

    @Test
    void mutualTlsConnects() throws Exception {
        try (var c = DriverManager.getConnection(url(host), props("verify-full", "ca.crt", "client.crt", "client.pk8"));
             var st = c.createStatement();
             var rs = st.executeQuery("select ssl, version, client_dn from pg_stat_ssl where pid = pg_backend_pid()")) {
            assertTrue(rs.next());
            assertTrue(rs.getBoolean(1), "connection must be encrypted");
            assertTrue(rs.getString(2).startsWith("TLSv1."), rs.getString(2));
            assertTrue(rs.getString(3).contains("CN=" + USER), rs.getString(3));
        }
    }

    @Test
    void withoutClientCertificateIsRefused() {
        assertThrows(SQLException.class, () -> DriverManager.getConnection(url(host), props("verify-full", "ca.crt", null, null)).close());
    }

    @Test
    void unencryptedIsRefused() {
        assertThrows(SQLException.class, () -> DriverManager.getConnection(url(host), props("disable", null, null, null)).close());
    }

    @Test
    void clientCertificateFromAnotherCaIsRefused() {
        assertThrows(SQLException.class,
            () -> DriverManager.getConnection(url(host), props("verify-full", "ca.crt", "rogue.crt", "rogue.pk8")).close());
    }

    @Test
    void serverNotSignedByTheTrustedCaIsRefused() {
        assertThrows(SQLException.class,
            () -> DriverManager.getConnection(url(host), props("verify-full", "other-ca.crt", "client.crt", "client.pk8")).close());
    }
}
