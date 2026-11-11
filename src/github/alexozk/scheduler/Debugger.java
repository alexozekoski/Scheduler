/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package github.alexozk.scheduler;

import com.google.gson.JsonArray;
import com.sun.management.OperatingSystemMXBean;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;

import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Static helpers to inspect threads at runtime: print or capture stack traces,
 * look up threads by id, take {@link ThreadInfo} snapshots (state, CPU time,
 * locks) and detect deadlocks.
 * <p>
 * Useful together with {@link Scheduler#toJson()} to see what each executor
 * is doing.
 *
 * <pre>{@code
 * List<ThreadInfo> deadlocked = Debugger.getDeadLockInfo();
 * if (deadlocked != null) {
 *     deadlocked.forEach(info -> System.out.println(info.toJson()));
 * }
 * }</pre>
 *
 * @author alexo
 */
public class Debugger {

    /**
     * Creates a {@code Debugger}. All members are static; there is no need to
     * instantiate this class.
     */
    public Debugger() {
    }

    /**
     * Prints the stack trace of the current thread to {@code System.out}.
     */
    public static void printStackTrace() {
        printStackTrace(Thread.currentThread());
    }

    /**
     * Prints the stack trace of a thread to {@code System.out}.
     *
     * @param thread the thread to print
     */
    public static void printStackTrace(Thread thread) {
        printStackTrace(thread.getStackTrace());
    }

    /**
     * Prints a stack trace to {@code System.out}, one frame per line.
     *
     * @param stackTrace the frames to print
     */
    public static void printStackTrace(StackTraceElement[] stackTrace) {
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement element : stackTrace) {
            sb.append(element.toString());
            sb.append('\n');
        }
        System.out.println(sb.toString());
    }

    /**
     * Prints a stack trace stored as a JSON array of frames to {@code System.out}.
     * Each element must be an object accepted by
     * {@link StackTracerCode#StackTracerCode(com.google.gson.JsonObject)}.
     *
     * @param tracer the frames to print
     */
    public static void printStackTrace(JsonArray tracer) {
        List<StackTracerCode> list = new ArrayList(tracer.size());
        for (int i = 0; i < tracer.size(); i++) {
            list.add(new StackTracerCode(tracer.get(i).getAsJsonObject()));
        }
        printStackTrace(list);
    }

    /**
     * Prints a stack trace to {@code System.out}.
     *
     * @param tracer the frames to print
     */
    public static void printStackTrace(StackTracerCode[] tracer) {
        StackTraceElement[] stack = new StackTraceElement[tracer.length];
        for (int i = 0; i < tracer.length; i++) {
            stack[i] = tracer[i].getAsStackTracerElement();
        }
        printStackTrace(stack);
    }
    
    /**
     * Prints a stack trace to {@code System.out}.
     *
     * @param tracer the frames to print
     */
    public static void printStackTrace(List<StackTracerCode> tracer) {
        StackTraceElement[] stack = new StackTraceElement[tracer.size()];
        for (int i = 0; i < tracer.size(); i++) {
            stack[i] = tracer.get(i).getAsStackTracerElement();
        }
        printStackTrace(stack);
    }

    /**
     * Captures the stack trace of the current thread.
     *
     * @return the frames, top of the stack first
     */
    public static StackTracerCode[] getStackTracer() {
        return getStackTracer(Thread.currentThread());
    }

    /**
     * Captures the stack trace of a thread.
     *
     * @param thread the thread to inspect, may be {@code null}
     * @return the frames, top of the stack first, or {@code null} if
     * {@code thread} is {@code null}
     */
    public static StackTracerCode[] getStackTracer(Thread thread) {
        if (thread == null) {
            return null;
        }
        return getStackTracer(thread.getStackTrace());
    }

    /**
     * Converts the stack trace of an exception.
     *
     * @param ex the exception
     * @return the frames, top of the stack first
     */
    public static StackTracerCode[] getStackTracer(Exception ex) {
        return getStackTracer(ex.getStackTrace());
    }

    /**
     * Converts an array of stack trace elements.
     *
     * @param stackTrace the elements to convert
     * @return the converted frames, in the same order
     */
    public static StackTracerCode[] getStackTracer(StackTraceElement[] stackTrace) {
        StackTracerCode[] list = new StackTracerCode[stackTrace.length];
        for (int i = 0; i < list.length; i++) {
            list[i] = new StackTracerCode(stackTrace[i]);
        }
        return list;
    }

    /**
     * Captures the stack trace of the live thread with the given id.
     *
     * @param threadId the thread id
     * @return the frames, or {@code null} if no live thread has that id
     */
    public static StackTracerCode[] getStackTracer(long threadId) {
        return getStackTracer(getThreadById(threadId));
    }

    /**
     * Finds a live thread by id.
     *
     * @param threadId the thread id
     * @return the thread, or {@code null} if no live thread has that id
     */
    public static Thread getThreadById(long threadId) {
        Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
        for (Thread t : all.keySet()) {
            if (t.getId() == threadId) {
                return t;
            }
        }
        return null;
    }

    /**
     * Detects threads that are deadlocked waiting for object monitors or ownable
     * synchronizers.
     *
     * @return a snapshot (with stack trace) of each deadlocked thread, or
     * {@code null} if there is no deadlock
     */
    public static List<ThreadInfo> getDeadLockInfo() {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        long[] deadlockedThreads = bean.findDeadlockedThreads();
        if (deadlockedThreads != null && deadlockedThreads.length > 0) {
            List<ThreadInfo> infos = new ArrayList<>(deadlockedThreads.length);
            for (long id : deadlockedThreads) {
                infos.add(getThreadInfo(id, true));
            }
            return infos;
        }
        return null;
    }

    /**
     * Takes a snapshot of a thread.
     *
     * @param thread the thread to inspect
     * @param stackTracer whether to include the stack trace
     * @return the snapshot
     */
    public static ThreadInfo getThreadInfo(Thread thread, boolean stackTracer) {
        return getThreadInfo(thread.getId(), stackTracer);
    }

    /**
     * Takes a snapshot of the thread with the given id. If the thread is no longer
     * alive, only {@link ThreadInfo#getId()} is filled.
     *
     * @param threadId the thread id
     * @param stackTracer whether to include the stack trace
     * @return the snapshot
     */
    public static ThreadInfo getThreadInfo(long threadId, boolean stackTracer) {
        ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
        java.lang.management.ThreadInfo info = threadMXBean.getThreadInfo(threadId);
        OperatingSystemMXBean osBean = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
        long processCpuTime = osBean.getProcessCpuTime();
        ThreadInfo of = new ThreadInfo();
        of.id = threadId;
        if (info != null) {
            long cpuTime = threadMXBean.getThreadCpuTime(info.getThreadId());
            of.id = info.getThreadId();
            of.name = info.getThreadName();
            of.state = info.getThreadState().toString();
            of.timeNs = cpuTime;
            of.timeMs = cpuTime / 1000000;
            of.percent = cpuTime == 0 || processCpuTime == 0 ? 0 : cpuTime / (double) processCpuTime;
            of.lockName = info.getLockName();
            of.lockOwnerName = info.getLockOwnerName();
            of.lockOwnerId = info.getLockOwnerId();
            LockInfo[] locksInf = info.getLockedSynchronizers();
            String[] locks;
            if (locksInf != null) {
                locks = new String[locksInf.length];
                for (int i = 0; i < locksInf.length; i++) {
                    locks[i] = locksInf[i].toString();
                }
            } else {
                locks = new String[0];
            }
            of.lockSynchronizers = locks;
            if (stackTracer) {
                of.stackTracer = getStackTracer(threadId);
            }
        }

        return of;
    }

    /**
     * Takes a snapshot of every live thread in the JVM.
     *
     * @param stackTracer whether to include the stack trace of each thread
     * @return the snapshots, sorted by thread name
     */
    public static List<ThreadInfo> getAllThreadsInfo(boolean stackTracer) {

        ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
        OperatingSystemMXBean osBean = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
        long processCpuTime = osBean.getProcessCpuTime();
        Map<Thread, StackTraceElement[]> thres = Thread.getAllStackTraces();
        List<ThreadInfo> list = new ArrayList(thres.keySet().size());
        for (Thread t : thres.keySet()) {
            ThreadInfo of = new ThreadInfo();
            long cpuTime = threadMXBean.getThreadCpuTime(t.getId());
            of.id = t.getId();
            of.name = t.getName();

            of.timeNs = cpuTime;
            of.timeMs = cpuTime / 1000000;
            of.percent = cpuTime == 0 || processCpuTime == 0 ? 0 : cpuTime / (double) processCpuTime;
            of.state = t.getState().toString();
            java.lang.management.ThreadInfo info = threadMXBean.getThreadInfo(t.getId());
            if (info != null) {
                of.lockName = info.getLockName();
                of.lockOwnerName = info.getLockOwnerName();
                of.lockOwnerId = info.getLockOwnerId();
                LockInfo[] locksInf = info.getLockedSynchronizers();
                String[] locks;
                if (locksInf != null) {
                    locks = new String[locksInf.length];
                    for (int i = 0; i < locksInf.length; i++) {
                        locks[i] = locksInf[i].toString();
                    }
                } else {
                    locks = new String[0];
                }
                of.lockSynchronizers = locks;
                if (stackTracer) {
                    of.stackTracer = getStackTracer(of.getId());
                }
            }

            list.add(of);
        }
        Collections.sort(list);
        return list;
    }
}
