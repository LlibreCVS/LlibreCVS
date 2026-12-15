/*
 * Copyright 2000-2011 JetBrains s.r.o.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.intellij.cvsSupport2.checkinProject;

import com.intellij.CvsBundle;
import com.intellij.cvsSupport2.CvsUtil;
import com.intellij.cvsSupport2.application.CvsEntriesManager;
import com.intellij.cvsSupport2.config.CvsConfiguration;
import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutor;
import com.intellij.cvsSupport2.cvsExecution.DefaultCvsOperationExecutorCallback;
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler;
import com.intellij.cvsSupport2.cvshandlers.CvsHandler;
import com.intellij.history.LocalHistory;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.MessageType;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.openapi.vcs.FilePath;
import com.intellij.openapi.vcs.VcsException;
import com.intellij.openapi.vcs.changes.Change;
import com.intellij.openapi.vcs.changes.ChangesUtil;
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager;
import com.intellij.openapi.vcs.rollback.DefaultRollbackEnvironment;
import com.intellij.openapi.vcs.rollback.RollbackProgressListener;
import com.intellij.openapi.vcs.ui.VcsBalloonProblemNotifier;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;
import org.netbeans.lib.cvsclient.admin.Entry;
import org.netbeans.lib.cvsclient.connection.ConnectionSettings;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * @author yole
 */
public class CvsRollbackEnvironment extends DefaultRollbackEnvironment {

  private static final Logger LOG = Logger.getInstance(CvsRollbackEnvironment.class);
  private final Project myProject;

  public CvsRollbackEnvironment(final Project project) {
    myProject = project;
  }

  @Override
  public void rollbackChanges(List<? extends Change> changes, final List<VcsException> vcsExceptions, @NotNull final RollbackProgressListener listener) {
    listener.determinate();
    final List<FilePath> repositoryRestores = new ArrayList<>();
    for (Change change : changes) {
      listener.checkCanceled();
      final FilePath filePath = ChangesUtil.getFilePath(change);
      listener.accept(change);
      final VirtualFile parent = filePath.getVirtualFileParent();
      final String name = filePath.getName();

      switch (change.getType()) {
        case DELETED:
          if (!restoreFileFromLocalBase(myProject, filePath, parent, name, vcsExceptions)) {
            repositoryRestores.add(filePath);
          }
          break;

        case MODIFICATION:
          if (!restoreFileFromLocalBase(myProject, filePath, parent, name, vcsExceptions)) {
            repositoryRestores.add(filePath);
          }
          break;

        case MOVED:
        case NEW:
          removeEntry(filePath, vcsExceptions);
          break;
      }
    }
    scheduleRepositoryRestore(repositoryRestores);
  }

  @Override
  public void rollbackMissingFileDeletion(List<? extends FilePath> filePaths, List<? super VcsException> exceptions, RollbackProgressListener listener) {
    listener.determinate();
    listener.accept(filePaths);
    listener.checkCanceled();
    final List<FilePath> repositoryRestores = new ArrayList<>();
    for (FilePath filePath : filePaths) {
      final VirtualFile parent = filePath.getVirtualFileParent();
      if (parent == null) {
        addRollbackError(filePath, CvsBundle.message("message.error.rollback.parent.unavailable"), null, exceptions);
        continue;
      }
      final Entry entry = CvsEntriesManager.getInstance().getEntryFor(parent, filePath.getName());
      if (entry == null || entry.getRevision() == null || entry.getRevision().isEmpty()) {
        addRollbackError(filePath, CvsBundle.message("message.error.rollback.entry.missing"), null, exceptions);
        continue;
      }
      repositoryRestores.add(filePath);
    }
    scheduleRepositoryRestore(repositoryRestores);
  }

  /**
   * @return {@code true} when the file was restored locally or cannot be restored; {@code false} when a
   * repository-backed restore must be scheduled.
   */
  private static boolean restoreFileFromLocalBase(@NotNull Project project,
                                                  @NotNull FilePath filePath,
                                                  VirtualFile parent,
                                                  @NotNull String name,
                                                  @NotNull List<? super VcsException> exceptions) {
    if (parent == null) {
      addRollbackError(filePath, CvsBundle.message("message.error.rollback.parent.unavailable"), null, exceptions);
      return true;
    }

    final Entry entry = CvsEntriesManager.getInstance().getEntryFor(parent, name);
    if (entry == null || entry.getRevision() == null || entry.getRevision().isEmpty()) {
      addRollbackError(filePath, CvsBundle.message("message.error.rollback.entry.missing"), null, exceptions);
      return true;
    }

    try {
      final boolean makeReadOnly = CvsConfiguration.getInstance(project).MAKE_NEW_FILES_READONLY;
      if (CvsUtil.restoreFileFromCachedContentOrThrow(parent, name, entry.getRevision(), makeReadOnly)) {
        return true;
      }
      if (restoreFileFromLocalHistory(parent, name, entry, makeReadOnly)) {
        return true;
      }
    }
    catch (IOException e) {
      addRollbackError(filePath, CvsBundle.message("message.error.rollback.cache.restore", e.getMessage()), e, exceptions);
      return true;
    }
    return false;
  }

