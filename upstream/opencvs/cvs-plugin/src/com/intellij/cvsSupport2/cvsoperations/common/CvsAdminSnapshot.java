/*
 * LibreCVS upstream-patch: parse each directory's CVS admin files once.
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
package com.intellij.cvsSupport2.cvsoperations.common;

import com.intellij.cvsSupport2.CvsUtil;
import com.intellij.cvsSupport2.config.CvsApplicationLevelConfiguration;
import com.intellij.openapi.application.ApplicationManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * LibreCVS upstream-patch: the CVS admin files of one working-copy directory, each read at most once and parsed once,
 * shared by root discovery, the root checker and LibreCVS's mixed scan so that all of them follow one matching rule.
 * Root and Repository are read together when first needed, Entries and Entries.Log together when first needed; every
 * read goes through {@link FindAllRootsHelper#readAdmin}. A read failure is thrown as {@link IOException} from the
 * accessor that needed it, and again from every later call of an accessor that needs the same part.
 * <p>
 * The admin files are decoded with each usual CVS encoding ({@link AdminCharsets}) and a name matches if any of them
 * yields it, so Cyrillic names written in UTF-8 or windows-1251 are recognized; a malformed decoding simply does not
 * match. Not thread-safe: one snapshot is used by one thread, except a {@link #membershipOnly} copy, which holds only
 * parts already read and is never written again, so it can be shared once safely published (as the root checker's
 * parent cache does).
 */
public final class CvsAdminSnapshot {
  private static final Pattern LINE_BREAK = Pattern.compile("\r?\n");
  private static final Pattern TRAILING_SLASHES = Pattern.compile("/+$");

  private final Path myDirectory;
  private final AdminCharsets myCharsets;

  // Root and Repository, read together.
  private String myRoot;
  private List<String> myRepositories;
  // The repository paths without trailing slashes, as a parent's path that a child's continues.
  private List<String> myParentRepositories;
  private byte[] myRepositoryBytes;
  private IOException myMembershipFailure;

  // Entries and Entries.Log, read together.
  private List<Set<String>> myListed;
  private List<String> myFileStickyFields;
  private IOException myEntriesFailure;

  private CvsAdminSnapshot(@NotNull Path directory, @NotNull AdminCharsets charsets) {
    myDirectory = directory;
    myCharsets = charsets;
  }

  /**
   * The snapshot of `directory`, or null when it lacks one of the regular files CVS/Entries (or CVS/Entries~ while
   * Entries is replaced), CVS/Root and CVS/Repository. Reads no file yet.
   */
  public static @Nullable CvsAdminSnapshot read(@NotNull Path directory, @NotNull AdminCharsets charsets) {
    if (!FindAllRootsHelper.isCvsWorkingCopyRoot(directory)) return null;
    return new CvsAdminSnapshot(directory, charsets);
  }

  public @NotNull Path getDirectory() {
    return myDirectory;
  }

  public @NotNull AdminCharsets getCharsets() {
    return myCharsets;
  }

  /** The trimmed CVS/Root. */
  public @NotNull String root() throws IOException {
    loadMembership();
    return myRoot;
  }

  /** The directory names CVS/Entries lists, with the additions and removals of CVS/Entries.Log applied, in any encoding. */
  public @NotNull Set<String> listedNames() throws IOException {
    loadEntries();
    Set<String> all = new LinkedHashSet<>();
    for (Set<String> names : myListed) all.addAll(names);
    return all;
  }

  /**
   * The sticky field of every file CVS/Entries lists, with the additions and removals of CVS/Entries.Log applied,
   * decoded as ISO-8859-1 (only the ASCII sticky field is used; file names in any encoding keep their bytes).
   */
  public @NotNull List<String> fileStickyFields() throws IOException {
    loadEntries();
    return myFileStickyFields;
  }

  /**
   * A snapshot that keeps only what {@link #tracks} needs of this one (Root, Repository, listed names), reading them
   * now; the file entries are not kept.
   */
  public @NotNull CvsAdminSnapshot membershipOnly() throws IOException {
    loadMembership();
    loadEntries();
    CvsAdminSnapshot copy = new CvsAdminSnapshot(myDirectory, myCharsets);
    copy.myRoot = myRoot;
    copy.myRepositories = myRepositories;
    copy.myParentRepositories = myParentRepositories;
    copy.myRepositoryBytes = myRepositoryBytes;
    copy.myListed = myListed;
    copy.myFileStickyFields = List.of();
    return copy;
  }

