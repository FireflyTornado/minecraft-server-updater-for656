package com.zack88604.autoupdater.application;

import com.zack88604.autoupdater.config.AgentConfig;
import com.zack88604.autoupdater.config.DownloadSettings;
import com.zack88604.autoupdater.domain.AgentArtifact;
import com.zack88604.autoupdater.domain.FileEntry;
import com.zack88604.autoupdater.domain.Manifest;
import com.zack88604.autoupdater.domain.UpdateResult;
import com.zack88604.autoupdater.gui.api.UpdatePhase;
import com.zack88604.autoupdater.gui.api.UpdateUiState;
import com.zack88604.autoupdater.infrastructure.files.FileManager;
import com.zack88604.autoupdater.infrastructure.cache.SignedManifestCacheStore;
import com.zack88604.autoupdater.infrastructure.files.FileTransaction;
import com.zack88604.autoupdater.infrastructure.http.ServerClient;
import com.zack88604.autoupdater.infrastructure.json.ManifestParser;
import com.zack88604.autoupdater.infrastructure.security.ManifestSignatureVerifier;
import com.zack88604.autoupdater.infrastructure.security.ManifestKeyTrustBootstrap;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Synchronous update use case.
 *
 * <p>This class coordinates manifest retrieval, agent self-update, managed
 * file synchronization, verification, replacement, and stale-file cleanup.
 * It never depends on a GUI toolkit; callers receive progress exclusively as
 * {@link UpdateEvent}s through the supplied {@link UpdateListener}.</p>
 */
public final class UpdateService {

    private final String gameDirectory;
    private final List<String> serverUrls;
    private final FileManager fileManager;
    private final SignedManifestCacheStore manifestCache;
    private final String manifestPublicKey;
    private final String manifestKeyId;
    private final DownloadSettings downloadSettings;
    private final boolean agentMode;
    private final Path configurationFile;
    private final Object transactionLock = new Object();

    private FileTransaction activeTransaction;

    public UpdateService(String gameDirectory, List<String> serverUrls) {
        this(gameDirectory, serverUrls, null, null);
    }

    public UpdateService(String gameDirectory, List<String> serverUrls,
                         String manifestPublicKey, String manifestKeyId) {
        this(gameDirectory, serverUrls, manifestPublicKey, manifestKeyId, DownloadSettings.defaults());
    }

    public UpdateService(String gameDirectory, List<String> serverUrls,
                         String manifestPublicKey, String manifestKeyId,
                         DownloadSettings downloadSettings) {
        this(gameDirectory, serverUrls, manifestPublicKey, manifestKeyId, downloadSettings, null);
    }

    /** Create a resource-only service for a core selected by the launcher. */
    public static UpdateService forStandalone(Path gameDirectory, Path configurationFile, List<String> serverUrls,
                                              String manifestPublicKey, String manifestKeyId,
                                              DownloadSettings downloadSettings) {
        return new UpdateService(gameDirectory.toString(), serverUrls, manifestPublicKey, manifestKeyId,
                downloadSettings, Objects.requireNonNull(configurationFile, "configurationFile"));
    }

    private UpdateService(String gameDirectory, List<String> serverUrls,
                          String manifestPublicKey, String manifestKeyId,
                          DownloadSettings downloadSettings, Path configurationFile) {
        this.gameDirectory = Objects.requireNonNull(gameDirectory, "gameDirectory");
        Objects.requireNonNull(serverUrls, "serverUrls");
        this.serverUrls = Collections.unmodifiableList(new ArrayList<>(serverUrls));
        this.configurationFile = configurationFile;
        this.agentMode = configurationFile == null;
        this.fileManager = new FileManager(new File(gameDirectory),
                agentMode ? List.of() : List.of(configurationFile, Path.of(gameDirectory, ".mc-update")));
        this.manifestCache = new SignedManifestCacheStore(new File(gameDirectory));
        this.manifestPublicKey = manifestPublicKey;
        this.manifestKeyId = manifestKeyId;
        this.downloadSettings = Objects.requireNonNull(downloadSettings, "downloadSettings");
    }

