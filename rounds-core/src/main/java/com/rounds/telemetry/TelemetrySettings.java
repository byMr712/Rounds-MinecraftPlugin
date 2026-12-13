package com.rounds.telemetry;

import org.bukkit.configuration.file.FileConfiguration;

/**
 * Immutable snapshot of the gameplay recording configuration.
 * The master switch is {@code record_players_gameplay_for_training_bots};
 * all nested values live under {@code training-recording}.
 */
public final class TelemetrySettings {

    public final boolean enabled;
    public final boolean recordHumans;
    public final boolean recordBots;
    public final boolean recordObservations;
    public final boolean recordBotCandidates;
    public final boolean recordP1Events;
    public final boolean recordP2Events;
    public final boolean gzipOnClose;
    public final boolean anonymizeUuids;
    public final boolean recordChat;
    public final int sampleRateHumanHz;
    public final int observationRateHumanHz;
    public final int sampleRateBotHz;
    public final int observationRateBotHz;
    public final int observationRateBotCombatHz;
    public final int maxQueueSize;
    public final int maxGamesKeep;
    public final int maxBotsSampledPerTick;
    public final boolean behaviorCloning;
    public final int humanCombatHz;
    public final boolean recordCrosshair;
    public final boolean recordWorldContext;
    public final boolean recordBotWorldContext;
    public final boolean recordHumanBullets;
    public final boolean recordStyleProfile;

    private TelemetrySettings(FileConfiguration c) {
        this.enabled = c.getBoolean("record_players_gameplay_for_training_bots", false);
        String p = "training-recording.";
        this.recordHumans = c.getBoolean(p + "record-humans", true);
        // Bots are intentionally excluded from recording. The field remains
        // for compatibility with the code paths that reference it.
        this.recordBots = false;
        this.recordObservations = c.getBoolean(p + "record-observations", true);
        this.recordBotCandidates = c.getBoolean(p + "record-bot-candidates", true);
        this.recordP1Events = c.getBoolean(p + "record-p1-events", true);
        this.recordP2Events = c.getBoolean(p + "record-p2-events", false);
        this.gzipOnClose = c.getBoolean(p + "gzip-on-close", true);
        this.anonymizeUuids = c.getBoolean(p + "anonymize-uuids", true);
        // Chat is deliberately not supported. The flag exists only to document the ban.
        this.recordChat = false;
        this.sampleRateHumanHz = Math.max(1, Math.min(20, c.getInt(p + "sample-rate-human-hz", 10)));
        this.observationRateHumanHz = Math.max(1, Math.min(20, c.getInt(p + "observation-rate-human-hz", 10)));
        this.sampleRateBotHz = Math.max(1, Math.min(10, c.getInt(p + "sample-rate-bot-hz", 5)));
        this.observationRateBotHz = Math.max(1, Math.min(10, c.getInt(p + "observation-rate-bot-hz", 5)));
        this.observationRateBotCombatHz = Math.max(1, Math.min(20, c.getInt(p + "observation-rate-bot-combat-hz", 10)));
        this.maxQueueSize = Math.max(1000, Math.min(200000, c.getInt(p + "max-queue-size", 10000)));
        this.maxGamesKeep = Math.max(1, Math.min(1000, c.getInt(p + "max-games-keep", 50)));
        this.maxBotsSampledPerTick = Math.max(1, Math.min(500, c.getInt(p + "max-bots-sampled-per-tick", 60)));
        this.behaviorCloning = c.getBoolean(p + "behavior-cloning.enabled", true);
        this.humanCombatHz = Math.max(10, Math.min(20, c.getInt(p + "behavior-cloning.human-combat-hz", 20)));
        this.recordCrosshair = c.getBoolean(p + "behavior-cloning.record-crosshair", true);
        this.recordWorldContext = c.getBoolean(p + "behavior-cloning.record-world-context", true);
        this.recordBotWorldContext = c.getBoolean(p + "behavior-cloning.record-bot-world-context", false);
        this.recordHumanBullets = c.getBoolean(p + "behavior-cloning.record-human-bullets", true);
        this.recordStyleProfile = c.getBoolean(p + "behavior-cloning.record-style-profile", true);
    }

    public static TelemetrySettings load(FileConfiguration config) {
        return new TelemetrySettings(config);
    }

    public static TelemetrySettings disabled() {
        return new TelemetrySettings(new org.bukkit.configuration.file.YamlConfiguration());
    }

    public long actorIntervalMs() {
        return Math.max(1L, Math.round(1000.0 / sampleRateHumanHz));
    }

    public long botIntervalMs() {
        return Math.max(1L, Math.round(1000.0 / sampleRateBotHz));
    }
}
