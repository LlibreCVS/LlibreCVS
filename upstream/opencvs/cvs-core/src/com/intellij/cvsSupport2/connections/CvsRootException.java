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
package com.intellij.cvsSupport2.connections;

import com.intellij.CvsBundle;
import by.devlab.cvs.errors.CvsErrorDialogs;
import by.devlab.cvs.errors.CvsErrorPresenter;

/**
 * @author Bas Leijdekkers
 */
public class CvsRootException extends RuntimeException {

  // LibreCVS upstream-patch: the reason and the root let the error presenter word the failure without reading
  // the message, which stays as it was.
  public enum Reason { EMPTY, METHOD, ADDRESS, LOCAL }

  private final Reason myReason;
  private final String myCvsRoot;

  public CvsRootException(String message) {
    this(message, null, null);
  }

  public CvsRootException(String message, Reason reason, String cvsRoot) {
    super(message);
    myReason = reason;
    myCvsRoot = cvsRoot;
  }

  /** Why the root cannot be used; null when the thrower gave no reason. */
  public Reason getReason() {
    return myReason;
  }

  /** The root string as it was entered (it may hold a password); null when the thrower gave none. */
  public String getCvsRoot() {
    return myCvsRoot;
  }

  public void show(){
    // LibreCVS upstream-patch: the dialog says what is wrong with the root and how to enter it, not the raw message.
    CvsErrorDialogs.show(null, CvsBundle.message("error.title.invalid.cvs.root"), CvsErrorPresenter.INSTANCE.text(this), this);
  }
}
