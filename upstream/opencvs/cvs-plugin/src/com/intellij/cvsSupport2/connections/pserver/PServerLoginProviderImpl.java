/*
 * Copyright 2000-2012 JetBrains s.r.o.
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
package com.intellij.cvsSupport2.connections.pserver;

import by.devlab.cvs.errors.CvsErrorNotifier;
import by.devlab.cvs.errors.CvsErrorPresenter;
import com.intellij.CvsBundle;
import com.intellij.cvsSupport2.config.CvsApplicationLevelConfiguration;
import com.intellij.cvsSupport2.connections.login.CvsLoginWorker;
import com.intellij.cvsSupport2.connections.login.CvsLoginWorkerImpl;
import com.intellij.cvsSupport2.connections.ssh.SolveableAuthenticationException;
import com.intellij.cvsSupport2.javacvsImpl.io.ReadWriteStatistics;
import com.intellij.cvsSupport2.javacvsImpl.io.StreamLogger;
import com.intellij.cvsSupport2.util.CvsFileUtil;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.io.FileUtil;
import org.jetbrains.annotations.Nullable;
import org.netbeans.lib.cvsclient.connection.AuthenticationException;
import org.netbeans.lib.cvsclient.connection.IConnection;
import org.netbeans.lib.cvsclient.connection.LoginRefusedException;
import org.netbeans.lib.cvsclient.connection.PServerPasswordScrambler;
import org.netbeans.lib.cvsclient.connection.UnknownUserException;

import java.io.*;
import java.util.List;

/**
 * author: lesya
 */
public class PServerLoginProviderImpl extends PServerLoginProvider {
  private static final Logger LOG = Logger.getInstance(PServerLoginProviderImpl.class);

  @Override
  @Nullable
  public String getScrambledPasswordForCvsRoot(String cvsRoot) {
    return getPassword(cvsRoot);
  }

  @Nullable
  private static String requestForPassword(String cvsRoot, @Nullable String refusal) {
    // LibreCVS upstream-patch: a repeated prompt says first why it is back; a password in the root is hidden.
    final String text = CvsBundle.message("prompt.text.enter.password.for.cvs.root", CvsErrorPresenter.rootWithoutPassword(cvsRoot));
    final String password = Messages.showPasswordDialog(refusal == null ? text : refusal + "\n" + text, CvsBundle.message("prompt.title.enter.password.for.cvs.root"));
    return password != null ? PServerPasswordScrambler.getInstance().scramble(password) : null;
  }

  @Override
  public CvsLoginWorker getLoginWorker(final Project project, final PServerCvsSettings pServerCvsSettings) {
    return new PServerLoginWorker(project, pServerCvsSettings);
  }

  private static class PServerLoginWorker extends CvsLoginWorkerImpl<PServerCvsSettings> {
    // LibreCVS upstream-patch: why the server refused the last login (for the prompt), and whether other refusals than a
    // wrong password are errors instead of a prompt.
    private String myRefusal;
    private boolean myQuiet;

    private PServerLoginWorker(final Project project, final PServerCvsSettings settings) {
      super(project, settings);
    }

    @Override
    public void setQuiet(boolean quiet) {
      myQuiet = quiet;
    }

    @Override
    protected void silentLoginImpl(final boolean forceCheck) throws AuthenticationException {
      final String cvsRoot = mySettings.getCvsRootAsString();
      final String stored = getPassword(cvsRoot);
      if (stored == null) throw new SolveableAuthenticationException(null);
      if (forceCheck) {
        tryConnection();
      }
    }

    private void tryConnection() throws AuthenticationException {
      final IConnection connection = mySettings.createConnection(new ReadWriteStatistics());
      try {
        connection.open(new StreamLogger());
        mySettings.setOffline(false);
      }
      catch (UnknownUserException e) {
        throw refused(e);
      }
      catch (LoginRefusedException e) {
        // LibreCVS upstream-patch: every refused login asks for another password, not only "I HATE YOU".
        if (myQuiet) throw e;
        throw refused(e);
      }
      finally {
        try {
          connection.close();
        }
        catch (IOException e) {
          LOG.info(e);
        }
      }
    }

