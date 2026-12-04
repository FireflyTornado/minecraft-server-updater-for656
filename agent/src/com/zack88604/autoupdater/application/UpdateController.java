package com.zack88604.autoupdater.application;

import com.zack88604.autoupdater.domain.UpdateResult;
import com.zack88604.autoupdater.gui.api.ClosePolicy;
import com.zack88604.autoupdater.gui.api.GuiAdapter;
import com.zack88604.autoupdater.gui.api.UpdateUiState;
import com.zack88604.autoupdater.gui.api.UpdateErrorCode;
import com.zack88604.autoupdater.gui.api.UpdateView;
import com.zack88604.autoupdater.gui.api.UpdateViewActions;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Application-flow controller for one update session.
 *
 * <p>The controller runs {@link UpdateService} away from the UI thread,
 * reduces every business event to an immutable {@link UpdateUiState}, and
 * renders snapshots through a toolkit-neutral {@link GuiAdapter}. It owns
 * lifecycle decisions such as reporting completion and handling close
 * actions; file, HTTP, and manifest work remain in {@link UpdateService}.</p>
 */
public final class UpdateController implements UpdateViewActions {

    /** One terminal result from a launcher-managed update session. */
    public enum Outcome {
        SUCCESS, SKIPPED_VERIFIED, CANCELLED, FAILED
    }

    private final UpdateService service;
    private final GuiAdapter guiAdapter;
    private final Consumer<Outcome> completion;
    private final boolean standalone;
    private CountDownLatch workerFinished = new CountDownLatch(1);
    private final boolean debug;
    private UpdateExecutionControl executionControl = new UpdateExecutionControl();
    private final LatestStateRenderer stateRenderer;
    private final Object stateLock = new Object();
    private final Object closeLock = new Object();

    private UpdateUiState state = UpdateUiState.initial();
    private volatile UpdateView view;
    private volatile ClosePolicy closePolicy = ClosePolicy.CONFIRM;
    private boolean started;
    private boolean confirmationPaused;
    private boolean awaitingHost;
    private boolean closeRequested;
    private boolean retryRequested;

    public UpdateController(UpdateService service, GuiAdapter guiAdapter,
                            CountDownLatch launchLatch, boolean debug) {
        this(service, guiAdapter, agentCompletion(launchLatch), debug, false);
    }

    /** Report the result to a host that owns game startup. */
    public UpdateController(UpdateService service, GuiAdapter guiAdapter, Consumer<Outcome> completion) {
        this(service, guiAdapter, completion, false, true);
    }

    private UpdateController(UpdateService service, GuiAdapter guiAdapter,
                             Consumer<Outcome> completion, boolean debug, boolean standalone) {
        this.service = Objects.requireNonNull(service, "service");
        this.guiAdapter = Objects.requireNonNull(guiAdapter, "guiAdapter");
        this.completion = Objects.requireNonNull(completion, "completion");
        this.debug = debug;
        this.standalone = standalone;
        stateRenderer = new LatestStateRenderer(guiAdapter.dispatcher(), this::renderState);
    }

    private static Consumer<Outcome> agentCompletion(CountDownLatch launchLatch) {
        Objects.requireNonNull(launchLatch, "launchLatch");
        return outcome -> {
            if (outcome == Outcome.SUCCESS || outcome == Outcome.SKIPPED_VERIFIED) {
                launchLatch.countDown();
            } else {
                System.exit(1);
            }
        };
    }

    /** Create, open, and begin driving the update view exactly once. */
    public void start() {
        start(() -> { });
    }

    /** Notify a standalone host after opening the view and before starting synchronization. */
    public void start(Runnable onReady) {
        start(onReady, null);
    }

