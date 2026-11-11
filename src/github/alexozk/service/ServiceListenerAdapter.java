/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package github.alexozk.service;

/**
 * Empty implementation of {@link ServiceListener}. Extend it and override only
 * the events you are interested in.
 *
 * @author alexo
 * @param <T> the type of value published by the service
 */
public class ServiceListenerAdapter<T> implements ServiceListener<T> {

    /**
     * Creates a listener that ignores every event.
     */
    public ServiceListenerAdapter() {
    }

    /**
     * Does nothing by default.
     */
    @Override
    public void beforeExecute() {

    }

    /**
     * Does nothing by default.
     */
    @Override
    public void afterExecute() {

    }

    /**
     * Does nothing by default.
     *
     * @param value the published value
     */
    @Override
    public void executeValue(T value) {

    }

}