  /**
   * Whether `child`, the snapshot of the working-copy directory `childDirectory` below this one, is a tracked
   * subdirectory of this directory: on the same CVS/Root, listed as a directory, and with a repository path that
   * continues this one's. Where the file system ignores case (Windows), the repository may hold two directories whose
   * names differ only in case; both are checked out into one local directory, whose CVS/Repository ends with the
   * spelling written last. The entry name and the repository path are then compared without regard to case (probed
   * only when the exact comparison fails).
   */
  public boolean tracks(@NotNull Path childDirectory, @NotNull CvsAdminSnapshot child) throws IOException {
    String name = childDirectory.getFileName().toString();
    if (!root().equals(child.root())) return false;
    child.loadMembership();
    loadEntries();
    return continues(name, child, false) ||
           FindAllRootsHelper.resolvesRegardlessOfCase(childDirectory) && continues(name, child, true);
  }

  // Whether this lists the directory `name` and the child's repository path continues this one's, in any candidate
  // encoding; names compared without regard to case if `ignoreCase`.
  private boolean continues(@NotNull String name, @NotNull CvsAdminSnapshot child, boolean ignoreCase) {
    boolean tracked = false;
    boolean repositoryContinues = false;
    List<Charset> charsets = myCharsets.list();
    for (int i = 0; i < charsets.size(); i++) {
      tracked |= ignoreCase ? myListed.get(i).stream().anyMatch(entry -> entry.equalsIgnoreCase(name))
                            : myListed.get(i).contains(name);
      String childRepository = child.repositoryIn(charsets.get(i));
      String continuation = myParentRepositories.get(i) + "/" + name;
      repositoryContinues |= ignoreCase ? childRepository.equalsIgnoreCase(continuation) : childRepository.equals(continuation);
    }
    return tracked && repositoryContinues;
  }

  // The trimmed CVS/Repository decoded with `charset` (the child shares the parent's charsets within a walk or a scan;
  // otherwise it is decoded from the bytes again).
  private @NotNull String repositoryIn(@NotNull Charset charset) {
    int index = myCharsets.list().indexOf(charset);
    return index >= 0 ? myRepositories.get(index) : new String(myRepositoryBytes, charset).trim();
  }

  private void loadMembership() throws IOException {
    if (myMembershipFailure != null) throw myMembershipFailure;
    if (myRoot != null) return;
    try {
      Path admin = myDirectory.resolve(CvsUtil.CVS);
      byte[] repositoryBytes = FindAllRootsHelper.readAdmin(admin.resolve("Repository"));
      String root = new String(FindAllRootsHelper.readAdmin(admin.resolve(CvsUtil.CVS_ROOT_FILE)), StandardCharsets.ISO_8859_1).trim();
      List<String> repositories = new ArrayList<>();
      List<String> parentRepositories = new ArrayList<>();
      for (Charset charset : myCharsets.list()) {
        String repository = new String(repositoryBytes, charset).trim();
        repositories.add(repository);
        parentRepositories.add(TRAILING_SLASHES.matcher(repository).replaceAll(""));
      }
      myRepositories = repositories;
      myParentRepositories = parentRepositories;
      myRepositoryBytes = repositoryBytes;
      myRoot = root;
    }
    catch (IOException e) {
      myMembershipFailure = e;
      throw e;
    }
  }

