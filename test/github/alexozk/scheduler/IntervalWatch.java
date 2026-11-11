package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Test helper that measures, from outside the scheduler, how often a set of
 * interval tasks run and the longest time each one went without running.
 * <p>
 * Each task calls {@link #mark(int)} when it runs. {@link #maxGap(int)} also
 * counts the time since the last run, so a task that stopped for good shows an
 * ever-growing gap. Measuring outside the scheduler matters: a watchdog task
 * scheduled on the same scheduler would be delayed by the same starvation it is
 * trying to detect.
 */
final class IntervalWatch {

    private final String[] names;
    private final AtomicLongArray last;
    private final AtomicLongArray maxGap;
    private final AtomicIntegerArray runs;

    IntervalWatch(String... names) {
        this.names = names;
        this.last = new AtomicLongArray(names.length);
        this.maxGap = new AtomicLongArray(names.length);
        this.runs = new AtomicIntegerArray(names.length);
        resetGaps();
    }

    /**
     * Records a run of task {@code index}.
     */
    void mark(int index) {
        long now = System.currentTimeMillis();
        long gap = now - last.getAndSet(index, now);
        maxGap.accumulateAndGet(index, gap, Math::max);
        runs.incrementAndGet(index);
    }

    /**
     * Starts measuring gaps from now, ignoring what happened before (warm-up).
     */
    void resetGaps() {
        long now = System.currentTimeMillis();
        for (int i = 0; i < names.length; i++) {
            last.set(i, now);
            maxGap.set(i, 0);
        }
    }

    /**
     * @return the longest time, in ms, task {@code index} went without running,
     * including the time since its last run
     */
    long maxGap(int index) {
        return Math.max(maxGap.get(index), System.currentTimeMillis() - last.get(index));
    }

    int runs(int index) {
        return runs.get(index);
    }

    String name(int index) {
        return names[index];
    }

    int size() {
        return names.length;
    }

    String report() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.length; i++) {
            if (i > 0) {
                sb.append(" | ");
            }
            sb.append(names[i]).append(": runs=").append(runs(i)).append(" maxGap=").append(maxGap(i)).append("ms");
        }
        return sb.toString();
    }
}
