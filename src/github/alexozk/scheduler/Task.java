/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package github.alexozk.scheduler;

import com.google.gson.JsonObject;
import java.util.Date;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * A unit of work managed by a {@link Scheduler}: a body to run plus its
 * timing (delay, optional interval), priority, state and result.
 * <p>
 * Tasks are created by the scheduler, either already scheduled
 * ({@code execute}, {@code schedule}, {@code scheduleAtInterval}) or
 * unscheduled ({@code createUnscheduledTask}, then {@link #schedule()}).
 *
 * <h2>Timing</h2>
 * The <em>delay</em> is counted from the moment the task is scheduled. An
 * <em>interval</em> task ({@link #isInterval()}) runs again
 * {@link #getInterval()} milliseconds after the start of each run, until it is
 * canceled or the scheduler shuts down. Both values can be changed at any time
 * with {@link #setDelay(long)} and {@link #setInterval(long)}; the change
 * takes effect immediately.
 *
 * <h2>Order and priority</h2>
 * Among tasks that are due, the one that is most overdue runs first, weighted
 * by priority: its lateness is multiplied by {@code 1 + ln(1 + priority)}.
 * Due tasks always run before tasks that are not due yet, and on a tie the
 * higher priority wins. Negative priorities count as zero for the weight.
 *
 * <h2>Results and callbacks</h2>
 * Use {@link #get()} to wait for a task, {@link #onCatch(TaskException)} to
 * handle its errors and {@link #onFinally(Runnable)} to react when it
 * finishes. Every {@link Throwable} thrown by the body is caught: it never
 * kills the executor thread and is available from {@link #getError()}.
 *
 * <pre>{@code
 * Task task = scheduler.schedule("report", () -> buildReport(), 5, TimeUnit.SECONDS)
 *         .onCatch(ex -> log.error("report failed", ex))
 *         .onFinally(() -> System.out.println("report done"));
 *
 * task.get(10, TimeUnit.SECONDS); // wait up to 10 s
 * }</pre>
 *
 * <h2>Thread safety</h2>
 * All public methods are thread-safe. A task can be canceled and rescheduled
 * from any thread, including from inside its own body.
 *
 * @author alexo
 */
public class Task implements Comparable<Task> {

    /**
     * Base of the priority weight: {@code weight = base + ln(1 + priority)}.
     */
    private static final double PRIORITY_WEIGHT_BASE = 1.0D;

    /**
     * The task body.
     */
    private final TaskRunnable runnable;

    /**
     * {@code true} after a one-shot task finishes running.
     */
    private volatile boolean completed = false;

    /**
     * The scheduler that owns this task.
     */
    private final Scheduler scheduler;

    /**
     * {@code true} while the body is running.
     */
    private volatile boolean inExcution = false;

    /**
     * Initial delay, in milliseconds.
     */
    private volatile long delay = 0;

    /**
     * Interval between runs in milliseconds; 0 for a one-shot task.
     */
    private volatile long interval = 0;

    /**
     * Time, in milliseconds of the scheduler clock (monotonic, aligned with epoch time when the program started), from which the current delay or interval is counted.
     */
    private volatile long start = TimeSource.now();

    /**
     * Number of executions so far, including manual ones.
     */
    private volatile long executions = 0;

    /**
     * Task name, may be {@code null}.
     */
    private volatile String name;

    /**
     * Id, unique within the scheduler.
     */
    private final long id;

    /**
     * Exception thrown by the last execution, or {@code null}.
     */
    private volatile Exception error;

    /**
     * Priority; higher runs first.
     */
    private volatile int priority = 0;

    /**
     * Duration of the last execution in milliseconds, or -1.
     */
    private volatile long executionTime = -1;

    /**
     * {@code true} after the task is canceled.
     */
    private volatile boolean canceled = false;

    /**
     * {@code true} from {@link #schedule()} until canceled or, for one-shot tasks, completed.
     */
    private volatile boolean scheduled = false;

    /**
     * Executions at the time of {@link #schedule()}; used to honor the initial
     * delay when a canceled interval task is scheduled again.
     */
    private volatile long executionsAtSchedule = 0;

    /**
     * Scheduling "generation", incremented by every {@link #schedule()}. A
     * {@code cancel()} or an execution that belongs to an old generation must not
     * affect the new one (otherwise {@code cancel()} on one thread and
     * {@code schedule()} on another could remove the freshly scheduled copy and
     * the task would be lost).
     */
    private volatile long generation = 0;

    /**
     * Error handler set by {@link #onCatch(TaskException)}.
     */
    private volatile TaskException runCatch = null;

    /**
     * Callback set by {@link #onFinally(Runnable)}.
     */
    private volatile Runnable runFinally = null;

    /**
     * {@code true} to keep interval runs on the grid {@code start + k * interval}
     * (fixed rate) instead of counting from the actual start of each run.
     */
    private volatile boolean fixedRate = false;

    /**
     * {@code true} from the end of a failed run until the executor has picked
     * the {@code onCatch} handler for it (guarded by this task's lock). While it
     * is set, a handler registered with {@link #onCatch(TaskException)} is left
     * for the executor instead of being run at once, so it runs exactly once.
     */
    private boolean catchPending = false;

    /**
     * {@code true} from the end of a run until the executor has picked the
     * {@code onFinally} callback for it (guarded by this task's lock); see
     * {@link #catchPending}.
     */
    private boolean finallyPending = false;

    /**
     * Thread currently executing this task; detects re-entrant
     * {@link #execute()}.
     */
    private volatile Thread executingThread = null;

    /**
     * Tasks running on the current thread (a stack, because manual executions can
     * be nested). Used by {@link Scheduler#shutdown()} to avoid joining an executor
     * that may be waiting for one of these tasks.
     */
    private static final ThreadLocal<java.util.ArrayDeque<Task>> RUNNING_IN_THREAD =
            ThreadLocal.withInitial(java.util.ArrayDeque::new);

    /**
     * Checks whether the current thread is running a task of a scheduler.
     *
     * @param scheduler the scheduler
     * @return {@code true} if the current thread is running (directly or through
     * nested manual executions) a task of {@code scheduler}
     */
    static boolean currentThreadIsRunningTaskOf(Scheduler scheduler) {
        for (Task t : RUNNING_IN_THREAD.get()) {
            if (t.scheduler == scheduler) {
                return true;
            }
        }
        return false;
    }

    /**
     * Creates an unscheduled task. Use the scheduler factory methods instead, such
     * as {@link Scheduler#createUnscheduledTask(String, TaskRunnable, long, long,
     * java.util.concurrent.TimeUnit, int)}.
     *
     * @param id unique id within the scheduler
     * @param name task name, may be {@code null}
     * @param runnable the task body
     * @param delay initial delay, in milliseconds
     * @param interval interval between runs in milliseconds, or 0 for a one-shot
     * task
     * @param scheduler the owning scheduler
     * @param priority the priority (higher runs first)
     */
    protected Task(long id, String name, TaskRunnable runnable, long delay, long interval, Scheduler scheduler, int priority) {
        this.id = id;
        this.name = name;
        this.runnable = runnable;
        this.scheduler = scheduler;
        this.delay = delay;
        this.interval = interval;
        this.priority = priority;
    }

    /**
     * Runs the task now, on the calling thread, outside the regular schedule
     * (this is what {@code Service.forceExecute()} uses).
     * <p>
     * Listeners, {@link #onCatch(TaskException)} and
     * {@link #onFinally(Runnable)} are called as for a scheduled run, but a
     * manual run never puts the task back in the queue. For a scheduled
     * interval task with fixed delay (the default), the next scheduled run is
     * counted from this manual run; with {@link #setFixedRate(boolean) fixed
     * rate} the schedule is kept. If the task is already running on another
     * thread, this call waits for that run to finish first. Does nothing if the
     * task is canceled.
     *
     * @throws IllegalStateException if called from inside the task's own body
     */
    public void execute() {
        execute(-1);
    }

    /**
     * {@return the scheduling generation, incremented by every {@link #schedule()}}
     */
    long getGeneration() {
        return generation;
    }

    /**
     * Runs the task on the calling thread, outside any executor.
     *
     * @param expectedGeneration generation seen by the executor when it
     * picked the task, or -1 for a manual execution
     */
    void execute(long expectedGeneration) {
        execute(expectedGeneration, null);
    }

    /**
     * Runs the task.
     *
     * @param expectedGeneration generation seen by the executor when it
     * picked the task, or -1 for a manual execution
     * @param runner the executor running the task, or {@code null}: it is told
     * when the task body returns and before the callbacks run, so a dynamic
     * scheduler knows which executors are really busy
     */
    void execute(long expectedGeneration, Executor runner) {
        final boolean interval;
        final long gen;
        final long due;
        synchronized (this) {
            if (inExcution && executingThread == Thread.currentThread()) {
                // execute() called from inside the task itself would block the thread forever
                throw new IllegalStateException("Task " + toString() + " cannot execute itself recursively");
            }
            boolean interrupted = false;
            while (inExcution) {
                try {
                    wait();
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            // canceled between being picked by the executor and starting to run
            if (canceled) {
                return;
            }
            if (expectedGeneration >= 0) {
                // canceled and rescheduled after the executor picked it: the
                // new generation will be executed by the new copy
                if (generation != expectedGeneration) {
                    return;
                }
                // one-shot task already executed manually while it was queued
                if (completed && !isInterval()) {
                    return;
                }
            }
            // snapshot whether it is an interval task, so setInterval() during
            // the run cannot leave the task in an inconsistent state
            interval = isInterval();
            gen = generation;
            // when this run was due, for fixed rate: delays must not add up
            due = start + (interval && executions > executionsAtSchedule ? this.interval : delay);
            inExcution = true;
            executingThread = Thread.currentThread();
            error = null;
        }
        // the error of this run is kept in a local variable: the next run
        // clears the 'error' field and could erase it before onCatch runs
        Exception err = null;
        boolean callbacksAhead = false;
        boolean canceledByShutdown = false;
        java.util.ArrayDeque<Task> running = RUNNING_IN_THREAD.get();
        running.push(this);
        long startRun = TimeSource.now();
        try {
            // listener inside the try: an exception here must not skip
            // completeTask (an interval task would be lost, stuck in execution)
            scheduler.onTaskStarted(this);
            runnable.run(this);
        } catch (Throwable ex) {
            // Throwable, so an Error does not kill the executor
            err = toException(ex);
            error = err;
        } finally {
            long endRun = TimeSource.now();
            if (runner != null) {
                runner.endWork(); // the bookkeeping below is not task code
            }
            synchronized (this) {
                this.executionTime = endRun - startRun;
                executions++;
                // only update the start if nobody rescheduled during the run
                // (otherwise the delay of the new schedule would be ignored)
                if (interval && generation == gen) {
                    if (!fixedRate) {
                        start = startRun;
                    } else if (expectedGeneration >= 0) {
                        start = nextFixedRateStart(due, endRun);
                    }
                    // a manual run of a fixed-rate task keeps the grid
                }
            }
            try {
                // only a scheduled run of the current generation re-queues;
                // manual or stale runs never do (avoids duplicates)
                scheduler.completeTask(this, interval, expectedGeneration >= 0 ? gen : -1);
            } catch (Throwable ex) {
                if (err == null) {
                    err = toException(ex);
                    error = err;
                }
            }
            running.pop();
            synchronized (this) {
                inExcution = false;
                executingThread = null;
                if (!interval) {
                    // canceled with cancel(true) during the run: it ends canceled, not completed;
                    // rescheduled after that (new generation): the new schedule is left alone
                    if (generation == gen) {
                        scheduled = false;
                        completed = !canceled;
                    }
                } else if (scheduler.isShutdown() && generation == gen && !canceled) {
                    // scheduler shut down during the run: the task will not go
                    // back to the queue, so it is marked as canceled
                    scheduled = false;
                    canceled = true;
                    canceledByShutdown = true;
                }
                // the callbacks of this run are still to come: a callback registered
                // from now on is left for this thread, so it does not run twice
                catchPending = err != null;
                finallyPending = true;
                callbacksAhead = err != null || runFinally != null;
                notifyAll();
            }
        }
        if (canceledByShutdown) {
            scheduler.countCanceledByShutdown(); // outside the task lock (lock order: scheduler, then task)
        }

        if (runner != null && callbacksAhead) {
            runner.beginWork(); // callbacks are task code: they may block like the body
        }
        try {
            if (err != null) {
                executeCatch(err, true);
                try {
                    scheduler.onError(this, err);
                } catch (Throwable ex) {
                    ex.printStackTrace();
                }
            }
            executeFinally(true);
        } finally {
            if (runner != null && callbacksAhead) {
                runner.endWork();
            }
        }
    }

    /**
     * Converts a throwable to an exception, wrapping errors in an
     * {@link ExecutionException}.
     *
     * @param ex the throwable
     * @return {@code ex} itself if it is an exception, otherwise a wrapper
     */
    private static Exception toException(Throwable ex) {
        return ex instanceof Exception ? (Exception) ex : new ExecutionException(ex);
    }

    /**
     * Cancels the task so it does not run (again), without interrupting a run
     * in progress. Same as {@link #cancel(boolean) cancel(false)}.
     * <ul>
     * <li>A task waiting for its delay is removed from the queue.</li>
     * <li>An interval task can be canceled at any time, even while running or
     * from inside its own body: the current run finishes and it is not
     * scheduled again.</li>
     * <li>A one-shot task that is already running cannot be canceled (use
     * {@link #cancel(boolean) cancel(true)} to interrupt it).</li>
     * </ul>
     * Threads blocked in {@link #get()} are released and
     * {@link TaskListener#onTaskCanceled(Task)} is called. A canceled task
     * can be scheduled again with {@link #schedule()}.
     *
     * @return {@code true} if the task was canceled; {@code false} if it was
     * not scheduled, was already canceled or completed, or is a one-shot task
     * that is running
     */
    public boolean cancel() {
        return cancel(false);
    }

    /**
     * Cancels the task so it does not run (again) and, with
     * {@code interrupt == true}, interrupts the thread that is running it.
     * <ul>
     * <li>A task waiting for its delay is removed from the queue; nothing is
     * interrupted, since it is not running.</li>
     * <li>An interval task that is running is canceled (it is not scheduled
     * again) and, with {@code interrupt}, its current run is interrupted.</li>
     * <li>A one-shot task that is running: with {@code interrupt == false} it
     * cannot be canceled (the call returns {@code false}); with
     * {@code interrupt == true} it is marked as canceled, its thread is
     * interrupted and the call returns {@code true}. Its body may still run
     * until it notices the interrupt (a {@code sleep}, {@code wait}, blocking
     * I/O or a check of {@link Thread#isInterrupted()}); the task ends as
     * canceled, not completed, and its {@code onCatch}/{@code onFinally}
     * callbacks still run for that run.</li>
     * </ul>
     * The interrupt reaches only the run of this task: the executor clears the
     * interrupt status before it starts its next task. Threads blocked in
     * {@link #get()} are released at once and
     * {@link TaskListener#onTaskCanceled(Task)} is called. A canceled task can
     * be scheduled again with {@link #schedule()}.
     *
     * @param interrupt {@code true} to interrupt the run in progress, if any
     * @return {@code true} if the task was canceled; {@code false} if it was
     * not scheduled, was already canceled or completed, or is a one-shot task
     * that is running and {@code interrupt} is {@code false}
     */
    public boolean cancel(boolean interrupt) {
        long gen;
        synchronized (this) {
            if (!scheduled || canceled || completed) {
                return false;
            }
            if (inExcution && !isInterval() && !interrupt) {
                return false;
            }
            this.canceled = true;
            this.scheduled = false;
            gen = generation;
            if (interrupt && inExcution && executingThread != null) {
                // under the task lock: the run cannot end before the interrupt is sent,
                // so it reaches this run and not another task on the same thread
                executingThread.interrupt();
            }
            notifyAll();
        }
        this.scheduler.removeCanceledTask(this, gen);
        return true;
    }

    // user callbacks run outside the task lock (an onFinally/onCatch that calls
    // shutdown() or waits for another thread must not block whoever needs the
    // lock of this task)
    /**
     * Sets the callback that runs after every execution of this task, whether
     * it succeeded or failed, after {@link #onCatch(TaskException)}. It runs
     * on the thread that executed the task. It is not called when the task is
     * canceled before running.
     * <p>
     * Only one callback is kept: a new call replaces the previous one. If the
     * task has already completed, the callback runs immediately on the
     * calling thread. Exceptions thrown by the callback are printed and
     * ignored.
     *
     * @param run the callback
     * @return this task, for chaining
     */
    public Task onFinally(Runnable run) {
        boolean runNow;
        synchronized (this) {
            this.runFinally = run;
            runNow = this.isCompleted() && !finallyPending;
        }
        if (runNow) {
            executeFinally(false);
        }
        return this;
    }

    /**
     * Sets the handler for exceptions thrown by this task. It runs after every
     * failed execution, before {@link #onFinally(Runnable)}, on the thread that
     * executed the task.
     * <p>
     * Only one handler is kept: a new call replaces the previous one. If the task
     * has already completed with an error, the handler runs immediately on the
     * calling thread. Without a handler, errors are printed to {@code System.err}.
     *
     * @param run the handler
     * @return this task, for chaining
     */
    public Task onCatch(TaskException run) {
        boolean runNow;
        Exception err;
        synchronized (this) {
            this.runCatch = run;
            err = this.error;
            runNow = this.isCompleted() && err != null && !catchPending;
        }
        if (runNow) {
            executeCatch(err, false);
        }
        return this;
    }

    /**
     * Runs the {@link #onCatch(TaskException)} handler, or prints the error if
     * there is none. Exceptions from the handler are printed and ignored.
     *
     * @param err the error, may be {@code null} (then nothing happens)
     * @param fromRun {@code true} when called by the thread that ran the task:
     * the handler is read and the pending mark cleared in one step
     */
    private void executeCatch(Exception err, boolean fromRun) {
        if (err == null) {
            return;
        }
        TaskException handler;
        synchronized (this) {
            handler = runCatch;
            if (fromRun) {
                catchPending = false;
            }
        }
        try {
            if (handler != null) {
                handler.run(err);
            } else {
                err.printStackTrace();
            }
        } catch (Throwable ex) {
            ex.printStackTrace();
        }
    }

    /**
     * Runs the {@link #onFinally(Runnable)} callback, if any. Exceptions from the
     * callback are printed and ignored.
     *
     * @param fromRun {@code true} when called by the thread that ran the task:
     * the callback is read and the pending mark cleared in one step
     */
    private void executeFinally(boolean fromRun) {
        Runnable handler;
        synchronized (this) {
            handler = runFinally;
            if (fromRun) {
                finallyPending = false;
            }
        }
        try {
            if (handler != null) {
                handler.run();
            }
        } catch (Throwable ex) {
            ex.printStackTrace();
        }
    }

    /**
     * Adds the task to its scheduler queue. The delay is counted from now.
     * <p>
     * A completed or canceled task can be scheduled again: its state and
     * error are reset, and the initial delay applies again. The task state is
     * changed under the task lock, but the scheduler is called outside it, so
     * {@link TaskListener#onTaskAdded(Task)} never runs while holding locks.
     *
     * @throws IllegalStateException if the task is already scheduled
     * @throws RuntimeException if the scheduler has been shut down
     */
    public void schedule() {
        long gen;
        synchronized (this) {
            if (scheduled) {
                throw new IllegalStateException("Task " + toString() + " already scheduled");
            }
            canceled = false;
            completed = false; // otherwise get() would return at once after rescheduling
            error = null;
            // if rescheduled during its own run, the current run will still
            // increment 'executions'; count it so the new delay is honored
            executionsAtSchedule = executions + (inExcution ? 1 : 0);
            start = TimeSource.now();
            scheduled = true;
            gen = ++generation;
        }
        try {
            this.scheduler.addTask(this, gen);
        } catch (RuntimeException ex) {
            synchronized (this) {
                if (generation == gen) {
                    scheduled = false;
                }
            }
            throw ex;
        }
    }

    /**
     * Waits for the task, at most {@code timeout} milliseconds.
     * <p>
     * Returns when the task completes, is canceled or the scheduler shuts
     * down. For an interval task, returns after its next execution finishes.
     * When the timeout expires it simply returns: check
     * {@link #isCompleted()} to know whether the task finished. Spurious
     * wake-ups are handled.
     * <p>
     * Waiting from an executor thread of the same scheduler is a deadlock risk:
     * it is rejected on a single-executor scheduler and prints a warning on a
     * multi-executor one (see {@link Scheduler#SHOW_WARNINGS}).
     *
     * @param timeout maximum time to wait, in milliseconds; 0 waits forever
     * @throws InterruptedException if the calling thread is interrupted
     * @throws RejectedExecutionException if called from the only executor
     * thread of the scheduler
     */
    public synchronized void get(long timeout) throws InterruptedException {
        if (!completed && !canceled) {
            if (scheduler.isCurrentThreadExecutor()) {
                if (scheduler.isSingleThread()) {
                    throw new RejectedExecutionException(
                            "The thread attempting to wait for the task " + toString() + " result cannot be the Scheduler's single executor thread, as this would cause a deadlock."
                    );
                } else {
                    if (Scheduler.SHOW_WARNINGS) {
                        System.err.println("Warning: A Scheduler executor thread is being used to wait for a task result in " + toString() + ". This can cause deadlocks and slow down execution.");
                    }

                }
            }
            long startExecutions = executions;
            long deadline = timeout > 0 ? TimeSource.now() + timeout : 0;
            while (!completed && !canceled && !scheduler.isShutdown()
                    && (!isInterval() || executions == startExecutions)) {
                if (timeout > 0) {
                    long remaining = deadline - TimeSource.now();
                    if (remaining <= 0) {
                        return;
                    }
                    wait(remaining);
                } else {
                    wait();
                }
            }
        }
    }

    /**
     * Waits for the task, at most the given time. See {@link #get(long)}.
     *
     * @param timeout maximum time to wait; 0 waits forever
     * @param timeUnit unit of {@code timeout}
     * @throws InterruptedException if the calling thread is interrupted
     */
    public void get(long timeout, TimeUnit timeUnit) throws InterruptedException {
        get(TimeUnit.MILLISECONDS.convert(timeout, timeUnit));
    }

    /**
     * Waits for the task without a time limit. See {@link #get(long)}.
     *
     * @throws InterruptedException if the calling thread is interrupted
     */
    public void get() throws InterruptedException {
        get(0);
    }

    /**
     * Like {@link #get(long)}, but an interruption is printed instead of thrown,
     * and the thread's interrupt status is set again. Useful for chaining.
     *
     * @param timeout maximum time to wait, in milliseconds; 0 waits forever
     * @return this task
     */
    public Task getSkippingInterrupted(long timeout) {
        try {
            get(timeout);
        } catch (InterruptedException ex) {
            ex.printStackTrace();
            Thread.currentThread().interrupt(); // keep the interrupt status for the caller
        }
        return this;
    }

    /**
     * Like {@link #get()}, but an interruption is printed instead of thrown,
     * and the thread's interrupt status is set again. Useful for chaining.
     *
     * @return this task
     */
    public Task getSkippingInterrupted() {
        return getSkippingInterrupted(0);
    }

    /**
     * {@return {@code true} if this one-shot task has finished running (with or
     * without error). Interval tasks never become completed.}
     */
    public boolean isCompleted() {
        return completed;
    }

    /**
     * {@return {@code true} while the task body is running}
     */
    public boolean isInExcution() {
        return inExcution;
    }

    /**
     * {@return the initial delay, in milliseconds (same as {@link #getDelay()})}
     */
    public long getDelayInMillis() {
        return delay;
    }

    /**
     * {@return milliseconds until the next run is due; zero or negative means it is
     * due (negative values tell how late it is)}
     */
    public long getDelaySystemTime() {
        return getDelaySystemTime(TimeSource.now());
    }

    /**
     * Computes how long until the next run, relative to a given time.
     *
     * @param start the reference time, in milliseconds of the scheduler clock (monotonic, aligned with epoch time when the program started)
     * @return milliseconds from {@code start} until the next run is due; negative
     * means overdue
     */
    public long getDelaySystemTime(long start) {
        long pass = start - this.start;
        if (isInterval() && executions > executionsAtSchedule) {
            return interval - pass;
        }
        return delay - pass;
    }

    /**
     * {@return when the next run is due, in milliseconds of the scheduler
     * clock: the start plus the delay (first run) or the interval (next runs).
     * The scheduler queue uses it as the ordering key of tasks that are not due
     * yet}
     */
    long dueTime() {
        if (isInterval() && executions > executionsAtSchedule) {
            return start + interval;
        }
        return start + delay;
    }

    /**
     * {@return {@code true} if this task repeats, that is, its interval is greater
     * than zero}
     */
    public boolean isInterval() {
        return interval > 0;
    }

    /**
     * {@return the initial delay, in milliseconds}
     */
    public long getDelay() {
        return delay;
    }

    /**
     * Changes the initial delay. Takes effect immediately: the queue is re-sorted
     * and a waiting executor recalculates its sleep.
     *
     * @param delay the new delay, in milliseconds, counted from when the task was
     * scheduled
     */
    public void setDelay(long delay) {
        this.delay = delay;
        scheduler.onTaskTimingChanged(this); // re-sorts the queue and wakes the executor
    }

    /**
     * {@return the interval between runs, in milliseconds, or 0 for a one-shot task}
     */
    public long getInterval() {
        return interval;
    }

    /**
     * Changes the interval between runs. Takes effect immediately, also for a run
     * that is already waiting. A value greater than zero makes the task repeat;
     * zero makes it one-shot.
     *
     * @param interval the new interval, in milliseconds
     */
    public void setInterval(long interval) {
        this.interval = interval;
        scheduler.onTaskTimingChanged(this); // re-sorts the queue and wakes the executor
    }

    /**
     * {@return the time from which the current delay or interval is counted:
     * when the task was scheduled or, for interval tasks, when the last run
     * started (or, with {@link #isFixedRate() fixed rate}, when it was due).
     * In milliseconds of the scheduler clock (monotonic, aligned with epoch time when the program started); it does not follow later changes of the system
     * clock}
     */
    public long getStart() {
        return start;
    }

    /**
     * {@return how many times the task has run, including manual runs}
     */
    public long getExecutions() {
        return executions;
    }

    /**
     * {@return the task name, or {@code null}}
     */
    public String getName() {
        return name;
    }

    /**
     * Renames the task.
     *
     * @param name the new name, may be {@code null}
     */
    public void setName(String name) {
        this.name = name;
    }

    /**
     * Serializes the task state for debugging. Keys: {@code id}, {@code name},
     * {@code interval}, {@code in_excution}, {@code start}, {@code delay},
     * {@code executions}, {@code completed} and {@code execution_time}.
     *
     * @return a new JSON object
     */
    public JsonObject toJson() {
        JsonObject data = new JsonObject();
        data.addProperty("id", id);
        data.addProperty("name", name);
        data.addProperty("interval", interval);
        data.addProperty("in_excution", inExcution);
        data.add("start", Util.toJson(new Date(start)));
        data.addProperty("delay", delay);
        data.addProperty("executions", executions);
        data.addProperty("completed", completed);
        data.addProperty("execution_time", executionTime == -1 ? null : executionTime);
        data.addProperty("fixed_rate", fixedRate);
        return data;
    }

    /**
     * Sets the error of the last execution.
     *
     * @param ex the error, may be {@code null}
     */
    protected void setError(Exception ex) {
        this.error = ex;
    }

    /**
     * {@return the exception thrown by the last execution, or {@code null}. It is
     * cleared when the task is scheduled and when a new run starts. Errors that are
     * not exceptions are wrapped in an
     * {@link java.util.concurrent.ExecutionException}.}
     */
    public Exception getError() {
        return error;
    }

    /**
     * {@return the priority weight: {@code 1 + ln(1 + max(0, priority))}}
     */
    private double getPriorityWeight() {
        return priorityWeight(priority);
    }

    /**
     * {@return the weight of a priority in the urgency formula:
     * {@code 1 + ln(1 + max(0, priority))}}
     *
     * @param priority the priority
     */
    static double priorityWeight(int priority) {
        return PRIORITY_WEIGHT_BASE + Math.log1p(Math.max(0, priority));
    }

    /**
     * Compares by execution order at the current time: a negative result means
     * this task should run before {@code o}. See the class description for the
     * rules. The result changes over time and is not consistent with
     * {@code equals}.
     *
     * @param o the other task
     * @return a negative number, zero or a positive number
     */
    @Override
    public int compareTo(Task o) {
        return compareAt(o, TimeSource.now());
    }

    /**
     * Compares using a fixed "now". Reading the clock on every comparison
     * would change the order in the middle of a sort and could throw
     * "Comparison method violates its general contract".
     *
     * @param o the other task
     * @param now the reference time, in epoch milliseconds
     * @return a negative number if this task should run first
     */
    int compareAt(Task o, long now) {
        return compareKeys(sortKey(now), o.sortKey(now));
    }

    /**
     * Sort key computed ONCE per task. The queue is sorted by these frozen
     * keys, so neither the clock nor fields changing on another thread can
     * break the comparator contract during a sort.
     */
    static final class SortKey {

        /**
         * The task this key belongs to.
         */
        final Task task;
        /**
         * Remaining delay at the reference time; negative means overdue.
         */
        final long delay;
        /**
         * Priority weight.
         */
        final double weight;
        /**
         * Priority.
         */
        final int priority;
        /**
         * Task id, the final tie-breaker.
         */
        final long id;

        /**
         * Creates a key.
         *
         * @param task the task
         * @param delay remaining delay at the reference time
         * @param weight priority weight
         * @param priority priority
         * @param id task id
         */
        SortKey(Task task, long delay, double weight, int priority, long id) {
            this.task = task;
            this.delay = delay;
            this.weight = weight;
            this.priority = priority;
            this.id = id;
        }
    }

    /**
     * Computes the sort key of this task.
     *
     * @param now the reference time, in epoch milliseconds
     * @return the frozen sort key of this task at {@code now}
     */
    SortKey sortKey(long now) {
        int p = priority;
        return new SortKey(this, getDelaySystemTime(now), priorityWeight(p), p, id);
    }

    /**
     * Execution order: overdue tasks first (most urgent = lateness times priority
     * weight), then by remaining delay, then by priority, then by id.
     *
     * @param a first key
     * @param b second key
     * @return a negative number if {@code a} should run first
     */
    static int compareKeys(SortKey a, SortKey b) {
        long mt = a.delay;
        long mo = b.delay;
        boolean thisOverdue = mt < 0;
        boolean otherOverdue = mo < 0;

        if (thisOverdue && otherOverdue) {
            double thisUrgency = (-mt) * a.weight;
            double otherUrgency = (-mo) * b.weight;
            if (thisUrgency != otherUrgency) {
                return Double.compare(otherUrgency, thisUrgency);
            }
            if (a.priority != b.priority) {
                return Integer.compare(b.priority, a.priority);
            }
            if (mt != mo) {
                return Long.compare(mt, mo);
            }
            return Long.compare(a.id, b.id);
        }

        if (thisOverdue != otherOverdue) {
            return thisOverdue ? -1 : 1;
        }

        if (mt != mo) {
            return Long.compare(mt, mo);
        }

        if (a.priority != b.priority) {
            return Integer.compare(b.priority, a.priority);
        }

        return Long.compare(a.id, b.id);
    }

    /**
     * {@return {@code true} if the calling thread is the one running this task
     * right now}
     */
    public boolean isExecutingInCurrentThread() {
        return inExcution && executingThread == Thread.currentThread();
    }

    /**
     * {@return the priority; higher values run first}
     */
    public int getPriority() {
        return priority;
    }

    /**
     * {@return {@code name:{priority}}, or {@code #id:{priority}} for unnamed tasks}
     */
    @Override
    public String toString() {
        return (name != null ? name : "#" + id) + ":{" + priority + "}";
    }

    /**
     * {@return the id, unique within the scheduler}
     */
    public long getId() {
        return id;
    }

    /**
     * {@return the duration of the last run, in milliseconds, or -1 if it never ran}
     */
    public long getExecutionTime() {
        return executionTime;
    }

    /**
     * {@return {@code true} if the task was canceled (explicitly or by a shutdown)}
     */
    public boolean isCanceled() {
        return canceled;
    }

    /**
     * {@return {@code true} from {@link #schedule()} until the task is canceled
     * or, for a one-shot task, finishes running}
     */
    public boolean isScheduled() {
        return scheduled;
    }

    /**
     * Chooses how the next run of an interval task is timed.
     * <ul>
     * <li>{@code false} (default), fixed delay: the next run is due
     * {@link #getInterval()} ms after the current run actually started. Small
     * delays in starting each run add up over time (drift).</li>
     * <li>{@code true}, fixed rate: runs stay on the grid
     * {@code first due time + k * interval}, so delays do not add up. A run
     * that is late by less than one interval runs at once; slots missed by a
     * whole interval or more are skipped instead of run back to back.</li>
     * </ul>
     * Takes effect from the next run. Manual runs ({@link #execute()}) never
     * move the grid.
     *
     * @param fixedRate {@code true} for fixed rate
     * @return this task, for chaining
     */
    public Task setFixedRate(boolean fixedRate) {
        this.fixedRate = fixedRate;
        return this;
    }

    /**
     * {@return {@code true} if interval runs are kept at a fixed rate; see
     * {@link #setFixedRate(boolean)}}
     */
    public boolean isFixedRate() {
        return fixedRate;
    }

    /**
     * Computes the new {@link #start} of a fixed-rate task after a run, so the
     * next run is due on the grid. Slots missed by a whole interval or more are
     * skipped.
     *
     * @param due when the run that just finished was due
     * @param now the current time
     * @return the new start; the next run is due at {@code start + interval}
     */
    private long nextFixedRateStart(long due, long now) {
        long period = interval;
        if (period <= 0) {
            return now;
        }
        // the next run is due at due + m * period: normally m = 1; when the run
        // ended m >= 2 whole intervals after it was due, the slots in between
        // are skipped, so the next run is late by less than one interval
        long behind = Math.max(0, now - due) / period;
        long m = Math.max(1, behind);
        return due + (m - 1) * period;
    }

}
