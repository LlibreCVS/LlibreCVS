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
import com.intellij.openapi.Disposable;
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
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
    // LibreCVS upstream-patch: each directory is queued with its parent's admin snapshot, so every admin file of every
    // directory is read at most once per walk; a parent's snapshot is held only while its children are pending.
    final Deque<Pending> pending = new ArrayDeque<>();
    final Set<Path> containerPaths = new HashSet<>();
    for (Path container : containers) {
      if (container == null) continue;
      final Path normalized = normalize(container);
      containerPaths.add(normalized);
      if (Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
        pending.addLast(new Pending(normalized, null, false));
      }
    }

    final Set<Path> visited = new HashSet<>();
    final List<Path> found = new ArrayList<>();
    final CvsAdminSnapshot.AdminCharsets charsets = CvsAdminSnapshot.AdminCharsets.current();
    int scannedDirectories = 0;
    int errors = 0;
    final List<Path> failed = new ArrayList<>();

    while (!pending.isEmpty()) {
      progress.checkCanceled();
      final Pending next = pending.removeFirst();
      final Path directory = next.directory;
      final boolean container = containerPaths.contains(directory);
      if (!visited.add(directory) || !shouldVisit.test(directory)) continue;

      scannedDirectories++;
      progress.onDirectory(directory, scannedDirectories, found.size());
      CvsAdminSnapshot snapshot = null;
      boolean snapshotFailed = false;
      try {
        snapshot = CvsAdminSnapshot.read(directory, charsets);
        if (snapshot != null && !container && next.parentFailed) {
          throw new IOException("Cannot read the CVS admin files of " + directory.getParent());
        }
        if (snapshot != null && (container || next.parent == null || !next.parent.tracks(directory, snapshot))) {
          found.add(directory);
        }
      }
      catch (IOException | SecurityException e) {
        if (snapshot == null) snapshotFailed = true;
        errors++;
        if (failed.size() < MAX_FAILED_PATHS) failed.add(directory);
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
      for (Path child : children) pending.addLast(new Pending(child, snapshot, snapshotFailed));
    }

    found.sort(Comparator.comparing(Path::toString));
    return new ScanResult(found, scannedDirectories, errors, failed);
  }

  // LibreCVS upstream-patch: a directory the walk will check, with the admin snapshot of the parent that listed it (null
  // when the parent is not a working-copy directory or the directory is a container) and whether reading it failed.
  private static final class Pending {
    final Path directory;
    final @Nullable CvsAdminSnapshot parent;
    final boolean parentFailed;

    Pending(@NotNull Path directory, @Nullable CvsAdminSnapshot parent, boolean parentFailed) {
      this.directory = directory;
      this.parent = parent;
      this.parentFailed = parentFailed;
    }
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

  // LibreCVS upstream-patch: whether `directory`, a working-copy directory, is a tracked subdirectory of its parent
  // (CvsAdminSnapshot.tracks); false when the parent is not a working-copy directory. The parent's admin data comes
  // from the parent cache below while its admin files are unchanged; the child's Root and Repository are read each time.
  static boolean isTrackedChild(Path directory) throws IOException {
    Path parent = directory.getParent();
    if (parent == null) return false;
    CvsAdminSnapshot.AdminCharsets charsets = CvsAdminSnapshot.AdminCharsets.current();
    CvsAdminSnapshot parentSnapshot = parentSnapshot(normalize(parent), charsets);
    if (parentSnapshot == null) return false;
    CvsAdminSnapshot snapshot = CvsAdminSnapshot.read(directory, charsets);
    return snapshot != null && parentSnapshot.tracks(directory, snapshot);
  }

  private static final int PARENT_CACHE_SIZE = 256;

  /**
   * LibreCVS upstream-patch: the admin data of the parents that root checks read lately, by parent path (at most
   * 256, least recently used dropped). An entry is used only while the size and modification time of the parent's
   * Entries (or Entries~), Entries.Log, Root and Repository, and the candidate encodings, equal those it was read with.
   */
  private static final Map<Path, CachedParent> ourParents = Collections.synchronizedMap(
    new LinkedHashMap<>(16, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<Path, CachedParent> eldest) {
        return size() > PARENT_CACHE_SIZE;
      }
    });

  private static final class CachedParent {
    final List<Object> stamp;
    final CvsAdminSnapshot snapshot;

    CachedParent(@NotNull List<Object> stamp, @NotNull CvsAdminSnapshot snapshot) {
      this.stamp = stamp;
      this.snapshot = snapshot;
    }
  }

  // The admin data of `parent` for root checks, read again when its admin files changed; null if it is not a
  // working-copy directory.
  private static @Nullable CvsAdminSnapshot parentSnapshot(@NotNull Path parent,
                                                           @NotNull CvsAdminSnapshot.AdminCharsets charsets)
    throws IOException {
    // The attributes are taken before the files are read, so a change in between makes the next check read again.
    List<Object> stamp = adminStamp(parent);
    CachedParent cached = ourParents.get(parent);
    if (cached != null && cached.stamp.equals(stamp) && cached.snapshot.getCharsets().equals(charsets)) {
      return cached.snapshot;
    }
    CvsAdminSnapshot snapshot = CvsAdminSnapshot.read(parent, charsets);
    if (snapshot == null) {
      ourParents.remove(parent);
      return null;
    }
    snapshot = snapshot.membershipOnly();
    ourParents.put(parent, new CachedParent(stamp, snapshot));
    return snapshot;
  }

  // The name, size and modification time of each admin file of `directory` that a root check reads ("absent" for a
  // missing one).
  private static @NotNull List<Object> adminStamp(@NotNull Path directory) {
    Path admin = directory.resolve(CvsUtil.CVS);
    Path entries = entriesFile(directory);
    List<Object> stamp = new ArrayList<>();
    for (Path file : List.of(entries != null ? entries : admin.resolve(CvsUtil.ENTRIES), admin.resolve("Entries.Log"),
                             admin.resolve(CvsUtil.CVS_ROOT_FILE), admin.resolve("Repository"))) {
      stamp.add(file.getFileName().toString());
      try {
        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        stamp.add(attributes.size());
        stamp.add(attributes.lastModifiedTime());
      }
      catch (IOException | SecurityException e) {
        stamp.add("absent");
      }
    }
    return stamp;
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

  static byte[] readAdmin(@NotNull Path file) throws IOException {
    Consumer<Path> listener = ourAdminReadListener;
    if (listener != null) listener.accept(file);
    return Files.readAllBytes(file);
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
