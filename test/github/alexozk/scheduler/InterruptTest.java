package github.alexozk.scheduler;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Interruption:
 * <ul>
 * <li>a thread blocked in {@link Task#get()} or in a blocking {@code Callable}
 * call gets {@link InterruptedException} promptly when interrupted;</li>
 * <li>{@link Task#getSkippingInterrupted()} returns promptly and keeps the
 * thread's interrupt status;</li>
 * <li>{@link Scheduler#shutdown()} does not interrupt a task that is
 * running.</li>
 * </ul>
 */
public class InterruptTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Interrupt", 2);
        s.start();
        Task never = s.schedule(() -> { }, 60_000);

        AtomicReference<Throwable> fromGet = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                never.get();
            } catch (Throwable ex) {
                fromGet.set(ex);
            }
        });
        waiter.start();
        Thread.sleep(100);
        long t0 = System.currentTimeMillis();
        waiter.interrupt();
        waiter.join(2000);
        check(!waiter.isAlive() && System.currentTimeMillis() - t0 < 500, "get() should stop promptly when interrupted");
        check(fromGet.get() instanceof InterruptedException, "get() should throw InterruptedException, got " + fromGet.get());
        System.out.println("OK   get() throws InterruptedException when interrupted");

        AtomicReference<Throwable> fromCallable = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                s.schedule(() -> "late", 60_000);
            } catch (Throwable ex) {
                fromCallable.set(ex);
            }
        });
        caller.start();
        Thread.sleep(100);
        caller.interrupt();
        caller.join(2000);
        check(fromCallable.get() instanceof InterruptedException, "a blocking Callable call should throw InterruptedException, got " + fromCallable.get());
        System.out.println("OK   a blocking Callable call throws InterruptedException when interrupted");

        AtomicBoolean flagKept = new AtomicBoolean();
        PrintStream err = System.err;
        System.setErr(new PrintStream(OutputStream.nullOutputStream())); // the stack trace is printed on purpose
        Thread skipper = new Thread(() -> {
            never.getSkippingInterrupted();
            flagKept.set(Thread.currentThread().isInterrupted());
        });
        skipper.start();
        Thread.sleep(100);
        skipper.interrupt();
        skipper.join(2000);
        System.setErr(err);
        check(!skipper.isAlive(), "getSkippingInterrupted() should return when interrupted");
        check(flagKept.get(), "getSkippingInterrupted() should keep the thread's interrupt status");
        System.out.println("OK   getSkippingInterrupted() returns and keeps the interrupt status");

        AtomicBoolean interrupted = new AtomicBoolean();
        Task running = s.execute(() -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException ex) {
                interrupted.set(true);
            }
        });
        Thread.sleep(100);
        s.shutdown();
        check(running.isCompleted(), "shutdown() should wait for the running task to finish");
        check(!interrupted.get(), "shutdown() must not interrupt a running task");
        System.out.println("OK   shutdown() lets a running task finish without interrupting it");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
