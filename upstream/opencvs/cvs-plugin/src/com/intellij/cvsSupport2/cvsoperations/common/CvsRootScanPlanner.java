package com.intellij.cvsSupport2.cvsoperations.common;

import com.intellij.openapi.vcs.VcsDirectoryMapping;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * LibreCVS upstream-patch: decides what a CVS root discovery has to do, from the stored result of the last completed
 * discovery, the current mappings and the walk containers of a mapping list. Pure: it reads no file; the discovery
 * runs the plan (collapse, the check of the stored roots and the walk) in the background.
 * <p>
 * Paths are compared normalized: absolute, with the platform's separators, and as the file system compares them
 * (without regard to case on Windows, as {@link Path#equals} does), so a stored {@code C:/x} matches {@code c:\x}.
 */
final class CvsRootScanPlanner {
  private CvsRootScanPlanner() { }

  /** A mapping as compared: its normalized directory (null for the default mapping) and its VCS. */
  record Key(@Nullable Path directory, @NotNull String vcs) {
    static @NotNull Key of(@NotNull VcsDirectoryMapping mapping) {
      return new Key(mapping.isDefaultMapping() ? null : normalize(mapping.getDirectory()), mapping.getVcs());
    }
  }

  static final class Plan {
    /** The mappings the discovery collapses and expands: the current ones, or the stored result's when reverted. */
    final @NotNull List<VcsDirectoryMapping> base;
    /** The walk containers of {@link #base}: once the plan has run, they are all covered by a walk. */
    final @NotNull List<Path> containers;
    /** The containers to walk; collapse may still drop the ones that are tracked subdirectories. */
    final @NotNull List<Path> walk;
    /** Stored roots to keep, after their admin files are checked; a root that fails the check is walked. */
    final @NotNull List<Path> check;
    /** Whether the plan builds on the stored result, rather than walking every container. */
    final boolean incremental;

    Plan(@NotNull List<VcsDirectoryMapping> base, @NotNull List<Path> containers, @NotNull List<Path> walk,
         @NotNull List<Path> check, boolean incremental) {
      this.base = List.copyOf(base);
      this.containers = List.copyOf(containers);
      this.walk = List.copyOf(walk);
      this.check = List.copyOf(check);
      this.incremental = incremental;
    }
  }

  /**
   * The plan for the `current` mappings. Without a stored result every container is walked. Otherwise the base is the
   * current mappings, or the stored resulting mappings when the current ones equal the stored input (they were
   * reverted to it); the stored roots whose explicit mapping is gone from the base drop out; the added CVS mappings
   * and the default-mapping containers that no stored walk covers are walked.
   */
  static @NotNull Plan plan(@Nullable CvsRootDiscoveryState.Result stored, @NotNull List<VcsDirectoryMapping> current,
                            @NotNull Function<List<VcsDirectoryMapping>, Collection<Path>> containersOf) {
    if (stored == null) {
      List<Path> containers = List.copyOf(containersOf.apply(current));
      return new Plan(current, containers, containers, List.of(), false);
    }
    List<VcsDirectoryMapping> storedMappings = stored.resultMappings();
    List<VcsDirectoryMapping> base = !sameMappings(current, storedMappings) && sameMappings(current, stored.inputMappings())
                                     ? storedMappings : current;
    Set<Key> storedKeys = keys(storedMappings);
    Set<Path> baseCvsDirectories = cvsDirectories(base);
    List<Path> walked = stored.walked.stream().map(CvsRootScanPlanner::normalize).toList();
    List<Path> containers = List.copyOf(containersOf.apply(base));
    List<Path> walk = new ArrayList<>();
    for (Path container : containers) {
      boolean added = baseCvsDirectories.contains(container)
                      ? !storedKeys.contains(new Key(container, "CVS"))
                      : !FindAllRootsHelper.isAtOrUnderAnyRoot(container, walked);
      if (added) walk.add(container);
    }
    Set<Path> storedCvsDirectories = cvsDirectories(storedMappings);
    List<Path> check = new ArrayList<>();
    for (String root : stored.roots) {
      Path path = normalize(root);
      if (storedCvsDirectories.contains(path) && !baseCvsDirectories.contains(path)) continue;
      if (!check.contains(path)) check.add(path);
    }
    return new Plan(base, containers, walk, check, true);
  }

  /** Whether the two mapping lists hold the same mappings, compared normalized and regardless of order. */
  static boolean sameMappings(@NotNull List<VcsDirectoryMapping> first, @NotNull List<VcsDirectoryMapping> second) {
    return first.size() == second.size() && keys(first).equals(keys(second));
  }

  /** The directories of the explicit CVS mappings in `mappings`, normalized. */
  static @NotNull Set<Path> cvsDirectories(@NotNull List<VcsDirectoryMapping> mappings) {
    Set<Path> result = new LinkedHashSet<>();
    for (VcsDirectoryMapping mapping : mappings) {
      if (!mapping.isDefaultMapping() && "CVS".equals(mapping.getVcs())) result.add(normalize(mapping.getDirectory()));
    }
    return result;
  }

  static @NotNull Path normalize(@NotNull String path) {
    return Path.of(path).toAbsolutePath().normalize();
  }

  private static @NotNull Set<Key> keys(@NotNull List<VcsDirectoryMapping> mappings) {
    Set<Key> keys = new HashSet<>();
    for (VcsDirectoryMapping mapping : mappings) keys.add(Key.of(mapping));
    return keys;
  }
}
