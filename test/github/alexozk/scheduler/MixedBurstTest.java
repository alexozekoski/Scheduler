package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Bursts that mix the three kinds of tasks, with one executor, two and four
 * executors and in dynamic mode. Four producer threads send five waves each,
 * and every wave arrives while the tasks of the previous ones are still
 * running:
 * <ul>
 * <li>tasks to run now ({@code execute}), with random priorities; some of them
 * schedule another task from inside their body;</li>
 * <li>tasks with a delay of 1 to 300 ms ({@code schedule}); some are canceled
 * right after being scheduled;</li>
 * <li>interval tasks, fixed delay and fixed rate, every 50 to 200 ms.</li>
 * </ul>
 * Every one-shot task runs exactly once (none lost, none repeated), a task
 * canceled successfully never runs, no delayed task runs early, interval tasks
 * run again and again without overlapping, running early or running too often,
 * nothing runs after cancel, and afterwards the queue is empty, no executor
 * holds a task and a dynamic pool is back to its minimum.
 */
public class MixedBurstTest {

    static final int PRODUCERS = 4;
    static final int WAVES = 5;
    static final int OPS_PER_WAVE = 2000;
    static final int MAX = PRODUCERS * WAVES * OPS_PER_WAVE;

    static final byte NOW = 0;
    static final byte SPAWNER = 1;
    static final byte DELAYED = 2;
    static final byte DELAYED_CANCELED = 3;
    static final byte FIXED_DELAY = 4;
    static final byte FIXED_RATE = 5;

    public static void main(String[] args) throws Exception {
        for (String config : TestConfigs.ALL) {
            run(config);
        }
        System.out.println("PASS");
    }

