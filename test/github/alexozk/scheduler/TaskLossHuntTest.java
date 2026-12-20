package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Looks for tasks that are lost, run twice or stay in limbo in situations the
 * other tests do not cover, in every configuration:
 * <ul>
 * <li>executor threads interrupted from outside at random while one-shot,
 * delayed and interval tasks run: no one-shot task lost or repeated, interval
 * tasks keep running;</li>
 * <li>scheduling at the same time as {@code shutdown()}: every task whose
 * {@code schedule()} returned normally ends either completed (it ran once) or
 * canceled (it never ran), never in between, and {@code get()} returns for
 * all of them;</li>
 * <li>chains where each task schedules the next one from a listener
 * ({@code onTaskCompleted}) or from {@code onFinally}, under a concurrent
 * burst: every link runs exactly once;</li>
 * <li>fixed executors resized every millisecond during a burst with timeouts
 * (half canceled) and interval tasks: exact counts.</li>
 * </ul>
 */
public class TaskLossHuntTest {

    public static void main(String[] args) throws Exception {
        for (String config : TestConfigs.ALL) {
            externalInterrupts(config);
        }
        scheduleVersusShutdown(150);
        for (String config : TestConfigs.ALL) {
            chains(config);
        }
        for (String config : new String[]{TestConfigs.ONE, TestConfigs.TWO, TestConfigs.FOUR}) {
            rapidResize(config);
        }
        System.out.println("PASS");
    }

