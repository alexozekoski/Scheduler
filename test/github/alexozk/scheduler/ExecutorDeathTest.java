package github.alexozk.scheduler;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Recovery from an executor thread that dies outside the task code.
 * <p>
 * Errors thrown by a task body are caught, so to kill an executor this test
 * (which is in the scheduler's package) uses a {@link Task} subclass whose
 * {@code getDelaySystemTime()} throws an {@link Error} once, in the executor's
 * own loop. The scheduler must put the task back in the queue, start a
 * replacement executor in the same slot, run the task, and keep working.
 */
public class ExecutorDeathTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Death", 1);
        s.start();
        Thread original = s.getExecutors()[0];

        AtomicBoolean killed = new AtomicBoolean();
        AtomicInteger runs = new AtomicInteger();
        Task deadly = new Task(1_000_000, "deadly", (Task t) -> runs.incrementAndGet(), 100, 0, s, 0) {
            @Override
            public long getDelaySystemTime() {
                if (s.isCurrentThreadExecutor() && killed.compareAndSet(false, true)) {
                    throw new Error("executor killed on purpose by the test");
                }
                return super.getDelaySystemTime();
            }
        };

        PrintStream err = System.err;
        System.setErr(new PrintStream(OutputStream.nullOutputStream())); // the dying thread prints the Error
        try {
            deadly.schedule();
            deadly.get(3000);
            original.join(2000);
        } finally {
            System.setErr(err);
        }

        Thread replacement = s.getExecutors()[0];
        System.out.println("original executor alive=" + original.isAlive() + ", replacement=" + replacement.getName()
                + " alive=" + replacement.isAlive() + ", task runs=" + runs);
        check(killed.get(), "the test should have killed the executor");
        check(!original.isAlive(), "the original executor thread should have died");
        check(replacement != original && replacement.isAlive(), "a replacement executor should be running");
        check(replacement.getName().equals(original.getName()), "the replacement should take the same slot and name");
        check(s.getExecutors().length == 1, "the scheduler should still have exactly 1 executor");
        check(runs.get() == 1 && deadly.isCompleted(), "the task held by the dead executor should be requeued and run once, ran " + runs);

        Integer value = s.schedule(() -> 7, 50);
        check(value == 7, "the scheduler should keep working after the replacement");
        s.shutdown();
        check(!replacement.isAlive(), "shutdown() should stop the replacement executor");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
