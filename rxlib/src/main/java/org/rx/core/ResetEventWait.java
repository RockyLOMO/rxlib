package org.rx.core;

import lombok.Getter;
import org.rx.exception.InvalidException;

import static org.rx.core.Constants.TIMEOUT_INFINITE;

public class ResetEventWait implements WaitHandle {
    private volatile boolean open;
    private final ThreadPool targetPool;
    @Getter
    private volatile int holdCount;

    public ResetEventWait() {
        this(false, null);
    }

    public ResetEventWait(boolean initialState) {
        this(initialState, null);
    }

    public ResetEventWait(boolean initialState, ThreadPool targetPool) {
        this.open = initialState;
        this.targetPool = targetPool;
    }

    public boolean waitOne() {
        return waitOne(TIMEOUT_INFINITE);
    }

    /**
     * Blocks the current thread until the current WaitHandle receives a signal, using a 32-bit signed integer to specify the time interval in milliseconds.
     *
     * @param timeoutMillis The number of milliseconds to wait, or Infinite (-1) to wait indefinitely.
     * @return true if the current instance receives a signal; otherwise, false.
     */
    public synchronized boolean waitOne(long timeoutMillis) {
        if (open) {
            return true;
        }
        boolean infinite = timeoutMillis == TIMEOUT_INFINITE;
        long deadline = infinite ? 0L : System.currentTimeMillis() + timeoutMillis;
        int blockToken = ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.DEPENDENCY, targetPool);
        try {
            while (!open) {
                try {
                    holdCount++;
                    if (infinite) {
                        wait(0L);
                    } else {
                        long remaining = deadline - System.currentTimeMillis();
                        if (remaining <= 0L) {
                            return false;
                        }
                        wait(remaining);
                    }
                } catch (InterruptedException e) {
                    throw InvalidException.sneaky(e);
                } finally {
                    holdCount--;
                }
                if (!infinite && !open && System.currentTimeMillis() >= deadline) {
                    return false;
                }
            }
            return true;
        } finally {
            ThreadPool.afterManagedBlock(blockToken);
        }
    }

    public synchronized void set() {
        open = true;
        notifyAll();
    }

    public synchronized void reset() {
        open = false;
    }

    @Override
    public boolean await(long timeoutMillis) {
        return waitOne(timeoutMillis);
    }

    @Override
    public void signalAll() {
        set();
    }
}
