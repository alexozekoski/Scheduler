/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package github.alexozk.scheduler;

/**
 * Worker loop of a {@link Scheduler}. Each executor owns one thread (platform
 * or virtual) and holds at most one task at a time: it sleeps until the task's
 * delay is over, runs it, and then asks the scheduler for the next one.
 * <p>
 * Executors are created and managed by the scheduler; application code
 * normally only sees their threads through {@link Scheduler#getExecutors()}.
 * While an executor is waiting for its task's delay, the scheduler may swap
 * that task for a more urgent one; once a task starts running it is never
 * taken away.
 *
 * @author alexo
 */
public abstract class Executor implements Runnable {

    /**
     * The scheduler that owns this executor.
     */
    private final Scheduler scheduler;

    /**
     * The thread that runs this executor.
     */
    private volatile Thread thread;

    /**
     * The task this executor is waiting on or running, or {@code null}.
     */
    private volatile Task task;

    /**
     * {@code false} once the loop must stop. Volatile: read outside synchronized
     * blocks in the main loop.
     */
    private volatile boolean runnig = true;

    /**
     * {@code true} while {@link #task} is running.
     */
    private volatile boolean inExecution = false;

    /**
     * {@code true} when the executor must stop after its current task.
     */
    private volatile boolean retiring = false;

    /**
     * Slot index of this executor in the scheduler.
     */
    private final int position;

    /**
     * {@code true} for an executor added on demand by a dynamic scheduler: it
     * retires by itself after being idle for the scheduler's idle timeout.
     */
    private volatile boolean temporary = false;

    /**
     * When this executor last became idle (no task), in milliseconds of the
     * scheduler clock.
     */
    private volatile long idleSince = TimeSource.now();

    /**
     * {@code true} once the executor thread has entered its loop. A dynamic
     * scheduler starts a new executor only when no other executor is still
     * starting, so a burst does not start one thread per queued task.
     */
    private volatile boolean online = false;

    /**
     * {@code true} while this executor runs task code: from right before a task
     * body starts until it returns, and while the task callbacks run. The
     * bookkeeping around a run does not count, so a dynamic scheduler does not
     * add executors just because the others are waiting for its lock.
     */
    private volatile boolean working = false;

    /**
     * Creates an executor for a scheduler.
     *
     * @param scheduler the owning scheduler
     * @param position the slot index of this executor in the scheduler
     */
    protected Executor(Scheduler scheduler, int position) {
        this.scheduler = scheduler;
        this.position = position;

    }

    /**
     * Sets the thread that runs this executor. Called once by the scheduler before
     * the thread is started.
     *
     * @param thread the executor thread
     */
    protected void setThread(Thread thread) {
        this.thread = thread;
    }

    /**
     * {@return the thread that runs this executor}
     */
    public Thread getThread() {
        return thread;
    }

    /**
     * {@return the task this executor is waiting on or running, or {@code null} if
     * it is idle}
     */
    public Task getTask() {
        return this.task;
    }

    /**
     * Replaces the waiting task unconditionally and wakes the executor.
     *
     * @param task the new task, or {@code null} to clear it
     * @deprecated the previous task is overwritten without being returned to
     * the queue, which can lose it. The scheduler no longer uses this method;
     * it is kept only for compatibility.
     */
    @Deprecated
    public synchronized void setTask(Task task) {
        this.task = task;
        notifyAll();
    }

    /**
     * Atomically offers a task to this executor. Reading the current task and
     * replacing it happen under the same lock; a waiting task that is less
     * urgent than {@code task} is displaced and returned in
     * {@code displaced[0]} so the scheduler can put it back in the queue.
     *
     * @param task the task to offer
     * @param displaced output: receives the displaced task, or {@code null}
     * @return {@code true} if the executor accepted the task
     */
    synchronized boolean offerTask(Task task, Task[] displaced) {
        displaced[0] = null;
        if (this.inExecution || this.retiring || !this.runnig || task == null) {
            return false;
        }
        if (this.task == null) {
            this.task = task;
            notifyAll();
            return true;
        }
        if (this.task != task && this.task.compareTo(task) > 0) {
            displaced[0] = this.task;
            this.task = task;
            notifyAll();
            return true;
        }
        return false;
    }

