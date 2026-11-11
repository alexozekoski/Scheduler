package github.alexozk.scheduler;

import github.alexozk.scheduler.Scheduler;
import github.alexozk.scheduler.Task;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * {@link Task#cancel()} and {@link Task#schedule()} of the SAME task on
 * different threads, with no synchronization on the caller side. At the end,
 * the task's own state is the truth:
 * <ul>
 * <li>scheduled and not canceled: it must be queued (or on an executor) and
 * running;</li>
 * <li>not scheduled: it must not be queued nor run.</li>
 * </ul>
 * Part 1 deterministically reproduces the interleaving that used to make the
 * task disappear; part 2 is a random stress run.
 * <p>
 * Usage: {@code java github.alexozk.scheduler.CancelRescheduleRaceTest [seconds]}
 * (default 8).
 */
public class CancelRescheduleRaceTest {

    public static void main(String[] args) throws Exception {
        boolean ok = deterministic() & stress(args.length > 0 ? Integer.parseInt(args[0]) : 8);
        System.out.println(ok ? "PASS" : "FAIL see the lines above");
        // halt: a failure may leave threads blocked in the instrumented scheduler
        Runtime.getRuntime().halt(ok ? 0 : 1);
    }

    // cancel() stops right before removing; the run finishes; another thread reschedules; the cancel finishes
    static boolean deterministic() throws Exception {
        CountDownLatch inCancel = new CountDownLatch(1), release = new CountDownLatch(1);
        Scheduler s = new Scheduler("Det", 2) {
            @Override
            protected void removeCanceledTask(Task t, long generation) {
                if (Thread.currentThread().getName().equals("canceller")) {
                    inCancel.countDown();
                    try { release.await(); } catch (InterruptedException e) { }
                }
                super.removeCanceledTask(t, generation);
            }
        };
        s.start();
        CountDownLatch running = new CountDownLatch(1);
        Task t = s.scheduleAtInterval("iv", () -> { running.countDown(); sleep(200); }, 0, 50);
        running.await();
        Thread a = new Thread(t::cancel, "canceller");
        a.start();
        inCancel.await();
        while (t.isInExcution()) { sleep(5); }
        sleep(30);
        Thread b = new Thread(t::schedule, "rescheduler");
        b.start();
        b.join();
        release.countDown();
        a.join();
        long e0 = t.getExecutions();
        sleep(700);
        long delta = t.getExecutions() - e0;
        boolean ok = t.isScheduled() && !t.isCanceled() && s.getTasksSize() == 1 && delta > 0;
        System.out.println((ok ? "OK   " : "FAIL ") + "deterministic interleaving: scheduled=" + t.isScheduled() + " canceled=" + t.isCanceled()
                + " tasksSize=" + s.getTasksSize() + " runs in 700 ms=" + delta + (ok ? "" : " (the task disappeared)"));
        s.shutdown();
        return ok;
    }

    static boolean stress(int seconds) throws Exception {
        Scheduler.SHOW_WARNINGS = false;
        Scheduler s = new Scheduler("Race", 3);
        s.start();
        List<Task> all = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            Task t = s.scheduleAtInterval("R" + i, () -> { if (ThreadLocalRandom.current().nextInt(8) == 0) sleep(1); }, 0, 5 + i % 20);
            all.add(t);
        }
        long end = System.currentTimeMillis() + seconds * 1000L;
        AtomicLong ops = new AtomicLong();
        List<Thread> ts = new ArrayList<>();
        for (int k = 0; k < 6; k++) {
            Thread th = new Thread(() -> {
                ThreadLocalRandom r = ThreadLocalRandom.current();
                while (System.currentTimeMillis() < end) {
                    Task t = all.get(r.nextInt(all.size()));
                    if (r.nextBoolean()) {
                        t.cancel();
                    } else {
                        try { t.schedule(); } catch (IllegalStateException ignore) { }
                    }
                    ops.incrementAndGet();
                    if (r.nextInt(50) == 0) sleep(1);
                }
            });
            th.start();
            ts.add(th);
        }
        for (Thread th : ts) th.join();
        // make sure half of the tasks end up scheduled
        for (int i = 0; i < all.size(); i += 2) {
            try { all.get(i).schedule(); } catch (IllegalStateException ignore) { }
        }
        sleep(500);
        Set<Task> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        int dupPersist = Integer.MAX_VALUE;
        for (int k = 0; k < 5; k++) {
            Map<Task, Integer> c = new IdentityHashMap<>();
            for (Task t : s.getCopyTasks()) c.merge(t, 1, Integer::sum);
            seen.addAll(c.keySet());
            int d = 0;
            for (int n : c.values()) if (n > 1) d++;
            dupPersist = Math.min(dupPersist, d);
            sleep(23);
        }
        Map<Task, Long> before = new IdentityHashMap<>();
        for (Task t : all) before.put(t, t.getExecutions());
        sleep(800);
        int lost = 0, ghost = 0, stalled = 0, ranWhileCanceled = 0, active = 0;
        for (Task t : all) {
            long delta = t.getExecutions() - before.get(t);
            if (t.isScheduled() && !t.isCanceled()) {
                active++;
                if (!seen.contains(t)) { lost++; System.out.println("FAIL lost: " + t.toJson()); }
                if (delta == 0) stalled++;
            } else {
                if (seen.contains(t)) ghost++;
                if (delta > 0) ranWhileCanceled++;
            }
        }
        s.shutdown();
        boolean ok = lost == 0 && ghost == 0 && stalled == 0 && ranWhileCanceled == 0 && dupPersist == 0;
        System.out.println((ok ? "OK   " : "FAIL ") + "stress: ops=" + ops.get() + " scheduled=" + active + "/" + all.size() + " lost=" + lost
                + " stalled=" + stalled + " canceled-but-queued=" + ghost + " ran-while-canceled=" + ranWhileCanceled
                + " duplicated=" + dupPersist);
        return ok;
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
