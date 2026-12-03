// Copyright 2000-2020 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package com.intellij.cvsSupport2.cvsoperations.common;

import com.intellij.CvsBundle;
import com.intellij.cvsSupport2.CvsVcs2;
import com.intellij.cvsSupport2.cvsExecution.CvsOperationActivity;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ModuleRootEvent;
import com.intellij.openapi.roots.ModuleRootListener;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.openapi.vcs.ProjectLevelVcsManager;
import com.intellij.openapi.vcs.VcsDirectoryMapping;
import com.intellij.openapi.vcs.VcsMappingListener;
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.util.messages.MessageBusConnection;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.TestOnly;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * 后台完整发现，再在 EDT 以公开映射 API 一次发布；不再使用 AbstractVcs 内部转换器。
 * <p>
 * LibreCVS upstream-patch: the last completed result is kept in {@link CvsRootDiscoveryState}. At start, when the
 * mappings match it, discovery walks no directory tree: it only checks the stored roots and walks the subtree of a
 * root that lost its admin files ({@link CvsRootScanPlanner}). Only roots that were not published before are marked
 * dirty.
 */
public final class CvsRootDiscovery {
  private static final Logger LOG = Logger.getInstance(CvsRootDiscovery.class);
  private final Project myProject;
  // 下列状态只在 EDT 更新；后台任务只拥有不可变输入与本次结果。
  private boolean myActive;
  private boolean myInitialized;
  private boolean myScanScheduled;
  private boolean myWaitingForIdle;
  private long myGeneration;
  private Input myCompleted;
  private Input mySuppressed;
  // LibreCVS upstream-patch: the failed walks of the current input and the delayed retry pending for it.
  private Input myRetryInput;
  private int myFailures;
  private boolean myRetryDelayed;
  private long myRetryToken;
  private List<Path> myPublishedRoots = List.of();
  private List<Path> myNewRoots = List.of();
  private MessageBusConnection myConnection;
  private Disposable myActivation;
  private volatile TestListener myTestListener = new TestListener() { };
  private volatile RetryScheduler myRetryScheduler =
    (task, delayMillis) -> AppExecutorUtil.getAppScheduledExecutorService().schedule(task, delayMillis, TimeUnit.MILLISECONDS);
  private volatile Predicate<Path> myUnreadable = path -> false;

  /** LibreCVS upstream-patch: runs a retry of a failed discovery after a delay (design decision 12). */
  public interface RetryScheduler {
    void schedule(@NotNull Runnable task, long delayMillis);
  }

  /** LibreCVS upstream-patch: what a discovery did, for tests (design decision 18). */
  @TestOnly
  public interface TestListener {
    /** A walk is about to read `directory`. */
    default void visiting(@NotNull Path directory) { }

    /** A walk of `containers` has visited `directories` directories. */
    default void walked(@NotNull List<Path> containers, int directories) { }

    /** `roots` were marked dirty. */
    default void markedDirty(@NotNull List<Path> roots) { }

    /** A discovery completed and published `roots`. */
    default void completed(@NotNull List<Path> roots) { }

    /** A discovery starts its background run. */
    default void started() { }

    /** A discovery run ended: it completed, failed or was canceled. */
    default void ended() { }
  }

  @TestOnly
  public void setRetrySchedulerForTests(@NotNull RetryScheduler scheduler, @NotNull Disposable parent) {
    RetryScheduler previous = myRetryScheduler;
    myRetryScheduler = scheduler;
    Disposer.register(parent, () -> myRetryScheduler = previous);
  }

  /** Makes the walks treat the directories `unreadable` accepts as unreadable (design decision 18). */
  @TestOnly
  public void setUnreadableForTests(@NotNull Predicate<Path> unreadable, @NotNull Disposable parent) {
    myUnreadable = unreadable;
    Disposer.register(parent, () -> myUnreadable = path -> false);
  }

  public CvsRootDiscovery(@NotNull Project project, @NotNull CvsVcs2 vcs) {
    myProject = project;
  }

  @TestOnly
  public void setTestListenerForTests(@NotNull TestListener listener, @NotNull Disposable parent) {
    myTestListener = listener;
    Disposer.register(parent, () -> myTestListener = new TestListener() { });
  }

