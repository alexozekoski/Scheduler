package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * How long the debugging and counting methods hold the scheduler lock when
 * many tasks are pending (100,000 timeouts, the "global timeouts" pattern),
 * and how much that delays everybody else: while the lock is held, nothing can
 * be scheduled, canceled or dispatched, so even due tasks wait.
 * <p>
 * Prints the time each method takes, then measures the worst delay of
 * {@code schedule()} + {@code cancel()} on another thread while a monitor
 * calls each method every 100 ms (as a dashboard or health check would). A
 * documented limitation (see "Known limitations" in the README): the test
 * reports the numbers and does not fail.
 */
public class MonitoringStallTest {

    interface Call {

        void run(Scheduler s);
    }

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Monitored", 2);
        s.start();
        int pending = 100_000;
        for (int i = 0; i < pending; i++) {
            s.schedule(() -> {
            }, 3_600_000 + i);
        }
        String[] names = {"toJson()", "getTasks()", "getCopyTasks()", "getIntervalTasksSize()", "getNotIntervalTasksSize()",
            "hasTasksOnInterval()", "getTasksSize()"};
        Call[] calls = {
            Scheduler::toJson, Scheduler::getTasks, Scheduler::getCopyTasks, Scheduler::getIntervalTasksSize,
            Scheduler::getNotIntervalTasksSize, Scheduler::hasTasksOnInterval, Scheduler::getTasksSize
        };
        for (int i = 0; i < calls.length; i++) {
            calls[i].run(s); // warm-up
        }
        String worstName = null;
        double worstStall = 0;
        StringBuilder report = new StringBuilder();
        for (int i = 0; i < calls.length; i++) {
            long t0 = System.nanoTime();
            calls[i].run(s);
            double holdMs = (System.nanoTime() - t0) / 1e6;
            double stall = stallWhileMonitoring(s, calls[i], 1500);
            System.out.printf("%-26s with %,d pending: takes %6.1f ms; worst schedule()+cancel() meanwhile %6.1f ms%n",
                    names[i], pending, holdMs, stall);
            if (stall > worstStall) {
                worstStall = stall;
                worstName = names[i];
            }
            if (stall > 100) {
                report.append(names[i]).append(String.format(" blocks scheduling for %.0f ms; ", stall));
            }
        }
        s.shutdown();
        if (report.length() > 0) {
            // documented limitation: reported, not a failure
            System.out.println("LIMITATION (documented): with " + pending + " pending tasks, " + report + "(worst: " + worstName + ")");
        }
        System.out.println("PASS");
    }

    static double stallWhileMonitoring(Scheduler s, Call call, long millis) throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        Thread monitor = new Thread(() -> {
            while (!stop.get()) {
                call.run(s);
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ex) {
                    return;
                }
            }
        });
        monitor.start();
        long worst = 0;
        long end = System.nanoTime() + millis * 1_000_000;
        while (System.nanoTime() < end) {
            long t0 = System.nanoTime();
            Task t = s.schedule(() -> {
            }, 3_600_000);
            t.cancel();
            worst = Math.max(worst, System.nanoTime() - t0);
        }
        stop.set(true);
        monitor.join();
        return worst / 1e6;
    }

}
