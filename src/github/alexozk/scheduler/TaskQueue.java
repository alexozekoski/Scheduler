/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 */
package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The scheduler's queue: the tasks that are scheduled but not held by an
 * executor.
 * <p>
 * Tasks that are not due yet are kept in a {@link TreeSet} ordered by
 * {@code (due time, priority descending, id)}, so adding and removing (for
 * example canceling a timeout) cost O(log n), however many tasks are waiting.
 * When tasks become due they move to a separate "ready" area. The next task to
 * run is the ready task with the highest urgency computed at that moment
 * ({@code lateness x (1 + ln(1 + priority))}, see {@link Task#compareKeys}):
 * urgency changes with time, so it cannot be a key of a single tree. But among
 * tasks with the same weight the earliest due is always the most urgent, and
 * that order never changes. Ready tasks are therefore grouped by weight, each
 * group a tree ordered by {@code (due time, priority descending, id)}, and
 * picking the next task only compares the first task of each group.
 * <p>
 * The groups are bands of 1% of the weight ({@link #bandOf(int)}), not exact
 * priority values: the weight grows with the logarithm of the priority, so the
 * whole {@code int} range fits in 313 bands and picking the next task costs at
 * most that many comparisons, however many distinct priorities are
 * waiting (one group per priority value made it quadratic when priorities came
 * from ids, timestamps or scores). Priorities whose weights differ by 1% or
 * more always fall in different bands, so priorities 0 to 28 keep their exact
 * order; inside a band, tasks run by due time, then by priority. A burst
 * of 100,000 tasks due at once costs O(log n) per task.
 * <p>
 * Each entry keeps a snapshot of the task's due time taken when it was added,
 * so the tree stays consistent while the task changes. Every change of a
 * task's timing goes through remove and add (the scheduler re-inserts interval
 * tasks after each run, and {@code setDelay}/{@code setInterval} move the
 * task). Membership is tracked in an identity map, so {@link #contains(Task)}
 * and {@link #remove(Task)} never scan.
 * <p>
 * Not thread-safe: the scheduler guards it with its own lock.
 */
final class TaskQueue implements Iterable<Task> {

    /**
     * A queued task with the snapshot of its ordering key.
     */
    private static final class Entry {

        /**
         * The task.
         */
        final Task task;

        /**
         * When the task is due, taken when it was added.
         */
        final long due;

        /**
         * Priority, taken when the task was added.
         */
        final int priority;

        /**
         * Weight band of the priority ({@link TaskQueue#bandOf(int)}): the ready
         * group of the entry.
         */
        final int band;

        /**
         * Task id, the final tie-breaker.
         */
        final long id;

        /**
         * {@code true} once the entry moved from the tree to the ready groups.
         */
        boolean ready;

        /**
         * Creates an entry for a task.
         *
         * @param task the task
         */
        Entry(Task task) {
            this.task = task;
            this.due = task.dueTime();
            this.priority = task.getPriority();
            this.band = bandOf(priority);
            this.id = task.getId();
        }
    }

    /**
     * Order of tasks that are not due yet: due time first, then the higher
     * priority, then the id. The same rule {@link Task#compareKeys} applies to
     * tasks that are not overdue.
     */
    private static final Comparator<Entry> FUTURE_ORDER = (a, b) -> {
        if (a.due != b.due) {
            return Long.compare(a.due, b.due);
        }
        if (a.priority != b.priority) {
            return Integer.compare(b.priority, a.priority);
        }
        return Long.compare(a.id, b.id);
    };

    /**
     * Tasks not due yet (when last checked), the next due first.
     */
    private final TreeSet<Entry> future = new TreeSet<>(FUTURE_ORDER);

    /**
     * Order inside a group of ready tasks with the same priority: earliest due
     * first (the most urgent), then the id.
     */
    private static final Comparator<Entry> READY_ORDER = (a, b) -> {
        if (a.due != b.due) {
            return Long.compare(a.due, b.due);
        }
        if (a.priority != b.priority) {
            return Integer.compare(b.priority, a.priority);
        }
        return Long.compare(a.id, b.id);
    };

    /**
     * Width of a weight band: weights in the same band differ by less than 1%.
     */
    private static final double BAND_STEP = Math.log(1.01);

    /**
     * Bands of the priorities 0 to 1023, computed once (the common case).
     */
    private static final int[] BAND_CACHE = new int[1024];

    static {
        for (int p = 0; p < BAND_CACHE.length; p++) {
            BAND_CACHE[p] = computeBand(p);
        }
    }

    /**
     * {@return the weight band of a priority: {@code floor(ln(weight) / ln(1.01))},
     * where {@code weight = 1 + ln(1 + max(0, priority))}. Band 0 holds every
     * priority up to 0; {@code Integer.MAX_VALUE} is in band 312}
     *
     * @param priority the priority
     */
    static int bandOf(int priority) {
        if (priority <= 0) {
            return 0;
        }
        if (priority < BAND_CACHE.length) {
            return BAND_CACHE[priority];
        }
        return computeBand(priority);
    }

    /**
     * Computes the weight band of a priority without the cache.
     *
     * @param priority the priority
     * @return the band
     */
    private static int computeBand(int priority) {
        return (int) Math.floor(Math.log(Task.priorityWeight(priority)) / BAND_STEP);
    }

    /**
     * Tasks that are due, waiting for an executor, grouped by weight band.
     */
    private final TreeMap<Integer, TreeSet<Entry>> ready = new TreeMap<>();

    /**
     * Every queued task and its entry.
     */
    private final IdentityHashMap<Task, Entry> entries = new IdentityHashMap<>();

    /**
     * Creates an empty queue.
     */
    TaskQueue() {
    }

    /**
     * Adds a task, taking a snapshot of its due time. A task already in the
     * queue is moved to its new position.
     *
     * @param task the task to add
     */
    void add(Task task) {
        remove(task);
        Entry entry = new Entry(task);
        entries.put(task, entry);
        future.add(entry);
    }

    /**
     * Removes a task.
     *
     * @param task the task to remove
     * @return {@code true} if the task was in the queue
     */
    boolean remove(Task task) {
        Entry entry = entries.remove(task);
        if (entry == null) {
            return false;
        }
        if (entry.ready) {
            TreeSet<Entry> group = ready.get(entry.band);
            group.remove(entry);
            if (group.isEmpty()) {
                ready.remove(entry.band);
            }
        } else {
            future.remove(entry);
        }
        return true;
    }

    /**
     * Checks whether a task is queued, in O(1).
     *
     * @param task the task to look for
     * @return {@code true} if the task is in the queue
     */
    boolean contains(Task task) {
        return entries.containsKey(task);
    }

    /**
     * {@return the number of queued tasks}
     */
    int size() {
        return entries.size();
    }

    /**
     * {@return {@code true} if no task is queued}
     */
    boolean isEmpty() {
        return entries.isEmpty();
    }

    /**
     * Moves the tasks that are due at {@code now} from the tree to the ready
     * groups. Only the first entries of the tree are looked at.
     *
     * @param now the current time
     */
    private void promote(long now) {
        while (!future.isEmpty() && future.first().due <= now) {
            Entry entry = future.pollFirst();
            entry.ready = true;
            ready.computeIfAbsent(entry.band, b -> new TreeSet<>(READY_ORDER)).add(entry);
        }
    }

    /**
     * Returns, without removing it, the task that should run next: the most
     * urgent ready task at {@code now}, or, if none is due, the task that is
     * due first.
     *
     * @param now the current time
     * @return the next task, or {@code null} if the queue is empty
     */
    Task peek(long now) {
        promote(now);
        if (!ready.isEmpty()) {
            // the first task of each weight band is that band's most urgent one (within 1%)
            Task best = null;
            Task.SortKey bestKey = null;
            for (TreeSet<Entry> group : ready.values()) {
                Task.SortKey key = group.first().task.sortKey(now);
                if (best == null || Task.compareKeys(key, bestKey) < 0) {
                    best = key.task;
                    bestKey = key;
                }
            }
            return best;
        }
        return future.isEmpty() ? null : future.first().task;
    }

    /**
     * Empties the queue.
     *
     * @return the tasks that were queued
     */
    List<Task> removeAll() {
        List<Task> all = new ArrayList<>(entries.keySet());
        entries.clear();
        future.clear();
        ready.clear();
        return all;
    }

    /**
     * Lists the queued tasks in execution order at {@code now}: ready tasks by
     * urgency, then the others by due time. Costs O(n log n); meant for
     * debugging and snapshots, not for the scheduling path.
     *
     * @param now the current time
     * @return a new list
     */
    List<Task> snapshot(long now) {
        promote(now);
        List<Task.SortKey> due = new ArrayList<>();
        for (Map.Entry<Integer, TreeSet<Entry>> group : ready.entrySet()) {
            for (Entry entry : group.getValue()) {
                due.add(entry.task.sortKey(now));
            }
        }
        due.sort(Task::compareKeys);
        List<Task> list = new ArrayList<>(entries.size());
        for (Task.SortKey key : due) {
            list.add(key.task);
        }
        for (Entry entry : future) {
            list.add(entry.task);
        }
        return list;
    }

    /**
     * Iterates over the queued tasks in no particular order. The queue must not
     * be changed during the iteration.
     *
     * @return an iterator over the queued tasks
     */
    @Override
    public Iterator<Task> iterator() {
        return entries.keySet().iterator();
    }
}
