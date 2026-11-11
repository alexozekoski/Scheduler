/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package github.alexozk.scheduler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * A snapshot of one JVM thread: state, CPU time, locks and optionally its
 * stack trace. Instances are created by {@link Debugger}, for example by
 * {@link Debugger#getAllThreadsInfo(boolean)} and
 * {@link Debugger#getDeadLockInfo()}.
 *
 * @author alexo
 */
public class ThreadInfo implements Comparable<ThreadInfo> {

    /**
     * Thread id.
     */
    protected long id;

    /**
     * Thread name.
     */
    protected String name;

    /**
     * Thread state, as the name of a {@link Thread.State}.
     */
    protected String state;

    /**
     * CPU time used by the thread, in nanoseconds.
     */
    protected long timeNs;

    /**
     * CPU time used by the thread, in milliseconds.
     */
    protected long timeMs;

    /**
     * Fraction (0 to 1) of the process CPU time used by this thread.
     */
    protected double percent;

    /**
     * Description of the lock the thread is blocked on or waiting for.
     */
    protected String lockName;

    /**
     * Name of the thread that owns {@link #lockName}.
     */
    protected String lockOwnerName;

    /**
     * Id of the thread that owns {@link #lockName}, or -1.
     */
    protected Long lockOwnerId;

    /**
     * Ownable synchronizers (such as locks) held by the thread.
     */
    protected String[] lockSynchronizers;

    /**
     * Stack trace of the thread, or {@code null} if it was not requested.
     */
    protected StackTracerCode[] stackTracer;

    /**
     * Creates an empty snapshot. Normally created by {@link Debugger}.
     */
    public ThreadInfo() {
    }

    /**
     * Orders snapshots by thread name.
     *
     * @param o the other snapshot
     * @return a negative number, zero or a positive number
     */
    @Override
    public int compareTo(ThreadInfo o) {
        int res = name.compareTo(o.name);
        if (res == 0) {
            res = id > o.id ? 1 : 0;
        }
        return res;
    }

    /**
     * Serializes the snapshot. Keys: {@code id}, {@code name}, {@code state},
     * {@code tim_ns}, {@code time_ms}, {@code percent}, {@code lock_name},
     * {@code lock_owner_name}, {@code lock_owner_id},
     * {@code lock_synchronizers} and {@code stack_tracer}.
     *
     * @return a new JSON object
     */
    public JsonObject toJson() {
        JsonObject data = new JsonObject();
        data.addProperty("id", id);
        data.addProperty("name", name);
        data.addProperty("state", state);
        data.addProperty("tim_ns", timeNs);
        data.addProperty("time_ms", timeMs);
        data.addProperty("percent", percent);
        data.addProperty("lock_name", lockName);
        data.addProperty("lock_owner_name", lockOwnerName);
        data.addProperty("lock_owner_id", lockOwnerId);
        JsonArray lockSynchronizers = null;
        if (this.lockSynchronizers != null) {
            lockSynchronizers = new JsonArray(this.lockSynchronizers.length);
            for (String value : this.lockSynchronizers) {
                lockSynchronizers.add(value);
            }
        }
        data.add("lock_synchronizers", lockSynchronizers);
        JsonArray stackTracer = null;
        if (this.stackTracer != null) {
            stackTracer = new JsonArray(this.stackTracer.length);
            for (StackTracerCode value : this.stackTracer) {
                stackTracer.add(value.toJson());
            }
        }
        data.add("stack_tracer", stackTracer);
        return data;
    }

    /**
     * {@return the thread id}
     */
    public long getId() {
        return id;
    }

    /**
     * {@return the thread name}
     */
    public String getName() {
        return name;
    }

    /**
     * {@return the thread state, as the name of a {@link Thread.State}}
     */
    public String getState() {
        return state;
    }

    /**
     * {@return CPU time used by the thread, in nanoseconds}
     */
    public long getTimeNs() {
        return timeNs;
    }

    /**
     * {@return CPU time used by the thread, in milliseconds}
     */
    public long getTimeMs() {
        return timeMs;
    }

    /**
     * {@return fraction (0 to 1) of the process CPU time used by this thread}
     */
    public double getPercent() {
        return percent;
    }

    /**
     * {@return the lock the thread is blocked on or waiting for, or
     * {@code null}}
     */
    public String getLockName() {
        return lockName;
    }

    /**
     * {@return the name of the thread that owns the lock, or {@code null}}
     */
    public String getLockOwnerName() {
        return lockOwnerName;
    }

    /**
     * {@return the id of the thread that owns the lock, or -1}
     */
    public Long getLockOwnerId() {
        return lockOwnerId;
    }

    /**
     * {@return the ownable synchronizers held by the thread}
     */
    public String[] getLockSynchronizers() {
        return lockSynchronizers;
    }

    /**
     * {@return the stack trace, or {@code null} if it was not requested}
     */
    public StackTracerCode[] getStackTracer() {
        return stackTracer;
    }

}
