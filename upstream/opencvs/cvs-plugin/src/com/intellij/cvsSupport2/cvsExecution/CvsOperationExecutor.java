/*
 * Copyright 2000-2015 JetBrains s.r.o.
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
package com.intellij.cvsSupport2.cvsExecution;

import by.devlab.cvs.errors.CvsErrorPresenter;
import com.intellij.CvsBundle;
import com.intellij.cvsSupport2.CvsResultEx;
import com.intellij.cvsSupport2.config.CvsConfiguration;
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler;
import com.intellij.cvsSupport2.cvshandlers.CvsHandler;
import com.intellij.cvsSupport2.ui.CvsTabbedWindow;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.cvsIntegration.CvsResult;
import com.intellij.openapi.progress.*;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.vcs.VcsException;
import com.intellij.openapi.wm.StatusBar;
import com.intellij.pom.NonNavigatable;
import com.intellij.util.text.DateFormatUtil;
import com.intellij.util.ui.ErrorTreeView;
import com.intellij.util.ui.MessageCategory;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * author: lesya
 */
public class CvsOperationExecutor {
  private final CvsResultEx myResult = new CvsResultEx();

  private final boolean myShowProgress;
  private final Project myProject;
  private final ModalityContext myExecutor;
  private boolean myShowErrors = true;
  private boolean myIsQuietOperation = false;
  @Nullable private final CvsConfiguration myConfiguration;

  public CvsOperationExecutor(boolean showProgress, Project project, ModalityState modalityState) {
    myProject = project;
    myShowProgress = showProgress;
    myExecutor = new ModalityContextImpl(modalityState);
    myConfiguration = project != null ? CvsConfiguration.getInstance(project) : null;
  }

  public CvsOperationExecutor(boolean showProgress, Project project, ModalityContext modalityContext) {
    myProject = project;
    myShowProgress = showProgress;
    myExecutor = modalityContext;
    myConfiguration = project != null ? CvsConfiguration.getInstance(project) : null;
  }

  public CvsOperationExecutor(Project project) {
    this(true, project, ModalityState.defaultModalityState());
  }

  public CvsOperationExecutor(Project project, ModalityState modalityState) {
    this(true, project, modalityState);
  }

  public void performActionSync(final CvsHandler handler, final CvsOperationExecutorCallback callback) {
    final CvsTabbedWindow tabbedWindow = myIsQuietOperation ? null : openTabbedWindow(handler);
    // LibreCVS upstream-patch: the login of a quiet operation asks for the password less readily.
    if (handler instanceof CommandCvsHandler) ((CommandCvsHandler)handler).setQuiet(myIsQuietOperation);

    final AtomicBoolean finishInvoked = new AtomicBoolean();
    // LibreCVS upstream-patch: the command counts as running for root discovery until one of the exit paths below ends
    // it (design decision 11): finish, the background task's throwable path, a synchronous run the user canceled, or a
    // failure of the inline run. The handle counts only its first end.
    final CvsOperationActivity.Handle activity = CvsOperationActivity.begin(myProject);
    final Runnable finish = () -> {
      if (!finishInvoked.compareAndSet(false, true)) return;
      try {
        // LibreCVS upstream-patch: every error of the command is rewritten into its user-oriented form here, so the
        // result, the "CVS Error" dialog and the error tab all show it (CvsErrorPresenter).
        final List<VcsException> errors = CvsErrorPresenter.INSTANCE.userOriented(handler.getErrorsExceptAborted());
        myResult.addAllErrors(errors);
        handler.finish();
        if (myProject == null || !myProject.isDisposed()) {
          showErrors(handler, tabbedWindow, errors);
        }
      }
      finally {
        try {
          if (myResult.finishedUnsuccessfully(handler)) {
            callback.executionFinished(false);
          }
          else {
            if (handler.getErrors().isEmpty()) callback.executionFinishedSuccessfully();
            callback.executionFinished(true);
          }
        }
        finally {
          activity.end();
          if (myProject != null && handler != CvsHandler.NULL) {
            ApplicationManager.getApplication().invokeLater(() -> StatusBar.Info.set(getStatusMessage(handler), myProject));
          }
        }
      }
    };

    final Runnable cvsAction = () -> {
      try {
        if (handler == CvsHandler.NULL) return;
        setText(CvsBundle.message("progress.text.preparing.for.login"));

        handler.beforeLogin();

        if (myResult.finishedUnsuccessfully(handler)) return;

        setText(CvsBundle.message("progress.text.preparing.for.action", handler.getTitle()));

        handler.run(myProject, myExecutor);
        myResult.finishedUnsuccessfully(handler);
      }
      catch (ProcessCanceledException ex) {
        myResult.setIsCanceled();
      }
      finally {
        callback.executeInProgressAfterAction(myExecutor);
      }
    };

    final ExecutionPath forced = ourForcedPath;
    try {
      if (forced == null ? doNotShowProgress() : forced == ExecutionPath.INLINE) {
        try {
          cvsAction.run();
          if (myIsQuietOperation) {
            finish.run();
          } else {
            myExecutor.runInDispatchThread(finish, myProject);
          }
        }
        finally {
          activity.end();
        }
      }
      else {
        PerformInBackgroundOption backgroundOption = forced == ExecutionPath.SYNCHRONOUS ? null : handler.getBackgroundOption(myProject);
        if (forced == ExecutionPath.BACKGROUND && backgroundOption == null) backgroundOption = PerformInBackgroundOption.ALWAYS_BACKGROUND;
        if (backgroundOption != null) {
          final Task.Backgroundable task = new Task.Backgroundable(myProject, handler.getTitle(), handler.canBeCanceled(), backgroundOption) {
            @Override
            public void run(@NotNull final ProgressIndicator indicator) {
              cvsAction.run();
            }

            @Override
            public void onSuccess() {
              finish.run();
            }

            @Override
            public void onCancel() {
              // A canceled CVS command can already have updated part of the working copy. Always run handler cleanup
              // so Entries metadata is reconciled and completion callbacks can refresh the affected files.
              finish.run();
            }

            @Override
            public void onThrowable(@NotNull Throwable error) {
              activity.end();
              super.onThrowable(error);
            }
          };
          ProgressManager.getInstance().run(task);
        }
        else {
          if (ProgressManager.getInstance().runProcessWithProgressSynchronously(cvsAction, handler.getTitle(), handler.canBeCanceled(), myProject)) {
            finish.run();
          }
          else {
            activity.end();
          }
        }
      }
    }
    catch (RuntimeException | Error e) {
      activity.end();
      throw e;
    }
  }

