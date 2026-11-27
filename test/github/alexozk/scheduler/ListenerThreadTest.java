package github.alexozk.scheduler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which thread runs each {@link TaskListener} event: onTaskAdded on the thread
 * that scheduled the task, onTaskStarted and onTaskCompleted on the executor
 * that runs it (the same thread for one run), and onTaskCanceled on the thread
 * that canceled it (or called shutdown()).
 */
public class ListenerThreadTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("ListenerThreads", 2);
        Map<String, Thread> threads = new ConcurrentHashMap<>();
        s.addTaskListener(new TaskListener() {
            @Override
            public void onTaskAdded(Task task) {
                threads.put("added:" + task.getName(), Thread.currentThread());
            }

            @Override
            public void onTaskStarted(Task task) {
                threads.put("started:" + task.getName(), Thread.currentThread());
            }

            @Override
            public void onTaskCompleted(Task task) {
                threads.put("completed:" + task.getName(), Thread.currentThread());
            }

            @Override
            public void onTaskCanceled(Task task) {
                threads.put("canceled:" + task.getName(), Thread.currentThread());
            }
        });
        s.start();

        Task[] holder = new Task[1];
        Thread adder = new Thread(() -> holder[0] = s.execute("work", () -> { }), "adder");
        adder.start();
        adder.join();
        holder[0].get(2000);
        Thread.sleep(50);

        Task waiting = s.schedule("waiting", () -> { }, 60_000);
        Thread canceller = new Thread(waiting::cancel, "canceller");
        canceller.start();
        canceller.join();

        s.schedule("pending", () -> { }, 60_000);
        Thread stopper = new Thread(s::shutdown, "stopper");
        stopper.start();
        stopper.join();

        Thread started = threads.get("started:work");
        check(threads.get("added:work") == adder, "onTaskAdded should run on the scheduling thread, ran on " + threads.get("added:work"));
        check(started != null && started.getName().startsWith("ListenerThreads"), "onTaskStarted should run on an executor, ran on " + started);
        check(threads.get("completed:work") == started, "onTaskCompleted should run on the same executor as onTaskStarted");
        check(threads.get("canceled:waiting") == canceller, "onTaskCanceled should run on the thread that called cancel(), ran on " + threads.get("canceled:waiting"));
        check(threads.get("canceled:pending") == stopper, "tasks canceled by shutdown() are reported on the thread that called it, ran on " + threads.get("canceled:pending"));
        System.out.println("added on " + threads.get("added:work").getName() + ", started/completed on " + started.getName()
                + ", canceled on " + threads.get("canceled:waiting").getName() + " and " + threads.get("canceled:pending").getName());
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