    /**
     * Offers a task to this executor if it is idle or holds a less urgent
     * waiting task.
     *
     * @param task the task to offer
     * @return {@code true} if the executor accepted the task
     * @deprecated if the offer displaces another task, the displaced task is
     * lost. The scheduler no longer uses this method; it is kept only for
     * compatibility.
     */
    @Deprecated
    public synchronized boolean setTaskIfCan(Task task) {
        return offerTask(task, new Task[1]);
    }

    /**
     * Main loop: waits for a task, sleeps until its delay is over, executes it and
     * calls {@link #onCompleteExecution()}. Exceptions and errors thrown by tasks
     * never stop the loop. When the loop ends, the scheduler is notified so it can
     * replace the executor if it died unexpectedly.
     */
    @Override
    public void run() {
        try {
            online = true;
            try {
                // a dynamic scheduler may now start the next executor, if tasks are waiting
                scheduler.onExecutorOnline(this);
            } catch (Throwable ex) {
                ex.printStackTrace();
            }
            while (runnig) {
                Task t = null;
                boolean ready = false;
                boolean idleTooLong = false;
                long generation = -1;
                try {
                    synchronized (this) {
                        while (runnig) {
                            if (retiring && task == null) {
                                runnig = false;
                                break;
                            }
                            t = this.task;
                            if (t == null) {
                                if (temporary) {
                                    // a temporary executor waits for work only until its idle timeout
                                    long left = scheduler.getDynamicIdleTimeout() - (TimeSource.now() - idleSince);
                                    if (left <= 0) {
                                        idleTooLong = true;
                                        break;
                                    }
                                    wait(left);
                                } else {
                                    wait();
                                }
                                continue;
                            }
                            long delay = t.getDelaySystemTime();
                            if (delay > 0) {
                                wait(delay);
                                continue;
                            }
                            inExecution = true;
                            ready = true;
                            generation = t.getGeneration();
                            break;
                        }
                    }
                } catch (InterruptedException ex) {
                    if (!runnig) {
                        break;
                    }
                    continue;
                }
                if (idleTooLong) {
                    // asked outside this executor's lock (lock order is Scheduler -> Executor);
                    // the scheduler retires it only if it is still idle
                    scheduler.retireIdleExecutor(this);
                    continue;
                }
                // once inExecution is set, the task is always executed, even if
                // a shutdown arrives in the meantime (otherwise it would be
                // abandoned without being run or canceled)
                if (!ready) {
                    break;
                }
                // a task that ended with the interrupt status set (for example one that restored
                // it after catching InterruptedException, or one interrupted by cancel(true)) must
                // not pass it on: every task starts with the status cleared
                Thread.interrupted();
                // dynamic scheduler: this executor is now busy; make sure another one is
                // free for the next due task (cheap check; no-op when not dynamic)
                beginWork();
                try {
                    t.execute(generation, this);
                } catch (Throwable ex) {
                    // Throwable, so an Error does not kill the executor thread
                    ex.printStackTrace();
                } finally {
                    synchronized (this) {
                        working = false;
                        // safe: while inExecution == true nobody replaces this.task
                        this.task = null;
                        idleSince = TimeSource.now();
                        this.inExecution = false;
                    }
                }
                try {
                    onCompleteExecution();
                } catch (Throwable ex) {
                    ex.printStackTrace();
                }
                synchronized (this) {
                    if (retiring && this.task == null) {
                        runnig = false;
                    }
                }
            }
        } finally {
            scheduler.onExecutorTerminated(this);
        }
    }

    /**
     * Called after every task execution, outside the executor lock. The scheduler
     * uses it to dispatch the next queued task.
     */
    public abstract void onCompleteExecution();

    /**
     * Removes {@code task} from this executor if it is exactly the task this
     * executor is waiting on and it is not running yet.
     *
     * @param task the task to remove
     * @return {@code true} if the task was removed
     */
    public synchronized boolean cancelTask(Task task) {
        if (task == null || this.task != task || inExecution) {
            return false;
        }
        this.task = null;
        idleSince = TimeSource.now();
        notifyAll();
        return true;
    }

