package github.alexozk.scheduler;

import github.alexozk.scheduler.Scheduler;
import github.alexozk.scheduler.Task;
import github.alexozk.scheduler.TaskListenerAdapter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Soak test: looks for tasks that disappear or are duplicated under load.
 * <p>
 * Mixes, in parallel: interval and one-shot tasks, priorities, cancellations
 * (from outside and from inside the task), rescheduling, exceptions, Errors, a
 * listener that throws and executor resizing. The load is bounded (at most
 * {@code MAX_LIVE} interval tasks and {@code MAX_PENDING_ONE_SHOTS} one-shot
 * tasks waiting, short work) so that "stalled" means a lost task rather than a
 * queue that is merely overloaded.
 * <p>
 * Usage: {@code java github.alexozk.scheduler.SoakNoLostTasksTest [seconds] [virtual]}
 * (default 15 seconds, platform threads).
 */
public class SoakNoLostTasksTest {

    static final class Info {
        final AtomicInteger inFlight = new AtomicInteger();
        volatile boolean alive = true;          // should it keep running?
        volatile int selfCancelAt = -1;
        volatile Task task;
    }

    static final int MAX_LIVE = 150;
    // bound for one-shot tasks waiting to run: without it, fast producers can queue far more
    // work than the executors can run, and "stalled" would mean overloaded rather than lost
    static final int MAX_PENDING_ONE_SHOTS = 2000;
    static final AtomicInteger live = new AtomicInteger();
    static final Map<Task, Info> interval = new ConcurrentHashMap<>();
    static final AtomicInteger concurrentViolations = new AtomicInteger();
    static final AtomicLong oneShotScheduled = new AtomicLong(), oneShotDone = new AtomicLong(), oneShotCanceled = new AtomicLong();
    static final List<Task> oneShots = Collections.synchronizedList(new ArrayList<>());

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 15;
        boolean virtual = args.length > 1 && Boolean.parseBoolean(args[1]);
        Scheduler.SHOW_WARNINGS = false;
        Scheduler s = new Scheduler("Soak", 3, virtual);
        s.addTaskListener(new TaskListenerAdapter() {
            @Override
            public void onTaskStarted(Task task) {
                if (ThreadLocalRandom.current().nextInt(200) == 0) {
                    throw new RuntimeException("broken listener (intentional)");
                }
            }
        });
        s.start();

        long end = System.currentTimeMillis() + seconds * 1000L;
        List<Thread> workers = new ArrayList<>();
        for (int p = 0; p < 3; p++) {
            Thread t = new Thread(() -> producer(s, end), "producer-" + p);
            workers.add(t);
        }
        Thread resizer = new Thread(() -> {
            ThreadLocalRandom r = ThreadLocalRandom.current();
            while (System.currentTimeMillis() < end) {
                s.setExecutors(1 + r.nextInt(5));
                sleep(50 + r.nextInt(250));
            }
        }, "resizer");
        workers.add(resizer);
        java.io.PrintStream realErr = System.err;
        System.setErr(new java.io.PrintStream(java.io.OutputStream.nullOutputStream())); // hide the intentional stack traces
        workers.forEach(Thread::start);
        for (Thread t : workers) {
            t.join();
        }