  /**
   * LibreCVS upstream-patch: restores one modified file without the server, the way Rollback does it first.
   *
   * @return {@code true} when the file was restored locally or cannot be restored (the reason is added to
   * {@code exceptions}); {@code false} when Rollback queues a repository restore for it.
   */
  public static boolean restoreLocally(@NotNull Project project,
                                       @NotNull FilePath filePath,
                                       @NotNull List<? super VcsException> exceptions) {
    return restoreFileFromLocalBase(project, filePath, filePath.getVirtualFileParent(), filePath.getName(), exceptions);
  }

  /**
   * LibreCVS upstream-patch: the second local source of Rollback, the one the diff already uses: the content Local
   * History holds for the time stamp of the CVS/Entries line, i.e. the file as CVS left it. Not for the result of a
   * merge, whose Entries line does not describe the file's base content, and not when Local History holds more than
   * one content for that second (an edit saved in the second CVS wrote the file): the base cannot be told apart then.
   *
   * @return {@code false} when Local History has no such content, or more than one.
   */
  private static boolean restoreFileFromLocalHistory(@NotNull VirtualFile parent,
                                                     @NotNull String name,
                                                     @NotNull Entry entry,
                                                     boolean makeReadOnly) throws IOException {
    final Date entryDate = entry.getLastModified();
    if (entry.isResultOfMerge() || entryDate == null) return false;
    final VirtualFile virtualFile = parent.findChild(name);
    if (virtualFile == null || virtualFile.isDirectory()) return false;
    final long entryTime = entryDate.getTime();
    final Set<Long> matches = new HashSet<>();
    final int[] matchCount = {0};
    LocalHistory.getInstance().getByteContent(virtualFile, timestamp -> {
      if (Math.abs(timestamp - entryTime) < 1000) {
        matches.add(timestamp);
        matchCount[0]++;
      }
      return false;
    });
    if (matchCount[0] != 1) return false;
    final byte[] content = LocalHistory.getInstance().getByteContent(virtualFile, matches::contains);
    if (content == null) return false;

    final File file = new File(parent.getPath(), name);
    if (!file.canWrite() && !file.setWritable(true)) {
      throw new IOException("Cannot make restore target writable: " + file);
    }
    FileUtil.writeToFile(file, content);
    if (!file.setLastModified(entryTime)) {
      LOG.warn("Cannot restore timestamp for " + file);
    }
    if (makeReadOnly && !file.setWritable(false)) {
      throw new IOException("Cannot make restored file read-only: " + file);
    }
    return true;
  }

  /**
   * LibreCVS upstream-patch: what the user is told when the repository restore of Rollback failed: the first error,
   * how many more there are, and for a failure to connect what to do. The IDE log has every error in full.
   */
  public static @NotNull String restoreFailureText(@NotNull List<? extends VcsException> failures) {
    final VcsException first = failures.isEmpty() ? null : failures.get(0);
    final String message = first == null ? null : first.getMessage();
    final StringBuilder text = new StringBuilder(CvsBundle.message(
      "message.rollback.remote.failed.cause",
      message == null || message.isBlank() ? CvsBundle.message("message.error.rollback.unknown") : message.strip()));
    if (failures.size() > 1) {
      text.append(' ').append(CvsBundle.message("message.rollback.remote.failed.more", failures.size() - 1));
    }
    if (first != null && hasCause(first, SocketTimeoutException.class)) {
      text.append(' ').append(CvsBundle.message("message.rollback.remote.failed.timeout",
                                                ConnectionSettings.MAX_CONNECT_TIMEOUT_MILLIS / 1000));
    }
    if (first != null && isConnectionFailure(first)) {
      text.append(' ').append(CvsBundle.message("message.rollback.remote.failed.connection"));
    }
    return text.toString();
  }

  private static boolean isConnectionFailure(@NotNull Throwable failure) {
    return hasCause(failure, SocketTimeoutException.class) || hasCause(failure, ConnectException.class) ||
           hasCause(failure, NoRouteToHostException.class) || hasCause(failure, UnknownHostException.class);
  }

