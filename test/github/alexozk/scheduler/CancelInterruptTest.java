package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link Task#cancel(boolean)}: canceling with or without interrupting the run
 * in progress. {@code cancel()} is {@code cancel(false)}.
 * <ul>
 * <li>a running one-shot task: {@code cancel()} and {@code cancel(false)}
 * return {@code false} and the run goes on; {@code cancel(true)} returns
 * {@code true}, interrupts it at once, releases {@code get()}, runs its
 * callbacks once, calls {@code onTaskCanceled} once and counts as canceled,
 * and the task ends canceled, not completed;</li>
 * <li>a running interval task: {@code cancel(true)} interrupts the current run
 * and stops the next ones; {@code cancel(false)} lets the run finish;</li>
 * <li>a waiting task: {@code cancel(true)} removes it like {@code cancel()} and
 * interrupts nobody, not even a task running at that moment;</li>
 * <li>an unscheduled, completed or already canceled task: {@code false}, and
 * nothing is interrupted;</li>
 * <li>a caller blocked in a {@code Callable} call gets
 * {@link CancellationException};</li>
 * <li>a task scheduled again right after {@code cancel(true)}, while its old
 * run is still finishing, runs again exactly once;</li>
 * <li>{@code cancel(true)} at random moments on thousands of short tasks, in
 * every configuration: each task ends canceled or completed (never both, never
 * neither), and no other task is ever interrupted, before or after.</li>
 * </ul>
 */
public class CancelInterruptTest {

    public static void main(String[] args) throws Exception {
        runningOneShot();
        runningInterval();
        waitingTask();
        nothingToCancel();
        callableCaller();
        rescheduleAfterCancelTrue();
        for (String config : TestConfigs.ALL) {
            randomCancels(config);
        }
        System.out.println("PASS");
    }