        // let the queue drain
        s.setExecutors(4);
        long drainDeadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < drainDeadline && s.getNotIntervalTasksSize() > 0) {
            sleep(50);
        }
        sleep(500);

        // 1) presence: every live task shows up in some snapshot; none is duplicated in all of them
        Set<Task> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Task> dupAll = null;
        for (int k = 0; k < 6; k++) {
            Map<Task, Integer> c = new IdentityHashMap<>();
            for (Task t : s.getCopyTasks()) {
                c.merge(t, 1, Integer::sum);
            }
            seen.addAll(c.keySet());
            Set<Task> d = Collections.newSetFromMap(new IdentityHashMap<>());
            c.forEach((t, n) -> { if (n > 1) d.add(t); });
            if (dupAll == null) dupAll = d; else dupAll.retainAll(d);
            sleep(31);
        }
        int alive = 0, missing = 0, ghost = 0;
        Map<Task, Long> before = new IdentityHashMap<>();
        for (Map.Entry<Task, Info> e : interval.entrySet()) {
            before.put(e.getKey(), e.getKey().getExecutions());
            if (e.getValue().alive) {
                alive++;
                if (!seen.contains(e.getKey())) {
                    missing++;
                    if (missing <= 3) realErr.println("FAIL lost: " + e.getKey().toJson());
                }
            } else if (seen.contains(e.getKey())) {
                ghost++;
                if (ghost <= 3) realErr.println("FAIL canceled but still queued: " + e.getKey().toJson());
            }
        }
        // 2) progress: every live task runs during the window; canceled ones do not
        sleep(1500);
        int stalled = 0, ranAfterCancel = 0;
        for (Map.Entry<Task, Info> e : interval.entrySet()) {
            long delta = e.getKey().getExecutions() - before.get(e.getKey());
            if (e.getValue().alive && delta == 0) {
                stalled++;
                if (stalled <= 3) realErr.println("FAIL stalled: " + e.getKey().toJson());
            }
            if (!e.getValue().alive && delta > 0) {
                ranAfterCancel++;
            }
        }
        // 3) one-shot: every one-shot task completed or was canceled
        int oneShotLost = 0;
        synchronized (oneShots) {
            for (Task t : oneShots) {
                if (!t.isCompleted() && !t.isCanceled() && !t.isInExcution() && !seen.contains(t)) {
                    oneShotLost++;
                    if (oneShotLost <= 3) realErr.println("FAIL one-shot lost: " + t.toJson());
                }
            }
        }
        int threads = s.getExecutors().length;
        int oneShotPending = s.getNotIntervalTasksSize();

        // 4) shutdown must not hang
        Thread sd = new Thread(s::shutdown);
        sd.start();
        sd.join(10_000);
        boolean shutdownHang = sd.isAlive();
        System.setErr(realErr);

        System.out.println("virtual=" + virtual + " seconds=" + seconds
                + " | interval: total=" + interval.size() + " alive=" + alive
                + " lost=" + missing + " duplicated=" + dupAll.size() + " stalled=" + stalled
                + " canceled-but-queued=" + ghost + " ran-after-cancel=" + ranAfterCancel);
        System.out.println("one-shot: scheduled=" + oneShotScheduled.get() + " completed=" + oneShotDone.get()
                + " canceled=" + oneShotCanceled.get() + " lost=" + oneShotLost + " still-queued=" + oneShotPending
                + " | same task running twice at once=" + concurrentViolations.get()
                + " | live executors=" + threads + " | shutdown hung=" + shutdownHang);
        boolean ok = missing == 0 && dupAll.isEmpty() && stalled == 0 && ghost == 0 && ranAfterCancel == 0
                && oneShotLost == 0 && concurrentViolations.get() == 0 && threads == 4 && !shutdownHang;
        System.out.println(ok ? "PASS" : "FAIL tasks were lost, duplicated or stalled (see above)");
        // halt: a failure may leave threads behind
        Runtime.getRuntime().halt(ok ? 0 : 1);
    }

    static void producer(Scheduler s, long end) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        while (System.currentTimeMillis() < end) {
            int op = r.nextInt(100);
            if (op < 25 && live.get() < MAX_LIVE) {
                Info info = new Info();
                if (r.nextInt(5) == 0) {
                    info.selfCancelAt = 1 + r.nextInt(5);
                }
                long iv = 5 + r.nextInt(46);
                Task t = s.scheduleAtInterval("I", (Task self) -> body(self, info), r.nextInt(30), iv, TimeUnit.MILLISECONDS, r.nextInt(6));
                t.onCatch(ex -> { });
                info.task = t;
                interval.put(t, info);
                live.incrementAndGet();
            } else if (op < 75) {
                if (oneShotScheduled.get() - oneShotDone.get() - oneShotCanceled.get() > MAX_PENDING_ONE_SHOTS) {
                    sleep(1);
                    continue;
                }
                oneShotScheduled.incrementAndGet();
                Task t = s.schedule((Runnable) () -> { work(r()); oneShotDone.incrementAndGet(); }, r.nextInt(40), r.nextInt(6));
                oneShots.add(t);
                if (r.nextInt(10) == 0 && t.cancel()) {
                    oneShotCanceled.incrementAndGet();
                }
            } else if (op < 90) {
                Info info = pick();
                if (info != null) {
                    synchronized (info) {
                        if (info.alive && info.task.cancel()) {
                            info.alive = false;
                            live.decrementAndGet();
                        }
                    }
                }
            } else {
                Info info = pick();
                if (info != null && info.selfCancelAt < 0 && live.get() < MAX_LIVE) {
                    synchronized (info) {
                        if (!info.alive) {
                            info.task.schedule();   // cannot throw: cancel() left scheduled=false
                            info.alive = true;
                            live.incrementAndGet();
                        }
                    }
                }
            }
            if (r.nextInt(20) == 0) {
                sleep(1);
            }
        }
    }

    static void body(Task self, Info info) {
        if (info.inFlight.incrementAndGet() > 1) {
            concurrentViolations.incrementAndGet();
        }
        try {
            ThreadLocalRandom r = ThreadLocalRandom.current();
            work(r.nextInt(10) == 0 ? 1 : 0);
            if (info.selfCancelAt > 0 && self.getExecutions() + 1 >= info.selfCancelAt) {
                synchronized (info) {
                    if (info.alive && self.cancel()) {
                        info.alive = false;
                        live.decrementAndGet();
                    }
                }
            }
            int x = r.nextInt(300);
            if (x == 0) {
                throw new AssertionError("intentional Error");
            } else if (x < 6) {
                throw new IllegalStateException("intentional exception");
            }
        } finally {
            info.inFlight.decrementAndGet();
        }
    }

    static Info pick() {
        Object[] arr = interval.values().toArray();
        if (arr.length == 0) {
            return null;
        }
        return (Info) arr[ThreadLocalRandom.current().nextInt(arr.length)];
    }

    static int r() {
        return ThreadLocalRandom.current().nextInt(2);
    }

    static void work(long ms) {
        if (ms > 0) {
            sleep(ms);
        }
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
