/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package github.alexozk.service;

import github.alexozk.scheduler.Scheduler;
import github.alexozk.scheduler.Task;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A single-executor {@link Scheduler} that runs a recurring background job.
 * <p>
 * Lifecycle:
 * <ol>
 * <li>{@link #startup()} runs once, about 2 seconds after the service is
 * created (or right after {@link #start()}, if that happens later);</li>
 * <li>after {@code startup()} finishes, even if it throws, the main loop is
 * scheduled and {@link #execute()} runs every {@code interval} milliseconds,
 * the first time one interval after startup;</li>
 * <li>{@link #shutdown()} stops the main loop and the scheduler.</li>
 * </ol>
 * Exceptions thrown by {@code startup()} or {@code execute()} are printed and
 * do not stop the loop. Because the service is a scheduler, you can also
 * schedule other tasks on it; they share the same executor thread.
 *
 * <pre>{@code
 * Service<Integer> counter = new Service<>("Counter", 1000) {
 *     int n;
 *
 *     protected void startup() {
 *         System.out.println("starting");
 *     }
 *
 *     protected void execute() {
 *         executeValue(++n); // notifies the listeners
 *     }
 * };
 * counter.start();
 * }</pre>
 *
 * @author alexo
 * @param <T> the type of value the service publishes to its listeners with
 * {@link #executeValue(Object)}
 */
public abstract class Service<T> extends Scheduler {

    /**
     * The recurring task that calls {@link #execute()}.
     */
    protected volatile Task mainTask;

    /**
     * Registered service listeners.
     */
    private final List<ServiceListener> listeners = Collections.synchronizedList(new ArrayList(10));

    /**
     * Creates a service that uses a platform, non-daemon thread.
     *
     * @param name the service name, also used as the executor thread name
     * @param interval time between runs of {@link #execute()}, in milliseconds
     */
    public Service(String name, long interval) {
        this(name, interval, false);
    }

    /**
     * Creates a service that uses a non-daemon thread.
     *
     * @param name the service name, also used as the executor thread name
     * @param interval time between runs of {@link #execute()}, in milliseconds
     * @param virtualThread run on a virtual thread (Java 21+, ignored on older
     * versions)
     */
    public Service(String name, long interval, boolean virtualThread) {
        this(name, interval, virtualThread, false);
    }

    /**
     * Creates a service.
     *
     * @param name the service name, also used as the executor thread name
     * @param interval time between runs of {@link #execute()}, in milliseconds
     * @param virtualThread run on a virtual thread (Java 21+, ignored on older
     * versions)
     * @param daemon run on a daemon thread, which does not keep the JVM alive (see
     * {@link Scheduler#setDaemon(boolean)})
     */
    public Service(String name, long interval, boolean virtualThread, boolean daemon) {
        super(name, 1, 0, virtualThread, daemon);
        this.mainTask = createUnscheduledTask("Main loop", () -> {
            executeAction();
        }, interval, interval).onCatch((Exception ex) -> {
            ex.printStackTrace();
        });

        this.schedule("Startup", () -> {
            startup();
        }, 2000).onCatch((Exception ex) -> {
            ex.printStackTrace();
        }).onFinally(() -> {
            this.mainTask.schedule();
        });

    }

    /**
     * One iteration of the main loop: {@link #beforeExecute()},
     * {@link #execute()}, {@link #afterExecute()}.
     */
    private void executeAction() {
        beforeExecute();
        execute();
        afterExecute();
    }

    /**
     * The recurring job. Runs every {@link #getInterval()} milliseconds on the
     * service thread, between {@link #beforeExecute()} and {@link #afterExecute()}.
     */
    protected abstract void execute();

    /**
     * Runs once before the main loop starts. Use it to open resources or warm up.
     * The main loop is scheduled after it finishes, even if it throws.
     */
    protected abstract void startup();

    /**
     * Cancels the main loop and shuts the scheduler down. See
     * {@link Scheduler#shutdown()}.
     */
    @Override
    public void shutdown() {
        mainTask.cancel();
        super.shutdown();
    }

    /**
     * Changes the time between runs of {@link #execute()}. Takes effect
     * immediately, also for a run that is already waiting.
     *
     * @param interval the new interval, in milliseconds
     */
    public void setInterval(long interval) {
        mainTask.setInterval(interval);
    }

    /**
     * {@return the time between runs of {@link #execute()}, in milliseconds}
     */
    public long getInterval() {
        return mainTask.getInterval();
    }

    /**
     * Runs {@link #execute()} now, outside the regular schedule, and waits for it
     * to finish. The next regular run is then counted from this run (one
     * interval later), unless the main task uses
     * {@link github.alexozk.scheduler.Task#setFixedRate(boolean) fixed rate}.
     *
     * @throws InterruptedException if the calling thread is interrupted while
     * waiting
     * @throws IllegalStateException if called from inside {@code execute()}; use
     * {@link #forceExecuteAsync()} there
     */
    public void forceExecute() throws InterruptedException {
        forceExecute(0);
    }

    /**
     * Runs {@link #execute()} now, outside the regular schedule, and waits at most
     * {@code timeout} milliseconds for it to finish.
     *
     * @param timeout maximum time to wait, in milliseconds; 0 waits forever
     * @throws InterruptedException if the calling thread is interrupted while
     * waiting
     * @throws IllegalStateException if called from inside {@code execute()}; use
     * {@link #forceExecuteAsync()} there
     */
    public void forceExecute(long timeout) throws InterruptedException {
        // called from inside the service's own execute() it would deadlock
        if (mainTask.isExecutingInCurrentThread()) {
            throw new IllegalStateException("forceExecute() cannot be called from inside the service's own execute(); use forceExecuteAsync()");
        }
        execute("Force execute", () -> {
            mainTask.execute();
        }).get(timeout);
    }

    /**
     * Requests a run of {@link #execute()} as soon as possible, outside the
     * regular schedule, without waiting for it. Safe to call from inside
     * {@code execute()}.
     */
    public void forceExecuteAsync() {
        execute("Force execute async", () -> {
            mainTask.execute();
        });
    }

    /**
     * {@return the recurring task that calls {@link #execute()}}
     */
    public Task getMainTask() {
        return mainTask;
    }

    /**
     * Called before every run of {@link #execute()}. The default implementation
     * notifies {@link ServiceListener#beforeExecute()} on every listener.
     */
    protected void beforeExecute() {
        listeners.forEach((l) -> {
            l.beforeExecute();
        });
    }

    /**
     * Called after every run of {@link #execute()} that completes normally. The
     * default implementation notifies {@link ServiceListener#afterExecute()} on
     * every listener.
     */
    protected void afterExecute() {
        listeners.forEach((l) -> {
            l.afterExecute();
        });
    }

    /**
     * Publishes a value to every listener through
     * {@link ServiceListener#executeValue(Object)}. Call it from
     * {@link #execute()} to report results.
     *
     * @param value the value to publish
     */
    protected void executeValue(T value) {
        listeners.forEach((l) -> {
            l.executeValue(value);
        });
    }

    /**
     * {@return the live, synchronized list of registered listeners}
     */
    public List<ServiceListener> getListeners() {
        return listeners;
    }

    /**
     * Registers a listener. Adding the same listener twice has no effect.
     *
     * @param listener the listener to add
     */
    public void addEventListener(ServiceListener listener) {
        synchronized (listeners) {
            if (!listeners.contains(listener)) {
                listeners.add(listener);
            }
        }
    }

    /**
     * Removes a listener.
     *
     * @param listener the listener to remove
     * @return {@code true} if the listener was registered
     */
    public boolean removeEventListener(ServiceListener listener) {
        return listeners.remove(listener);
    }
}
