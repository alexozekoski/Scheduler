package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Soak test of the dynamic mode while it is reconfigured all the time.
 * <p>
 * Producers add one-shot tasks (random delays and priorities), interval tasks
 * (fixed delay and fixed rate) and cancel or reschedule them, while another
 * thread keeps changing {@code setDynamic}, {@code setMaxExecutor},
 * {@code setDynamicIdleTimeout} and {@code setExecutors}. Executors are
 * therefore constantly added, retired and converted. Afterwards:
 * <ul>
 * <li>every one-shot task that was not canceled ran exactly once; canceled ones
 * never ran;</li>
 * <li>no task ever ran twice at the same time;</li>
 * <li>live interval tasks keep running, canceled ones stopped;</li>
 * <li>with the final settings the pool settles back to its minimum, and
 * shutdown stops every thread.</li>
 * </ul>
 * Usage: {@code java github.alexozk.scheduler.DynamicSoakTest [seconds]}
 * (default 10).
 */
public class DynamicSoakTest {

    static final Map<Task, AtomicInteger> runs = new ConcurrentHashMap<>();
    static final Map<Task, AtomicInteger> inFlight = new ConcurrentHashMap<>();
    static final AtomicInteger overlaps = new AtomicInteger();
    static final AtomicInteger pending = new AtomicInteger();
    // bound for one-shot tasks waiting, so the test measures correctness, not overload
    static final int MAX_PENDING = 1000;

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 10;
        Scheduler.SHOW_WARNINGS = false;
        Scheduler s = new Scheduler("DynamicSoak");
        s.setDynamic(true);
        s.setDynamicIdleTimeout(50);
        s.start();

        List<Task> oneShots = new CopyOnWriteList();
        List<Task> intervals = new CopyOnWriteList();
        long end = System.currentTimeMillis() + seconds * 1000L;
        List<Thread> threads = new ArrayList<>();
        for (int p = 0; p < 3; p++) {
            threads.add(new Thread(() -> produce(s, oneShots, intervals, end), "producer-" + p));
        }
        threads.add(new Thread(() -> reconfigure(s, end), "reconfigure"));
        threads.forEach(Thread::start);
        for (Thread t : threads) {
            t.join();
        }

        // final settings: dynamic, no limit, short idle timeout, minimum 1
        s.setExecutors(1);
        s.setMaxExecutor(-1);
        s.setDynamicIdleTimeout(100);
        s.setDynamic(true);
        long drain = System.currentTimeMillis() + 15_000;
        while (s.getNotIntervalTasksSize() > 0 && System.currentTimeMillis() < drain) {
            Thread.sleep(20);
        }
        Thread.sleep(300);

        int lost = 0;
        int ranTwice = 0;
        int ranWhileCanceled = 0;
        for (Task t : oneShots) {
            int n = runs.get(t).get();
            if (t.isCanceled()) {
                // cancel() only succeeds on a task that has not run, so it must never run
                if (n > 0) {
                    ranWhileCanceled++;
                }
            } else if (n == 0) {
                lost++;
            } else if (n > 1) {
                ranTwice++;
            }
        }
        Map<Task, Long> before = new ConcurrentHashMap<>();
        for (Task t : intervals) {
            before.put(t, t.getExecutions());
        }
        Thread.sleep(800);
        int stalled = 0;
        int ranAfterCancel = 0;
        for (Task t : intervals) {
            long delta = t.getExecutions() - before.get(t);
            if (t.isScheduled() && !t.isCanceled() && delta == 0) {
                stalled++;
            }
            if (!t.isScheduled() && delta > 0) {
                ranAfterCancel++;
            }
        }
        for (Task t : intervals) {
            t.cancel();
        }
        long settle = System.currentTimeMillis() + 3000;
        while (s.getExecutors().length > 1 && System.currentTimeMillis() < settle) {
            Thread.sleep(20);
        }
        int finalExecutors = s.getExecutors().length;
        Thread[] last = s.getExecutors();
        s.shutdown();
        int alive = 0;
        for (Thread t : last) {
            if (t.isAlive()) {
                alive++;
            }
        }

