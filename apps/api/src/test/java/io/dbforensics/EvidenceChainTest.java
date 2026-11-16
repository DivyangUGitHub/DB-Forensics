package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvidenceChainTest {
    @Test
    void canonicalJsonIsOrderIndependentAndEscaped() {
        var a = new LinkedHashMap<String, Object>();
        a.put("b", 1L); a.put("a", List.of(Map.of("k", "x\"y\n"), new BigDecimal("1.50")));
        var b = new LinkedHashMap<String, Object>();
        b.put("a", List.of(Map.of("k", "x\"y\n"), new BigDecimal("1.50"))); b.put("b", 1L);
        assertEquals(EvidenceChain.canonicalJson(a), EvidenceChain.canonicalJson(b));
        assertEquals("{\"a\":[{\"k\":\"x\\\"y\\n\"},1.50],\"b\":1}", EvidenceChain.canonicalJson(a));
    }

    @Test
    void nullsAndRawJsonPassThroughAndNonFiniteIsRejected() {
        var m = new LinkedHashMap<String, Object>();
        m.put("n", null); m.put("r", new EvidenceChain.RawJson("{\"z\":1}"));
        assertEquals("{\"n\":null,\"r\":{\"z\":1}}", EvidenceChain.canonicalJson(m));
        assertThrows(IllegalArgumentException.class, () -> EvidenceChain.canonicalJson(Map.of("d", Double.NaN)));
    }

    @Test
    void everyFieldAndTheLinkFeedTheHash() {
        String base = EvidenceChain.recordHash(EvidenceChain.GENESIS, "i", 1, "snapshot", "2026-01-01T00:00:00Z", 1, "p");
        assertNotEquals(base, EvidenceChain.recordHash("1".repeat(64), "i", 1, "snapshot", "2026-01-01T00:00:00Z", 1, "p"));
        assertNotEquals(base, EvidenceChain.recordHash(EvidenceChain.GENESIS, "j", 1, "snapshot", "2026-01-01T00:00:00Z", 1, "p"));
        assertNotEquals(base, EvidenceChain.recordHash(EvidenceChain.GENESIS, "i", 2, "snapshot", "2026-01-01T00:00:00Z", 1, "p"));
        assertNotEquals(base, EvidenceChain.recordHash(EvidenceChain.GENESIS, "i", 1, "other", "2026-01-01T00:00:00Z", 1, "p"));
        assertNotEquals(base, EvidenceChain.recordHash(EvidenceChain.GENESIS, "i", 1, "snapshot", "2026-01-01T00:00:01Z", 1, "p"));
        assertNotEquals(base, EvidenceChain.recordHash(EvidenceChain.GENESIS, "i", 1, "snapshot", "2026-01-01T00:00:00Z", 2, "p"));
        assertNotEquals(base, EvidenceChain.recordHash(EvidenceChain.GENESIS, "i", 1, "snapshot", "2026-01-01T00:00:00Z", 1, "q"));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", EvidenceChain.sha256Hex("abc"));
    }
}
