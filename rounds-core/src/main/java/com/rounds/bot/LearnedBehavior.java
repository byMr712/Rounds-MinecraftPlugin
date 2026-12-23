package com.rounds.bot;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.rounds.RoundsPlugin;
import org.bukkit.configuration.file.FileConfiguration;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Runtime for the offline v2 behavior-cloning MLP policy.
 *
 * <p>Never trains inside a server tick. Python trains compact 2-layer tanh MLPs
 * on real human telemetry and exports {@code behavior_policy.json} (version 2);
 * this class only evaluates tiny forward passes and falls back cleanly to
 * hand-written {@link BotAI}/{@link FakeBot} heuristics whenever the policy is
 * missing, legacy, disabled, or lacks human samples.</p>
 */
public final class LearnedBehavior {

    public static final int SUPPORTED_VERSION = 2;

    public static final String[] AIM_FEATURES = {
            "distance",
            "yaw_error",
            "pitch_error",
            "prev_yaw_error",
            "prev_pitch_error",
            "prev_yaw_step",
            "prev_pitch_step",
            "abs_yaw_error",
            "abs_pitch_error",
            "target_angular_speed",
            "target_moving",
            "on_ground",
            "reloading",
            "target_health_ratio",
            "style_aggressive_flanker",
            "style_tactical_sniper",
            "style_defensive_turtle",
            "style_erratic_brawler"
    };

    public static final String[] MOVEMENT_FEATURES = {
            "hp_ratio",
            "ammo_ratio",
            "enemy_distance",
            "enemy_cos",
            "enemy_sin",
            "under_fire",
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

    public static final String[] GOAL_FEATURES = {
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

    private static final String[] STYLES = {
            "AGGRESSIVE_FLANKER", "TACTICAL_SNIPER", "DEFENSIVE_TURTLE", "ERRATIC_BRAWLER"
    };

    private final RoundsPlugin plugin;
    private volatile AimModel aim;
    private volatile MovementModel movement;
    private volatile GoalModel goals;
    private volatile int policyVersion;
    private volatile boolean enabled;
    private volatile boolean loaded;
    private volatile boolean humanData;
    private volatile boolean requireHumanData = true;
    private volatile boolean applyShootProbability = true;
    private volatile boolean sampleAim = true;
    private volatile boolean enableMovement = true;
    private volatile boolean enableGoals = true;
    private volatile double aimNoiseScale = 0.25;
    private volatile double movementBlend = 0.25;
    private volatile double blend = 0.35;
    private volatile double maxTurnDeg = 30.0;
    private volatile int humanSamples;
    private volatile int botSamples;
    private volatile String modelPath = "behavior/behavior_policy.json";
    private volatile String lastError;

    public LearnedBehavior(RoundsPlugin plugin) {
        this.plugin = plugin;
        File dir = new File(plugin.getDataFolder(), "behavior");
        if (!dir.exists()) dir.mkdirs();
        reload();
    }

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
        policyVersion = 0;
        humanData = false;
        humanSamples = 0;
        botSamples = 0;
        aim = null;
        movement = null;
        goals = null;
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
            policyVersion = root.has("version") ? root.get("version").getAsInt() : 1;
            if (policyVersion != SUPPORTED_VERSION) {
                lastError = "unsupported policy version " + policyVersion
                        + " (retrain with tools/analysis/retrain_behavior.py to generate v" + SUPPORTED_VERSION + ")";
                return;
            }
            humanData = root.has("human_data") && root.get("human_data").getAsBoolean();
            humanSamples = root.has("human_samples") ? root.get("human_samples").getAsInt() : 0;
            botSamples = root.has("bot_samples") ? root.get("bot_samples").getAsInt() : 0;

            aim = parseAim(root.getAsJsonObject("aim"));
            movement = parseMovement(root.has("movement") && root.get("movement").isJsonObject()
                    ? root.getAsJsonObject("movement") : null);
            goals = parseGoals(root.has("goals") && root.get("goals").isJsonObject()
                    ? root.getAsJsonObject("goals") : null);
            loaded = aim != null;
            if (!loaded) lastError = "missing or invalid aim network";
        } catch (Throwable t) {
            lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            loaded = false;
            aim = null;
            movement = null;
            goals = null;
        }
    }

