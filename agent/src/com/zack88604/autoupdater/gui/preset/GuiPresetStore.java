package com.zack88604.autoupdater.gui.preset;

import java.io.File;
import java.io.FileFilter;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Owns the fixed on-disk location for GUI preset archives and their selection.
 *
 * <p>Preset discovery reads only a small metadata entry from each JAR. It does
 * not define classes or execute preset code.</p>
 */
public final class GuiPresetStore {

    /** Directory under the Minecraft root for updater-owned auxiliary files. */
    public static final String CONFIG_DIRECTORY_NAME = ".mc-update";
    /** Directory under {@link #CONFIG_DIRECTORY_NAME} for external GUI archives. */
    public static final String PRESET_DIRECTORY_NAME = "gui-presets";
    /** Metadata required inside each selectable GUI preset JAR. */
    public static final String PRESET_METADATA_PATH = "META-INF/mc-update-gui.properties";

    private static final String SELECTION_FILE_NAME = "gui-selection.properties";
    private static final String SERVER_TRUST_FILE_NAME = "gui-server-trust.properties";
    private static final String KEY_REMEMBER = "remember";
    private static final String KEY_MODE = "mode";
    private static final String KEY_ARCHIVE = "preset-file";
    private static final String KEY_FACTORY = "factory-class";
    private static final String KEY_SHARED_RUNTIME = "shared-runtime";
    private static final String MODE_SWING = "swing";
    private static final String MODE_PRESET = "preset";
    private static final String KEY_SERVER_URL = "server-url";
    private static final String KEY_SERVER_PRESET_ID = "preset-id";
    private static final String KEY_SERVER_ARCHIVE = "archive-name";
    private static final long MAX_METADATA_SIZE = 16 * 1024;

    private final File configurationDirectory;
    private final File presetDirectory;
    private final File selectionFile;
    private final File serverTrustFile;

    /** Bind the store to one configured Minecraft game directory. */
    public GuiPresetStore(String gameDirectory) {
        File root = new File(gameDirectory);
        this.configurationDirectory = new File(root, CONFIG_DIRECTORY_NAME);
        this.presetDirectory = new File(configurationDirectory, PRESET_DIRECTORY_NAME);
        this.selectionFile = new File(configurationDirectory, SELECTION_FILE_NAME);
        this.serverTrustFile = new File(configurationDirectory, SERVER_TRUST_FILE_NAME);
    }

    /** Return the updater-owned configuration directory. */
    public File getConfigurationDirectory() {
        return configurationDirectory;
    }

    /** Return the fixed directory scanned for GUI preset JARs. */
    public File getPresetDirectory() {
        return presetDirectory;
    }

    /**
     * Create the fixed directories if needed and find selectable preset JARs.
     *
     * <p>Invalid archives and archives without valid metadata are ignored. No
     * classes from those archives are loaded during this scan.</p>
     */
    public List<GuiPreset> findLoadablePresets() throws IOException {
        return findLoadablePresets(null);
    }

    /** Includes manually installed shared-runtime presets when the launcher provides JavaFX. */
    public List<GuiPreset> findLoadablePresets(LauncherJavaFxRuntime runtime) throws IOException {
        ensureDirectories();
        List<GuiPreset> presets = new ArrayList<GuiPreset>();
        File[] archives = presetDirectory.listFiles(new FileFilter() {
            @Override
            public boolean accept(File file) {
                return file.isFile() && file.getName()
                        .toLowerCase(Locale.ROOT).endsWith(".jar");
            }
        });

        if (archives == null) return presets;
        for (File archive : archives) {
            File directArchive = resolveDirectPresetArchive(archive, presetDirectory);
            GuiPreset preset = directArchive == null ? null : readMetadata(directArchive);
            if (isLoadable(preset, runtime)) presets.add(preset);
        }
        Collections.sort(presets, new Comparator<GuiPreset>() {
            @Override
            public int compare(GuiPreset left, GuiPreset right) {
                return left.getSelectionLabel().compareToIgnoreCase(right.getSelectionLabel());
            }
        });
        return presets;
    }

