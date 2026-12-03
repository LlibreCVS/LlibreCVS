// LibreCVS upstream-patch: new file.
package com.intellij.cvsSupport2.cvsoperations.common;

import org.jetbrains.annotations.NotNull;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * LibreCVS upstream-patch: shows a progress text at most once per {@link #INTERVAL_NANOS}. In IntelliJ IDEA 2026.x every
 * progress text change dispatches a coroutine on the small default pool; a CVS operation or a root discovery walk
 * changing it for every file or directory kept that pool busy. A text that comes sooner is kept as pending and
 * replaced by later ones; {@link #flush()} shows it when the work ends.
 */
public final class ProgressTextThrottle {
  public static final long INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(150);

  private final LongSupplier myClock;
  private boolean myShown;
  private long myLastShown;
  private Runnable myPending;

  /** `clock`: a monotonic clock in nanoseconds, such as {@code System::nanoTime}. */
  public ProgressTextThrottle(@NotNull LongSupplier clock) {
    myClock = clock;
  }

  /** Runs `show` now when no text was shown within the interval, else keeps it as the pending text. */
  public void update(@NotNull Runnable show) {
    synchronized (this) {
      long now = myClock.getAsLong();
      if (myShown && now - myLastShown < INTERVAL_NANOS) {
        myPending = show;
        return;
      }
      myShown = true;
      myLastShown = now;
      myPending = null;
    }
    show.run();
  }

  /** Shows the pending text, if any. */
  public void flush() {
    Runnable pending;
    synchronized (this) {
      pending = myPending;
      myPending = null;
    }
    if (pending != null) pending.run();
  }
}
