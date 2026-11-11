/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package github.alexozk.scheduler;

/**
 * Empty implementation of {@link TaskListener}. Extend it and override only
 * the events you are interested in.
 *
 * <pre>{@code
 * scheduler.addTaskListener(new TaskListenerAdapter() {
 *     public void onTaskCompleted(Task task) {
 *         System.out.println(task + " took " + task.getExecutionTime() + " ms");
 *     }
 * });
 * }</pre>
 *
 * @author alexo
 */
public class TaskListenerAdapter implements TaskListener {

    /**
     * Creates a listener that ignores every event.
     */
    public TaskListenerAdapter() {
    }

    /**
     * Does nothing by default.
     *
     * @param task the task that is starting
     */
    @Override
    public void onTaskStarted(Task task) {

    }

    /**
     * Does nothing by default.
     *
     * @param task the task that finished an execution
     */
    @Override
    public void onTaskCompleted(Task task) {

    }

    /**
     * Does nothing by default.
     *
     * @param task the canceled task
     */
    @Override
    public void onTaskCanceled(Task task) {

    }

    /**
     * Does nothing by default.
     *
     * @param task the task that was added
     */
    @Override
    public void onTaskAdded(Task task) {

    }

}
