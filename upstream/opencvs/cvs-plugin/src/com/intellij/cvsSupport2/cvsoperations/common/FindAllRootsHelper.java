/*
 * Copyright 2000-2016 JetBrains s.r.o.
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
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vcs.FilePath;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileVisitor;
import com.intellij.vcsUtil.VcsUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.charset.StandardCharsets;
import java.nio.charset.Charset;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.intellij.util.containers.ContainerUtil.map;

public class FindAllRootsHelper {
  private FindAllRootsHelper() { }

  private static final int MAX_FAILED_PATHS = 20;

  public interface ScanProgress {
    void checkCanceled();

    void onDirectory(@NotNull Path directory, int scannedDirectories, int rootsFound);
  }

  public static final class ScanResult {
    private final List<Path> myRoots;
    private final int myScannedDirectories;
    private final int myErrors;
    private final List<Path> myFailedPaths;

    private ScanResult(@NotNull List<Path> roots, int scannedDirectories, int errors, @NotNull List<Path> failedPaths) {
      myRoots = List.copyOf(roots);
      myScannedDirectories = scannedDirectories;
      myErrors = errors;
      myFailedPaths = List.copyOf(failedPaths);
    }

    public @NotNull List<Path> getRoots() {
      return myRoots;
    }

    public int getScannedDirectories() {
      return myScannedDirectories;
    }

    /** LibreCVS upstream-patch: the first directories the walk could not read, at most 20 (design decision 13). */
    public @NotNull List<Path> getFailedPaths() {
      return myFailedPaths;
    }

    public int getErrors() {
      return myErrors;
    }
  }

  public static List<VirtualFile> findVersionedUnder(final List<? extends VirtualFile> coll) {
    final List<FilePath> pathList = map(coll, VcsUtil::getFilePath);
    final MyVisitor visitor = new MyVisitor();

    for (FilePath root : pathList) {
      final VirtualFile vf = root.getVirtualFile();
      if (vf == null) continue;
      VfsUtilCore.visitChildrenRecursively(vf, visitor);
    }

    return visitor.found;
  }

  /**
   * 从磁盘发现工作副本，不依赖 VFS。普通 Entries 子目录仍归父根；独立嵌套
   * 工作副本单独返回。扫描不跟随目录符号链接，也不进入 CVS 管理目录。
   */
  public static @NotNull ScanResult findVersionedPathsUnder(@NotNull Collection<? extends Path> containers,
                                                             @NotNull ScanProgress progress) {
    return findVersionedPathsUnder(containers, progress, path -> true);
  }

  public static @NotNull ScanResult findVersionedPathsUnder(@NotNull Collection<? extends Path> containers,
                                                            @NotNull ScanProgress progress,
                                                            @NotNull Predicate<Path> shouldVisit) {
    return findVersionedPathsUnder(containers, progress, shouldVisit, path -> false);
  }

  /**
   * LibreCVS upstream-patch: as above; a directory that `unreadable` accepts counts as one whose listing failed (a test
   * seam, design decision 18).
   */
  public static @NotNull ScanResult findVersionedPathsUnder(@NotNull Collection<? extends Path> containers,
                                                            @NotNull ScanProgress progress,
                                                            @NotNull Predicate<Path> shouldVisit,
                                                            @NotNull Predicate<Path> unreadable) {
    final Deque<Path> pending = new ArrayDeque<>();
    final Set<Path> containerPaths = new HashSet<>();
    for (Path container : containers) {
      if (container == null) continue;
      final Path normalized = normalize(container);
      containerPaths.add(normalized);
      if (Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
        pending.addLast(normalized);
      }
    }

    final Set<Path> visited = new HashSet<>();
    final List<Path> found = new ArrayList<>();
    // LibreCVS upstream-patch: the admin data of each parent is read once per walk (see ParentAdmin).
    final AdminCache cache = new AdminCache();
    int scannedDirectories = 0;
    int errors = 0;
    final List<Path> failed = new ArrayList<>();

    while (!pending.isEmpty()) {
      progress.checkCanceled();
      final Path directory = pending.removeFirst();
      final boolean container = containerPaths.contains(directory);
      try {
        if (!visited.add(directory) || !shouldVisit.test(directory)) continue;

        scannedDirectories++;
        progress.onDirectory(directory, scannedDirectories, found.size());
        try {
          if (isCvsWorkingCopyRoot(directory) && (container || !cache.isTrackedChild(directory))) {
            found.add(directory);
          }
        }
        catch (IOException | SecurityException e) {
          errors++;
          if (failed.size() < MAX_FAILED_PATHS) failed.add(directory);
        }
      }
      finally {
        if (!container) cache.childDone(directory);
      }

      final List<Path> children = new ArrayList<>();
      try (DirectoryStream<Path> stream = newDirectoryStream(directory, unreadable)) {
        for (Path child : stream) {
          progress.checkCanceled();
          if (CvsUtil.CVS.equals(child.getFileName().toString())) continue;
          if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
            children.add(normalize(child));
          }
        }
      }
      catch (IOException | SecurityException e) {
        errors++;
        if (failed.size() < MAX_FAILED_PATHS && !failed.contains(directory)) failed.add(directory);
        continue;
      }
      children.sort(Comparator.comparing(Path::toString));
      pending.addAll(children);
      cache.expectChildren(directory, (int)children.stream().filter(child -> !containerPaths.contains(child)).count());
    }

    found.sort(Comparator.comparing(Path::toString));
    return new ScanResult(found, scannedDirectories, errors, failed);
  }

  private static DirectoryStream<Path> newDirectoryStream(@NotNull Path directory, @NotNull Predicate<Path> unreadable)
    throws IOException {
    if (unreadable.test(directory)) throw new IOException("Cannot read " + directory);
    return Files.newDirectoryStream(directory);
  }

  public static boolean isAtOrUnderAnyRoot(@NotNull Path candidate, @NotNull Collection<? extends Path> roots) {
    final Path normalizedCandidate = normalize(candidate);
    for (Path root : roots) {
      if (normalizedCandidate.startsWith(normalize(root))) {
        return true;
      }
    }
    return false;
  }

  public static boolean isAncestorOfAnyRoot(@NotNull Path candidate, @NotNull Collection<? extends Path> roots) {
    final Path normalizedCandidate = normalize(candidate);
    for (Path root : roots) {
      final Path normalizedRoot = normalize(root);
      if (!normalizedCandidate.equals(normalizedRoot) && normalizedRoot.startsWith(normalizedCandidate)) {
        return true;
      }
    }
    return false;
  }

  static boolean isCvsWorkingCopyRoot(@NotNull Path directory) {
    final Path admin = directory.resolve(CvsUtil.CVS);
    // LibreCVS upstream-patch: an Entries being replaced by Entries~ counts as present (see entriesFile).
    return entriesFile(directory) != null &&
           Files.isRegularFile(admin.resolve(CvsUtil.CVS_ROOT_FILE), LinkOption.NOFOLLOW_LINKS) &&
           Files.isRegularFile(admin.resolve("Repository"), LinkOption.NOFOLLOW_LINKS);
  }

  /**
   * LibreCVS upstream-patch: the file that holds the entries of `directory`: CVS/Entries, or CVS/Entries~ while
   * CVS/Entries is missing; null when there is neither. javacvs replaces Entries by moving the complete Entries~ over
   * it, and on Windows Entries is missing for tens of milliseconds meanwhile; a reader that then saw no working copy
   * took its tracked subdirectories for separate roots. Entries is checked again last in case the move finished
   * between the two checks. Also used by LibreCVS TrackedDirectories.
   */
  public static @Nullable Path entriesFile(@NotNull Path directory) {
    Path admin = directory.resolve(CvsUtil.CVS);
    Path entries = admin.resolve(CvsUtil.ENTRIES);
    if (Files.isRegularFile(entries, LinkOption.NOFOLLOW_LINKS)) return entries;
    Path replacement = admin.resolve(CvsUtil.ENTRIES + "~");
    if (Files.isRegularFile(replacement, LinkOption.NOFOLLOW_LINKS)) return replacement;
    return Files.isRegularFile(entries, LinkOption.NOFOLLOW_LINKS) ? entries : null;
  }

  private static final int ENTRIES_READ_ATTEMPTS = 3;

  /**
   * LibreCVS upstream-patch: the bytes of the entries of `directory` (see entriesFile). A file that disappears before
   * it is opened (Entries~ moved over Entries in between) is looked up again, at most three times in all.
   */
  public static byte[] readEntries(@NotNull Path directory) throws IOException {
    for (int attempt = 1; ; attempt++) {
      Path file = entriesFile(directory);
      if (file == null) {
        throw new NoSuchFileException(directory.resolve(CvsUtil.CVS).resolve(CvsUtil.ENTRIES).toString());
      }
      try {
        return readAdmin(file);
      }
      catch (NoSuchFileException e) {
        if (attempt >= ENTRIES_READ_ATTEMPTS) throw e;
      }
    }
  }

  static boolean isTrackedChild(Path directory) throws IOException {
    Path parent = directory.getParent();
    if (parent == null) return false;
    ParentAdmin admin = ParentAdmin.read(parent);
    return admin != null && admin.tracks(directory);
  }

  /**
   * LibreCVS upstream-patch: the parsed admin data of a working-copy directory that its subdirectories are checked
   * against: its directory entries after Entries.Log, its trimmed Root and its Repository, each decoded with every
   * candidate encoding. The admin files are decoded with each usual CVS encoding (the CVS settings' encoding, UTF-8,
   * the OS encoding) and a name matches if any of them yields it, so Cyrillic names written in UTF-8 or windows-1251
   * are recognized. A malformed decoding simply does not match.
   */
  private static final class ParentAdmin {
    private final List<Charset> myCharsets;
    private final List<Set<String>> myListed;
    private final List<String> myRepositories;
    private final String myRoot;

    private ParentAdmin(List<Charset> charsets, List<Set<String>> listed, List<String> repositories, String root) {
      myCharsets = charsets;
      myListed = listed;
      myRepositories = repositories;
      myRoot = root;
    }

    /** The admin data of `parent`, or null when it is not a working-copy directory. */
    static ParentAdmin read(@NotNull Path parent) throws IOException {
      if (!isCvsWorkingCopyRoot(parent)) return null;
      // LibreCVS upstream-patch: Entries~ while Entries is being replaced (see entriesFile).
      byte[] entries = readEntries(parent);
      Path log = parent.resolve("CVS/Entries.Log");
      byte[] logBytes = Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS) ? readAdmin(log) : new byte[0];
      byte[] repositoryBytes = readAdmin(parent.resolve("CVS/Repository"));
      String root = new String(readAdmin(parent.resolve("CVS/Root")), StandardCharsets.ISO_8859_1).trim();
      List<Charset> charsets = List.copyOf(adminFileCharsets());
      List<Set<String>> listed = new ArrayList<>();
      List<String> repositories = new ArrayList<>();
      for (Charset charset : charsets) {
        // Entries.Log additions and removals are applied in order, so a log that an update has not merged yet counts.
        Set<String> names = new HashSet<>();
        for (String line : new String(entries, charset).split("\r?\n")) {
          String entry = directoryEntry(line);
          if (entry != null) names.add(entry);
        }
        for (String line : new String(logBytes, charset).split("\r?\n")) {
          String entry = line.length() > 2 ? directoryEntry(line.substring(2)) : null;
          if (entry == null) continue;
          if (line.startsWith("A ")) names.add(entry);
          if (line.startsWith("R ")) names.remove(entry);
        }
        listed.add(names);
        repositories.add(new String(repositoryBytes, charset).trim().replaceAll("/+$", ""));
      }
      return new ParentAdmin(charsets, listed, repositories, root);
    }

    /** Whether `directory`, a working-copy directory whose parent this is, is a tracked subdirectory of it. */
    boolean tracks(@NotNull Path directory) throws IOException {
      String name = directory.getFileName().toString();
      byte[] childRepositoryBytes = readAdmin(directory.resolve("CVS/Repository"));
      String childRoot = new String(readAdmin(directory.resolve("CVS/Root")), StandardCharsets.ISO_8859_1).trim();
      if (!myRoot.equals(childRoot)) return false;
      // LibreCVS upstream-patch: where the file system ignores case (Windows), the repository may hold two directories
      // whose names differ only in case; both are checked out into one local directory, whose CVS/Repository ends with
      // the spelling written last. The entry name and the repository path are then compared without regard to case
      // (probed only when the exact comparison fails).
      return continues(name, childRepositoryBytes, false) ||
             resolvesRegardlessOfCase(directory) && continues(name, childRepositoryBytes, true);
    }

    // Whether this lists the directory `name` and the child's repository path continues this one's, in any candidate
    // encoding; names compared without regard to case if `ignoreCase`.
    private boolean continues(@NotNull String name, byte[] childRepositoryBytes, boolean ignoreCase) {
      boolean tracked = false;
      boolean repositoryContinues = false;
      for (int i = 0; i < myCharsets.size(); i++) {
        tracked |= ignoreCase ? myListed.get(i).stream().anyMatch(entry -> entry.equalsIgnoreCase(name))
                              : myListed.get(i).contains(name);
        String childRepository = new String(childRepositoryBytes, myCharsets.get(i)).trim();
        String continuation = myRepositories.get(i) + "/" + name;
        repositoryContinues |= ignoreCase ? childRepository.equalsIgnoreCase(continuation) : childRepository.equals(continuation);
      }
      return tracked && repositoryContinues;
    }
  }

  /**
   * LibreCVS upstream-patch: the admin data of the parents during one walk. A parent's data is read when the first of
   * its subdirectories is checked and dropped once the walk has taken every subdirectory it listed from the queue,
   * so memory stays bounded by the pending part of the walk. A parent whose data was dropped, or that the walk did
   * not list, is read again when asked.
   */
  private static final class AdminCache {
    private static final ParentAdmin NOT_A_WORKING_COPY = new ParentAdmin(List.of(), List.of(), List.of(), "");
    private final Map<Path, ParentAdmin> myAdmins = new HashMap<>();
    private final Map<Path, Integer> myPendingChildren = new HashMap<>();

    boolean isTrackedChild(@NotNull Path directory) throws IOException {
      Path parent = directory.getParent();
      if (parent == null) return false;
      ParentAdmin admin = myAdmins.get(parent);
      if (admin == null) {
        admin = ParentAdmin.read(parent);
        if (admin == null) admin = NOT_A_WORKING_COPY;
        if (myPendingChildren.containsKey(parent)) myAdmins.put(parent, admin);
      }
      return admin != NOT_A_WORKING_COPY && admin.tracks(directory);
    }

    /** The walk queued `count` subdirectories of `directory` that it will take from the queue later. */
    void expectChildren(@NotNull Path directory, int count) {
      if (count > 0) myPendingChildren.put(directory, count);
    }

    /** The walk took `directory`, queued by the listing of its parent, from the queue. */
    void childDone(@NotNull Path directory) {
      Path parent = directory.getParent();
      if (parent == null) return;
      Integer pending = myPendingChildren.get(parent);
      if (pending == null) return;
      if (pending > 1) {
        myPendingChildren.put(parent, pending - 1);
      }
      else {
        myPendingChildren.remove(parent);
        myAdmins.remove(parent);
      }
    }
  }

  // LibreCVS upstream-patch: the directory name of a `D/<name>/...` entry line, or null.
  private static String directoryEntry(@NotNull String line) {
    if (!line.startsWith("D/")) return null;
    int end = line.indexOf('/', 2);
    return end > 2 ? line.substring(2, end) : null;
  }

  // LibreCVS upstream-patch: whether the file system finds `directory` under its path in upper and in lower case,
  // that is, ignores case there (see isTrackedChild; also used by LibreCVS TrackedDirectories). A path without letters
  // gives no evidence and counts as exact. The real paths are compared as strings: Path.equals and Files.isSameFile
  // ignore case on Windows even inside a case-sensitive directory.
  public static boolean resolvesRegardlessOfCase(@NotNull Path directory) {
    String path = directory.toAbsolutePath().toString();
    String upper = path.toUpperCase(Locale.ROOT);
    String lower = path.toLowerCase(Locale.ROOT);
    if (upper.equals(path) && lower.equals(path)) return false;
    try {
      String real = directory.toRealPath().toString();
      return real.equals(Path.of(upper).toRealPath().toString()) && real.equals(Path.of(lower).toRealPath().toString());
    }
    catch (IOException | SecurityException | InvalidPathException e) {
      return false;
    }
  }

  // LibreCVS upstream-patch: test listener told of every CVS admin file a root check reads.
  private static volatile Consumer<Path> ourAdminReadListener;

  @TestOnly
  public static void setAdminReadListenerForTests(@NotNull Consumer<Path> listener, @NotNull Disposable parent) {
    ourAdminReadListener = listener;
    Disposer.register(parent, () -> ourAdminReadListener = null);
  }

  private static byte[] readAdmin(@NotNull Path file) throws IOException {
    Consumer<Path> listener = ourAdminReadListener;
    if (listener != null) listener.accept(file);
    return Files.readAllBytes(file);
  }

  // LibreCVS upstream-patch: candidate encodings of CVS admin files, see isTrackedChild.
  private static @NotNull Set<Charset> adminFileCharsets() {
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
    return charsets;
  }

  private static @NotNull Path normalize(@NotNull Path path) {
    return path.toAbsolutePath().normalize();
  }

  private static class MyVisitor extends VirtualFileVisitor<Void> {
    private final List<VirtualFile> found = new ArrayList<>();

    @NotNull
    @Override
    public Result visitFileEx(@NotNull VirtualFile file) {
      if (!file.isDirectory()) {
        return CONTINUE;
      }
      if (CvsUtil.fileIsUnderCvsMaybeWithVfs(file)) {
        found.add(file);
        return SKIP_CHILDREN;
      }
      return CONTINUE;
    }
  }
}
