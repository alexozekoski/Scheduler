/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 */
package github.alexozk.scheduler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A task scheduler backed by a fixed (resizable) number of executor threads.
 * <p>
 * Tasks can run once immediately, once after a delay, or repeatedly at a fixed
 * interval. When several tasks are due at the same time, the most overdue runs
 * first, weighted by its priority (see {@link Task}). With one executor (the
 * default) tasks run strictly one at a time, in order; with more executors they
 * run in parallel.
 *
 * <pre>{@code
 * Scheduler scheduler = new Scheduler("Worker");
 * scheduler.start();
 *
 * scheduler.execute(() -> System.out.println("now"));
 * scheduler.schedule(() -> System.out.println("in 2 s"), 2000);
 * scheduler.scheduleAtInterval(() -> System.out.println("every second"), 1000);
 *
 * String value = scheduler.execute(() -> "result"); // blocks for the result
 *
 * scheduler.shutdown();
 * }</pre>
 *
 * <h2>Dynamic executors</h2>
 * With {@link #setDynamic(boolean)} the scheduler adds temporary executors when
 * tasks are due and every executor is busy, up to {@link #setMaxExecutor(int)}
 * (-1, the default, means no limit), and removes them after they are idle for
 * {@link #setDynamicIdleTimeout(long)}. The permanent executors are always
 * kept. An executor counts as busy only while it runs task code, and new
 * executors start one at a time, so a burst of short tasks keeps the pool
 * small while tasks that block make it grow.
 *
 * <h2>Fixed delay or fixed rate</h2>
 * {@code scheduleAtInterval} counts each interval from the actual start of the
 * previous run (fixed delay), so small delays add up over time.
 * {@code scheduleAtFixedRate} keeps runs on a fixed grid instead; see
 * {@link Task#setFixedRate(boolean)}. All timing uses a monotonic clock, so
 * changing the system clock does not affect delays or intervals.
 *
 * <h2>Runnable or Callable</h2>
 * Overloads taking a {@link Runnable} or {@link TaskRunnable} return the
 * {@link Task} immediately. Overloads taking a {@link Callable} block until the
 * result is ready and return it. A lambda that returns a value (or only
 * throws) matches the {@code Callable} overload, so
 * {@code schedule(() -> compute(), 1000)} blocks. Use a block body,
 * {@code schedule(() -> { compute(); }, 1000)}, or cast to {@code Runnable} to
 * get the {@code Task} instead.
 *
 * <h2>Threads</h2>
 * Executors use platform threads by default, or virtual threads on Java 21+
 * ({@code virtualThread} constructors). They are non-daemon unless
 * {@link #setDaemon(boolean)} is used. Tasks may be scheduled before
 * {@link #start()}; they wait until the executors start.
 *
 * <h2>Errors</h2>
 * A task that throws never kills its executor: the error is stored in the
 * task, passed to {@link Task#onCatch(TaskException)} (or printed) and to
 * {@link #onError(Task, Exception)}.
 *
 * <h2>Thread safety</h2>
 * All public methods are thread-safe and can be called from any thread,
 * including from inside tasks. Listeners and shutdown hooks never run while
 * the scheduler lock is held.
 *
 * @author alexo
 */
public class Scheduler {

    /**
     * Print warnings to {@code System.err} about risky usage, such as waiting for a
     * task result from an executor thread. Default {@code true}.
     */
    public static boolean SHOW_WARNINGS = true;

    /**
     * Global switch for virtual threads. When {@code false}, schedulers created
     * with {@code virtualThread = true} use platform threads instead. Read at
     * construction time. Default {@code true}.
     */
    public static boolean ALLOW_VIRTUAL_THREADS = true;

    /**
     * Every scheduler that has been started and not yet shut down. Synchronize on
     * the list while iterating it.
     */
    public static final List<Scheduler> ALL_ALIVE_SCHEDULERS = Collections.synchronizedList(new ArrayList());

    /**
     * Circular list of the schedulers whose shutdown completed most recently,
     * oldest first, at most {@link #recentlyFinishedSize} of them. Every access
     * synchronizes on the list itself.
     */
    private static final ArrayDeque<Scheduler> RECENTLY_FINISHED = new ArrayDeque<>();

    /**
     * How many finished schedulers {@link #RECENTLY_FINISHED} keeps; 0 (the
     * default) keeps none. Guarded by {@link #RECENTLY_FINISHED}.
     */
    private static int recentlyFinishedSize = 0;

    /**
     * Source of the incremental scheduler ids.
     */
    private static final AtomicLong NEXT_ID = new AtomicLong(1);

    /**
     * Unique id of this scheduler.
     */
    private final long id;

    /**
     * Queue of tasks not yet held by an executor: a tree by due time for tasks
     * not due yet, plus the due tasks, picked by urgency (see {@link TaskQueue}).
     */
    private final TaskQueue tasks = new TaskQueue();

    /**
     * Next task id.
     */
    private volatile long taskId = 1;

    /**
     * Sum of all execution times, in milliseconds.
     */
    private volatile long totalTaskExecutionTime = 0;

    /**
     * Total number of executions.
     */
    private volatile long totalTasksCompleted = 0;

    /**
     * Total number of times a task was scheduled (each {@link Task#schedule()}
     * accepted by the scheduler, including {@code execute} and {@code schedule}).
     * Interval tasks going back to the queue after a run are not counted.
     */
    private volatile long totalTasksScheduled = 0;

    /**
     * Total number of times a task was canceled, by {@link Task#cancel()},
     * {@link #cancelTask(Task)} or {@link #shutdown()}.
     */
    private volatile long totalTasksCanceled = 0;

    /**
     * Shut down automatically when no tasks are left.
     */
    private volatile boolean shutdownOnCompleteAllTasks = false;

    /**
     * Log of the last {@link #logSize} completed tasks, oldest first. A
     * circular array: adding at the end and dropping the oldest are both O(1),
     * with no node allocated per entry. Only used while holding the lock.
     * <p>
     * Each entry is a snapshot ({@link Task#toJson()}) taken when the run ended:
     * an interval task runs many times, and keeping the {@link Task} itself made
     * every entry of it show the values of its latest run (the same line repeated).
     */
    private final ArrayDeque<JsonObject> tasksCompleted = new ArrayDeque<>();

    /**
     * Maximum size of {@link #tasksCompleted}.
     */
    private volatile int logSize = 0;

    /**
     * Executor slots; a slot is {@code null} when its executor ended or was retired.
     */
    private volatile Executor[] executors;

    /**
     * Scheduler name, also used for the executor thread names.
     */
    private String name;

    /**
     * {@code true} if executors run on virtual threads.
     */
    private final boolean virtualThread;

    /**
     * {@code true} if platform executor threads are created as daemon threads.
     */
    private volatile boolean daemon;

    /**
     * {@code true} to add temporary executors on demand (see
     * {@link #setDynamic(boolean)}).
     */
    private volatile boolean dynamic = false;

    /**
     * Upper limit of executors in dynamic mode, or -1 for no limit.
     */
    private volatile int maxExecutor = -1;

    /**
     * How long, in milliseconds, a temporary executor may stay idle before it
     * retires.
     */
    private volatile long dynamicIdleTimeout = 30_000;

    /**
     * Number of temporary executors started by the dynamic mode (guarded by
     * the lock).
     */
    private long temporaryExecutorsStarted = 0;

    /**
     * Number of temporary executors retired by the dynamic mode (guarded by the
     * lock).
     */
    private long temporaryExecutorsRetired = 0;

    /**
     * Largest number of executors alive at the same time (guarded by the lock).
     */
    private int peakExecutors = 0;

    /**
     * {@code true} once {@link #start()} has been called.
     */
    private volatile boolean started = false;

    /**
     * {@code true} once {@link #shutdown()} has been called.
     */
    private volatile boolean isShutdown = false;

    /**
     * {@code true} when no new tasks are accepted (shutting down).
     */
    private volatile boolean closing = false;

    /**
     * {@code true} once the shutdown has finished and its hooks were taken to
     * run; hooks added afterwards run at once.
     */
    private boolean shutdownCompleted = false;

    /**
     * Registered task listeners.
     */
    private final List<TaskListener> listeners = new ArrayList<>();

    /**
     * Hooks added by {@link #onShutdown(Runnable)}, in the order they were added.
     * Guarded by the scheduler lock.
     */
    private final List<Runnable> shutdownHooks = new ArrayList<>();

    /**
     * {@return the scheduler whose executor is the current thread, or {@code null}
     * if the current thread is not an executor}
     */
    public static Scheduler getSchedulerByCurrentThread() {
        return getSchedulerByThread(Thread.currentThread());
    }

    /**
     * Sets how many finished schedulers are kept in the circular list returned
     * by {@link #getRecentlyFinishedSchedulers()}. The default is 0: no
     * scheduler is kept. When the list is full, the oldest one is dropped to
     * make room for the next one that finishes. Lowering the size drops the
     * oldest schedulers at once; 0 empties the list.
     * <p>
     * The schedulers are kept as objects, so their getters and
     * {@link #toJson()} still work after the shutdown (counters, name, id,
     * completed-task log). They hold no running thread; one dropped from the
     * list can be garbage collected.
     *
     * @param size how many finished schedulers to keep, 0 or more
     * @throws IllegalArgumentException if {@code size} is negative
     */
    public static void setRecentlyFinishedSize(int size) {
        if (size < 0) {
            throw new IllegalArgumentException("size must be 0 or more: " + size);
        }
        synchronized (RECENTLY_FINISHED) {
            recentlyFinishedSize = size;
            while (RECENTLY_FINISHED.size() > size) {
                RECENTLY_FINISHED.pollFirst();
            }
        }
    }

    /**
     * {@return how many finished schedulers the circular list keeps; 0 means
     * none (the default)}
     */
    public static int getRecentlyFinishedSize() {
        synchronized (RECENTLY_FINISHED) {
            return recentlyFinishedSize;
        }
    }

    /**
     * {@return a copy of the circular list of recently finished schedulers,
     * oldest first and most recent last}
     * <p>
     * A scheduler enters the list once, when its {@link #shutdown()} completes
     * (after its executors stopped and its queued tasks were canceled, right
     * before its shutdown hooks run). Only the last
     * {@link #setRecentlyFinishedSize(int)} schedulers are kept; the default size
     * is 0, so the list stays empty until a size is set. The copy can be
     * iterated and changed freely: it does not affect the list.
     */
    public static List<Scheduler> getRecentlyFinishedSchedulers() {
        synchronized (RECENTLY_FINISHED) {
            return new ArrayList<>(RECENTLY_FINISHED);
        }
    }

    /**
     * Empties the circular list of recently finished schedulers. The size is
     * kept.
     */
    public static void clearRecentlyFinishedSchedulers() {
        synchronized (RECENTLY_FINISHED) {
            RECENTLY_FINISHED.clear();
        }
    }

    /**
     * Adds a scheduler whose shutdown completed to the circular list, dropping
     * the oldest one when the list is full. Does nothing when the size is 0.
     *
     * @param scheduler the finished scheduler
     */
    private static void addRecentlyFinished(Scheduler scheduler) {
        synchronized (RECENTLY_FINISHED) {
            if (recentlyFinishedSize <= 0) {
                return;
            }
            while (RECENTLY_FINISHED.size() >= recentlyFinishedSize) {
                RECENTLY_FINISHED.pollFirst();
            }
            RECENTLY_FINISHED.addLast(scheduler);
        }
    }

    /**
     * Finds the running scheduler that owns a thread.
     *
     * @param thread the thread to look up, may be {@code null}
     * @return the scheduler whose executor is {@code thread}, or {@code null}
     */
    public static Scheduler getSchedulerByThread(Thread thread) {
        if (thread == null) {
            return null;
        }
        synchronized (ALL_ALIVE_SCHEDULERS) {
            for (Scheduler scheduler : ALL_ALIVE_SCHEDULERS) {
                for (Thread t : scheduler.getExecutors()) {
                    if (t.equals(thread)) {
                        return scheduler;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Creates a scheduler with a default name, 1 executor, no task log, platform threads, non-daemon threads.
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     */
    public Scheduler() {
        this(null);
    }

    /**
     * Creates a scheduler with 1 executor, no task log, platform threads, non-daemon threads.
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param name scheduler name, also used to name the executor threads; {@code null} for a default name
     */
    public Scheduler(String name) {
        this(name, false);
    }

    /**
     * Creates a scheduler with no task log, platform threads, non-daemon threads.
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param name scheduler name, also used to name the executor threads; {@code null} for a default name
     * @param executors number of executor threads, at least 1
     * @throws IllegalArgumentException if {@code executors} is less than 1
     */
    public Scheduler(String name, int executors) {
        this(name, executors, 0, false);
    }

    /**
     * Creates a scheduler with platform threads, non-daemon threads.
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param name scheduler name, also used to name the executor threads; {@code null} for a default name
     * @param executors number of executor threads, at least 1
     * @param logsSize how many completed tasks to keep for {@link #toJson()}; 0 disables the log
     * @throws IllegalArgumentException if {@code executors} is less than 1
     * @throws IllegalArgumentException if {@code logsSize} is negative
     */
    public Scheduler(String name, int executors, int logsSize) {
        this(name, executors, logsSize, false);
    }

    /**
     * Creates a scheduler with a default name, no task log, platform threads, non-daemon threads.
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param executors number of executor threads, at least 1
     * @throws IllegalArgumentException if {@code executors} is less than 1
     */
    public Scheduler(int executors) {
        this(null, executors, 0, false);
    }

    /**
     * Creates a scheduler with a default name, 1 executor, no task log, non-daemon threads (virtual threads are always daemon).
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param virtualThread run executors on virtual threads; only takes effect on Java 21+ when
     * {@link #ALLOW_VIRTUAL_THREADS} is {@code true}
     */
    public Scheduler(boolean virtualThread) {
        this(null, virtualThread);
    }

    /**
     * Creates a scheduler with a default name, no task log, non-daemon threads (virtual threads are always daemon).
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param executors number of executor threads, at least 1
     * @param virtualThread run executors on virtual threads; only takes effect on Java 21+ when
     * {@link #ALLOW_VIRTUAL_THREADS} is {@code true}
     * @throws IllegalArgumentException if {@code executors} is less than 1
     */
    public Scheduler(int executors, boolean virtualThread) {
        this(null, executors, 0, virtualThread);
    }

    /**
     * Creates a scheduler with no task log, non-daemon threads (virtual threads are always daemon).
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param name scheduler name, also used to name the executor threads; {@code null} for a default name
     * @param executors number of executor threads, at least 1
     * @param virtualThread run executors on virtual threads; only takes effect on Java 21+ when
     * {@link #ALLOW_VIRTUAL_THREADS} is {@code true}
     * @throws IllegalArgumentException if {@code executors} is less than 1
     */
    public Scheduler(String name, int executors, boolean virtualThread) {
        this(name, executors, 0, virtualThread);
    }

    /**
     * Creates a scheduler with 1 executor, no task log, non-daemon threads (virtual threads are always daemon).
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param name scheduler name, also used to name the executor threads; {@code null} for a default name
     * @param virtualThread run executors on virtual threads; only takes effect on Java 21+ when
     * {@link #ALLOW_VIRTUAL_THREADS} is {@code true}
     */
    public Scheduler(String name, boolean virtualThread) {
        this(name, 1, 0, virtualThread);
    }

    /**
     * Creates a scheduler with non-daemon threads (virtual threads are always daemon).
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param name scheduler name, also used to name the executor threads; {@code null} for a default name
     * @param executors number of executor threads, at least 1
     * @param logsSize how many completed tasks to keep for {@link #toJson()}; 0 disables the log
     * @param virtualThread run executors on virtual threads; only takes effect on Java 21+ when
     * {@link #ALLOW_VIRTUAL_THREADS} is {@code true}
     * @throws IllegalArgumentException if {@code executors} is less than 1
     * @throws IllegalArgumentException if {@code logsSize} is negative
     */
    public Scheduler(String name, int executors, int logsSize, boolean virtualThread) {
        this(name, executors, logsSize, virtualThread, false);
    }

    /**
     * Creates a scheduler with no task log.
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param name scheduler name, also used to name the executor threads; {@code null} for a default name
     * @param executors number of executor threads, at least 1
     * @param virtualThread run executors on virtual threads; only takes effect on Java 21+ when
     * {@link #ALLOW_VIRTUAL_THREADS} is {@code true}
     * @param daemon make the executor threads daemon, so they do not keep the JVM alive (see
     * {@link #setDaemon(boolean)})
     * @throws IllegalArgumentException if {@code executors} is less than 1
     */
    public Scheduler(String name, int executors, boolean virtualThread, boolean daemon) {
        this(name, executors, 0, virtualThread, daemon);
    }

    /**
     * Creates a scheduler with 1 executor and no task log.
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param name scheduler name, also used to name the executor threads; {@code null} for a default name
     * @param virtualThread run executors on virtual threads; only takes effect on Java 21+ when
     * {@link #ALLOW_VIRTUAL_THREADS} is {@code true}
     * @param daemon make the executor threads daemon, so they do not keep the JVM alive (see
     * {@link #setDaemon(boolean)})
     */
    public Scheduler(String name, boolean virtualThread, boolean daemon) {
        this(name, 1, 0, virtualThread, daemon);
    }

    /**
     * Creates a scheduler.
     * Call {@link #start()} to start the executors; tasks can be scheduled before that.
     *
     * @param name scheduler name, also used to name the executor threads; {@code null} for a default name
     * @param executors number of executor threads, at least 1
     * @param logsSize how many completed tasks to keep for {@link #toJson()}; 0 disables the log
     * @param virtualThread run executors on virtual threads; only takes effect on Java 21+ when
     * {@link #ALLOW_VIRTUAL_THREADS} is {@code true}
     * @param daemon make the executor threads daemon, so they do not keep the JVM alive (see
     * {@link #setDaemon(boolean)})
     * @throws IllegalArgumentException if {@code executors} is less than 1
     * @throws IllegalArgumentException if {@code logsSize} is negative
     */
    public Scheduler(String name, int executors, int logsSize, boolean virtualThread, boolean daemon) {
        if (executors < 1) {
            throw new IllegalArgumentException("executors < 1");
        }
        setLogSize(logsSize);
        this.id = NEXT_ID.getAndIncrement();
        this.name = name == null ? getClass().getName() + "@" + hashCode() : name;
        this.virtualThread = virtualThread && Runtime.version().feature() >= 21 && ALLOW_VIRTUAL_THREADS;
        this.executors = new Executor[executors];
        this.daemon = daemon;
    }

    /**
     * Creates (but does not start) the executor and thread for a slot.
     *
     * @param index the slot index
     * @param temporary {@code true} for an on-demand executor of a dynamic
     * scheduler
     * @return the new executor
     */
    private Executor createExecutorTask(int index, boolean temporary) {
        Executor executorTask = new Executor(this, index) {
            @Override
            public void onCompleteExecution() {
                // dispatch the queue atomically instead of an unconditional setTask(next),
                // which could overwrite a task received in the meantime
                dispatchQueuedTasks();
                tryShutdownWhenAllTasksCompleted();
            }
        };
        Thread executor;
        if (virtualThread) {
            executor = Thread.ofVirtual().unstarted(executorTask);
        } else {
            executor = new Thread(executorTask);
            // explicit: otherwise the thread would inherit the daemon flag of whoever
            // called start()/setExecutors() (or of the executor being replaced)
            executor.setDaemon(daemon);
        }

        if (name == null) {
            executor.setName("Scheduler " + executor.getId());
        } else {
            executor.setName(getExecutorName(index));
        }
        executorTask.setThread(executor);
        executorTask.setTemporary(temporary);
        return executorTask;
    }

    /**
     * Creates and starts a permanent executor in a slot, growing the slot array
     * if needed.
     *
     * @param index the slot index
     */
    private void startExecutorAt(int index) {
        startExecutorAt(index, false);
    }

    /**
     * Creates and starts an executor in a slot, growing the slot array if needed.
     *
     * @param index the slot index
     * @param temporary {@code true} for an on-demand executor that retires when
     * idle
     */
    private void startExecutorAt(int index, boolean temporary) {
        ensureExecutorCapacity(index + 1);
        Executor executorTask = createExecutorTask(index, temporary);
        executors[index] = executorTask;
        try {
            executorTask.getThread().start();
        } catch (RuntimeException | Error ex) {
            // without this, a "ghost" executor would accept tasks and never run them
            executors[index] = null;
            throw ex;
        }
    }

    /**
     * Grows the slot array to at least {@code minCapacity} slots.
     *
     * @param minCapacity the minimum number of slots
     */
    private synchronized void ensureExecutorCapacity(int minCapacity) {
        if (executors.length >= minCapacity) {
            return;
        }
        executors = Arrays.copyOf(executors, minCapacity);
    }

    /**
     * {@return the number of executors that accept tasks (not retiring or stopped)}
     */
    private synchronized int getActiveExecutorCount() {
        int count = 0;
        for (Executor executor : executors) {
            if (executor != null && executor.isAcceptingTasks()) {
                count++;
            }
        }
        return count;
    }

    /**
     * {@return the number of permanent executors that accept tasks (temporary
     * executors of a dynamic scheduler are not counted)}
     */
    private synchronized int getPermanentExecutorCount() {
        int count = 0;
        for (Executor executor : executors) {
            if (executor != null && executor.isAcceptingTasks() && !executor.isTemporary()) {
                count++;
            }
        }
        return count;
    }

    /**
     * Checks, in one pass over the executors, whether a dynamic scheduler may
     * add one more executor now: the executor limit allows it and no executor
     * is still starting. Starting one thread at a time keeps a burst of short
     * tasks from creating one thread per queued task: by the time the new
     * thread runs, earlier executors have usually finished and take the rest
     * of the queue. Under sustained load the pool still grows, one executor
     * per thread start. Must be called while holding the lock.
     *
     * @return {@code true} if a temporary executor may be started now
     */
    private boolean canAddDynamicExecutor() {
        int active = 0;
        int permanent = 0;
        for (Executor ex : executors) {
            if (ex == null || !ex.isAcceptingTasks()) {
                continue;
            }
            if (!ex.isOnline()) {
                return false; // the executor being started will ask again once it runs
            }
            active++;
            if (!ex.isTemporary()) {
                permanent++;
            }
        }
        int max = maxExecutor;
        return max < 0 || active < Math.max(max, permanent);
    }

    /**
     * Called by an executor when its thread enters its loop. In dynamic mode,
     * tasks that became due while it was starting are dispatched, which may
     * start the next executor; without dynamic mode it returns at once.
     *
     * @param executor the executor that is now running
     */
    void onExecutorOnline(Executor executor) {
        if (!dynamic) {
            return;
        }
        synchronized (this) {
            if (!dynamic || !started || isShutdown) {
                return;
            }
            dispatchQueuedTasks();
        }
    }

    /**
     * Starts a temporary executor in the first free slot. Starting a thread is
     * the expensive part, so this is only called when a due task is waiting
     * and no executor can take it. Must be called while holding the lock.
     *
     * @return the new, idle executor
     */
    private Executor startTemporaryExecutor() {
        int slot = findFreeExecutorSlot();
        if (slot < 0) {
            slot = executors.length;
        }
        startExecutorAt(slot, true);
        temporaryExecutorsStarted++;
        peakExecutors = Math.max(peakExecutors, getActiveExecutorCount());
        return executors[slot];
    }

    /**
     * {@return {@code true} if some executor that accepts tasks is not running
     * task code, so it can take the next due task at once. An executor that has
     * finished a task body and is only doing the bookkeeping of the run counts
     * as free: it asks for the next task right after. Must be called while
     * holding the lock}
     *
     * @param except an executor to ignore, or {@code null}
     */
    private boolean hasFreeExecutor(Executor except) {
        for (Executor ex : executors) {
            if (ex != null && ex != except && ex.isAcceptingTasks() && !ex.isWorking()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Called by an executor right before it runs task code (a task body or its
     * callbacks). In dynamic mode it keeps one executor free: if none is left, a
     * temporary executor is started (within {@link #getMaxExecutor()}); then the
     * next task is handed to a free executor, so a task that becomes due while
     * all the others are busy starts on time instead of waiting for one of them.
     * The executor is marked busy here, under the lock, so the last executor to
     * check always sees every other busy one, while executors still waiting for
     * the lock count as free (they check right after). Without dynamic mode it
     * only marks the executor and returns.
     *
     * @param executor the executor that is about to run task code, or
     * {@code null}
     */
    void onExecutorBusy(Executor executor) {
        if (!dynamic) {
            if (executor != null) {
                executor.markWorking();
            }
            return;
        }
        synchronized (this) {
            if (executor != null) {
                executor.markWorking();
            }
            if (!dynamic || !started || isShutdown) {
                return;
            }
            if (!hasFreeExecutor(executor) && canAddDynamicExecutor()) {
                startTemporaryExecutor();
            }
            // a free executor takes (and waits for) the next task, so it starts on time
            dispatchQueuedTasks();
        }
    }

    /**
     * Called by a temporary executor that has been idle for the idle timeout.
     * It is retired only if it is still idle: the check happens under the
     * scheduler lock, so it cannot race with a task being offered to it.
     *
     * @param executor the idle temporary executor
     */
    synchronized void retireIdleExecutor(Executor executor) {
        if (!executor.isTemporary() || !executor.isAcceptingTasks() || executor.getTask() != null || executor.isInExecution()) {
            return;
        }
        if (TimeSource.now() - executor.getIdleSince() < dynamicIdleTimeout) {
            return; // the timeout was raised meanwhile
        }
        if (dynamic && !hasFreeExecutor(executor)) {
            // the last free executor stays, so a task that becomes due can start at once
            executor.resetIdle();
            return;
        }
        executor.retire();
        temporaryExecutorsRetired++;
    }

    /**
     * Single point where tasks are handed to executors. It is called every time
     * something enters the queue (new task, re-queued interval, displaced task,
     * retired executor, cancellation), so an idle executor never sits still while
     * a task is waiting in the queue.
     */
    private synchronized void dispatchQueuedTasks() {
        if (!started || isShutdown) {
            return;
        }
        if (dynamic) {
            reclaimFutureTasksFromTemporaries();
        }
        Task[] displaced = new Task[1];
        // each pass places one task on an executor; a placement can displace a less urgent
        // waiting task, which can displace another: bounded by the executors, not the queue
        int guard = executors.length * (executors.length + 2) + 1;
        while (!tasks.isEmpty() && guard-- > 0) {
            // the most urgent due task (urgency computed now), or the next one to become due
            long now = TimeSource.now();
            Task head = tasks.peek(now);
            Executor target = pickExecutorFor(head);
            if (target == null) {
                // dynamic: a task is due and every executor is running task code -> add a
                // temporary executor. Tasks that are not due yet never add executors, and
                // neither does a due task while an executor is free (holding a due task it
                // has not started yet, or finishing a run): when that one starts its next
                // task, onExecutorBusy() adds an executor if none is free. Otherwise a burst
                // of short tasks would start one thread per queued task while the CPU is busy
                if (!dynamic || head.getDelaySystemTime(now) > 0 || hasFreeExecutor(null) || !canAddDynamicExecutor()) {
                    return;
                }
                target = startTemporaryExecutor();
                guard += executors.length + 2;
            }
            tasks.remove(head);
            if (target.offerTask(head, displaced)) {
                if (displaced[0] != null) {
                    sortTask(displaced[0]);
                }
            } else {
                // the executor started running between being picked and the offer
                sortTask(head);
            }
        }
    }

    /**
     * Prefers an idle executor; otherwise the executor whose waiting task is the
     * least urgent (and less urgent than {@code task}).
     *
     * @param task the task to place
     * @return the chosen executor, or {@code null} if none can take it
     */
    private Executor pickExecutorFor(Task task) {
        // dynamic: only one executor waits for tasks due later, so the other temporary
        // executors stay idle and retire (an executor holding a task until it is due is
        // never idle). A permanent executor waits for them when one can; otherwise a single
        // temporary one does. When the waiting task starts, onExecutorBusy() hands the next
        // one to a free executor.
        boolean keepOffTemporaries = false;
        boolean noIdleExecutor = false;
        if (dynamic && task.getDelaySystemTime() > 0) {
            if (permanentCanHold()) {
                keepOffTemporaries = true;
            } else {
                noIdleExecutor = isWaitingForLaterTask();
            }
        }
        Executor candidate = null;
        Task candidateTask = null;
        for (Executor ex : executors) {
            if (ex == null || !ex.isAcceptingTasks() || ex.isInExecution()) {
                continue;
            }
            if (keepOffTemporaries && ex.isTemporary()) {
                continue;
            }
            Task current = ex.getTask();
            if (current == null) {
                if (noIdleExecutor) {
                    continue; // another executor already waits for a later task: it may be displaced below
                }
                return ex;
            }
            if (current != task && current.compareTo(task) > 0
                    && (candidateTask == null || current.compareTo(candidateTask) > 0)) {
                candidate = ex;
                candidateTask = current;
            }
        }
        return candidate;
    }

    /**
     * {@return {@code true} if a permanent executor is not running a task, so it
     * can hold a task that is due later. Must be called while holding the lock}
     */
    private boolean permanentCanHold() {
        for (Executor ex : executors) {
            if (ex != null && !ex.isTemporary() && ex.isAcceptingTasks() && !ex.isInExecution()) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return {@code true} if some executor is waiting for a task that is not
     * due yet. Must be called while holding the lock}
     */
    private boolean isWaitingForLaterTask() {
        for (Executor ex : executors) {
            if (ex == null || !ex.isAcceptingTasks() || ex.isInExecution()) {
                continue;
            }
            Task held = ex.getTask();
            if (held != null && held.getDelaySystemTime() > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Dynamic mode: when a permanent executor is idle, takes back the tasks due
     * later that temporary executors are holding, so the permanent executor
     * holds them and the temporary ones become idle and can retire. Must be
     * called while holding the lock.
     */
    private void reclaimFutureTasksFromTemporaries() {
        boolean permanentIdle = false;
        for (Executor ex : executors) {
            if (ex != null && !ex.isTemporary() && ex.isAcceptingTasks() && !ex.isInExecution() && ex.getTask() == null) {
                permanentIdle = true;
                break;
            }
        }
        if (!permanentIdle) {
            return;
        }
        for (Executor ex : executors) {
            if (ex == null || !ex.isTemporary() || ex.isInExecution()) {
                continue;
            }
            Task held = ex.getTask();
            if (held != null && held.getDelaySystemTime() > 0) {
                Task detached = ex.detachTaskIfIdle();
                if (detached != null) {
                    sortTask(detached);
                }
            }
        }
    }

    /**
     * {@return the index of the first empty slot, or -1}
     */
    private synchronized int findFreeExecutorSlot() {
        for (int i = 0; i < executors.length; i++) {
            if (executors[i] == null) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Starts the executor threads. Tasks scheduled before this call start running
     * now.
     *
     * @throws RuntimeException if the scheduler is already running or has been
     * shut down
     */
    public void start() {
        synchronized (this) {
            if (isShutdown) {
                throw new RuntimeException("Scheduler " + getName() + " has already been shut down");
            }
            if (started) {
                throw new RuntimeException("Scheduler " + getName() + " is already running");
            }
            for (int i = 0; i < executors.length; i++) {
                startExecutorAt(i);
            }
            started = true;
            // inside the lock: a concurrent shutdown() would otherwise leave the entry forever
            ALL_ALIVE_SCHEDULERS.add(this);
            dispatchQueuedTasks();
        }
    }

    /**
     * Changes the number of executor threads. Before {@link #start()} it only sets
     * the count. On a running scheduler:
     * <ul>
     * <li>growing starts new executors immediately;</li>
     * <li>shrinking retires executors gracefully: a running task finishes first, and
     * a task that was waiting on a retired executor goes back to the queue.</li>
     * </ul>
     *
     * @param executors the new number of executors, at least 1
     * @throws IllegalArgumentException if {@code executors} is less than 1
     * @throws RuntimeException if the scheduler has been shut down
     */
    public void setExecutors(int executors) {
        if (executors < 1) {
            throw new IllegalArgumentException("executors < 1");
        }
        synchronized (this) {
            if (isShutdown) {
                throw new RuntimeException("Scheduler " + getName() + " has been shut down and cannot resize executors");
            }
            if (!started) {
                this.executors = new Executor[executors];
                return;
            }
            // temporary executors of a dynamic scheduler are not part of this count
            int activeExecutors = getPermanentExecutorCount();
            if (executors == activeExecutors) {
                return;
            }
            if (executors > activeExecutors) {
                int needed = executors - activeExecutors;
                while (needed > 0) {
                    int slot = findFreeExecutorSlot();
                    if (slot < 0) {
                        slot = this.executors.length;
                        ensureExecutorCapacity(slot + 1);
                    }
                    startExecutorAt(slot);
                    needed--;
                }
                dispatchQueuedTasks();
                return;
            }
            int toRetire = activeExecutors - executors;
            for (int i = this.executors.length - 1; i >= 0 && toRetire > 0; i--) {
                Executor executorTask = this.executors[i];
                if (executorTask == null || !executorTask.isAcceptingTasks() || executorTask.isTemporary()) {
                    continue;
                }
                // retire before detaching the task, so nothing is offered to it in between;
                // dispatchQueuedTasks() below redistributes the queue
                executorTask.retire();
                Task pending = executorTask.detachTaskIfIdle();
                if (pending != null) {
                    sortTask(pending);
                }
                toRetire--;
            }
            dispatchQueuedTasks();
        }
    }

    /**
     * Runs a task once, as soon as an executor is free.
     *
     * @param run the code to run
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task execute(Runnable run) {
        return schedule(null, run, 0, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task once, as soon as an executor is free.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task execute(String name, Runnable run) {
        return schedule(name, run, 0, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a callable as soon as an executor is free and waits for its result. The calling
     * thread blocks until the callable finishes.
     * <p>
     * Do not call it from an executor thread of a single-executor scheduler: it would wait for itself.
     *
     * @param <T> the result type
     * @param callable the code to run; its result is returned
     * @return the value returned by the callable
     * @throws Exception the exception thrown by the callable;
     * {@link java.util.concurrent.CancellationException} if the task was canceled (for
     * example by a shutdown) before completing; {@link InterruptedException} if the
     * calling thread was interrupted while waiting
     */
    public <T> T execute(Callable<T> callable) throws Exception {
        return execute(null, callable, 0);
    }

    /**
     * Runs a callable as soon as an executor is free and waits for its result. The calling
     * thread blocks until the callable finishes.
     * <p>
     * Do not call it from an executor thread of a single-executor scheduler: it would wait for itself.
     *
     * @param <T> the result type
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param callable the code to run; its result is returned
     * @return the value returned by the callable
     * @throws Exception the exception thrown by the callable;
     * {@link java.util.concurrent.CancellationException} if the task was canceled (for
     * example by a shutdown) before completing; {@link InterruptedException} if the
     * calling thread was interrupted while waiting
     */
    public <T> T execute(String name, Callable<T> callable) throws Exception {
        return execute(name, callable, 0);
    }

    /**
     * Runs a callable as soon as an executor is free and waits for its result. The calling
     * thread blocks until the callable finishes.
     * <p>
     * Do not call it from an executor thread of a single-executor scheduler: it would wait for itself.
     *
     * @param <T> the result type
     * @param callable the code to run; its result is returned
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the value returned by the callable
     * @throws Exception the exception thrown by the callable;
     * {@link java.util.concurrent.CancellationException} if the task was canceled (for
     * example by a shutdown) before completing; {@link InterruptedException} if the
     * calling thread was interrupted while waiting
     */
    public <T> T execute(Callable<T> callable, int priority) throws Exception {
        return execute(null, callable, priority);
    }

    /**
     * Runs a callable as soon as an executor is free and waits for its result. The calling
     * thread blocks until the callable finishes.
     * <p>
     * Do not call it from an executor thread of a single-executor scheduler: it would wait for itself.
     *
     * @param <T> the result type
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param callable the code to run; its result is returned
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the value returned by the callable
     * @throws Exception the exception thrown by the callable;
     * {@link java.util.concurrent.CancellationException} if the task was canceled (for
     * example by a shutdown) before completing; {@link InterruptedException} if the
     * calling thread was interrupted while waiting
     */
    public <T> T execute(String name, Callable<T> callable, int priority) throws Exception {
        return schedule(name, callable, 0, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a callable once after a delay and waits for its result. The calling thread blocks
     * until the callable finishes.
     * <p>
     * Do not call it from an executor thread of a single-executor scheduler: it would wait for itself.
     *
     * @param <T> the result type
     * @param callable the code to run; its result is returned
     * @param delay delay before the task runs, in milliseconds
     * @return the value returned by the callable
     * @throws Exception the exception thrown by the callable;
     * {@link java.util.concurrent.CancellationException} if the task was canceled (for
     * example by a shutdown) before completing; {@link InterruptedException} if the
     * calling thread was interrupted while waiting
     */
    public <T> T schedule(Callable<T> callable, long delay) throws Exception {
        return schedule(null, callable, delay, 0);
    }

    /**
     * Runs a callable once after a delay and waits for its result. The calling thread blocks
     * until the callable finishes.
     * <p>
     * Do not call it from an executor thread of a single-executor scheduler: it would wait for itself.
     *
     * @param <T> the result type
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param callable the code to run; its result is returned
     * @param delay delay before the task runs, in milliseconds
     * @return the value returned by the callable
     * @throws Exception the exception thrown by the callable;
     * {@link java.util.concurrent.CancellationException} if the task was canceled (for
     * example by a shutdown) before completing; {@link InterruptedException} if the
     * calling thread was interrupted while waiting
     */
    public <T> T schedule(String name, Callable<T> callable, long delay) throws Exception {
        return schedule(name, callable, delay, 0);
    }

    /**
     * Runs a callable once after a delay and waits for its result. The calling thread blocks
     * until the callable finishes.
     * <p>
     * Do not call it from an executor thread of a single-executor scheduler: it would wait for itself.
     *
     * @param <T> the result type
     * @param callable the code to run; its result is returned
     * @param delay delay before the task runs, in milliseconds
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the value returned by the callable
     * @throws Exception the exception thrown by the callable;
     * {@link java.util.concurrent.CancellationException} if the task was canceled (for
     * example by a shutdown) before completing; {@link InterruptedException} if the
     * calling thread was interrupted while waiting
     */
    public <T> T schedule(Callable<T> callable, long delay, int priority) throws Exception {
        return schedule(null, callable, delay, priority);
    }

    /**
     * Runs a callable once after a delay and waits for its result. The calling thread blocks
     * until the callable finishes.
     * <p>
     * Do not call it from an executor thread of a single-executor scheduler: it would wait for itself.
     *
     * @param <T> the result type
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param callable the code to run; its result is returned
     * @param delay delay before the task runs, in milliseconds
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the value returned by the callable
     * @throws Exception the exception thrown by the callable;
     * {@link java.util.concurrent.CancellationException} if the task was canceled (for
     * example by a shutdown) before completing; {@link InterruptedException} if the
     * calling thread was interrupted while waiting
     */
    public <T> T schedule(String name, Callable<T> callable, long delay, int priority) throws Exception {
        return schedule(name, callable, delay, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a callable once after a delay and waits for its result. The calling thread blocks
     * until the callable finishes.
     * <p>
     * Do not call it from an executor thread of a single-executor scheduler: it would wait for itself.
     *
     * @param <T> the result type
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param callable the code to run; its result is returned
     * @param delay delay before the task runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the value returned by the callable
     * @throws Exception the exception thrown by the callable;
     * {@link java.util.concurrent.CancellationException} if the task was canceled (for
     * example by a shutdown) before completing; {@link InterruptedException} if the
     * calling thread was interrupted while waiting
     */
    public <T> T schedule(String name, Callable<T> callable, long delay, TimeUnit timeUnit, int priority) throws Exception {
        Object[] response = new Object[1];
        Exception[] exceptions = new Exception[1];
        Task task = schedule(name, () -> {
            try {
                response[0] = callable.call();
            } catch (Exception ex) {
                exceptions[0] = ex;
            }
        }, delay, 0, timeUnit, priority);

        task.get();
        // canceled (by a shutdown, or by cancel(true) while it was running): whatever the
        // callable did after that, the caller gets CancellationException
        if (task.isCanceled()) {
            throw new java.util.concurrent.CancellationException("Task " + task + " was canceled");
        }
        // the callable's exception is rethrown here, after the task ran
        if (exceptions[0] != null) {
            throw exceptions[0];
        }
        if (task.getError() != null) {
            throw task.getError();
        }
        if (!task.isCompleted()) {
            throw new java.util.concurrent.CancellationException("Task " + task + " was canceled before completing");
        }
        return (T) response[0];
    }

    /**
     * Runs a task once after a delay.
     *
     * @param run the code to run
     * @param delay delay before the task runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(Runnable run, long delay) {
        return schedule(null, run, delay, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task once after a delay.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the task runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(String name, Runnable run, long delay) {
        return schedule(name, run, delay, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task once after a delay.
     *
     * @param run the code to run
     * @param delay delay before the task runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay}
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(Runnable run, long delay, TimeUnit timeUnit) {
        return schedule(null, run, delay, 0, timeUnit, 0);
    }

    /**
     * Runs a task once after a delay.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the task runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay}
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(String name, Runnable run, long delay, TimeUnit timeUnit) {
        return schedule(name, run, delay, 0, timeUnit, 0);
    }

    /**
     * Schedules a task with full control over its timing: it runs after {@code delay} and, if
     * {@code interval} is greater than zero, repeats every {@code interval} until canceled.
     * All other {@code schedule}, {@code execute} and {@code scheduleAtInterval} overloads
     * delegate to this method.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}; 0 for a one-shot task
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(String name, Runnable run, long delay, long interval, TimeUnit timeUnit, int priority) {
        return schedule(name, (Task t) -> {
            run.run();
        }, delay, interval, timeUnit, priority);
    }

    /**
     * Runs a task once, as soon as an executor is free.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task execute(TaskRunnable run) {
        return schedule(null, run, 0, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task once, as soon as an executor is free.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task execute(String name, TaskRunnable run) {
        return schedule(name, run, 0, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task once, as soon as an executor is free.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task execute(TaskRunnable run, int priority) {
        return schedule(null, run, 0, 0, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a task once, as soon as an executor is free.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task execute(String name, TaskRunnable run, int priority) {
        return schedule(name, run, 0, 0, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a task once after a delay.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the task runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(TaskRunnable run, long delay) {
        return schedule(null, run, delay, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task once after a delay.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the task runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(String name, TaskRunnable run, long delay) {
        return schedule(name, run, delay, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task once after a delay.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the task runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay}
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(TaskRunnable run, long delay, TimeUnit timeUnit) {
        return schedule(null, run, delay, 0, timeUnit, 0);
    }

    /**
     * Runs a task once after a delay.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the task runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay}
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(String name, TaskRunnable run, long delay, TimeUnit timeUnit) {
        return schedule(name, run, delay, 0, timeUnit, 0);
    }

    /**
     * Schedules a task with full control over its timing: it runs after {@code delay} and, if
     * {@code interval} is greater than zero, repeats every {@code interval} until canceled.
     * All other {@code schedule}, {@code execute} and {@code scheduleAtInterval} overloads
     * delegate to this method.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}; 0 for a one-shot task
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(String name, TaskRunnable run, long delay, long interval, TimeUnit timeUnit, int priority) {
        // task.schedule() runs without holding the scheduler lock (the onTaskAdded
        // listener must not run while holding it: deadlock risk)
        if (this.isShutdown || this.closing) {
            throw new RuntimeException("Scheduler " + getName() + " has been shut down and cannot accept new tasks");
        }
        Task task = createUnscheduledTask(name, run, delay, interval, timeUnit, priority);
        task.schedule();
        return task;
    }

    /**
     * Adds a task to the queue. Called by {@link Task#schedule()}.
     *
     * @param task the task to add
     */
    protected void addTask(Task task) {
        addTask(task, task.getGeneration());
    }

    /**
     * Adds a task to the queue, unless it was canceled or rescheduled since
     * {@code generation}. A stale copy still waiting in the queue or on an executor
     * is removed first, so the task is queued only once.
     *
     * @param task the task to add
     * @param generation the generation returned by the {@link Task#schedule()} call
     * @throws RuntimeException if the scheduler has been shut down
     */
    protected void addTask(Task task, long generation) {
        synchronized (this) {
            // canceled (or rescheduled again) before getting here
            boolean current = !task.isCanceled() && task.isScheduled() && task.getGeneration() == generation;
            if (current) {
                // if an old copy is still queued or waiting on an executor, remove it; the
                // task is queued only once
                removeWaitingCopy(task);
            }
            if (isShutdown || closing) {
                throw new RuntimeException("Scheduler " + getName() + " has been shut down and cannot accept new tasks");
            }
            // counted even if it was canceled (or rescheduled) before getting here: that
            // schedule() call did happen, and its cancel is counted too
            totalTasksScheduled++;
            if (!current) {
                return;
            }
            // always enters through the queue and is dispatched atomically
            sortTask(task);
            dispatchQueuedTasks();
        }
        onTaskAdded(task);
    }

    /**
     * Creates a one-shot task without scheduling it. Call {@link Task#schedule()} to
     * add it to the queue.
     *
     * @param run the code to run
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(Runnable run) {
        return createUnscheduledTask(null, run, 0, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a one-shot task without scheduling it. Call {@link Task#schedule()} to
     * add it to the queue; the delay is counted from that moment.
     *
     * @param run the code to run
     * @param delay delay before the task runs, in milliseconds
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(Runnable run, long delay) {
        return createUnscheduledTask(null, run, delay, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a task without scheduling it. Once scheduled with {@link Task#schedule()}, it runs after
     * {@code delay} and then repeats every {@code interval} (if greater than zero).
     *
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds; 0 for a one-shot task
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(Runnable run, long delay, long interval) {
        return createUnscheduledTask(null, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a task without scheduling it. Once scheduled with {@link Task#schedule()}, it runs after
     * {@code delay} and then repeats every {@code interval} (if greater than zero).
     *
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds; 0 for a one-shot task
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(Runnable run, long delay, long interval, int priority) {
        return createUnscheduledTask(null, run, delay, interval, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Creates a one-shot task without scheduling it. Call {@link Task#schedule()} to
     * add it to the queue.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(String name, Runnable run) {
        return createUnscheduledTask(name, run, 0, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a one-shot task without scheduling it. Call {@link Task#schedule()} to
     * add it to the queue; the delay is counted from that moment.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the task runs, in milliseconds
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(String name, Runnable run, long delay) {
        return createUnscheduledTask(name, run, delay, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a task without scheduling it. Once scheduled with {@link Task#schedule()}, it runs after
     * {@code delay} and then repeats every {@code interval} (if greater than zero).
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds; 0 for a one-shot task
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(String name, Runnable run, long delay, long interval) {
        return createUnscheduledTask(name, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a task without scheduling it. Once scheduled with {@link Task#schedule()}, it runs after
     * {@code delay} and then repeats every {@code interval} (if greater than zero).
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds; 0 for a one-shot task
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(String name, Runnable run, long delay, long interval, int priority) {
        return createUnscheduledTask(name, run, delay, interval, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Creates a task without scheduling it. Once scheduled with {@link Task#schedule()}, it runs after
     * {@code delay} and then repeats every {@code interval} (if greater than zero).
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}; 0 for a one-shot task
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the new, unscheduled task
     */
    public synchronized Task createUnscheduledTask(String name, Runnable run, long delay, long interval, TimeUnit timeUnit, int priority) {
        return createUnscheduledTask(name, (Task t) -> {
            run.run();
        }, delay, interval, timeUnit, priority);
    }

    /**
     * Creates a one-shot task without scheduling it. Call {@link Task#schedule()} to
     * add it to the queue.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(TaskRunnable run) {
        return createUnscheduledTask(null, run, 0, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a one-shot task without scheduling it. Call {@link Task#schedule()} to
     * add it to the queue; the delay is counted from that moment.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the task runs, in milliseconds
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(TaskRunnable run, long delay) {
        return createUnscheduledTask(null, run, delay, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a task without scheduling it. Once scheduled with {@link Task#schedule()}, it runs after
     * {@code delay} and then repeats every {@code interval} (if greater than zero).
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds; 0 for a one-shot task
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(TaskRunnable run, long delay, long interval) {
        return createUnscheduledTask(null, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a task without scheduling it. Once scheduled with {@link Task#schedule()}, it runs after
     * {@code delay} and then repeats every {@code interval} (if greater than zero).
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds; 0 for a one-shot task
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(TaskRunnable run, long delay, long interval, int priority) {
        return createUnscheduledTask(null, run, delay, interval, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Creates a one-shot task without scheduling it. Call {@link Task#schedule()} to
     * add it to the queue.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(String name, TaskRunnable run) {
        return createUnscheduledTask(name, run, 0, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a one-shot task without scheduling it. Call {@link Task#schedule()} to
     * add it to the queue; the delay is counted from that moment.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the task runs, in milliseconds
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(String name, TaskRunnable run, long delay) {
        return createUnscheduledTask(name, run, delay, 0, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a task without scheduling it. Once scheduled with {@link Task#schedule()}, it runs after
     * {@code delay} and then repeats every {@code interval} (if greater than zero).
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds; 0 for a one-shot task
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(String name, TaskRunnable run, long delay, long interval) {
        return createUnscheduledTask(name, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Creates a task without scheduling it. Once scheduled with {@link Task#schedule()}, it runs after
     * {@code delay} and then repeats every {@code interval} (if greater than zero).
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds; 0 for a one-shot task
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the new, unscheduled task
     */
    public Task createUnscheduledTask(String name, TaskRunnable run, long delay, long interval, int priority) {
        return createUnscheduledTask(name, run, delay, interval, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Creates a task without scheduling it. Once scheduled with {@link Task#schedule()}, it runs after
     * {@code delay} and then repeats every {@code interval} (if greater than zero).
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}; 0 for a one-shot task
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the new, unscheduled task
     */
    public synchronized Task createUnscheduledTask(String name, TaskRunnable run, long delay, long interval, TimeUnit timeUnit, int priority) {
        long delayMili = TimeUnit.MILLISECONDS.convert(delay, timeUnit);
        long delayInterval = TimeUnit.MILLISECONDS.convert(interval, timeUnit);
        return new Task(taskId++, name, run, delayMili, delayInterval, this, priority);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param run the code to run
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(Runnable run, long delay, long interval, TimeUnit timeUnit) {
        return schedule(null, run, delay, interval, timeUnit, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, Runnable run, long delay, long interval, TimeUnit timeUnit) {
        return schedule(name, run, delay, interval, timeUnit, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(Runnable run, long delay, long interval) {
        return schedule(null, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, Runnable run, long delay, long interval) {
        return schedule(name, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after one interval.
     *
     * @param run the code to run
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(Runnable run, long interval) {
        return schedule(null, run, interval, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens immediately.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, Runnable run, long interval) {
        return schedule(name, run, 0, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task once, as soon as an executor is free.
     *
     * @param run the code to run
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task execute(Runnable run, int priority) {
        return schedule(null, run, 0, 0, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a task once, as soon as an executor is free.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task execute(String name, Runnable run, int priority) {
        return schedule(name, run, 0, 0, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a task once after a delay.
     *
     * @param run the code to run
     * @param delay delay before the task runs, in milliseconds
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(Runnable run, long delay, int priority) {
        return schedule(null, run, delay, 0, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a task once after a delay.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the task runs, in milliseconds
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(String name, Runnable run, long delay, int priority) {
        return schedule(name, run, delay, 0, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a task once after a delay.
     *
     * @param run the code to run
     * @param delay delay before the task runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(Runnable run, long delay, TimeUnit timeUnit, int priority) {
        return schedule(null, run, delay, 0, timeUnit, priority);
    }

    /**
     * Runs a task once after a delay.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the task runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task schedule(String name, Runnable run, long delay, TimeUnit timeUnit, int priority) {
        return schedule(name, run, delay, 0, timeUnit, priority);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param run the code to run
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(Runnable run, long delay, long interval, TimeUnit timeUnit, int priority) {
        return schedule(null, run, delay, interval, timeUnit, priority);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, Runnable run, long delay, long interval, TimeUnit timeUnit, int priority) {
        return schedule(name, run, delay, interval, timeUnit, priority);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(Runnable run, long delay, long interval, int priority) {
        return schedule(null, run, delay, interval, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, Runnable run, long delay, long interval, int priority) {
        return schedule(name, run, delay, interval, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(Runnable run, int delay, int interval) {
        return schedule(null, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, Runnable run, long delay, int interval) {
        return schedule(name, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(TaskRunnable run, long delay, long interval, TimeUnit timeUnit) {
        return schedule(null, run, delay, interval, timeUnit, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, TaskRunnable run, long delay, long interval, TimeUnit timeUnit) {
        return schedule(name, run, delay, interval, timeUnit, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(TaskRunnable run, long delay, long interval) {
        return schedule(null, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, TaskRunnable run, long delay, long interval) {
        return schedule(name, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after one interval.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(TaskRunnable run, long interval) {
        return schedule(null, run, interval, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens immediately.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, TaskRunnable run, long interval) {
        return schedule(name, run, 0, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(TaskRunnable run, long delay, long interval, TimeUnit timeUnit, int priority) {
        return schedule(null, run, delay, interval, timeUnit, priority);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between the start of consecutive runs, in {@code timeUnit}
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, TaskRunnable run, long delay, long interval, TimeUnit timeUnit, int priority) {
        return schedule(name, run, delay, interval, timeUnit, priority);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(TaskRunnable run, long delay, long interval, int priority) {
        return schedule(null, run, delay, interval, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @param priority priority; when several tasks are due, higher values run first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, TaskRunnable run, long delay, long interval, int priority) {
        return schedule(name, run, delay, interval, TimeUnit.MILLISECONDS, priority);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(TaskRunnable run, int delay, int interval) {
        return schedule(null, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly, every {@code interval}, until it is canceled or the scheduler shuts down.
     * The first run happens after {@code delay}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()}; may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in milliseconds
     * @param interval time between the start of consecutive runs, in milliseconds
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtInterval(String name, TaskRunnable run, long delay, int interval) {
        return schedule(name, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly at a fixed rate: the first run happens after
     * {@code delay}, then runs stay on the grid {@code delay + k * interval}, so
     * small delays in starting each run do not add up. A run late by less than
     * one interval runs at once; slots missed by a whole interval or more are
     * skipped. See {@link Task#setFixedRate(boolean)}.
     *
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between consecutive due times, in milliseconds;
     * greater than zero
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws IllegalArgumentException if {@code interval} is not greater than
     * zero
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtFixedRate(Runnable run, long delay, long interval) {
        return scheduleAtFixedRate(null, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a named task repeatedly at a fixed rate. See
     * {@link #scheduleAtFixedRate(Runnable, long, long)}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()};
     * may be {@code null}
     * @param run the code to run
     * @param delay delay before the first run, in milliseconds
     * @param interval time between consecutive due times, in milliseconds;
     * greater than zero
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws IllegalArgumentException if {@code interval} is not greater than
     * zero
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtFixedRate(String name, Runnable run, long delay, long interval) {
        return scheduleAtFixedRate(name, run, delay, interval, TimeUnit.MILLISECONDS, 0);
    }

    /**
     * Runs a task repeatedly at a fixed rate. See
     * {@link #scheduleAtFixedRate(Runnable, long, long)}.
     *
     * @param run the code to run
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between consecutive due times, in {@code timeUnit};
     * greater than zero
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws IllegalArgumentException if {@code interval} is not greater than
     * zero
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtFixedRate(Runnable run, long delay, long interval, TimeUnit timeUnit) {
        return scheduleAtFixedRate(null, run, delay, interval, timeUnit, 0);
    }

    /**
     * Runs a task repeatedly at a fixed rate, with full control. See
     * {@link #scheduleAtFixedRate(Runnable, long, long)}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()};
     * may be {@code null}
     * @param run the code to run
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between consecutive due times, in {@code timeUnit};
     * greater than zero
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @param priority priority; when several tasks are due, higher values run
     * first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws IllegalArgumentException if {@code interval} is not greater than
     * zero
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtFixedRate(String name, Runnable run, long delay, long interval, TimeUnit timeUnit, int priority) {
        return scheduleAtFixedRate(name, (Task t) -> {
            run.run();
        }, delay, interval, timeUnit, priority);
    }

    /**
     * Runs a task that receives its own {@link Task} repeatedly at a fixed rate,
     * with full control. See {@link #scheduleAtFixedRate(Runnable, long, long)}.
     *
     * @param name task name, shown in {@code toString()} and {@code toJson()};
     * may be {@code null}
     * @param run the code to run; it receives its own {@link Task}
     * @param delay delay before the first run, in {@code timeUnit}
     * @param interval time between consecutive due times, in {@code timeUnit};
     * greater than zero
     * @param timeUnit unit of {@code delay} and {@code interval}
     * @param priority priority; when several tasks are due, higher values run
     * first (default 0)
     * @return the scheduled task, to wait for it, cancel it or attach callbacks
     * @throws IllegalArgumentException if {@code interval} is not greater than
     * zero
     * @throws RuntimeException if the scheduler has been shut down
     */
    public Task scheduleAtFixedRate(String name, TaskRunnable run, long delay, long interval, TimeUnit timeUnit, int priority) {
        if (interval <= 0) {
            throw new IllegalArgumentException("interval must be greater than zero, got " + interval);
        }
        if (this.isShutdown || this.closing) {
            throw new RuntimeException("Scheduler " + getName() + " has been shut down and cannot accept new tasks");
        }
        Task task = createUnscheduledTask(name, run, delay, interval, timeUnit, priority).setFixedRate(true);
        task.schedule();
        return task;
    }

    /**
     * Cancels a task without interrupting a run in progress. Same as
     * {@link Task#cancel()}.
     *
     * @param task the task to cancel, may be {@code null}
     * @return {@code true} if the task was canceled
     */
    public boolean cancelTask(Task task) {
        return cancelTask(task, false);
    }

    /**
     * Cancels a task and, with {@code interrupt == true}, interrupts the thread
     * running it. Same as {@link Task#cancel(boolean)}.
     *
     * @param task the task to cancel, may be {@code null}
     * @param interrupt {@code true} to interrupt the run in progress, if any
     * @return {@code true} if the task was canceled
     */
    public boolean cancelTask(Task task, boolean interrupt) {
        return task != null && task.cancel(interrupt);
    }

    /**
     * Called by {@link Task#cancel()} after marking the task as canceled. Removes it
     * from the queue or from the executor holding it (without touching the other
     * executors) and redistributes the queue. The listener and the automatic
     * shutdown run outside the scheduler lock.
     *
     * @param task the canceled task
     * @param generation the generation that was canceled
     */
    protected void removeCanceledTask(Task task, long generation) {
        synchronized (this) {
            totalTasksCanceled++;
            // if the task was already rescheduled (new generation), the copy in the
            // queue/executor belongs to the new schedule and must NOT be removed
            if (task.getGeneration() == generation) {
                removeWaitingCopy(task);
            }
            dispatchQueuedTasks();
        }
        onTaskCanceled(task);
        tryShutdownWhenAllTasksCompleted();
    }

    /**
     * Counts an interval task that was running when the scheduler shut down: it
     * is marked as canceled because it will not go back to the queue. Called by
     * the task outside its own lock.
     */
    synchronized void countCanceledByShutdown() {
        totalTasksCanceled++;
    }

    /**
     * Removes and returns the first queued task WITHOUT handing it to an executor.
     * The removed task will not run.
     *
     * @return the removed task, or {@code null} if the queue is empty
     * @deprecated internal/debugging use only: the removed task is lost.
     */
    @Deprecated
    public synchronized Task getNextTask() {
        Task next = tasks.peek(TimeSource.now());
        if (next != null) {
            tasks.remove(next);
        }
        return next;
    }

    /**
     * Adds a task to the queue, in O(log n). Its due time is read now, so an
     * interval task re-inserted after a run is placed at its next run.
     *
     * @param task the task to add
     */
    private void sortTask(Task task) {
        tasks.add(task);
    }

    /**
     * Called by {@link Task#setDelay(long)} and {@link Task#setInterval(long)}.
     * Re-positions the task in the queue and, if it was waiting on an executor,
     * moves it back to the queue so dispatching recalculates the wait (otherwise the
     * executor would keep sleeping for the old time).
     *
     * @param task the task whose timing changed
     */
    void onTaskTimingChanged(Task task) {
        synchronized (this) {
            if (isShutdown) {
                return;
            }
            if (removeWaitingCopy(task)) {
                sortTask(task);
            }
            dispatchQueuedTasks();
        }
    }

    /**
     * Removes the copy of the task that is queued or waiting on an executor (a run
     * in progress is not touched). Must be called while holding the lock.
     *
     * @param task the task
     * @return {@code true} if a copy was removed
     */
    private boolean removeWaitingCopy(Task task) {
        if (tasks.remove(task)) {
            return true;
        }
        for (Executor ex : executors) {
            if (ex != null && ex.cancelTask(task)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Dispatches queued tasks to idle executors.
     *
     * @param executorTask the executor asking for work (not used: every idle
     * executor is considered)
     */
    protected void getNextTask(Executor executorTask) {
        dispatchQueuedTasks();
    }

    /**
     * Records a finished execution: updates the totals and the log, puts interval
     * tasks back in the queue and notifies listeners. Called internally after each
     * execution; application code should not need it.
     *
     * @param task the task that finished
     */
    public void completeTask(Task task) {
        if (task != null) {
            completeTask(task, task.isInterval(), task.getGeneration());
        }
    }

    /**
     * Records a finished execution.
     *
     * @param task the task that finished
     * @param interval whether it was an interval task when the run started
     * @param generation generation of the scheduled run that finished, or -1 for a
     * manual run (which never re-queues)
     */
    void completeTask(Task task, boolean interval, long generation) {
        if (task == null) {
            return;
        }
        synchronized (this) {
            totalTaskExecutionTime += task.getExecutionTime();
            totalTasksCompleted++;
            if (interval && generation >= 0 && task.getGeneration() == generation && task.isScheduled() && !task.isCanceled() && !isShutdown && !isQueuedOrWaiting(task)) {
                sortTask(task);
                dispatchQueuedTasks();
            }
            addLogTask(task);
        }
        onTaskCompleted(task);
    }

    /**
     * Avoids duplicating an interval task when {@link Task#execute()} is called
     * manually (for example by {@code Service.forceExecute()}) while it is already
     * queued or waiting on another executor. {@code completeTask} also requires
     * {@link Task#isScheduled()}, so a manual run before {@code schedule()} does not
     * sneak the task into the queue.
     *
     * @param task the task
     * @return {@code true} if the task is queued or waiting on an executor
     */
    private boolean isQueuedOrWaiting(Task task) {
        if (tasks.contains(task)) {
            return true;
        }
        for (Executor ex : executors) {
            if (ex != null && ex.getTask() == task && !ex.isInExecution()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Finds the executor that is running a task.
     *
     * @param task the task to look up
     * @return the executor currently running {@code task}, or {@code null} if it is
     * not running
     */
    public synchronized Executor getExecutor(Task task) {
        for (Executor executor : this.executors) {
            if (executor != null && executor.isInExecution() && task.equals(executor.getTask())) {
                return executor;
            }
        }
        return null;
    }

    /**
     * Adds a finished task to the log of completed tasks (see
     * {@link #setLogSize(int)}), dropping the oldest entries beyond the log size.
     *
     * @param task the task to add; {@code null} only trims the log
     */
    public synchronized void addLogTask(Task task) {
        if (logSize > 0 && task != null) {
            tasksCompleted.addLast(task.toJson());
        }
        while (tasksCompleted.size() > logSize) {
            tasksCompleted.removeFirst();
        }
    }

    /**
     * Hook called after every task execution that throws, after the task's
     * {@link Task#onCatch(TaskException) onCatch} handler. Does nothing by default;
     * override it in a subclass to log errors centrally.
     *
     * @param task the task that failed
     * @param ex the exception it threw
     */
    public void onError(Task task, Exception ex) {

    }

    /**
     * Shuts the scheduler down if {@link #setShutdownOnCompleteAllTasks(boolean)} is
     * enabled and there are no tasks left. The decision is taken under the lock, but
     * {@link #shutdown()} is called outside it (joining executors while holding the
     * lock would deadlock with 2+ executors).
     *
     * @return {@code true} if the scheduler is (now) shut down
     */
    public boolean tryShutdownWhenAllTasksCompleted() {
        boolean shouldShutdown;
        synchronized (this) {
            if (isShutdown) {
                return true;
            }
            shouldShutdown = shutdownOnCompleteAllTasks && !hasTasks() && !closing;
            if (shouldShutdown) {
                closing = true; // deciding and blocking new tasks happen atomically
            }
        }
        if (shouldShutdown) {
            shutdown();
            return true;
        }
        return false;
    }

    /**
     * {@return {@code true} if any interval task is queued or held by an executor}
     */
    public synchronized boolean hasTasksOnInterval() {
        for (Executor ex : executors) {
            if (ex != null) {
                Task t = ex.getTask();
                if (t != null && t.isInterval()) {
                    return true;
                }
            }
        }
        for (Task task : tasks) {
            if (task.isInterval()) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return {@code true} if any task is queued or held by an executor}
     */
    public synchronized boolean hasTasks() {
        return getTasksSize() > 0;
    }

    /**
     * Adds a hook to run once when the shutdown completes, after the executors
     * have stopped (when {@link #shutdown()} is called from inside a task it does
     * not wait for them, so the hooks run right away). Any number of hooks can be
     * added; they run in the order they were added, each exactly once, on the
     * thread that called {@link #shutdown()}. The same {@code Runnable} added
     * twice runs twice.
     * <p>
     * If the shutdown has already completed, the hook runs immediately on the
     * calling thread, so a hook is never lost, even when it is added while the
     * scheduler is shutting down or from inside another hook. Hooks run outside
     * the scheduler lock; an exception thrown by one is printed and the next
     * hooks still run.
     *
     * @param hook the hook to run
     * @throws NullPointerException if {@code hook} is {@code null}
     * @see #removeShutdownHook(Runnable)
     */
    public void onShutdown(Runnable hook) {
        Objects.requireNonNull(hook, "hook");
        boolean runNow;
        synchronized (this) {
            runNow = shutdownCompleted;
            if (!runNow) {
                shutdownHooks.add(hook);
            }
        }
        if (runNow) {
            runShutdownHook(hook);
        }
    }

    /**
     * Removes a hook added by {@link #onShutdown(Runnable)}, so it does not run.
     * If it was added more than once, one occurrence is removed. Has no effect
     * once the shutdown has completed (the hooks have already run).
     *
     * @param hook the hook to remove
     * @return {@code true} if the hook was found and removed
     */
    public synchronized boolean removeShutdownHook(Runnable hook) {
        return shutdownHooks.remove(hook);
    }

    /**
     * {@return the number of shutdown hooks waiting to run}
     */
    public synchronized int getShutdownHooksCount() {
        return shutdownHooks.size();
    }

    /**
     * Marks the shutdown as completed, adds this scheduler to the
     * {@link #getRecentlyFinishedSchedulers() recently finished} list and runs
     * every {@link #onShutdown(Runnable) shutdown hook} once, in the order they
     * were added, outside the lock.
     */
    private void executeOnShutdown() {
        List<Runnable> hooks;
        synchronized (this) {
            if (shutdownCompleted) {
                return;
            }
            shutdownCompleted = true;
            hooks = new ArrayList<>(shutdownHooks);
            shutdownHooks.clear();
        }
        addRecentlyFinished(this); // outside the scheduler lock
        for (Runnable hook : hooks) {
            runShutdownHook(hook);
        }
    }

    /**
     * Runs a shutdown hook, printing anything it throws, so the next hooks
     * still run.
     *
     * @param hook the hook
     */
    private static void runShutdownHook(Runnable hook) {
        try {
            hook.run();
        } catch (Throwable ex) {
            ex.printStackTrace();
        }
    }

    /**
     * Stops the scheduler. New tasks are rejected, tasks that are running finish
     * normally, and tasks still queued or waiting are canceled (their
     * {@link Task#get()} returns and listeners receive
     * {@link TaskListener#onTaskCanceled(Task)}). Then the scheduler enters the
     * {@link #getRecentlyFinishedSchedulers() recently finished} list (when its
     * size is above 0) and every {@link #onShutdown(Runnable) shutdown hook} runs
     * once, in the order they were added. Calling it again has no effect.
     * <p>
     * When called from a normal thread, it waits for the executor threads to end.
     * When called from inside a task of this scheduler, it does not wait (an
     * executor could be waiting for that very task), so it can safely be used in
     * task code. The queue is canceled before waiting, and it never waits while
     * holding the scheduler lock.
     */
    public void shutdown() {
        Executor[] executorsSnapshot;
        synchronized (this) {
            if (isShutdown) {
                return;
            }
            isShutdown = true;
            closing = true;
            executorsSnapshot = this.executors.clone();
        }
        ALL_ALIVE_SCHEDULERS.remove(this);
        boolean calledFromExecutor = false;
        for (Executor exec : executorsSnapshot) {
            if (exec != null) {
                if (exec.getThread() == Thread.currentThread()) {
                    calledFromExecutor = true;
                }
                exec.shutdown();
            }
        }
        cancelQueuedTasks();
        // also skip join() if the current thread is running a task of this scheduler
        // (manual execution): an executor may be waiting for that task to finish
        if (!calledFromExecutor && !Task.currentThreadIsRunningTaskOf(this)) {
            for (Executor exec : executorsSnapshot) {
                if (exec != null) {
                    try {
                        exec.getThread().join();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        ex.printStackTrace();
                    }
                }
            }
        }
        cancelQueuedTasks();
        executeOnShutdown();
    }

    /**
     * Empties the queue and cancels every task that was in it, outside the lock.
     */
    private void cancelQueuedTasks() {
        List<Task> pending;
        synchronized (this) {
            pending = tasks.removeAll();
        }
        for (Task t : pending) {
            t.cancel();
        }
    }

    /**
     * {@return the first queued task without removing it, or {@code null}}
     */
    private synchronized Task getFirstTask() {
        return tasks.peek(TimeSource.now());
    }

    /**
     * {@return {@code true} once {@link #shutdown()} has been called}
     */
    public boolean isShutdown() {
        return isShutdown;
    }

    /**
     * {@return {@code true} once {@link #start()} has been called}
     */
    public boolean isStarted() {
        return started;
    }

    /**
     * {@return the number of one-shot tasks queued or held by an executor}
     */
    public synchronized int getNotIntervalTasksSize() {
        int countTask = 0;
        for (Executor ex : executors) {
            if (ex != null) {
                Task t = ex.getTask();
                if (t != null && !t.isInterval()) {
                    countTask++;
                }
            }
        }
        for (Task t : tasks) {
            if (!t.isInterval()) {
                countTask++;
            }
        }
        return countTask;
    }

    /**
     * {@return the number of interval tasks queued or held by an executor}
     */
    public synchronized int getIntervalTasksSize() {
        int countTask = 0;
        for (Executor ex : executors) {
            if (ex != null) {
                Task t = ex.getTask();
                if (t != null && t.isInterval()) {
                    countTask++;
                }
            }
        }
        for (Task t : tasks) {
            if (t.isInterval()) {
                countTask++;
            }
        }
        return countTask;
    }

    /**
     * {@return the number of tasks queued or held by an executor (waiting or
     * running)}
     */
    public synchronized int getTasksSize() {
        int countTask = 0;
        for (Executor ex : executors) {
            if (ex != null && ex.getTask() != null) {
                countTask++;
            }
        }
        return tasks.size() + countTask;
    }

    /**
     * Describes each executor thread: priority, CPU time, state and id.
     *
     * @return one JSON object per executor thread
     */
    public synchronized JsonArray toJsonThreadInfo() {
        Thread[] threads = getExecutors();
        JsonArray data = new JsonArray(threads.length);
        for (Thread thread : threads) {
            if (thread == null) {
                continue;
            }
            JsonObject json = new JsonObject();
            json.addProperty("name", getName());
            json.addProperty("priority", thread.getPriority());
            ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
            long cpuTime = threadMXBean.getThreadCpuTime(thread.getId());
            json.addProperty("cpu", cpuTime);
            json.addProperty("cpu_ms", cpuTime / 1000000);
            java.lang.management.ThreadInfo info = threadMXBean.getThreadInfo(thread.getId());
            String status = null;
            if (info != null) {
                status = info.getThreadState().toString();
            }
            json.addProperty("status", status);
            json.addProperty("thread_id", thread.getId());
            data.add(json);
        }
        return data;
    }

    /**
     * Serializes the whole scheduler state for debugging: id, name, flags, totals,
     * the queue ({@code tasks}), every executor with its current task and stack
     * trace ({@code executors}), and the log of completed tasks
     * ({@code tasks_completed}, when {@link #getLogSize()} is greater than zero).
     *
     * @return a new JSON object
     */
    public synchronized JsonObject toJson() {
        JsonObject data = new JsonObject();
        data.addProperty("id", id);
        data.addProperty("name", name);
        data.addProperty("is_vritual_thread", isVirtualThread());
        data.addProperty("is_daemon", isDaemon());
        data.addProperty("is_dynamic", dynamic);
        data.addProperty("max_executor", maxExecutor);
        data.addProperty("dynamic_idle_timeout", dynamicIdleTimeout);
        data.addProperty("temporary_executors_started", temporaryExecutorsStarted);
        data.addProperty("temporary_executors_retired", temporaryExecutorsRetired);
        data.addProperty("peak_executors", Math.max(peakExecutors, getActiveExecutorCount()));
        data.addProperty("is_shut_down_on_complete_all_tasks", isShutdownOnCompleteAllTasks());
        data.addProperty("shutdown_hooks", shutdownHooks.size());
        data.addProperty("total_task_execution_time", getTotalTaskExecutionTime());
        data.addProperty("total_tasks_completed", getTotalTasksCompleted());
        data.addProperty("total_tasks_scheduled", totalTasksScheduled);
        data.addProperty("total_tasks_canceled", totalTasksCanceled);

        JsonArray ts = new JsonArray(tasks.size());
        for (Task t : tasks.snapshot(TimeSource.now())) {
            ts.add(t.toJson());
        }
        JsonArray executors = null;
        if (this.executors != null) {

            executors = new JsonArray(this.executors.length);
            for (Executor executor : this.executors) {
                if (executor == null) {
                    continue;
                }
                JsonObject edata = new JsonObject();
                edata.addProperty("id", executor.getThread().getId());
                edata.addProperty("name", executor.getThread().getName());
                edata.addProperty("is_running", started);
                edata.addProperty("is_shutdown", isShutdown);
                edata.addProperty("is_retiring", executor.isRetiring());
                edata.addProperty("is_temporary", executor.isTemporary());
                edata.addProperty("is_interrupted", executor.getThread().isInterrupted());
                edata.addProperty("is_alive", executor.getThread().isAlive());
                edata.addProperty("is_daemon", executor.getThread().isDaemon());
                edata.addProperty("priority", executor.getThread().getPriority());
                Task t = executor.getTask();
                edata.add("task", t != null ? t.toJson() : null);
                StackTracerCode[] tracer = Debugger.getStackTracer(executor.getThread());
                JsonArray st = null;
                if (tracer != null) {
                    st = new JsonArray(tracer.length);
                    for (StackTracerCode code : tracer) {
                        st.add(code.toJson());
                    }
                }
                edata.add("stack_tracer", st);
                executors.add(edata);
            }
        }

        data.add("executors", executors);
        data.add("tasks", ts);
        if (logSize > 0) {
            ts = new JsonArray(tasks.size());
            for (JsonObject t : tasksCompleted) {
                ts.add(t.deepCopy());
            }
            data.add("tasks_completed", ts);
        }
        return data;
    }

    /**
     * {@return the sum, in milliseconds, of the duration of every task execution}
     */
    public synchronized long getTotalTaskExecutionTime() {
        return totalTaskExecutionTime;
    }

    /**
     * {@return the total number of task executions. Each run of an interval task is
     * counted.}
     */
    public synchronized long getTotalTasksCompleted() {
        return totalTasksCompleted;
    }

    /**
     * {@return the total number of times a task was scheduled}
     * <p>
     * Every {@link Task#schedule()} the scheduler accepted counts once:
     * {@code execute}, {@code schedule}, {@code scheduleAtFixedRate} and a task
     * scheduled again after being canceled or completed. An interval task counts
     * once, not once per run: going back to the queue after a run is not a new
     * schedule. A call rejected because the scheduler was shut down does not
     * count. Together with {@link #getTotalTasksCanceled()} and
     * {@link #getTotalTasksCompleted()} it shows how the scheduler is used, for
     * example how many timeouts were set and how many of them were canceled.
     */
    public synchronized long getTotalTasksScheduled() {
        return totalTasksScheduled;
    }

    /**
     * {@return the total number of times a task was canceled}
     * <p>
     * Counts every {@link Task#cancel()}, {@link Task#cancel(boolean)} (or
     * {@link #cancelTask(Task)}) that returned {@code true}, the tasks canceled
     * by {@link #shutdown()} because they were still queued or waiting, and the
     * interval tasks that were running during the shutdown and will not run
     * again. A task canceled, scheduled again and canceled again counts twice.
     * A cancel that returns {@code false} (already canceled or completed, or a
     * one-shot task that is running, canceled without interrupt) does not
     * count.
     */
    public synchronized long getTotalTasksCanceled() {
        return totalTasksCanceled;
    }

    /**
     * {@return how many completed tasks are kept in the log}
     */
    public int getLogSize() {
        return logSize;
    }

    /**
     * Sets how many completed tasks are kept in the log shown by
     * {@link #toJson()}. Older entries are dropped. 0 disables the log.
     *
     * @param logSize the log size, 0 or more
     * @throws IllegalArgumentException if {@code logSize} is negative
     */
    public synchronized void setLogSize(int logSize) {
        if (logSize < 0) {
            throw new IllegalArgumentException("logSize < 0");
        }

        this.logSize = logSize;
        addLogTask(null);
    }

    /**
     * {@return {@code true} if the scheduler shuts itself down when it runs out of
     * tasks}
     */
    public boolean isShutdownOnCompleteAllTasks() {
        return shutdownOnCompleteAllTasks;
    }

    /**
     * Makes the scheduler shut itself down as soon as it has no tasks left (none
     * queued, waiting or running). Interval tasks keep it alive until they are
     * canceled.
     *
     * @param shutdownOnCompleteAllTasks {@code true} to enable
     */
    public void setShutdownOnCompleteAllTasks(boolean shutdownOnCompleteAllTasks) {
        this.shutdownOnCompleteAllTasks = shutdownOnCompleteAllTasks;
    }

    /**
     * {@return {@code true} if the executors run on virtual threads}
     */
    public boolean isVirtualThread() {
        return virtualThread;
    }

    /**
     * Sets whether the executor threads are daemon threads. Daemon threads do not
     * keep the JVM alive: when only daemon threads are left, the JVM exits even if
     * tasks are queued or running, without calling {@link #shutdown()}, the
     * {@link #onShutdown(Runnable) shutdown hooks} or the tasks' {@code finally} blocks.
     * <p>
     * Must be called before {@link #start()}, like {@link Thread#setDaemon(boolean)}.
     * The flag also applies to executors added later by {@link #setExecutors(int)}.
     * Virtual threads are always daemon.
     *
     * @param daemon {@code true} for daemon executor threads
     * @throws IllegalStateException if the scheduler has already been started
     */
    public synchronized void setDaemon(boolean daemon) {
        if (started) {
            throw new IllegalStateException("Scheduler " + getName() + " is already running; setDaemon() must be called before start()");
        }
        this.daemon = daemon;
    }

    /**
     * {@return {@code true} if the executor threads are (or will be) daemon threads;
     * always {@code true} with virtual threads}
     */
    public boolean isDaemon() {
        return virtualThread || daemon;
    }

    /**
     * Turns the dynamic mode on or off. A dynamic scheduler keeps its permanent
     * executors (the count given to the constructor or
     * {@link #setExecutors(int)}, 1 by default) and, when a task is due and
     * every executor is busy, adds temporary executors to run it, up to
     * {@link #getMaxExecutor()}. A temporary executor retires by itself after
     * being idle for {@link #getDynamicIdleTimeout()}.
     * <p>
     * The scheduler always keeps one executor free (within the limit): when an
     * executor starts running a task and no other one is free, a temporary
     * executor is started, so a task that becomes due while the others are
     * busy starts on time. The last free executor never retires; other idle
     * temporary executors retire after the idle timeout.
     * <p>
     * An executor is busy while it runs task code: a task body or its
     * callbacks. One that is only doing the bookkeeping of a run (waiting for
     * the scheduler lock, putting an interval task back in the queue) counts as
     * free, because it asks for the next task right after. New executors start
     * one at a time: the next one is started only once the previous thread is
     * running. A burst of short tasks therefore keeps the pool small (extra
     * threads would not drain the queue faster), while tasks that block make it
     * grow one executor per thread start.
     * <p>
     * Only one executor waits for tasks that are due later: a permanent one
     * when it is free, otherwise a single temporary one, which hands them back
     * to a permanent executor as soon as one is free. The other temporary
     * executors stay idle and retire, even with many timeouts pending.
     * <p>
     * Starting a thread is the expensive part, so executors are added only to
     * keep that one free executor and for tasks that are already due and
     * waiting, never for tasks due later, and idle ones are kept for the idle
     * timeout so bursts reuse them. Adding an executor does not re-sort the
     * queue: the new executor just takes the next task. The check
     * itself is cheap: it runs when tasks are dispatched and looks only at the
     * executors, never at the whole queue.
     * <p>
     * Can be changed at any time. Turning it off stops adding executors; the
     * temporary ones still retire when idle.
     *
     * @param dynamic {@code true} to add executors on demand
     */
    public void setDynamic(boolean dynamic) {
        this.dynamic = dynamic;
        if (dynamic) {
            dispatchQueuedTasks(); // serve tasks that are already waiting
            onExecutorBusy(null);  // and keep one executor free
        }
    }

    /**
     * {@return {@code true} if executors are added on demand; see
     * {@link #setDynamic(boolean)}}
     */
    public boolean isDynamic() {
        return dynamic;
    }

    /**
     * Sets the maximum number of executors (permanent plus temporary) in
     * dynamic mode. The permanent executors are always kept, even if they are
     * more than this limit. Idle temporary executors above a lowered limit
     * retire at once; busy ones retire when they become idle.
     *
     * @param maxExecutor the limit, at least 1, or -1 for no limit (default)
     * @throws IllegalArgumentException if {@code maxExecutor} is 0 or less than -1
     */
    public synchronized void setMaxExecutor(int maxExecutor) {
        if (maxExecutor != -1 && maxExecutor < 1) {
            throw new IllegalArgumentException("maxExecutor must be -1 (no limit) or at least 1, got " + maxExecutor);
        }
        this.maxExecutor = maxExecutor;
        if (maxExecutor < 0) {
            dispatchQueuedTasks();
            return;
        }
        int excess = getActiveExecutorCount() - Math.max(maxExecutor, getPermanentExecutorCount());
        for (int i = executors.length - 1; i >= 0 && excess > 0; i--) {
            Executor ex = executors[i];
            if (ex != null && ex.isTemporary() && ex.isAcceptingTasks() && ex.getTask() == null && !ex.isInExecution()) {
                ex.retire();
                temporaryExecutorsRetired++;
                excess--;
            }
        }
        dispatchQueuedTasks();
    }

    /**
     * {@return the maximum number of executors in dynamic mode, or -1 for no
     * limit}
     */
    public int getMaxExecutor() {
        return maxExecutor;
    }

    /**
     * Sets how long a temporary executor of a dynamic scheduler may stay idle
     * before it retires. Longer values reuse threads across bursts; shorter
     * values free them sooner. Takes effect immediately, also for executors
     * that are already idle.
     *
     * @param millis the idle timeout in milliseconds, 0 or more (default 30000)
     * @throws IllegalArgumentException if {@code millis} is negative
     */
    public synchronized void setDynamicIdleTimeout(long millis) {
        if (millis < 0) {
            throw new IllegalArgumentException("dynamicIdleTimeout must be 0 or more, got " + millis);
        }
        this.dynamicIdleTimeout = millis;
        for (Executor ex : executors) {
            if (ex != null && ex.isTemporary()) {
                ex.wakeUp();
            }
        }
    }

    /**
     * {@return how many temporary executors the dynamic mode has started}
     */
    public synchronized long getTemporaryExecutorsStarted() {
        return temporaryExecutorsStarted;
    }

    /**
     * {@return how many temporary executors the dynamic mode has retired}
     */
    public synchronized long getTemporaryExecutorsRetired() {
        return temporaryExecutorsRetired;
    }

    /**
     * {@return the largest number of executors alive at the same time}
     */
    public synchronized int getPeakExecutors() {
        return Math.max(peakExecutors, getActiveExecutorCount());
    }

    /**
     * {@return how long, in milliseconds, a temporary executor may stay idle
     * before it retires}
     */
    public long getDynamicIdleTimeout() {
        return dynamicIdleTimeout;
    }

    /**
     * {@return {@code true} if the scheduler has at most one active executor}
     */
    public boolean isSingleThread() {
        return getActiveExecutorCount() <= 1;
    }

    /**
     * {@return {@code true} if the scheduler has more than one active executor}
     */
    public boolean isMultiThread() {
        return getActiveExecutorCount() > 1;
    }

    /**
     * {@return the executor threads (a new array; empty before {@link #start()})}
     */
    public Thread[] getExecutors() {
        if (this.executors == null) {
            return new Thread[0];
        }
        ArrayList<Thread> threads = new ArrayList<>(this.executors.length);
        for (Executor et : this.executors) {
            if (et != null) {
                threads.add(et.getThread());
            }
        }
        return threads.toArray(Thread[]::new);
    }

    /**
     * {@return the scheduler name}
     */
    public String getName() {
        return name;
    }

    /**
     * {@return a unique, incremental id assigned when the scheduler is created}
     */
    public long getId() {
        return id;
    }

    /**
     * Renames the scheduler and its executor threads.
     *
     * @param name the new name
     */
    public synchronized void setName(String name) {
        this.name = name;
        int pos = 0;
        for (Executor t : executors) {
            if (t != null) {
                t.getThread().setName(getExecutorName(pos++));
            }
        }
    }

    /**
     * {@return a snapshot of all tasks: first those held by executors (sorted by
     * execution order), then the queue in execution order}
     */
    public synchronized List<Task> getCopyTasks() {
        ArrayList tasks = new ArrayList(this.tasks.size() + this.executors.length);
        for (Executor ex : this.executors) {
            if (ex != null) {
                Task t = ex.getTask();
                if (t != null) {
                    tasks.add(t);
                }
            }
        }
        Collections.sort(tasks);
        tasks.addAll(this.tasks.snapshot(TimeSource.now()));
        return tasks;
    }

    /**
     * Builds the thread name of an executor.
     *
     * @param index the executor index
     * @return the thread name for an executor: the scheduler name when there is
     * one executor, otherwise {@code name#[index]}
     */
    public String getExecutorName(int index) {
        return this.executors.length == 1 ? name : name + "#[" + index + "]";
    }

    /**
     * Finds the executor that runs on a thread.
     *
     * @param thread the thread to look up
     * @return the executor running on {@code thread}, or {@code null}
     */
    protected Executor getExecutorTaskByThread(Thread thread) {
        if (!started || thread == null) {
            return null;
        }
        for (Executor ex : executors) {
            if (ex != null && ex.getThread().equals(thread)) {
                return ex;
            }
        }
        return null;
    }

    /**
     * Called by an executor when its thread ends. If it died unexpectedly (not by
     * shutdown or retirement, for example an {@code OutOfMemoryError} outside the
     * task code), the task it held goes back to the queue and a replacement
     * executor is started in the same slot.
     *
     * @param executor the executor that ended
     */
    protected synchronized void onExecutorTerminated(Executor executor) {
        if (executor == null) {
            return;
        }
        int position = executor.getPosition();
        boolean owned = position >= 0 && position < executors.length && executors[position] == executor;
        if (owned) {
            executors[position] = null;
        }
        // the executor died without shutdown/retirement (e.g. OutOfMemoryError outside
        // the try blocks): its task goes back to the queue and a replacement executor
        // is started in the same slot
        if (owned && started && !isShutdown && !executor.isRetiring()) {
            Task orphan = executor.getTask();
            if (orphan != null && orphan.isScheduled() && !orphan.isCanceled() && !isQueuedOrWaiting(orphan)) {
                sortTask(orphan);
            }
            startExecutorAt(position, executor.isTemporary());
            dispatchQueuedTasks();
        }
    }

    /**
     * Checks whether a thread is an executor of this scheduler.
     *
     * @param thread the thread to check
     * @return {@code true} if {@code thread} is an executor of this scheduler
     */
    public boolean isThreadExecutor(Thread thread) {
        return getExecutorTaskByThread(thread) != null;
    }

    /**
     * {@return {@code true} if the current thread is an executor of this scheduler}
     */
    public boolean isCurrentThreadExecutor() {
        return isThreadExecutor(Thread.currentThread());
    }

    /**
     * Registers a listener for the lifecycle events of every task.
     *
     * @param listener the listener; {@code null} is ignored
     */
    public synchronized void addTaskListener(TaskListener listener) {
        if (listener == null) {
            return;
        }
        listeners.add(listener);
    }

    /**
     * Removes a listener.
     *
     * @param listener the listener to remove
     * @return {@code true} if it was registered
     */
    public synchronized boolean removeTaskListener(TaskListener listener) {
        if (listener == null) {
            return false;
        }
        return listeners.remove(listener);
    }

    /**
     * {@return a copy of the registered listeners}
     */
    public synchronized TaskListener[] getTaskListenersCopy() {
        return listeners.toArray(TaskListener[]::new);
    }

    /**
     * {@return a copy of the listeners, or {@code null} if there are none}
     */
    private synchronized TaskListener[] getTaskListenersCopyOrNull() {
        if (listeners.isEmpty()) {
            return null;
        }
        return listeners.toArray(TaskListener[]::new);
    }

    /**
     * Notifies listeners that a task is starting. Listener exceptions are printed
     * and ignored.
     *
     * @param task the task
     */
    protected void onTaskStarted(Task task) {
        TaskListener[] listeners = getTaskListenersCopyOrNull();
        if (listeners == null) {
            return;
        }
        for (TaskListener listener : listeners) {
            try {
                listener.onTaskStarted(task);
            } catch (Throwable ex) {
                // a failing listener must not break the scheduler
                ex.printStackTrace();
            }
        }
    }

    /**
     * Notifies listeners that a task finished an execution. Listener exceptions are
     * printed and ignored.
     *
     * @param task the task
     */
    protected void onTaskCompleted(Task task) {
        TaskListener[] listeners = getTaskListenersCopyOrNull();
        if (listeners == null) {
            return;
        }
        for (TaskListener listener : listeners) {
            try {
                listener.onTaskCompleted(task);
            } catch (Throwable ex) {
                // a failing listener must not break the scheduler
                ex.printStackTrace();
            }
        }
    }

    /**
     * Notifies listeners that a task was canceled. Listener exceptions are printed
     * and ignored.
     *
     * @param task the task
     */
    protected void onTaskCanceled(Task task) {
        TaskListener[] listeners = getTaskListenersCopyOrNull();
        if (listeners == null) {
            return;
        }
        for (TaskListener listener : listeners) {
            try {
                listener.onTaskCanceled(task);
            } catch (Throwable ex) {
                // a failing listener must not break the scheduler
                ex.printStackTrace();
            }
        }
    }

    /**
     * Notifies listeners that a task was added to the queue. Listener exceptions are
     * printed and ignored.
     *
     * @param task the task
     */
    protected void onTaskAdded(Task task) {
        TaskListener[] listeners = getTaskListenersCopyOrNull();
        if (listeners == null) {
            return;
        }
        for (TaskListener listener : listeners) {
            try {
                listener.onTaskAdded(task);
            } catch (Throwable ex) {
                // a failing listener must not break the scheduler
                ex.printStackTrace();
            }
        }
    }

    /**
     * {@return all tasks (see {@link #getCopyTasks()}) as a JSON array string, one
     * task per line}
     */
    public String getTasks() {
        List<Task> tasks = getCopyTasks();
        StringBuilder str = new StringBuilder();
        str.append("[\n");
        boolean first = true;
        for (Task task : tasks) {
            if (first) {
                first = false;
            } else {
                str.append(",\n");
            }
            str.append(" ");
            str.append(task.toJson());
        }
        str.append("\n]");
        return str.toString();
    }

    /**
     * Waits until every executor thread has ended, that is, until the scheduler is
     * shut down. Called from an executor thread, it does not wait for itself.
     *
     * @throws InterruptedException if the calling thread is interrupted
     */
    public void join() throws InterruptedException {
        join(0);
    }

    /**
     * Waits for the executor threads to end, at most {@code timeout} milliseconds
     * for each one.
     *
     * @param timeout maximum time to wait per executor, in milliseconds; 0 waits
     * forever
     * @throws InterruptedException if the calling thread is interrupted
     */
    public void join(long timeout) throws InterruptedException {
        Thread[] executors = getExecutors();
        for (int i = 0; i < executors.length; i++) {
            // called from an executor thread, do not wait for itself
            if (executors[i] != Thread.currentThread()) {
                executors[i].join(timeout);
            }
        }
    }

    /**
     * Prints {@link #getTasks()} to {@code System.out}.
     */
    public void printTask() {
        System.out.println(getTasks());
    }
}
