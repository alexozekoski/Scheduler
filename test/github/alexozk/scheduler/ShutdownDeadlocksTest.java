package github.alexozk.scheduler;

import github.alexozk.scheduler.Scheduler;
import github.alexozk.scheduler.Task;
import github.alexozk.scheduler.TaskListenerAdapter;
import github.alexozk.service.Service;
import java.util.concurrent.*;

/**
 * Shutdown scenarios that used to deadlock. Each scenario runs in its own
 * thread and must finish within 5 seconds.
 */
public class ShutdownDeadlocksTest {

    static int fails = 0;

    public static void main(String[] args) throws Exception {
        Scheduler.SHOW_WARNINGS = false;

        check("shutdown while a task waits (get) for another task still in the queue", () -> {
            Scheduler s = new Scheduler("GetInside", 2);
            s.start();
            s.execute("Z", () -> sleep(300));
            s.execute("X", () -> {
                try { s.schedule(() -> 42, 200); } catch (Exception e) { }
            });
            sleep(100);
            s.shutdown();
        });

        check("Service: shutdown called from inside the main task while forceExecute waits", () -> {
            CountDownLatch inMain = new CountDownLatch(1);
            boolean[] once = {false};
            Service<Object>[] ref = new Service[1];
            Service<Object> svc = new Service<Object>("Svc", 100) {
                @Override protected void startup() { }
                @Override protected void execute() {
                    if (once[0]) return;
                    once[0] = true;
                    inMain.countDown();
                    sleep(300);
                    ref[0].shutdown();
                }
            };
            ref[0] = svc;
            svc.start();
            svc.setExecutors(2);
            inMain.await();
            svc.forceExecuteAsync();
            long deadline = System.currentTimeMillis() + 4000;
            while (System.currentTimeMillis() < deadline) {
                boolean alive = false;
                for (Thread t : svc.getExecutors()) alive |= t.isAlive();
                if (svc.isShutdown() && !alive) return;
                sleep(20);
            }
            throw new IllegalStateException("executors still alive");
        });

        check("onTaskAdded listener calling shutdown()", () -> {
            Scheduler s = new Scheduler("ListenerSD", 2);
            s.addTaskListener(new TaskListenerAdapter() {
                @Override public void onTaskAdded(Task task) {
                    if ("stop".equals(task.getName())) s.shutdown();
                }
            });
            s.start();
            s.scheduleAtInterval(() -> { }, 0, 10);
            sleep(50);
            s.execute("stop", () -> { });
        });

        check("shutdown called from inside a task (3 executors)", () -> {
            Scheduler s = new Scheduler("InsideSD", 3);
            s.start();
            for (int i = 0; i < 5; i++) s.scheduleAtInterval(() -> sleep(5), 0, 10);
            Task t = s.schedule(() -> s.shutdown(), 100);
            sleep(400);
            if (!s.isShutdown()) throw new IllegalStateException("did not shut down");
            s.join(3000);
        });

        check("join() called from inside a task does not wait for itself", () -> {
            Scheduler s = new Scheduler("JoinInside", 1);
            s.start();
            CountDownLatch done = new CountDownLatch(1);
            s.execute(() -> {
                try { s.join(100); } catch (InterruptedException e) { }
                done.countDown();
            });
            if (!done.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("join hung");
            s.shutdown();
        });

        check("onShutdown registered before and after runs once each", () -> {
            Scheduler s = new Scheduler("Callback", 2);
            s.start();
            int[] count = {0, 0};
            s.onShutdown(() -> count[0]++);
            s.shutdown();
            s.onShutdown(() -> count[1]++);
            if (count[0] != 1 || count[1] != 1) throw new IllegalStateException("callbacks=" + count[0] + "," + count[1]);
        });

        check("shutdown() from inside a manual run (non-executor thread)", () -> {
            Scheduler s = new Scheduler("ManualSD", 2);
            s.start();
            Task[] ref = new Task[1];
            ref[0] = s.scheduleAtInterval((Task t) -> {
                if (!s.isCurrentThreadExecutor()) {
                    sleep(400);
                    s.shutdown();
                }
            }, 100, 100);
            ref[0].execute();
        });

        check("onFinally calling shutdown() while another executor waits for the task", () -> {
            Scheduler s = new Scheduler("FinallySD", 2);
            s.start();
            Task t = s.execute(() -> { });
            t.get();
            s.execute(() -> { sleep(300); t.getSkippingInterrupted(); });
            t.onFinally(() -> { sleep(100); s.shutdown(); });
        });

        check("Service.forceExecute() from inside its own execute() fails with a clear error", () -> {
            Throwable[] got = {null};
            CountDownLatch done = new CountDownLatch(1);
            boolean[] once = {false};
            Service<Object>[] ref = new Service[1];
            Service<Object> svc = new Service<Object>("SvcForce", 50) {
                @Override protected void startup() { }
                @Override protected void execute() {
                    if (once[0]) return;
                    once[0] = true;
                    try { ref[0].forceExecute(); } catch (Throwable e) { got[0] = e; }
                    done.countDown();
                }
            };
            ref[0] = svc;
            svc.start();
            svc.setExecutors(2);
            svc.forceExecuteAsync();
            if (!done.await(4, TimeUnit.SECONDS)) throw new IllegalStateException("hung");
            svc.shutdown();
            if (!(got[0] instanceof IllegalStateException)) throw new IllegalStateException("expected IllegalStateException, got " + got[0]);
        });

        System.out.println(fails == 0 ? "PASS" : fails + " scenario(s) failed");
        // halt: a hung scenario leaves threads that would keep the JVM alive
        Runtime.getRuntime().halt(fails == 0 ? 0 : 1);
    }

    interface Scenario { void run() throws Exception; }

    static void check(String name, Scenario sc) throws Exception {
        Throwable[] err = {null};
        Thread t = new Thread(() -> { try { sc.run(); } catch (Throwable e) { err[0] = e; } }, "scenario");
        t.setDaemon(true);
        t.start();
        t.join(5000);
        boolean ok = !t.isAlive() && err[0] == null;
        if (!ok) fails++;
        System.out.println((ok ? "OK   " : "FAIL ") + name + (t.isAlive() ? " (HUNG)" : err[0] != null ? " (" + err[0] + ")" : ""));
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
