package github.alexozk.scheduler;

import github.alexozk.service.Service;
import java.io.File;
import java.util.concurrent.TimeUnit;

/**
 * Daemon executor threads: {@link Scheduler#setDaemon(boolean)}, the daemon
 * constructors, {@link Service}, resizing and virtual threads, plus two child
 * JVMs that check the real effect: a daemon scheduler lets the JVM exit, a
 * non-daemon one keeps it alive.
 */
public class DaemonTest {

    public static void main(String[] args) throws Exception {
        defaultIsNotDaemonEvenFromDaemonThread();
        setDaemonBeforeStart();
        constructorDaemon();
        setDaemonAfterStartThrows();
        resizeKeepsDaemon();
        serviceDaemon();
        virtualIsAlwaysDaemon();
        jvmExitsWithDaemonScheduler();
        jvmStaysAliveWithNonDaemonScheduler();
        System.out.println("PASS");
    }

    static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    static void allExecutors(Scheduler s, boolean daemon) {
        for (Thread t : s.getExecutors()) {
            check(t.isDaemon() == daemon, "executor " + t.getName() + " daemon=" + t.isDaemon() + ", expected " + daemon);
        }
    }

    // executors used to inherit the daemon flag of the thread that called start()
    static void defaultIsNotDaemonEvenFromDaemonThread() throws Exception {
        Scheduler s = new Scheduler("default", 2);
        Thread starter = new Thread(s::start);
        starter.setDaemon(true);
        starter.start();
        starter.join();
        check(!s.isDaemon(), "a scheduler should be non-daemon by default");
        allExecutors(s, false);
        check(!s.toJson().get("is_daemon").getAsBoolean(), "toJson() is_daemon should be false");
        s.shutdown();
        System.out.println("OK   default is non-daemon, even when started from a daemon thread");
    }

    static void setDaemonBeforeStart() throws Exception {
        Scheduler s = new Scheduler("daemon", 3);
        s.setDaemon(true);
        s.start();
        check(s.isDaemon(), "isDaemon() should be true");
        allExecutors(s, true);
        check(s.toJson().get("is_daemon").getAsBoolean(), "toJson() is_daemon should be true");
        check(s.schedule(() -> "ok", 10).equals("ok"), "a task should run on daemon executors");
        s.shutdown();
        System.out.println("OK   setDaemon(true) before start()");
    }

    static void constructorDaemon() throws Exception {
        Scheduler s = new Scheduler("ctor", 2, 0, false, true);
        s.start();
        check(s.isDaemon(), "constructor (name, executors, logsSize, virtual, daemon) should create daemon threads");
        allExecutors(s, true);
        s.shutdown();

        Scheduler s2 = new Scheduler("ctor-nolog", 3, false, true);
        s2.start();
        check(s2.isDaemon(), "constructor (name, executors, virtual, daemon) should create daemon threads");
        check(s2.getLogSize() == 0, "logSize should be 0");
        check(s2.getExecutors().length == 3, "should have 3 executors");
        allExecutors(s2, true);
        s2.shutdown();

        Scheduler s3 = new Scheduler("ctor-single", false, true);
        s3.start();
        check(s3.isDaemon(), "constructor (name, virtual, daemon) should create daemon threads");
        check(s3.getExecutors().length == 1, "should have 1 executor");
        check(s3.getName().equals("ctor-single"), "the name should be kept");
        allExecutors(s3, true);
        s3.shutdown();
        System.out.println("OK   daemon constructors");
    }

    static void setDaemonAfterStartThrows() {
        Scheduler s = new Scheduler("late");
        s.start();
        try {
            s.setDaemon(true);
            throw new AssertionError("setDaemon() after start() should throw IllegalStateException");
        } catch (IllegalStateException expected) {
            // expected
        }
        allExecutors(s, false);
        s.shutdown();
        System.out.println("OK   setDaemon() after start() is rejected");
    }

    static void resizeKeepsDaemon() {
        Scheduler s = new Scheduler("resize", 1);
        s.setDaemon(true);
        s.start();
        s.setExecutors(4);
        check(s.getExecutors().length == 4, "should have 4 executors");
        allExecutors(s, true);
        s.shutdown();
        System.out.println("OK   executors added by setExecutors() are daemon too");
    }

    static void serviceDaemon() {
        Service<Void> service = new Service<Void>("svc", 1000, false, true) {
            @Override
            protected void execute() {
            }

            @Override
            protected void startup() {
            }
        };
        service.start();
        check(service.isDaemon(), "the service should be daemon");
        allExecutors(service, true);
        service.shutdown();
        System.out.println("OK   daemon Service");
    }

    static void virtualIsAlwaysDaemon() {
        if (Runtime.version().feature() < 21) {
            System.out.println("OK   virtual threads skipped (Java " + Runtime.version().feature() + ")");
            return;
        }
        Scheduler s = new Scheduler(true);
        s.start();
        check(s.isVirtualThread(), "should use virtual threads");
        check(s.isDaemon(), "a virtual-thread scheduler should report daemon");
        allExecutors(s, true);
        s.shutdown();
        System.out.println("OK   virtual threads are always daemon");
    }

    /**
     * Child JVM: starts a scheduler with pending work and returns from main
     * without calling shutdown().
     */
    public static class Child {

        public static void main(String[] args) {
            boolean daemon = Boolean.parseBoolean(args[0]);
            Scheduler s = new Scheduler("child", 2);
            s.setDaemon(daemon);
            s.start();
            s.scheduleAtInterval(() -> {
            }, 50);
            s.schedule(() -> {
            }, 60_000);
        }
    }

    static Process runChild(boolean daemon) throws Exception {
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        return new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), Child.class.getName(), String.valueOf(daemon))
                .inheritIO().start();
    }

    static void jvmExitsWithDaemonScheduler() throws Exception {
        Process p = runChild(true);
        boolean exited = p.waitFor(15, TimeUnit.SECONDS);
        if (!exited) {
            p.destroyForcibly();
        }
        check(exited, "the JVM did not exit with a daemon scheduler still running");
        check(p.exitValue() == 0, "the child JVM exited with code " + p.exitValue());
        System.out.println("OK   the JVM exits while a daemon scheduler is running");
    }

    static void jvmStaysAliveWithNonDaemonScheduler() throws Exception {
        Process p = runChild(false);
        boolean exited = p.waitFor(2, TimeUnit.SECONDS);
        p.destroyForcibly();
        p.waitFor();
        check(!exited, "the JVM exited even though a non-daemon scheduler was running");
        System.out.println("OK   a non-daemon scheduler keeps the JVM alive");
    }
}
