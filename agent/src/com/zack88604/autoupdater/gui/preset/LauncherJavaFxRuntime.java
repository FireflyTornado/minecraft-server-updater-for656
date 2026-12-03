package com.zack88604.autoupdater.gui.preset;

import java.io.File;
import java.lang.module.ModuleFinder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Resolves the JavaFX modules supplied to the standalone updater by BF656. */
public final class LauncherJavaFxRuntime {
    private static final Set<String> MODULES = Set.of("javafx.base", "javafx.graphics", "javafx.controls");

    private final List<File> modulePath;
    private final Runtime.Version version;

    private LauncherJavaFxRuntime(List<File> modulePath, Runtime.Version version) {
        this.modulePath = modulePath;
        this.version = version;
    }

    /** Accepts a complete, single-version set of modules from the launcher or the current JVM image. */
    public static LauncherJavaFxRuntime detect(String location) {
        if (location == null || location.isBlank()) return null;
        try {
            List<Path> paths = "system".equals(location) ? List.of() : Arrays.stream(
                    location.split(Pattern.quote(File.pathSeparator), -1)).map(Path::of).toList();
            if (!paths.isEmpty() && (paths.size() != MODULES.size()
                    || paths.stream().anyMatch(path -> !path.isAbsolute() || !Files.isRegularFile(path)))) {
                return null;
            }
            ModuleFinder finder = paths.isEmpty() ? ModuleFinder.ofSystem()
                    : ModuleFinder.of(paths.toArray(Path[]::new));
            Runtime.Version version = null;
            for (String name : MODULES) {
                var descriptor = finder.find(name).orElseThrow().descriptor();
                Runtime.Version actual = Runtime.Version.parse(descriptor.rawVersion().orElseThrow());
                if (version != null && !version.equals(actual)) return null;
                version = actual;
            }
            return new LauncherJavaFxRuntime(paths.stream().map(Path::toFile).toList(), version);
        } catch (RuntimeException invalidRuntime) {
            return null;
        }
    }

    /** Supports a declared minimum within the same JavaFX feature release. */
    boolean supports(String minimumVersion) {
        Runtime.Version required = Runtime.Version.parse(minimumVersion);
        return version.feature() == required.feature() && version.compareTo(required) >= 0;
    }

    List<File> modulePath() { return modulePath; }
}
