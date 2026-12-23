package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LockGraphServiceTest {
    static final OffsetDateTime AT = OffsetDateTime.parse("2026-12-23T12:00:10Z");
    static final UUID EV = UUID.randomUUID();

    static LockGraphService.S edge(int blocked, int blocker, Double waitSeconds) {
        return new LockGraphService.S(EV, 1, AT, blocked, blocker, waitSeconds);
    }

    @Test
    void waitingSinceUsesTheLongestDirectWaitBehindTheRoot() {
        // 20 waits for 10 (4.5 s), 30 waits for 20 (1 s): only edges directly behind root 10 count.
        var snap = List.of(edge(20, 10, 4.5), edge(30, 20, 9.0), edge(21, 10, 2.0));
        assertEquals(OffsetDateTime.parse("2026-12-23T12:00:05.500Z"), LockGraphService.waitingSince(AT, snap, 10));
    }

    @Test
    void waitingSinceIsUnknownForOlderEvidenceOrNonsenseValues() {
        assertNull(LockGraphService.waitingSince(AT, List.of(edge(20, 10, null)), 10));
        assertNull(LockGraphService.waitingSince(AT, List.of(edge(20, 10, -1.0)), 10));
        assertNull(LockGraphService.waitingSince(AT, List.of(edge(20, 11, 3.0)), 10));
    }
}