        System.out.println("one-shot: " + oneShots.size() + " (lost " + lost + ", ran twice " + ranTwice + ", ran while canceled " + ranWhileCanceled
                + ") | interval: " + intervals.size() + " (stalled " + stalled + ", ran after cancel " + ranAfterCancel + ")"
                + " | overlapping runs " + overlaps + " | temporary executors started " + s.getTemporaryExecutorsStarted()
                + ", peak " + s.getPeakExecutors() + " | final executors " + finalExecutors + ", alive after shutdown " + alive);
        check(lost == 0, lost + " one-shot task(s) never ran");
        check(ranTwice == 0, ranTwice + " one-shot task(s) ran twice");
        check(ranWhileCanceled == 0, ranWhileCanceled + " canceled task(s) ran");
        check(overlaps.get() == 0, overlaps + " run(s) overlapped with another run of the same task");
        check(stalled == 0, stalled + " live interval task(s) stopped running");
        check(ranAfterCancel == 0, ranAfterCancel + " canceled interval task(s) kept running");
        check(finalExecutors == 1, "the pool should settle back to its minimum (1), found " + finalExecutors);
        check(alive == 0, alive + " executor thread(s) still alive after shutdown");
        check(s.getTemporaryExecutorsStarted() > 50, "the soak should have added and retired many executors, only " + s.getTemporaryExecutorsStarted());
        System.out.println("PASS");
    }

    static void produce(Scheduler s, List<Task> oneShots, List<Task> intervals, long end) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        while (System.currentTimeMillis() < end) {
            int op = r.nextInt(100);
            if (op < 60) {
                if (pending.get() > MAX_PENDING) {
                    sleep(1);
                    continue;
                }
                Task[] self = new Task[1];
                self[0] = s.createUnscheduledTask(() -> {
                    body(self[0], 0);
                    pending.decrementAndGet();
                }, r.nextInt(40), 0, r.nextInt(5));
                pending.incrementAndGet();
                runs.put(self[0], new AtomicInteger());
                inFlight.put(self[0], new AtomicInteger());
                self[0].schedule();
                oneShots.add(self[0]);
                if (r.nextInt(8) == 0 && self[0].cancel()) {
                    pending.decrementAndGet();
                }
            } else if (op < 66 && intervals.size() < 60) {
                Task[] self = new Task[1];
                self[0] = s.createUnscheduledTask(() -> body(self[0], 1), r.nextInt(30), 10 + r.nextInt(40), r.nextInt(3))
                        .setFixedRate(r.nextBoolean());
                runs.put(self[0], new AtomicInteger());
                inFlight.put(self[0], new AtomicInteger());
                self[0].schedule();
                intervals.add(self[0]);
            } else if (op < 72 && !intervals.isEmpty()) {
                Task t = intervals.get(r.nextInt(intervals.size()));
                if (r.nextBoolean()) {
                    t.cancel();
                } else if (!t.isScheduled()) {
                    try {
                        t.schedule();
                    } catch (IllegalStateException ignore) {
                        // rescheduled concurrently by another producer
                    }
                }
            }
            if (r.nextInt(10) == 0) {
                sleep(1);
            }
        }
    }

    static void body(Task self, int kind) {
        if (inFlight.get(self).incrementAndGet() > 1) {
            overlaps.incrementAndGet();
        }
        try {
            runs.get(self).incrementAndGet();
            if (ThreadLocalRandom.current().nextInt(4) == 0) {
                sleep(1 + ThreadLocalRandom.current().nextInt(5));
            }
        } finally {
            inFlight.get(self).decrementAndGet();
        }
    }

    static void reconfigure(Scheduler s, long end) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        while (System.currentTimeMillis() < end) {
            switch (r.nextInt(5)) {
                case 0:
                    s.setMaxExecutor(r.nextInt(4) == 0 ? -1 : 1 + r.nextInt(16));
                    break;
                case 1:
                    s.setDynamicIdleTimeout(r.nextInt(200));
                    break;
                case 2:
                    s.setExecutors(1 + r.nextInt(3));
                    break;
                case 3:
                    s.setDynamic(r.nextInt(4) != 0);
                    break;
                default:
                    s.setDynamic(true);
            }
            sleep(5 + r.nextInt(40));
        }
    }

    /**
     * A thread-safe list for the tasks created by the producers.
     */
    static final class CopyOnWriteList extends java.util.concurrent.CopyOnWriteArrayList<Task> {

        private static final long serialVersionUID = 1L;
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
