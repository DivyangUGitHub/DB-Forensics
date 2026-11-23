package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class PlanGuardTest {
    @Test
    void ordinaryStatementsAndLeadingCommentsPass() {
        assertEquals("select 1 from t where a = $1", PlanGuard.check("  select 1 from t where a = $1 "));
        PlanGuard.check("/* app=api */ select * from t");
        PlanGuard.check("-- tag\nUPDATE t SET a = $1");
        PlanGuard.check("(select 1) union (select 2)");
        PlanGuard.check("WITH x AS (SELECT 1) SELECT * FROM x");
    }

    @Test
    void anythingElseIsRefused() {
        for (String bad : new String[] {"select 1; drop table t", "drop table t", "create index i on t(a)", "copy t to program 'x'",
                "call p()", "do $$ begin end $$", "vacuum t", "explain select 1", "<insufficient privilege>", "", "   ", "select 1\0"}) {
            assertThrows(IllegalArgumentException.class, () -> PlanGuard.check(bad), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> PlanGuard.check("select " + "x".repeat(10_001)));
        assertThrows(IllegalArgumentException.class, () -> PlanGuard.check(null));
    }
}