  public void activate() {
    ApplicationManager.getApplication().invokeLater(() -> {
      if (myActive || myProject.isDisposed()) return;
      myActive = true;
      myInitialized = false;
      myCompleted = null;
      mySuppressed = null;
      resetRetries(null);
      CvsRootDiscoveryState.Result stored = state().getResult();
      myPublishedRoots = stored == null ? List.of() : stored.roots.stream().map(CvsRootScanPlanner::normalize).toList();
      myNewRoots = List.of();
      final long generation = ++myGeneration;
      myActivation = Disposer.newDisposable(myProject, "CVS root discovery");
      myWaitingForIdle = false;
      // LibreCVS upstream-patch: requests made while CVS commands run are handled once the last one has ended.
      CvsOperationActivity.getInstance(myProject).addIdleListener(() -> ApplicationManager.getApplication().invokeLater(() -> {
        if (!isCurrent(generation) || !myWaitingForIdle) return;
        myWaitingForIdle = false;
        scanIfNeeded();
      }), myActivation);
      myConnection = myProject.getMessageBus().connect(myProject);
      myConnection.subscribe(ProjectLevelVcsManager.VCS_CONFIGURATION_CHANGED,
                             (VcsMappingListener)() -> requestScan(true));
      // LibreCVS upstream-patch: under the default mapping the walk containers follow the content roots.
      myConnection.subscribe(ModuleRootListener.TOPIC, new ModuleRootListener() {
        @Override
        public void rootsChanged(@NotNull ModuleRootEvent event) { requestScan(); }
      });
      ProjectLevelVcsManager.getInstance(myProject).runAfterInitialization(() ->
        ApplicationManager.getApplication().invokeLater(() -> {
          if (!isCurrent(generation)) return;
          myInitialized = true;
          requestScan();
        }));
    });
  }

  public void deactivate() {
    ApplicationManager.getApplication().invokeLater(() -> {
      myActive = false;
      resetRetries(null);
      myWaitingForIdle = false;
      if (myActivation != null) {
        Disposer.dispose(myActivation);
        myActivation = null;
      }
      myInitialized = false;
      ++myGeneration;
      if (myConnection != null) {
        myConnection.disconnect();
        myConnection = null;
      }
    });
  }

  private void requestScan() {
    requestScan(false);
  }

  private void requestScan(boolean mappingsChanged) {
    ApplicationManager.getApplication().invokeLater(() -> scanIfNeeded(mappingsChanged));
  }

  private void scanIfNeeded() {
    scanIfNeeded(false);
  }

