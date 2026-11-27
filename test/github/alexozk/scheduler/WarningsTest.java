package github.alexozk.scheduler;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * {@link Scheduler#SHOW_WARNINGS}: waiting for a task from an executor of a
 * multi-executor scheduler prints a warning to {@code System.err}, and nothing
 * is printed when the switch is off.
 */
public class WarningsTest {

    public static void main(String[] args) throws Exception {
        String on = waitFromExecutor(true);
        String off = waitFromExecutor(false);
        System.out.println("warning printed with SHOW_WARNINGS=true: " + on.trim());
        check(on.contains("executor thread is being used to wait for a task result"), "a warning should be printed, got: " + on);
        check(off.isEmpty(), "nothing should be printed with SHOW_WARNINGS=false, got: " + off);
        System.out.println("PASS");
    }

    /**
     * Waits for a task from inside another task on a 2-executor scheduler and
     * returns what was printed to System.err.
     */
    private static String waitFromExecutor(boolean showWarnings) throws Exception {
        Scheduler.SHOW_WARNINGS = showWarnings;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream err = System.err;
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            Scheduler s = new Scheduler("Warnings", 2);
            s.start();
            Task target = s.schedule(() -> { }, 100);
            s.execute(() -> {
                try {
                    target.get();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }).get(3000);
            s.shutdown();
        } finally {
            System.setErr(err);
            Scheduler.SHOW_WARNINGS = true;
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