    /** Return configured server URLs in failover priority order. */
    public List<String> getServerUrls() {
        return serverUrls;
    }

    /** Return the initially selected server. */
    public String getCurrentServer() {
        return serverUrls.get(0);
    }

    /** Run the full update flow without pause or cancellation controls. */
    public UpdateResult run(UpdateListener listener) throws Exception {
        try {
            return run(listener, new UpdateExecutionControl());
        } catch (Exception exception) {
            discardUncontrolledFailure(exception);
            throw exception;
        } catch (Error error) {
            discardUncontrolledFailure(error);
            throw error;
        }
    }

    /**
     * Run the full update flow with cooperative pause and cancellation
     * checkpoints.
     *
     * @return the completed file-update result
     * @throws Exception if a manifest cannot be retrieved or parsed
     */
    public UpdateResult run(UpdateListener listener, UpdateExecutionControl control)
            throws Exception {
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(control, "control");

        FileTransaction transaction;
        synchronized (transactionLock) {
            // Retries keep installed files and the originals from the first run.
            // The controller serializes attempts before entering this method.
            if (activeTransaction == null) {
                activeTransaction = new FileTransaction();
            }
            transaction = activeTransaction;
        }

        EventRelay relay = new EventRelay(listener, control);
        File stagedConfiguration = null;
        try {
            ServerClient serverClient = new ServerClient(serverUrls, relay, downloadSettings);

            relay.emit(new UpdateEvent.ServerChanged(serverUrls, serverClient.getCurrentServer()));
            relay.log("Servers (" + serverUrls.size() + "):");
            for (int index = 0; index < serverUrls.size(); index++) {
                relay.log("  [" + (index + 1) + "] " + serverUrls.get(index));
            }
            relay.log("Game dir: " + gameDirectory);

            relay.status(UpdatePhase.PREPARING, "Checking for updates...", null, true);
            relay.log("Fetching manifest...");
            String signedEnvelope = serverClient.getWithFallback("/api/v3/manifest");
            String manifestJson = manifestVerifier(serverClient).verifyEnvelope(signedEnvelope);
            Manifest manifest = ManifestParser.parse(manifestJson);

            if (agentMode) {
                checkSelfUpdate(relay, serverClient, manifest, transaction);
            }

            if (!manifest.isFileListPresent()) {
                throw new IOException("Cannot parse manifest");
            }

            List<FileEntry> manifestFiles = manifest.getFiles();
            relay.log("Manifest contains " + manifestFiles.size() + " file(s)");
            relay.log("Managed paths:");
            for (String path : manifest.getManagedPaths()) {
                relay.log("  - " + path);
            }
            if (!manifest.getExcludedPaths().isEmpty()) {
                relay.log("Excluded paths:");
                for (String path : manifest.getExcludedPaths()) {
                    relay.log("  - " + path);
                }
            }

            relay.overallProgress(0);
            int total = manifestFiles.size();
            int checked = 0;
            int updated = 0;
            FileEntry configurationEntry = null;
            for (FileEntry entry : manifestFiles) {
                relay.checkpoint();
                checked++;
                String relativePath = entry.getPath();
                File localFile = fileManager.resolveManifestFile(relativePath, configurationFile);
                if (localFile == null) {
                    relay.log("  [REJECT] " + relativePath + " (unsafe manifest path)");
                    throw new IOException("Unsafe manifest path: " + relativePath);
                }

                if (localFile.toPath().equals(configurationFile)) {
                    if (configurationEntry != null) {
                        throw new IOException("Duplicate instance configuration in manifest: " + relativePath);
                    }
                    configurationEntry = entry;
                } else if (needsDownload(relay, localFile, entry)) {
                    updateFile(relay, serverClient, localFile, entry, transaction);
                    updated++;
                }

                relay.status(UpdatePhase.CHECKING,
                        "Checked: " + checked + "/" + total, null, false);
                relay.overallProgress(total > 0 ? checked * 95 / total : 100);
            }

            relay.log("Cleaning stale files...");
            relay.status(UpdatePhase.CLEANING, "Cleaning up…",
                    "Removing files that are no longer needed", true);
            fileManager.cleanStaleFiles(manifestFiles, manifest.getManagedPaths(),
                    manifest.getExcludedPaths(), relay::log, relay::checkpoint, transaction);

            if (configurationEntry != null
                    && needsDownload(relay, configurationFile.toFile(), configurationEntry)) {
                stagedConfiguration = Files.createTempFile(configurationFile.getParent(),
                        ".mc-update-config-", ".tmp").toFile();
                downloadFile(relay, serverClient, configurationEntry, stagedConfiguration);
                validateManagedConfiguration(stagedConfiguration.toPath());
                relay.finishDownload();
                updated++;
            }

            verifyManifestResources(relay, manifest, stagedConfiguration,
                    "Verifying updated resources before caching...");
            File configurationTarget = null;
            if (stagedConfiguration != null) {
                configurationTarget = fileManager.resolveManifestFile(configurationEntry.getPath(), configurationFile);
                if (configurationTarget == null || !configurationTarget.toPath().equals(configurationFile)) {
                    throw new IOException("Instance configuration path changed during the update");
                }
            }
            control.beginCommit();
            relay.status(UpdatePhase.CHECKING, UpdateUiState.FINALIZING_STATUS, null, true);
            if (stagedConfiguration != null) {
                Files.move(stagedConfiguration.toPath(), configurationTarget.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                stagedConfiguration = null;
            }
            UpdateResult result = new UpdateResult(updated, 0);
            try {
                transaction.commit();
            } catch (IOException cleanupError) {
                // The file changes are already committed; backup cleanup cannot be retried as an update.
                relay.logWithoutCheckpoint("  [WARN] Cannot remove update backups: " + cleanupError.getMessage());
            } finally {
                clearActiveTransaction(transaction);
            }
            saveVerifiedManifestCache(relay, signedEnvelope);
            return result;
        } catch (UpdateExecutionControl.CancelledException cancellation) {
            // Keep the transaction available for the controller's rollback step.
            throw cancellation;
        } catch (Exception exception) {
            // Preserve originals across retries until success, rollback or exit.
            throw exception;
        } catch (Error error) {
            // Preserve originals across retries until success, rollback or exit.
            throw error;
        } finally {
            if (stagedConfiguration != null) {
                stagedConfiguration.delete();
            }
            relay.flushLogs();
        }
    }

    /** Restore all files changed by a cancelled run. */
    public void rollbackCancelledUpdate() throws IOException {
        FileTransaction transaction;
        synchronized (transactionLock) {
            transaction = activeTransaction;
            activeTransaction = null;
        }
        if (transaction != null) {
            transaction.rollback();
        }
    }

    /** Discard a failed update transaction when the user chooses to exit. */
    public void discardFailedUpdate() throws IOException {
        FileTransaction transaction;
        synchronized (transactionLock) {
            transaction = activeTransaction;
            activeTransaction = null;
        }
        if (transaction != null) {
            transaction.commit();
        }
    }

    public void verifyCachedManifest(UpdateListener listener) throws IOException {
        Objects.requireNonNull(listener, "listener");
        EventRelay relay = new EventRelay(listener, new UpdateExecutionControl());
        try {
            relay.status(UpdatePhase.CHECKING, "Verifying cached resources...",
                    "Minecraft starts only when the signed cache matches local files", true);
            String envelope = manifestCache.load(serverIdentity());
            Manifest manifest = ManifestParser.parse(manifestVerifier().verifyEnvelope(envelope));
            if (!manifest.isFileListPresent()) {
                throw new IOException("Cached signed manifest does not contain a file list");
            }
            verifyManifestResources(relay, manifest, null, "Verifying local files against cached manifest...");
            relay.overallProgress(100);
        } finally {
            relay.flushLogs();
        }
    }

    private void verifyManifestResources(EventRelay relay, Manifest manifest,
                                         File stagedConfiguration, String status) throws IOException {
        relay.status(UpdatePhase.CHECKING, status, null, true);
        int checked = 0;
        for (FileEntry entry : manifest.getFiles()) {
            relay.checkpoint();
            File localFile = fileManager.resolveManifestFile(entry.getPath(), configurationFile);
            if (localFile != null && localFile.toPath().equals(configurationFile) && stagedConfiguration != null) {
                localFile = stagedConfiguration;
            }
            if (localFile == null || !localFile.isFile() || localFile.length() != entry.getSize()) {
                throw new IOException("Cached manifest resource is missing or has an invalid size: " + entry.getPath());
            }
            String hash = fileManager.sha256(localFile, relay::checkpoint);
            if (hash == null || !hash.equals(entry.getSha256())) {
                throw new IOException("Cached manifest resource hash does not match: " + entry.getPath());
            }
            checked++;
        }
        relay.log("Verified " + checked + " cached manifest resource(s)");
    }

    private void saveVerifiedManifestCache(EventRelay relay, String envelope) {
        try {
            manifestCache.save(serverIdentity(), envelope);
            relay.logWithoutCheckpoint("Saved verified signed manifest cache");
        } catch (IOException error) {
            relay.logWithoutCheckpoint("  [WARN] Cannot save signed manifest cache: " + error.getMessage());
        }
    }

    private String serverIdentity() {
        StringBuilder identity = new StringBuilder();
        for (String serverUrl : serverUrls) {
            identity.append(serverUrl.length()).append(':').append(serverUrl).append('\n');
        }
        return identity.toString();
    }

    private ManifestSignatureVerifier manifestVerifier() throws IOException {
        return ManifestKeyTrustBootstrap.resolveOffline(new File(gameDirectory), manifestPublicKey, manifestKeyId,
                agentMode);
    }

    private ManifestSignatureVerifier manifestVerifier(ServerClient serverClient) throws IOException {
        return ManifestKeyTrustBootstrap.resolve(new File(gameDirectory), serverClient,
                manifestPublicKey, manifestKeyId, agentMode);
    }

    private boolean needsDownload(EventRelay relay, File localFile, FileEntry entry) {
        String relativePath = entry.getPath();
        if (!localFile.isFile()) {
            relay.log("  [MISS]  " + relativePath);
            return true;
        }

        String localHash = fileManager.sha256(localFile, relay::checkpoint);
        if (localHash == null) {
            relay.log("  [WARN]  " + relativePath + " (cannot read, re-downloading)");
            return true;
        }
        if (!localHash.equals(entry.getSha256())) {
            relay.log("  [DIFF]  " + relativePath + " (hash mismatch)");
            return true;
        }
        relay.log("  [OK]    " + relativePath);
        return false;
    }

    private void updateFile(EventRelay relay, ServerClient serverClient, File localFile, FileEntry entry,
                            FileTransaction transaction) throws IOException {
        File parent = localFile.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            parent.mkdirs();
        }
        File temporaryFile = agentMode ? new File(localFile.getPath() + ".tmp")
                : Files.createTempFile(parent.toPath(), ".mc-update-resource-", ".tmp").toFile();
        long downloadStartedAt = System.currentTimeMillis();
        boolean updated = false;
        try {
            downloadFile(relay, serverClient, entry, temporaryFile);
            try {
                fileManager.replaceDownloadedFile(temporaryFile, localFile, transaction);
            } catch (IOException failure) {
                String message = "File installation failed: " + entry.getPath();
                relay.log("  [FAIL]  " + message + ": " + failure.getMessage());
                throw new IOException(message, failure);
            }
            updated = true;
            long elapsed = System.currentTimeMillis() - downloadStartedAt;
            double averageSpeed = elapsed > 0 ? entry.getSize() * 1000.0 / elapsed : 0;
            relay.log("         -> Done (" + entry.getSize() + " bytes, " + formatSpeed(averageSpeed) + ")");
            relay.finishDownload();
        } finally {
            if (!updated) {
                temporaryFile.delete();
            }
        }
    }

