package uk.co.conoregan.themoviedbapi.demo;

import java.util.concurrent.TimeUnit;

/**
 * Spaces calls evenly so that at most {@code permitsPerSecond} calls start per second, shared by all threads.
 *
 * <p>Each caller claims the next free time slot (slots are {@code 1 / permitsPerSecond} apart) and sleeps until it.
 * Only the slot claim is synchronized; the sleep is not, so waiting threads sleep in parallel and the lock is held for
 * nanoseconds. Unused time is not saved up, so there are no bursts after idle periods.</p>
 */
final class RateLimiter {
    private final long intervalNanos;
    private long nextFreeSlot = System.nanoTime();

    RateLimiter(double permitsPerSecond) {
        if (permitsPerSecond <= 0) {
            throw new IllegalArgumentException("permitsPerSecond must be > 0");
        }
        this.intervalNanos = (long) (TimeUnit.SECONDS.toNanos(1) / permitsPerSecond);
    }

    /**
     * Blocks until this caller's slot arrives.
     *
     * @throws InterruptedException if the thread is interrupted while waiting (e.g. its pool is shut down)
     */
    void acquire() throws InterruptedException {
        long mySlot;
        synchronized (this) {
            mySlot = Math.max(System.nanoTime(), nextFreeSlot);
            nextFreeSlot = mySlot + intervalNanos;
        }
        long waitNanos = mySlot - System.nanoTime();
        if (waitNanos > 0) {
            TimeUnit.NANOSECONDS.sleep(waitNanos);
        }
    }
}