    private File resolveFile(String configured) {
        File file = new File(configured);
        return file.isAbsolute() ? file : new File(plugin.getDataFolder(), configured);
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

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean value) { enabled = value; }
    public boolean isLoaded() { return loaded; }
    public boolean isActive() { return enabled && loaded && (!requireHumanData || humanData); }
    public double getBlend() { return blend; }
    public void setBlend(double value) { blend = clamp(value, 0.0, 1.0); }
    public double getMaxTurnDeg() { return maxTurnDeg; }
    public double getMovementBlend() { return movementBlend; }
    public boolean isApplyShootProbability() { return applyShootProbability; }

    public boolean isShootProbabilityActive() {
        return isActive() && applyShootProbability && aim != null && aim.shootActive && aim.shootNet != null;
    }

    public boolean hasMovement() {
        return isActive() && enableMovement && movement != null && movement.active;
    }

    public boolean hasLearnedJump() {
        return isActive() && enableMovement && movement != null && movement.jumpActive && movement.jumpNet != null;
    }

    public boolean hasGoals() {
        return isActive() && enableGoals && goals != null && goals.active;
    }

    public boolean hasHoldGoal() { return hasGoals() && goals.holdActive; }
    public boolean hasRetreatGoal() { return hasGoals() && goals.retreatActive; }
    public double getGoalHoldThreshold() { return goals != null ? goals.holdThreshold : 0.55; }
    public double getGoalRetreatThreshold() { return goals != null ? goals.retreatThreshold : 0.55; }

    public String status() {
        StringBuilder sb = new StringBuilder();
        sb.append("model=").append(loaded ? "loaded(v" + policyVersion + "-mlp)" : "not-loaded")
                .append(" active=").append(isActive())
                .append(" human_data=").append(humanData)
                .append(" human_samples=").append(humanSamples)
                .append(" bot_samples=").append(botSamples)
                .append(String.format(" blend=%.2f", blend))
                .append(" aim=").append(aim == null ? "none"
                        : (sampleAim && aim.residuals2d.length > 0 ? "mlp+2d-res" : "mlp-mean"))
                .append(String.format(" noise=%.2fx", aimNoiseScale))
                .append(" move=").append(movement == null ? "none" : (hasMovement() ? "mlp" : "gated"))
                .append(" jump=").append(hasLearnedJump() ? "mlp" : "gated")
                .append(String.format(" move-blend=%.2f", movementBlend))
                .append(" goals=").append(goals == null || !enableGoals ? "none"
                        : (!goals.active ? "gated"
                        : (goals.holdActive && goals.retreatActive ? "hold+retreat"
                        : (goals.holdActive ? "hold" : "retreat"))))
                .append(" shoot=").append(isShootProbabilityActive() ? "mlp-cal" : "off");
        if (!loaded && lastError != null) sb.append(" error=").append(lastError);
        return sb.toString();
    }

    public AimSuggestion suggestAim(double distance, double yawErrorDeg, double pitchErrorDeg,
                                    double prevYawErrorDeg, double prevPitchErrorDeg,
                                    double prevYawStepDeg, double prevPitchStepDeg,
                                    double targetAngularSpeedDeg, boolean targetMoving,
                                    boolean onGround, boolean reloading,
                                    double targetHealthRatio, String style) {
        return suggestAim(distance, yawErrorDeg, pitchErrorDeg, prevYawErrorDeg, prevPitchErrorDeg,
                prevYawStepDeg, prevPitchStepDeg, targetAngularSpeedDeg, targetMoving,
                onGround, reloading, targetHealthRatio, style, 0.5);
    }