    static void runningOneShot() throws Exception {
        Scheduler s = new Scheduler("CancelOneShot", 2);
        s.start();
        AtomicInteger listenerCancels = new AtomicInteger();
        s.addTaskListener(new TaskListenerAdapter() {
            @Override
            public void onTaskCanceled(Task task) {
                listenerCancels.incrementAndGet();
            }
        });
        CountDownLatch started = new CountDownLatch(1);
        AtomicLong interruptedAt = new AtomicLong();
        AtomicInteger finallyRuns = new AtomicInteger();
        AtomicInteger catchRuns = new AtomicInteger();
        Task t = s.createUnscheduledTask(self -> {
            started.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException ex) {
                interruptedAt.set(System.nanoTime());
                throw new IllegalStateException("interrupted", ex);
            }
        });
        t.onCatch(ex -> catchRuns.incrementAndGet());
        t.onFinally(finallyRuns::incrementAndGet);
        t.schedule();
        started.await();
        check(!t.cancel(), "cancel() of a running one-shot task should return false");
        check(!t.cancel(false), "cancel(false) of a running one-shot task should return false");
        Thread.sleep(100);
        check(interruptedAt.get() == 0, "cancel(false) must not interrupt the run");
        check(!t.isCanceled(), "a failed cancel leaves the task as it was");
        Thread waiter = new Thread(() -> {
            try {
                t.get();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        waiter.start();
        long canceledAt = System.nanoTime();
        check(t.cancel(true), "cancel(true) of a running one-shot task should return true");
        waiter.join(1000);
        check(!waiter.isAlive(), "get() should return once the task is canceled");
        long deadline = System.currentTimeMillis() + 2000;
        while (finallyRuns.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        double reactMs = (interruptedAt.get() - canceledAt) / 1e6;
        Thread.sleep(100);
        System.out.printf("running one-shot: cancel()/cancel(false) refused; cancel(true) interrupted the run after %.1f ms;"
                + " canceled %b, completed %b, onCatch %d, onFinally %d, onTaskCanceled %d, counter %d%n",
                reactMs, t.isCanceled(), t.isCompleted(), catchRuns.get(), finallyRuns.get(), listenerCancels.get(), s.getTotalTasksCanceled());
        check(interruptedAt.get() != 0 && reactMs < 500, "cancel(true) should interrupt the run at once");
        check(t.isCanceled() && !t.isCompleted(), "after cancel(true) the task ends canceled, not completed");
        check(!t.isScheduled(), "a canceled task is not scheduled");
        check(catchRuns.get() == 1 && finallyRuns.get() == 1, "onCatch and onFinally should run once for the interrupted run");
        check(listenerCancels.get() == 1, "onTaskCanceled should be called once");
        check(s.getTotalTasksCanceled() == 1, "the cancel should be counted once");
        AtomicBoolean nextInterrupted = new AtomicBoolean(true);
        s.execute(() -> nextInterrupted.set(Thread.currentThread().isInterrupted())).get(2000);
        check(!nextInterrupted.get(), "the next task must not start interrupted");
        s.shutdown();
        System.out.println("OK   cancel(true) interrupts a running one-shot task; cancel() and cancel(false) do not");
    }

    static void runningInterval() throws Exception {
        Scheduler s = new Scheduler("CancelInterval", 2);
        s.start();
        for (boolean interrupt : new boolean[]{false, true}) {
            CountDownLatch started = new CountDownLatch(1);
            AtomicInteger runs = new AtomicInteger();
            AtomicBoolean interrupted = new AtomicBoolean();
            AtomicBoolean finished = new AtomicBoolean();
            Task t = s.scheduleAtInterval(self -> {
                runs.incrementAndGet();
                started.countDown();
                try {
                    Thread.sleep(300);
                    finished.set(true);
                } catch (InterruptedException ex) {
                    interrupted.set(true);
                }
            }, 0, 10);
            started.await();
            check(t.cancel(interrupt), "canceling a running interval task should return true");
            Thread.sleep(500);
            System.out.printf("running interval task, cancel(%b): run interrupted %b, run finished %b, runs %d%n",
                    interrupt, interrupted.get(), finished.get(), runs.get());
            check(interrupted.get() == interrupt, "cancel(" + interrupt + ") should " + (interrupt ? "" : "not ") + "interrupt the current run");
            check(finished.get() == !interrupt, "the current run should " + (interrupt ? "stop" : "finish"));
            check(runs.get() == 1, "a canceled interval task must not run again, ran " + runs.get() + " times");
            check(t.isCanceled() && !t.isScheduled(), "the interval task should end canceled");
        }
        s.shutdown();
        System.out.println("OK   running interval task: cancel(true) interrupts the run, cancel(false) lets it finish; no more runs");
    }

    static void waitingTask() throws Exception {
        Scheduler s = new Scheduler("CancelWaiting", 2);
        s.start();
        CountDownLatch busy = new CountDownLatch(1);
        AtomicBoolean bystanderInterrupted = new AtomicBoolean();
        Task bystander = s.execute(() -> {
            busy.countDown();
            try {
                Thread.sleep(400);
            } catch (InterruptedException ex) {
                bystanderInterrupted.set(true);
            }
        });
        busy.await();
        AtomicInteger ran = new AtomicInteger();
        Task waiting = s.schedule(() -> {
            ran.incrementAndGet();
        }, 200);
        Task queued = s.schedule(() -> {
            ran.incrementAndGet();
        }, 60_000);
        check(waiting.cancel(true), "cancel(true) of a waiting task should return true");
        check(queued.cancel(true), "cancel(true) of a queued task should return true");
        bystander.get(2000);
        Thread.sleep(300);
        check(ran.get() == 0, "canceled waiting tasks must not run");
        check(!bystanderInterrupted.get(), "cancel(true) of a waiting task must not interrupt another task that is running");
        check(s.getTasksSize() == 0, "the canceled tasks must leave the queue");
        s.shutdown();
        System.out.println("OK   cancel(true) of waiting tasks removes them and interrupts nobody");
    }

    static void nothingToCancel() throws Exception {
        Scheduler s = new Scheduler("NothingToCancel", 1);
        s.start();
        Task unscheduled = s.createUnscheduledTask(self -> {
        });
        check(!unscheduled.cancel(true), "an unscheduled task cannot be canceled");
        Task done = s.execute(() -> {
        });
        done.get(2000);
        check(!done.cancel(true), "a completed task cannot be canceled");
        Task twice = s.schedule(() -> {
        }, 60_000);
        check(twice.cancel(true), "first cancel(true) should succeed");
        check(!twice.cancel(true), "second cancel(true) should return false");
        AtomicBoolean interrupted = new AtomicBoolean(true);
        s.execute(() -> interrupted.set(Thread.currentThread().isInterrupted())).get(2000);
        check(!interrupted.get(), "nothing should have been interrupted");
        check(!s.cancelTask(null, true), "cancelTask(null, true) returns false");
        s.shutdown();
        System.out.println("OK   cancel(true) of unscheduled, completed or canceled tasks returns false and interrupts nothing");
    }

    static void callableCaller() throws Exception {
        Scheduler s = new Scheduler("CancelCallable", 2);
        s.start();
        AtomicReference<Task> running = new AtomicReference<>();
        s.addTaskListener(new TaskListenerAdapter() {
            @Override
            public void onTaskStarted(Task task) {
                running.set(task); // the task the Callable call created
            }
        });
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> callerGot = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                s.execute((Callable<Integer>) () -> {
                    started.countDown();
                    Thread.sleep(10_000);
                    return 1;
                });
            } catch (Throwable ex) {
                callerGot.set(ex);
            }
        });
        caller.start();
        started.await();
        check(running.get() != null, "the running task should be known");
        check(running.get().cancel(true), "cancel(true) of the Callable task should succeed");
        caller.join(2000);
        System.out.println("blocking Callable call canceled with cancel(true): caller got " + callerGot.get());
        check(!caller.isAlive(), "the caller should be released");
        check(callerGot.get() instanceof CancellationException, "the caller should get CancellationException, got " + callerGot.get());
        s.shutdown();
        System.out.println("OK   a caller blocked in a Callable call gets CancellationException after cancel(true)");
    }

