package github.alexozk.scheduler;

import com.google.gson.JsonObject;

/**
 * Scheduler totals: {@link Scheduler#getTotalTasksCompleted()},
 * {@link Scheduler#getTotalTaskExecutionTime()} and the matching
 * {@link Scheduler#toJson()} fields.
 */
public class SchedulerMetricsTest {

    public static void main(String[] args) throws Exception {
        Scheduler scheduler = new Scheduler("Metrics", 2);
        scheduler.start();

        Task first = scheduler.execute("first", () -> sleep(30));
        Task second = scheduler.execute("second", () -> sleep(30));
        first.get();
        second.get();

        long completed = scheduler.getTotalTasksCompleted();
        long executionTime = scheduler.getTotalTaskExecutionTime();
        JsonObject json = scheduler.toJson();
        System.out.println("completed=" + completed + " executionTime=" + executionTime + " ms");

        check(completed == 2, "expected 2 completed tasks, got " + completed);
        check(executionTime >= 40, "expected at least 40 ms of total execution time, got " + executionTime);
        check(json.get("total_tasks_completed").getAsLong() == completed, "JSON completed task count does not match the getter");
        check(json.get("total_task_execution_time").getAsLong() == executionTime, "JSON execution time does not match the getter");

        scheduler.shutdown();
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ex);
        }
    }
}