  /** `mappingsChanged`: called for a mapping change event, not for a content-root change, a retry or an idle wake-up. */
  private void scanIfNeeded(boolean mappingsChanged) {
    if (!myActive || !myInitialized || myProject.isDisposed() || myScanScheduled) return;
    ProjectLevelVcsManager manager = ProjectLevelVcsManager.getInstance(myProject);
    List<VcsDirectoryMapping> mappings = List.copyOf(manager.getDirectoryMappings());
    Input input = new Input(mappings, mappingPaths(mappings));
    if (input.equals(myCompleted)) {
      // The platform's root refresh after setDirectoryMappings may finish later; the mapping event it sends marks the
      // newly published roots dirty once more. Content-root events do not, so a project sync does not re-mark them.
      if (mappingsChanged) markRootsDirty(myNewRoots);
      return;
    }
    if (input.equals(mySuppressed)) return;
    if (!input.equals(myRetryInput)) resetRetries(input);
    if (myRetryDelayed) return;
    if (input.containers().isEmpty()) return;
    if (CvsOperationActivity.getInstance(myProject).isBusy()) {
      myWaitingForIdle = true;
      return;
    }
    CvsRootScanPlanner.Plan plan = CvsRootScanPlanner.plan(state().getResult(), mappings, this::mappingPaths);
    CvsRootDiscoveryState.Result stored = state().getResult();
    List<Path> storedWalked = stored == null || !plan.incremental
                              ? List.of() : stored.walked.stream().map(CvsRootScanPlanner::normalize).toList();
    Set<Path> storedCvsDirectories = stored == null || !plan.incremental
                                     ? Set.of() : CvsRootScanPlanner.cvsDirectories(stored.resultMappings());
    List<Path> previouslyPublished = myPublishedRoots;
    myScanScheduled = true;
    myTestListener.started();
    final long generation = myGeneration;
    final CvsOperationActivity activity = CvsOperationActivity.getInstance(myProject);
    final long commandsBefore = activity.startedCount();
    ProgressManager.getInstance().run(new Task.Backgroundable(
      myProject, CvsBundle.message("progress.title.discovering.cvs.roots"), true) {
      private FindAllRootsHelper.ScanResult myResult;
      private List<VcsDirectoryMapping> myExpanded;
      private List<Path> myRoots;
      private List<Path> myWalked;

      @Override
      public void run(@NotNull ProgressIndicator indicator) {
        indicator.setIndeterminate(true);
        List<VcsDirectoryMapping> retained = CvsRootMappings.collapse(plan.base);
        Set<Path> retainedCvsDirectories = CvsRootScanPlanner.cvsDirectories(retained);
        List<Path> scanContainers = new ArrayList<>(CvsRootMappings.retainContainers(plan.base, retained, plan.walk));
        List<Path> kept = new ArrayList<>();
        for (Path root : plan.check) {
          indicator.checkCanceled();
          // A stored root whose mapping collapse removed is now a tracked subdirectory of its parent's root.
          if (storedCvsDirectories.contains(root) && !retainedCvsDirectories.contains(root)) continue;
          if (FindAllRootsHelper.isCvsWorkingCopyRoot(root)) kept.add(root);
          else if (!FindAllRootsHelper.isAtOrUnderAnyRoot(root, scanContainers)) scanContainers.add(root);
        }
        List<Path> found = List.of();
        if (scanContainers.isEmpty()) {
          myExpanded = retained;
        }
        else {
          WalkProgress progress = new WalkProgress(indicator, directory -> myTestListener.visiting(directory), System::nanoTime);
          try {
            myResult = FindAllRootsHelper.findVersionedPathsUnder(scanContainers, progress, path -> {
              VcsDirectoryMapping owner = CvsRootMappings.owner(retained, path);
              return owner != null && "CVS".equals(owner.getVcs());
            }, myUnreadable);
          }
          finally {
            progress.flush();
          }
          myTestListener.walked(List.copyOf(scanContainers), myResult.getScannedDirectories());
          // 不把读不到的子树当作空目录并发布不完整映射。
          if (myResult.getErrors() != 0) throw new IncompleteScanException(myResult.getErrors(), myResult.getFailedPaths());
          found = myResult.getRoots();
          myExpanded = CvsRootMappings.expand(retained, scanContainers, found);
        }
        Set<Path> roots = new LinkedHashSet<>();
        for (Path root : kept) {
          if (isCvsOwned(myExpanded, root)) roots.add(root);
        }
        for (Path root : found) {
          if (isCvsOwned(myExpanded, root)) roots.add(root);
        }
        List<Path> sorted = new ArrayList<>(roots);
        sorted.sort(Comparator.comparing(Path::toString));
        myRoots = List.copyOf(sorted);
        Set<Path> walked = new LinkedHashSet<>(plan.containers);
        walked.addAll(scanContainers);
        if (plan.incremental) {
          for (Path path : storedWalked) {
            if (!FindAllRootsHelper.isAtOrUnderAnyRoot(path, walked)) walked.add(path);
          }
        }
        myWalked = List.copyOf(walked);
        List<Path> fresh = new ArrayList<>(found);
        fresh.removeAll(previouslyPublished);
        refreshDiscoveredRoots(fresh.stream().filter(myRoots::contains).toList(), indicator);
        indicator.checkCanceled();
      }

      @Override
      public void onSuccess() {
        try {
          if (!isCurrent(generation) || !input.equals(currentInput())) return;
          List<VcsDirectoryMapping> expanded = myExpanded;
          if (!CvsRootScanPlanner.sameMappings(expanded, mappings)) {
            myProject.getService(CvsRootMappingHistory.class).record(mappings, expanded);
            manager.setDirectoryMappings(expanded);
          }
          else {
            expanded = mappings;
          }
          myCompleted = new Input(expanded, mappingPaths(expanded));
          mySuppressed = null;
          myFailures = 0;
          List<Path> fresh = new ArrayList<>(myRoots);
          fresh.removeAll(myPublishedRoots);
          myPublishedRoots = myRoots;
          myNewRoots = List.copyOf(fresh);
          state().store(mappings, expanded, myWalked.stream().map(Path::toString).toList(),
                        myRoots.stream().map(Path::toString).toList());
          markRootsDirty(myNewRoots);
          if (myResult == null) {
            LOG.info("CVS root discovery reused the stored result: roots=" + myRoots.size());
          }
          else {
            LOG.info("CVS root discovery completed: roots=" + myRoots.size() +
                     ", directories=" + myResult.getScannedDirectories());
          }
          myTestListener.completed(myRoots);
        }
        finally { finished(); }
      }

      @Override
      public void onCancel() { failed(); }

      @Override
      public void onThrowable(@NotNull Throwable error) {
        try {
          if (isCurrent(generation) && input.equals(currentInput()) && input.equals(myRetryInput)) {
            retryOrGiveUp(input, generation, error, activity.startedCount() != commandsBefore || activity.isBusy());
          }
          else {
            LOG.info("CVS root discovery failed for mappings that have changed since", error);
          }
        }
        finally { finished(); }
      }

      private void failed() {
        if (isCurrent(generation)) mySuppressed = input;
        finished();
      }

      private void finished() {
        myScanScheduled = false;
        myTestListener.ended();
        // 用户在扫描中改映射时，旧结果作废，自动处理最新配置。取消同一输入不自动重试。
        if (myActive && (!isCurrent(generation) || !input.equals(currentInput()))) requestScan();
      }
    });
  }