    static void rescheduleAfterCancelTrue() throws Exception {
        Scheduler s = new Scheduler("Reschedule", 2);
        s.start();
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch firstStarted = new CountDownLatch(1);
        Task t = s.createUnscheduledTask(self -> {
            int n = runs.incrementAndGet();
            if (n == 1) {
                firstStarted.countDown();
                long end = System.nanoTime() + 200_000_000L;
                while (System.nanoTime() < end) {
                    Thread.onSpinWait(); // ignores the interrupt: keeps running after cancel(true)
                }
            }
        });
        t.schedule();
        firstStarted.await();
        check(t.cancel(true), "cancel(true) should succeed");
        t.schedule(); // scheduled again while the old run is still finishing
        long deadline = System.currentTimeMillis() + 3000;
        while (runs.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        t.get(2000);
        Thread.sleep(200);
        System.out.printf("scheduled again right after cancel(true), while the old run was finishing: %d runs, completed %b, canceled %b%n",
                runs.get(), t.isCompleted(), t.isCanceled());
        check(runs.get() == 2, "the new schedule should run exactly once, runs: " + runs.get());
        check(t.isCompleted() && !t.isCanceled(), "after the new run the task is completed");
        s.shutdown();
        System.out.println("OK   a task scheduled again after cancel(true) runs once more, and the old run does not disturb it");
    }

    static void randomCancels(String config) throws Exception {
        Scheduler s = TestConfigs.create(config, "RandomCancel");
        int n = 3000;
        List<Task> tasks = new ArrayList<>(n);
        AtomicInteger bodiesFinished = new AtomicInteger();
        AtomicInteger interruptedBodies = new AtomicInteger();
        AtomicInteger strayInterrupts = new AtomicInteger();
        java.util.concurrent.atomic.AtomicIntegerArray sawInterrupt = new java.util.concurrent.atomic.AtomicIntegerArray(n);
        java.util.concurrent.ConcurrentLinkedQueue<Integer> runningNow = new java.util.concurrent.ConcurrentLinkedQueue<>();
        Random r = new Random(config.hashCode());
        for (int i = 0; i < n; i++) {
            final int id = i;
            final long spinNanos = 50_000 + r.nextInt(400_000);
            tasks.add(s.schedule(() -> {
                if (Thread.currentThread().isInterrupted()) {
                    strayInterrupts.incrementAndGet(); // started interrupted
                }
                runningNow.add(id);
                long end = System.nanoTime() + spinNanos;
                while (System.nanoTime() < end) {
                    if (Thread.currentThread().isInterrupted()) {
                        interruptedBodies.incrementAndGet();
                        sawInterrupt.set(id, 1);
                        break;
                    }
                }
                bodiesFinished.incrementAndGet();
            }, r.nextInt(200), r.nextInt(3)));
        }
        AtomicInteger canceledOk = new AtomicInteger();
        Thread canceller = new Thread(() -> {
            Random rr = new Random(7);
            long stopAt = System.nanoTime() + 600_000_000L; // while the tasks are running
            while (System.nanoTime() < stopAt) {
                Integer running = runningNow.poll();
                int id;
                if (running != null) {
                    if (rr.nextInt(3) != 0) {
                        continue; // let most running tasks finish normally
                    }
                    id = running; // a task that has just started: probably still running
                } else if (rr.nextInt(20_000) == 0) {
                    id = rr.nextInt(n); // any task, usually still waiting
                } else {
                    Thread.onSpinWait();
                    continue;
                }
                if (tasks.get(id).cancel(true)) {
                    canceledOk.incrementAndGet();
                }
            }
        });
        canceller.start();
        canceller.join();
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            boolean settled = true;
            for (Task t : tasks) {
                if (!t.isCompleted() && !t.isCanceled()) {
                    settled = false;
                    break;
                }
            }
            if (settled && s.getTasksSize() == 0) {
                break;
            }
            Thread.sleep(10);
        }
        Thread.sleep(100);
        int both = 0;
        int neither = 0;
        int canceled = 0;
        int interruptedButNotCanceled = 0;
        for (int i = 0; i < n; i++) {
            Task t = tasks.get(i);
            both += t.isCompleted() && t.isCanceled() ? 1 : 0;
            neither += !t.isCompleted() && !t.isCanceled() ? 1 : 0;
            canceled += t.isCanceled() ? 1 : 0;
            interruptedButNotCanceled += sawInterrupt.get(i) == 1 && !t.isCanceled() ? 1 : 0;
        }
        // tasks that were never targeted must never have been interrupted
        AtomicInteger checks = new AtomicInteger();
        AtomicInteger cleanAfter = new AtomicInteger();
        for (int i = 0; i < 500; i++) {
            s.execute(() -> {
                if (!Thread.currentThread().isInterrupted()) {
                    cleanAfter.incrementAndGet();
                }
                checks.incrementAndGet();
            });
        }
        deadline = System.currentTimeMillis() + 10_000;
        while (checks.get() < 500 && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        System.out.printf("%-21s %d short tasks, cancel(true) on random ones: %d canceled (%d interrupted while running),"
                + " both states %d, neither %d, started interrupted %d, interrupted without cancel %d, clean afterwards %d/500%n",
                config, n, canceled, interruptedBodies.get(), both, neither, strayInterrupts.get(), interruptedButNotCanceled, cleanAfter.get());
        check(canceled == canceledOk.get(), config + ": " + canceled + " tasks canceled but cancel(true) returned true " + canceledOk.get() + " times");
        check(both == 0, config + ": " + both + " tasks ended both completed and canceled");
        check(neither == 0, config + ": " + neither + " tasks ended neither completed nor canceled");
        check(strayInterrupts.get() == 0, config + ": " + strayInterrupts.get() + " tasks started already interrupted");
        check(interruptedButNotCanceled == 0, config + ": " + interruptedButNotCanceled + " tasks were interrupted without being canceled");
        check(cleanAfter.get() == 500, config + ": " + (500 - cleanAfter.get()) + " later tasks started interrupted");
        check(TestConfigs.awaitQuiet(s, config, 3000) == null, config + ": the scheduler did not settle");
        s.shutdown();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
