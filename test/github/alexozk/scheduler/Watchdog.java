package github.alexozk.scheduler;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;

/**
 * Deadlock watchdog for the hunting tests: a daemon thread that asks the JVM
 * every 100 ms whether threads are deadlocked on monitors or locks. When it
 * finds some, it records a dump of those threads (with the locks they hold
 * and wait for), and {@link #check(String)} fails with that dump.
 */
final class Watchdog implements AutoCloseable {

    private final ThreadMXBean mx = ManagementFactory.getThreadMXBean();
    private final Thread thread;
    private volatile boolean running = true;
    private volatile String deadlock;

    Watchdog() {
        thread = new Thread(this::loop, "deadlock-watchdog");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        while (running && deadlock == null) {
            long[] ids = mx.findDeadlockedThreads();
            if (ids != null && ids.length > 0) {
                StringBuilder sb = new StringBuilder("DEADLOCK between " + ids.length + " threads:\n");
                for (ThreadInfo info : mx.getThreadInfo(ids, true, true)) {
                    if (info == null) {
                        continue;
                    }
                    sb.append("  \"").append(info.getThreadName()).append("\" waits for ").append(info.getLockName())
                            .append(" held by \"").append(info.getLockOwnerName()).append("\"\n");
                    StackTraceElement[] stack = info.getStackTrace();
                    for (int i = 0; i < Math.min(8, stack.length); i++) {
                        sb.append("      at ").append(stack[i]).append('\n');
                    }
                }
                deadlock = sb.toString();
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException ex) {
                return;
            }
        }
    }

    /**
     * Fails if a deadlock was seen.
     *
     * @param where what was running, for the message
     */
    void check(String where) {
        if (deadlock != null) {
            System.out.println(deadlock);
            throw new AssertionError(where + ": " + deadlock);
        }
    }

    /**
     * Waits for a thread to end; fails if it does not end in time (a hang that
     * is not a lock cycle, such as a wait that is never notified) or if a
     * deadlock was seen.
     *
     * @param t the thread
     * @param millis how long to wait
     * @param where what the thread was doing, for the message
     * @throws InterruptedException if interrupted
     */
    void join(Thread t, long millis, String where) throws InterruptedException {
        t.join(millis);
        check(where);
        if (t.isAlive()) {
            StringBuilder sb = new StringBuilder(where + ": thread \"" + t.getName() + "\" still running after " + millis + " ms (hang)\n");
            for (StackTraceElement e : t.getStackTrace()) {
                sb.append("      at ").append(e).append('\n');
            }
            throw new AssertionError(sb.toString());
        }
    }

    @Override
    public void close() {
        running = false;
        thread.interrupt();
    }
}
