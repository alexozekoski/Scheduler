/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package github.alexozk.scheduler;

/**
 * Receives lifecycle events for every task of a {@link Scheduler}. Register it
 * with {@link Scheduler#addTaskListener(TaskListener)}.
 * <p>
 * Callbacks are invoked without holding the scheduler lock. An exception
 * thrown by a listener is printed and ignored, so it never breaks the
 * scheduler. {@link #onTaskStarted(Task)} and {@link #onTaskCompleted(Task)}
 * run on the thread executing the task, so they should be fast.
 * <p>
 * Extend {@link TaskListenerAdapter} to override only the events you need.
 *
 * @author alexo
 */
public interface TaskListener {

    /**
     * Called on the executing thread right before the task body runs. For
     * interval tasks it is called on every execution.
     *
     * @param task the task that is starting
     */
    public void onTaskStarted(Task task);

    /**
     * Called after each execution of a task, whether it succeeded or threw an
     * exception (check {@link Task#getError()}). For interval tasks it is
     * called on every execution.
     *
     * @param task the task that finished an execution
     */
    public void onTaskCompleted(Task task);

    /**
     * Called after a task is canceled, including tasks canceled by
     * {@link Scheduler#shutdown()} while still waiting in the queue.
     *
     * @param task the canceled task
     */
    public void onTaskCanceled(Task task);

    /**
     * Called after a task is added to the scheduler queue by
     * {@link Task#schedule()} or by one of the {@code execute}/{@code schedule}
     * methods.
     *
     * @param task the task that was added
     */
    public void onTaskAdded(Task task);
}