    public AimSuggestion suggestAim(double distance, double yawErrorDeg, double pitchErrorDeg,
                                    double prevYawErrorDeg, double prevPitchErrorDeg,
                                    double prevYawStepDeg, double prevPitchStepDeg,
                                    double targetAngularSpeedDeg, boolean targetMoving,
                                    boolean onGround, boolean reloading,
                                    double targetHealthRatio, String style, double skillFactor) {
        AimModel model = this.aim;
        if (!isActive() || model == null) return null;
        double[] x = normalize(buildAimFeatures(distance, yawErrorDeg, pitchErrorDeg,
                prevYawErrorDeg, prevPitchErrorDeg, prevYawStepDeg, prevPitchStepDeg,
                targetAngularSpeedDeg, targetMoving, onGround, reloading, targetHealthRatio, style),
                model.mean, model.std);
        double[] out = model.net.forward(x);
        double yaw = out[0] * model.outputScaleDeg;
        double pitch = out[1] * model.outputScaleDeg;
        if (!Double.isFinite(yaw) || !Double.isFinite(pitch)) return null;

        if (sampleAim && model.residuals2d.length > 0 && aimNoiseScale > 0.0) {
            double skill = clamp(skillFactor, 0.0, 1.0);
            // High-level bots keep crisp tracking with much smaller human residual jitter.
            double levelNoise = 1.0 - 0.80 * skill;
            double[] res = model.residuals2d[ThreadLocalRandom.current().nextInt(model.residuals2d.length)];
            yaw += res[0] * model.outputScaleDeg * aimNoiseScale * levelNoise;
            pitch += res[1] * model.outputScaleDeg * aimNoiseScale * levelNoise;
        }
        yaw = clamp(yaw, -maxTurnDeg, maxTurnDeg);
        pitch = clamp(pitch, -maxTurnDeg * 0.7, maxTurnDeg * 0.7);
        return new AimSuggestion(yaw, pitch);
    }

    public double shootProbability(double distance, double yawErrorDeg, double pitchErrorDeg,
                                   double prevYawErrorDeg, double prevPitchErrorDeg,
                                   double prevYawStepDeg, double prevPitchStepDeg,
                                   double targetAngularSpeedDeg, boolean targetMoving,
                                   boolean onGround, boolean reloading,
                                   double targetHealthRatio, String style) {
        AimModel model = this.aim;
        if (!isShootProbabilityActive() || model == null) return 0.5;
        double[] x = normalize(buildAimFeatures(distance, yawErrorDeg, pitchErrorDeg,
                prevYawErrorDeg, prevPitchErrorDeg, prevYawStepDeg, prevPitchStepDeg,
                targetAngularSpeedDeg, targetMoving, onGround, reloading, targetHealthRatio, style),
                model.mean, model.std);
        double[] out = model.shootNet.forward(x);
        return Double.isFinite(out[0]) ? sigmoid(out[0]) : 0.5;
    }

