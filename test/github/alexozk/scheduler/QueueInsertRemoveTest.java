package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Integrity of the queue under many inserts and removals: 3000 one-shot tasks
 * with random delays and 100 interval tasks, where many are canceled with
 * {@link Task#cancel()} or {@link Scheduler#cancelTask(Task)}, some canceled
 * tasks are scheduled again and some live tasks get a new delay. Afterwards:
 * <ul>
 * <li>a canceled task never runs; every other one-shot task runs exactly
 * once, never before it is due;</li>
 * <li>on a single executor, the one-shot tasks run in due-time order;</li>
 * <li>canceled interval tasks stop, live ones keep running;</li>
 * <li>the task counts are exact at every step and the queue ends empty.</li>
 * </ul>
 */
public class QueueInsertRemoveTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("InsertRemove", 1);
        Random random = new Random(2026);
        Map<Task, Long> ranAt = new ConcurrentHashMap<>();
        List<Task> runOrder = new CopyOnWriteArrayList<>();
        AtomicInteger duplicateRuns = new AtomicInteger();

        List<Task> oneShots = new ArrayList<>();
        for (int i = 0; i < 3000; i++) {
            Task[] self = new Task[1];
            self[0] = s.createUnscheduledTask("o" + i, () -> {
                if (ranAt.putIfAbsent(self[0], TimeSource.now()) != null) {
                    duplicateRuns.incrementAndGet();
                }
                runOrder.add(self[0]);
            }, 800 + random.nextInt(1500));
            self[0].schedule();
            oneShots.add(self[0]);
        }
        List<Task> intervals = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            intervals.add(s.scheduleAtInterval("i" + i, () -> { }, 0, 50 + random.nextInt(150)));
        }
        check(s.getTasksSize() == 3100, "3100 tasks should be queued, found " + s.getTasksSize());

        // cancel ~half of the one-shot tasks, alternating Task.cancel() and Scheduler.cancelTask()
        int canceled = 0;
        for (int i = 0; i < oneShots.size(); i += 2) {
            Task t = oneShots.get(i);
            boolean ok = (i / 2) % 2 == 0 ? t.cancel() : s.cancelTask(t);
            check(ok, "cancel() of a waiting task should return true (" + t + ")");
            check(!t.cancel(), "a second cancel() should return false (" + t + ")");
            canceled++;
        }
        check(s.getTasksSize() == 3100 - canceled, "after " + canceled + " cancels the queue should hold " + (3100 - canceled) + ", found " + s.getTasksSize());

        // schedule again every 10th canceled task, and give a new delay to every 7th live task
        int rescheduled = 0;
        for (int i = 0; i < oneShots.size(); i += 20) {
            Task t = oneShots.get(i);
            t.setDelay(900 + random.nextInt(1000));
            t.schedule();
            rescheduled++;
        }
        for (int i = 1; i < oneShots.size(); i += 14) {
            oneShots.get(i).setDelay(800 + random.nextInt(1500));
        }
        int expectedLive = 3000 - canceled + rescheduled;
        check(s.getTasksSize() == expectedLive + 100, "queue should hold " + (expectedLive + 100) + ", found " + s.getTasksSize());
        System.out.println("OK   3100 inserted, " + canceled + " canceled, " + rescheduled + " rescheduled: counts exact");

        s.start();
        Thread.sleep(500);
        // cancel half of the interval tasks while they run
        long[] frozen = new long[intervals.size()];
        for (int i = 0; i < intervals.size(); i += 2) {
            intervals.get(i).cancel();
        }
        Thread.sleep(200);
        for (int i = 0; i < intervals.size(); i += 2) {
            frozen[i] = intervals.get(i).getExecutions();
        }
        Thread.sleep(2600);

        // results
        int ran = 0;
        for (Task t : oneShots) {
            long due = t.getStart() + t.getDelay();
            if (t.isCanceled()) {
                check(!ranAt.containsKey(t), "canceled task " + t + " must not run");
            } else {
                check(ranAt.containsKey(t), "task " + t + " should have run");
                check(ranAt.get(t) >= due, "task " + t + " ran " + (due - ranAt.get(t)) + " ms before it was due");
                ran++;
            }
        }
        check(ran == expectedLive, "expected " + expectedLive + " one-shot runs, got " + ran);
        check(duplicateRuns.get() == 0, duplicateRuns + " task(s) ran twice");
        int outOfOrder = 0;
        for (int i = 1; i < runOrder.size(); i++) {
            Task a = runOrder.get(i - 1);
            Task b = runOrder.get(i);
            if (a.getStart() + a.getDelay() > b.getStart() + b.getDelay()) {
                outOfOrder++;
            }
        }
        check(outOfOrder == 0, outOfOrder + " one-shot task(s) ran out of due-time order");
        System.out.println("OK   " + ran + " one-shot tasks ran once each, in due-time order, none early; canceled ones never ran");

        for (int i = 0; i < intervals.size(); i++) {
            Task t = intervals.get(i);
            if (i % 2 == 0) {
                check(t.getExecutions() == frozen[i], "canceled interval task " + t + " kept running: " + frozen[i] + " -> " + t.getExecutions());
            } else {
                check(t.getExecutions() >= 10, "live interval task " + t + " should keep running, ran " + t.getExecutions());
            }
        }
        check(s.getTasksSize() == 50 && s.getIntervalTasksSize() == 50 && s.getNotIntervalTasksSize() == 0,
                "only the 50 live interval tasks should remain, found " + s.getTasksSize());
        for (Task t : intervals) {
            t.cancel();
        }
        // a task that was running when canceled is still held by its executor until the run
        // ends; it is not re-inserted afterwards
        long deadline = System.currentTimeMillis() + 1000;
        while (s.getTasksSize() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        check(s.getTasksSize() == 0, "the queue should end empty, found " + s.getTasksSize());
        System.out.println("OK   canceled interval tasks stopped, live ones kept running, queue ends empty");
        s.shutdown();
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
