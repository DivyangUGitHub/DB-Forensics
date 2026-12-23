package io.dbforensics;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Role-based authorisation: may this subject perform this action? Two engines answer it from the same files
 * (classpath policy/data.json and policy/authz.rego): the built-in Java engine, and Open Policy Agent over HTTP.
 * Both fail closed. Which rows a caller may touch is a separate check, done by organisation id in every query.
 */
public interface Policy {
    record Subject(String kind, String role, boolean hasOrg) {}

    boolean allows(Subject s, String action);

    String engine();

    /** The action a handler method needs. A handler under /api/v1 without one is refused (default deny). */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    @interface Requires {
        String value();

        /** True for the few actions a signed-in person may take before belonging to an organisation. */
        boolean orgOptional() default false;
    }

    /** The decision table from policy/data.json, applied exactly as authz.rego applies it. */
    record Data(Map<String, Set<String>> roles, Set<String> noOrgActions, Set<String> humanOnly) {
        static Data load() {
            try (InputStream in = Policy.class.getResourceAsStream("/policy/data.json")) {
                if (in == null) throw new IllegalStateException("policy/data.json missing from the classpath");
                JsonNode n = JsonMapper.builder().build().readTree(in);
                Map<String, Set<String>> roles = new HashMap<>();
                for (var e : n.get("roles").properties()) roles.put(e.getKey(), strings(e.getValue()));
                return new Data(Map.copyOf(roles), strings(n.get("no_org_actions")), strings(n.get("human_only")));
            } catch (IOException e) {
                throw new IllegalStateException("cannot read policy/data.json", e);
            }
        }

        private static Set<String> strings(JsonNode a) {
            return Set.copyOf(a.valueStream().map(JsonNode::asString).toList());
        }

        Set<String> allActions() {
            var all = new java.util.TreeSet<String>(noOrgActions);
            roles.values().forEach(all::addAll);
            return all;
        }

        List<String> roleNames() { return roles.keySet().stream().sorted().toList(); }
    }

    final class Builtin implements Policy {
        private final Data data;

        public Builtin(Data data) { this.data = data; }

        @Override
        public boolean allows(Subject s, String action) {
            if (s == null || action == null) return false;
            boolean humanOk = "human".equals(s.kind()) || !data.humanOnly().contains(action);
            if (!humanOk) return false;
            if (!s.hasOrg()) return data.noOrgActions().contains(action);
            Set<String> granted = s.role() == null ? null : data.roles().get(s.role());
            return granted != null && granted.contains(action);
        }

        @Override
        public String engine() { return "builtin"; }
    }

    /** Asks an OPA server loaded with authz.rego and data.json. Any error, timeout or non-true answer is a denial. */
    final class Opa implements Policy {
        private static final Logger log = LoggerFactory.getLogger(Opa.class);
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        private final URI uri;
        private final JsonMapper json = JsonMapper.builder().build();

        public Opa(String baseUrl) {
            this.uri = URI.create(baseUrl.replaceAll("/+$", "") + "/v1/data/dbforensics/authz/allow");
        }

        @Override
        public boolean allows(Subject s, String action) {
            if (s == null || action == null) return false;
            var subject = new HashMap<String, Object>();
            subject.put("kind", s.kind());
            subject.put("role", s.role());
            subject.put("has_org", s.hasOrg());
            try {
                String body = json.writeValueAsString(Map.of("input", Map.of("subject", subject, "action", action)));
                var res = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() != 200) {
                    log.warn("OPA answered HTTP {}; denying", res.statusCode());
                    return false;
                }
                JsonNode r = json.readTree(res.body()).get("result");
                return r != null && r.isBoolean() && r.booleanValue();
            } catch (IOException | RuntimeException e) {
                log.warn("OPA unreachable or invalid answer; denying: {}", e.toString());
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        @Override
        public String engine() { return "opa"; }
    }
}
