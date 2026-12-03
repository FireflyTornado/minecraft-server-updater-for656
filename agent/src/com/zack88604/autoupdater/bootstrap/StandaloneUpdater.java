package com.zack88604.autoupdater.bootstrap;

import com.zack88604.autoupdater.application.UpdateController;
import com.zack88604.autoupdater.application.UpdateService;
import com.zack88604.autoupdater.config.AgentConfig;
import com.zack88604.autoupdater.gui.api.GuiAdapter;
import com.zack88604.autoupdater.gui.api.GuiAdapterContext;
import com.zack88604.autoupdater.gui.preset.GuiPreset;
import com.zack88604.autoupdater.gui.preset.GuiPresetSelection;
import com.zack88604.autoupdater.gui.preset.GuiPresetStore;
import com.zack88604.autoupdater.gui.preset.LauncherJavaFxRuntime;
import com.zack88604.autoupdater.gui.swing.SwingGuiAdapter;

import java.awt.GraphicsEnvironment;
import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Runs instance synchronization as a separate process before the launcher starts Minecraft. */
public final class StandaloneUpdater {
    private StandaloneUpdater() { }

    public static void main(String[] args) {
        UpdateController.Outcome outcome;
        try {
            outcome = update(args);
        } catch (IOException | IllegalArgumentException exception) {
            System.err.println("[UpdateAgent] " + exception.getMessage());
            outcome = UpdateController.Outcome.FAILED;
        }
        System.exit(switch (outcome) {
            case SUCCESS -> 0;
            case FAILED -> 1;
            case SKIPPED_VERIFIED -> 2;
            case CANCELLED -> 3;
        });
    }

    private static UpdateController.Outcome update(String[] args) throws IOException {
        if (args.length != 4) {
            throw new IllegalArgumentException("Usage: java -jar UpdateAgent_core.jar "
                    + "--config <mc-update.properties> --game-dir <directory>");
        }
        Path configurationFile = argumentPath(args, "--config").toAbsolutePath().normalize();
        Path gameDirectory = argumentPath(args, "--game-dir").toRealPath();
        if (!Files.isDirectory(gameDirectory)) {
            throw new IOException("Not a game directory: " + gameDirectory);
        }
        AgentConfig config = AgentConfig.loadStandalone(configurationFile, gameDirectory);
        List<String> servers = AgentBootstrap.parseServerList(config.getServer());
        if (servers.isEmpty() || servers.stream().anyMatch(String::isBlank)) {
            throw new IOException("No update server configured in " + configurationFile);
        }
        if (GraphicsEnvironment.isHeadless()) {
            throw new IOException("A graphical environment is required to run the updater");
        }

        Path stateDirectory = Files.createDirectories(gameDirectory.resolve(".mc-update"));
        try (FileChannel channel = FileChannel.open(stateDirectory.resolve("standalone.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock()) {
            if (lock == null) {
                throw new IOException("An update is already running for " + gameDirectory);
            }
            UpdateService service = UpdateService.forStandalone(gameDirectory, configurationFile.toRealPath(),
                    servers, config.getManifestPublicKey(), config.getManifestKeyId(), config.getDownloadSettings());
            CompletableFuture<UpdateController.Outcome> outcome = new CompletableFuture<>();
            GuiAdapter gui = createGui(config);
            new UpdateController(service, gui, outcome::complete).start(() -> {
                System.out.println("BF656_UPDATER_READY");
                System.out.flush();
            });
            return outcome.join();
        }
    }

    private static GuiAdapter createGui(AgentConfig config) {
        LauncherJavaFxRuntime runtime = LauncherJavaFxRuntime.detect(System.getProperty("bf656.updater.javafx"));
        if (runtime != null) {
            GuiPresetStore store = new GuiPresetStore(config.getGameDir(), true);
            try {
                GuiPresetSelection remembered = store.readDefault(store.findLoadablePresets());
                GuiPresetSelection selected = AgentBootstrap.resolveServerPresetSelection(config, store, remembered,
                        runtime);
                GuiPreset preset = selected == null ? null : selected.getPreset();
                if (preset == null && (selected == null || !selected.shouldRemember())) {
                    String bundled = System.getProperty("bf656.updater.preset");
                    if (bundled != null) preset = GuiPresetStore.readMetadata(new File(bundled));
                }
                if (preset != null && preset.getMinimumHostJavaFxVersion() != null) {
                    GuiAdapter adapter = AgentBootstrap.createPresetAdapter(preset,
                            new GuiAdapterContext(config.getGameDir(), config.isDebug()), runtime);
                    System.err.println("[UpdateAgent] Using launcher JavaFX for " + preset.getSelectionLabel());
                    return adapter;
                }
            } catch (IOException | RuntimeException | LinkageError error) {
                System.err.println("[UpdateAgent] JavaFX preset unavailable; using Swing: " + error.getMessage());
            }
        }
        return new SwingGuiAdapter(config.getGameDir(), config.isDebug(), true);
    }

    private static Path argumentPath(String[] args, String option) {
        for (int index = 0; index < args.length; index += 2) {
            if (option.equals(args[index]) && !args[index + 1].isBlank()) {
                return Path.of(args[index + 1]);
            }
        }
        throw new IllegalArgumentException("Missing path for " + option);
    }
}
