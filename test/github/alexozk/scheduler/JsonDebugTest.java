package github.alexozk.scheduler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Debugging output: {@link Scheduler#toJson()} (queue, executors, flags and
 * the completed-task log kept by {@link Scheduler#setLogSize(int)}),
 * {@link Scheduler#toJsonThreadInfo()}, {@link Task#toJson()},
 * {@link Scheduler#getTasks()} and {@link Scheduler#getCopyTasks()}.
 */
public class JsonDebugTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Json", 2, 3);
        s.start();
        for (int i = 1; i <= 5; i++) {
            s.execute("done-" + i, () -> { }).get(2000);
        }
        Task waiting = s.schedule("waiting", () -> { }, 60_000);
        Task waiting2 = s.schedule("waiting-2", () -> { }, 60_000);
        Task waiting3 = s.schedule("waiting-3", () -> { }, 60_000);
        Thread.sleep(50);

        JsonObject json = s.toJson();
        check(json.get("name").getAsString().equals("Json"), "name");
        check(json.get("id").getAsLong() == s.getId(), "id");
        check(!json.get("is_daemon").getAsBoolean(), "is_daemon");
        check(json.get("total_tasks_completed").getAsLong() == 5, "total_tasks_completed should be 5");

        JsonArray log = json.getAsJsonArray("tasks_completed");
        check(log.size() == 3, "setLogSize(3) should keep 3 completed tasks, kept " + log.size());
        String lastNames = log.get(0).getAsJsonObject().get("name").getAsString() + ","
                + log.get(1).getAsJsonObject().get("name").getAsString() + ","
                + log.get(2).getAsJsonObject().get("name").getAsString();
        check(lastNames.equals("done-3,done-4,done-5"), "the log should keep the most recent tasks: " + lastNames);
        System.out.println("OK   completed-task log keeps the last " + log.size() + ": " + lastNames);

        JsonArray executors = json.getAsJsonArray("executors");
        check(executors.size() == 2, "toJson() should list 2 executors, listed " + executors.size());
        int held = 0;
        for (int i = 0; i < executors.size(); i++) {
            JsonObject ex = executors.get(i).getAsJsonObject();
            check(ex.has("name") && ex.has("is_alive") && ex.has("stack_tracer"), "executor entry is missing fields: " + ex.keySet());
            if (ex.get("task").isJsonObject()) {
                held++;
            }
        }
        int queued = json.getAsJsonArray("tasks").size();
        check(held + queued == 3, "the 3 waiting tasks should be held by executors or queued: held=" + held + " queued=" + queued);
        System.out.println("OK   executors and queue in toJson() (held=" + held + ", queued=" + queued + ")");

        JsonArray threads = s.toJsonThreadInfo();
        check(threads.size() == 2, "toJsonThreadInfo() should describe 2 threads");
        check(threads.get(0).getAsJsonObject().has("status") && threads.get(0).getAsJsonObject().has("cpu"), "thread info fields");
        System.out.println("OK   toJsonThreadInfo()");

        JsonObject task = waiting.toJson();
        for (String key : new String[]{"id", "name", "interval", "in_excution", "start", "delay", "executions", "completed", "execution_time"}) {
            check(task.has(key), "Task.toJson() is missing \"" + key + "\"");
        }
        check(task.get("delay").getAsLong() == 60_000 && !task.get("completed").getAsBoolean(), "Task.toJson() values");
        System.out.println("OK   Task.toJson()");

        JsonArray parsed = JsonParser.parseString(s.getTasks()).getAsJsonArray();
        check(parsed.size() == 3 && s.getCopyTasks().size() == 3 && s.getTasksSize() == 3,
                "getTasks()/getCopyTasks()/getTasksSize() should all report 3 tasks");
        check(s.getCopyTasks().contains(waiting2) && s.getCopyTasks().contains(waiting3), "getCopyTasks() should contain the waiting tasks");
        System.out.println("OK   getTasks() is valid JSON with every task");

        s.setLogSize(1);
        check(s.toJson().getAsJsonArray("tasks_completed").size() == 1, "shrinking the log should drop older entries");
        s.setLogSize(0);
        check(!s.toJson().has("tasks_completed"), "logSize 0 should remove tasks_completed from toJson()");
        System.out.println("OK   setLogSize() trims and disables the log");

        s.shutdown();
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
