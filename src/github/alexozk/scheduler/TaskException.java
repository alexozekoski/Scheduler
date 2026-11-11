/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Interface.java to edit this template
 */
package github.alexozk.scheduler;

/**
 * Error handler for a {@link Task}, registered with
 * {@link Task#onCatch(TaskException)}.
 * <p>
 * It is called once for every execution that ends with an exception, after the
 * task has finished and outside of any scheduler lock. Any {@link Throwable}
 * thrown by the task is delivered as an {@link Exception}: errors that are not
 * exceptions are wrapped in a
 * {@link java.util.concurrent.ExecutionException}. If no handler is
 * registered, the exception is printed to {@code System.err}.
 *
 * @author alexo
 */
@FunctionalInterface
public interface TaskException {

    /**
     * Handles the exception thrown by a task execution.
     *
     * @param exception the exception thrown by the task (never {@code null})
     */
    public void run(Exception exception);
}