    /**
     * Blocks the calling thread until this executor's task delay is over, or
     * indefinitely if it has no task. Returns early if the executor is notified.
     *
     * @throws InterruptedException if the thread is interrupted while waiting
     */
    public synchronized void waitDelayTask() throws InterruptedException {
        if (this.task == null) {
            wait();
        } else {
            long delay = this.task.getDelaySystemTime();
            if (delay > 0) {
                wait(delay);
            }
        }
    }

    /**
     * {@return {@code true} while the executor loop has not been stopped}
     */
    public boolean isRunnig() {
        return runnig;
    }

    /**
     * Stops this executor. A task that is running finishes normally; a task
     * that is still waiting is canceled. The thread exits as soon as the loop
     * notices the stop request.
     * <p>
     * The pending task is canceled outside the executor lock, to keep the lock
     * order Scheduler &rarr; Executor and avoid deadlocks.
     */
    public void shutdown() {
        Task pending;
        synchronized (this) {
            this.runnig = false;
            pending = (task != null && !inExecution) ? task : null;
            notifyAll();
        }
        if (pending != null) {
            pending.cancel();
        }
    }

    /**
     * {@return {@code true} while a task is running on this executor}
     */
    public boolean isInExecution() {
        return inExecution;
    }

    /**
     * {@return {@code true} if this executor was asked to retire after its current
     * task, because the scheduler is shrinking}
     */
    public boolean isRetiring() {
        return retiring;
    }

    /**
     * {@return {@code true} if the executor is running and not retiring}
     */
    public boolean isAcceptingTasks() {
        return runnig && !retiring;
    }

    /**
     * Marks this executor as running task code and lets a dynamic scheduler
     * make sure another executor is free. Called by the executor thread right
     * before a task body and before task callbacks.
     */
    void beginWork() {
        try {
            scheduler.onExecutorBusy(this); // marks this executor as working
        } catch (Throwable ex) {
            working = true;
            ex.printStackTrace();
        }
    }

    /**
     * Sets the working mark. Called by the scheduler, under its lock in dynamic
     * mode, right before it checks whether another executor is free.
     */
    void markWorking() {
        working = true;
    }

    /**
     * Marks this executor as no longer running task code. Called by the
     * executor thread when a task body or its callbacks return.
     */
    void endWork() {
        working = false;
    }

    /**
     * {@return {@code true} while this executor runs task code (a task body or
     * its callbacks); the bookkeeping around a run does not count}
     */
    boolean isWorking() {
        return working;
    }

    /**
     * {@return {@code true} once the executor thread is running its loop;
     * {@code false} while the thread is still starting}
     */
    boolean isOnline() {
        return online;
    }

    /**
     * {@return the slot index of this executor in the scheduler}
     */
    public int getPosition() {
        return position;
    }

    /**
     * Removes and returns the waiting task, if the executor is not running it.
     *
     * @return the detached task, or {@code null} if there was none or it is
     * already running
     */
    public synchronized Task detachTaskIfIdle() {
        if (this.task == null || this.inExecution) {
            return null;
        }
        Task task = this.task;
        this.task = null;
        idleSince = TimeSource.now();
        notifyAll();
        return task;
    }

    /**
     * Asks this executor to stop after its current task. It stops accepting new
     * tasks immediately.
     */
    public synchronized void retire() {
        this.retiring = true;
        notifyAll();
    }

    /**
     * {@return {@code true} if this executor was added on demand by a dynamic
     * scheduler and retires by itself when idle}
     */
    public boolean isTemporary() {
        return temporary;
    }

    /**
     * Marks this executor as temporary. Called by the scheduler before the
     * thread starts.
     *
     * @param temporary {@code true} for an on-demand executor
     */
    void setTemporary(boolean temporary) {
        this.temporary = temporary;
    }

    /**
     * {@return when this executor last became idle, in milliseconds of the
     * scheduler clock}
     */
    long getIdleSince() {
        return idleSince;
    }

    /**
     * Restarts the idle time count, so the executor waits a full idle timeout
     * again (used to keep the last free executor of a dynamic scheduler).
     */
    void resetIdle() {
        idleSince = TimeSource.now();
    }

    /**
     * Wakes the executor so it re-checks its state (for example after the idle
     * timeout changed).
     */
    synchronized void wakeUp() {
        notifyAll();
    }

}