    private void downloadFile(EventRelay relay, ServerClient serverClient, FileEntry entry, File temporaryFile)
            throws IOException {
        String relativePath = entry.getPath();
        relay.status(UpdatePhase.DOWNLOADING, "Downloading: " + relativePath, null, false);
        relay.log("         -> Downloading " + relativePath + "...");
        relay.startDownload(relativePath, UpdateEvent.DownloadKind.MANAGED_FILE, entry.getSize());
        try {
            serverClient.downloadWithFallback("/api/files/" + ServerClient.encodePath(relativePath),
                    temporaryFile, entry.getSize(), entry.getSha256());
            relay.checkpoint();
        } catch (ServerClient.DownloadFailedException failure) {
            String message = "File download failed: " + relativePath + " (reason: "
                    + failure.getReason().name() + "; attempts: " + failure.getAttempts() + ")";
            relay.log("  [FAIL]  " + message + ": " + failure.getMessage());
            throw new IOException(message, failure);
        }
    }

    private void validateManagedConfiguration(Path stagedConfiguration) throws IOException {
        try {
            AgentConfig config = AgentConfig.loadStandalone(stagedConfiguration, Path.of(gameDirectory));
            boolean foundServer = false;
            for (String server : config.getServer().split(",")) {
                if (server.isBlank()) {
                    continue;
                }
                URI address = URI.create(server.trim());
                String scheme = address.getScheme();
                if (address.getHost() == null || !("http".equalsIgnoreCase(scheme)
                        || "https".equalsIgnoreCase(scheme)) || address.getQuery() != null
                        || address.getFragment() != null || address.getPort() > 65535) {
                    throw new IllegalArgumentException("Expected an HTTP or HTTPS update server URL");
                }
                foundServer = true;
            }
            if (!foundServer) {
                throw new IllegalArgumentException("No update server configured");
            }
            ManifestKeyTrustBootstrap.requireMatchingTrust(new File(gameDirectory),
                    config.getManifestPublicKey(), config.getManifestKeyId());
        } catch (IOException | IllegalArgumentException failure) {
            throw new IOException("Invalid updated instance configuration: " + failure.getMessage(), failure);
        }
    }

