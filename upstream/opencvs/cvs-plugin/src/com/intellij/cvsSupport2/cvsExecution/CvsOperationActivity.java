package com.intellij.cvsSupport2.cvsExecution;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * LibreCVS upstream-patch: the CVS commands of a project that are running now. Every command goes through
 * {@link CvsOperationExecutor#performActionSync}, which begins one here and ends it on every exit path. CVS root
 * discovery waits while any runs, since commands rewrite the admin files a discovery reads (design decision 11).
 */
public final class CvsOperationActivity {
  /** One running command; {@link #end()} may be called more than once and counts only the first call. */
  public interface Handle {
    void end();
  }

  private static final Handle NONE = () -> { };

  private final AtomicInteger myRunning = new AtomicInteger();
  private final AtomicLong myStarted = new AtomicLong();
  private final List<Runnable> myIdleListeners = new CopyOnWriteArrayList<>();
  private volatile Runnable myBeginListener;

  public static @NotNull CvsOperationActivity getInstance(@NotNull Project project) {
    return project.getService(CvsOperationActivity.class);
  }

  /** Begins a command of `project`; a command without a project, or of a disposed one, is not counted. */
  public static @NotNull Handle begin(@Nullable Project project) {
    if (project == null || project.isDisposed() || project.isDefault()) return NONE;
    return getInstance(project).begin();
  }

  public @NotNull Handle begin() {
    myStarted.incrementAndGet();
    myRunning.incrementAndGet();
    Runnable listener = myBeginListener;
    if (listener != null) listener.run();
    AtomicBoolean ended = new AtomicBoolean();
    return () -> {
      if (ended.compareAndSet(false, true) && myRunning.decrementAndGet() == 0) {
        for (Runnable idle : myIdleListeners) idle.run();
      }
    };
  }

  /** Whether a CVS command of the project runs now. */
  public boolean isBusy() {
    return myRunning.get() > 0;
  }

  /** How many commands have begun so far; a walk that sees it change ran while a command began. */
  public long startedCount() {
    return myStarted.get();
  }

  /** Calls `listener`, on the thread that ends the last running command, each time no command runs any more. */
  public void addIdleListener(@NotNull Runnable listener, @NotNull Disposable parent) {
    myIdleListeners.add(listener);
    Disposer.register(parent, () -> myIdleListeners.remove(listener));
  }

  /** Calls `listener` on the command's thread each time a command begins (design decision 20). */
  @TestOnly
  public void setBeginListenerForTests(@NotNull Runnable listener, @NotNull Disposable parent) {
    myBeginListener = listener;
    Disposer.register(parent, () -> myBeginListener = null);
  }
}
