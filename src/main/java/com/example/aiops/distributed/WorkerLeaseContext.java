package com.example.aiops.distributed;

/** Execution-thread identity used to fence all lifecycle checkpoints. */
public final class WorkerLeaseContext {
    private static final ThreadLocal<Lease> CURRENT = new ThreadLocal<>();
    private WorkerLeaseContext() {}
    public static void bind(String runId, String owner, long token) {
        CURRENT.set(new Lease(runId, owner, token));
    }
    public static Lease current() { return CURRENT.get(); }
    public static void clear() { CURRENT.remove(); }
    public record Lease(String runId, String owner, long fencingToken) {}
}
