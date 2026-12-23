package com.richasingh.apigateway.gateway.logging;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded, lock-free buffer between request handling and the database writer.
 *
 * <ul>
 *   <li>{@link #offer} never blocks and never waits for space: it is called on Netty event-loop threads.</li>
 *   <li>Overflow policy <b>drop oldest</b>: when the buffer is full, the oldest waiting record is removed and counted
 *       in {@link #dropped()}, so the newest traffic is kept.</li>
 *   <li>Memory is bounded: at most {@code capacity} records, plus at most one record per thread that is offering at
 *       the same instant (the size is checked after adding).</li>
 * </ul>
 */
public final class RequestLogBuffer {

    private final ConcurrentLinkedQueue<RequestLogEntry> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger size = new AtomicInteger();
    private final AtomicLong accepted = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final int capacity;

    public RequestLogBuffer(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        this.capacity = capacity;
    }

    /**
     * Adds a record, dropping the oldest one if the buffer is full.
     *
     * @return the number of records waiting after the call
     */
    public int offer(RequestLogEntry entry) {
        queue.offer(entry);
        accepted.incrementAndGet();
        int now = size.incrementAndGet();
        while (now > capacity) {
            if (queue.poll() == null) {
                break;
            }
            dropped.incrementAndGet();
            now = size.decrementAndGet();
        }
        return now;
    }

    /** Removes and returns up to {@code max} of the oldest records. */
    public List<RequestLogEntry> drain(int max) {
        List<RequestLogEntry> batch = new ArrayList<>(Math.min(max, Math.max(size.get(), 0)));
        while (batch.size() < max) {
            RequestLogEntry entry = queue.poll();
            if (entry == null) {
                break;
            }
            size.decrementAndGet();
            batch.add(entry);
        }
        return batch;
    }

    public int size() {
        return Math.max(size.get(), 0);
    }

    public int capacity() {
        return capacity;
    }

    /** Records ever offered. */
    public long accepted() {
        return accepted.get();
    }

    /** Records removed because the buffer was full. */
    public long dropped() {
        return dropped.get();
    }
}
