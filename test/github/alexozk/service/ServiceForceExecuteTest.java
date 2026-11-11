package github.alexozk.service;

import github.alexozk.scheduler.Task;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link Service#forceExecuteAsync()} called from several threads at once,
 * including before the startup finished, must not duplicate the main task nor
 * make it disappear: afterwards there is exactly one copy and it keeps its
 * regular rate.
 */
public class ServiceForceExecuteTest {

    public static void main(String[] args) throws Exception {
        AtomicInteger runs = new AtomicInteger();
        Service<Object> service = new Service<Object>("Svc", 50) {
            @Override
            protected void execute() {
                runs.incrementAndGet();
            }

            @Override
            protected void startup() {
            }
        };
        service.setExecutors(3);
        service.start();

        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread t = new Thread(() -> {
                for (int k = 0; k < 150; k++) {
                    service.forceExecuteAsync();
                    if (k % 10 == 0) {
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            });
            t.start();
            threads.add(t);
        }
        for (Thread t : threads) {
            t.join();
        }
        Thread.sleep(2600); // past the startup (2 s)

        int copies = 0;
        for (int k = 0; k < 5; k++) {
            int c = 0;
            for (Task t : service.getCopyTasks()) {
                if (t == service.getMainTask()) {
                    c++;
                }
            }
            copies = k == 0 ? c : Math.min(copies, c);
            Thread.sleep(20);
        }
        long e1 = service.getMainTask().getExecutions();
        Thread.sleep(1000);
        long perSecond = service.getMainTask().getExecutions() - e1;
        System.out.println("main task copies=" + copies + ", executions in the last second=" + perSecond + " (expected ~20 with a 50 ms interval)");
        service.shutdown();

        if (copies != 1) {
            throw new AssertionError("expected exactly 1 copy of the main task, found " + copies);
        }
        if (perSecond < 10 || perSecond > 30) {
            throw new AssertionError("the main task should run ~20 times per second, ran " + perSecond);
        }
        System.out.println("PASS");
    }
}
