package com.rounds.telemetry;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TelemetrySettingsTest {

    @Test
    void disabledByDefault() {
        TelemetrySettings settings = TelemetrySettings.load(new YamlConfiguration());
        assertFalse(settings.enabled);
        assertFalse(settings.recordP2Events);
        assertTrue(settings.recordHumans);
        assertFalse(settings.recordBots);
        org.junit.jupiter.api.Assertions.assertEquals("balanced", settings.performanceProfile);
        assertTrue(settings.compactFrames);
        org.junit.jupiter.api.Assertions.assertTrue(settings.contextCacheMs > 0);
    }

    @Test
    void readsMasterSwitchAndOverrides() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("record_players_gameplay_for_training_bots", true);
        yaml.set("training-recording.record-bots", false);
        yaml.set("training-recording.sample-rate-human-hz", 5);
        yaml.set("training-recording.gzip-on-close", false);
        TelemetrySettings settings = TelemetrySettings.load(yaml);
        assertTrue(settings.enabled);
        assertFalse(settings.recordBots);
        assertTrue(settings.recordHumans);
        assertFalse(settings.recordP2Events);
        org.junit.jupiter.api.Assertions.assertEquals(5, settings.sampleRateHumanHz);
        org.junit.jupiter.api.Assertions.assertFalse(settings.gzipOnClose);

        YamlConfiguration light = new YamlConfiguration();
        light.set("training-recording.performance-profile", "light");
        TelemetrySettings lightSettings = TelemetrySettings.load(light);
        org.junit.jupiter.api.Assertions.assertEquals("light", lightSettings.performanceProfile);
        org.junit.jupiter.api.Assertions.assertEquals(5, lightSettings.sampleRateHumanHz);
        org.junit.jupiter.api.Assertions.assertEquals(10, lightSettings.humanCombatHz);
    }
}
