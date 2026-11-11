package github.alexozk.scheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The state of a {@link Task} through its life: unscheduled, waiting, running
 * and completed; what {@code cancel()} returns in each state; turning an
 * interval task into a one-shot task; identity and {@code toString()}.
 */
public class TaskStateTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("State", 2);
        s.start();

        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Task> self = new AtomicReference<>();
        AtomicBoolean insideFlag = new AtomicBoolean();
        Task task = s.createUnscheduledTask("work", (Task t) -> {
            self.set(t);
            insideFlag.set(t.isExecutingInCurrentThread());
            running.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }, 300, 0, 7);

        check(!task.isScheduled() && !task.isCompleted() && !task.isCanceled(), "a new task is unscheduled");
        check(task.getExecutions() == 0 && task.getExecutionTime() == -1 && task.getError() == null, "a new task has no runs");
        check(!task.cancel(), "cancel() on an unscheduled task should return false");
        check(task.getPriority() == 7 && "work".equals(task.getName()) && !task.isInterval(), "name, priority and one-shot flag");
        System.out.println("OK   unscheduled state");

        task.schedule();
        long remaining = task.getDelaySystemTime();
        check(task.isScheduled() && !task.isInExcution(), "a scheduled task is waiting");
        check(remaining > 0 && remaining <= 300, "getDelaySystemTime() should be at most 300 ms and still positive right after schedule(), was " + remaining);
        System.out.println("OK   waiting state (next run in " + remaining + " ms)");

        running.await();
        check(task.isInExcution(), "isInExcution() should be true while running");
        check(insideFlag.get(), "isExecutingInCurrentThread() should be true inside the body");
        check(!task.isExecutingInCurrentThread(), "isExecutingInCurrentThread() should be false on another thread");
        check(self.get() == task, "a TaskRunnable should receive its own Task");
        check(!task.cancel(), "a running one-shot task cannot be canceled");
        Thread.sleep(100);
        release.countDown();
        task.get(2000);
        check(task.isCompleted() && !task.isScheduled() && !task.isInExcution(), "after the run the task is completed");
        check(task.getExecutions() == 1, "getExecutions() should be 1");
        check(task.getExecutionTime() >= 90, "getExecutionTime() should be ~100 ms, was " + task.getExecutionTime());
        check(!task.cancel(), "cancel() on a completed task should return false");
        System.out.println("OK   running and completed states (" + task.getExecutionTime() + " ms run)");

        Task waiting = s.schedule(() -> { }, 10_000);
        check(waiting.cancel(), "cancel() on a waiting task should return true");
        check(!waiting.cancel(), "a second cancel() should return false");
        check(waiting.isCanceled() && !waiting.isScheduled(), "a canceled task is not scheduled");
        System.out.println("OK   cancel() results");

        Task repeating = s.scheduleAtInterval(() -> { }, 0, 100);
        Thread.sleep(250);
        check(repeating.isInterval() && !repeating.isCompleted(), "an interval task never completes on its own");
        long startBefore = repeating.getStart();
        repeating.setInterval(0);
        Thread.sleep(300);
        long executions = repeating.getExecutions();
        Thread.sleep(300);
        check(!repeating.isInterval() && repeating.isCompleted(), "setInterval(0) should turn it into a one-shot task that completes");
        check(repeating.getExecutions() == executions, "after setInterval(0) the task should stop repeating");
        check(repeating.getStart() >= startBefore, "getStart() should move forward with each interval run");
        System.out.println("OK   setInterval(0) turns an interval task into a one-shot task");

        Task unnamed = s.createUnscheduledTask(() -> { }, 0, 0, 3);
        Task next = s.createUnscheduledTask(() -> { });
        check(next.getId() == unnamed.getId() + 1, "task ids should be incremental");
        check(unnamed.toString().equals("#" + unnamed.getId() + ":{3}"), "toString() of an unnamed task: " + unnamed);
        check(task.toString().equals("work:{7}"), "toString() of a named task: " + task);
        unnamed.setName("renamed");
        check("renamed".equals(unnamed.getName()), "setName() should rename the task");
        System.out.println("OK   ids, names and toString()");

        s.shutdown();
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
