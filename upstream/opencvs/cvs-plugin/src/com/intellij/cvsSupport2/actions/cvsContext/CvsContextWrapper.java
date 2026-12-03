/*
 * Copyright 2000-2009 JetBrains s.r.o.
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
package com.intellij.cvsSupport2.actions.cvsContext;

import com.intellij.cvsSupport2.CvsVcs2;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.DataContext;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vcs.FilePath;
import com.intellij.openapi.vcs.ProjectLevelVcsManager;
import com.intellij.openapi.vcs.VcsDataKeys;
import com.intellij.openapi.vcs.actions.VcsContextUtil;
import com.intellij.openapi.vcs.changes.Change;
import com.intellij.openapi.vcs.changes.ChangeList;
import com.intellij.openapi.vcs.ui.Refreshable;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.util.Arrays;
import java.util.Collection;

/**
 * author: lesya
 */
// LibreCVS upstream-patch: reads the action's data itself, as the platform's VcsContextWrapper (which goes with the
// VcsContext interface scheduled for removal) does: project and editor from the common keys, changes and change lists
// from the VCS keys, files and file paths through the platform's public VcsContextUtil.
public class CvsContextWrapper implements CvsContext {

  private final DataContext myContext;
  private final int myModifiers;
  private final String myPlace;
  private final String myActionName;

  private CvsContextWrapper(AnActionEvent actionEvent) {
    myContext = actionEvent.getDataContext();
    myModifiers = actionEvent.getModifiers();
    myPlace = actionEvent.getPlace();
    myActionName = actionEvent.getPresentation().getText();
  }

  public static CvsContext createCachedInstance(AnActionEvent event) {
    return new CachedCvsContext(new CvsContextWrapper(event));
  }

  public static CvsContext createInstance(AnActionEvent event) {
    return new CvsContextWrapper(event);
  }

  @Override
  public boolean cvsIsActive() {
    Project project = getProject();
    if (project == null) return false;
    return ProjectLevelVcsManager.getInstance(project).checkAllFilesAreUnder(CvsVcs2.getInstance(project), getSelectedFiles());
  }

  @Override
  public String getActionName() {
    return myActionName;
  }

  @Override
  public Collection<String> getDeletedFileNames() {
    return CvsDataKeys.DELETED_FILE_NAMES.getData(myContext);
  }

  @Override
  public CvsLightweightFile[] getSelectedLightweightFiles() {
    CvsLightweightFile[] files = CvsDataKeys.CVS_LIGHT_FILES.getData(myContext);
    if (files == null || files.length <= 0) {
      return null;
    }
    return files;
  }

  @Override
  public @Nullable Project getProject() {
    return CommonDataKeys.PROJECT.getData(myContext);
  }

  @Override
  public @Nullable VirtualFile getSelectedFile() {
    return VcsContextUtil.selectedFilesIterable(myContext).first();
  }

  @Override
  public VirtualFile @NotNull [] getSelectedFiles() {
    return VcsContextUtil.selectedFilesIterable(myContext).toList().toArray(VirtualFile.EMPTY_ARRAY);
  }

  @Override
  public Editor getEditor() {
    return CommonDataKeys.EDITOR.getData(myContext);
  }

  @Override
  public Collection<VirtualFile> getSelectedFilesCollection() {
    return Arrays.asList(getSelectedFiles());
  }

  @Override
  public File[] getSelectedIOFiles() {
    return Arrays.stream(getSelectedFilePaths()).map(FilePath::getIOFile).toArray(File[]::new);
  }

  @Override
  public int getModifiers() {
    return myModifiers;
  }

  @Override
  public Refreshable getRefreshableDialog() {
    return Refreshable.PANEL_KEY.getData(myContext);
  }

  @Override
  public String getPlace() {
    return myPlace;
  }

  @Override
  public File getSelectedIOFile() {
    FilePath path = getSelectedFilePath();
    return path == null ? null : path.getIOFile();
  }

  @Override
  public FilePath @NotNull [] getSelectedFilePaths() {
    return VcsContextUtil.selectedFilePathsIterable(myContext).toList().toArray(new FilePath[0]);
  }

  @Override
  public @Nullable FilePath getSelectedFilePath() {
    return VcsContextUtil.selectedFilePathsIterable(myContext).first();
  }

  @Override
  public ChangeList @Nullable [] getSelectedChangeLists() {
    return VcsDataKeys.CHANGE_LISTS.getData(myContext);
  }

  @Override
  public Change @Nullable [] getSelectedChanges() {
    return VcsDataKeys.CHANGES.getData(myContext);
  }
}
