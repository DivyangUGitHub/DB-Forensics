package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LockKindTest {
    @Test
    void commonLockTypesAreNamed() {
        assertEquals("row/transaction", LockKind.describe("transactionid", "ShareLock").kind());
        assertEquals("tuple", LockKind.describe("tuple", "ExclusiveLock").kind());
        assertEquals("table", LockKind.describe("relation", "AccessExclusiveLock").kind());
        assertTrue(LockKind.describe("relation", "AccessExclusiveLock").meaning().contains("AccessExclusiveLock"));
        assertEquals("advisory", LockKind.describe("advisory", "ExclusiveLock").kind());
    }

    @Test
    void unknownAndMissingTypesAreReportedNotGuessed() {
        assertEquals("other", LockKind.describe("frobnicate", null).kind());
        assertEquals("unknown", LockKind.describe(null, null).kind());
    }
}
