package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Looks for deadlocks and hangs where the scheduler calls user code that calls
 * the scheduler back, with a {@link Watchdog} asking the JVM for lock cycles
 * every 100 ms and a time limit on every phase:
 * <ul>
 * <li>re-entrant code under load, in every configuration: listeners whose
 * events schedule, cancel, read the queue and call {@code toJson()};
 * {@code onFinally} callbacks that wait with {@code get()} for other tasks
 * from executor threads; a monitor thread reading every debugging method;
 * and the pool resized or reconfigured all the time. Then a shutdown from
 * another thread while all of that continues;</li>
 * <li>two dynamic schedulers whose tasks wait for tasks of the other one
 * (blocking {@code Callable} calls, two levels deep);</li>
 * <li>shutdown races: shutdown at the same time from outside, from a task, from
 * a listener, from {@code onFinally} and from the hook of another scheduler
 * whose own hook shuts the first one down.</li>
 * </ul>
 */
public class DeadlockHuntTest {

    public static void main(String[] args) throws Exception {
        Scheduler.SHOW_WARNINGS = false; // waits from executor threads are on purpose
        try (Watchdog dog = new Watchdog()) {
            for (String config : TestConfigs.ALL) {
                reentrantUnderLoad(dog, config, 3000);
            }
            crossSchedulerWaits(dog);
            shutdownRaces(dog, 60);
        }
        System.out.println("PASS");
    }