    public MovementSuggestion suggestMovement(double hpRatio, double ammoRatio, double enemyDistance,
                                              double enemyCos, double enemySin, boolean underFire,
                                              boolean onGround, boolean shieldActive, boolean reloading,
                                              boolean insideZone, double edgeDistance,
                                              double prevForward, double prevRight, String style) {
        MovementModel model = this.movement;
        if (!isActive() || model == null || (!hasMovement() && !hasLearnedJump())) return null;
        double[] f = new double[MOVEMENT_FEATURES.length];
        f[0] = clamp(hpRatio, 0.0, 1.0);
        f[1] = clamp(ammoRatio, 0.0, 1.0);
        f[2] = clamp(enemyDistance / 32.0, 0.0, 4.0);
        f[3] = clamp(enemyCos, -1.0, 1.0);
        f[4] = clamp(enemySin, -1.0, 1.0);
        f[5] = underFire ? 1.0 : 0.0;
        f[6] = onGround ? 1.0 : 0.0;
        f[7] = shieldActive ? 1.0 : 0.0;
        f[8] = reloading ? 1.0 : 0.0;
        f[9] = insideZone ? 1.0 : 0.0;
        f[10] = clamp(edgeDistance / 20.0, 0.0, 2.0);
        f[11] = clamp(prevForward, -1.0, 1.0);
        f[12] = clamp(prevRight, -1.0, 1.0);
        writeStyleOneHot(f, 13, style);
        double[] x = normalize(f, model.mean, model.std);

        double forward = 0.0;
        double right = 0.0;
        if (hasMovement()) {
            double[] out = model.net.forward(x);
            forward = clamp(out[0], -1.0, 1.0);
            right = clamp(out[1], -1.0, 1.0);
        }
        double jump = 0.0;
        if (hasLearnedJump()) {
            double[] out = model.jumpNet.forward(x);
            jump = Double.isFinite(out[0]) ? sigmoid(out[0]) : 0.0;
        }
        if (!Double.isFinite(forward) || !Double.isFinite(right)) return null;
        return new MovementSuggestion(forward, right, jump);
    }

    public GoalSuggestion suggestGoals(double hpRatio, double ammoRatio, double enemyDistance,
                                       boolean underFire, boolean onGround, boolean shieldActive,
                                       boolean reloading, boolean insideZone, double edgeDistance,
                                       double coverNodes8m, double nearestCoverM, String style) {
        GoalModel model = this.goals;
        if (!hasGoals() || model == null) return null;
        double[] f = new double[GOAL_FEATURES.length];
        f[0] = clamp(hpRatio, 0.0, 1.0);
        f[1] = clamp(ammoRatio, 0.0, 1.0);
        f[2] = clamp(enemyDistance / 32.0, 0.0, 4.0);
        f[3] = underFire ? 1.0 : 0.0;
        f[4] = onGround ? 1.0 : 0.0;
        f[5] = shieldActive ? 1.0 : 0.0;
        f[6] = reloading ? 1.0 : 0.0;
        f[7] = insideZone ? 1.0 : 0.0;
        f[8] = clamp(edgeDistance / 20.0, 0.0, 2.0);
        f[9] = clamp(coverNodes8m / 4.0, 0.0, 2.0);
        f[10] = clamp(nearestCoverM / 8.0, 0.0, 2.0);
        writeStyleOneHot(f, 11, style);
        double[] x = normalize(f, model.mean, model.std);
        double[] out = model.net.forward(x);
        double hold = sigmoid(out[0]);
        double retreat = sigmoid(out[1]);
        if (!Double.isFinite(hold) || !Double.isFinite(retreat)) return null;
        return new GoalSuggestion(hold, retreat);
    }

    private static double[] buildAimFeatures(double distance, double yawErrorDeg, double pitchErrorDeg,
                                             double prevYawErrorDeg, double prevPitchErrorDeg,
                                             double prevYawStepDeg, double prevPitchStepDeg,
                                             double targetAngularSpeedDeg, boolean targetMoving,
                                             boolean onGround, boolean reloading,
                                             double targetHealthRatio, String style) {
        double[] f = new double[AIM_FEATURES.length];
        double ye = clamp(yawErrorDeg / 180.0, -2.0, 2.0);
        double pe = clamp(pitchErrorDeg / 90.0, -2.0, 2.0);
        f[0] = clamp(distance / 32.0, 0.0, 4.0);
        f[1] = ye;
        f[2] = pe;
        f[3] = clamp(prevYawErrorDeg / 180.0, -2.0, 2.0);
        f[4] = clamp(prevPitchErrorDeg / 90.0, -2.0, 2.0);
        f[5] = clamp(prevYawStepDeg / 60.0, -1.0, 1.0);
        f[6] = clamp(prevPitchStepDeg / 60.0, -1.0, 1.0);
        f[7] = Math.abs(ye);
        f[8] = Math.abs(pe);
        f[9] = clamp(targetAngularSpeedDeg / 180.0, 0.0, 4.0);
        f[10] = targetMoving ? 1.0 : 0.0;
        f[11] = onGround ? 1.0 : 0.0;
        f[12] = reloading ? 1.0 : 0.0;
        f[13] = clamp(targetHealthRatio, 0.0, 1.0);
        writeStyleOneHot(f, 14, style);
        return f;
    }

