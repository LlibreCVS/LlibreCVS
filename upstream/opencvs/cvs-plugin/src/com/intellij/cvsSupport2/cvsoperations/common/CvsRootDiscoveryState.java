package com.intellij.cvsSupport2.cvsoperations.common;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.components.StoragePathMacros;
import com.intellij.openapi.vcs.VcsDirectoryMapping;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * LibreCVS upstream-patch: the last completed CVS root discovery of this project (input mappings, resulting mappings,
 * walked directories, published roots), kept per user and machine in the workspace file so that an unchanged project
 * starts without walking its directory tree. Holds paths only, never connection or authentication data.
 */
@State(name = "CvsRootDiscoveryState", storages = @Storage(StoragePathMacros.WORKSPACE_FILE))
public final class CvsRootDiscoveryState implements PersistentStateComponent<CvsRootDiscoveryState.Result> {
  public static final class Mapping {
    public String directory = "";
    public String vcs = "";

    public Mapping() { }

    Mapping(@NotNull VcsDirectoryMapping mapping) {
      directory = mapping.getDirectory();
      vcs = mapping.getVcs();
    }

    @NotNull VcsDirectoryMapping toMapping() {
      return new VcsDirectoryMapping(directory, vcs);
    }
  }

  public static final class Result {
    public List<Mapping> input = new ArrayList<>();
    public List<Mapping> mappings = new ArrayList<>();
    public List<String> walked = new ArrayList<>();
    public List<String> roots = new ArrayList<>();

    public @NotNull List<VcsDirectoryMapping> inputMappings() {
      return input.stream().map(Mapping::toMapping).toList();
    }

    public @NotNull List<VcsDirectoryMapping> resultMappings() {
      return mappings.stream().map(Mapping::toMapping).toList();
    }
  }

  private @Nullable Result myState;

  /** Replaces the stored result with the given discovery outcome. */
  public void store(@NotNull List<VcsDirectoryMapping> input, @NotNull List<VcsDirectoryMapping> mappings,
                    @NotNull List<String> walked, @NotNull List<String> roots) {
    Result result = new Result();
    input.forEach(mapping -> result.input.add(new Mapping(mapping)));
    mappings.forEach(mapping -> result.mappings.add(new Mapping(mapping)));
    result.walked.addAll(walked);
    result.roots.addAll(roots);
    myState = result;
  }

  /** The stored result, or null when no discovery has completed in this workspace yet. */
  public @Nullable Result getResult() {
    return myState;
  }

  @Override
  public @Nullable Result getState() {
    return myState;
  }

  @Override
  public void loadState(@NotNull Result state) {
    // A path this file system cannot parse (a hand-edited or copied workspace file) counts as no stored result.
    myState = isReadable(state) ? state : null;
  }

  private static boolean isReadable(@NotNull Result state) {
    try {
      for (List<Mapping> mappings : List.of(state.input, state.mappings)) {
        for (Mapping mapping : mappings) Path.of(mapping.directory);
      }
      for (List<String> paths : List.of(state.walked, state.roots)) {
        for (String path : paths) Path.of(path);
      }
      return true;
    }
    catch (InvalidPathException | NullPointerException e) {
      return false;
    }
  }
}