    /** Wait on the worker for host permission, if a permission supplier was provided. */
    public synchronized void start(Runnable onReady, BooleanSupplier awaitStart) {
        Objects.requireNonNull(onReady, "onReady");
        if (started) {
            throw new IllegalStateException("Update controller has already started");
        }
        started = true;
        synchronized (closeLock) {
            awaitingHost = awaitStart != null;
        }
        guiAdapter.dispatcher().dispatch(() -> {
            try {
                UpdateView created = guiAdapter.create(this);
                view = Objects.requireNonNull(created, "GuiAdapter returned null view");
                created.open();
                created.render(snapshot());
                onReady.run();
                startWorker(awaitStart);
            } catch (RuntimeException | Error error) {
                if (!standalone) {
                    throw error;
                }
                error.printStackTrace(System.err);
                workerFinished.countDown();
                if (markCloseRequested(false)) {
                    finish(Outcome.FAILED, false);
                }
            }
        });
    }

    /** Return the most recent immutable snapshot. */
    public UpdateUiState getState() {
        return snapshot();
    }

    @Override
    public void beginCloseConfirmation() {
        synchronized (closeLock) {
            if (!awaitingHost && closePolicy == ClosePolicy.CONFIRM && !closeRequested && !retryRequested
                    && !confirmationPaused && executionControl.tryPause()) {
                confirmationPaused = true;
            }
        }
    }

    @Override
    public void cancelCloseConfirmation() {
        synchronized (closeLock) {
            if (!confirmationPaused || closeRequested) {
                return;
            }
            confirmationPaused = false;
            executionControl.resume();
            if (standalone && closePolicy == ClosePolicy.ALLOW) {
                finishStandaloneSuccess();
            }
        }
    }

    @Override
    public void requestClose() {
        handleWindowClose(false);
    }

    @Override
    public void requestSkipUpdate() {
        synchronized (closeLock) {
            if (closePolicy != ClosePolicy.SKIP_OR_EXIT) {
                return;
            }
            if (markCloseRequested(false)) {
                rollbackThenVerifyCachedManifestAndLaunch(false);
            }
        }
    }