    static void reentrantUnderLoad(Watchdog dog, String config, long millis) throws Exception {
        Scheduler s = TestConfigs.create(config, "Reentrant");
        List<Task> pending = Collections.synchronizedList(new ArrayList<>());
        AtomicLong events = new AtomicLong();
        AtomicLong waits = new AtomicLong();
        AtomicLong rejected = new AtomicLong();
        AtomicLong errors = new AtomicLong();
        AtomicBoolean stop = new AtomicBoolean();
        s.addTaskListener(new TaskListener() {
            @Override
            public void onTaskAdded(Task task) {
                events.incrementAndGet();
                if (task.getId() % 50 == 0) {
                    s.getTasksSize();
                    s.getIntervalTasksSize();
                }
            }

            @Override
            public void onTaskStarted(Task task) {
                events.incrementAndGet();
                if (task.getId() % 7 == 0 && !stop.get()) {
                    try {
                        pending.add(s.schedule(() -> {
                        }, 50 + task.getId() % 200)); // scheduled from the listener
                    } catch (RuntimeException shutDown) {
                        // the scheduler may be shutting down
                    }
                }
            }

            @Override
            public void onTaskCompleted(Task task) {
                events.incrementAndGet();
                if (task.getId() % 11 == 0) {
                    Task victim = take(pending);
                    if (victim != null) {
                        victim.cancel(); // canceled from the listener, on an executor thread
                    }
                }
                if (task.getId() % 500 == 0) {
                    s.toJson();
                }
            }

            @Override
            public void onTaskCanceled(Task task) {
                events.incrementAndGet();
                if (task.getId() % 13 == 0) {
                    s.getCopyTasks();
                }
            }
        });
        Thread[] producers = new Thread[3];
        for (int p = 0; p < producers.length; p++) {
            final long seed = 17L * p + config.hashCode();
            producers[p] = new Thread(() -> {
                Random r = new Random(seed);
                List<Task> intervals = new ArrayList<>();
                while (!stop.get()) {
                    try {
                        double x = r.nextDouble();
                        if (x < 0.5) {
                            Task t = s.createUnscheduledTask(self -> {
                            });
                            t.onFinally(() -> {
                                // waits from an executor thread for another task (task lock, then scheduler lock)
                                Task other = take(pending);
                                if (other != null) {
                                    try {
                                        other.get(2);
                                        waits.incrementAndGet();
                                    } catch (InterruptedException ex) {
                                        Thread.currentThread().interrupt();
                                    } catch (RejectedExecutionException ex) {
                                        // the only executor may not wait (by design); during the shutdown
                                        // the executors stop one by one, so any scheduler can get here
                                        if (!s.isShutdown()) {
                                            rejected.incrementAndGet();
                                        }
                                    } catch (RuntimeException ex) {
                                        errors.incrementAndGet();
                                        ex.printStackTrace();
                                    }
                                    if (!other.isCompleted()) {
                                        pending.add(other);
                                    }
                                }
                            });
                            t.schedule();
                        } else if (x < 0.8) {
                            pending.add(s.schedule(() -> {
                            }, r.nextInt(100), r.nextInt(5)));
                        } else if (x < 0.85 && intervals.size() < 20) {
                            intervals.add(s.scheduleAtInterval(self -> {
                            }, 0, 5 + r.nextInt(20)));
                        } else if (x < 0.9 && !intervals.isEmpty()) {
                            intervals.remove(r.nextInt(intervals.size())).cancel();
                        } else {
                            Task t = take(pending);
                            if (t != null) {
                                t.cancel();
                            }
                        }
                        if (r.nextInt(200) == 0) {
                            Thread.sleep(1);
                        }
                    } catch (InterruptedException ex) {
                        return;
                    } catch (RuntimeException shutDown) {
                        // rejected after the shutdown
                    }
                }
            }, "producer-" + p);
            producers[p].start();
        }
        Thread monitor = new Thread(() -> {
            while (!stop.get()) {
                s.toJson();
                s.toJsonThreadInfo();
                s.getCopyTasks();
                s.getTasks();
                s.hasTasksOnInterval();
                Scheduler.getSchedulerByThread(Thread.currentThread());
                for (Thread t : s.getExecutors()) {
                    Scheduler.getSchedulerByThread(t);
                    s.isThreadExecutor(t);
                }
                Debugger.getAllThreadsInfo(false);
                Task t = take(pending);
                if (t != null) {
                    t.toJson();
                    s.getExecutor(t);
                    pending.add(t);
                }
                sleep(5);
            }
        }, "monitor");
        monitor.start();
        Thread changer = new Thread(() -> {
            Random r = new Random(5);
            while (!stop.get()) {
                try {
                    if (s.isDynamic()) {
                        s.setMaxExecutor(r.nextBoolean() ? -1 : 2 + r.nextInt(8));
                        s.setDynamicIdleTimeout(r.nextInt(300));
                    } else {
                        s.setExecutors(1 + r.nextInt(4));
                    }
                } catch (RuntimeException shutDown) {
                    // resizing after the shutdown is rejected
                }
                sleep(10);
            }
        }, "changer");
        changer.start();

        Thread.sleep(millis);
        dog.check(config + " under load");
        Thread closer = new Thread(s::shutdown, "closer");
        closer.start();
        dog.join(closer, 15_000, config + ": shutdown under re-entrant load");
        stop.set(true);
        for (Thread p : producers) {
            dog.join(p, 10_000, config + ": producer after the shutdown");
        }
        dog.join(monitor, 10_000, config + ": monitor after the shutdown");
        dog.join(changer, 10_000, config + ": changer after the shutdown");
        System.out.printf("%-21s re-entrant load for %d ms: %d listener events, %d waits from onFinally (%d rejected: only one executor at that moment);"
                + " shutdown ok, no deadlock%n", config, millis, events.get(), waits.get(), rejected.get());
        check(errors.get() == 0, config + ": get() failed " + errors.get() + " times");
        if (TestConfigs.isDynamic(config)) {
            // a dynamic scheduler always keeps a second executor while one runs task code
            check(rejected.get() == 0, config + ": get() from an executor was rejected " + rejected.get()
                    + " times before the shutdown, although the dynamic pool keeps a free executor");
        }
    }

