package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Finding schedulers and executors by thread:
 * {@link Scheduler#getSchedulerByCurrentThread()},
 * {@link Scheduler#getSchedulerByThread(Thread)},
 * {@link Scheduler#isCurrentThreadExecutor()},
 * {@link Scheduler#getExecutor(Task)}, plus executor thread names and
 * {@link Scheduler#setName(String)}.
 */
public class SchedulerLookupTest {

    public static void main(String[] args) throws Exception {
        Scheduler a = new Scheduler("Alpha");
        Scheduler b = new Scheduler("Beta", 2);
        a.start();
        b.start();

        AtomicReference<Scheduler> found = new AtomicReference<>();
        AtomicReference<Boolean> isExecutor = new AtomicReference<>();
        AtomicReference<Thread> runningOn = new AtomicReference<>();
        AtomicReference<Executor> executorOfTask = new AtomicReference<>();
        Task[] ref = new Task[1];
        // create first and schedule after, so the body can already see ref[0]
        ref[0] = b.createUnscheduledTask(() -> {
            found.set(Scheduler.getSchedulerByCurrentThread());
            isExecutor.set(b.isCurrentThreadExecutor());
            runningOn.set(Thread.currentThread());
            executorOfTask.set(b.getExecutor(ref[0]));
        });
        ref[0].schedule();
        ref[0].get(2000);

        check(found.get() == b, "inside a task, getSchedulerByCurrentThread() should return its scheduler");
        check(isExecutor.get(), "inside a task, isCurrentThreadExecutor() should be true");
        check(executorOfTask.get() != null && executorOfTask.get().getThread() == runningOn.get(),
                "getExecutor(task) should return the executor running it");
        check(Scheduler.getSchedulerByThread(runningOn.get()) == b, "getSchedulerByThread() should find the owner");
        check(b.isThreadExecutor(runningOn.get()) && !a.isThreadExecutor(runningOn.get()), "isThreadExecutor() per scheduler");
        check(Scheduler.getSchedulerByCurrentThread() == null && !a.isCurrentThreadExecutor(), "the main thread is not an executor");
        check(Scheduler.getSchedulerByThread(null) == null, "getSchedulerByThread(null) should return null");
        // get() returns as soon as the task completes; the executor marks itself idle a moment later
        long deadline = System.currentTimeMillis() + 1000;
        while (b.getExecutor(ref[0]) != null && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        check(b.getExecutor(ref[0]) == null, "getExecutor() of a finished task should return null");
        System.out.println("OK   lookups by thread");

        check(a.getExecutors()[0].getName().equals("Alpha"), "a single executor is named after the scheduler: " + a.getExecutors()[0].getName());
        check(b.getExecutorName(1).equals("Beta#[1]"), "executors of a multi-executor scheduler are named name#[i]: " + b.getExecutorName(1));
        b.setName("Gamma");
        check(b.getName().equals("Gamma"), "setName() should rename the scheduler");
        for (Thread t : b.getExecutors()) {
            check(t.getName().startsWith("Gamma#["), "setName() should rename the executor threads: " + t.getName());
        }
        System.out.println("OK   executor thread names and setName()");

        a.shutdown();
        b.shutdown();
        check(Scheduler.getSchedulerByThread(runningOn.get()) == null, "after shutdown, the thread no longer belongs to a scheduler");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
