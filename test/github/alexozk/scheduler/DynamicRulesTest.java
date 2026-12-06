package github.alexozk.scheduler;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * The remaining rules of the dynamic mode, where the executor count is the
 * minimum (permanent executors) and {@code maxExecutor} the limit:
 * <ul>
 * <li>a minimum above maxExecutor wins: the permanent executors are kept and no
 * temporary one is added;</li>
 * <li>{@link Scheduler#setExecutors(int)} in dynamic mode changes the minimum
 * and leaves the temporary executors alone;</li>
 * <li>lowering maxExecutor retires idle temporary executors at once and busy
 * ones when they finish;</li>
 * <li>shutdown stops temporary executors too;</li>
 * <li>temporary executors follow the daemon and virtual-thread settings.</li>
 * </ul>
 */
public class DynamicRulesTest {

    public static void main(String[] args) throws Exception {
        minimumAboveMax();
        setExecutorsChangesMinimum();
        loweringMaxRetires();
        shutdownStopsTemporaries();
        temporariesFollowThreadSettings();
        System.out.println("PASS");
    }

    static void minimumAboveMax() throws Exception {
        Scheduler s = new Scheduler("MinAboveMax", 3);
        s.setDynamic(true);
        s.setMaxExecutor(2);
        s.start();
        Blocker b = Blocker.fill(s, 6);
        b.awaitRunning(3);
        check(s.getExecutors().length == 3, "the 3 permanent executors must stay and no temporary may be added, found " + s.getExecutors().length);
        b.release();
        s.shutdown();
        System.out.println("OK   minimum 3 above maxExecutor 2: the 3 permanent executors are kept, none added");
    }

    static void setExecutorsChangesMinimum() throws Exception {
        Scheduler s = new Scheduler("SetMin", 1);
        s.setDynamic(true);
        s.setDynamicIdleTimeout(200);
        s.start();
        s.setExecutors(3);
        check(permanent(s) == 3 && s.getExecutors().length == 3, "setExecutors(3) should give 3 permanent executors, permanent=" + permanent(s));
        Blocker b = Blocker.fill(s, 5);
        b.awaitRunning(5);
        check(s.getExecutors().length >= 5 && permanent(s) == 3, "a burst of 5 should add temporary executors to the 3 permanent, executors=" + s.getExecutors().length);
        s.setExecutors(1);
        check(permanent(s) == 1, "setExecutors(1) should leave 1 permanent executor, permanent=" + permanent(s));
        b.release();
        long t0 = System.currentTimeMillis();
        while (s.getExecutors().length > 1 && System.currentTimeMillis() - t0 < 3000) {
            Thread.sleep(20);
        }
        check(s.getExecutors().length == 1, "after the burst only the new minimum (1) should remain, found " + s.getExecutors().length);
        s.shutdown();
        System.out.println("OK   setExecutors() in dynamic mode changes the minimum; temporaries still retire when idle");
    }

    static void loweringMaxRetires() throws Exception {
        Scheduler s = new Scheduler("LowerMax");
        s.setDynamic(true);
        s.start();
        Blocker b = Blocker.fill(s, 6);
        b.awaitRunning(6);
        b.release();
        for (Task t : b.tasks) {
            t.get(2000);
        }
        Thread.sleep(50);
        check(s.getExecutors().length >= 6, "6 (+1 free) idle executors expected before lowering the limit, found " + s.getExecutors().length);
        s.setMaxExecutor(2);
        Thread.sleep(200);
        check(s.getExecutors().length == 2, "lowering maxExecutor to 2 should retire idle temporaries at once, found " + s.getExecutors().length);

        s.setMaxExecutor(-1);
        Blocker busy = Blocker.fill(s, 5);
        busy.awaitRunning(5);
        s.setMaxExecutor(1);
        Thread.sleep(50);
        check(busy.running.get() == 5, "busy temporaries must not be interrupted when the limit is lowered, running=" + busy.running.get());
        busy.release();
        for (Task t : busy.tasks) {
            t.get(2000);
            check(t.isCompleted() && t.getError() == null, "every busy task should complete normally");
        }
        s.setDynamicIdleTimeout(100);
        long t0 = System.currentTimeMillis();
        while (s.getExecutors().length > 1 && System.currentTimeMillis() - t0 < 3000) {
            Thread.sleep(20);
        }
        check(s.getExecutors().length == 1, "busy temporaries above the limit should retire once idle, found " + s.getExecutors().length);
        s.shutdown();
        System.out.println("OK   lowering maxExecutor: idle temporaries retire at once, busy ones finish first");
    }

    static void shutdownStopsTemporaries() throws Exception {
        Scheduler s = new Scheduler("ShutdownTemp");
        s.setDynamic(true);
        s.start();
        Blocker b = Blocker.fill(s, 4);
        b.awaitRunning(4);
        Thread[] all = s.getExecutors();
        b.release();
        s.shutdown();
        for (Thread t : all) {
            check(!t.isAlive(), "executor " + t.getName() + " should end with shutdown()");
        }
        System.out.println("OK   shutdown() stops the temporary executors too");
    }

    static void temporariesFollowThreadSettings() throws Exception {
        Scheduler daemon = new Scheduler("DaemonTemp");
        daemon.setDaemon(true);
        daemon.setDynamic(true);
        daemon.start();
        Blocker b = Blocker.fill(daemon, 3);
        b.awaitRunning(3);
        for (Thread t : daemon.getExecutors()) {
            check(t.isDaemon(), "temporary executor " + t.getName() + " should be daemon like the scheduler");
        }
        b.release();
        daemon.shutdown();
        if (Runtime.version().feature() >= 21) {
            Method isVirtual = Thread.class.getMethod("isVirtual");
            Scheduler virtual = new Scheduler("VirtualTemp", true);
            virtual.setDynamic(true);
            virtual.start();
            Blocker v = Blocker.fill(virtual, 3);
            v.awaitRunning(3);
            for (Thread t : virtual.getExecutors()) {
                check((Boolean) isVirtual.invoke(t), "temporary executor " + t + " should be a virtual thread");
            }
            v.release();
            virtual.shutdown();
        }
        System.out.println("OK   temporary executors follow the daemon and virtual-thread settings");
    }

    /**
     * Permanent executors that accept tasks (a retiring executor finishing its
     * task is still listed until it ends).
     */
    static int permanent(Scheduler s) {
        int n = 0;
        com.google.gson.JsonArray list = s.toJson().getAsJsonArray("executors");
        for (int i = 0; i < list.size(); i++) {
            com.google.gson.JsonObject ex = list.get(i).getAsJsonObject();
            if (!ex.get("is_temporary").getAsBoolean() && !ex.get("is_retiring").getAsBoolean()) {
                n++;
            }
        }
        return n;
    }

    /**
     * Blocking tasks that run until released.
     */
    static final class Blocker {

        final CountDownLatch release = new CountDownLatch(1);
        final List<Task> tasks = new ArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger running = new java.util.concurrent.atomic.AtomicInteger();

        static Blocker fill(Scheduler s, int n) {
            Blocker b = new Blocker();
            for (int i = 0; i < n; i++) {
                b.tasks.add(s.execute(() -> {
                    b.running.incrementAndGet();
                    try {
                        b.release.await();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    b.running.decrementAndGet();
                }));
            }
            return b;
        }

        void awaitRunning(int n) throws InterruptedException {
            long t0 = System.currentTimeMillis();
            while (running.get() < n && System.currentTimeMillis() - t0 < 3000) {
                Thread.sleep(5);
            }
            Thread.sleep(50); // let anything that should not happen, happen
        }

        void release() {
            release.countDown();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
