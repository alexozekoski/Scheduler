package github.alexozk.scheduler;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The blocking {@code Callable} overloads: they return the result, wait for
 * the delay, rethrow the callable's exception, throw
 * {@link CancellationException} when a shutdown cancels the task, and reject a
 * call from the only executor thread (it would wait for itself).
 */
public class CallableTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Callable");
        s.start();

        Integer value = s.execute(() -> 21 * 2);
        check(value == 42, "execute(Callable) should return 42, got " + value);

        String named = s.execute("named", () -> "hello", 5);
        check("hello".equals(named), "execute(name, Callable, priority) should return the value, got " + named);
        System.out.println("OK   execute(Callable) returns the result");

        long t0 = System.currentTimeMillis();
        String later = s.schedule(() -> "later", 300);
        long waited = System.currentTimeMillis() - t0;
        check("later".equals(later), "schedule(Callable, delay) should return the value");
        check(waited >= 290 && waited < 1500, "schedule(Callable, 300) should block ~300 ms, blocked " + waited + " ms");
        System.out.println("OK   schedule(Callable, delay) waits for the delay (" + waited + " ms)");

        try {
            s.execute(() -> {
                throw new IOException("disk full");
            });
            throw new AssertionError("the callable's exception should be rethrown");
        } catch (IOException expected) {
            check("disk full".equals(expected.getMessage()), "the original exception should be rethrown");
        }
        System.out.println("OK   the callable's checked exception is rethrown as is");

        AtomicReference<Throwable> fromExecutor = new AtomicReference<>();
        s.execute((Runnable) () -> {
            try {
                s.execute(() -> 1);
            } catch (Throwable ex) {
                fromExecutor.set(ex);
            }
        }).get(3000);
        check(fromExecutor.get() instanceof RejectedExecutionException,
                "a blocking call from the only executor should throw RejectedExecutionException, got " + fromExecutor.get());
        System.out.println("OK   blocking call from the single executor is rejected");

        AtomicReference<Throwable> canceled = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                s.schedule(() -> "never", 10_000);
            } catch (Throwable ex) {
                canceled.set(ex);
            }
        });
        waiter.start();
        Thread.sleep(200);
        s.shutdown();
        waiter.join(3000);
        check(!waiter.isAlive(), "the blocked caller should be released by the shutdown");
        check(canceled.get() instanceof CancellationException,
                "a callable canceled by the shutdown should throw CancellationException, got " + canceled.get());
        System.out.println("OK   shutdown cancels a pending callable with CancellationException");

        try {
            s.execute(() -> 1);
            throw new AssertionError("execute(Callable) after shutdown should throw");
        } catch (RuntimeException expected) {
            // expected: the scheduler rejects new tasks
        }
        System.out.println("OK   execute(Callable) after shutdown is rejected");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
