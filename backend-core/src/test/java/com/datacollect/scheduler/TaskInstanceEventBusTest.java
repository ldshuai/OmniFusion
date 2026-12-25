package com.datacollect.scheduler;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class TaskInstanceEventBusTest {

    @Test
    void wakesWaiterImmediatelyWhenTerminalEventPublished() throws Exception {
        List<Object> published = new ArrayList<>();
        TaskInstanceEventBus bus = new TaskInstanceEventBus(published::add);

        CompletableFuture<Optional<TaskInstanceTerminalEvent>> waiter = CompletableFuture.supplyAsync(() ->
                bus.awaitTerminal(1001L, 10, Optional::empty));

        long deadline = System.currentTimeMillis() + 2000;
        while (!bus.hasActiveWaiters(1001L) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(bus.hasActiveWaiters(1001L));

        TaskInstanceTerminalEvent ev = new TaskInstanceTerminalEvent(
                1001L, "ETL", 20L, "OSM 入仓", "SUCCESS", 397107L, 397107L, null, 1L);
        bus.publishTerminal(ev);

        Optional<TaskInstanceTerminalEvent> res = waiter.get(2, TimeUnit.SECONDS);
        assertTrue(res.isPresent());
        assertEquals("SUCCESS", res.get().status());
        assertEquals(397107L, res.get().outputRows());
        assertEquals(1, published.size());
        assertFalse(bus.hasActiveWaiters(1001L));
    }

    @Test
    void returnsImmediatelyWhenDbProbeFindsAlreadyTerminal() {
        TaskInstanceEventBus bus = new TaskInstanceEventBus();
        TaskInstanceTerminalEvent alreadyDone = new TaskInstanceTerminalEvent(
                1002L, "ETL", 20L, "OSM 入仓", "FAILED", 397107L, 0L, "column geom_wkb does not exist", 1L);

        long t0 = System.nanoTime();
        Optional<TaskInstanceTerminalEvent> res = bus.awaitTerminal(1002L, 30, () -> Optional.of(alreadyDone));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertTrue(res.isPresent());
        assertEquals("FAILED", res.get().status());
        assertTrue(elapsedMs < 500, "Already-terminal probe should return immediately");
        assertFalse(bus.hasActiveWaiters(1002L));
    }

    @Test
    void returnsEmptyCleanlyOnTimeoutAndCleansUpWaiter() {
        TaskInstanceEventBus bus = new TaskInstanceEventBus();
        Optional<TaskInstanceTerminalEvent> res = bus.awaitTerminal(1003L, 1, Optional::empty);
        assertTrue(res.isEmpty());
        assertFalse(bus.hasActiveWaiters(1003L));
    }
}
