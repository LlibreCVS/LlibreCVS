// Copyright 2000-2019 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package com.intellij.cvsSupport2.checkinProject;

import com.intellij.CvsBundle;
import com.intellij.cvsSupport2.CvsUtil;
import com.intellij.cvsSupport2.actions.AddFileOrDirectoryAction;
import com.intellij.cvsSupport2.actions.RemoveLocallyFileOrDirectoryAction;
import com.intellij.cvsSupport2.config.CvsConfiguration;
import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutor;
import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutorCallback;
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler;
import com.intellij.cvsSupport2.cvshandlers.CvsHandler;
import com.intellij.openapi.application.ApplicationNamesInfo;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.MessageType;
import com.intellij.openapi.util.NlsContexts;
import com.intellij.openapi.util.NlsSafe;
import com.intellij.openapi.vcs.CheckinProjectPanel;
import com.intellij.openapi.vcs.FilePath;
import com.intellij.openapi.vcs.VcsException;
import com.intellij.openapi.vcs.changes.Change;
import com.intellij.openapi.vcs.changes.ChangesUtil;
import com.intellij.openapi.vcs.changes.CommitContext;
import com.intellij.openapi.vcs.changes.ContentRevision;
import com.intellij.openapi.vcs.checkin.CheckinEnvironment;
import com.intellij.openapi.vcs.ui.RefreshableOnComponent;
import com.intellij.openapi.vcs.ui.VcsBalloonProblemNotifier;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.util.*;

/**
 * author: lesya
 */
public class CvsCheckinEnvironment implements CheckinEnvironment {

  private final Project myProject;

  public CvsCheckinEnvironment(Project project) {
    myProject = project;
  }

  @Nullable
  @Override
  public RefreshableOnComponent createCommitOptions(@NotNull CheckinProjectPanel commitPanel, @NotNull CommitContext commitContext) {
    return null;
    // TODO: shall these options be available elsewhere?
    /*return new CvsProjectAdditionalPanel(panel, myProject);*/
  }

  @Override
  public String getDefaultMessageFor(FilePath @NotNull [] filesToCheckin) {
    if (filesToCheckin.length != 1) {
      return null;
    }
    return CvsUtil.getTemplateFor(filesToCheckin[0]);
  }

  @Override
  public String getHelpId() {
    return "cvs.commitProject";
  }

  @Override
  public String getCheckinOperationName() {
    return CvsBundle.message("operation.name.checkin.project");
  }


  @Override
  public List<VcsException> commit(@NotNull List<? extends Change> changes,
                                      @NotNull @NlsSafe String commitMessage,
                                      @NotNull CommitContext commitContext,
                                      @NotNull Set<? super @NlsContexts.DetailedDescription String> feedback) {
    final Collection<FilePath> filesList = ChangesUtil.getPaths(changes);
    FilePath[] files = filesList.toArray(new FilePath[0]);
    final CvsOperationExecutor executor = new CvsOperationExecutor(myProject);
    executor.setShowErrors(false);

    final List<File> dirsToPrune = new ArrayList<>();
    for(Change c: changes) {
      if (c.getType() == Change.Type.DELETED) {
        final ContentRevision contentRevision = c.getBeforeRevision();
        assert contentRevision != null;
        final FilePath path = contentRevision.getFile();
        final FilePath parentPath = path.getParentPath();
        if (parentPath != null) {
          dirsToPrune.add(parentPath.getIOFile());
        }
      }
    }

    final CvsConfiguration cvsConfiguration = CvsConfiguration.getInstance(myProject);

    // LibreCVS upstream-patch: the current week's tag replaces the tag-after-commit name and is always moved.
    final boolean weekTag = cvsConfiguration.TAG_WITH_CURRENT_WEEK;
    final String tagName = weekTag ? by.devlab.cvs.tagging.WeekTag.current() : cvsConfiguration.TAG_AFTER_PROJECT_COMMIT_NAME;
    CvsHandler handler = CommandCvsHandler.createCommitHandler(
      files,
      commitMessage,
      CvsBundle.message("operation.name.commit.file", files.length),
      cvsConfiguration.MAKE_NEW_FILES_READONLY, myProject,
      weekTag || cvsConfiguration.TAG_AFTER_PROJECT_COMMIT,
      tagName,
      weekTag || cvsConfiguration.OVERRIDE_EXISTING_TAG_FOR_PROJECT,
      dirsToPrune);

    executor.performActionSync(handler, CvsOperationExecutorCallback.EMPTY);
    // LibreCVS upstream-patch: a root in offline mode sends nothing and reports nothing; say so instead of success.
    by.devlab.cvs.errors.OfflineRoots.report(executor.getResult(), files);
    // LibreCVS upstream-patch: the Repository view shows the tag on the new revisions at once (repository-tags).
    if ((weekTag || cvsConfiguration.TAG_AFTER_PROJECT_COMMIT) && executor.hasNoErrors()) {
      by.devlab.cvs.history.CommitTags.committed(
        myProject, files, tagName,
        weekTag || cvsConfiguration.OVERRIDE_EXISTING_TAG_FOR_PROJECT);
    }
    return executor.getResult().getErrorsAndWarnings();
  }

  @Override
  public @Nullable List<VcsException> scheduleMissingFileForDeletion(@NotNull List<? extends FilePath> files) {
    for (FilePath file : files) {
      if (file.isDirectory()) {
        VcsBalloonProblemNotifier.showOverChangesView(myProject,
                                                      CvsBundle.message("warning.locally.deleted.directories.cannot.be.removed",
                                                                        ApplicationNamesInfo.getInstance().getFullProductName()),
                                                      MessageType.WARNING);
        break;
      }
    }
    final CvsHandler handler = RemoveLocallyFileOrDirectoryAction.getDefaultHandler(myProject, ChangesUtil.filePathsToFiles(files));
    final CvsOperationExecutor executor = new CvsOperationExecutor(myProject);
    executor.performActionSync(handler, CvsOperationExecutorCallback.EMPTY);
    return Collections.emptyList();
  }

  @Override
  public @Nullable List<VcsException> scheduleUnversionedFilesForAddition(@NotNull List<? extends VirtualFile> files) {
    final CvsHandler handler = AddFileOrDirectoryAction.getDefaultHandler(myProject, VfsUtil.toVirtualFileArray(files));
    final CvsOperationExecutor executor = new CvsOperationExecutor(myProject);
    executor.performActionSync(handler, CvsOperationExecutorCallback.EMPTY);
    return Collections.emptyList();
  }

  @Override
  public boolean isRefreshAfterCommitNeeded() {
    return true;
  }
}
