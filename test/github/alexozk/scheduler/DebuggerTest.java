package github.alexozk.scheduler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * {@link Debugger}: stack traces, thread lookups and snapshots, deadlock
 * detection with a real deadlock, and the JSON round trip of
 * {@link StackTracerCode}.
 */
public class DebuggerTest {

    public static void main(String[] args) throws Exception {
        StackTracerCode[] frames = Debugger.getStackTracer();
        boolean seesMain = false;
        for (StackTracerCode f : frames) {
            seesMain |= f.className.equals(DebuggerTest.class.getName()) && f.method.equals("main");
        }
        check(seesMain, "the current stack trace should contain DebuggerTest.main");
        check(Debugger.getStackTracer((Thread) null) == null, "getStackTracer(null thread) should return null");
        check(Debugger.getThreadById(Thread.currentThread().getId()) == Thread.currentThread(), "getThreadById() should find the current thread");
        check(Debugger.getThreadById(-42) == null, "getThreadById() of an unknown id should return null");
        System.out.println("OK   stack traces and thread lookup");

        ThreadInfo info = Debugger.getThreadInfo(Thread.currentThread(), true);
        check(info.getName().equals(Thread.currentThread().getName()) && "RUNNABLE".equals(info.getState()), "snapshot of the current thread: " + info.toJson());
        check(info.getStackTracer() != null && info.getStackTracer().length > 0, "a snapshot with stackTracer=true should include the stack");
        check(Debugger.getThreadInfo(Thread.currentThread(), false).getStackTracer() == null, "stackTracer=false should omit the stack");
        List<ThreadInfo> all = Debugger.getAllThreadsInfo(false);
        check(all.stream().anyMatch(t -> t.getId() == Thread.currentThread().getId()), "getAllThreadsInfo() should include the current thread");
        System.out.println("OK   thread snapshots (" + all.size() + " threads)");

        check(Debugger.getDeadLockInfo() == null, "there should be no deadlock yet");
        Object lockA = new Object();
        Object lockB = new Object();
        CountDownLatch bothLocked = new CountDownLatch(2);
        Thread t1 = deadlocker("deadlock-1", lockA, lockB, bothLocked);
        Thread t2 = deadlocker("deadlock-2", lockB, lockA, bothLocked);
        t1.start();
        t2.start();
        List<ThreadInfo> deadlocked = null;
        for (int i = 0; i < 100 && deadlocked == null; i++) {
            Thread.sleep(20);
            deadlocked = Debugger.getDeadLockInfo();
        }
        check(deadlocked != null, "getDeadLockInfo() should detect the deadlock");
        check(deadlocked.stream().anyMatch(t -> t.getName().equals("deadlock-1"))
                && deadlocked.stream().anyMatch(t -> t.getName().equals("deadlock-2")),
                "both deadlocked threads should be reported");
        check(deadlocked.get(0).getLockOwnerName() != null && deadlocked.get(0).getStackTracer() != null, "deadlock info should name the lock owner and include stacks");
        System.out.println("OK   deadlock detected between deadlock-1 and deadlock-2");

        StackTracerCode original = frames[0];
        JsonObject json = original.toJson();
        StackTracerCode copy = new StackTracerCode(json);
        check(copy.className.equals(original.className) && copy.method.equals(original.method)
                && copy.line == original.line && java.util.Objects.equals(copy.file, original.file),
                "StackTracerCode should survive a toJson() round trip: " + json);
        JsonArray array = new JsonArray();
        for (StackTracerCode f : frames) {
            array.add(f.toJson());
        }
        Debugger.printStackTrace(array);
        System.out.println("OK   StackTracerCode JSON round trip and printStackTrace(JsonArray)");
        System.out.println("PASS");
        // the two deadlocked threads are daemon threads, so the JVM can exit
    }

    private static Thread deadlocker(String name, Object first, Object second, CountDownLatch bothLocked) {
        Thread t = new Thread(() -> {
            synchronized (first) {
                bothLocked.countDown();
                try {
                    bothLocked.await();
                } catch (InterruptedException ex) {
                    return;
                }
                synchronized (second) {
                    System.out.println("unreachable");
                }
            }
        }, name);
        t.setDaemon(true);
        return t;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