    static void run(String config) throws Exception {
        Scheduler s = TestConfigs.create(config, "MixedBurst");
        byte[] kind = new byte[MAX];
        boolean[] cancelOk = new boolean[MAX];
        long[] period = new long[MAX];
        AtomicIntegerArray runs = new AtomicIntegerArray(MAX);
        AtomicIntegerArray childRuns = new AtomicIntegerArray(MAX);
        AtomicIntegerArray running = new AtomicIntegerArray(MAX);
        AtomicLongArray from = new AtomicLongArray(MAX);
        AtomicLongArray lastRun = new AtomicLongArray(MAX);
        AtomicInteger ids = new AtomicInteger();
        AtomicInteger oneShotRuns = new AtomicInteger();
        AtomicInteger early = new AtomicInteger();
        AtomicInteger overlaps = new AtomicInteger();
        AtomicIntegerArray waitNow = new AtomicIntegerArray(1001);
        AtomicIntegerArray lateDelayed = new AtomicIntegerArray(1001);
        AtomicIntegerArray latePeriodic = new AtomicIntegerArray(1001);
        List<Task> periodic = Collections.synchronizedList(new ArrayList<>());

        long t0 = System.nanoTime();
        Thread[] producers = new Thread[PRODUCERS];
        for (int p = 0; p < PRODUCERS; p++) {
            final long seed = 1000L * p + config.hashCode();
            producers[p] = new Thread(() -> {
                Random r = new Random(seed);
                for (int w = 0; w < WAVES; w++) {
                    for (int i = 0; i < OPS_PER_WAVE; i++) {
                        int id = ids.getAndIncrement();
                        double x = r.nextDouble();
                        int priority = r.nextInt(11);
                        if (x < 0.48) {
                            kind[id] = NOW;
                            s.execute(self -> {
                                TestConfigs.record(waitNow, TimeSource.now() - self.getStart());
                                runs.incrementAndGet(id);
                                oneShotRuns.incrementAndGet();
                            }, priority);
                        } else if (x < 0.53) {
                            kind[id] = SPAWNER;
                            s.execute(self -> {
                                runs.incrementAndGet(id);
                                oneShotRuns.incrementAndGet();
                                // a task asking for another task to run right now
                                s.execute(child -> {
                                    childRuns.incrementAndGet(id);
                                    oneShotRuns.incrementAndGet();
                                });
                            }, priority);
                        } else if (x < 0.88) {
                            boolean cancel = x >= 0.83;
                            long delay = 1 + r.nextInt(300);
                            kind[id] = cancel ? DELAYED_CANCELED : DELAYED;
                            period[id] = delay;
                            Task t = s.schedule(self -> {
                                long since = TimeSource.now() - self.getStart();
                                if (since < delay) {
                                    early.incrementAndGet();
                                }
                                TestConfigs.record(lateDelayed, since - delay);
                                runs.incrementAndGet(id);
                                oneShotRuns.incrementAndGet();
                            }, delay);
                            if (cancel) {
                                cancelOk[id] = t.cancel();
                            }
                        } else {
                            boolean rate = x >= 0.94;
                            long interval = 50 + r.nextInt(151);
                            kind[id] = rate ? FIXED_RATE : FIXED_DELAY;
                            period[id] = interval;
                            Task t = s.createUnscheduledTask(self -> {
                                long now = TimeSource.now();
                                if (running.incrementAndGet(id) > 1) {
                                    overlaps.incrementAndGet();
                                }
                                lastRun.set(id, now);
                                int run = runs.incrementAndGet(id);
                                if (run == 1) {
                                    from.set(id, self.getStart()); // scheduling time: where the fixed rate grid starts
                                } else {
                                    if (run == 2 && !rate) {
                                        from.set(id, self.getStart()); // fixed delay: the scheduler's start of the first run
                                    }
                                    long since = now - self.getStart();
                                    if (since < interval) {
                                        early.incrementAndGet();
                                    }
                                    TestConfigs.record(latePeriodic, since - interval);
                                }
                                running.decrementAndGet(id);
                            }, 0, interval, priority);
                            t.setFixedRate(rate);
                            t.schedule();
                            periodic.add(t);
                        }
                    }
                    sleep(150); // the next wave arrives while this one is still running
                }
            });
            producers[p].start();
        }
        for (Thread p : producers) {
            p.join();
        }
        double submitMs = (System.nanoTime() - t0) / 1e6;

        int expected = 0;
        int counts[] = new int[6];
        for (int id = 0; id < MAX; id++) {
            counts[kind[id]]++;
            switch (kind[id]) {
                case SPAWNER:
                    expected += 2;
                    break;
                case NOW:
                case DELAYED:
                    expected++;
                    break;
                case DELAYED_CANCELED:
                    expected += cancelOk[id] ? 0 : 1;
                    break;
                default:
                    break;
            }
        }
        long deadline = System.currentTimeMillis() + 60_000;
        while (oneShotRuns.get() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        double drainMs = (System.nanoTime() - t0) / 1e6;
        Thread.sleep(1000); // interval tasks of the last wave run a few more times; a repeated one-shot would show up
        List<Task> toCancel;
        synchronized (periodic) {
            toCancel = new ArrayList<>(periodic);
        }
        for (Task t : toCancel) {
            t.cancel();
        }
        Thread.sleep(300);
        int lost = 0;
        int repeated = 0;
        int canceledButRan = 0;
        int periodicFewRuns = 0;
        int tooMany = 0;
        long periodicRuns = 0;
        int[] snapshot = new int[MAX];
        for (int id = 0; id < MAX; id++) {
            int n = runs.get(id);
            snapshot[id] = n;
            switch (kind[id]) {
                case NOW:
                case DELAYED:
                    lost += n == 0 ? 1 : 0;
                    repeated += n > 1 ? 1 : 0;
                    break;
                case SPAWNER:
                    lost += (n == 0 ? 1 : 0) + (childRuns.get(id) == 0 ? 1 : 0);
                    repeated += (n > 1 ? 1 : 0) + (childRuns.get(id) > 1 ? 1 : 0);
                    break;
                case DELAYED_CANCELED:
                    if (cancelOk[id]) {
                        canceledButRan += n > 0 ? 1 : 0;
                    } else {
                        lost += n == 0 ? 1 : 0;
                        repeated += n > 1 ? 1 : 0;
                    }
                    break;
                default:
                    periodicRuns += n;
                    periodicFewRuns += n < 2 ? 1 : 0;
                    // run k starts at least k - 1 intervals after the anchor; the body time of the
                    // last run is never earlier than its start
                    if (n > 1 && n > 1 + (lastRun.get(id) - from.get(id)) / period[id]) {
                        tooMany++;
                    }
                    break;
            }
        }
        Thread.sleep(300);
        int ranAfterCancel = 0;
        for (int id = 0; id < MAX; id++) {
            if ((kind[id] == FIXED_DELAY || kind[id] == FIXED_RATE) && runs.get(id) != snapshot[id]) {
                ranAfterCancel++;
            }
        }
        String quiet = TestConfigs.awaitQuiet(s, config, 3000);
        System.out.printf("%-21s %d tasks (%d now, %d spawning a child, %d delayed, %d delayed+cancel, %d fixed delay, %d fixed rate):"
                + " sent in %.0f ms, one-shots done in %.0f ms; wait p99 now %d ms, late p99 delayed %d ms, interval %d ms;"
                + " %d interval runs; lost %d, repeated %d, canceled but ran %d, early %d, overlaps %d, too many %d,"
                + " after cancel %d; peak %d executors%n",
                config, MAX, counts[NOW], counts[SPAWNER], counts[DELAYED], counts[DELAYED_CANCELED], counts[FIXED_DELAY], counts[FIXED_RATE],
                submitMs, drainMs, TestConfigs.percentile(waitNow, 0.99), TestConfigs.percentile(lateDelayed, 0.99),
                TestConfigs.percentile(latePeriodic, 0.99), periodicRuns, lost, repeated, canceledButRan, early.get(),
                overlaps.get(), tooMany, ranAfterCancel, s.getPeakExecutors());
        check(lost == 0, config + ": " + lost + " tasks never ran");
        check(repeated == 0, config + ": " + repeated + " one-shot tasks ran more than once");
        check(canceledButRan == 0, config + ": " + canceledButRan + " tasks ran after cancel() returned true");
        check(early.get() == 0, config + ": " + early.get() + " runs started before their delay or interval");
        check(overlaps.get() == 0, config + ": two runs of the same interval task overlapped " + overlaps.get() + " times");
        check(tooMany == 0, config + ": " + tooMany + " interval tasks ran more often than the interval allows");
        check(periodicFewRuns == 0, config + ": " + periodicFewRuns + " interval tasks did not run again after going back to the queue");
        check(ranAfterCancel == 0, config + ": " + ranAfterCancel + " interval tasks ran after being canceled");
        check(quiet == null, config + ": the scheduler did not settle after the burst: " + quiet);
        s.shutdown();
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
