package github.alexozk.scheduler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Timing of the scheduling methods:
 * <ul>
 * <li>a delay is honored, in milliseconds and with a {@link TimeUnit};</li>
 * <li>{@code scheduleAtInterval(run, interval)} waits one interval before the
 * first run, {@code scheduleAtInterval(name, run, interval)} runs at once;</li>
 * <li>the interval is counted from the start of each run, not from its
 * end;</li>
 * <li>tasks scheduled before {@code start()} wait for it.</li>
 * </ul>
 */
public class SchedulingTimingTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Timing", 2);
        s.start();

        long t0 = System.currentTimeMillis();
        AtomicLong at = new AtomicLong();
        s.schedule(() -> at.set(System.currentTimeMillis() - t0), 300).get(2000);
        check(at.get() >= 290 && at.get() < 800, "schedule(run, 300) ran after " + at.get() + " ms");
        System.out.println("OK   schedule(run, 300 ms) ran after " + at.get() + " ms");

        long t1 = System.currentTimeMillis();
        s.schedule(() -> at.set(System.currentTimeMillis() - t1), 1, TimeUnit.SECONDS).get(3000);
        check(at.get() >= 990 && at.get() < 1600, "schedule(run, 1, SECONDS) ran after " + at.get() + " ms");
        System.out.println("OK   schedule(run, 1 s) ran after " + at.get() + " ms");

        long t2 = System.currentTimeMillis();
        AtomicLong firstUnnamed = new AtomicLong(-1);
        AtomicLong firstNamed = new AtomicLong(-1);
        Task unnamed = s.scheduleAtInterval(() -> firstUnnamed.compareAndSet(-1, System.currentTimeMillis() - t2), 400);
        Task named = s.scheduleAtInterval("named", () -> firstNamed.compareAndSet(-1, System.currentTimeMillis() - t2), 400);
        Thread.sleep(600);
        unnamed.cancel();
        named.cancel();
        check(firstUnnamed.get() >= 390, "scheduleAtInterval(run, 400) should wait one interval first, ran after " + firstUnnamed.get() + " ms");
        check(firstNamed.get() >= 0 && firstNamed.get() < 150, "scheduleAtInterval(name, run, 400) should run at once, ran after " + firstNamed.get() + " ms");
        System.out.println("OK   first run: (run, interval) after " + firstUnnamed.get() + " ms, (name, run, interval) after " + firstNamed.get() + " ms");

        List<Long> starts = new CopyOnWriteArrayList<>();
        Task periodic = s.scheduleAtInterval(() -> {
            starts.add(System.currentTimeMillis());
            sleep(150);
        }, 0, 250);
        Thread.sleep(1400);
        periodic.cancel();
        double avg = (starts.get(starts.size() - 1) - starts.get(0)) / (double) (starts.size() - 1);
        check(starts.size() >= 4, "the interval task should have run ~6 times, ran " + starts.size());
        check(avg >= 230 && avg < 330, "runs should start every ~250 ms (interval from the start of each run), average " + avg + " ms");
        System.out.println("OK   interval counted from the start of each run (average " + Math.round(avg) + " ms for 250 ms + 150 ms of work)");
        s.shutdown();

        Scheduler notStarted = new Scheduler("NotStarted");
        AtomicLong ranAt = new AtomicLong(-1);
        notStarted.execute(() -> ranAt.set(System.currentTimeMillis()));
        Thread.sleep(300);
        check(ranAt.get() == -1, "a task must not run before start()");
        long startAt = System.currentTimeMillis();
        notStarted.start();
        Thread.sleep(200);
        check(ranAt.get() >= startAt, "a task scheduled before start() should run right after start()");
        notStarted.shutdown();
        System.out.println("OK   tasks scheduled before start() wait for it");
        System.out.println("PASS");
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
