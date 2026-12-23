package io.dbforensics;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.nio.charset.StandardCharsets;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
class Config {

    @Bean
    SecurityFilterChain chain(HttpSecurity http) throws Exception {
        return http
            .csrf(c -> c.disable()) // stateless bearer tokens, no cookies
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a -> a
                .requestMatchers("/api/v1/auth/**", "/actuator/health/**").permitAll()
                // Metrics are served only on the management port, which is not exposed outside the cluster.
                .requestMatchers("/actuator/prometheus").permitAll()
                .anyRequest().authenticated())
            .oauth2ResourceServer(o -> o.jwt(Customizer.withDefaults()))
            .build();
    }

    @Bean
    SecretKey jwtKey(Props p) {
        return hmacKey(p.jwtSecret(), "dbf.jwt-secret");
    }

    private static SecretKey hmacKey(String secret, String name) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32)
            throw new IllegalStateException(name + " must be at least 32 bytes");
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKey k) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(k));
    }

    /**
     * Verifies with the current secret and, during a rotation, also with dbf.jwt-secret-previous, so tokens issued just
     * before the switch keep working until they expire (15 minutes). New tokens are only ever signed with the current one.
     */
    @Bean
    JwtDecoder jwtDecoder(SecretKey k, Props p) {
        JwtDecoder current = NimbusJwtDecoder.withSecretKey(k).macAlgorithm(MacAlgorithm.HS256).build();
        if (p.jwtSecretPrevious() == null || p.jwtSecretPrevious().isBlank()) return current;
        JwtDecoder previous = NimbusJwtDecoder.withSecretKey(hmacKey(p.jwtSecretPrevious(), "dbf.jwt-secret-previous"))
            .macAlgorithm(MacAlgorithm.HS256).build();
        return token -> {
            try {
                return current.decode(token);
            } catch (org.springframework.security.oauth2.jwt.JwtException e) {
                try {
                    return previous.decode(token);
                } catch (org.springframework.security.oauth2.jwt.JwtException ignored) {
                    throw e;
                }
            }
        };
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    @Bean
    CredentialCipher cipher(Props p) {
        return new CredentialCipher(p.encryptionKey(), p.encryptionKeysPrevious());
    }
}
