package github.alexozk.scheduler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Error handling:
 * <ul>
 * <li>the {@link Scheduler#onError(Task, Exception)} hook receives every
 * failure, after the task's {@code onCatch};</li>
 * <li>an {@link Error} (not an exception) is wrapped in an
 * {@link ExecutionException} and does not kill the executor;</li>
 * <li>an exception thrown by {@code onCatch} does not stop {@code onFinally}
 * nor the scheduler;</li>
 * <li>an interval task keeps running after it throws.</li>
 * </ul>
 */
public class ErrorHandlingTest {

    public static void main(String[] args) throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        List<Exception> hookErrors = new CopyOnWriteArrayList<>();
        Scheduler s = new Scheduler("Errors") {
            @Override
            public void onError(Task task, Exception ex) {
                events.add("onError:" + task.getName());
                hookErrors.add(ex);
            }
        };
        s.start();
        Thread executor = s.getExecutors()[0];

        // create, attach the callbacks, then schedule: chaining onCatch after execute() could
        // attach it after the task already ran (then it runs at once, out of order)
        Task failing = s.createUnscheduledTask("failing", (Runnable) () -> {
            throw new IllegalArgumentException("bad input");
        }).onCatch(ex -> events.add("onCatch:failing"));
        failing.schedule();
        failing.get(2000);
        Thread.sleep(50);
        check(events.equals(List.of("onCatch:failing", "onError:failing")), "onCatch should run before the onError hook: " + events);
        check(hookErrors.get(0) instanceof IllegalArgumentException, "onError should receive the exception, got " + hookErrors.get(0));
        System.out.println("OK   onError hook receives the failure after onCatch");

        Task error = s.createUnscheduledTask("error", (Runnable) () -> {
            throw new StackOverflowError("simulated");
        }).onCatch(ex -> { });
        error.schedule();
        error.get(2000);
        Exception wrapped = error.getError();
        check(wrapped instanceof ExecutionException && wrapped.getCause() instanceof StackOverflowError,
                "an Error should be wrapped in ExecutionException, got " + wrapped);
        Task after = s.execute("after", () -> { });
        after.get(2000);
        check(after.isCompleted(), "the next task should run after an Error");
        check(executor.isAlive() && s.getExecutors()[0] == executor, "the executor thread should survive an Error");
        System.out.println("OK   an Error is wrapped in ExecutionException and the executor survives");

        AtomicInteger finallies = new AtomicInteger();
        Task brokenCatch = s.createUnscheduledTask("brokenCatch", (Runnable) () -> {
            throw new IllegalStateException("first");
        }).onCatch(ex -> {
            throw new RuntimeException("onCatch itself fails (intentional)");
        }).onFinally(finallies::incrementAndGet);
        brokenCatch.schedule();
        brokenCatch.get(2000);
        Thread.sleep(50);
        check(finallies.get() == 1, "onFinally should still run when onCatch throws, ran " + finallies);
        System.out.println("OK   an exception in onCatch does not skip onFinally");

        AtomicInteger runs = new AtomicInteger();
        Task flaky = s.scheduleAtInterval("flaky", () -> {
            if (runs.incrementAndGet() % 2 == 0) {
                throw new IllegalStateException("every other run fails");
            }
        }, 0, 50).onCatch(ex -> { });
        Thread.sleep(600);
        flaky.cancel();
        check(runs.get() >= 6, "an interval task should keep running after failures, ran " + runs);
        System.out.println("OK   an interval task keeps running after it throws (" + runs + " runs)");

        s.shutdown();
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
