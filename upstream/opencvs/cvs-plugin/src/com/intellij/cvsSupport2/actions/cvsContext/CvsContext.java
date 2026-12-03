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

import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vcs.FilePath;
import com.intellij.openapi.vcs.changes.Change;
import com.intellij.openapi.vcs.changes.ChangeList;
import com.intellij.openapi.vcs.ui.Refreshable;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.util.Collection;

// LibreCVS upstream-patch: no longer extends the platform's VcsContext (scheduled for removal); it declares the members
// the CVS actions used from it, with the same signatures and nullability.
public interface CvsContext {

  @Nullable
  Project getProject();

  @Nullable
  VirtualFile getSelectedFile();

  VirtualFile @NotNull [] getSelectedFiles();

  Collection<VirtualFile> getSelectedFilesCollection();

  File getSelectedIOFile();

  File[] getSelectedIOFiles();

  @Nullable
  FilePath getSelectedFilePath();

  FilePath @NotNull [] getSelectedFilePaths();

  Editor getEditor();

  Change @Nullable [] getSelectedChanges();

  ChangeList @Nullable [] getSelectedChangeLists();

  String getPlace();

  String getActionName();

  int getModifiers();

  boolean cvsIsActive();

  Collection<String> getDeletedFileNames();

  CvsLightweightFile[] getSelectedLightweightFiles();

  Refreshable getRefreshableDialog();
}