    private SolveableAuthenticationException refused(AuthenticationException e) {
      myRefusal = CvsErrorPresenter.INSTANCE.loginRefused(e, mySettings.getCvsRootAsString());
      return new SolveableAuthenticationException(e.getMessage(), e);
    }

    @Override
    public boolean promptForPassword() {
      final String cvsRoot = mySettings.getCvsRootAsString();
      final String password = requestForPassword(cvsRoot, myRefusal);
      if (password == null) return false;
      try {
        removeAllPasswordsForThisCvsRootFromPasswordFile(cvsRoot);
        storePassword(cvsRoot, password);
      }
      catch (IOException e) {
        // LibreCVS upstream-patch: a LibreCVS notification with Show Details (the technical text of the failure)
        // instead of a balloon.
        CvsErrorNotifier.notify(myProject, "CVS login",
                                CvsBundle.message("error.message.cannot.store.password", e.getLocalizedMessage()),
                                CvsErrorPresenter.INSTANCE.details(e));
        return false;
      }
      mySettings.storePassword(password);
      return true;
    }

    @Override
    protected void clearOldCredentials() {
      // LibreCVS upstream-patch: the refused password also leaves the password file, so that it is not sent again after
      // a cancelled prompt. A password somebody stored in the meantime stays.
      final String cvsRoot = mySettings.getCvsRootAsString();
      final String stored = getPassword(cvsRoot);
      if (stored != null && stored.equals(mySettings.PASSWORD)) {
        try {
          removeAllPasswordsForThisCvsRootFromPasswordFile(cvsRoot);
        }
        catch (IOException e) {
          LOG.warn("Cannot remove a refused password from the password file", e);
        }
      }
      mySettings.releasePassword();
    }
  }

  // TODO do release password ! when opening a connection and there's a problem with authorization

  private static void removeAllPasswordsForThisCvsRootFromPasswordFile(String cvsRoot) throws IOException {
    final File passFile = getPassFile();
    if (!passFile.isFile()) {
      return;
    }
    // LibreCVS upstream-patch: only the lines of this root, not those of a root whose text starts with it.
    final List<String> lines = CvsFileUtil.readLinesFrom(passFile);
    lines.removeIf(line -> passwordOf(line, cvsRoot) != null);
    try {
      CvsFileUtil.storeLines(lines, passFile, "\n");
    }
    catch (IOException e) {
      LOG.error(e);
    }
  }

  private static void storePassword(String stringConfiguration, String scrambledPassword) throws IOException {
    final File passFile = getPassFile();
    FileUtil.createIfDoesntExist(passFile);
    final List<String> lines = CvsFileUtil.readLinesFrom(passFile);
    lines.add(stringConfiguration + " " + scrambledPassword);
    // 原生 CVS 读取 passfile 时只去掉 LF，不能沿用 IDE 的 CRLF 设置。
    CvsFileUtil.storeLines(lines, passFile, "\n");
  }

  @Nullable
  private static String getPassword(String config) {
    final File passFile = getPassFile();
    try {
      final BufferedReader reader =
        new BufferedReader(new InputStreamReader(new FileInputStream(passFile), CvsApplicationLevelConfiguration.getCharset()));
      try {
        return findPasswordIn(reader, config);
      }
      finally {
        reader.close();
      }
    }
    catch (IOException e) {
      return null;
    }
  }

  private static File getPassFile() {
    return CvsApplicationLevelConfiguration.getInstance().getPassFile();
  }

  @Nullable
  private static String findPasswordIn(BufferedReader reader, String config) throws IOException {
    String line;
    while ((line = reader.readLine()) != null) {
      final String password = passwordOf(line, config);
      if (password != null) return password;
    }
    return null;
  }

  /**
   * LibreCVS upstream-patch: the password a line of the password file holds for the root, or null when it is the line of
   * another root; the root's text can also be the beginning of another root.
   */
  @Nullable
  private static String passwordOf(String line, String cvsRoot) {
    final int position = line.indexOf(cvsRoot);
    if (position == -1) return null;
    final String rest = line.substring(position + cvsRoot.length());
    return !rest.isEmpty() && Character.isWhitespace(rest.charAt(0)) ? rest.substring(1) : null;
  }
}
