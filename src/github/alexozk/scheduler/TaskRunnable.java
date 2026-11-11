/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Interface.java to edit this template
 */
package github.alexozk.scheduler;

/**
 * The body of a {@link Task} that receives the task being executed.
 * <p>
 * Use it instead of a plain {@link Runnable} when the code needs to inspect or
 * control its own task while running, for example to cancel an interval task
 * from inside it, change its interval or read how many times it has run:
 *
 * <pre>{@code
 * scheduler.scheduleAtInterval((Task task) -> {
 *     if (task.getExecutions() >= 10) {
 *         task.cancel(); // the current run finishes, no more runs
 *     }
 * }, 1000);
 * }</pre>
 *
 * @author alexo
 */
@FunctionalInterface
public interface TaskRunnable {

    /**
     * Runs the task body.
     *
     * @param task the task being executed
     */
    public void run(Task task);
}
