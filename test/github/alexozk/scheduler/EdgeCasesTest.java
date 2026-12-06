package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Edge cases found during review:
 * <ol>
 * <li>a manual run ({@code Service.forceExecute()} / {@link Task#execute()})
 * with 2+ executors must not duplicate the interval task nor steal executors
 * from other tasks;</li>
 * <li>the error of one run must not be erased by the next run;</li>
 * <li>{@link Task#setInterval(long)} and {@link Task#setDelay(long)} take
 * effect immediately;</li>
 * <li>cancel + setDelay + schedule from inside the task honors the new
 * delay.</li>
 * </ol>
 */
public class EdgeCasesTest {

    static int fails = 0;

    public static void main(String[] args) throws Exception {
        Scheduler.SHOW_WARNINGS = false;
        manualRunNoDuplicate();
        errorNotLost();
        timingChangesApplyNow();
        rescheduleInsideRespectsDelay();
        System.out.println(fails == 0 ? "PASS" : fails + " check(s) failed");
        // exit explicitly: a failed check may leave executor threads behind
        System.exit(fails == 0 ? 0 : 1);
    }

    static void manualRunNoDuplicate() throws Exception {
        Scheduler s = new Scheduler("Manual", 2);
        s.start();
        Task t = s.scheduleAtInterval((Task tk) -> sleep(60), 0, 50);
        Task u = s.scheduleAtInterval((Task tk) -> { }, 0, 20);
        sleep(300);
        for (int i = 0; i < 5; i++) {
            new Thread(t::execute).start();
            sleep(100);
        }
        sleep(500);
        long u0 = u.getExecutions();
        sleep(1000);
        long rate = u.getExecutions() - u0;
        int dupSamples = 0;
        for (int i = 0; i < 500; i++) {
            int c = 0;
            for (Task x : s.getCopyTasks()) {
                if (x == t) {
                    c++;
                }
            }
            if (c >= 2) {
                dupSamples++;
            }
            sleep(1);
        }
        s.shutdown();
        boolean ok = dupSamples < 50 && rate >= 40;
        report(ok, "manual runs do not duplicate the task: duplicated samples=" + dupSamples + "/500, other task=" + rate + " runs/s (expected ~50)");
    }

    static void errorNotLost() throws Exception {
        AtomicInteger catches = new AtomicInteger(), nullCatch = new AtomicInteger();
        Scheduler s = new Scheduler("Err", 4);
        s.start();
        // create, attach onCatch, then schedule: no run can happen before the handler exists
        Task t = s.createUnscheduledTask((Task tk) -> {
            sleep(2);
            throw new RuntimeException("boom");
        }, 0, 1);
        t.onCatch(ex -> {
            catches.incrementAndGet();
            if (ex == null) {
                nullCatch.incrementAndGet();
            }
        });
        t.schedule();
        sleep(100);
        for (int i = 0; i < 20; i++) {
            new Thread(() -> {
                try {
                    t.execute();
                } catch (Throwable e) {
                    // concurrent manual runs may be rejected; only the errors matter here
                }
            }).start();
        }
        sleep(3000);
        t.cancel();
        sleep(200);
        long executions = t.getExecutions();
        s.shutdown();
        boolean ok = nullCatch.get() == 0 && catches.get() >= executions - 1;
        report(ok, "errors are not lost: executions=" + executions + " onCatch=" + catches.get() + " onCatch(null)=" + nullCatch.get());
    }

    static void timingChangesApplyNow() throws Exception {
        Scheduler s = new Scheduler("Timing", 1);
        s.start();
        AtomicInteger runs = new AtomicInteger();
        Task t = s.scheduleAtInterval((Task tk) -> runs.incrementAndGet(), 0, 3000);
        sleep(200);
        t.setInterval(100);
        sleep(1000);
        int r = runs.get();
        t.cancel();
        s.schedule((Runnable) () -> { }, 3000);
        long[] at = {0};
        long t0 = System.currentTimeMillis();
        Task q = s.schedule((Runnable) () -> {
            at[0] = System.currentTimeMillis() - t0;
        }, 5000);
        sleep(100);
        q.setDelay(0);
        sleep(300);
        s.shutdown();
        boolean ok = r >= 8 && at[0] > 0 && at[0] < 400;
        report(ok, "setInterval/setDelay apply immediately: runs in 1 s after setInterval(100)=" + r + ", setDelay(0) ran after " + at[0] + " ms");
    }

    static void rescheduleInsideRespectsDelay() throws Exception {
        Scheduler s = new Scheduler("Resched", 1);
        s.start();
        long[] second = {0};
        long t0 = System.currentTimeMillis();
        AtomicInteger n = new AtomicInteger();
        s.scheduleAtInterval((Task tk) -> {
            int k = n.incrementAndGet();
            if (k == 1) {
                tk.cancel();
                tk.setDelay(0);
                tk.schedule();
            } else if (k == 2) {
                second[0] = System.currentTimeMillis() - t0;
            }
        }, 0, 2000);
        sleep(600);
        s.shutdown();
        boolean ok = second[0] > 0 && second[0] < 500;
        report(ok, "rescheduling inside the task honors the new delay: 2nd run after " + second[0] + " ms (not ~2000 ms)");
    }

    static void report(boolean ok, String message) {
        if (!ok) {
            fails++;
        }
        System.out.println((ok ? "OK   " : "FAIL ") + message);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
