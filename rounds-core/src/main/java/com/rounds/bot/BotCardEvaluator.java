package com.rounds.bot;

import com.rounds.RoundsPlugin;
import com.rounds.cards.Card;
import com.rounds.player.PlayerData;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Human-first card draft evaluator.
 *
 * <p>The evaluator combines explicit playstyle preferences, deck synergy,
 * match context, custom card weights and a learned per-family multiplier.
 * It is deliberately lightweight: a handful of numbers, no neural network
 * inside the server tick.</p>
 *
 * <p>Learning is a safe contextual bandit. After each round the picked family
 * receives a small reward update based on the round outcome, damage and kills.
 * The update happens once per round, never per tick, and weights are clamped.</p>
 */
public final class BotCardEvaluator {

    public record Choice(int slot, double[] scores, String reason) {}

    private final RoundsPlugin plugin;
    private final File file;
    private final Map<BotAI.BotPlaystyle, Map<Integer, Double>> weights = new EnumMap<>(BotAI.BotPlaystyle.class);
    private final Map<UUID, Integer> activePicks = new HashMap<>();
    private volatile boolean dirty;

    public BotCardEvaluator(RoundsPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "bot_card_weights.yml");
        for (BotAI.BotPlaystyle style : BotAI.BotPlaystyle.values()) {
            weights.put(style, new HashMap<>());
        }
        load();
    }

    public Choice choose(FakeBot bot, List<Card> cards) {
        if (cards == null || cards.isEmpty()) return new Choice(0, new double[0], "empty");
        double[] scores = scoreAll(bot, cards);
        int best = 0;
        for (int i = 1; i < scores.length; i++) if (scores[i] > scores[best]) best = i;

        double skill = bot != null ? bot.getSkillFactor() : 0.5;
        double epsilon = Math.max(0.04, 0.30 - 0.26 * skill);
        if (plugin.getRoundsConfig() != null) {
            epsilon = Math.max(epsilon, plugin.getRoundsConfig().getBotCardExploration());
        }
        if (ThreadLocalRandom.current().nextDouble() < epsilon) {
            // Weighted exploration: still prefers good cards, but not deterministically.
            double total = 0.0;
            for (double s : scores) total += Math.max(0.01, s);
            double roll = ThreadLocalRandom.current().nextDouble() * total;
            for (int i = 0; i < scores.length; i++) {
                roll -= Math.max(0.01, scores[i]);
                if (roll <= 0.0) return new Choice(i, scores, "exploration");
            }
        }
        return new Choice(best, scores, "model_argmax");
    }

    public double[] scoreAll(FakeBot bot, List<Card> cards) {
        double[] scores = new double[cards.size()];
        if (cards.isEmpty()) return scores;
        BotAI.BotPlaystyle style = bot != null ? bot.getPlaystyle() : BotAI.BotPlaystyle.AGGRESSIVE_FLANKER;
        PlayerData data = bot != null ? bot.getPlayerData() : null;
        double skill = bot != null ? bot.getSkillFactor() : 0.5;
        double healthRatio = 1.0;
        if (bot != null && bot.getBukkitPlayer() != null) {
            healthRatio = bot.getBukkitPlayer().getHealth() / Math.max(1.0, bot.getBukkitPlayer().getMaxHealth());
        }
        Map<Integer, Double> styleWeights = weights.get(style);
        com.rounds.api.bot.BotView botView = bot != null ? new com.rounds.api.impl.BotViewImpl(bot) : null;

        for (int i = 0; i < cards.size(); i++) {
            Card card = cards.get(i);
            if (card == null) {
                scores[i] = 0.0;
                continue;
            }
            double rarity = 1.0 + (card.getRarity() != null ? card.getRarity().ordinal() * 0.16 : 0.0);
            double styleScore = styleScore(style, card, healthRatio);
            double synergy = synergy(data, card);
            double learned = styleWeights.getOrDefault(card.getFamilyId(), 1.0);
            double custom = 1.0;
            if (card instanceof com.rounds.api.impl.CustomCardAdapter adapter) {
                try {
                    custom = adapter.getCustomCard().evaluateForBot(botView);
                    if (Double.isNaN(custom) || Double.isInfinite(custom)) custom = 1.0;
                    custom = Math.max(0.0, Math.min(2.0, custom));
                } catch (Throwable ignored) {
                    custom = 1.0;
                }
            }
            // A small amount of human-like noise; skill reduces the spread.
            double noise = 1.0 + (ThreadLocalRandom.current().nextDouble() - 0.5) * (0.22 * (1.0 - skill));
            double score = rarity * styleScore * synergy * learned * custom * noise;
            scores[i] = Math.max(0.01, score);
        }
        return scores;
    }

    public void recordPick(FakeBot bot, Card card) {
        if (bot == null || card == null) return;
        activePicks.put(bot.getUniqueId(), card.getFamilyId());
    }

    public void onRoundEnd(FakeBot bot, boolean won, double damage, int kills) {
        if (bot == null) return;
        Integer family = activePicks.remove(bot.getUniqueId());
        if (family == null) return;
        double reward = (won ? 0.70 : 0.0)
                + 0.20 * Math.min(1.0, Math.max(0.0, damage / 100.0))
                + 0.10 * Math.min(1.0, Math.max(0.0, kills / 5.0));
        Map<Integer, Double> map = weights.get(bot.getPlaystyle());
        double current = map.getOrDefault(family, 1.0);
        double updated = current + 0.025 * (reward - 0.5);
        map.put(family, Math.max(0.55, Math.min(1.75, updated)));
        dirty = true;
    }

    public void onGameEnd() {
        save();
        activePicks.clear();
    }

    public void reload() {
        weights.values().forEach(Map::clear);
        load();
    }

    public void shutdown() {
        save();
    }

    public Map<Integer, Double> weightsFor(BotAI.BotPlaystyle style) {
        return new LinkedHashMap<>(weights.getOrDefault(style, Map.of()));
    }

    private double styleScore(BotAI.BotPlaystyle style, Card card, double healthRatio) {
        double score = 1.0;
        for (Map.Entry<String, Double> effect : card.getEffects().entrySet()) {
            String key = effect.getKey().toLowerCase(Locale.ROOT).replace('_', '-');
            double value = effect.getValue() != null ? effect.getValue() : 0.0;
            double affinity = affinity(style, key);
            if (healthRatio <= 0.45 && (key.equals("hp") || key.equals("heal") || key.startsWith("shield")
                    || key.equals("decay") || key.equals("lifesteal-aura"))) {
                affinity += 0.55;
            }
            if (healthRatio >= 0.85 && (key.equals("hp-cost") || key.equals("blood-cartridge"))) {
                affinity += 0.20;
            }
            // Percentage effects are usually more valuable than flat flags.
            double magnitude = Math.min(2.0, 1.0 + Math.abs(value) * 0.20);
            score += affinity * magnitude;
        }
        return Math.max(0.35, score);
    }

    private double affinity(BotAI.BotPlaystyle style, String key) {
        return switch (style) {
            case AGGRESSIVE_FLANKER -> switch (key) {
                case "damage", "bullets", "attack-speed", "speed", "speed-boost", "saw", "shockwave",
                     "thruster", "truster-lvl", "bomb-bullet", "lifesteal-aura", "leech" -> 0.30;
                case "hp", "shield", "shield-charge", "block-cd" -> 0.12;
                default -> 0.04;
            };
            case TACTICAL_SNIPER -> switch (key) {
                case "damage", "attack-range", "bullet-speed", "homing", "homing-on-block", "grow",
                     "big-bullet", "dark-strength", "target-bounce" -> 0.32;
                case "jump-height", "speed" -> 0.10;
                default -> 0.04;
            };
            case DEFENSIVE_TURTLE -> switch (key) {
                case "hp", "heal", "shield", "shield-charge", "double-block", "shields-up", "block-cd",
                     "reload-speed", "auto-reload", "decay", "echo", "tactical-reload" -> 0.32;
                case "damage", "attack-range" -> 0.14;
                default -> 0.04;
            };
            case ERRATIC_BRAWLER -> switch (key) {
                case "speed", "speed-boost", "jump-height", "saw", "shockwave", "emp", "overpower",
                     "bounce", "damage-per-bounce", "bullets", "truster-lvl" -> 0.30;
                case "hp", "heal" -> 0.10;
                default -> 0.04;
            };
        };
    }

    private double synergy(PlayerData data, Card card) {
        if (data == null || data.getOwnedCards().isEmpty()) return 1.0;
        double multiplier = 1.0;
        boolean sameFamily = false;
        for (int ownedId : data.getOwnedCards()) {
            Card owned = plugin.getCardManager().getRegistry().getCard(ownedId);
            if (owned == null) continue;
            if (owned.getFamilyId() == card.getFamilyId()) {
                sameFamily = true;
                continue;
            }
            if (sharesTheme(owned, card)) multiplier += 0.045;
        }
        if (sameFamily) {
            boolean stackable = card.getEffects().containsKey("decay") || card.getEffects().containsKey("echo");
            multiplier *= stackable ? 1.06 : 0.72;
        }
        return multiplier;
    }

    private boolean sharesTheme(Card a, Card b) {
        for (String key : a.getEffects().keySet()) {
            if (b.getEffects().containsKey(key)) return true;
        }
        return false;
    }

    private void load() {
        if (!file.exists()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection root = yaml.getConfigurationSection("weights");
        if (root == null) return;
        for (BotAI.BotPlaystyle style : BotAI.BotPlaystyle.values()) {
            ConfigurationSection s = root.getConfigurationSection(style.name().toLowerCase(Locale.ROOT));
            if (s == null) continue;
            for (String key : s.getKeys(false)) {
                try {
                    int family = Integer.parseInt(key);
                    double value = s.getDouble(key, 1.0);
                    weights.get(style).put(family, Math.max(0.55, Math.min(1.75, value)));
                } catch (NumberFormatException ignored) {}
            }
        }
    }

    private void save() {
        if (!dirty) return;
        YamlConfiguration yaml = new YamlConfiguration();
        for (BotAI.BotPlaystyle style : BotAI.BotPlaystyle.values()) {
            Map<Integer, Double> map = weights.get(style);
            for (Map.Entry<Integer, Double> e : map.entrySet()) {
                yaml.set("weights." + style.name().toLowerCase(Locale.ROOT) + "." + e.getKey(), e.getValue());
            }
        }
        yaml.set("meta.schema", 1);
        yaml.set("meta.updated", System.currentTimeMillis());
        try {
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();
            yaml.save(file);
            dirty = false;
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save bot card weights: " + e.getMessage());
        }
    }
}