    static void crossSchedulerWaits(Watchdog dog) throws Exception {
        Scheduler a = new Scheduler("CrossA", 1);
        Scheduler b = new Scheduler("CrossB", 1);
        a.setDynamic(true);
        b.setDynamic(true);
        a.start();
        b.start();
        int parents = 100;
        AtomicInteger done = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        List<Thread> callers = new ArrayList<>();
        for (int i = 0; i < parents; i++) {
            final boolean startOnA = i % 2 == 0;
            Thread t = new Thread(() -> {
                Scheduler first = startOnA ? a : b;
                Scheduler second = startOnA ? b : a;
                try {
                    // first waits for second, which waits for first again
                    Integer v = first.execute((Callable<Integer>) () -> second.execute((Callable<Integer>) () -> first.execute((Callable<Integer>) () -> 42)));
                    if (v == 42) {
                        done.incrementAndGet();
                    }
                } catch (Exception ex) {
                    failed.incrementAndGet();
                    ex.printStackTrace();
                }
            }, "cross-" + i);
            callers.add(t);
            t.start();
        }
        for (Thread t : callers) {
            dog.join(t, 20_000, "cross-scheduler waits");
        }
        System.out.printf("two dynamic schedulers waiting for each other (%d chains, 3 levels): %d done, %d failed; peaks %d and %d executors%n",
                parents, done.get(), failed.get(), a.getPeakExecutors(), b.getPeakExecutors());
        check(done.get() == parents, "every chain of waits between the two schedulers should finish");
        Thread ca = new Thread(a::shutdown);
        Thread cb = new Thread(b::shutdown);
        ca.start();
        cb.start();
        dog.join(ca, 10_000, "shutdown of A");
        dog.join(cb, 10_000, "shutdown of B");
    }

    static void shutdownRaces(Watchdog dog, int rounds) throws Exception {
        boolean warnings = Scheduler.SHOW_WARNINGS;
        for (int round = 0; round < rounds; round++) {
            String config = TestConfigs.ALL[round % TestConfigs.ALL.length];
            Scheduler s = TestConfigs.create(config, "Race-" + round);
            Scheduler other = TestConfigs.create(config, "RaceOther-" + round);
            // circular hooks: each one shuts the other down
            s.onShutdown(other::shutdown);
            other.onShutdown(s::shutdown);
            CountDownLatch go = new CountDownLatch(1);
            Random r = new Random(round);
            s.addTaskListener(new TaskListenerAdapter() {
                @Override
                public void onTaskCompleted(Task task) {
                    if (task.getId() % 97 == 0) {
                        s.shutdown(); // from a listener, on an executor thread
                    }
                }
            });
            for (int i = 0; i < 300; i++) {
                final int n = i;
                try {
                    Task t = s.createUnscheduledTask(self -> {
                        if (n == 150) {
                            s.shutdown(); // from a task
                        }
                    }, r.nextInt(20));
                    if (i % 40 == 0) {
                        t.onFinally(s::shutdown); // from onFinally
                    }
                    t.schedule();
                    other.schedule(() -> {
                        if (n == 200) {
                            s.shutdown(); // from a task of the other scheduler
                        }
                    }, r.nextInt(20));
                } catch (RuntimeException shutDown) {
                    break; // the race already shut them down: rejected, as expected
                }
            }
            Thread outside = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException ex) {
                    return;
                }
                s.shutdown();
            });
            Thread outsideOther = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException ex) {
                    return;
                }
                other.shutdown();
            });
            outside.start();
            outsideOther.start();
            Thread.sleep(r.nextInt(15));
            go.countDown();
            dog.join(outside, 10_000, "round " + round + " (" + config + "): shutdown from outside");
            dog.join(outsideOther, 10_000, "round " + round + " (" + config + "): shutdown of the other scheduler");
            check(s.isShutdown() && other.isShutdown(), "both schedulers should be shut down");
            for (Thread t : s.getExecutors()) {
                t.join(5000);
                check(!t.isAlive(), "round " + round + ": an executor of the first scheduler is still alive");
            }
            for (Thread t : other.getExecutors()) {
                t.join(5000);
                check(!t.isAlive(), "round " + round + ": an executor of the other scheduler is still alive");
            }
        }
        Scheduler.SHOW_WARNINGS = warnings;
        System.out.printf("%d shutdown races (outside, task, listener, onFinally, circular hooks, other scheduler): no deadlock, no hang%n", rounds);
    }

    private static Task take(List<Task> list) {
        synchronized (list) {
            return list.isEmpty() ? null : list.remove(list.size() - 1);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
