package github.alexozk.scheduler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * {@link TaskListener} events: added, started, completed and canceled, with
 * two listeners at once, a listener that throws, and the cancellations caused
 * by {@link Scheduler#shutdown()}.
 */
public class TaskListenerTest {

    public static void main(String[] args) throws Exception {
        List<String> added = new CopyOnWriteArrayList<>();
        List<String> started = new CopyOnWriteArrayList<>();
        List<String> completed = new CopyOnWriteArrayList<>();
        List<String> canceled = new CopyOnWriteArrayList<>();
        List<String> addedByAdapter = new CopyOnWriteArrayList<>();

        Scheduler scheduler = new Scheduler("Listeners");
        scheduler.addTaskListener(new TaskListener() {
            @Override
            public void onTaskStarted(Task task) {
                started.add(task.getName());
            }

            @Override
            public void onTaskCompleted(Task task) {
                completed.add(task.getName());
            }

            @Override
            public void onTaskCanceled(Task task) {
                canceled.add(task.getName());
            }

            @Override
            public void onTaskAdded(Task task) {
                added.add(task.getName());
            }
        });
        scheduler.addTaskListener(new TaskListenerAdapter() {
            @Override
            public void onTaskAdded(Task task) {
                addedByAdapter.add(task.getName());
            }
        });
        TaskListener broken = new TaskListenerAdapter() {
            @Override
            public void onTaskStarted(Task task) {
                throw new RuntimeException("broken listener (intentional)");
            }
        };
        scheduler.addTaskListener(broken);
        scheduler.start();

        scheduler.scheduleAtInterval("I1", () -> { }, 100);
        Task c1 = scheduler.schedule("c1", () -> {
            System.out.println("c1 should never run");
        }, 500);
        scheduler.schedule("a1", () -> {
            c1.cancel();
        }, 200);

        Thread.sleep(800);
        System.out.println("added=" + added + "\nstarted=" + started + "\ncompleted=" + completed + "\ncanceled=" + canceled);

        check(added.containsAll(List.of("I1", "c1", "a1")), "onTaskAdded should fire for I1, c1 and a1: " + added);
        check(addedByAdapter.containsAll(List.of("I1", "c1", "a1")), "the second listener should also get every onTaskAdded: " + addedByAdapter);
        check(count(started, "I1") >= 4, "the interval task should start several times: " + count(started, "I1"));
        check(count(started, "a1") == 1 && count(completed, "a1") == 1, "a1 should start and complete once");
        check(!started.contains("c1"), "c1 was canceled and must never start");
        check(canceled.contains("c1"), "onTaskCanceled should fire for c1");
        check(count(completed, "I1") >= count(started, "I1") - 1, "every start of I1 should be followed by a completion");

        check(scheduler.removeTaskListener(broken), "removeTaskListener should return true for a registered listener");
        scheduler.shutdown();
        check(canceled.contains("I1"), "shutdown() should cancel the waiting interval task and fire onTaskCanceled");
        System.out.println("PASS");
    }

    private static int count(List<String> list, String name) {
        int n = 0;
        for (String s : list) {
            if (name.equals(s)) {
                n++;
            }
        }
        return n;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
