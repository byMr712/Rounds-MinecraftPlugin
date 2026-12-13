package com.rounds.bot;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.rounds.RoundsPlugin;
import org.bukkit.configuration.file.FileConfiguration;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Optional runtime for the offline behavior-cloning model.
 *
 * <p>The plugin never trains inside a server tick. Python trains a small linear
 * policy on human telemetry and exports {@code behavior_policy.json}; this class
 * only evaluates a handful of dot products and always falls back to the
 * hand-written {@link BotAI}/ {@link FakeBot} heuristics when the policy is
 * missing, disabled or has no human samples.</p>
 */
public final class LearnedBehavior {

    public static final String[] FEATURES = {
            "bias",
            "distance",
            "yaw_error",
            "pitch_error",
            "target_angular_speed",
            "target_moving",
            "on_ground",
            "is_bot",
            "skill_factor",
            "current_angular_speed",
            "target_health_ratio",
            "style_aggressive_flanker",
            "style_tactical_sniper",
            "style_defensive_turtle",
            "style_erratic_brawler",
            "abs_yaw_error"
    };

    private static final String[] STYLES = {
            "AGGRESSIVE_FLANKER", "TACTICAL_SNIPER", "DEFENSIVE_TURTLE", "ERRATIC_BRAWLER"
    };

    private final RoundsPlugin plugin;
    private final Map<String, Model> styles = new ConcurrentHashMap<>();
    private volatile Model global;
    private volatile boolean enabled;
    private volatile boolean loaded;
    private volatile boolean humanData;
    private volatile boolean requireHumanData = true;
    private volatile boolean applyShootProbability;
    private volatile boolean sampleAim = true;
    private volatile double aimNoiseScale = 1.0;
    private volatile int humanSamples;
    private volatile int botSamples;
    private volatile double blend = 0.35;
    private volatile double maxTurnDeg = 30.0;
    private volatile double[] mean = new double[FEATURES.length];
    private volatile double[] std = new double[FEATURES.length];
    private volatile String modelPath = "behavior/behavior_policy.json";
    private volatile String lastError;
    private volatile long loadedAtMs;

    public LearnedBehavior(RoundsPlugin plugin) {
        this.plugin = plugin;
        File dir = new File(plugin.getDataFolder(), "behavior");
        if (!dir.exists()) dir.mkdirs();
        File readme = new File(dir, "README.txt");
        if (!readme.exists()) {
            try {
                Files.writeString(readme.toPath(),
                        "Place behavior_policy.json here.\n"
                                + "Generate it with tools/analysis/build_behavior_dataset.py and\n"
                                + "tools/analysis/train_behavior_model.py, then run /rbot policy reload.\n"
                                + "The policy stays inactive until it contains real human samples.\n",
                        StandardCharsets.UTF_8);
            } catch (Throwable ignored) {
            }
        }
        reload();
    }

