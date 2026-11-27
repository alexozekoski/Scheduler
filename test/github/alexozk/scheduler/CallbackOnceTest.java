package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Callbacks run exactly once per run, even when they are registered right
 * after {@link Task#get()} returns.
 * <p>
 * {@code get()} returns as soon as the task is marked completed, while the
 * executor may still be about to run the callbacks. A callback registered in
 * that window used to run twice: once at once on the registering thread
 * (because the task was completed) and once more on the executor. This test
 * repeats that window thousands of times.
 */
public class CallbackOnceTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("CallbackOnce", 2);
        s.start();
        int rounds = 3000;
        int wrongFinally = 0;
        int wrongCatch = 0;
        AtomicInteger[] finallies = new AtomicInteger[rounds];
        AtomicInteger[] catches = new AtomicInteger[rounds];
        for (int i = 0; i < rounds; i++) {
            AtomicInteger f = new AtomicInteger();
            AtomicInteger c = new AtomicInteger();
            finallies[i] = f;
            catches[i] = c;
            Task t = s.createUnscheduledTask((Runnable) () -> {
                throw new IllegalStateException("fails on purpose");
            });
            t.onCatch(ex -> { }); // silence the first handler
            t.schedule();
            t.get(2000);
            // registered right after get(): the executor may still be in its callback phase
            t.onCatch(ex -> c.incrementAndGet());
            t.onFinally(f::incrementAndGet);
        }
        Thread.sleep(300);
        for (int i = 0; i < rounds; i++) {
            if (finallies[i].get() != 1) {
                wrongFinally++;
            }
            if (catches[i].get() != 1) {
                wrongCatch++;
            }
        }
        s.shutdown();
        System.out.println(rounds + " rounds: onFinally not run exactly once in " + wrongFinally + ", onCatch not run exactly once in " + wrongCatch);
        if (wrongFinally > 0 || wrongCatch > 0) {
            throw new AssertionError("callbacks registered after get() must run exactly once (onFinally wrong in "
                    + wrongFinally + " rounds, onCatch wrong in " + wrongCatch + ")");
        }
        System.out.println("PASS");
    }
}
