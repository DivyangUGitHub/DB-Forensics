package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/** Runs the Rego unit tests in real OPA, then checks OPA and the built-in engine agree on every decision. */
@Testcontainers
class OpaPolicyTest {
    static final String OPA_IMAGE = "openpolicyagent/opa:1.23.3";

    @Container static final GenericContainer<?> opa = opaContainer();

    static GenericContainer<?> opaContainer() {
        return new GenericContainer<>(OPA_IMAGE)
            .withCopyFileToContainer(MountableFile.forClasspathResource("policy/authz.rego"), "/policy/authz.rego")
            .withCopyFileToContainer(MountableFile.forClasspathResource("policy/authz_test.rego"), "/policy/authz_test.rego")
            .withCopyFileToContainer(MountableFile.forClasspathResource("policy/data.json"), "/policy/data.json")
            .withCommand("run", "--server", "--addr=0.0.0.0:8181", "--log-level=error", "/policy")
            .withExposedPorts(8181)
            .waitingFor(Wait.forHttp("/health").forPort(8181));
    }

    static String url(GenericContainer<?> c) { return "http://" + c.getHost() + ":" + c.getMappedPort(8181); }

    @Test
    void regoUnitTestsPass() throws Exception {
        var r = opa.execInContainer("/opa", "test", "/policy");
        assertEquals(0, r.getExitCode(), r.getStdout() + r.getStderr());
        assertTrue(r.getStdout().contains("PASS"), r.getStdout());
    }

    @Test
    void opaAndBuiltinAgreeOnEveryDecision() {
        var data = Policy.Data.load();
        Policy builtin = new Policy.Builtin(data), viaOpa = new Policy.Opa(url(opa));
        List<String> roles = new ArrayList<>(data.roleNames());
        roles.add(null);
        roles.add("ROOT");
        List<String> actions = new ArrayList<>(data.allActions());
        actions.add("shell.exec");
        int checked = 0, allowed = 0;
        for (String kind : List.of("human", "service"))
            for (boolean hasOrg : List.of(true, false))
                for (String role : roles)
                    for (String action : actions) {
                        var s = new Policy.Subject(kind, role, hasOrg);
                        boolean b = builtin.allows(s, action);
                        assertEquals(b, viaOpa.allows(s, action), s + " " + action);
                        checked++;
                        if (b) allowed++;
                    }
        assertTrue(checked > 400 && allowed > 50, checked + " decisions, " + allowed + " allowed");
    }

    @Test
    void unreachableOpaDenies() {
        assertFalse(new Policy.Opa("http://127.0.0.1:9").allows(new Policy.Subject("human", "ORGANISATION_ADMIN", true), "instance.read"));
    }
}