    private void checkSelfUpdate(EventRelay relay, ServerClient serverClient, Manifest manifest,
                                 FileTransaction transaction) throws IOException {
        if (!manifest.isAgentSectionPresent()) {
            relay.log("  [SKIP]  No agent info in manifest");
            return;
        }

        AgentArtifact agent = manifest.getAgentArtifact();
        if (agent == null || agent.getSize() <= 0) {
            relay.log("  [SKIP]  Incomplete agent info in manifest");
            return;
        }

        String jarPath = getMyJarPath();
        if (jarPath == null) {
            relay.log("  [SKIP]  Cannot determine agent JAR path");
            return;
        }

        File currentJar = new File(jarPath);
        if (!currentJar.isFile()) {
            relay.log("  [SKIP]  Agent JAR not found at: " + jarPath);
            return;
        }

        relay.log("Checking agent update...");
        relay.log("  My path:    " + jarPath);
        String localHash = fileManager.sha256(currentJar, relay::checkpoint);
        if (localHash == null) {
            relay.log("  [SKIP]  Cannot compute local agent hash");
            return;
        }
        if (localHash.equals(agent.getSha256())) {
            relay.log("  [OK]    Agent is up to date");
            return;
        }

        relay.log("  [UPDATE] New agent version available!");
        relay.log("  Remote: " + agent.getSha256());
        relay.log("  Local:  " + localHash);
        relay.status(UpdatePhase.PREPARING, "Downloading agent update...", null, false);

        File newJar = new File(jarPath + ".new");
        relay.checkpoint();
        transaction.capture(newJar);
        if (newJar.exists() && !newJar.delete()) {
            relay.log("  [FAIL]  Cannot replace pending agent update");
            return;
        }

        relay.startDownload(currentJar.getName(), UpdateEvent.DownloadKind.UPDATER, agent.getSize());
        boolean keepDownloadedAgent = false;
        try {
            serverClient.downloadWithFallback(agent.getPath(), newJar, agent.getSize(), agent.getSha256());
            relay.checkpoint();

            keepDownloadedAgent = true;
            relay.log("  [OK]    Agent downloaded, will replace on next restart");
        } catch (ServerClient.DownloadFailedException failure) {
            String message = "File download failed: " + currentJar.getName() + " (reason: "
                    + failure.getReason().name() + "; attempts: " + failure.getAttempts() + ")";
            relay.log("  [FAIL]  " + message + ": " + failure.getMessage());
            throw new IOException(message, failure);
        } finally {
            try {
                if (keepDownloadedAgent) relay.finishDownload();
            } finally {
                if (!keepDownloadedAgent) {
                    newJar.delete();
                }
            }
        }
    }