  private void loadEntries() throws IOException {
    if (myEntriesFailure != null) throw myEntriesFailure;
    if (myListed != null) return;
    try {
      // Entries~ while Entries is being replaced (see FindAllRootsHelper.entriesFile).
      byte[] entries = FindAllRootsHelper.readEntries(myDirectory);
      Path log = myDirectory.resolve(CvsUtil.CVS).resolve("Entries.Log");
      byte[] logBytes = Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS) ? FindAllRootsHelper.readAdmin(log) : new byte[0];
      List<Set<String>> listed = new ArrayList<>();
      for (Charset charset : myCharsets.list()) {
        // Entries.Log additions and removals are applied in order, so a log that an update has not merged yet counts.
        Set<String> names = new HashSet<>();
        for (String line : LINE_BREAK.split(new String(entries, charset))) {
          String entry = directoryEntry(line);
          if (entry != null) names.add(entry);
        }
        for (String line : LINE_BREAK.split(new String(logBytes, charset))) {
          String entry = line.length() > 2 ? directoryEntry(line.substring(2)) : null;
          if (entry == null) continue;
          if (line.startsWith("A ")) names.add(entry);
          if (line.startsWith("R ")) names.remove(entry);
        }
        listed.add(names);
      }
      myFileStickyFields = fileStickyFields(entries, logBytes);
      myListed = listed;
    }
    catch (IOException e) {
      myEntriesFailure = e;
      throw e;
    }
  }

  private static @NotNull List<String> fileStickyFields(byte[] entries, byte[] log) {
    Map<String, String> files = new LinkedHashMap<>();
    Map<String, String> shared = new HashMap<>();
    for (String line : LINE_BREAK.split(new String(entries, StandardCharsets.ISO_8859_1))) {
      if (!line.startsWith("/")) continue;
      String name = fileEntryName(line);
      if (name != null) files.put(name, shared.computeIfAbsent(stickyField(line), field -> field));
    }
    for (String line : LINE_BREAK.split(new String(log, StandardCharsets.ISO_8859_1))) {
      String entry = line.substring(Math.min(2, line.length()));
      if (!entry.startsWith("/")) continue;
      String name = fileEntryName(entry);
      if (name == null) continue;
      if (line.startsWith("A ")) files.put(name, shared.computeIfAbsent(stickyField(entry), field -> field));
      else if (line.startsWith("R ")) files.remove(name);
    }
    return files.isEmpty() ? List.of() : Collections.unmodifiableList(new ArrayList<>(files.values()));
  }

  // The name of a `/<name>/...` file entry line, or null.
  private static @Nullable String fileEntryName(@NotNull String line) {
    int end = line.indexOf('/', 1);
    String name = end < 0 ? line.substring(1) : line.substring(1, end);
    return name.isEmpty() ? null : name;
  }

  // The sixth `/`-separated field of a file entry line (`/name/revision/time/options/sticky`), trimmed; "" if absent.
  private static @NotNull String stickyField(@NotNull String line) {
    String[] fields = line.split("/", -1);
    return fields.length > 5 ? fields[5].trim() : "";
  }

  // The directory name of a `D/<name>/...` entry line, or null.
  private static @Nullable String directoryEntry(@NotNull String line) {
    if (!line.startsWith("D/")) return null;
    int end = line.indexOf('/', 2);
    return end > 2 ? line.substring(2, end) : null;
  }

  /**
   * The candidate encodings of CVS admin files, computed once per walk, scan or root check: the CVS settings'
   * encoding unless it is the default, UTF-8, and the OS encoding (`native.encoding`).
   */
  public static final class AdminCharsets {
    private final List<Charset> myList;

    private AdminCharsets(@NotNull List<Charset> list) {
      myList = List.copyOf(list);
    }

    public static @NotNull AdminCharsets current() {
      Set<Charset> charsets = new LinkedHashSet<>();
      if (ApplicationManager.getApplication() != null) {
        String configured = CvsApplicationLevelConfiguration.getInstance().ENCODING;
        if (!CvsApplicationLevelConfiguration.DEFAULT.equals(configured) && Charset.isSupported(configured)) {
          charsets.add(Charset.forName(configured));
        }
      }
      charsets.add(StandardCharsets.UTF_8);
      String nativeEncoding = System.getProperty("native.encoding");
      if (nativeEncoding != null && Charset.isSupported(nativeEncoding)) {
        charsets.add(Charset.forName(nativeEncoding));
      }
      return new AdminCharsets(new ArrayList<>(charsets));
    }

    public @NotNull List<Charset> list() {
      return myList;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof AdminCharsets && myList.equals(((AdminCharsets)o).myList);
    }

    @Override
    public int hashCode() {
      return myList.hashCode();
    }
  }
}
