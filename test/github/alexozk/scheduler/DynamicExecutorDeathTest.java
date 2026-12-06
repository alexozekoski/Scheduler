package github.alexozk.scheduler;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Recovery when a temporary executor of a dynamic scheduler dies outside the
 * task code: the task it held runs, the replacement is temporary too (so it
 * still retires when idle), and the permanent executor is untouched.
 */
public class DynamicExecutorDeathTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("DynDeath");
        s.setDynamic(true);
        s.setDynamicIdleTimeout(300);
        s.start();
        Thread permanent = s.getExecutors()[0];

        // keep the permanent executor busy so the deadly task lands on a temporary one
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch busy = new CountDownLatch(1);
        Task blocker = s.execute(() -> {
            busy.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        busy.await();
        Thread.sleep(50);

        AtomicBoolean killed = new AtomicBoolean();
        AtomicBoolean diedOnTemporary = new AtomicBoolean();
        AtomicInteger runs = new AtomicInteger();
        Task deadly = new Task(2_000_000, "deadly", (Task t) -> runs.incrementAndGet(), 100, 0, s, 0) {
            @Override
            public long getDelaySystemTime() {
                // only when called by the executor's own loop (the scheduler also calls this
                // method while dispatching, sometimes on an executor thread)
                StackTraceElement caller = Thread.currentThread().getStackTrace()[2];
                boolean fromExecutorLoop = caller.getClassName().equals(Executor.class.getName()) && caller.getMethodName().equals("run");
                Executor ex = s.getExecutorTaskByThread(Thread.currentThread());
                if (fromExecutorLoop && ex != null && ex.isTemporary() && killed.compareAndSet(false, true)) {
                    diedOnTemporary.set(true);
                    throw new Error("temporary executor killed on purpose by the test");
                }
                return super.getDelaySystemTime();
            }
        };
        PrintStream err = System.err;
        System.setErr(new PrintStream(OutputStream.nullOutputStream()));
        try {
            deadly.schedule();
            deadly.get(3000);
            Thread.sleep(100);
        } finally {
            System.setErr(err);
        }
        check(killed.get() && diedOnTemporary.get(), "the test should have killed a temporary executor");
        check(runs.get() == 1 && deadly.isCompleted(), "the task held by the dead executor should run once, ran " + runs);

        int temporaries = 0;
        int permanents = 0;
        for (int i = 0; i < s.toJson().getAsJsonArray("executors").size(); i++) {
            if (s.toJson().getAsJsonArray("executors").get(i).getAsJsonObject().get("is_temporary").getAsBoolean()) {
                temporaries++;
            } else {
                permanents++;
            }
        }
        check(permanents == 1 && permanent.isAlive() && s.getExecutors()[0] == permanent, "the permanent executor must be untouched");
        check(temporaries >= 1, "the replacement executor should be temporary");

        release.countDown();
        blocker.get(2000);
        long t0 = System.currentTimeMillis();
        while (s.getExecutors().length > 1 && System.currentTimeMillis() - t0 < 3000) {
            Thread.sleep(20);
        }
        check(s.getExecutors().length == 1, "the temporary replacement should still retire when idle, executors=" + s.getExecutors().length);
        List<Task> more = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            more.add(s.execute(() -> { }));
        }
        for (Task t : more) {
            t.get(2000);
            check(t.isCompleted(), "the scheduler should keep working after the replacement");
        }
        s.shutdown();
        System.out.println("OK   a dead temporary executor is replaced by a temporary one; its task ran once; the pool shrinks back to 1");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