    private void clearActiveTransaction(FileTransaction transaction) {
        synchronized (transactionLock) {
            if (activeTransaction == transaction) {
                activeTransaction = null;
            }
        }
    }

    private void discardUncontrolledFailure(Throwable original) {
        try {
            discardFailedUpdate();
        } catch (IOException cleanupError) {
            original.addSuppressed(cleanupError);
        }
    }

    private static String getMyJarPath() {
        try {
            String path = UpdateService.class.getProtectionDomain()
                    .getCodeSource().getLocation().getPath();
            return URLDecoder.decode(path, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static String formatSpeed(double bytesPerSecond) {
        if (bytesPerSecond < 0) {
            bytesPerSecond = 0;
        }
        if (bytesPerSecond >= 1_000_000_000) {
            return String.format("%.1f GB/s", bytesPerSecond / 1_000_000_000);
        }
        if (bytesPerSecond >= 1_000_000) {
            return String.format("%.1f MB/s", bytesPerSecond / 1_000_000);
        }
        if (bytesPerSecond >= 1_000) {
            return String.format("%.0f KB/s", bytesPerSecond / 1_000);
        }
        return String.format("%.0f B/s", bytesPerSecond);
    }

    private static final class EventRelay implements ServerClient.Listener {
        private static final int LOG_BATCH_SIZE = 128;

        private final UpdateListener listener;
        private final UpdateExecutionControl control;
        private final List<String> pendingLogs = new ArrayList<String>();
        private String resource;
        private UpdateEvent.DownloadKind downloadKind;
        private long expectedTotalBytes;
        private long lastDownloadBytes;
        private long lastDownloadTime;

        private EventRelay(UpdateListener listener, UpdateExecutionControl control) {
            this.listener = listener;
            this.control = control;
        }

        @Override
        public void checkpoint() {
            control.checkpoint();
        }

        synchronized void emit(UpdateEvent event) {
            flushLogs();
            checkpoint();
            listener.onUpdateEvent(event);
        }

        synchronized void log(String message) {
            checkpoint();
            logWithoutCheckpoint(message);
        }

        synchronized void logWithoutCheckpoint(String message) {
            pendingLogs.add(message);
            if (pendingLogs.size() >= LOG_BATCH_SIZE) {
                flushLogs();
            }
        }

        synchronized void flushLogs() {
            if (pendingLogs.isEmpty()) {
                return;
            }
            StringBuilder batch = new StringBuilder();
            for (String line : pendingLogs) {
                if (batch.length() > 0) {
                    batch.append('\n');
                }
                batch.append(line);
            }
            pendingLogs.clear();
            listener.onUpdateEvent(new UpdateEvent.LogMessage(batch.toString()));
        }

        void status(UpdatePhase phase, String status, String description,
                    boolean indeterminate) {
            emit(new UpdateEvent.StatusChanged(phase, status, description, indeterminate));
        }

        void overallProgress(int percentage) {
            emit(new UpdateEvent.OverallProgressChanged(percentage));
        }

        synchronized void startDownload(String resource, UpdateEvent.DownloadKind kind, long expectedTotalBytes) {
            this.resource = resource;
            this.downloadKind = kind;
            this.expectedTotalBytes = expectedTotalBytes;
            this.lastDownloadBytes = 0;
            this.lastDownloadTime = System.currentTimeMillis();
            emit(UpdateEvent.DownloadProgressChanged.active(
                    resource, kind, expectedTotalBytes, 0, 0));
        }

        synchronized void finishDownload() {
            emit(UpdateEvent.DownloadProgressChanged.inactive());
            resource = null;
            downloadKind = null;
            expectedTotalBytes = 0;
            lastDownloadBytes = 0;
            lastDownloadTime = 0;
        }

        @Override
        public void onLog(String message) {
            log(message);
        }

        @Override
        public void onServerChanged(List<String> serverUrls, String currentServer) {
            emit(new UpdateEvent.ServerChanged(serverUrls, currentServer));
        }

        @Override
        public synchronized void onDownloadProgress(long totalBytes, long downloadedBytes) {
            long effectiveTotal = totalBytes > 0 ? totalBytes : expectedTotalBytes;
            long now = System.currentTimeMillis();
            long elapsed = now - lastDownloadTime;
            long bytesDelta = downloadedBytes - lastDownloadBytes;
            double bytesPerSecond = elapsed > 0
                    ? Math.max(0, bytesDelta) * 1000.0 / elapsed : 0;
            lastDownloadBytes = downloadedBytes;
            lastDownloadTime = now;
            emit(UpdateEvent.DownloadProgressChanged.active(
                    resource, downloadKind, effectiveTotal, downloadedBytes, bytesPerSecond));
        }

        @Override
        public boolean isPaused() {
            return control.isPaused() || control.isCancelled();
        }

        @Override
        public synchronized void onDownloadState(ServerClient.DownloadState state, int attempt, int maximum, long value) {
            if (resource == null || isPaused()) return;
            String description;
            switch (state) {
                case WAITING: description = "Transfer waiting: " + value; break;
                case RETRYING: description = "Transfer retrying: " + attempt + "/" + maximum; break;
                // Keep retry/wait feedback until real bytes arrive. Recovery method belongs in the log.
                case RESUMING: case RESTARTING: return;
                case VERIFYING: description = "Transfer verifying"; break;
                default: description = null;
            }
            // The watchdog must never wait at a pause checkpoint while holding the feedback lock.
            if (state == ServerClient.DownloadState.WAITING || state == ServerClient.DownloadState.RETRYING
                    || state == ServerClient.DownloadState.VERIFYING) {
                lastDownloadTime = System.currentTimeMillis();
                listener.onUpdateEvent(UpdateEvent.DownloadProgressChanged.active(
                        resource, downloadKind, expectedTotalBytes, lastDownloadBytes, 0));
            }
            listener.onUpdateEvent(new UpdateEvent.StatusChanged(
                    downloadKind == UpdateEvent.DownloadKind.UPDATER ? UpdatePhase.PREPARING : UpdatePhase.DOWNLOADING,
                    "Downloading: " + resource, description, false));
        }
    }
}
