/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Interface.java to edit this template
 */
package github.alexozk.service;

/**
 * Receives events from a {@link Service}. Register it with
 * {@link Service#addEventListener(ServiceListener)}.
 * <p>
 * The callbacks run on the service executor thread, synchronously with the
 * service loop, so they should be fast. Extend {@link ServiceListenerAdapter}
 * to override only the events you need.
 *
 * @author alexo
 * @param <T> the type of value published by the service
 */
public interface ServiceListener<T> {

    /**
     * Called before every run of {@link Service#execute()}.
     */
    public void beforeExecute();

    /**
     * Called after every run of {@link Service#execute()} that completes
     * normally. It is not called when {@code execute()} throws.
     */
    public void afterExecute();

    /**
     * Called when the service publishes a value through
     * {@link Service#executeValue(Object)}.
     *
     * @param value the published value
     */
    public void executeValue(T value);
}
