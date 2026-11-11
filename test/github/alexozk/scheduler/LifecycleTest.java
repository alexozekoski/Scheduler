package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lifecycle rules of a {@link Scheduler}: invalid arguments, starting twice,
 * using a scheduler after shutdown, idempotent shutdown, the
 * {@code onShutdown} callback, {@code join()} and the list of running
 * schedulers.
 */
public class LifecycleTest {

    public static void main(String[] args) throws Exception {
        expectThrows(IllegalArgumentException.class, () -> new Scheduler(0), "new Scheduler(0 executors)");
        expectThrows(IllegalArgumentException.class, () -> new Scheduler("x", 1, -1), "new Scheduler with a negative log size");
        Scheduler s = new Scheduler("Lifecycle");
        expectThrows(IllegalArgumentException.class, () -> s.setExecutors(0), "setExecutors(0)");
        expectThrows(IllegalArgumentException.class, () -> s.setLogSize(-1), "setLogSize(-1)");
        System.out.println("OK   invalid arguments are rejected");

        s.setExecutors(3);
        check(!s.isStarted() && !s.isShutdown(), "a new scheduler is neither started nor shut down");
        check(s.getExecutors().length == 0, "no executor threads exist before start()");
        check(!Scheduler.ALL_ALIVE_SCHEDULERS.contains(s), "a scheduler is not alive before start()");
        s.start();
        check(s.isStarted(), "isStarted() should be true after start()");
        check(s.getExecutors().length == 3, "setExecutors(3) before start() should give 3 executors, got " + s.getExecutors().length);
        check(Scheduler.ALL_ALIVE_SCHEDULERS.contains(s), "a started scheduler should be in ALL_ALIVE_SCHEDULERS");
        expectThrows(RuntimeException.class, s::start, "start() twice");
        System.out.println("OK   start(): flags, executors and ALL_ALIVE_SCHEDULERS");

        AtomicInteger callbacks = new AtomicInteger();
        s.onShutdown(callbacks::incrementAndGet);
        Thread[] threads = s.getExecutors();
        s.shutdown();
        s.shutdown();
        check(callbacks.get() == 1, "onShutdown should run exactly once, ran " + callbacks);
        check(s.isShutdown(), "isShutdown() should be true");
        check(!Scheduler.ALL_ALIVE_SCHEDULERS.contains(s), "a shut down scheduler should leave ALL_ALIVE_SCHEDULERS");
        for (Thread t : threads) {
            check(!t.isAlive(), "executor " + t.getName() + " should have ended after shutdown()");
        }
        long t0 = System.currentTimeMillis();
        s.join();
        check(System.currentTimeMillis() - t0 < 100, "join() after shutdown should return at once");
        System.out.println("OK   shutdown(): idempotent, callback once, threads ended, join() returns");

        expectThrows(RuntimeException.class, s::start, "start() after shutdown");
        expectThrows(RuntimeException.class, () -> s.execute(() -> { }), "execute() after shutdown");
        expectThrows(RuntimeException.class, () -> s.schedule(() -> { }, 100), "schedule() after shutdown");
        expectThrows(RuntimeException.class, () -> s.setExecutors(2), "setExecutors() after shutdown");
        Task orphan = s.createUnscheduledTask(() -> { });
        expectThrows(RuntimeException.class, orphan::schedule, "Task.schedule() after shutdown");
        System.out.println("OK   a shut down scheduler rejects new work");

        Scheduler joined = new Scheduler("Join", 2);
        joined.start();
        Thread stopper = new Thread(() -> {
            sleep(300);
            joined.shutdown();
        });
        stopper.start();
        t0 = System.currentTimeMillis();
        joined.join();
        long waited = System.currentTimeMillis() - t0;
        check(waited >= 250 && joined.isShutdown(), "join() should block until another thread shuts the scheduler down, waited " + waited + " ms");
        System.out.println("OK   join() waits for the shutdown (" + waited + " ms)");
        System.out.println("PASS");
    }

    interface Action {

        void run() throws Exception;
    }

    private static void expectThrows(Class<? extends Throwable> type, Action action, String what) {
        try {
            action.run();
        } catch (Throwable ex) {
            if (type.isInstance(ex)) {
                return;
            }
            throw new AssertionError(what + " should throw " + type.getSimpleName() + ", threw " + ex);
        }
        throw new AssertionError(what + " should throw " + type.getSimpleName());
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