    private static boolean isLoadable(GuiPreset preset, LauncherJavaFxRuntime runtime) {
        if (preset == null || !preset.isCompatible()) return false;
        String minimum = preset.getMinimumHostJavaFxVersion();
        return minimum == null || (runtime != null && runtime.supports(minimum));
    }

    /**
     * Return a remembered default resolved against the currently discoverable
     * presets, or {@code null} when no usable default is stored.
     */
    public GuiPresetSelection readDefault(List<GuiPreset> presets) throws IOException {
        return readDefault(presets, null);
    }

    /** Restores a remembered shared archive without listing both server variants in the local chooser. */
    public GuiPresetSelection readDefault(List<GuiPreset> presets, LauncherJavaFxRuntime runtime) throws IOException {
        if (!selectionFile.isFile()) {
            return null;
        }

        Properties selection = new Properties();
        try (InputStream input = new FileInputStream(selectionFile)) {
            selection.load(input);
        }
        if (!"true".equalsIgnoreCase(selection.getProperty(KEY_REMEMBER))) {
            return null;
        }

        String mode = trim(selection.getProperty(KEY_MODE));
        if (MODE_SWING.equals(mode)) {
            return GuiPresetSelection.swing(true);
        }
        if (!MODE_PRESET.equals(mode)) {
            return null;
        }

        String archiveName = trim(selection.getProperty(KEY_ARCHIVE));
        String factoryClassName = trim(selection.getProperty(KEY_FACTORY));
        boolean shared = "true".equalsIgnoreCase(selection.getProperty(KEY_SHARED_RUNTIME));
        if (archiveName == null || factoryClassName == null) {
            return null;
        }
        for (GuiPreset preset : presets) {
            if (preset.matches(archiveName, factoryClassName)
                    && shared == (preset.getMinimumHostJavaFxVersion() != null)) {
                return GuiPresetSelection.preset(preset, true);
            }
        }
        if (shared && runtime != null && archiveName.startsWith("server-")) {
            File directory = sharedPresetDirectory();
            File cached = resolveDirectPresetArchive(new File(directory, archiveName), directory);
            GuiPreset preset = cached == null ? null : readMetadata(cached);
            if (isLoadable(preset, runtime) && preset.getMinimumHostJavaFxVersion() != null
                    && preset.matches(archiveName, factoryClassName)) {
                return GuiPresetSelection.preset(preset, true);
            }
        }
        return null;
    }

