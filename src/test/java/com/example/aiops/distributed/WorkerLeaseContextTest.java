package com.example.aiops.distributed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class WorkerLeaseContextTest {

    @AfterEach
    void clearThreadContext() {
        WorkerLeaseContext.clear();
    }

    @Test
    void bindsAndClearsMonotonicLeaseIdentity() {
        WorkerLeaseContext.bind("run-1", "worker-a", 42L);

        WorkerLeaseContext.Lease lease = WorkerLeaseContext.current();

        assertEquals("run-1", lease.runId());
        assertEquals("worker-a", lease.owner());
        assertEquals(42L, lease.fencingToken());

        WorkerLeaseContext.clear();
        assertNull(WorkerLeaseContext.current());
    }

    @Test
    void leaseIdentityIsThreadConfined() throws Exception {
        WorkerLeaseContext.bind("run-1", "worker-a", 42L);
        var observed = new java.util.concurrent.atomic.AtomicReference<WorkerLeaseContext.Lease>();
        Thread other = new Thread(() -> observed.set(WorkerLeaseContext.current()));
        other.start();
        other.join();

        assertNull(observed.get());
        assertEquals("worker-a", WorkerLeaseContext.current().owner());
    }
}
