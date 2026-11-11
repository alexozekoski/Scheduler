package github.alexozk.service;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link Service} lifecycle: startup once before the loop, the interval and
 * {@link Service#setInterval(long)}, {@link Service#forceExecute()} waiting for
 * the run, a failing {@code execute()} that skips {@code afterExecute} but
 * keeps the loop alive, listener registration and shutdown.
 */
public class ServiceLifecycleTest {

    public static void main(String[] args) throws Exception {
        AtomicInteger startups = new AtomicInteger();
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger afters = new AtomicInteger();
        long created = System.currentTimeMillis();
        long[] startupAt = {0};

        Service<Integer> service = new Service<Integer>("Lifecycle", 100) {
            @Override
            protected void startup() {
                startupAt[0] = System.currentTimeMillis() - created;
                startups.incrementAndGet();
            }

            @Override
            protected void execute() {
                if (executions.incrementAndGet() == 5) {
                    throw new IllegalStateException("5th run fails (intentional)");
                }
            }
        };
        ServiceListenerAdapter<Integer> listener = new ServiceListenerAdapter<Integer>() {
            @Override
            public void afterExecute() {
                afters.incrementAndGet();
            }
        };
        service.addEventListener(listener);
        service.addEventListener(listener);
        check(service.getListeners().size() == 1, "adding the same listener twice should register it once");
        service.start();

        Thread.sleep(1500);
        check(startups.get() == 0 && executions.get() == 0, "nothing should run before the ~2 s startup delay");
        Thread.sleep(1000);
        check(startups.get() == 1, "startup() should run once, ran " + startups);
        check(startupAt[0] >= 1900 && startupAt[0] < 2600, "startup() should run ~2 s after creation, ran after " + startupAt[0] + " ms");
        System.out.println("OK   startup() runs once, " + startupAt[0] + " ms after creation");

        int e0 = executions.get();
        Thread.sleep(1000);
        int perSecond100 = executions.get() - e0;
        check(perSecond100 >= 7 && perSecond100 <= 13, "with interval 100 ms, execute() should run ~10 times per second, ran " + perSecond100);
        check(afters.get() == executions.get() - 1, "afterExecute should be skipped only for the failed run: executions="
                + executions + " afterExecute=" + afters);
        System.out.println("OK   interval 100 ms: " + perSecond100 + " runs/s; the failed run skipped afterExecute and the loop went on");

        service.setInterval(50);
        check(service.getInterval() == 50, "getInterval() should return the new interval");
        Thread.sleep(200);
        e0 = executions.get();
        Thread.sleep(1000);
        int perSecond50 = executions.get() - e0;
        check(perSecond50 >= 15 && perSecond50 <= 26, "with interval 50 ms, execute() should run ~20 times per second, ran " + perSecond50);
        System.out.println("OK   setInterval(50): " + perSecond50 + " runs/s");

        service.setInterval(10_000);
        Thread.sleep(100);
        int before = executions.get();
        service.forceExecute();
        check(executions.get() == before + 1, "forceExecute() should run execute() once and wait for it");
        service.forceExecute(2000);
        check(executions.get() == before + 2, "forceExecute(timeout) should run execute() once more");
        System.out.println("OK   forceExecute() runs now and waits");

        check(service.removeEventListener(listener) && service.getListeners().isEmpty(), "removeEventListener() should remove it");
        service.shutdown();
        int afterShutdown = executions.get();
        Thread.sleep(300);
        check(executions.get() == afterShutdown, "execute() must not run after shutdown()");
        check(service.isShutdown() && !service.getMainTask().isScheduled(), "the service and its main loop should be stopped");
        System.out.println("OK   shutdown() stops the loop");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