    /** Persist a checked "use as default" GUI choice. */
    public void saveDefault(GuiPresetSelection selection) throws IOException {
        if (!selection.shouldRemember()) {
            clearDefault();
            return;
        }

        ensureDirectories();
        Properties values = new Properties();
        values.setProperty(KEY_REMEMBER, "true");
        if (selection.isSwing()) {
            values.setProperty(KEY_MODE, MODE_SWING);
        } else {
            GuiPreset preset = selection.getPreset();
            values.setProperty(KEY_MODE, MODE_PRESET);
            values.setProperty(KEY_ARCHIVE, preset.getArchiveName());
            values.setProperty(KEY_FACTORY, preset.getFactoryClassName());
            if (preset.getMinimumHostJavaFxVersion() != null) {
                values.setProperty(KEY_SHARED_RUNTIME, "true");
            }
        }

        File temporary = File.createTempFile("gui-selection-", ".tmp", configurationDirectory);
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                values.store(output, "Minecraft updater GUI selection");
            }
            moveReplacing(temporary, selectionFile);
        } finally {
            if (temporary.exists()) {
                Files.deleteIfExists(temporary.toPath());
            }
        }
    }

    /** Remove any remembered GUI selection. */
    public void clearDefault() throws IOException {
        Files.deleteIfExists(selectionFile.toPath());
    }

    /** Read the local approval record for a server preset, if any. */
    public ServerGuiPresetTrust readServerTrust() throws IOException {
        if (!serverTrustFile.isFile()) {
            return null;
        }
        Properties values = new Properties();
        try (InputStream input = new FileInputStream(serverTrustFile)) {
            values.load(input);
        }
        String serverUrl = trim(values.getProperty(KEY_SERVER_URL));
        String presetId = trim(values.getProperty(KEY_SERVER_PRESET_ID));
        String archiveName = trim(values.getProperty(KEY_SERVER_ARCHIVE));
        if (serverUrl == null || presetId == null || archiveName == null
                || archiveName.indexOf('/') >= 0 || archiveName.indexOf('\\') >= 0
                || !archiveName.endsWith(".jar")) {
            return null;
        }
        return new ServerGuiPresetTrust(serverUrl, presetId, archiveName);
    }

    /** Persist one explicit user approval for a server preset identity. */
    public void saveServerTrust(ServerGuiPresetTrust trust) throws IOException {
        ensureDirectories();
        Properties values = new Properties();
        values.setProperty(KEY_SERVER_URL, trust.getServerUrl());
        values.setProperty(KEY_SERVER_PRESET_ID, trust.getPresetId());
        values.setProperty(KEY_SERVER_ARCHIVE, trust.getArchiveName());
        writeProperties(serverTrustFile, values, "Minecraft updater server GUI trust");
    }

    /** Return whether a remembered selection uses a reserved server-managed archive. */
    public boolean isServerPresetSelection(GuiPresetSelection selection,
                                           ServerGuiPresetTrust trust) throws IOException {
        if (selection == null) {
            // A platform change can hide the previously selected server archive.
            // Keep refreshing that server choice instead of treating it as a new local choice.
            if (!selectionFile.isFile()) return false;
            Properties values = new Properties();
            try (InputStream input = new FileInputStream(selectionFile)) { values.load(input); }
            String previous = values.getProperty(KEY_ARCHIVE, "");
            return "true".equalsIgnoreCase(values.getProperty(KEY_REMEMBER))
                    && MODE_PRESET.equals(values.getProperty(KEY_MODE))
                    && previous.startsWith("server-") && previous.endsWith(".jar");
        }
        if (selection.isSwing()) {
            return false;
        }
        String archiveName = selection.getPreset().getArchiveName();
        return (trust != null && trust.getArchiveName().equals(archiveName))
                || (archiveName.startsWith("server-") && archiveName.endsWith(".jar"));
    }

    /** Return the reserved direct-child archive location for a validated server preset id. */
    File getServerPresetArchive(ServerGuiPresetOffer offer) throws IOException {
        ensureDirectories();
        File directory = offer.getMinimumHostJavaFxVersion() == null ? presetDirectory : sharedPresetDirectory();
        createDirectory(directory);
        File destination = new File(directory, offer.getArchiveName());
        if (resolveDirectPresetArchive(destination, directory) == null) {
            throw new IOException("Invalid server GUI preset destination");
        }
        return destination;
    }

    /** Atomically replace one server-managed archive after hash verification. */
    void replaceServerPresetArchive(File temporary, ServerGuiPresetOffer offer) throws IOException {
        moveReplacing(temporary, getServerPresetArchive(offer));
    }

    private void ensureDirectories() throws IOException {
        createDirectory(configurationDirectory);
        createDirectory(presetDirectory);
    }

    private File sharedPresetDirectory() throws IOException {
        File directory = new File(presetDirectory, "shared-runtime");
        if (!presetDirectory.getCanonicalFile().equals(directory.getCanonicalFile().getParentFile())) {
            throw new IOException("Invalid shared GUI preset cache directory");
        }
        return directory;
    }

    /**
     * Reject archives reached through a symlink or an unexpected parent path.
     * Presets must be direct children of the fixed preset directory.
     */
    private File resolveDirectPresetArchive(File archive, File directory) {
        try {
            File root = directory.getCanonicalFile();
            File canonicalArchive = archive.getCanonicalFile();
            return root.equals(canonicalArchive.getParentFile()) ? canonicalArchive : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void createDirectory(File directory) throws IOException {
        if (directory.isDirectory()) {
            return;
        }
        if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Unable to create GUI preset directory: " + directory);
        }
    }

    public static GuiPreset readMetadata(File archive) {
        try (JarFile jar = new JarFile(archive)) {
            JarEntry metadata = jar.getJarEntry(PRESET_METADATA_PATH);
            if (metadata == null || metadata.getSize() > MAX_METADATA_SIZE) {
                return null;
            }

            Properties values = new Properties();
            try (InputStream input = jar.getInputStream(metadata)) {
                values.load(input);
            }
            String factoryClassName = trim(values.getProperty("factory-class"));
            if (!isValidClassName(factoryClassName)) {
                return null;
            }

            GuiPreset.RuntimeKind runtimeKind = runtimeKind(values);
            if (runtimeKind == null) {
                return null;
            }
            String runtimeManifestPath = runtimeManifestPath(values, runtimeKind);
            if (runtimeKind == GuiPreset.RuntimeKind.JAVA_HELPER
                    && runtimeManifestPath == null) {
                return null;
            }

            String displayName = trim(values.getProperty("name"));
            if (displayName == null) {
                displayName = stripJarExtension(archive.getName());
            }
            String version = trim(values.getProperty("version"));
            String targetOs = trim(values.getProperty("target-os"));
            String targetArch = trim(values.getProperty("target-arch"));
            GuiPlatform target = values.containsKey("target-os") || values.containsKey("target-arch")
                    ? GuiPlatform.declared(targetOs, targetArch) : null;
            GuiPreset preset = new GuiPreset(archive, displayName, version, factoryClassName,
                    runtimeKind, runtimeManifestPath);
            JavaHelperRuntimeManifest runtime = runtimeKind == GuiPreset.RuntimeKind.JAVA_HELPER
                    ? JavaHelperRuntimeManifest.read(preset) : null;
            return new GuiPreset(archive, displayName, version, factoryClassName,
                    runtimeKind, runtimeManifestPath, target, runtime == null ? 8 : runtime.getMinimumJavaVersion(),
                    runtime == null ? null : runtime.getMinimumHostJavaFxVersion(),
                    runtime != null && "true".equalsIgnoreCase(trim(values.getProperty("first-frame-ack"))));
        } catch (IOException | IllegalArgumentException ignored) {
            return null;
        }
    }

    private static void writeProperties(File target, Properties values, String comment)
            throws IOException {
        File directory = target.getParentFile();
        File temporary = File.createTempFile("gui-settings-", ".tmp", directory);
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                values.store(output, comment);
            }
            moveReplacing(temporary, target);
        } finally {
            if (temporary.exists()) {
                Files.deleteIfExists(temporary.toPath());
            }
        }
    }

    private static void moveReplacing(File source, File target) throws IOException {
        try {
            Files.move(source.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String stripJarExtension(String fileName) {
        int extension = fileName.toLowerCase(Locale.ROOT).lastIndexOf(".jar");
        return extension > 0 ? fileName.substring(0, extension) : fileName;
    }

    private static boolean isValidClassName(String className) {
        if (className == null) {
            return false;
        }
        String[] parts = className.split("\\.");
        for (String part : parts) {
            if (part.isEmpty() || !Character.isJavaIdentifierStart(part.charAt(0))) {
                return false;
            }
            for (int index = 1; index < part.length(); index++) {
                if (!Character.isJavaIdentifierPart(part.charAt(index))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static GuiPreset.RuntimeKind runtimeKind(Properties values) {
        String apiVersion = trim(values.getProperty("preset-api"));
        if (apiVersion == null || "1".equals(apiVersion)) {
            return GuiPreset.RuntimeKind.IN_PROCESS;
        }
        if (!"2".equals(apiVersion)) {
            return null;
        }
        String runtimeKind = trim(values.getProperty("runtime-kind"));
        return "java-helper".equals(runtimeKind)
                ? GuiPreset.RuntimeKind.JAVA_HELPER : null;
    }

    private static String runtimeManifestPath(Properties values,
                                              GuiPreset.RuntimeKind runtimeKind) {
        if (runtimeKind != GuiPreset.RuntimeKind.JAVA_HELPER) {
            return null;
        }
        String path = trim(values.getProperty("runtime-manifest"));
        return isSafeArchivePath(path) ? path : null;
    }

    private static boolean isSafeArchivePath(String path) {
        if (path == null || path.startsWith("/") || path.indexOf('\\') >= 0) {
            return false;
        }
        for (String segment : path.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                return false;
            }
        }
        return true;
    }
}
