package github.alexozk.scheduler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The completed-task log ({@link Scheduler#setLogSize(int)}) when its size
 * changes:
 * <ul>
 * <li>it keeps the most recent tasks, oldest first;</li>
 * <li>shrinking drops the oldest entries at once; growing keeps what is there
 * and lets new entries accumulate up to the new size;</li>
 * <li>0 disables and empties it; enabling it again starts empty;</li>
 * <li>changing the size while many tasks complete in parallel and
 * {@code toJson()} is read never breaks and never exceeds the size.</li>
 * </ul>
 */
public class LogSizeTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("LogSize", 2, 5);
        s.start();

        runNamed(s, 1, 8);
        expect(s, "t4", "t5", "t6", "t7", "t8");
        System.out.println("OK   size 5 keeps the last 5, oldest first");

        s.setLogSize(2);
        expect(s, "t7", "t8");
        System.out.println("OK   shrinking to 2 keeps the 2 newest");

        s.setLogSize(6);
        expect(s, "t7", "t8");
        runNamed(s, 9, 11);
        expect(s, "t7", "t8", "t9", "t10", "t11");
        runNamed(s, 12, 14);
        expect(s, "t9", "t10", "t11", "t12", "t13", "t14");
        System.out.println("OK   growing to 6 keeps the entries and fills up to 6");

        s.setLogSize(0);
        check(!s.toJson().has("tasks_completed"), "logSize 0 should remove tasks_completed from toJson()");
        runNamed(s, 15, 16);
        s.setLogSize(3);
        expect(s);
        runNamed(s, 17, 17);
        expect(s, "t17");
        System.out.println("OK   0 disables and empties the log; enabling again starts empty");

        try {
            s.setLogSize(-1);
            throw new AssertionError("setLogSize(-1) should throw IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        check(s.getLogSize() == 3, "a rejected size must not change the log size");
        expect(s, "t17");
        System.out.println("OK   a negative size is rejected and changes nothing");

        // concurrent: tasks completing on 4 executors, size changing, toJson() reading
        s.setExecutors(4);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger oversize = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        Thread resizer = new Thread(() -> {
            int[] sizes = {0, 1, 50, 3, 200, 0, 10, 1000, 7};
            int i = 0;
            while (running.get()) {
                s.setLogSize(sizes[i++ % sizes.length]);
                sleep(3);
            }
        }, "resizer");
        Thread reader = new Thread(() -> {
            try {
                while (running.get()) {
                    JsonObject json = s.toJson();
                    // the size changes concurrently, so compare with the largest size the resizer uses
                    if (json.has("tasks_completed") && json.getAsJsonArray("tasks_completed").size() > 1000) {
                        oversize.incrementAndGet();
                    }
                    reads.incrementAndGet();
                }
            } catch (RuntimeException ex) { // e.g. ConcurrentModificationException
                failure.set(ex);
            }
        }, "reader");
        resizer.start();
        reader.start();
        List<Task> tasks = new ArrayList<>();
        long end = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < end) {
            tasks.add(s.execute(() -> { }));
            if (tasks.size() >= 200) {
                for (Task t : tasks) {
                    t.get(2000);
                }
                tasks.clear();
            }
        }
        running.set(false);
        resizer.join();
        reader.join();
        for (Task t : tasks) {
            t.get(2000);
        }
        check(failure.get() == null, "reading the log while it changes failed: " + failure.get());
        check(oversize.get() == 0, "the log exceeded its size " + oversize + " times");
        s.setLogSize(4);
        runNamed(s, 100, 104);
        expect(s, "t101", "t102", "t103", "t104");
        System.out.println("OK   " + s.getTotalTasksCompleted() + " tasks completed while the size changed and toJson() was read "
                + reads + " times: no error, never over the size, consistent afterwards");

        s.shutdown();
        System.out.println("PASS");
    }

    /**
     * Runs tasks named t{from}..t{to} one after another and waits for each.
     */
    private static void runNamed(Scheduler s, int from, int to) throws InterruptedException {
        for (int i = from; i <= to; i++) {
            s.execute("t" + i, () -> { }).get(2000);
        }
        Thread.sleep(20); // the log entry is written right after get() returns
    }

    private static void expect(Scheduler s, String... names) {
        JsonObject json = s.toJson();
        JsonArray log = json.getAsJsonArray("tasks_completed");
        List<String> actual = new ArrayList<>();
        if (log != null) {
            for (int i = 0; i < log.size(); i++) {
                actual.add(log.get(i).getAsJsonObject().get("name").getAsString());
            }
        }
        check(actual.equals(List.of(names)), "log should be " + List.of(names) + " (size " + s.getLogSize() + "), got " + actual);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
