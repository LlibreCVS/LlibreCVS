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

/**
 * author: lesya
 */
// LibreCVS upstream-patch: a full snapshot of the base context, taken in the constructor as the platform's
// CachedVcsContext (which goes with the VcsContext interface scheduled for removal) took it: the actions read the
// context later, off the UI thread and after the operation.
public class CachedCvsContext implements CvsContext{
  private final boolean myIsActive;
  private final Collection<String> myDeletedFileNames;
  private final CvsLightweightFile[] myCvsLightweightFiles;

  private final Project myProject;
  private final VirtualFile mySelectedFile;
  private final VirtualFile[] mySelectedFiles;
  private final Collection<VirtualFile> mySelectedFilesCollection;
  private final File mySelectedIOFile;
  private final File[] mySelectedIOFiles;
  private final FilePath mySelectedFilePath;
  private final FilePath[] mySelectedFilePaths;
  private final Editor myEditor;
  private final Change[] mySelectedChanges;
  private final ChangeList[] mySelectedChangeLists;
  private final String myPlace;
  private final String myActionName;
  private final int myModifiers;

  private final CvsContext myVcsContext;

  public CachedCvsContext(CvsContext baseContext){
    myIsActive = baseContext.cvsIsActive();
    myDeletedFileNames = baseContext.getDeletedFileNames();
    myCvsLightweightFiles = baseContext.getSelectedLightweightFiles();
    myProject = baseContext.getProject();
    mySelectedFile = baseContext.getSelectedFile();
    mySelectedFiles = baseContext.getSelectedFiles();
    mySelectedFilesCollection = baseContext.getSelectedFilesCollection();
    mySelectedIOFile = baseContext.getSelectedIOFile();
    mySelectedIOFiles = baseContext.getSelectedIOFiles();
    mySelectedFilePath = baseContext.getSelectedFilePath();
    mySelectedFilePaths = baseContext.getSelectedFilePaths();
    myEditor = baseContext.getEditor();
    mySelectedChanges = baseContext.getSelectedChanges();
    mySelectedChangeLists = baseContext.getSelectedChangeLists();
    myPlace = baseContext.getPlace();
    myActionName = baseContext.getActionName();
    myModifiers = baseContext.getModifiers();
    myVcsContext = baseContext;
  }

  @Override
  public @Nullable Project getProject() {
    return myProject;
  }

  @Override
  public @Nullable VirtualFile getSelectedFile() {
    return mySelectedFile;
  }

  @Override
  public String getActionName() {
    return myActionName;
  }

  @Override
  public VirtualFile @NotNull [] getSelectedFiles() {
    return mySelectedFiles;
  }

  @Override
  public Editor getEditor() {
    return myEditor;
  }

  @Override
  public Collection<VirtualFile> getSelectedFilesCollection() {
    return mySelectedFilesCollection;
  }

  @Override
  public File[] getSelectedIOFiles() {
    return mySelectedIOFiles;
  }

  @Override
  public int getModifiers() {
    return myModifiers;
  }

  @Override
  public Refreshable getRefreshableDialog() {
    return myVcsContext.getRefreshableDialog();
  }

  @Override
  public String getPlace() {
    return myPlace;
  }

  @Override
  public File getSelectedIOFile() {
    return mySelectedIOFile;
  }

  @Override
  public boolean cvsIsActive() {
    return myIsActive;
  }

  @Override
  public Collection<String> getDeletedFileNames() {
    return myDeletedFileNames;
  }

  @Override
  public CvsLightweightFile[] getSelectedLightweightFiles() {
    return myCvsLightweightFiles;
  }

  @Override
  public FilePath @NotNull [] getSelectedFilePaths() {
    return mySelectedFilePaths;
  }

  @Override
  public @Nullable FilePath getSelectedFilePath() {
    return mySelectedFilePath;
  }

  @Override
  public ChangeList @Nullable [] getSelectedChangeLists() {
    return mySelectedChangeLists;
  }

  @Override
  public Change @Nullable [] getSelectedChanges() {
    return mySelectedChanges;
  }
}