    private static void writeStyleOneHot(double[] f, int offset, String style) {
        String key = style != null ? style.toUpperCase() : "";
        for (int i = 0; i < STYLES.length; i++) {
            f[offset + i] = STYLES[i].equals(key) ? 1.0 : 0.0;
        }
    }

    private static double[] normalize(double[] f, double[] mean, double[] std) {
        double[] out = new double[f.length];
        for (int i = 0; i < f.length; i++) {
            double m = i < mean.length ? mean[i] : 0.0;
            double s = i < std.length ? std[i] : 1.0;
            out[i] = (f[i] - m) / (s < 1e-6 ? 1.0 : s);
        }
        return out;
    }

    private static AimModel parseAim(JsonObject obj) {
        if (obj == null) return null;
        JsonObject norm = obj.getAsJsonObject("normalization");
        Mlp net = parseMlp(obj.getAsJsonObject("network"), AIM_FEATURES.length, 2);
        if (norm == null || net == null) return null;
        double[] mean = readDoubleArray(norm, "mean", AIM_FEATURES.length);
        double[] std = fixStd(readDoubleArray(norm, "std", AIM_FEATURES.length));
        double scale = obj.has("output_scale_deg") ? obj.get("output_scale_deg").getAsDouble() : 60.0;
        double[][] res2d = readMatrix(obj, "residuals_2d");
        boolean shootActive = false;
        Mlp shootNet = null;
        if (obj.has("shoot") && obj.get("shoot").isJsonObject()) {
            JsonObject shoot = obj.getAsJsonObject("shoot");
            shootActive = shoot.has("active") && shoot.get("active").getAsBoolean();
            if (shoot.has("network") && shoot.get("network").isJsonObject()) {
                shootNet = parseMlp(shoot.getAsJsonObject("network"), AIM_FEATURES.length, 1);
            }
        }
        return new AimModel(mean, std, scale, net, res2d, shootActive, shootNet);
    }

    private static MovementModel parseMovement(JsonObject obj) {
        if (obj == null) return null;
        JsonObject norm = obj.getAsJsonObject("normalization");
        Mlp net = parseMlp(obj.getAsJsonObject("network"), MOVEMENT_FEATURES.length, 2);
        if (norm == null || net == null) return null;
        double[] mean = readDoubleArray(norm, "mean", MOVEMENT_FEATURES.length);
        double[] std = fixStd(readDoubleArray(norm, "std", MOVEMENT_FEATURES.length));
        boolean active = obj.has("active") && obj.get("active").getAsBoolean();
        boolean jumpActive = obj.has("jump_active") && obj.get("jump_active").getAsBoolean();
        Mlp jumpNet = obj.has("jump_network") && obj.get("jump_network").isJsonObject()
                ? parseMlp(obj.getAsJsonObject("jump_network"), MOVEMENT_FEATURES.length, 1) : null;
        return new MovementModel(mean, std, net, jumpNet, active, jumpActive);
    }

    private static GoalModel parseGoals(JsonObject obj) {
        if (obj == null) return null;
        JsonObject norm = obj.getAsJsonObject("normalization");
        Mlp net = parseMlp(obj.getAsJsonObject("network"), GOAL_FEATURES.length, 2);
        if (norm == null || net == null) return null;
        double[] mean = readDoubleArray(norm, "mean", GOAL_FEATURES.length);
        double[] std = fixStd(readDoubleArray(norm, "std", GOAL_FEATURES.length));
        double holdThr = obj.has("hold_threshold") ? obj.get("hold_threshold").getAsDouble() : 0.55;
        double retreatThr = obj.has("retreat_threshold") ? obj.get("retreat_threshold").getAsDouble() : 0.55;
        boolean active = obj.has("active") && obj.get("active").getAsBoolean();
        boolean holdActive = obj.has("hold_active") && obj.get("hold_active").getAsBoolean();
        boolean retreatActive = obj.has("retreat_active") && obj.get("retreat_active").getAsBoolean();
        return new GoalModel(mean, std, net, holdThr, retreatThr, active, holdActive, retreatActive);
    }

