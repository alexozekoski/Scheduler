package github.alexozk.scheduler;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Virtual threads (Java 21+): tasks run on virtual threads, several virtual
 * executors work in parallel, and {@link Scheduler#ALLOW_VIRTUAL_THREADS}
 * switches back to platform threads. Skipped on older Java versions.
 */
public class VirtualThreadTest {

    public static void main(String[] args) throws Exception {
        int feature = Runtime.version().feature();
        if (feature < 21) {
            Scheduler s = new Scheduler(true);
            check(!s.isVirtualThread(), "virtual threads must be off before Java 21");
            System.out.println("OK   Java " + feature + ": virtual threads unavailable, platform threads used");
            System.out.println("PASS");
            return;
        }
        Method isVirtual = Thread.class.getMethod("isVirtual");

        Scheduler s = new Scheduler("Virtual", 4, true);
        s.start();
        check(s.isVirtualThread(), "isVirtualThread() should be true on Java " + feature);
        AtomicReference<Thread> ranOn = new AtomicReference<>();
        s.execute(() -> ranOn.set(Thread.currentThread())).get(2000);
        check((Boolean) isVirtual.invoke(ranOn.get()), "the task should run on a virtual thread, ran on " + ranOn.get());
        System.out.println("OK   tasks run on virtual threads");

        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            tasks.add(s.execute(() -> {
                maxConcurrent.accumulateAndGet(concurrent.incrementAndGet(), Math::max);
                sleep(20);
                concurrent.decrementAndGet();
            }));
        }
        for (Task t : tasks) {
            t.get(5000);
            check(t.isCompleted(), "every task should complete on virtual executors");
        }
        check(maxConcurrent.get() > 1 && maxConcurrent.get() <= 4, "4 virtual executors should run up to 4 tasks at once, max was " + maxConcurrent);
        s.shutdown();
        System.out.println("OK   4 virtual executors run in parallel (max " + maxConcurrent + " at once)");

        Scheduler.ALLOW_VIRTUAL_THREADS = false;
        try {
            Scheduler platform = new Scheduler(true);
            check(!platform.isVirtualThread(), "ALLOW_VIRTUAL_THREADS=false should force platform threads");
            platform.start();
            platform.execute(() -> ranOn.set(Thread.currentThread())).get(2000);
            check(!(Boolean) isVirtual.invoke(ranOn.get()), "the task should run on a platform thread");
            platform.shutdown();
        } finally {
            Scheduler.ALLOW_VIRTUAL_THREADS = true;
        }
        System.out.println("OK   ALLOW_VIRTUAL_THREADS=false falls back to platform threads");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
