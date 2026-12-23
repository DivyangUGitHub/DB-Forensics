package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SqlReviewTest {
    static void proposed(String sql) { assertTrue(SqlReview.review(sql).proposed(), sql + " -> " + SqlReview.review(sql).reason()); }
    static void rejected(String sql) { assertFalse(SqlReview.review(sql).proposed(), sql + " should be rejected"); }

    @Test
    void readOnlyDiagnosticsAreProposed() {
        proposed("select pid, state, wait_event from pg_stat_activity where state <> 'idle'");
        proposed("WITH w AS (select pid from pg_locks where not granted) select count(*) from w;");
        proposed("EXPLAIN (FORMAT JSON) select * from orders where id = 1");
        proposed("select case when granted then 'held' else 'waiting' end from pg_locks");
        proposed("select 'drop table x; delete' as text_only");
        proposed("SHOW max_connections");
        proposed("select last_analyze, last_autovacuum from pg_stat_user_tables");
    }

    @Test
    void anythingThatWritesExecutesOrHidesIsRejected() {
        rejected("DROP TABLE orders");
        rejected("select 1; drop table orders");
        rejected("EXPLAIN ANALYZE delete from orders");
        rejected("explain analyse select 1");
        rejected("with d as (delete from orders returning *) select * from d");
        rejected("select * into stolen from orders");
        rejected("select pg_terminate_backend(123)");
        rejected("SeLeCt pg_TERMINATE_backend (123)");
        rejected("select pg_cancel_backend(pid) from pg_stat_activity");
        rejected("select pg_sleep(600)");
        rejected("select lo_import('/etc/passwd')");
        rejected("select pg_read_file('postgresql.conf')");
        rejected("select set_config('statement_timeout', '0', false)");
        rejected("select * from dblink('host=evil', 'select 1') as t(x int)");
        rejected("copy orders to '/tmp/out'");
        rejected("DO $$ begin perform 1; end $$");
        rejected("select 1 -- harmless");
        rejected("select /* hidden */ 1");
        rejected("select \u0430 from orders");      // Cyrillic letter that looks like a Latin a
        rejected("select 1\u202E");                  // bidirectional override
        rejected("vacuum full orders");
        rejected("");
        rejected("select " + "x,".repeat(3000) + "1");
    }
}