    @Override
    public void requestRetryUpdate() {
        final CountDownLatch previousWorker;
        synchronized (closeLock) {
            if (closePolicy != ClosePolicy.SKIP_OR_EXIT || closeRequested || retryRequested
                    || snapshot().getErrorCode() == UpdateErrorCode.MAINTENANCE) {
                return;
            }
            retryRequested = true;
            previousWorker = workerFinished;
        }
        Thread retry = new Thread(() -> {
            try {
                previousWorker.await();
                synchronized (closeLock) {
                    workerFinished = new CountDownLatch(1);
                    executionControl = new UpdateExecutionControl();
                    UpdateUiState next;
                    synchronized (stateLock) {
                        state = UpdateUiState.builder()
                                .logLines(state.getLogLines())
                                .serverUrls(state.getServerUrls())
                                .currentServer(state.getCurrentServer())
                                .build();
                        state = UpdateStateReducer.reduce(state,
                                new UpdateEvent.LogMessage("[INFO] Retrying update; keeping installed files."));
                        closePolicy = state.getClosePolicy();
                        next = state;
                    }
                    retryRequested = false;
                    stateRenderer.submit(next);
                    startWorker();
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                synchronized (closeLock) {
                    retryRequested = false;
                    onUpdateEvent(new UpdateEvent.Failed("Unable to retry the update: "
                            + exception, exception, UpdateErrorCode.UNKNOWN));
                }
            }
        }, "update-retry");
        retry.setDaemon(true);
        retry.start();
    }

    @Override
    public void notifyWindowClosed() {
        handleWindowClose(true);
    }

    private void handleWindowClose(boolean viewAlreadyClosed) {
        synchronized (closeLock) {
            if (awaitingHost) {
                if (markCloseRequested(false)) {
                    finish(Outcome.CANCELLED, viewAlreadyClosed);
                }
                return;
            }
            ClosePolicy currentClosePolicy = closePolicy;
            if (currentClosePolicy == ClosePolicy.EXIT_FAILURE || currentClosePolicy == ClosePolicy.SKIP_OR_EXIT) {
                if (markCloseRequested(false)) {
                    finishAfterFailure(viewAlreadyClosed);
                }
                return;
            }

            if (currentClosePolicy == ClosePolicy.CONFIRM) {
                if (markCloseRequested(true)) {
                    rollbackThenVerifyCachedManifestAndLaunch(viewAlreadyClosed);
                }
                return;
            }

            if (markCloseRequested(false)) {
                finish(Outcome.SUCCESS, viewAlreadyClosed);
            }
        }
    }

    private boolean markCloseRequested(boolean cancelUpdate) {
        synchronized (closeLock) {
            if (closeRequested || retryRequested || (cancelUpdate && !executionControl.tryCancel())) {
                return false;
            }
            closeRequested = true;
            confirmationPaused = false;
            if (!cancelUpdate) {
                executionControl.resume();
            }
            return true;
        }
    }

    private void finishAfterFailure(boolean viewAlreadyClosed) {
        final CountDownLatch finished = workerFinished;
        Thread workerExit = new Thread(() -> {
            try {
                finished.await();
                service.discardFailedUpdate();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (IOException exception) {
                exception.printStackTrace(System.err);
            }
            finish(Outcome.FAILED, viewAlreadyClosed);
        }, "update-finish");
        workerExit.setDaemon(true);
        workerExit.start();
    }

    private void rollbackThenVerifyCachedManifestAndLaunch(boolean viewAlreadyClosed) {
        final CountDownLatch finished = workerFinished;
        Thread rollback = new Thread(() -> {
            try {
                finished.await();
                service.rollbackCancelledUpdate();
                service.verifyCachedManifest(this::onUpdateEvent);
                finish(Outcome.SKIPPED_VERIFIED, viewAlreadyClosed);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                handleSkipFailure(exception, viewAlreadyClosed);
            } catch (IOException exception) {
                handleSkipFailure(exception, viewAlreadyClosed);
            }
        }, "update-rollback");
        rollback.setDaemon(true);
        rollback.start();
    }

    private void handleSkipFailure(Throwable cause, boolean viewAlreadyClosed) {
        if (viewAlreadyClosed) {
            cause.printStackTrace();
            finish(Outcome.FAILED, true);
            return;
        }
        synchronized (closeLock) {
            closeRequested = false;
        }
        String message = cause.getMessage() != null ? cause.getMessage() : cause.toString();
        onUpdateEvent(new UpdateEvent.Failed(
                "Unable to skip the update safely; Minecraft will not start: " + message,
                cause, UpdateErrorCode.FILESYSTEM, false));
    }

    private void startWorker() {
        startWorker(null);
    }

    private boolean awaitHostPermission(BooleanSupplier awaitStart) {
        boolean granted = awaitStart.getAsBoolean();
        synchronized (closeLock) {
            if (!granted || closeRequested) {
                if (markCloseRequested(false)) {
                    finish(Outcome.CANCELLED, false);
                }
                return false;
            }
            awaitingHost = false;
            return true;
        }
    }

    private void startWorker(BooleanSupplier awaitStart) {
        final CountDownLatch finished = workerFinished;
        final UpdateExecutionControl control = executionControl;
        Thread worker = new Thread(() -> {
            try {
                if (awaitStart != null && !awaitHostPermission(awaitStart)) {
                    return;
                }
                UpdateResult result = service.run(this::onUpdateEvent, control);
                onUpdateEvent(new UpdateEvent.Completed(result));
            } catch (UpdateExecutionControl.CancelledException ignored) {
                // The rollback thread restores the transaction before Minecraft starts.
            } catch (com.zack88604.autoupdater.infrastructure.http.ServerClient.MaintenanceException maintenance) {
                onUpdateEvent(new UpdateEvent.Failed(maintenance.getMessage(), maintenance,
                        UpdateErrorCode.MAINTENANCE));
            } catch (Throwable cause) {
                String message = cause.getMessage() != null ? cause.getMessage() : cause.toString();
                onUpdateEvent(new UpdateEvent.Failed("Update error: " + message, cause,
                        classifyError(cause)));
            } finally {
                finished.countDown();
            }
        }, "update-worker");
        worker.setDaemon(true);
        worker.start();
    }

    /** Receive a business event on the update worker and schedule its latest state. */
    private void onUpdateEvent(UpdateEvent event) {
        UpdateUiState next;
        synchronized (stateLock) {
            state = UpdateStateReducer.reduce(state, event);
            closePolicy = state.getClosePolicy();
            next = state;
        }

        stateRenderer.submit(next);
        if (event instanceof UpdateEvent.Completed) {
            handleCompletion(((UpdateEvent.Completed) event).getResult());
        } else if (event instanceof UpdateEvent.Failed
                && ((UpdateEvent.Failed) event).getErrorCode() != UpdateErrorCode.MAINTENANCE) {
            ((UpdateEvent.Failed) event).getCause().printStackTrace();
        }
    }

    private void renderState(UpdateUiState next) {
        UpdateView target = view;
        if (target != null) {
            target.render(next);
        }
    }

    private void handleCompletion(UpdateResult result) {
        if (result.getFailedFiles() > 0) {
            return;
        }
        if (debug) {
            completion.accept(Outcome.SUCCESS);
            return;
        }
        long delayMillis = result.getUpdatedFiles() > 0 ? 2000 : 1000;
        delayThen(delayMillis, () -> {
            if (standalone) {
                finishStandaloneSuccess();
            } else {
                finish(Outcome.SUCCESS, false);
            }
        });
    }

    private void finishStandaloneSuccess() {
        synchronized (closeLock) {
            if (!confirmationPaused && markCloseRequested(false)) {
                finish(Outcome.SUCCESS, false);
            }
        }
    }

    private void finish(Outcome outcome, boolean viewAlreadyClosed) {
        if (viewAlreadyClosed || !standalone) {
            completion.accept(outcome);
        }
        if (!viewAlreadyClosed) {
            guiAdapter.dispatcher().dispatch(() -> {
                try {
                    UpdateView target = view;
                    if (target != null) {
                        target.close();
                    }
                } finally {
                    if (standalone) {
                        completion.accept(outcome);
                    }
                }
            });
        }
    }

    private static UpdateErrorCode classifyError(Throwable cause) {
        for (Throwable current = cause; current != null; current = current.getCause()) {
            if (current instanceof com.zack88604.autoupdater.infrastructure.http.ServerClient.HttpStatusException) {
                return UpdateErrorCode.NETWORK;
            }
            if (current instanceof com.zack88604.autoupdater.infrastructure.http.ServerClient.DownloadFailedException) {
                switch (((com.zack88604.autoupdater.infrastructure.http.ServerClient.DownloadFailedException) current).getReason()) {
                    case TIMEOUT: case NETWORK: case HTTP: return UpdateErrorCode.NETWORK;
                    case LOCAL_IO: return UpdateErrorCode.FILESYSTEM;
                    default: return UpdateErrorCode.UNKNOWN;
                }
            }
            if (current instanceof java.net.ConnectException
                    || current instanceof java.net.SocketTimeoutException
                    || current instanceof java.net.NoRouteToHostException
                    || current instanceof java.net.SocketException
                    || current instanceof javax.net.ssl.SSLException
                    || current instanceof java.net.UnknownHostException
                    || current instanceof java.net.http.HttpTimeoutException) {
                return UpdateErrorCode.NETWORK;
            }
            if (current instanceof java.nio.file.FileSystemException) {
                return UpdateErrorCode.FILESYSTEM;
            }
            if (current instanceof SecurityException) {
                return UpdateErrorCode.MANIFEST_AUTHENTICATION;
            }
            if (current instanceof IllegalArgumentException) {
                return UpdateErrorCode.CONFIGURATION;
            }
            String message = current.getMessage();
            if (message != null) {
                String normalized = message.toLowerCase(java.util.Locale.ROOT);
                if (normalized.contains("signature") || normalized.contains("signed manifest")
                        || normalized.contains("ed25519")) {
                    return UpdateErrorCode.MANIFEST_AUTHENTICATION;
                }
                if (normalized.contains("configured") || normalized.contains("configuration")) {
                    return UpdateErrorCode.CONFIGURATION;
                }
            }
        }
        return UpdateErrorCode.UNKNOWN;
    }

    private UpdateUiState snapshot() {
        synchronized (stateLock) {
            return state;
        }
    }

    private static void delayThen(long delayMillis, Runnable action) {
        Thread delay = new Thread(() -> {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            action.run();
        }, "update-flow");
        delay.setDaemon(true);
        delay.start();
    }
}
