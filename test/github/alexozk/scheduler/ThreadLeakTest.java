package github.alexozk.scheduler;

import github.alexozk.service.Service;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;

/**
 * Creating and shutting down many schedulers and services must not leak
 * threads nor entries in {@link Scheduler#ALL_ALIVE_SCHEDULERS}.
 */
public class ThreadLeakTest {

    public static void main(String[] args) throws Exception {
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        int baseline = settledThreadCount(mx);
        int peak = 0;
        for (int i = 0; i < 200; i++) {
            Scheduler s = new Scheduler("Leak-" + i, 1 + i % 3);
            s.start();
            s.scheduleAtInterval(() -> { }, 0, 5);
            s.execute(() -> { }).get(2000);
            peak = Math.max(peak, mx.getThreadCount());
            s.shutdown();
        }
        for (int i = 0; i < 20; i++) {
            Service<Object> service = new Service<Object>("LeakService-" + i, 10) {
                @Override
                protected void startup() {
                }

                @Override
                protected void execute() {
                }
            };
            service.start();
            service.forceExecuteAsync();
            service.shutdown();
        }
        int after = settledThreadCount(mx);
        System.out.println("threads: before=" + baseline + " peak=" + peak + " after=" + after
                + " | alive schedulers=" + Scheduler.ALL_ALIVE_SCHEDULERS.size());
        check(after <= baseline + 1, "threads leaked: " + baseline + " before, " + after + " after 220 schedulers");
        check(Scheduler.ALL_ALIVE_SCHEDULERS.isEmpty(), "ALL_ALIVE_SCHEDULERS should be empty, has " + Scheduler.ALL_ALIVE_SCHEDULERS.size());
        System.out.println("PASS");
    }

    /**
     * Thread count once it stops changing (threads that just ended may still be
     * counted for a moment).
     */
    private static int settledThreadCount(ThreadMXBean mx) throws InterruptedException {
        int last = -1;
        for (int i = 0; i < 50; i++) {
            int now = mx.getThreadCount();
            if (now == last) {
                return now;
            }
            last = now;
            Thread.sleep(100);
        }
        return last;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
