/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 */
package github.alexozk.scheduler;

/**
 * Monotonic millisecond clock used for every scheduling decision.
 * <p>
 * It is based on {@link System#nanoTime()}, so it never jumps when the system
 * clock is changed (an NTP correction or a manual change): a delay or interval
 * always lasts the time it says. It is aligned with
 * {@link System#currentTimeMillis()} once, when the class is loaded, so its
 * values still read as epoch milliseconds (for example {@link Task#getStart()}).
 * If the system clock changes later, these values drift away from it on
 * purpose.
 */
final class TimeSource {

    /**
     * Difference between epoch milliseconds and {@code nanoTime()} in
     * milliseconds, captured once.
     */
    private static final long OFFSET_MILLIS = System.currentTimeMillis() - System.nanoTime() / 1_000_000;

    /**
     * Not instantiable.
     */
    private TimeSource() {
    }

    /**
     * {@return the current time in milliseconds: monotonic, aligned with epoch
     * time when the program started}
     */
    static long now() {
        return System.nanoTime() / 1_000_000 + OFFSET_MILLIS;
    }
}
