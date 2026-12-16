package com.rounds.bot;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.rounds.RoundsPlugin;
import org.bukkit.configuration.file.FileConfiguration;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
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

    public static final String[] MOVEMENT_FEATURES = {
            "bias",
            "hp_ratio",
            "ammo_ratio",
            "enemy_distance",
            "on_ground",
            "shield_active",
            "reloading",
            "inside_zone",
            "edge_distance",
            "prev_forward",
            "prev_right",
            "style_aggressive_flanker",
            "style_tactical_sniper",
            "style_defensive_turtle",
            "style_erratic_brawler"
    };
    private static final int MOVEMENT_FEATURE_COUNT = MOVEMENT_FEATURES.length;

    public static final String[] GOAL_FEATURES = {
            "bias",
            "hp_ratio",
            "ammo_ratio",
            "enemy_distance",
            "under_fire",
            "on_ground",
            "shield_active",
            "reloading",
            "inside_zone",
            "edge_distance",
            "cover_nodes_8m",
            "nearest_cover_m",
            "style_aggressive_flanker",
            "style_tactical_sniper",
            "style_defensive_turtle",
            "style_erratic_brawler"
    };
    private static final int GOAL_FEATURE_COUNT = GOAL_FEATURES.length;

    private static final String[] STYLES = {
            "AGGRESSIVE_FLANKER", "TACTICAL_SNIPER", "DEFENSIVE_TURTLE", "ERRATIC_BRAWLER"
    };

    private final RoundsPlugin plugin;
    private final Map<String, Model> styles = new ConcurrentHashMap<>();
    private volatile Model global;
    private volatile MovementModel movement;
    private volatile GoalModel goals;
    private volatile boolean movementActive;
    private volatile boolean jumpActive;
    private volatile boolean enableMovement = true;
    private volatile double movementBlend = 0.25;
    private volatile boolean enableGoals = true;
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
                        "behavior_policy.json is extracted from the plugin on first start.\n"
                                + "Replace it with a policy trained on your own server, or set\n"
                                + "bots.learned-behavior.enabled: false in config.yml.\n"
                                + "After replacing the file run /rbot policy reload.\n"
                                + "The policy works even when gameplay recording is disabled.\n"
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
        applyShootProbability = config.getBoolean("bots.learned-behavior.apply-shoot-probability", true);
        sampleAim = config.getBoolean("bots.learned-behavior.sample-aim", true);
        aimNoiseScale = clamp(config.getDouble("bots.learned-behavior.aim-noise-scale", 0.25), 0.0, 3.0);
        movementBlend = clamp(config.getDouble("bots.learned-behavior.movement-blend", 0.25), 0.0, 1.0);
        enableMovement = config.getBoolean("bots.learned-behavior.apply-movement", true);
        enableGoals = config.getBoolean("bots.learned-behavior.apply-goals", true);
        blend = clamp(config.getDouble("bots.learned-behavior.blend", 0.35), 0.0, 1.0);
        maxTurnDeg = clamp(config.getDouble("bots.learned-behavior.max-turn-deg", 30.0), 1.0, 90.0);
        modelPath = config.getString("bots.learned-behavior.file", "behavior/behavior_policy.json");
        loaded = false;
        humanData = false;
        humanSamples = 0;
        botSamples = 0;
        global = null;
        movement = null;
        goals = null;
        movementActive = false;
        jumpActive = false;
        styles.clear();
        lastError = null;
        if (!enabled || !config.getBoolean("bots.learned-behavior.auto-load", true)) return;

        File file = resolveFile(modelPath);
        if (!file.isFile() && "behavior/behavior_policy.json".equals(modelPath.replace('\\', '/'))) {
            extractBundledPolicy(file);
        }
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
            movement = parseMovement(root.getAsJsonObject("movement"));
            movementActive = movement != null && movement.active && enableMovement;
            jumpActive = movement != null && movement.jumpActive && enableMovement;
            goals = parseGoals(root.getAsJsonObject("goals"));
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

    private void extractBundledPolicy(File target) {
        try (InputStream in = plugin.getResource("behavior/behavior_policy.json")) {
            if (in == null) return;
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            Files.copy(in, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable ignored) {
        }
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

    public boolean isShootProbabilityActive() {
        if (!isActive() || !applyShootProbability) return false;
        if (global != null && global.shootWeights != null && global.shootWeights.length > 0) return true;
        for (Model model : styles.values()) {
            if (model != null && model.shootWeights != null && model.shootWeights.length > 0) return true;
        }
        return false;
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
                .append(String.format(" noise=%.2fx", aimNoiseScale))
                .append(" move=").append(movement == null ? "none"
                        : (movementActive ? (jumpActive ? "learned" : "learned-nojump")
                        : (jumpActive ? "gated-jump" : "gated")))
                .append(String.format(" move-blend=%.2f", movementBlend))
                .append(" goals=").append(goals == null || !enableGoals ? "none"
                        : (!goals.active ? "gated"
                        : (goals.holdActive && goals.retreatActive ? "hold+retreat"
                        : (goals.holdActive ? "hold" : (goals.retreatActive ? "retreat" : "gated")))))
                .append(" shoot=").append(isShootProbabilityActive() ? "learned" : "off");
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

    public double getMovementBlend() {
        return movementBlend;
    }

    public boolean hasMovement() {
        return isActive() && movementActive;
    }

    public boolean hasLearnedJump() {
        return isActive() && jumpActive;
    }

    /**
     * Predicts the human forward/right movement and jump tendency for one tick.
     * Movement is expressed relative to the bot's yaw, in the same normalized
     * units as the training labels (1.0 is roughly sprint speed).
     *
     * @return suggestion or null when the movement head is absent or gated
     */
    public MovementSuggestion suggestMovement(double hpRatio, double ammoRatio, double enemyDistance,
                                              boolean onGround, boolean shieldActive, boolean reloading,
                                              boolean insideZone, double edgeDistance,
                                              double prevForward, double prevRight, String style) {
        if (!isActive() || movement == null || (!movementActive && !jumpActive)) return null;
        String key = style != null ? style.toUpperCase() : "";
        MovementWeights weights = movement.styles.getOrDefault(key, movement.global);
        double[] features = movementFeatures(hpRatio, ammoRatio, enemyDistance, onGround,
                shieldActive, reloading, insideZone, edgeDistance, prevForward, prevRight, style);
        double[] normalized = new double[features.length];
        for (int i = 0; i < features.length; i++) {
            double m = i < movement.mean.length ? movement.mean[i] : 0.0;
            double s = i < movement.std.length ? movement.std[i] : 1.0;
            normalized[i] = (features[i] - m) / (s < 1e-6 ? 1.0 : s);
        }
        double forward = 0.0;
        double right = 0.0;
        if (movementActive) {
            forward = clamp(dot(weights.forward, normalized), -1.0, 1.0);
            right = clamp(dot(weights.right, normalized), -1.0, 1.0);
        }
        double jump = 0.0;
        if (jumpActive && weights.jump != null && weights.jump.length == MOVEMENT_FEATURE_COUNT) {
            double z = dot(weights.jump, normalized);
            jump = 1.0 / (1.0 + Math.exp(-Math.max(-30.0, Math.min(30.0, z))));
        }
        if (!Double.isFinite(forward) || !Double.isFinite(right)) return null;
        return new MovementSuggestion(forward, right, jump);
    }

    private double[] movementFeatures(double hpRatio, double ammoRatio, double enemyDistance,
                                     boolean onGround, boolean shieldActive, boolean reloading,
                                     boolean insideZone, double edgeDistance,
                                     double prevForward, double prevRight, String style) {
        double[] f = new double[MOVEMENT_FEATURE_COUNT];
        f[0] = 1.0;
        f[1] = clamp(hpRatio, 0.0, 1.0);
        f[2] = clamp(ammoRatio, 0.0, 1.0);
        f[3] = clamp(enemyDistance / 32.0, 0.0, 4.0);
        f[4] = onGround ? 1.0 : 0.0;
        f[5] = shieldActive ? 1.0 : 0.0;
        f[6] = reloading ? 1.0 : 0.0;
        f[7] = insideZone ? 1.0 : 0.0;
        f[8] = clamp(edgeDistance / 20.0, 0.0, 2.0);
        f[9] = clamp(prevForward, -1.0, 1.0);
        f[10] = clamp(prevRight, -1.0, 1.0);
        String key = style != null ? style.toUpperCase() : "";
        for (int i = 0; i < STYLES.length; i++) {
            f[11 + i] = STYLES[i].equals(key) ? 1.0 : 0.0;
        }
        return f;
    }

    public boolean hasGoals() {
        return isActive() && goals != null && goals.active && enableGoals;
    }

    public boolean hasHoldGoal() {
        return hasGoals() && goals.holdActive;
    }

    public boolean hasRetreatGoal() {
        return hasGoals() && goals.retreatActive;
    }

    public double getGoalHoldThreshold() {
        return goals != null ? goals.holdThreshold : 0.60;
    }

    public double getGoalRetreatThreshold() {
        return goals != null ? goals.retreatThreshold : 0.65;
    }

    /**
     * Human chances of pausing and of retreating/covering in this situation.
     * The values are independent binary probabilities, not shares of one softmax.
     */
    public GoalSuggestion suggestGoals(double hpRatio, double ammoRatio, double enemyDistance,
                                       boolean underFire, boolean onGround, boolean shieldActive,
                                       boolean reloading, boolean insideZone, double edgeDistance,
                                       double coverNodes8m, double nearestCoverM, String style) {
        if (!hasGoals()) return null;
        double[] features = goalFeatures(hpRatio, ammoRatio, enemyDistance, underFire, onGround,
                shieldActive, reloading, insideZone, edgeDistance, coverNodes8m, nearestCoverM, style);
        double[] normalized = new double[features.length];
        for (int i = 0; i < features.length; i++) {
            double m = i < goals.mean.length ? goals.mean[i] : 0.0;
            double s = i < goals.std.length ? goals.std[i] : 1.0;
            normalized[i] = (features[i] - m) / (s < 1e-6 ? 1.0 : s);
        }
        double hold = sigmoid(dot(goals.holdWeights, normalized));
        double retreat = sigmoid(dot(goals.retreatWeights, normalized));
        if (!Double.isFinite(hold) || !Double.isFinite(retreat)) return null;
        return new GoalSuggestion(hold, retreat);
    }

    private double[] goalFeatures(double hpRatio, double ammoRatio, double enemyDistance,
                                  boolean underFire, boolean onGround, boolean shieldActive,
                                  boolean reloading, boolean insideZone, double edgeDistance,
                                  double coverNodes8m, double nearestCoverM, String style) {
        double[] f = new double[GOAL_FEATURE_COUNT];
        f[0] = 1.0;
        f[1] = clamp(hpRatio, 0.0, 1.0);
        f[2] = clamp(ammoRatio, 0.0, 1.0);
        f[3] = clamp(enemyDistance / 32.0, 0.0, 4.0);
        f[4] = underFire ? 1.0 : 0.0;
        f[5] = onGround ? 1.0 : 0.0;
        f[6] = shieldActive ? 1.0 : 0.0;
        f[7] = reloading ? 1.0 : 0.0;
        f[8] = insideZone ? 1.0 : 0.0;
        f[9] = clamp(edgeDistance / 20.0, 0.0, 2.0);
        f[10] = clamp(coverNodes8m / 4.0, 0.0, 2.0);
        f[11] = clamp(nearestCoverM / 8.0, 0.0, 2.0);
        String key = style != null ? style.toUpperCase() : "";
        for (int i = 0; i < STYLES.length; i++) {
            f[12 + i] = STYLES[i].equals(key) ? 1.0 : 0.0;
        }
        return f;
    }

    private static double sigmoid(double value) {
        double z = clamp(value, -30.0, 30.0);
        return 1.0 / (1.0 + Math.exp(-z));
    }

    private double[] features(double distance, double yawErrorDeg, double pitchErrorDeg,                              double targetAngularSpeedDeg, boolean targetMoving,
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
        return readArray(object, key, FEATURES.length);
    }

    private static double[] readArray(JsonObject object, String key, int length) {
        double[] values = new double[length];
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

    private static MovementModel parseMovement(JsonObject object) {
        if (object == null || !object.has("global") || !object.get("global").isJsonObject()) {
            return null;
        }
        JsonObject normalization = object.has("normalization")
                ? object.getAsJsonObject("normalization") : new JsonObject();
        double[] mean = readArray(normalization, "mean", MOVEMENT_FEATURE_COUNT);
        double[] std = readArray(normalization, "std", MOVEMENT_FEATURE_COUNT);
        for (int i = 0; i < std.length; i++) {
            if (!Double.isFinite(std[i]) || std[i] < 1e-6) std[i] = 1.0;
        }
        MovementWeights global = parseMovementWeights(object.getAsJsonObject("global"));
        if (global == null) return null;
        Map<String, MovementWeights> styles = new ConcurrentHashMap<>();
        if (object.has("styles") && object.get("styles").isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : object.getAsJsonObject("styles").entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                MovementWeights weights = parseMovementWeights(entry.getValue().getAsJsonObject());
                if (weights != null) styles.put(entry.getKey().toUpperCase(), weights);
            }
        }
        boolean active = !object.has("active") || object.get("active").getAsBoolean();
        boolean jumpActive = object.has("jump_active") && object.get("jump_active").getAsBoolean();
        return new MovementModel(mean, std, global, styles, active, jumpActive);
    }

    private static MovementWeights parseMovementWeights(JsonObject object) {
        double[] forward = parseWeights(object, "forward_weights", MOVEMENT_FEATURE_COUNT);
        double[] right = parseWeights(object, "right_weights", MOVEMENT_FEATURE_COUNT);
        if (forward == null || right == null) return null;
        double[] jump = parseWeights(object, "jump_weights", MOVEMENT_FEATURE_COUNT);
        return new MovementWeights(forward, right, jump);
    }

    private static GoalModel parseGoals(JsonObject object) {
        if (object == null || !object.has("hold_weights")) return null;
        JsonObject normalization = object.has("normalization")
                ? object.getAsJsonObject("normalization") : new JsonObject();
        double[] mean = readArray(normalization, "mean", GOAL_FEATURE_COUNT);
        double[] std = readArray(normalization, "std", GOAL_FEATURE_COUNT);
        for (int i = 0; i < std.length; i++) {
            if (!Double.isFinite(std[i]) || std[i] < 1e-6) std[i] = 1.0;
        }
        double[] hold = parseWeights(object, "hold_weights", GOAL_FEATURE_COUNT);
        double[] retreat = parseWeights(object, "retreat_weights", GOAL_FEATURE_COUNT);
        if (hold == null || retreat == null) return null;
        double holdThreshold = object.has("hold_threshold")
                ? object.get("hold_threshold").getAsDouble() : 0.60;
        double retreatThreshold = object.has("retreat_threshold")
                ? object.get("retreat_threshold").getAsDouble() : 0.65;
        boolean active = object.has("active") && object.get("active").getAsBoolean();
        boolean holdActive = object.has("hold_active") && object.get("hold_active").getAsBoolean();
        boolean retreatActive = object.has("retreat_active") && object.get("retreat_active").getAsBoolean();
        return new GoalModel(mean, std, hold, retreat, holdThreshold, retreatThreshold,
                active, holdActive, retreatActive);
    }

    private static double[] parseWeights(JsonObject object, String key, int length) {
        if (object == null || !object.has(key) || !object.get(key).isJsonArray()) return null;
        JsonArray array = object.getAsJsonArray(key);
        if (array.size() < length) return null;
        double[] weights = new double[length];
        for (int i = 0; i < length; i++) {
            weights[i] = array.get(i).getAsDouble();
        }
        return weights;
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

    public record MovementSuggestion(double forward, double right, double jumpProbability) {
    }

    public record GoalSuggestion(double holdProbability, double retreatProbability) {
    }

    private record GoalModel(double[] mean, double[] std, double[] holdWeights, double[] retreatWeights,
                             double holdThreshold, double retreatThreshold,
                             boolean active, boolean holdActive, boolean retreatActive) {
    }

    private record MovementWeights(double[] forward, double[] right, double[] jump) {
    }

    private record MovementModel(double[] mean, double[] std, MovementWeights global,
                                 Map<String, MovementWeights> styles,
                                 boolean active, boolean jumpActive) {
    }

    private record Model(double[] yawWeights, double[] pitchWeights,
                         boolean empirical, boolean gaussian, double yawStd, double pitchStd,
                         double[] yawQuantiles, double[] pitchQuantiles,
                         double yawResidual, double pitchResidual,
                         double[] shootWeights, double shootBias) {
    }
}