  /** LibreCVS upstream-patch: forgets the failed walks and drops a pending delayed retry; they now count for `input`. */
  private void resetRetries(Input input) {
    myRetryInput = input;
    myFailures = 0;
    myRetryDelayed = false;
    ++myRetryToken;
  }

  /**
   * LibreCVS upstream-patch: after a failed walk of `input`, retries it when no CVS command runs (when one ran during
   * the walk) or after the policy's delay, or gives up with a warning naming the paths it could not read; a given-up
   * input is not walked again until the mappings or content roots change or the project is reopened (decision 12).
   */
  private void retryOrGiveUp(@NotNull Input input, long generation, @NotNull Throwable error, boolean duringCommand) {
    myFailures++;
    CvsRootRetryPolicy.Decision decision = CvsRootRetryPolicy.afterFailure(myFailures, duringCommand);
    List<Path> failedPaths = error instanceof IncompleteScanException incomplete ? incomplete.myFailedPaths : List.of();
    switch (decision.kind()) {
      case GIVE_UP -> {
        mySuppressed = input;
        LOG.warn("CVS root discovery failed " + myFailures + " times; mappings unchanged until they or the content roots " +
                 "change or the project is reopened. Unreadable paths: " + failedPaths + "; last error: " + error);
      }
      case WHEN_IDLE -> {
        LOG.info("CVS root discovery failed while a CVS command ran; retrying when no command runs", error);
        if (CvsOperationActivity.getInstance(myProject).isBusy()) myWaitingForIdle = true;
        else requestScan();
      }
      case AFTER_DELAY -> {
        LOG.info("CVS root discovery failed; retrying in " + decision.delayMillis() / 1000 + " s", error);
        myRetryDelayed = true;
        long token = myRetryToken;
        myRetryScheduler.schedule(() -> ApplicationManager.getApplication().invokeLater(() -> {
          // A timer that fires after deactivation or a change of the mappings or content roots is dropped.
          if (token != myRetryToken || !isCurrent(generation) || !input.equals(currentInput())) return;
          myRetryDelayed = false;
          scanIfNeeded();
        }), decision.delayMillis());
      }
    }
  }

  /**
   * LibreCVS upstream-patch: the progress of a discovery walk (the directory count and the current directory). The texts
   * change at most once per 150 ms ({@link ProgressTextThrottle}); the walk flushes the last ones when it ends.
   */
  public static final class WalkProgress implements FindAllRootsHelper.ScanProgress {
    private final ProgressIndicator myIndicator;
    private final Consumer<Path> myVisit;
    private final ProgressTextThrottle myThrottle;

