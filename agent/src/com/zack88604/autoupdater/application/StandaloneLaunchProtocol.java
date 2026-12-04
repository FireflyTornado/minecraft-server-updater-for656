package com.zack88604.autoupdater.application;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Launcher's startup handshake for the standalone core. */
public final class StandaloneLaunchProtocol {
    public static final String MANIFEST_ATTRIBUTE = "BF656-Updater-Protocol";
    public static final String VERSION = "2";
    public static final String MANAGED_PROPERTY = "bf656.updater.managed";
    public static final String READY = "BF656_UPDATER_READY";
    public static final String START = "BF656_UPDATER_START";
    public static final String WAITING_FOR_PLAYER = "BF656_UPDATER_WAITING_FOR_PLAYER";
    public static final String PLAYER_RESPONDED = "BF656_UPDATER_PLAYER_RESPONDED";

    private StandaloneLaunchProtocol() { }

    public static boolean isManaged() {
        return Boolean.getBoolean(MANAGED_PROPERTY);
    }

    public static void report(String signal) {
        System.out.println(signal);
        System.out.flush();
    }

    /** Receives the explicit start grant for a managed launch. */
    public static boolean awaitStart() {
        BufferedReader commands = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        try {
            return START.equals(commands.readLine());
        } catch (IOException error) {
            System.err.println("[UpdateAgent] Could not receive the launcher's start command: " + error.getMessage());
            return false;
        }
    }
}