    /**
     * Reloads configuration and the model file. Safe to call on the server thread.
     */
    public synchronized void reload() {
        FileConfiguration config = plugin.getConfig();
        enabled = config.getBoolean("bots.learned-behavior.enabled", true);
        requireHumanData = config.getBoolean("bots.learned-behavior.require-human-data", true);
        applyShootProbability = config.getBoolean("bots.learned-behavior.apply-shoot-probability", false);
        sampleAim = config.getBoolean("bots.learned-behavior.sample-aim", true);
        aimNoiseScale = clamp(config.getDouble("bots.learned-behavior.aim-noise-scale", 0.25), 0.0, 3.0);
        blend = clamp(config.getDouble("bots.learned-behavior.blend", 0.35), 0.0, 1.0);
        maxTurnDeg = clamp(config.getDouble("bots.learned-behavior.max-turn-deg", 30.0), 1.0, 90.0);
        modelPath = config.getString("bots.learned-behavior.file", "behavior/behavior_policy.json");
        loaded = false;
        humanData = false;
        humanSamples = 0;
        botSamples = 0;
        global = null;
        styles.clear();
        lastError = null;
        if (!enabled || !config.getBoolean("bots.learned-behavior.auto-load", true)) return;

        File file = resolveFile(modelPath);
        if (!file.isFile()) {
            lastError = "not found: " + file.getPath();
            return;
        }
        try {
            String json = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonObject normalization = root.has("normalization")
                    ? root.getAsJsonObject("normalization") : new JsonObject();
            mean = readArray(normalization, "mean");
            std = readArray(normalization, "std");
            for (int i = 0; i < std.length; i++) {
                if (!Double.isFinite(std[i]) || std[i] < 1e-6) std[i] = 1.0;
            }
            humanData = root.has("human_data") && root.get("human_data").getAsBoolean();
            humanSamples = root.has("human_samples") ? root.get("human_samples").getAsInt() : 0;
            botSamples = root.has("bot_samples") ? root.get("bot_samples").getAsInt() : 0;
            if (root.has("global")) {
                global = parseModel(root.getAsJsonObject("global"));
            }
            styles.clear();
            if (root.has("styles")) {
                for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject("styles").entrySet()) {
                    if (entry.getValue().isJsonObject()) {
                        styles.put(entry.getKey().toUpperCase(), parseModel(entry.getValue().getAsJsonObject()));
                    }
                }
            }
            loaded = global != null;
            loadedAtMs = System.currentTimeMillis();
        } catch (Throwable t) {
            lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            loaded = false;
            global = null;
        }
    }

    private File resolveFile(String configured) {
        File file = new File(configured);
        if (file.isAbsolute()) return file;
        return new File(plugin.getDataFolder(), configured);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean value) {
        enabled = value;
    }

    public boolean isActive() {
        return enabled && loaded && (!requireHumanData || humanData);
    }

    public boolean isLoaded() {
        return loaded;
    }

    public double getBlend() {
        return blend;
    }

    public void setBlend(double value) {
        blend = clamp(value, 0.0, 1.0);
    }

    public double getMaxTurnDeg() {
        return maxTurnDeg;
    }

    public boolean isApplyShootProbability() {
        return applyShootProbability;
    }

    public String status() {
        StringBuilder sb = new StringBuilder();
        sb.append("model=").append(loaded ? "loaded" : "not-loaded")
                .append(" active=").append(isActive())
                .append(" human_data=").append(humanData)
                .append(" human_samples=").append(humanSamples)
                .append(" bot_samples=").append(botSamples)
                .append(" styles=").append(styles.size())
                .append(String.format(" blend=%.2f", blend))
                .append(" aim=").append(global != null && global.empirical()
                        ? (sampleAim ? "empirical" : "mean-only") : "legacy")
                .append(String.format(" noise=%.2fx", aimNoiseScale));
        if (!loaded && lastError != null) sb.append(" error=").append(lastError);
        return sb.toString();
    }

    /**
     * Predicts a human-like rotation step for one tick.
     *
     * @return suggestion or null when no model is active
     */
    public AimSuggestion suggestAim(double distance, double yawErrorDeg, double pitchErrorDeg,
                                    double targetAngularSpeedDeg, boolean targetMoving,
                                    boolean onGround, double skillFactor, double currentAngularSpeedDeg,
                                    double targetHealthRatio, String style) {
        if (!isActive()) return null;
        Model model = styles.getOrDefault(style != null ? style.toUpperCase() : "", global);
        if (model == null) model = global;
        if (model == null) return null;

        double[] features = features(distance, yawErrorDeg, pitchErrorDeg, targetAngularSpeedDeg,
                targetMoving, onGround, skillFactor, currentAngularSpeedDeg, targetHealthRatio, style);
        double yaw = dot(model.yawWeights, normalize(features)) * 180.0;
        double pitch = dot(model.pitchWeights, normalize(features)) * 90.0;
        if (!Double.isFinite(yaw) || !Double.isFinite(pitch)) return null;

        if (model.empirical && sampleAim
                && model.yawQuantiles.length >= 2 && model.pitchQuantiles.length >= 2) {
            // Sample from the human residual distribution. Heavy tails, small
            // corrections and occasional flicks stay in the same proportions.
            yaw += sampleQuantile(model.yawQuantiles) * 180.0 * aimNoiseScale;
            pitch += sampleQuantile(model.pitchQuantiles) * 90.0 * aimNoiseScale;
        } else if (model.gaussian && sampleAim) {
            // Gaussian fallback for policies without empirical quantiles.
            double yawStd = model.yawStd > 0.0 ? model.yawStd * 180.0 : model.yawResidual * 180.0;
            double pitchStd = model.pitchStd > 0.0 ? model.pitchStd * 90.0 : model.pitchResidual * 90.0;
            yaw += ThreadLocalRandom.current().nextGaussian() * yawStd * aimNoiseScale;
            pitch += ThreadLocalRandom.current().nextGaussian() * pitchStd * aimNoiseScale;
        } else if (model.yawResidual > 0.0) {
            // Legacy deterministic policies keep the old restrained jitter.
            yaw += ThreadLocalRandom.current().nextGaussian() * model.yawResidual * 0.25;
            pitch += ThreadLocalRandom.current().nextGaussian() * model.pitchResidual * 0.25;
        }

        yaw = clamp(yaw, -maxTurnDeg, maxTurnDeg);
        pitch = clamp(pitch, -maxTurnDeg * 0.7, maxTurnDeg * 0.7);
        return new AimSuggestion(yaw, pitch);
    }

    public double shootProbability(double distance, double yawErrorDeg, double pitchErrorDeg,
                                   double targetAngularSpeedDeg, boolean targetMoving,
                                   boolean onGround, double skillFactor, double currentAngularSpeedDeg,
                                   double targetHealthRatio, String style) {
        if (!isActive() || !applyShootProbability) return 0.0;
        Model model = styles.getOrDefault(style != null ? style.toUpperCase() : "", global);
        if (model == null || model.shootWeights == null) return 0.0;
        double[] features = features(distance, yawErrorDeg, pitchErrorDeg, targetAngularSpeedDeg,
                targetMoving, onGround, skillFactor, currentAngularSpeedDeg, targetHealthRatio, style);
        double z = model.shootBias + dot(model.shootWeights, normalize(features));
        return 1.0 / (1.0 + Math.exp(-Math.max(-30.0, Math.min(30.0, z))));
    }

    private double[] features(double distance, double yawErrorDeg, double pitchErrorDeg,
                              double targetAngularSpeedDeg, boolean targetMoving,
                              boolean onGround, double skillFactor, double currentAngularSpeedDeg,
                              double targetHealthRatio, String style) {
        double[] f = new double[FEATURES.length];
        f[0] = 1.0;
        f[1] = clamp(distance / 32.0, 0.0, 4.0);
        f[2] = clamp(yawErrorDeg / 180.0, -2.0, 2.0);
        f[3] = clamp(pitchErrorDeg / 90.0, -2.0, 2.0);
        f[4] = clamp(targetAngularSpeedDeg / 180.0, 0.0, 4.0);
        f[5] = targetMoving ? 1.0 : 0.0;
        f[6] = onGround ? 1.0 : 0.0;
        f[7] = 1.0;
        f[8] = clamp(skillFactor, 0.0, 1.0);
        f[9] = clamp(currentAngularSpeedDeg / 180.0, 0.0, 4.0);
        f[10] = clamp(targetHealthRatio, 0.0, 1.0);
        String key = style != null ? style.toUpperCase() : "";
        for (int i = 0; i < STYLES.length; i++) {
            f[11 + i] = STYLES[i].equals(key) ? 1.0 : 0.0;
        }
        f[15] = Math.abs(f[2]);
        return f;
    }

    private double[] normalize(double[] features) {
        double[] normalized = new double[features.length];
        for (int i = 0; i < features.length; i++) {
            double m = i < mean.length ? mean[i] : 0.0;
            double s = i < std.length ? std[i] : 1.0;
            normalized[i] = (features[i] - m) / (s < 1e-6 ? 1.0 : s);
        }
        return normalized;
    }

    private static double dot(double[] a, double[] b) {
        int n = Math.min(a.length, b.length);
        double sum = 0.0;
        for (int i = 0; i < n; i++) sum += a[i] * b[i];
        return sum;
    }

    private static double[] readArray(JsonObject object, String key) {
        double[] values = new double[FEATURES.length];
        if (object == null || !object.has(key) || !object.get(key).isJsonArray()) return values;
        JsonArray array = object.getAsJsonArray(key);
        for (int i = 0; i < values.length && i < array.size(); i++) {
            try {
                values[i] = array.get(i).getAsDouble();
            } catch (Throwable ignored) {
                values[i] = 0.0;
            }
        }
        return values;
    }

    private static Model parseModel(JsonObject object) {
        if (object == null || !object.has("aim")) return null;
        JsonObject aim = object.getAsJsonObject("aim");
        double[] yaw = readWeights(aim, "yaw_weights");
        double[] pitch = readWeights(aim, "pitch_weights");
        boolean empirical = "empirical".equalsIgnoreCase(
                aim.has("distribution") ? aim.get("distribution").getAsString() : "");
        boolean gaussian = empirical || "gaussian".equalsIgnoreCase(
                aim.has("distribution") ? aim.get("distribution").getAsString() : "");
        double yawStd = aim.has("yaw_std") ? aim.get("yaw_std").getAsDouble() : 0.0;
        double pitchStd = aim.has("pitch_std") ? aim.get("pitch_std").getAsDouble() : 0.0;
        double[] yawQuantiles = readFlexibleArray(aim, "yaw_quantiles");
        double[] pitchQuantiles = readFlexibleArray(aim, "pitch_quantiles");
        double yawResidual = aim.has("yaw_residual_std") ? aim.get("yaw_residual_std").getAsDouble() : 0.0;
        double pitchResidual = aim.has("pitch_residual_std") ? aim.get("pitch_residual_std").getAsDouble() : 0.0;
        double[] shoot = null;
        double shootBias = 0.0;
        if (object.has("shoot")) {
            JsonObject shootObject = object.getAsJsonObject("shoot");
            if (shootObject.has("weights") && shootObject.get("weights").isJsonArray()
                    && shootObject.getAsJsonArray("weights").size() > 0) {
                shoot = readWeights(shootObject, "weights");
            }
            shootBias = shootObject.has("bias") ? shootObject.get("bias").getAsDouble() : 0.0;
        }
        return new Model(yaw, pitch, empirical, gaussian, yawStd, pitchStd,
                yawQuantiles, pitchQuantiles, yawResidual, pitchResidual, shoot, shootBias);
    }

    private static double[] readFlexibleArray(JsonObject object, String key) {
        if (object == null || !object.has(key) || !object.get(key).isJsonArray()) {
            return new double[0];
        }
        JsonArray array = object.getAsJsonArray(key);
        double[] values = new double[array.size()];
        for (int i = 0; i < array.size(); i++) {
            values[i] = array.get(i).getAsDouble();
        }
        return values;
    }

    private static double sampleQuantile(double[] quantiles) {
        double u = ThreadLocalRandom.current().nextDouble();
        double position = u * (quantiles.length - 1);
        int low = (int) Math.floor(position);
        int high = Math.min(quantiles.length - 1, low + 1);
        double fraction = position - low;
        return quantiles[low] + (quantiles[high] - quantiles[low]) * fraction;
    }

    private static double[] readWeights(JsonObject object, String key) {
        if (object == null || !object.has(key) || !object.get(key).isJsonArray()) {
            return new double[FEATURES.length];
        }
        JsonArray array = object.getAsJsonArray(key);
        double[] weights = new double[FEATURES.length];
        for (int i = 0; i < weights.length && i < array.size(); i++) {
            weights[i] = array.get(i).getAsDouble();
        }
        return weights;
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    public record AimSuggestion(double yawStep, double pitchStep) {
    }

    private record Model(double[] yawWeights, double[] pitchWeights,
                         boolean empirical, boolean gaussian, double yawStd, double pitchStd,
                         double[] yawQuantiles, double[] pitchQuantiles,
                         double yawResidual, double pitchResidual,
                         double[] shootWeights, double shootBias) {
    }
}
