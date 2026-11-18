package io.dbforensics;

/** Plain-language reading of what PostgreSQL reports for a lock that is being waited for. */
public final class LockKind {
    public record Kind(String kind, String meaning) {}

    private LockKind() {}

    public static Kind describe(String locktype, String mode) {
        if (locktype == null) return new Kind("unknown", "PostgreSQL did not report a lock type");
        return switch (locktype) {
            case "transactionid" -> new Kind("row/transaction",
                "waiting for another transaction to finish, usually because it changed a row this statement also needs");
            case "tuple" -> new Kind("tuple",
                "waiting for the right to lock one specific row, queued behind other sessions that want it");
            case "relation" -> new Kind("table",
                "waiting for a table or index lock (" + mode + "); typical of DDL or an explicit LOCK TABLE");
            case "advisory" -> new Kind("advisory", "waiting for an application-defined advisory lock");
            case "virtualxid" -> new Kind("virtual transaction",
                "waiting for a transaction to finish, as some index builds and schema changes do");
            default -> new Kind("other", "lock type " + locktype + (mode == null ? "" : " (" + mode + ")"));
        };
    }
}
