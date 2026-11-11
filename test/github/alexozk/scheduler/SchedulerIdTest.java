package github.alexozk.scheduler;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/**
 * {@link Scheduler#getId()} is incremental, unique across threads and present
 * in {@link Scheduler#toJson()}.
 */
public class SchedulerIdTest {

    public static void main(String[] args) {
        Scheduler first = new Scheduler();
        Scheduler second = new Scheduler();

        check(second.getId() == first.getId() + 1, "scheduler ids are not incremental");
        check(first.toJson().get("id").getAsLong() == first.getId(), "scheduler id is missing from toJson()");

        Set<Long> ids = ConcurrentHashMap.newKeySet();
        IntStream.range(0, 100)
                .parallel()
                .mapToObj(index -> new Scheduler().getId())
                .forEach(ids::add);

        check(ids.size() == 100, "ids created in parallel are not unique: " + ids.size() + " distinct of 100");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