    /** `visit` runs for every directory; `clock` is a monotonic clock in nanoseconds. */
    public WalkProgress(@NotNull ProgressIndicator indicator, @NotNull Consumer<Path> visit, @NotNull LongSupplier clock) {
      myIndicator = indicator;
      myVisit = visit;
      myThrottle = new ProgressTextThrottle(clock);
    }

    @Override
    public void checkCanceled() { myIndicator.checkCanceled(); }

    @Override
    public void onDirectory(@NotNull Path directory, int count, int roots) {
      myThrottle.update(() -> {
        myIndicator.setText(CvsBundle.message("progress.text.discovering.cvs.roots", count, roots));
        myIndicator.setText2(directory.toString());
      });
      myVisit.accept(directory);
    }

    /** Shows the texts of the last directory when they are still pending. */
    public void flush() { myThrottle.flush(); }
  }

  /** LibreCVS upstream-patch: a walk that could not read part of the tree; nothing of it is published. */
  private static final class IncompleteScanException extends IllegalStateException {
    private final List<Path> myFailedPaths;

    IncompleteScanException(int errors, @NotNull List<Path> failedPaths) {
      super("Incomplete CVS root scan: " + errors + " unreadable, first " + failedPaths);
      myFailedPaths = failedPaths;
    }
  }

  /** LibreCVS upstream-patch: what a discovery depends on: the mappings and the walk containers they give. */
  private record Input(@NotNull List<VcsDirectoryMapping> mappings, @NotNull Set<Path> containers) { }

  private @NotNull Input currentInput() {
    List<VcsDirectoryMapping> mappings = List.copyOf(ProjectLevelVcsManager.getInstance(myProject).getDirectoryMappings());
    return new Input(mappings, mappingPaths(mappings));
  }

  private static boolean isCvsOwned(@NotNull List<VcsDirectoryMapping> mappings, @NotNull Path root) {
    VcsDirectoryMapping owner = CvsRootMappings.owner(mappings, root);
    return owner != null && "CVS".equals(owner.getVcs());
  }

  private @NotNull CvsRootDiscoveryState state() {
    return myProject.getService(CvsRootDiscoveryState.class);
  }

  private @NotNull Set<Path> mappingPaths(List<VcsDirectoryMapping> mappings) {
    Set<Path> paths = new LinkedHashSet<>();
    for (VcsDirectoryMapping mapping : mappings) {
      if (!"CVS".equals(mapping.getVcs())) continue;
      if (mapping.isDefaultMapping()) {
        if (myProject.getBasePath() != null) paths.add(Path.of(myProject.getBasePath()).toAbsolutePath().normalize());
        for (VirtualFile root : ProjectRootManager.getInstance(myProject).getContentRoots()) {
          paths.add(Path.of(root.getPath()).toAbsolutePath().normalize());
        }
      }
      else paths.add(Path.of(mapping.getDirectory()).toAbsolutePath().normalize());
    }
    return Collections.unmodifiableSet(paths);
  }

  private static void refreshDiscoveredRoots(List<Path> roots, ProgressIndicator indicator) {
    indicator.setIndeterminate(false);
    for (int i = 0; i < roots.size(); i++) {
      indicator.checkCanceled();
      Path root = roots.get(i);
      indicator.setText(CvsBundle.message("progress.text.refreshing.cvs.roots", i + 1, roots.size()));
      indicator.setText2(root.toString());
      VirtualFile file = LocalFileSystem.getInstance().refreshAndFindFileByPath(toVfsPath(root));
      if (file == null || !file.isValid() || !file.isDirectory()) {
        throw new IllegalStateException("Discovered CVS root disappeared: " + root);
      }
      indicator.setFraction((i + 1.0) / roots.size());
    }
  }

  private void markRootsDirty(List<Path> roots) {
    if (roots.isEmpty()) return;
    myTestListener.markedDirty(roots);
    VcsDirtyScopeManager dirty = VcsDirtyScopeManager.getInstance(myProject);
    for (Path path : roots) {
      VirtualFile root = LocalFileSystem.getInstance().findFileByPath(toVfsPath(path));
      if (root != null && root.isValid()) dirty.dirDirtyRecursively(root);
    }
  }

  private boolean isCurrent(long generation) {
    return myActive && !myProject.isDisposed() && generation == myGeneration;
  }

  private static String toVfsPath(Path path) {
    return FileUtil.toSystemIndependentName(path.toString());
  }
}