  /** LibreCVS upstream-patch: the ways {@link #performActionSync} runs a command, for tests (design decision 20). */
  @TestOnly
  public enum ExecutionPath { INLINE, BACKGROUND, SYNCHRONOUS }

  private static volatile ExecutionPath ourForcedPath;

  /** Makes {@link #performActionSync} take `path` (in unit tests it otherwise always runs inline) until `parent` is disposed. */
  @TestOnly
  public static void forcePathForTests(@NotNull ExecutionPath path, @NotNull Disposable parent) {
    ourForcedPath = path;
    Disposer.register(parent, () -> ourForcedPath = null);
  }

  private static void setText(String text) {
    ProgressIndicator progressIndicator = ProgressManager.getInstance().getProgressIndicator();
    if (progressIndicator != null) {
      progressIndicator.setText(text);
    }
  }

  private boolean doNotShowProgress() {
    return isInProgress() || isInTestMode() || !myShowProgress || !ApplicationManager.getApplication().isDispatchThread();
  }

  private static boolean isInTestMode() {
    return ApplicationManager.getApplication().isUnitTestMode();
  }

  private static boolean isInProgress() {
    return ProgressManager.getInstance().getProgressIndicator() != null;
  }

  protected void showErrors(final CvsHandler handler, final CvsTabbedWindow tabbedWindow, final List<VcsException> errors) {
    if (!myShowErrors || myIsQuietOperation) return;
    if (tabbedWindow == null) {
      if (errors.isEmpty()) return;
      final List<String> messages = new ArrayList<>();
      for (VcsException error : errors) {
        if (! StringUtil.isEmptyOrSpaces(error.getMessage())) {
          messages.add(error.getMessage());
        }
      }
      final String errorMessage = StringUtil.join(messages, "\n");
      Messages.showErrorDialog(errorMessage, CvsBundle.message("error.title.cvs.error"));
      return;
    }
    if (!errors.isEmpty()) {
      ErrorTreeView errorTreeView = tabbedWindow.getErrorsTreeView();
      for (final VcsException exception : errors) {
        final String groupName = DateFormatUtil.formatDateTime(System.currentTimeMillis()) + ' ' + handler.getTitle();
        if (exception.isWarning()) {
          errorTreeView.addMessage(MessageCategory.WARNING, CvsErrorPresenter.INSTANCE.treeLines(exception), groupName, NonNavigatable.INSTANCE,
                                   null, null, exception);
        } else {
          errorTreeView.addMessage(MessageCategory.ERROR, CvsErrorPresenter.INSTANCE.treeLines(exception), groupName, NonNavigatable.INSTANCE,
                                   null, null, exception);
        }
      }
    }
  }

  private static String getStatusMessage(final CvsHandler handler) {
    final String actionName = handler.getTitle();
    if (handler.getErrors().isEmpty()) {
      return CvsBundle.message("status.text.action.completed", actionName);
    } else {
      return CvsBundle.message("status.text.action.completed.with.errors", actionName);
    }
  }

  @Nullable
  public CvsTabbedWindow openTabbedWindow(final CvsHandler output) {
    if (ApplicationManager.getApplication().isUnitTestMode()) return null;
    if (myProject != null && myProject.isDefault()) return null;
    if (myProject != null) {
      if (myConfiguration != null && myConfiguration.SHOW_OUTPUT && !myIsQuietOperation) {
        ApplicationManager.getApplication().invokeAndWait(() -> connectToOutput(output));
      }
      if (!myProject.isDisposed()) {
        return CvsTabbedWindow.getInstance(myProject);
      }
    }
    return null;
  }

  private void connectToOutput(CvsHandler output) {
    output.connectToOutputView(CvsTabbedWindow.getInstance(myProject).getOutput(), myProject);
  }

  public VcsException getFirstError() {
    return myResult.composeError();
  }

  public boolean hasNoErrors() {
    return !myResult.hasErrors();
  }

  public CvsResult getResult() {
    return myResult;
  }

  public void setShowErrors(boolean showErrors) {
    myShowErrors = showErrors;
  }

  public void setIsQuietOperation(final boolean isQuietOperation) {
    myIsQuietOperation = isQuietOperation;
  }
}
