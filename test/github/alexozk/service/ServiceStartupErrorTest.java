package github.alexozk.service;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@link Service} whose {@code startup()} throws must still start its main
 * loop, and its listeners must receive every event.
 */
public class ServiceStartupErrorTest {

    public static void main(String[] args) throws Exception {
        AtomicInteger startups = new AtomicInteger();
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger before = new AtomicInteger();
        AtomicInteger after = new AtomicInteger();
        List<Integer> values = new CopyOnWriteArrayList<>();

        Service<Integer> service = new Service<Integer>("StartupError", 100) {
            @Override
            protected void startup() {
                startups.incrementAndGet();
                System.out.println("startup throws a NullPointerException on purpose:");
                String text = null;
                text.length();
            }

            @Override
            protected void execute() {
                executeValue(executions.incrementAndGet());
            }
        };
        service.addEventListener(new ServiceListener<Integer>() {
            @Override
            public void beforeExecute() {
                before.incrementAndGet();
            }

            @Override
            public void afterExecute() {
                after.incrementAndGet();
            }

            @Override
            public void executeValue(Integer value) {
                values.add(value);
            }
        });
        service.start();

        Thread.sleep(2700); // startup runs ~2 s after creation, then every 100 ms
        service.shutdown();
        System.out.println("startups=" + startups + " executions=" + executions + " before=" + before + " after=" + after);

        check(startups.get() == 1, "startup() should run once, ran " + startups);
        check(executions.get() >= 3, "execute() should run after the failed startup, ran " + executions);
        check(before.get() == executions.get() && after.get() == executions.get(),
                "beforeExecute/afterExecute should run once per execute()");
        check(values.size() == executions.get() && values.get(0) == 1, "executeValue should deliver every published value: " + values);
        check(!service.getMainTask().isScheduled(), "shutdown() should cancel the main loop");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
