// LibreCVS upstream-patch: a local replacement for the IDE's SyncDateFormat (com.intellij.util.text), which the IDE has
// deprecated for removal. Same API as the callers use it: a DateFormat shared between threads behind a lock.
package org.netbeans.lib.cvsclient.util;

import java.text.DateFormat;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * Wraps a {@link DateFormat}, which is not thread-safe, so that one instance can be shared between threads.
 */
public final class SyncDateFormat {
  private final DateFormat myDelegate;

  public SyncDateFormat(DateFormat delegate) {
    myDelegate = delegate;
  }

  public synchronized Date parse(String source) throws ParseException {
    return myDelegate.parse(source);
  }

  public synchronized String format(Date date) {
    return myDelegate.format(date);
  }

  public synchronized String toPattern() {
    return ((SimpleDateFormat)myDelegate).toPattern();
  }

  public DateFormat getDelegate() {
    return myDelegate;
  }
}
