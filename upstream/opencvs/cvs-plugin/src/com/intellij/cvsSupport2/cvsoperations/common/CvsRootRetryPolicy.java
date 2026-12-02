package com.intellij.cvsSupport2.cvsoperations.common;

import org.jetbrains.annotations.NotNull;

/**
 * LibreCVS upstream-patch: what to do after a CVS root discovery walk of one input failed (design decision 12). The
 * first walk is followed by at most 3 retries, one per delay; a walk that failed while a CVS command ran is retried as
 * soon as no command runs instead of after the delay, and counts against the 3 as well. Pure: the discovery counts the
 * failures and schedules the retries.
 */
final class CvsRootRetryPolicy {
  static final long[] DELAYS_MILLIS = {10_000, 60_000, 300_000};

  private CvsRootRetryPolicy() { }

  enum Kind { WHEN_IDLE, AFTER_DELAY, GIVE_UP }

  record Decision(@NotNull Kind kind, long delayMillis) { }

  /** The decision after the `failures`-th failed walk of one input (1 for the first walk). */
  static @NotNull Decision afterFailure(int failures, boolean duringCommand) {
    if (failures > DELAYS_MILLIS.length) return new Decision(Kind.GIVE_UP, 0);
    if (duringCommand) return new Decision(Kind.WHEN_IDLE, 0);
    return new Decision(Kind.AFTER_DELAY, DELAYS_MILLIS[failures - 1]);
  }
}