    static void externalInterrupts(String config) throws Exception {
        Scheduler s = TestConfigs.create(config, "Interrupted");
        int oneShots = 30_000;
        AtomicIntegerArray runs = new AtomicIntegerArray(oneShots);
        AtomicInteger done = new AtomicInteger();
        int intervals = 50;
        AtomicIntegerArray intervalRuns = new AtomicIntegerArray(intervals);
        List<Task> periodic = new ArrayList<>();
        for (int i = 0; i < intervals; i++) {
            final int id = i;
            periodic.add(s.scheduleAtInterval(self -> intervalRuns.incrementAndGet(id), 0, 20));
        }
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong interrupts = new AtomicLong();
        Thread interrupter = new Thread(() -> {
            Random r = new Random(3);
            while (!stop.get()) {
                Thread[] executors = s.getExecutors();
                if (executors.length > 0) {
                    executors[r.nextInt(executors.length)].interrupt();
                    interrupts.incrementAndGet();
                }
                try {
                    Thread.sleep(0, 200_000);
                } catch (InterruptedException ex) {
                    return;
                }
            }
        });
        interrupter.start();
        Random r = new Random(config.hashCode());
        for (int i = 0; i < oneShots; i++) {
            final int id = i;
            Runnable body = () -> {
                runs.incrementAndGet(id);
                done.incrementAndGet();
            };
            if (i % 3 == 0) {
                s.schedule(body, r.nextInt(200));
            } else {
                s.execute(body, r.nextInt(5));
            }
            if (i % 2000 == 0) {
                Thread.sleep(20);
            }
        }
        long deadline = System.currentTimeMillis() + 30_000;
        while (done.get() < oneShots && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        int[] before = new int[intervals];
        for (int i = 0; i < intervals; i++) {
            before[i] = intervalRuns.get(i);
        }
        Thread.sleep(300);
        stop.set(true);
        interrupter.join();
        int stalled = 0;
        for (int i = 0; i < intervals; i++) {
            stalled += intervalRuns.get(i) == before[i] ? 1 : 0;
        }
        for (Task t : periodic) {
            t.cancel();
        }
        Thread.sleep(200);
        int lost = 0;
        int repeated = 0;
        for (int i = 0; i < oneShots; i++) {
            lost += runs.get(i) == 0 ? 1 : 0;
            repeated += runs.get(i) > 1 ? 1 : 0;
        }
        String quiet = TestConfigs.awaitQuiet(s, config, 3000);
        System.out.printf("%-21s %,d executor interrupts during %,d one-shot tasks and %d interval tasks: lost %d, repeated %d,"
                + " interval tasks stalled %d%n", config, interrupts.get(), oneShots, intervals, lost, repeated, stalled);
        check(lost == 0, config + ": " + lost + " tasks lost while executor threads were interrupted");
        check(repeated == 0, config + ": " + repeated + " tasks ran twice while executor threads were interrupted");
        check(stalled == 0, config + ": " + stalled + " interval tasks stopped running while executor threads were interrupted");
        check(quiet == null, config + ": the scheduler did not settle: " + quiet);
        s.shutdown();
    }

    static void scheduleVersusShutdown(int rounds) throws Exception {
        long accepted = 0;
        long completed = 0;
        long canceled = 0;
        for (int round = 0; round < rounds; round++) {
            String config = TestConfigs.ALL[round % TestConfigs.ALL.length];
            Scheduler s = TestConfigs.create(config, "Race-" + round);
            List<Task> tasks = Collections.synchronizedList(new ArrayList<>());
            List<AtomicInteger> counters = Collections.synchronizedList(new ArrayList<>());
            CountDownLatch go = new CountDownLatch(1);
            Thread[] producers = new Thread[4];
            for (int p = 0; p < producers.length; p++) {
                final long seed = round * 31L + p;
                producers[p] = new Thread(() -> {
                    Random r = new Random(seed);
                    try {
                        go.await();
                    } catch (InterruptedException ex) {
                        return;
                    }
                    for (int i = 0; i < 400; i++) {
                        AtomicInteger ran = new AtomicInteger();
                        Task t;
                        try {
                            int kind = r.nextInt(3);
                            if (kind == 0) {
                                t = s.execute(() -> {
                                    ran.incrementAndGet();
                                });
                            } else if (kind == 1) {
                                t = s.schedule(() -> {
                                    ran.incrementAndGet();
                                }, r.nextInt(30));
                            } else {
                                t = s.scheduleAtInterval(self -> ran.incrementAndGet(), 0, 1 + r.nextInt(10));
                            }
                        } catch (RuntimeException rejected) {
                            return; // the scheduler is shut down: rejected, nothing to track
                        }
                        synchronized (tasks) {
                            tasks.add(t);
                            counters.add(ran);
                        }
                    }
                });
                producers[p].start();
            }
            Random r = new Random(round);
            go.countDown();
            Thread.sleep(r.nextInt(10));
            s.shutdown();
            for (Thread p : producers) {
                p.join(10_000);
                check(!p.isAlive(), "round " + round + ": a producer hung");
            }
            List<Task> all;
            List<AtomicInteger> ran;
            synchronized (tasks) {
                all = new ArrayList<>(tasks);
                ran = new ArrayList<>(counters);
            }
            for (int i = 0; i < all.size(); i++) {
                Task t = all.get(i);
                long t0 = System.currentTimeMillis();
                t.get(2000);
                check(System.currentTimeMillis() - t0 < 1500, "round " + round + " (" + config + "): get() of " + t
                        + " did not return after the shutdown");
                int n = ran.get(i).get();
                if (t.isInterval()) {
                    check(t.isCanceled(), "round " + round + " (" + config + "): interval task " + t + " not canceled after the shutdown");
                    check(!t.isScheduled(), "round " + round + ": interval task still scheduled after the shutdown");
                    canceled++;
                } else if (t.isCompleted()) {
                    check(n == 1 && !t.isCanceled(), "round " + round + " (" + config + "): completed one-shot task ran " + n + " times");
                    completed++;
                } else {
                    check(t.isCanceled() && n == 0, "round " + round + " (" + config + "): one-shot task " + t
                            + " neither completed nor canceled (ran " + n + " times, canceled " + t.isCanceled() + ")");
                    canceled++;
                }
                check(!t.isScheduled(), "round " + round + " (" + config + "): task " + t + " still scheduled after the shutdown");
            }
            accepted += all.size();
        }
        System.out.printf("schedule() racing shutdown(), %d rounds in every configuration: %,d tasks accepted, %,d completed,"
                + " %,d canceled, none in limbo, get() returned for all%n", rounds, accepted, completed, canceled);
    }

    static void chains(String config) throws Exception {
        Scheduler s = TestConfigs.create(config, "Chains");
        int chains = 200;
        int length = 50;
        AtomicIntegerArray listenerLinks = new AtomicIntegerArray(chains * length);
        AtomicIntegerArray finallyLinks = new AtomicIntegerArray(chains * length);
        AtomicInteger finished = new AtomicInteger();
        s.addTaskListener(new TaskListenerAdapter() {
            @Override
            public void onTaskCompleted(Task task) {
                String name = task.getName();
                if (name != null && name.startsWith("L:")) {
                    int link = Integer.parseInt(name.substring(2));
                    if ((link + 1) % length != 0) {
                        int next = link + 1;
                        s.execute("L:" + next, self -> listenerLinks.incrementAndGet(next));
                    } else {
                        finished.incrementAndGet();
                    }
                }
            }
        });
        for (int c = 0; c < chains; c++) {
            final int first = c * length;
            s.execute("L:" + first, self -> listenerLinks.incrementAndGet(first));
            scheduleFinallyLink(s, first, length, finallyLinks, finished);
        }
        // a burst at the same time
        AtomicInteger burst = new AtomicInteger();
        for (int i = 0; i < 50_000; i++) {
            s.execute(() -> {
                burst.incrementAndGet();
            }, i % 3);
        }
        long deadline = System.currentTimeMillis() + 30_000;
        while (finished.get() < 2 * chains && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        Thread.sleep(200);
        int lost = 0;
        int repeated = 0;
        for (int i = 0; i < chains * length; i++) {
            lost += (listenerLinks.get(i) == 0 ? 1 : 0) + (finallyLinks.get(i) == 0 ? 1 : 0);
            repeated += (listenerLinks.get(i) > 1 ? 1 : 0) + (finallyLinks.get(i) > 1 ? 1 : 0);
        }
        System.out.printf("%-21s %d chains of %d links (next link from a listener or from onFinally) during a burst of 50,000:"
                + " lost %d, repeated %d%n", config, 2 * chains, length, lost, repeated);
        check(lost == 0, config + ": " + lost + " chain links never ran");
        check(repeated == 0, config + ": " + repeated + " chain links ran twice");
        check(burst.get() == 50_000, config + ": the burst lost tasks");
        s.shutdown();
    }

    static void scheduleFinallyLink(Scheduler s, int link, int length, AtomicIntegerArray links, AtomicInteger finished) {
        Task t = s.createUnscheduledTask(self -> links.incrementAndGet(link));
        t.onFinally(() -> {
            if ((link + 1) % length != 0) {
                scheduleFinallyLink(s, link + 1, length, links, finished);
            } else {
                finished.incrementAndGet();
            }
        });
        t.schedule();
    }

    static void rapidResize(String config) throws Exception {
        Scheduler s = TestConfigs.create(config, "Resize");
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong resizes = new AtomicLong();
        Thread changer = new Thread(() -> {
            Random r = new Random(11);
            while (!stop.get()) {
                s.setExecutors(1 + r.nextInt(6));
                resizes.incrementAndGet();
                try {
                    Thread.sleep(1);
                } catch (InterruptedException ex) {
                    return;
                }
            }
        });
        changer.start();
        int oneShots = 50_000;
        AtomicIntegerArray runs = new AtomicIntegerArray(oneShots);
        AtomicInteger done = new AtomicInteger();
        int timeouts = 2000;
        AtomicIntegerArray timeoutRuns = new AtomicIntegerArray(timeouts);
        boolean[] canceledOk = new boolean[timeouts];
        List<Task> timeoutTasks = new ArrayList<>();
        int intervals = 100;
        AtomicIntegerArray intervalRuns = new AtomicIntegerArray(intervals);
        List<Task> periodic = new ArrayList<>();
        for (int i = 0; i < intervals; i++) {
            final int id = i;
            periodic.add(s.scheduleAtInterval(self -> intervalRuns.incrementAndGet(id), 0, 20));
        }
        for (int i = 0; i < timeouts; i++) {
            final int id = i;
            timeoutTasks.add(s.schedule(() -> {
                timeoutRuns.incrementAndGet(id);
            }, 100 + i % 400));
        }
        Thread[] producers = new Thread[2];
        for (int p = 0; p < producers.length; p++) {
            final int start = p;
            producers[p] = new Thread(() -> {
                for (int i = start; i < oneShots; i += producers.length) {
                    final int id = i;
                    s.execute(() -> {
                        runs.incrementAndGet(id);
                        done.incrementAndGet();
                    }, id % 4);
                }
            });
            producers[p].start();
        }
        for (int i = 0; i < timeouts; i += 2) {
            canceledOk[i] = timeoutTasks.get(i).cancel();
        }
        for (Thread p : producers) {
            p.join();
        }
        long deadline = System.currentTimeMillis() + 30_000;
        while (done.get() < oneShots && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        Thread.sleep(700); // every timeout is due by now
        int[] before = new int[intervals];
        for (int i = 0; i < intervals; i++) {
            before[i] = intervalRuns.get(i);
        }
        Thread.sleep(300);
        stop.set(true);
        changer.join();
        int stalled = 0;
        for (int i = 0; i < intervals; i++) {
            stalled += intervalRuns.get(i) == before[i] ? 1 : 0;
        }
        for (Task t : periodic) {
            t.cancel();
        }
        int lost = 0;
        int repeated = 0;
        for (int i = 0; i < oneShots; i++) {
            lost += runs.get(i) == 0 ? 1 : 0;
            repeated += runs.get(i) > 1 ? 1 : 0;
        }
        int timeoutWrong = 0;
        for (int i = 0; i < timeouts; i++) {
            int expected = canceledOk[i] ? 0 : 1;
            timeoutWrong += timeoutRuns.get(i) != expected ? 1 : 0;
        }
        System.out.printf("%-21s %,d resizes (1 to 6 executors) during %,d tasks, %d timeouts (half canceled), %d interval tasks:"
                + " lost %d, repeated %d, wrong timeouts %d, interval tasks stalled %d%n",
                config, resizes.get(), oneShots, timeouts, intervals, lost, repeated, timeoutWrong, stalled);
        check(lost == 0, config + ": " + lost + " tasks lost while resizing");
        check(repeated == 0, config + ": " + repeated + " tasks ran twice while resizing");
        check(timeoutWrong == 0, config + ": " + timeoutWrong + " timeouts ran when canceled or did not run when not canceled");
        check(stalled == 0, config + ": " + stalled + " interval tasks stopped while resizing");
        s.shutdown();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
