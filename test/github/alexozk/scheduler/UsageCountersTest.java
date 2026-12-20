package github.alexozk.scheduler;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Usage counters: {@link Scheduler#getTotalTasksScheduled()} and
 * {@link Scheduler#getTotalTasksCanceled()}, next to
 * {@link Scheduler#getTotalTasksCompleted()}:
 * <ul>
 * <li>{@code execute}, {@code schedule}, {@code scheduleAtFixedRate} and
 * {@code Task.schedule()} count once each; an unscheduled task and a call
 * rejected after the shutdown do not count;</li>
 * <li>an interval task counts once, however many times it runs;</li>
 * <li>only a cancel that returns {@code true} counts (not a second cancel, a
 * completed task, a running one-shot task or {@code cancelTask(null)}); a
 * cancel from inside an interval task counts;</li>
 * <li>a task canceled, scheduled again and canceled again counts twice in
 * both counters;</li>
 * <li>the shutdown counts the tasks it cancels, including an interval task
 * that was running, so the counter matches the tasks left canceled;</li>
 * <li>the counters match {@code toJson()} and the
 * {@code onTaskCanceled} listener;</li>
 * <li>eight threads scheduling and canceling at the same time, with one
 * executor, several executors and in dynamic mode: the counters match exactly
 * what the threads did.</li>
 * </ul>
 */
public class UsageCountersTest {

    static final long HOUR = 3_600_000;

    public static void main(String[] args) throws Exception {
        basics();
        intervalCountsOnce();
        rescheduleAndFailedCancels();
        shutdownCancels();
        for (String config : TestConfigs.ALL) {
            concurrent(config);
        }
        System.out.println("PASS");
    }

    static void basics() throws Exception {
        Scheduler s = new Scheduler("Counters", 2);
        s.start();
        check(s.getTotalTasksScheduled() == 0 && s.getTotalTasksCanceled() == 0, "a new scheduler starts at 0");
        List<Task> quick = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            quick.add(s.execute(() -> {
            }));
        }
        for (Task t : quick) {
            t.get(2000);
        }
        List<Task> timeouts = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            timeouts.add(s.schedule(() -> {
            }, HOUR));
        }
        Task unscheduled = s.createUnscheduledTask(self -> {
        });
        check(s.getTotalTasksScheduled() == 15, "5 execute + 10 schedule should count 15, got " + s.getTotalTasksScheduled());
        unscheduled.schedule();
        check(s.getTotalTasksScheduled() == 16, "Task.schedule() should count, got " + s.getTotalTasksScheduled());
        unscheduled.get(2000);
        for (int i = 0; i < 4; i++) {
            check(timeouts.get(i).cancel(), "cancel of a pending timeout should succeed");
        }
        check(s.cancelTask(timeouts.get(4)), "cancelTask of a pending timeout should succeed");
        check(s.getTotalTasksCanceled() == 5, "5 cancels should count 5, got " + s.getTotalTasksCanceled());
        check(s.getTotalTasksCompleted() == 6, "6 tasks ran, got " + s.getTotalTasksCompleted());
        check(s.getTasksSize() == 5, "5 timeouts should still be pending, got " + s.getTasksSize());
        JsonObject json = s.toJson();
        check(json.get("total_tasks_scheduled").getAsLong() == 16, "toJson total_tasks_scheduled should be 16");
        check(json.get("total_tasks_canceled").getAsLong() == 5, "toJson total_tasks_canceled should be 5");
        s.shutdown();
        System.out.printf("basics: scheduled %d, canceled %d (5 by the shutdown), completed %d%n",
                s.getTotalTasksScheduled(), s.getTotalTasksCanceled(), s.getTotalTasksCompleted());
        check(s.getTotalTasksCanceled() == 10, "the shutdown cancels the 5 pending timeouts: 10 in all, got " + s.getTotalTasksCanceled());
        boolean rejected = false;
        try {
            s.schedule(() -> {
            }, 10);
        } catch (RuntimeException ex) {
            rejected = true;
        }
        check(rejected, "scheduling after the shutdown should be rejected");
        check(s.getTotalTasksScheduled() == 16, "a rejected schedule must not count, got " + s.getTotalTasksScheduled());
        System.out.println("OK   execute, schedule and Task.schedule count once; successful cancels count; rejected calls do not");
    }

    static void intervalCountsOnce() throws Exception {
        Scheduler s = new Scheduler("Interval");
        s.start();
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch tenRuns = new CountDownLatch(10);
        Task periodic = s.createUnscheduledTask(self -> {
            runs.incrementAndGet();
            tenRuns.countDown();
        }, 0, 5);
        periodic.schedule();
        AtomicInteger rateRuns = new AtomicInteger();
        Task rate = s.scheduleAtFixedRate(rateRuns::incrementAndGet, 0, 5);
        AtomicInteger selfRuns = new AtomicInteger();
        Task selfCanceling = s.createUnscheduledTask(self -> {
            if (selfRuns.incrementAndGet() == 3) {
                self.cancel(); // from inside its body
            }
        }, 0, 5);
        selfCanceling.schedule();
        check(tenRuns.await(5, java.util.concurrent.TimeUnit.SECONDS), "the interval task should run 10 times");
        Thread.sleep(50);
        check(s.getTotalTasksScheduled() == 3, "3 interval tasks count 3 however many times they run, got " + s.getTotalTasksScheduled());
        check(s.getTotalTasksCanceled() == 1, "the task that canceled itself counts once, got " + s.getTotalTasksCanceled());
        check(periodic.cancel() && rate.cancel(), "canceling the interval tasks should succeed");
        long completed = s.getTotalTasksCompleted();
        System.out.printf("interval: %d + %d + %d runs, scheduled %d, canceled %d, completed %d%n",
                runs.get(), rateRuns.get(), selfRuns.get(), s.getTotalTasksScheduled(), s.getTotalTasksCanceled(), completed);
        check(s.getTotalTasksCanceled() == 3, "3 interval tasks canceled, got " + s.getTotalTasksCanceled());
        check(completed >= 10 + 3, "every run counts as completed, got " + completed);
        s.shutdown();
        check(s.getTotalTasksCanceled() == 3, "nothing was left for the shutdown to cancel, got " + s.getTotalTasksCanceled());
        System.out.println("OK   an interval task counts once when scheduled, not once per run; a cancel from its body counts");
    }

    static void rescheduleAndFailedCancels() throws Exception {
        Scheduler s = new Scheduler("Reschedule", 2);
        s.start();
        Task t = s.createUnscheduledTask(self -> {
        }, HOUR);
        t.schedule();
        check(t.cancel(), "first cancel should succeed");
        check(!t.cancel(), "second cancel should fail");
        t.schedule();
        check(t.cancel(), "cancel after rescheduling should succeed");
        check(s.getTotalTasksScheduled() == 2 && s.getTotalTasksCanceled() == 2,
                "scheduled, canceled, scheduled, canceled: 2 and 2, got " + s.getTotalTasksScheduled() + " and " + s.getTotalTasksCanceled());

        Task done = s.execute(() -> {
        });
        done.get(2000);
        check(!done.cancel(), "a completed task cannot be canceled");
        done.schedule(); // a completed one-shot task can run again
        done.get(2000);
        check(s.getTotalTasksScheduled() == 4, "a completed task scheduled again counts again, got " + s.getTotalTasksScheduled());

        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Task busy = s.execute(() -> {
            running.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        running.await();
        check(!busy.cancel(), "a running one-shot task cannot be canceled");
        release.countDown();
        busy.get(2000);
        check(!s.cancelTask(null), "cancelTask(null) returns false");
        Task never = s.createUnscheduledTask(self -> {
        });
        check(!never.cancel(), "an unscheduled task cannot be canceled");
        System.out.printf("reschedule: scheduled %d, canceled %d%n", s.getTotalTasksScheduled(), s.getTotalTasksCanceled());
        check(s.getTotalTasksScheduled() == 5, "5 schedules in all, got " + s.getTotalTasksScheduled());
        check(s.getTotalTasksCanceled() == 2, "failed cancels must not count, got " + s.getTotalTasksCanceled());
        s.shutdown();
        System.out.println("OK   rescheduling counts again; failed cancels (twice, completed, running, null, unscheduled) do not count");
    }

    static void shutdownCancels() throws Exception {
        Scheduler s = new Scheduler("Shutdown", 2);
        s.start();
        AtomicInteger listenerCancels = new AtomicInteger();
        s.addTaskListener(new TaskListenerAdapter() {
            @Override
            public void onTaskCanceled(Task task) {
                listenerCancels.incrementAndGet();
            }
        });
        List<Task> all = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            all.add(s.schedule(() -> {
            }, HOUR));
        }
        for (int i = 0; i < 30; i++) {
            all.get(i).cancel();
        }
        CountDownLatch inRun = new CountDownLatch(1);
        Task runningInterval = s.createUnscheduledTask(self -> {
            inRun.countDown();
            try {
                Thread.sleep(200);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }, 0, 10);
        runningInterval.schedule();
        all.add(runningInterval);
        inRun.await();
        check(listenerCancels.get() == 30 && s.getTotalTasksCanceled() == 30, "30 cancels before the shutdown");
        s.shutdown(); // cancels 70 pending timeouts; the running interval task finishes and is marked canceled
        int canceledTasks = 0;
        for (Task t : all) {
            canceledTasks += t.isCanceled() ? 1 : 0;
        }
        System.out.printf("shutdown: scheduled %d, canceled %d, tasks left canceled %d, onTaskCanceled calls %d%n",
                s.getTotalTasksScheduled(), s.getTotalTasksCanceled(), canceledTasks, listenerCancels.get());
        check(s.getTotalTasksScheduled() == 101, "101 tasks scheduled, got " + s.getTotalTasksScheduled());
        check(canceledTasks == 101, "every task should end canceled, " + canceledTasks + " are");
        check(s.getTotalTasksCanceled() == 101, "the counter should match the 101 canceled tasks, got " + s.getTotalTasksCanceled());
        check(listenerCancels.get() == 100, "onTaskCanceled for every cancel() (the running interval task is not reported), got "
                + listenerCancels.get());
        System.out.println("OK   the shutdown counts the tasks it cancels, including an interval task that was running");
    }

    static void concurrent(String config) throws Exception {
        Scheduler s = TestConfigs.create(config, "ConcurrentCounters");
        int threads = 8;
        int ops = 5000;
        AtomicLong scheduled = new AtomicLong();
        AtomicLong canceled = new AtomicLong();
        AtomicLong quickDone = new AtomicLong();
        AtomicLong quick = new AtomicLong();
        List<Task> pending = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch go = new CountDownLatch(1);
        Thread[] workers = new Thread[threads];
        for (int w = 0; w < threads; w++) {
            final long seed = 31L * w + config.hashCode();
            workers[w] = new Thread(() -> {
                Random r = new Random(seed);
                List<Task> mine = new ArrayList<>();
                try {
                    go.await();
                } catch (InterruptedException ex) {
                    return;
                }
                for (int i = 0; i < ops; i++) {
                    double x = r.nextDouble();
                    if (x < 0.4) {
                        mine.add(s.schedule(() -> {
                        }, HOUR)); // a timeout that is usually canceled
                        scheduled.incrementAndGet();
                    } else if (x < 0.75) {
                        if (!mine.isEmpty()) {
                            Task t = mine.remove(r.nextInt(mine.size()));
                            if (t.cancel()) {
                                canceled.incrementAndGet();
                            }
                        }
                    } else if (x < 0.95) {
                        s.execute(() -> {
                            quickDone.incrementAndGet();
                        });
                        scheduled.incrementAndGet();
                        quick.incrementAndGet();
                    } else if (!mine.isEmpty()) {
                        // cancel the same task twice: only the first one counts
                        Task t = mine.remove(mine.size() - 1);
                        if (t.cancel()) {
                            canceled.incrementAndGet();
                        }
                        if (t.cancel()) {
                            canceled.incrementAndGet();
                        }
                    }
                }
                pending.addAll(mine);
            });
            workers[w].start();
        }
        go.countDown();
        for (Thread t : workers) {
            t.join();
        }
        long deadline = System.currentTimeMillis() + 10_000;
        while (quickDone.get() < quick.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        // a quick task counts as pending until its executor finishes the bookkeeping of
        // the run, a moment after its body returned: wait for that before counting
        deadline = System.currentTimeMillis() + 3000;
        while (s.getTasksSize() > pending.size() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        long gotScheduled = s.getTotalTasksScheduled();
        long gotCanceled = s.getTotalTasksCanceled();
        int stillPending = s.getTasksSize();
        s.shutdown();
        long afterShutdown = s.getTotalTasksCanceled();
        System.out.printf("%-21s %d threads: scheduled %d (counter %d), canceled %d (counter %d), pending %d, canceled by shutdown %d%n",
                config, threads, scheduled.get(), gotScheduled, canceled.get(), gotCanceled, stillPending, afterShutdown - gotCanceled);
        check(gotScheduled == scheduled.get(), config + ": scheduled counter " + gotScheduled + ", expected " + scheduled.get());
        check(gotCanceled == canceled.get(), config + ": canceled counter " + gotCanceled + ", expected " + canceled.get());
        check(stillPending == pending.size(), config + ": " + stillPending + " tasks pending, expected the " + pending.size() + " timeouts not canceled");
        check(afterShutdown - gotCanceled == pending.size(), config + ": the shutdown should cancel the " + pending.size()
                + " pending timeouts, counted " + (afterShutdown - gotCanceled));
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