    private static Mlp parseMlp(JsonObject obj, int expectedIn, int expectedOut) {
        if (obj == null || !obj.has("layers") || !obj.get("layers").isJsonArray()) return null;
        JsonArray layersJson = obj.getAsJsonArray("layers");
        if (layersJson.size() == 0) return null;
        Layer[] layers = new Layer[layersJson.size()];
        int prev = expectedIn;
        for (int i = 0; i < layersJson.size(); i++) {
            JsonObject lObj = layersJson.get(i).getAsJsonObject();
            double[][] w = readMatrix(lObj, "w");
            double[] b = readDoubleArray(lObj, "b", w.length);
            if (w.length == 0 || w[0].length != prev) return null;
            layers[i] = new Layer(w, b);
            prev = b.length;
        }
        return prev == expectedOut ? new Mlp(layers) : null;
    }

    private static double[] readDoubleArray(JsonObject obj, String key, int length) {
        double[] values = new double[length];
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonArray()) return values;
        JsonArray arr = obj.getAsJsonArray(key);
        for (int i = 0; i < length && i < arr.size(); i++) {
            values[i] = arr.get(i).getAsDouble();
        }
        return values;
    }

    private static double[][] readMatrix(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonArray()) return new double[0][0];
        JsonArray rows = obj.getAsJsonArray(key);
        double[][] out = new double[rows.size()][];
        for (int i = 0; i < rows.size(); i++) {
            JsonArray row = rows.get(i).getAsJsonArray();
            double[] v = new double[row.size()];
            for (int j = 0; j < row.size(); j++) v[j] = row.get(j).getAsDouble();
            out[i] = v;
        }
        return out;
    }

    private static double[] fixStd(double[] std) {
        for (int i = 0; i < std.length; i++) {
            if (!Double.isFinite(std[i]) || std[i] < 1e-6) std[i] = 1.0;
        }
        return std;
    }

    private static double sigmoid(double value) {
        return 1.0 / (1.0 + Math.exp(-clamp(value, -30.0, 30.0)));
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private record Layer(double[][] w, double[] b) {
    }

    private record Mlp(Layer[] layers) {
        double[] forward(double[] input) {
            double[] cur = input;
            for (int l = 0; l < layers.length; l++) {
                Layer layer = layers[l];
                boolean activate = l < layers.length - 1;
                double[] next = new double[layer.b.length];
                for (int r = 0; r < layer.w.length; r++) {
                    double[] row = layer.w[r];
                    double sum = layer.b[r];
                    for (int c = 0; c < row.length; c++) sum += row[c] * cur[c];
                    next[r] = activate ? Math.tanh(sum) : sum;
                }
                cur = next;
            }
            return cur;
        }
    }

    public record AimSuggestion(double yawStep, double pitchStep) {
    }

    public record MovementSuggestion(double forward, double right, double jumpProbability) {
    }

    public record GoalSuggestion(double holdProbability, double retreatProbability) {
    }

    private record AimModel(double[] mean, double[] std, double outputScaleDeg, Mlp net,
                            double[][] residuals2d, boolean shootActive, Mlp shootNet) {
    }

    private record MovementModel(double[] mean, double[] std, Mlp net, Mlp jumpNet,
                                 boolean active, boolean jumpActive) {
    }

    private record GoalModel(double[] mean, double[] std, Mlp net,
                             double holdThreshold, double retreatThreshold,
                             boolean active, boolean holdActive, boolean retreatActive) {
    }
}
