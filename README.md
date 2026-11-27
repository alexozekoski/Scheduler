# Scheduler

A small, dependency-light task scheduler for Java. Run tasks immediately, after a delay or at a fixed interval, on one or more executor threads (platform or virtual), with priorities, listeners, error callbacks and JSON debugging.

**Documentation:** [alexozekoski.github.io/Scheduler](https://alexozekoski.github.io/Scheduler/)

```java
Scheduler scheduler = new Scheduler("Worker");
scheduler.start();

scheduler.execute(() -> System.out.println("now"));
scheduler.schedule(() -> System.out.println("in 2 seconds"), 2000);
scheduler.scheduleAtInterval(() -> System.out.println("every second"), 1000);

String value = scheduler.execute(() -> "result"); // blocks until the result is ready

scheduler.shutdown();
```

## Contents

- [Features](#features)
- [Requirements](#requirements)
- [Installation](#installation)
- [Core concepts](#core-concepts)
- [Creating a scheduler](#creating-a-scheduler)
- [Running tasks](#running-tasks)
- [Working with tasks](#working-with-tasks)
- [Executors and threads](#executors-and-threads)
- [Lifecycle](#lifecycle)
- [Listeners](#listeners)
- [Error handling](#error-handling)
- [Services](#services)
- [Debugging and monitoring](#debugging-and-monitoring)
- [Performance](#performance)
- [Thread safety and pitfalls](#thread-safety-and-pitfalls)
- [API overview](#api-overview)
- [Building, Javadoc and tests](#building-javadoc-and-tests)

## Features

- One-shot, delayed and repeating (interval) tasks, with fixed delay or fixed rate
- Monotonic clock: changing the system clock does not affect delays or intervals
- Scales to hundreds of thousands of pending tasks: adding and canceling cost O(log n), good for global timeouts
- `Runnable`, `Callable` (blocking, returns the result) and `TaskRunnable` (receives its own `Task`)
- Priorities that weight overdue tasks
- Single executor (strict order) or several executors in parallel, resizable at runtime
- Optional virtual threads (Java 21+) and daemon threads
- Wait for tasks with `get()`, with or without a timeout
- Cancel, reschedule and change delay/interval at any time, even from inside the task
- `onCatch` / `onFinally` callbacks per task, `onError` hook per scheduler
- Task listeners (added, started, completed, canceled)
- Graceful shutdown, shutdown callback and automatic shutdown when idle
- `Service` base class for recurring background jobs
- JSON snapshots of the scheduler, tasks and threads (Gson), plus a thread/deadlock `Debugger`

## Requirements

- Java 17 or later
- Virtual threads require Java 21 or later (on older versions the scheduler falls back to platform threads)
- [Gson](https://github.com/google/gson) 2.8.6 (included in `lib/`), used by the JSON debugging methods

## Installation

Build the project (NetBeans *Clean and Build*, or `ant jar`) and add both jars to your classpath:

```
dist/Scheduler.jar
dist/lib/gson-2.8.6.jar
```

Packages:

| Package | Contents |
| --- | --- |
| `github.alexozk.scheduler` | `Scheduler`, `Task`, listeners, `Debugger` |
| `github.alexozk.service` | `Service`, `ServiceListener` |

## Core concepts

**Scheduler.** Owns a queue of tasks and a set of *executor* threads. Tasks can be scheduled before `start()`; they wait until the executors start.

**Executors.** Each executor holds at most one task at a time: it sleeps until the task is due, runs it and asks for the next one. With one executor (the default) tasks run strictly one at a time; with more they run in parallel.

**Task.** A body plus its timing (`delay`, optional `interval`), `priority`, state and result. Every `execute`, `schedule` and `scheduleAtInterval` call returns the `Task` (except the `Callable` variants, which return the result).

**Timing.** The delay is counted from the moment the task is scheduled. By default (fixed delay) an interval task runs again `interval` milliseconds after the *actual start* of each run, so small start delays add up over time. With fixed rate, runs stay on the grid `delay + k * interval` instead (see [fixed rate](#fixed-rate)). All timing uses a monotonic clock based on `System.nanoTime()`: adjusting the system clock (NTP, manual changes) never makes tasks run early or late.

**Order and priority.** Tasks that are due always run before tasks that are not. Among due tasks, the most overdue runs first, with its lateness multiplied by `1 + ln(1 + priority)`. On a tie the higher priority wins. The default priority is 0; negative values count as 0 for the weight.

## Creating a scheduler

```java
new Scheduler();                               // default name, 1 executor
new Scheduler("Worker");                       // named
new Scheduler("Worker", 4);                    // 4 executors
new Scheduler("Worker", 4, 20);                // keep the last 20 completed tasks for toJson()
new Scheduler("Worker", true);                 // virtual thread (Java 21+)
new Scheduler("Worker", false, true);          // name, virtualThread, daemon
new Scheduler("Worker", 4, false, true);       // name, executors, virtualThread, daemon
new Scheduler("Worker", 4, 0, false, true);    // name, executors, logSize, virtualThread, daemon
```

| Parameter | Default | Meaning |
| --- | --- | --- |
| `name` | `Scheduler@hash` | Scheduler name; also names the executor threads (`name` or `name#[i]`) |
| `executors` | `1` | Number of executor threads (at least 1) |
| `logsSize` | `0` | How many completed tasks to keep in `toJson()` |
| `virtualThread` | `false` | Use virtual threads (Java 21+ and `Scheduler.ALLOW_VIRTUAL_THREADS`) |
| `daemon` | `false` | Daemon executor threads (see [Daemon threads](#daemon-threads)) |

## Running tasks

### Run now

```java
Task task = scheduler.execute(() -> System.out.println("as soon as possible"));

scheduler.execute("named-task", () -> work());       // with a name
scheduler.execute(() -> urgentWork(), 10);           // with a priority
```

### Run once after a delay

```java
scheduler.schedule(() -> work(), 2000);                       // milliseconds
scheduler.schedule(() -> work(), 5, TimeUnit.SECONDS);        // TimeUnit
scheduler.schedule("report", () -> work(), 2000, 5);          // name, delay, priority
```

### Run repeatedly

```java
scheduler.scheduleAtInterval(() -> tick(), 1000);              // first run after 1 s, then every 1 s
scheduler.scheduleAtInterval(() -> tick(), 0, 1000);           // first run now, then every 1 s
scheduler.scheduleAtInterval(() -> tick(), 1, 2, TimeUnit.SECONDS); // delay 1 s, interval 2 s
```

> `scheduleAtInterval(run, interval)` waits one interval before the first run, while `scheduleAtInterval(name, run, interval)` runs the first time immediately. Pass an explicit delay to avoid surprises.

### Fixed rate

`scheduleAtInterval` uses fixed delay: each interval is counted from the actual start of the previous run, so the small delay in starting every run adds up (about 1% on Linux; more on Windows, where the system timer has ~15 ms granularity). Use fixed rate when runs must stay on schedule, for example "every minute, on the minute":

```java
scheduler.scheduleAtFixedRate(() -> sample(), 0, 1000);          // delay, interval
scheduler.scheduleAtFixedRate("sampler", () -> sample(), 0, 1, TimeUnit.SECONDS);

Task task = scheduler.scheduleAtInterval(() -> tick(), 0, 100);
task.setFixedRate(true);                                          // switch an existing task
```

With fixed rate, runs are due at `delay + k * interval` no matter how long each run takes. A run that is late by less than one interval runs at once; slots missed by a whole interval or more (for example after a very long run) are skipped instead of run back to back.

### Full control

All the methods above delegate to:

```java
scheduler.schedule(name, runnable, delay, interval, timeUnit, priority); // interval 0 = one-shot
```

### Callables: wait for a result

The `Callable` variants block the calling thread and return the value, or throw the callable's exception:

```java
String html = scheduler.execute(() -> download(url));
Integer total = scheduler.schedule(() -> count(), 500);       // after 500 ms
Report report = scheduler.execute("report", () -> build(), 10); // name and priority
```

If the task is canceled before finishing (for example by a shutdown), a `CancellationException` is thrown.

> Any lambda that returns a value matches these blocking overloads, so `schedule(() -> compute(), 500)` waits and returns the value. See [pitfalls](#thread-safety-and-pitfalls) to schedule it without waiting.

### Tasks that see themselves

`TaskRunnable` receives its own `Task`, so it can inspect or control itself:

```java
scheduler.scheduleAtInterval((Task self) -> {
    poll();
    if (self.getExecutions() >= 10) {
        self.cancel();            // the current run finishes, no more runs
    }
}, 1000);
```

### Unscheduled tasks

Create a task now and schedule it later. The delay is counted from `schedule()`:

```java
Task task = scheduler.createUnscheduledTask("cleanup", () -> cleanup(), 2000, 1000); // delay, interval
// ...
task.schedule();
```

## Working with tasks

### Waiting

```java
task.get();                        // wait without a limit
task.get(5000);                    // wait up to 5 s (returns silently on timeout)
task.get(5, TimeUnit.SECONDS);
task.getSkippingInterrupted();     // prints InterruptedException instead of throwing (keeps the interrupt flag)

boolean done = task.isCompleted(); // check after a timed get()
```

`get()` returns when the task completes, is canceled or the scheduler shuts down. For an interval task it returns after the next run.

### Callbacks

```java
scheduler.schedule(() -> work(), 1000)
        .onCatch(ex -> log.error("failed", ex))     // after a failed run
        .onFinally(() -> System.out.println("done")); // after every run, success or not
```

- Callbacks run on the thread that executed the task, after the run, outside any lock.
- Only one of each is kept; a new call replaces the previous one.
- If the task has already completed, the callback runs immediately.
- `onFinally` is not called if the task is canceled before running.

### Cancel and reschedule

```java
task.cancel();       // false if not scheduled, already done, or a one-shot task that is running
task.schedule();     // a canceled or completed task can be scheduled again
scheduler.cancelTask(task); // same as task.cancel()
```

Interval tasks can be canceled at any moment, including from inside their own body: the current run finishes and there are no more runs.

### Change timing on the fly

```java
task.setInterval(500);   // takes effect immediately, also for a run already waiting
task.setDelay(0);        // run now if it has not run yet
task.setName("renamed");
```

### State

| Method | Returns |
| --- | --- |
| `isScheduled()` | Scheduled and not yet canceled/finished |
| `isInExcution()` | The body is running now |
| `isCompleted()` | A one-shot task finished (interval tasks never complete) |
| `isCanceled()` | Canceled, explicitly or by a shutdown |
| `isInterval()` | `interval > 0` |
| `isFixedRate()` | Interval runs stay on a fixed grid (see [fixed rate](#fixed-rate)) |
| `getExecutions()` | Number of runs, including manual ones |
| `getExecutionTime()` | Duration of the last run in ms, `-1` if it never ran |
| `getError()` | Exception of the last run, or `null` |
| `getDelaySystemTime()` | Milliseconds until the next run (negative = overdue) |
| `getId()`, `getName()`, `getPriority()`, `getDelay()`, `getInterval()`, `getStart()` | Identity and timing |

### Manual execution

`task.execute()` runs the task immediately on the calling thread, outside the schedule, and never puts the task back in the queue. For an interval task with fixed delay, the next scheduled run is then counted from this manual run; with fixed rate the schedule is kept. A canceled task does not run.

## Executors and threads

### Multiple executors

```java
Scheduler scheduler = new Scheduler("Pool", 4);   // up to 4 tasks in parallel
scheduler.isMultiThread();                        // true
```

### Resize at runtime

```java
scheduler.setExecutors(8);   // grow: new executors start immediately
scheduler.setExecutors(2);   // shrink gracefully: running tasks finish first
```

### Virtual threads (Java 21+)

```java
Scheduler scheduler = new Scheduler(true);          // or new Scheduler("Name", 4, true)
scheduler.isVirtualThread();                        // false on Java < 21 or if disabled
Scheduler.ALLOW_VIRTUAL_THREADS = false;            // global switch, read at construction
```

### Daemon threads

Daemon executors do not keep the JVM alive. Call `setDaemon` before `start()`:

```java
Scheduler scheduler = new Scheduler("Background", 2);
scheduler.setDaemon(true);
scheduler.start();

scheduler.isDaemon(); // true (always true with virtual threads)
```

> When only daemon threads remain, the JVM exits even if tasks are queued or running: `shutdown()`, the `onShutdown` callback and the tasks' `finally` blocks are **not** called. Use daemon executors only for work that can be abandoned.

By default executors are non-daemon, regardless of which thread calls `start()`.

### Finding executors

```java
Thread[] threads = scheduler.getExecutors();
scheduler.isCurrentThreadExecutor();
Scheduler owner = Scheduler.getSchedulerByCurrentThread();
Scheduler.ALL_ALIVE_SCHEDULERS;   // every started, not yet shut down scheduler
```

## Lifecycle

```java
scheduler.start();                       // start executors (throws if already started or shut down)

scheduler.onShutdown(() -> System.out.println("stopped"));
scheduler.shutdown();                    // see below
scheduler.join();                        // wait for the executor threads to end
```

`shutdown()`:

1. rejects new tasks;
2. lets running tasks finish;
3. cancels tasks that are still queued or waiting (their `get()` returns, listeners get `onTaskCanceled`);
4. waits for the executor threads, unless called from inside a task of this scheduler, where it does not wait (so it is safe to call from task code);
5. runs the `onShutdown` callback once.

Calling `shutdown()` again has no effect.

### Shut down automatically when idle

```java
scheduler.setShutdownOnCompleteAllTasks(true); // shut down as soon as no tasks are left
```

Interval tasks keep the scheduler alive until they are canceled.

## Listeners

```java
scheduler.addTaskListener(new TaskListener() {
    public void onTaskAdded(Task task)     { System.out.println("ADDED " + task); }
    public void onTaskStarted(Task task)   { System.out.println("STARTED " + task); }
    public void onTaskCompleted(Task task) { System.out.println("COMPLETED " + task); }
    public void onTaskCanceled(Task task)  { System.out.println("CANCELED " + task); }
});

// Override only what you need:
scheduler.addTaskListener(new TaskListenerAdapter() {
    @Override
    public void onTaskCompleted(Task task) {
        System.out.println(task + " took " + task.getExecutionTime() + " ms");
    }
});
```

Listeners never run while the scheduler lock is held, and an exception thrown by a listener is printed and ignored. `onTaskStarted` and `onTaskCompleted` run on the executing thread for every run (including each run of interval tasks), so keep them fast.

## Error handling

A task that throws never kills its executor. The exception (errors are wrapped in an `ExecutionException`) is:

1. stored in the task (`task.getError()`);
2. passed to `task.onCatch(...)`, or printed if there is no handler;
3. passed to `Scheduler.onError(task, ex)`, a hook you can override to log errors centrally:

```java
Scheduler scheduler = new Scheduler("Worker") {
    @Override
    public void onError(Task task, Exception ex) {
        log.error("Task " + task + " failed", ex);
    }
};
```

## Services

`Service<T>` is a single-executor scheduler for a recurring background job:

1. `startup()` runs once, about 2 seconds after the service is created (or right after `start()`, if later);
2. after `startup()` finishes (even if it throws), `execute()` runs every `interval` milliseconds;
3. exceptions are printed and never stop the loop.

```java
public class Heartbeat extends Service<Long> {

    private long beats;

    public Heartbeat() {
        super("Heartbeat", 1000);               // name, interval in ms
        // super("Heartbeat", 1000, true);       // on a virtual thread
        // super("Heartbeat", 1000, false, true); // on a daemon thread
    }

    @Override
    protected void startup() {
        System.out.println("Service started");
    }

    @Override
    protected void execute() {
        executeValue(++beats);                   // publish a value to the listeners
    }
}

Heartbeat service = new Heartbeat();
service.start();

service.setInterval(2000);       // takes effect immediately
service.forceExecute();          // run execute() now and wait; the next run comes one interval later
service.forceExecuteAsync();     // run execute() as soon as possible, without waiting
service.shutdown();
```

`forceExecute()` cannot be called from inside `execute()` (it would wait for itself); use `forceExecuteAsync()` there.

### Service listeners

```java
service.addEventListener(new ServiceListenerAdapter<Long>() {
    @Override
    public void beforeExecute() { System.out.println("before"); }

    @Override
    public void afterExecute() { System.out.println("after"); }   // only if execute() did not throw

    @Override
    public void executeValue(Long value) { System.out.println("beat " + value); }
});
```

Because a service is a `Scheduler`, you can also schedule other tasks on it; they share its executor thread.

## Debugging and monitoring

### JSON snapshots

```java
scheduler.setLogSize(20);              // keep the last 20 completed tasks

JsonObject state = scheduler.toJson(); // id, name, flags, totals, queue, executors (with current task
                                       // and stack trace) and tasks_completed
JsonArray threads = scheduler.toJsonThreadInfo(); // CPU time and state of each executor
JsonObject t = task.toJson();

scheduler.printTask();                 // prints every task as JSON
```

### Counters

```java
scheduler.getTotalTasksCompleted();      // every run counts, including each run of interval tasks
scheduler.getTotalTaskExecutionTime();   // total ms spent running tasks
scheduler.getTasksSize();                // queued + held by executors
scheduler.getIntervalTasksSize();
scheduler.getNotIntervalTasksSize();
scheduler.hasTasks();
scheduler.getCopyTasks();                // snapshot list of all tasks
```

### Debugger

```java
Debugger.printStackTrace(thread);
StackTracerCode[] frames = Debugger.getStackTracer(thread);

List<ThreadInfo> all = Debugger.getAllThreadsInfo(true);   // every JVM thread, with stack traces
List<ThreadInfo> deadlocked = Debugger.getDeadLockInfo();  // null when there is no deadlock
```

## Performance

Pending tasks are kept in a tree ordered by due time, so `schedule()` and `cancel()` cost O(log n) however many tasks are waiting. Tasks that are due are picked by urgency (lateness x priority weight) at the moment an executor becomes free; only due tasks are examined. This makes the scheduler suitable for global timeouts, where most tasks are canceled before they run.

Measured with `QueuePerformanceTest` and `TimeoutWorkloadTest` (Java 21, Linux):

| Pending tasks | Add | Cancel (random order) |
| --- | --- | --- |
| 10,000 | ~2.8 µs | ~1.4 µs |
| 100,000 | ~2.2 µs | ~1.7 µs |

With 50,000 timeouts pending, four threads added and canceled about 330,000 timeouts per second while 20 interval tasks kept their rate.

## Thread safety and pitfalls

- Every public method is thread-safe and can be called from any thread, including from inside tasks.
- **Do not wait for a task from an executor thread of the same scheduler.** With one executor, `get()` (and the blocking `Callable` methods) throw `RejectedExecutionException` because the executor would wait for itself. With several executors it works but prints a warning (`Scheduler.SHOW_WARNINGS = false` silences it).
- **A lambda that returns a value picks the blocking `Callable` overload.** `scheduler.schedule(() -> compute(), 1000)` waits one second and returns `compute()`'s result instead of a `Task`. The same happens with a lambda that only throws. To schedule it without blocking, use a block body or a cast:

  ```java
  Task t1 = scheduler.schedule(() -> { compute(); }, 1000);
  Task t2 = scheduler.schedule((Runnable) () -> compute(), 1000);
  ```
- A one-shot task that is already running cannot be canceled; an interval task can.
- `get(timeout)` returns silently on timeout; check `isCompleted()`.
- Daemon executors can be killed mid-task when the JVM exits.

## API overview

| Class | Role |
| --- | --- |
| `Scheduler` | Queue and executor threads; creates and runs tasks |
| `Task` | A scheduled unit of work: timing, priority, state, `get()`, `cancel()`, callbacks |
| `TaskRunnable` | Task body that receives its own `Task` |
| `TaskException` | Error handler for `Task.onCatch` |
| `TaskListener` / `TaskListenerAdapter` | Task lifecycle events |
| `Executor` | Worker loop behind each executor thread (internal) |
| `Service<T>` | Recurring background job on a single executor |
| `ServiceListener<T>` / `ServiceListenerAdapter<T>` | Service events |
| `Debugger`, `ThreadInfo`, `StackTracerCode` | Thread, stack trace and deadlock inspection |
| `Util` | JSON helpers |

The complete reference is in the Javadoc of each class.

## Building, Javadoc and tests

```bash
# Build (NetBeans "Clean and Build", or)
ant jar

# Javadoc
javadoc -d api -cp lib/gson-2.8.6.jar -sourcepath src -subpackages github.alexozk

# Tests
javac -cp lib/gson-2.8.6.jar -d out $(find src test -name "*.java")
java -cp lib/gson-2.8.6.jar:out github.alexozk.scheduler.RunAllTests                 # every test
java -cp lib/gson-2.8.6.jar:out github.alexozk.scheduler.RunAllTests daemon shutdown # only names containing these words
java -cp lib/gson-2.8.6.jar:out github.alexozk.scheduler.DaemonTest   # one test
```

On Windows, use `;` instead of `:` in the classpath. In NetBeans, open *Test Packages > github.alexozk.scheduler*, right-click `RunAllTests.java` and choose *Run File*.

Tests live in `test/`, in the same packages as the classes they test (`github.alexozk.scheduler`, `github.alexozk.service`). Each `*Test` class is a standalone program with its own `main`: it returns normally when it passes and throws (or exits with a non-zero code) when it fails. `RunAllTests` (in `test/github/alexozk/scheduler`) finds every `*Test` class on the classpath, runs each one in its own JVM with a timeout, and prints its position, what is running, and whether it passed, with the error when it did not:

```
[ 9/52] github.alexozk.scheduler.EdgeCasesTest .................... PASS    8.6 s
[10/52] github.alexozk.scheduler.ErrorHandlingTest ................ FAIL    0.8 s     java.lang.AssertionError: ...
...
Summary: 52 passed, 0 failed, 0 timed out, 52 total in 3 min 40 s
```

Options: `-v` shows the output of every test, `-t SECONDS` changes the timeout per test (default 180).
