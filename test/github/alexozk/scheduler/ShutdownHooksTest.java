package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Several shutdown hooks with {@link Scheduler#onShutdown(Runnable)}:
 * <ul>
 * <li>every hook runs exactly once, in the order it was added, after the
 * executors have stopped, on the thread that called {@code shutdown()};</li>
 * <li>a hook that throws does not stop the next ones;</li>
 * <li>a hook added after the shutdown, or from inside another hook, runs at
 * once on the calling thread;</li>
 * <li>{@code removeShutdownHook} removes one occurrence; the same hook added
 * twice runs twice;</li>
 * <li>{@code shutdown()} called twice, or from inside a task, still runs each
 * hook once;</li>
 * <li>threads adding hooks while another thread shuts down: no hook is lost
 * and none runs twice, with one executor, several executors and in dynamic
 * mode;</li>
 * <li>{@code null} is rejected.</li>
 * </ul>
 */
public class ShutdownHooksTest {

    public static void main(String[] args) throws Exception {
        orderAndOnce();
        throwingHook(); // prints two stack traces on purpose
        lateHooks();
        removeAndDuplicates();
        shutdownTwiceAndFromTask();
        for (String config : TestConfigs.ALL) {
            concurrentAddAndShutdown(config);
        }
        nullRejected();
        System.out.println("PASS");
    }

    static void orderAndOnce() throws Exception {
        Scheduler s = new Scheduler("Hooks", 2);
        s.start();
        AtomicReference<Thread> executorThread = new AtomicReference<>();
        s.execute(self -> executorThread.set(Thread.currentThread())).get(2000);
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger executorsAlive = new AtomicInteger();
        AtomicReference<Thread> hookThread = new AtomicReference<>();
        for (int i = 0; i < 10; i++) {
            final int n = i;
            s.onShutdown(() -> {
                order.add(n);
                hookThread.set(Thread.currentThread());
                if (executorThread.get().isAlive()) {
                    executorsAlive.incrementAndGet();
                }
            });
        }
        check(s.getShutdownHooksCount() == 10, "10 hooks should be waiting, found " + s.getShutdownHooksCount());
        check(s.toJson().get("shutdown_hooks").getAsInt() == 10, "toJson() should report 10 shutdown hooks");
        check(order.isEmpty(), "no hook may run before the shutdown");
        s.shutdown();
        List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            expected.add(i);
        }
        check(order.equals(expected), "hooks should run once each, in the order added: " + order);
        check(executorsAlive.get() == 0, "hooks should run after the executors have stopped");
        check(hookThread.get() == Thread.currentThread(), "hooks should run on the thread that called shutdown()");
        check(s.getShutdownHooksCount() == 0, "no hook should be left after the shutdown");
        System.out.println("OK   10 hooks run once each, in order, after the executors stop, on the shutdown thread");
    }

    static void throwingHook() throws Exception {
        Scheduler s = new Scheduler("Throwing");
        s.start();
        AtomicInteger ran = new AtomicInteger();
        s.onShutdown(ran::incrementAndGet);
        s.onShutdown(() -> {
            throw new IllegalStateException("hook failure (expected by the test)");
        });
        s.onShutdown(() -> {
            throw new AssertionError("hook error (expected by the test)");
        });
        s.onShutdown(ran::incrementAndGet);
        s.shutdown();
        check(ran.get() == 2, "hooks after a failing one should still run, " + ran.get() + " of 2 ran");
        System.out.println("OK   a hook that throws (exception or error) does not stop the next ones");
    }

    static void lateHooks() throws Exception {
        Scheduler s = new Scheduler("Late");
        s.start();
        AtomicInteger nested = new AtomicInteger();
        AtomicReference<Thread> nestedThread = new AtomicReference<>();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        s.onShutdown(() -> {
            order.add("first");
            // added from inside a hook: the shutdown is complete, so it runs right here
            s.onShutdown(() -> {
                order.add("nested");
                nested.incrementAndGet();
                nestedThread.set(Thread.currentThread());
            });
        });
        s.onShutdown(() -> order.add("second"));
        s.shutdown();
        check(order.equals(List.of("first", "nested", "second")), "a hook added inside a hook should run at once: " + order);
        check(nested.get() == 1 && nestedThread.get() == Thread.currentThread(), "the nested hook should run once, on the same thread");
        AtomicInteger late = new AtomicInteger();
        AtomicReference<Thread> lateThread = new AtomicReference<>();
        s.onShutdown(() -> {
            late.incrementAndGet();
            lateThread.set(Thread.currentThread());
        });
        check(late.get() == 1, "a hook added after the shutdown should run at once");
        check(lateThread.get() == Thread.currentThread(), "a late hook runs on the calling thread");
        check(s.getShutdownHooksCount() == 0, "late hooks are not kept");
        System.out.println("OK   hooks added after the shutdown or inside a hook run at once, on the calling thread");
    }

    static void removeAndDuplicates() throws Exception {
        Scheduler s = new Scheduler("Remove");
        s.start();
        AtomicInteger a = new AtomicInteger();
        AtomicInteger b = new AtomicInteger();
        AtomicInteger c = new AtomicInteger();
        Runnable hookA = a::incrementAndGet;
        Runnable hookB = b::incrementAndGet;
        Runnable hookC = c::incrementAndGet;
        s.onShutdown(hookA);
        s.onShutdown(hookB);
        s.onShutdown(hookB);
        s.onShutdown(hookC);
        s.onShutdown(hookC);
        check(s.removeShutdownHook(hookA), "removing an added hook should return true");
        check(!s.removeShutdownHook(hookA), "removing it again should return false");
        check(s.removeShutdownHook(hookC), "removing one occurrence of a duplicated hook should return true");
        check(!s.removeShutdownHook(() -> {
        }), "removing a hook that was never added should return false");
        check(s.getShutdownHooksCount() == 3, "3 hooks should be left, found " + s.getShutdownHooksCount());
        s.shutdown();
        check(a.get() == 0, "a removed hook must not run");
        check(b.get() == 2, "a hook added twice runs twice, ran " + b.get());
        check(c.get() == 1, "a hook added twice and removed once runs once, ran " + c.get());
        check(!s.removeShutdownHook(hookB), "removing after the shutdown has no effect");
        System.out.println("OK   removeShutdownHook removes one occurrence; a hook added twice runs twice");
    }

    static void shutdownTwiceAndFromTask() throws Exception {
        Scheduler s = new Scheduler("Twice", 2);
        s.start();
        AtomicInteger ran = new AtomicInteger();
        s.onShutdown(ran::incrementAndGet);
        s.onShutdown(ran::incrementAndGet);
        s.shutdown();
        s.shutdown();
        check(ran.get() == 2, "two hooks, shutdown() twice: each hook should run once, " + ran.get() + " runs");

        Scheduler t = new Scheduler("FromTask", 2);
        t.start();
        AtomicInteger fromTask = new AtomicInteger();
        CountDownLatch hooksDone = new CountDownLatch(3);
        for (int i = 0; i < 3; i++) {
            t.onShutdown(() -> {
                fromTask.incrementAndGet();
                hooksDone.countDown();
            });
        }
        t.execute(self -> t.shutdown());
        check(hooksDone.await(5, java.util.concurrent.TimeUnit.SECONDS), "hooks should run when shutdown() is called from a task");
        t.shutdown();
        Thread.sleep(100);
        check(fromTask.get() == 3, "each hook should run once when shutting down from a task, " + fromTask.get() + " runs");
        System.out.println("OK   shutdown() twice, or from inside a task, runs each hook once");
    }

    static void concurrentAddAndShutdown(String config) throws Exception {
        Scheduler s = TestConfigs.create(config, "ConcurrentHooks");
        int threads = 8;
        int perThread = 2000;
        AtomicIntegerArray runs = new AtomicIntegerArray(threads * perThread);
        AtomicInteger byShutdown = new AtomicInteger(); // ran with the shutdown
        AtomicInteger atOnce = new AtomicInteger(); // added after it completed: ran on the adding thread
        AtomicReference<Thread> closerThread = new AtomicReference<>();
        for (int i = 0; i < 200; i++) {
            s.execute(self -> {
                // a little work so the shutdown overlaps running tasks
            });
        }
        CountDownLatch go = new CountDownLatch(1);
        Thread[] adders = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int first = t * perThread;
            adders[t] = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException ex) {
                    return;
                }
                for (int i = 0; i < perThread; i++) {
                    final int id = first + i;
                    s.onShutdown(() -> {
                        runs.incrementAndGet(id);
                        if (Thread.currentThread() == closerThread.get()) {
                            byShutdown.incrementAndGet();
                        } else {
                            atOnce.incrementAndGet();
                        }
                    });
                }
            });
            adders[t].start();
        }
        Thread closer = new Thread(() -> {
            try {
                go.await();
                Thread.sleep(1);
            } catch (InterruptedException ex) {
                return;
            }
            s.shutdown();
        });
        closerThread.set(closer);
        closer.start();
        go.countDown();
        for (Thread a : adders) {
            a.join();
        }
        closer.join();
        int lost = 0;
        int twice = 0;
        for (int i = 0; i < runs.length(); i++) {
            lost += runs.get(i) == 0 ? 1 : 0;
            twice += runs.get(i) > 1 ? 1 : 0;
        }
        System.out.printf("%-21s %d hooks added by %d threads during the shutdown (%d ran with it, %d at once): lost %d, ran twice %d%n",
                config, runs.length(), threads, byShutdown.get(), atOnce.get(), lost, twice);
        check(lost == 0, config + ": " + lost + " hooks added during the shutdown never ran");
        check(twice == 0, config + ": " + twice + " hooks ran more than once");
    }

    static void nullRejected() {
        Scheduler s = new Scheduler("Null");
        boolean rejected = false;
        try {
            s.onShutdown(null);
        } catch (NullPointerException ex) {
            rejected = true;
        }
        check(rejected, "onShutdown(null) should throw NullPointerException");
        check(s.getShutdownHooksCount() == 0, "a rejected hook is not kept");
        System.out.println("OK   onShutdown(null) is rejected");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