  private static boolean hasCause(@NotNull Throwable failure, @NotNull Class<? extends Throwable> type) {
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < 10; depth++) {
      if (type.isInstance(cause)) return true;
      cause = cause.getCause();
    }
    return false;
  }

  private static void removeEntry(@NotNull FilePath filePath, @NotNull List<? super VcsException> exceptions) {
    try {
      CvsUtil.removeEntryForOrThrow(filePath.getIOFile());
    }
    catch (IOException | RuntimeException e) {
      addRollbackError(filePath, CvsBundle.message("message.error.rollback.entry.remove", e.getMessage()), e, exceptions);
    }
  }

  private void scheduleRepositoryRestore(@NotNull List<? extends FilePath> requestedFiles) {
    final FilePath[] files = new LinkedHashSet<>(requestedFiles).toArray(new FilePath[0]);
    if (files.length == 0) return;

    // IDEA 232 executes the generic RollbackEnvironment inside an explicitly non-cancelable progress section.
    // Queue repository I/O after that callback returns so it gets its own cancellable background indicator and
    // cannot trap the user in the stock Rollback dialog.
    ApplicationManager.getApplication().invokeLater(() -> {
      if (myProject.isDisposed()) return;

      final CvsHandler handler = CommandCvsHandler.createRestoreFilesHandler(
        files, CvsConfiguration.getInstance(myProject));
      final CvsOperationExecutor executor = new CvsOperationExecutor(myProject, ModalityState.NON_MODAL);
      executor.setIsQuietOperation(true);
      executor.setShowErrors(false);
      VcsBalloonProblemNotifier.showOverChangesView(
        myProject, CvsBundle.message("message.rollback.remote.queued", files.length), MessageType.INFO);
      executor.performActionSync(handler, new DefaultCvsOperationExecutorCallback() {
        @Override
        public void executionFinished(boolean successfully) {
          refreshAfterRepositoryRestore(files);
          if (myProject.isDisposed()) return;
          if (executor.getResult().isCanceled()) {
            VcsBalloonProblemNotifier.showOverChangesView(
              myProject, CvsBundle.message("message.rollback.remote.canceled"), MessageType.WARNING);
          }
          else if (!restoreFailures(handler).isEmpty()) {
            for (VcsException error : handler.getErrorsExceptAborted()) {
              if (error.isWarning()) LOG.info(error.getMessage());
              else LOG.warn(error);
            }
            VcsBalloonProblemNotifier.showOverChangesView(
              myProject,
              restoreFailureText(restoreFailures(handler)),
              MessageType.ERROR);
          }
          else {
            for (VcsException warning : handler.getErrorsExceptAborted()) {
              LOG.info(warning.getMessage());
            }
            VcsBalloonProblemNotifier.showOverChangesView(
              myProject, CvsBundle.message("message.rollback.remote.completed", files.length), MessageType.INFO);
          }
        }
      });
    }, ModalityState.NON_MODAL);
  }

  /**
   * LibreCVS upstream-patch: what Rollback reports as failed restores of the files a restore handler ran on: errors
   * only, since a server warning such as "cvs update: warning: `X' was lost" comes with a successful restore.
   */
  public static @NotNull List<VcsException> restoreFailures(@NotNull CvsHandler handler) {
    final List<VcsException> failures = new ArrayList<>();
    for (VcsException error : handler.getErrorsExceptAborted()) {
      if (!error.isWarning()) failures.add(error);
    }
    return failures;
  }

  private void refreshAfterRepositoryRestore(@NotNull FilePath[] files) {
    final VcsDirtyScopeManager dirtyScopeManager = VcsDirtyScopeManager.getInstance(myProject);
    final LinkedHashSet<VirtualFile> parents = new LinkedHashSet<>();
    for (FilePath file : files) {
      final VirtualFile parent = file.getVirtualFileParent();
      if (parent != null && parent.isValid()) {
        parents.add(parent);
      }
      dirtyScopeManager.fileDirty(file);
    }
    for (VirtualFile parent : parents) {
      parent.refresh(true, false);
    }
  }

  private static void addRollbackError(@NotNull FilePath filePath,
                                       String detail,
                                       Throwable cause,
                                       @NotNull List<? super VcsException> exceptions) {
    final String safeDetail = detail == null || detail.isBlank() ?
                              CvsBundle.message("message.error.rollback.unknown") : detail;
    final String message = CvsBundle.message("message.error.rollback.failed", filePath.getPath(), safeDetail);
    exceptions.add(cause == null ? new VcsException(message) : new VcsException(message, cause));
  }
}
