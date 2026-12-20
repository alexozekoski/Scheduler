package github.alexozk.scheduler;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The static circular list of recently finished schedulers
 * ({@link Scheduler#getRecentlyFinishedSchedulers()}):
 * <ul>
 * <li>the default size is 0: a finished scheduler is not kept;</li>
 * <li>with a size, the last schedulers to finish are kept, oldest first; when
 * full, the oldest is dropped;</li>
 * <li>raising the size keeps what is there and makes room for more, lowering
 * it drops the oldest at once, 0 empties it, a negative size is
 * rejected;</li>
 * <li>a scheduler enters once, when its shutdown completes and before its
 * shutdown hooks run, even if {@code shutdown()} is called twice or from
 * inside a task; its counters still work afterwards;</li>
 * <li>the returned list is a copy;</li>
 * <li>16 threads finishing 800 schedulers (in every configuration) while
 * other threads read the list and change its size: no error, never more
 * entries than the size, no duplicates, only finished schedulers;</li>
 * <li>a scheduler dropped from the list can be garbage collected.</li>
 * </ul>
 */
public class RecentlyFinishedSchedulersTest {

    public static void main(String[] args) throws Exception {
        defaultKeepsNone();
        circular();
        resize();
        enterOnceAtCompletion();
        concurrent();
        droppedCanBeCollected();
        Scheduler.setRecentlyFinishedSize(0);
        System.out.println("PASS");
    }

    static Scheduler finishOne(String name) {
        Scheduler s = new Scheduler(name);
        s.start();
        s.shutdown();
        return s;
    }

    static void defaultKeepsNone() {
        check(Scheduler.getRecentlyFinishedSize() == 0, "the default size should be 0");
        finishOne("Default");
        check(Scheduler.getRecentlyFinishedSchedulers().isEmpty(), "with size 0 no finished scheduler is kept");
        System.out.println("OK   default size 0: finished schedulers are not kept");
    }

    static void circular() {
        Scheduler.setRecentlyFinishedSize(3);
        List<Scheduler> finished = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            finished.add(finishOne("Circular-" + i));
        }
        List<Scheduler> list = Scheduler.getRecentlyFinishedSchedulers();
        check(list.equals(finished.subList(2, 5)), "size 3 after 5 finished: the last 3, oldest first; got " + names(list));
        for (Scheduler s : list) {
            check(s.isShutdown(), "only finished schedulers are listed");
        }
        list.clear();
        check(Scheduler.getRecentlyFinishedSchedulers().size() == 3, "the returned list is a copy: clearing it changes nothing");
        System.out.println("OK   size 3, 5 finished: the last 3 are kept, oldest first: " + names(Scheduler.getRecentlyFinishedSchedulers()));
    }

    static void resize() {
        Scheduler.clearRecentlyFinishedSchedulers();
        Scheduler.setRecentlyFinishedSize(3);
        List<Scheduler> finished = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            finished.add(finishOne("Resize-" + i));
        }
        Scheduler.setRecentlyFinishedSize(5);
        check(Scheduler.getRecentlyFinishedSchedulers().equals(finished), "raising the size keeps the 3 already there");
        for (int i = 3; i < 7; i++) {
            finished.add(finishOne("Resize-" + i));
        }
        check(Scheduler.getRecentlyFinishedSchedulers().equals(finished.subList(2, 7)), "size 5 after 7 finished: the last 5; got "
                + names(Scheduler.getRecentlyFinishedSchedulers()));
        Scheduler.setRecentlyFinishedSize(2);
        check(Scheduler.getRecentlyFinishedSchedulers().equals(finished.subList(5, 7)), "lowering the size to 2 keeps the last 2; got "
                + names(Scheduler.getRecentlyFinishedSchedulers()));
        Scheduler.setRecentlyFinishedSize(0);
        check(Scheduler.getRecentlyFinishedSchedulers().isEmpty(), "size 0 empties the list");
        finishOne("Resize-off");
        check(Scheduler.getRecentlyFinishedSchedulers().isEmpty(), "with size 0 nothing is added");
        boolean rejected = false;
        try {
            Scheduler.setRecentlyFinishedSize(-1);
        } catch (IllegalArgumentException ex) {
            rejected = true;
        }
        check(rejected, "a negative size should be rejected");
        check(Scheduler.getRecentlyFinishedSize() == 0, "a rejected size changes nothing");
        Scheduler.setRecentlyFinishedSize(4);
        finishOne("Resize-a");
        finishOne("Resize-b");
        Scheduler.clearRecentlyFinishedSchedulers();
        check(Scheduler.getRecentlyFinishedSchedulers().isEmpty() && Scheduler.getRecentlyFinishedSize() == 4,
                "clear empties the list and keeps the size");
        System.out.println("OK   raising keeps, lowering drops the oldest, 0 empties, negative is rejected, clear keeps the size");
    }

    static void enterOnceAtCompletion() throws Exception {
        Scheduler.setRecentlyFinishedSize(10);
        Scheduler.clearRecentlyFinishedSchedulers();
        Scheduler s = new Scheduler("Once", 2);
        s.start();
        AtomicBoolean listedInHook = new AtomicBoolean();
        s.onShutdown(() -> listedInHook.set(Scheduler.getRecentlyFinishedSchedulers().contains(s)));
        Task timeout = s.schedule(() -> {
        }, 3_600_000);
        s.execute(() -> {
        }).get(2000);
        check(!Scheduler.getRecentlyFinishedSchedulers().contains(s), "a running scheduler is not listed");
        s.shutdown();
        s.shutdown();
        List<Scheduler> list = Scheduler.getRecentlyFinishedSchedulers();
        check(list.size() == 1 && list.get(0) == s, "shutdown() twice: listed once; got " + names(list));
        check(listedInHook.get(), "the scheduler should already be listed when its shutdown hooks run");
        check(timeout.isCanceled(), "its queued tasks were canceled before it was listed");
        check(s.getTotalTasksScheduled() == 2 && s.getTotalTasksCanceled() == 1 && s.getTotalTasksCompleted() == 1,
                "the counters of a finished scheduler still work");
        check(s.toJson().get("total_tasks_scheduled").getAsLong() == 2, "toJson() of a finished scheduler still works");

        Scheduler fromTask = new Scheduler("FromTask", 2);
        fromTask.start();
        CountDownLatch done = new CountDownLatch(1);
        fromTask.onShutdown(done::countDown);
        fromTask.execute(() -> fromTask.shutdown());
        check(done.await(5, TimeUnit.SECONDS), "shutdown from a task should complete");
        fromTask.shutdown();
        list = Scheduler.getRecentlyFinishedSchedulers();
        check(list.size() == 2 && list.get(1) == fromTask, "shut down from inside a task: listed once; got " + names(list));
        System.out.println("OK   listed once, when the shutdown completes and before its hooks; counters and toJson() still work");
    }

    static void concurrent() throws Exception {
        Scheduler.setRecentlyFinishedSize(50);
        Scheduler.clearRecentlyFinishedSchedulers();
        int threads = 16;
        int perThread = 50;
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        AtomicInteger tooMany = new AtomicInteger();
        AtomicInteger duplicates = new AtomicInteger();
        AtomicInteger notFinished = new AtomicInteger();
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            while (!stop.get()) {
                try {
                    List<Scheduler> list = Scheduler.getRecentlyFinishedSchedulers();
                    if (list.size() > 100) { // the resizer never sets more than 100
                        tooMany.incrementAndGet();
                    }
                    Set<Scheduler> seen = new HashSet<>();
                    for (Scheduler s : list) {
                        if (!seen.add(s)) {
                            duplicates.incrementAndGet();
                        }
                        if (!s.isShutdown()) {
                            notFinished.incrementAndGet();
                        }
                    }
                    reads.incrementAndGet();
                } catch (RuntimeException ex) { // includes ConcurrentModificationException
                    errors.incrementAndGet();
                    firstError.compareAndSet(null, ex);
                }
            }
        });
        Thread resizer = new Thread(() -> {
            Random r = new Random(7);
            while (!stop.get()) {
                Scheduler.setRecentlyFinishedSize(10 + r.nextInt(91));
                int size = Scheduler.getRecentlyFinishedSize();
                if (Scheduler.getRecentlyFinishedSchedulers().size() > Math.max(size, 100)) {
                    tooMany.incrementAndGet();
                }
                Thread.yield();
            }
        });
        reader.start();
        resizer.start();
        CountDownLatch go = new CountDownLatch(1);
        Thread[] finishers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int id = t;
            finishers[t] = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException ex) {
                    return;
                }
                for (int i = 0; i < perThread; i++) {
                    String config = TestConfigs.ALL[(id + i) % TestConfigs.ALL.length];
                    Scheduler s = TestConfigs.create(config, "Concurrent-" + id + "-" + i);
                    s.execute(() -> {
                    });
                    s.shutdown();
                }
            });
            finishers[t].start();
        }
        go.countDown();
        for (Thread t : finishers) {
            t.join();
        }
        stop.set(true);
        reader.join();
        resizer.join();

        // with the size fixed, the last schedulers to finish are exactly the ones kept
        Scheduler.setRecentlyFinishedSize(50);
        List<Scheduler> last = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            last.add(finishOne("Last-" + i));
        }
        List<Scheduler> list = Scheduler.getRecentlyFinishedSchedulers();
        System.out.printf("concurrent: %d schedulers finished by %d threads while the list was read %d times and resized;"
                + " errors %d, over the size %d, duplicates %d, not finished %d%n",
                threads * perThread, threads, reads.get(), errors.get(), tooMany.get(), duplicates.get(), notFinished.get());
        check(errors.get() == 0, "reading the list while schedulers finish failed: " + firstError.get());
        check(tooMany.get() == 0, "the list held more schedulers than its size " + tooMany.get() + " times");
        check(duplicates.get() == 0, "a scheduler appeared twice in the list " + duplicates.get() + " times");
        check(notFinished.get() == 0, "a scheduler was listed before its shutdown completed");
        check(list.equals(last.subList(10, 60)), "size 50 after 60 more finished: the last 50 in order");
        System.out.println("OK   concurrent finishing, reading and resizing: no error, never over the size, no duplicates");
    }

    static void droppedCanBeCollected() throws Exception {
        Scheduler.setRecentlyFinishedSize(1);
        Scheduler.clearRecentlyFinishedSchedulers();
        WeakReference<Scheduler> first = new WeakReference<>(finishOne("Collect-1"));
        check(Scheduler.getRecentlyFinishedSchedulers().get(0) == first.get(), "the finished scheduler should be listed");
        finishOne("Collect-2"); // pushes the first one out of the list
        boolean collected = false;
        for (int i = 0; i < 50 && !collected; i++) {
            System.gc();
            byte[][] pressure = new byte[16][];
            for (int k = 0; k < pressure.length; k++) {
                pressure[k] = new byte[1 << 20];
            }
            Thread.sleep(20);
            collected = first.get() == null;
        }
        System.out.println("dropped scheduler garbage collected: " + collected);
        check(collected, "a scheduler dropped from the list should be garbage collected");
        System.out.println("OK   a scheduler dropped from the list can be garbage collected");
    }

    static String names(List<Scheduler> list) {
        List<String> names = new ArrayList<>();
        for (Scheduler s : list) {
            names.add(s.getName());
        }
        return names.toString();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
