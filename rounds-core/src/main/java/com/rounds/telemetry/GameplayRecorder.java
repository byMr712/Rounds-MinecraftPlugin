package com.rounds.telemetry;

import com.rounds.RoundsPlugin;
import com.rounds.bot.BotAI;
import com.rounds.bot.FakeBot;
import com.rounds.cards.Card;
import com.rounds.entity.Bullet;
import com.rounds.game.GameManager;
import com.rounds.game.GameManager.GameState;
import com.rounds.item.GunItem;
import com.rounds.player.PlayerData;
import com.rounds.teams.TeamManager.GameTeam;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Human-first gameplay recorder for AI training.
 *
 * <p>Real players are the target dataset. Bots are written as a baseline for
 * comparison and regression checks. The recorder is disabled by default and
 * writes JSON Lines asynchronously, so a server tick never waits for disk I/O.</p>
 */
public final class GameplayRecorder {

    private static final int SCHEMA = 1;

    private final RoundsPlugin plugin;
    private volatile TelemetrySettings settings;
    private volatile boolean active;
    private volatile boolean gameOpen;
    private String gameId;
    private File rootDir;
    private File gameDir;
    private File roundDir;
    private int currentRound;
    private long tick;
    private long gameStartMs;
    private long roundStartMs;
    private boolean hasHumans;

    private AsyncJsonlWriter rootEvents;
    private AsyncJsonlWriter roundEvents;
    private AsyncJsonlWriter botsWriter;
    private AsyncJsonlWriter cardsWriter;
    private final Map<UUID, AsyncJsonlWriter> humanWriters = new HashMap<>();

    private final Map<UUID, Sample> lastSample = new HashMap<>();
    private final Map<UUID, Set<UUID>> visibleEnemies = new HashMap<>();
    private final Map<UUID, Map<UUID, Long>> seenSince = new HashMap<>();
    private final Map<UUID, DraftInfo> drafts = new HashMap<>();
    private final Map<UUID, String> lastTactic = new HashMap<>();
    private final Map<UUID, Map<String, Double>> lastCardScores = new HashMap<>();
    private final Map<UUID, Map<String, Integer>> lastEffectLevels = new HashMap<>();
    private final Map<UUID, HumanBehaviorStats> humanBehavior = new HashMap<>();
    private final Map<UUID, RawState> lastRaw = new HashMap<>();
    private boolean behaviorProfilesEmitted;
    private long rawInputEvents;
    private final Map<UUID, Boolean> lastPursuing = new HashMap<>();
    private final Map<UUID, Boolean> lastCover = new HashMap<>();
    private final Map<UUID, Boolean> lastAmbush = new HashMap<>();
    private final Map<UUID, BotStuckState> botStuck = new HashMap<>();
    private final Set<UUID> personaLogged = new HashSet<>();
    private final Map<UUID, List<SoundRecord>> recentSounds = new HashMap<>();
    private final Map<UUID, Double> lastDamageDirection = new HashMap<>();
    private final Set<UUID> resolvedBullets = new HashSet<>();
    private final Map<UUID, String> actorIds = new ConcurrentHashMap<>();
    private final AtomicLong gamesRecorded = new AtomicLong();
    private final AtomicLong humanLineCount = new AtomicLong();
    private final AtomicLong botLineCount = new AtomicLong();

    private BukkitTask sampler;
    private long samplerPeriodTicks = 2L;
    private double samplesPerSecond = 10.0;
    private long lastPerfMs;

    public GameplayRecorder(RoundsPlugin plugin) {
        this.plugin = plugin;
        this.settings = TelemetrySettings.load(plugin.getConfig());
        this.rootDir = new File(plugin.getDataFolder(), "record_players_gameplay_for_training_bots");
    }

    public TelemetrySettings getSettings() {
        return settings;
    }

    public boolean isActive() {
        return active;
    }

    public boolean isEnabled() {
        return settings.enabled;
    }

    public String getGameId() {
        return gameId;
    }

    public File getGameDir() {
        return gameDir;
    }

    public void start() {
        if (settings.enabled) {
            startSampler();
            if (plugin.getInputCapture() != null) {
                plugin.getInputCapture().setEnabled(settings.behaviorCloning);
            }
        }
    }

    public void reloadSettings() {
        TelemetrySettings next = TelemetrySettings.load(plugin.getConfig());
        boolean wasEnabled = settings.enabled;
        long oldPeriod = samplerPeriodTicks;
        settings = next;
        if (plugin.getInputCapture() != null) {
            plugin.getInputCapture().setEnabled(next.enabled && next.behaviorCloning);
        }
        if (!next.enabled) {
            if (active) endGame(null, "recording-disabled");
            stopSampler();
            return;
        }
        long nextPeriod = samplerPeriod();
        if (sampler == null || oldPeriod != nextPeriod) {
            stopSampler();
            startSampler();
        }
        if (!wasEnabled) {
            plugin.getLogger().info("Gameplay recording enabled (developer-only telemetry)");
        }
    }

    private long samplerPeriod() {
        return settings.behaviorCloning ? 1L : 2L;
    }

    private void startSampler() {
        stopSampler();
        samplerPeriodTicks = samplerPeriod();
        samplesPerSecond = 20.0 / samplerPeriodTicks;
        sampler = Bukkit.getScheduler().runTaskTimer(plugin, this::sampleTick, 20L, samplerPeriodTicks);
    }

    private void stopSampler() {
        if (sampler != null) {
            sampler.cancel();
            sampler = null;
        }
    }

    public void shutdown() {
        endGame(null, "plugin-disable");
        stopSampler();
        if (plugin.getInputCapture() != null) {
            plugin.getInputCapture().setEnabled(false);
        }
    }

    public void startGame(java.util.Collection<? extends Player> participants) {
        if (!settings.enabled) return;
        if (active) endGame(null, "restart");
        tick = 0;
        currentRound = 0;
        gameStartMs = System.currentTimeMillis();
        hasHumans = false;
        humanLineCount.set(0);
        botLineCount.set(0);
        String stamp = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.ROOT).format(new Date(gameStartMs));
        gameId = "game_" + stamp;
        gameDir = uniqueDir(rootDir, gameId);
        roundDir = null;
        gameId = gameDir.getName();
        if (!gameDir.exists() && !gameDir.mkdirs()) {
            plugin.getLogger().warning("Could not create telemetry directory " + gameDir.getAbsolutePath());
            return;
        }
        writeReadme();
        active = true;
        gameOpen = true;
        openRootWriter();
        TelemetryJson.Obj meta = metaObject(participants);
        writeDirect(new File(gameDir, "meta.json"), meta.json());
        TelemetryJson.Obj start = base("game_start", null)
                .put("participants", participantList(participants))
                .put("player_count", participants.size())
                .put("plugin_version", plugin.getDescription().getVersion())
                .put("server", Bukkit.getName() + " " + Bukkit.getVersion())
                .put("anonymize_uuids", settings.anonymizeUuids)
                .put("record_bots", settings.recordBots);
        gameEvent(start);
        plugin.getLogger().info("Gameplay recording started: " + gameDir.getName());
    }

    public void startRound(int round) {
        if (!active || !gameOpen) return;
        if (roundDir == null || currentRound != round) {
            openRoundDir(round);
        }
        if (roundDir == null) return;
        roundStartMs = System.currentTimeMillis();
        Map<String, Integer> scores = currentScores();
        TelemetryJson.Obj start = base("round_start", null)
                .put("round", currentRound)
                .put("scores", scores)
                .put("zone_center", locationList(plugin.getGameManager().getCurrentZoneCenter()))
                .put("round_limit_ms", plugin.getRoundsConfig().getRoundTimeSeconds() * 1000L);
        gameEvent(start);
        roundEvent(start);
        phase("PLAYING");
        writeDeckSnapshots();
    }

    /**
     * Card drafts happen before {@code startRound}, so the next round's writers
     * must be opened during the draft. This keeps card_offer/card_pick in the
     * round they actually belong to and avoids writing into a closed directory.
     */
    private void ensureDraftRound() {
        if (!active || !gameOpen) return;
        if (plugin.getGameManager().getState() != GameState.CARDS) return;
        // GameManager has not incremented its round counter during the draft, so
        // the upcoming round is always currentRound + 1 there. Do not advance
        // the recorder's own counter per offer: every player in the same draft
        // belongs to the same upcoming round.
        int next = (int) plugin.getGameManager().getCurrentRound() + 1;
        if (roundDir == null || currentRound != next) {
            openRoundDir(next);
        }
    }

    private void openRoundDir(int round) {
        closeRoundWriters(false);
        currentRound = Math.max(1, round);
        roundStartMs = System.currentTimeMillis();
        roundDir = new File(gameDir, "round_" + currentRound);
        File playersDir = new File(roundDir, "players");
        if (!playersDir.exists() && !playersDir.mkdirs()) {
            plugin.getLogger().warning("Could not create telemetry round directory " + roundDir.getAbsolutePath());
            roundDir = null;
            return;
        }
        humanWriters.clear();
        resolvedBullets.clear();
        lastSample.clear();
        visibleEnemies.clear();
        seenSince.clear();
        drafts.clear();
        lastTactic.clear();
        lastCardScores.clear();
        lastEffectLevels.clear();
        humanBehavior.clear();
        lastRaw.clear();
        behaviorProfilesEmitted = false;
        rawInputEvents = 0;
        lastPursuing.clear();
        lastCover.clear();
        lastAmbush.clear();
        botStuck.clear();
        personaLogged.clear();
        recentSounds.clear();
        lastDamageDirection.clear();

        botsWriter = newWriter(new File(roundDir, "bots.jsonl"), settings.maxQueueSize);
        cardsWriter = newWriter(new File(roundDir, "cards.jsonl"), settings.maxQueueSize);
        roundEvents = newWriter(new File(roundDir, "events.jsonl"), settings.maxQueueSize);
    }

    public void endRound(String winner, Map<String, Integer> scores) {
        if (!active || roundDir == null) return;
        TelemetryJson.Obj end = base("round_end", null)
                .put("round", currentRound)
                .put("winner", winner)
                .put("scores", scores != null ? scores : currentScores())
                .put("duration_ms", Math.max(0L, System.currentTimeMillis() - roundStartMs));
        gameEvent(end);
        roundEvent(end);
        emitBehaviorProfiles();
        phase("ROUND_END");
        closeRoundWriters(false);
    }

    public void endGame(String winner, String reason) {
        if (!active) return;
        TelemetryJson.Obj end = base("game_end", null)
                .put("winner", winner)
                .put("reason", reason)
                .put("duration_ms", Math.max(0L, System.currentTimeMillis() - gameStartMs))
                .put("rounds", currentRound)
                .put("has_humans", hasHumans)
                .put("debug_only", !hasHumans);
        gameEvent(end);
        if (!behaviorProfilesEmitted) {
            emitBehaviorProfiles();
        }
        phase("GAME_END");
        writeSummary(winner, reason);
        closeRoundWriters(true);
        if (rootEvents != null) {
            rootEvents.closeAndWait(1500L);
            rootEvents = null;
        }
        active = false;
        gameOpen = false;
        gamesRecorded.incrementAndGet();
        pruneOldGames();
        plugin.getLogger().info("Gameplay recording finished: " + (gameDir != null ? gameDir.getName() : gameId));
    }

    public void phase(String phaseName) {
        if (!active) return;
        TelemetryJson.Obj ev = base("phase_change", null).put("phase", phaseName);
        gameEvent(ev);
        if (roundDir != null) roundEvent(ev);
    }

    public void onDeath(Player victim, Player killer, String cause) {
        if (!active || victim == null) return;
        TelemetryJson.Obj ev = base("death", victim)
                .put("killer", killer != null ? actorId(killer) : null)
                .put("killer_name", killer != null ? sanitize(killer.getName()) : null)
                .put("cause", cause)
                .put("hp", round2(victim.getHealth()))
                .put("position", locationList(victim.getLocation()))
                .put("cards", ownedCards(victim));
        actorEvent(victim, ev);
        roundEvent(ev);
    }

    public void onRespawn(Player player) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("respawn", player)
                .put("position", locationList(player.getLocation()));
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onQuit(Player player) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("disconnect", player).put("position", locationList(player.getLocation()));
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onJoin(Player player) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("reconnect", player).put("position", locationList(player.getLocation()));
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onAfkWarning(Player player, int secondsLeft) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("afk_warning", player).put("seconds_left", secondsLeft);
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onAfkKick(Player player) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("afk_kick", player);
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onActionIntent(Player player, String action, String detail) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("action_intent", player)
                .put("action", action)
                .put("detail", detail);
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onActionResult(Player player, String action, String result, String detail) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("action_result", player)
                .put("action", action)
                .put("result", result)
                .put("detail", detail);
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onShot(Player shooter, LivingEntity target, String targetSource, long cohortId,
                       double ammoBefore, double ammoAfter,
                       boolean duringReload, double hpCost, int bullets, String spread) {
        if (!active || shooter == null) return;
        long now = System.currentTimeMillis();
        double distance = target != null ? shooter.getEyeLocation().distance(target.getEyeLocation()) : 0.0;
        double aimError = target != null ? aimErrorDegrees(shooter, target) : 0.0;
        Long firstSeen = target != null ? seenSince.getOrDefault(shooter.getUniqueId(), Map.of()).get(target.getUniqueId()) : null;
        long reactionMs = firstSeen != null ? Math.max(0L, now - firstSeen) : 0L;
        TelemetryJson.Obj ev = base("shoot", shooter)
                .put("target", target != null ? actorId(target) : null)
                .put("target_name", target != null ? sanitize(target.getName()) : null)
                .put("target_source", targetSource)
                .put("cohort_id", cohortId)
                .put("ammo_before", round2(ammoBefore))
                .put("ammo_after", round2(ammoAfter))
                .put("damage_hp_cost", round2(hpCost))
                .put("bullets", bullets)
                .put("spread", spread)
                .put("distance", round2(distance))
                .put("aim_error_deg", round2(aimError))
                .put("reaction_ms", reactionMs)
                .put("during_reload", duringReload)
                .put("tactic", shooterTactic(shooter));
        actorEvent(shooter, ev);
        roundEvent(ev);
        if (!isBot(shooter)) {
            HumanBehaviorStats stats = behavior(shooter);
            stats.shots++;
            stats.distanceSum += distance;
            stats.samples++;
        }
        addSound(shooter, "shot", distance, shooter != null ? shooter.getLocation() : null);
    }

    public void onBulletSpawn(Bullet bullet) {
        if (!active || bullet == null) return;
        Player shooter = bullet.getShooter().orElse(null);
        if (shooter == null) return;
        boolean human = !isBot(shooter);
        if (!settings.recordP2Events && !(human && settings.recordHumanBullets)) return;
        TelemetryJson.Obj ev = base("bullet_spawn", shooter)
                .put("bullet_id", String.valueOf(bullet.getBulletId()))
                .put("cohort_id", bullet.getCohortId())
                .put("stack", bullet.getStack())
                .put("spawn", locationList(bullet.getSpawnLocation()))
                .put("dir", vectorList(bullet.getVelocity()))
                .put("speed", round2(bullet.getVelocity().length()))
                .put("max_bounces", bullet.getMaxBounce())
                .put("homing", round2(bullet.getHoming()))
                .put("bounce_index", bullet.getBounceCount());
        actorEvent(shooter, ev);
        roundEvent(ev);
    }

    public void onBulletHit(Bullet bullet, LivingEntity target, double damage, boolean blocked, boolean lethal) {
        if (!active || bullet == null) return;
        Player shooter = bullet.getShooter().orElse(null);
        if (shooter == null) return;
        resolvedBullets.add(bullet.getBulletId());
        double distance = target != null ? shooter.getEyeLocation().distance(target.getEyeLocation()) : 0.0;
        TelemetryJson.Obj ev = base("bullet_hit", shooter)
                .put("bullet_id", String.valueOf(bullet.getBulletId()))
                .put("target", target != null ? actorId(target) : null)
                .put("target_name", target != null ? sanitize(target.getName()) : null)
                .put("damage", round2(damage))
                .put("distance", round2(distance))
                .put("bounce_index", bullet.getBounceCount())
                .put("blocked", blocked)
                .put("lethal", lethal);
        actorEvent(shooter, ev);
        roundEvent(ev);
        if (!isBot(shooter)) {
            HumanBehaviorStats stats = behavior(shooter);
            stats.hits++;
            stats.damageDealt += damage;
            stats.samples++;
        }
        if (target instanceof Player victim) {
            TelemetryJson.Obj dealt = base("damage_dealt", shooter)
                    .put("target", actorId(victim))
                    .put("cause", "bullet")
                    .put("damage", round2(damage))
                    .put("hp_after", round2(victim.getHealth()));
            actorEvent(shooter, dealt);
            roundEvent(dealt);
        }
    }

    public void onBulletEnd(Bullet bullet, String reason) {
        if (!active || bullet == null) return;
        UUID id = bullet.getBulletId();
        if (resolvedBullets.contains(id)) return;
        resolvedBullets.add(id);
        Player shooter = bullet.getShooter().orElse(null);
        if (shooter == null) return;
        TelemetryJson.Obj ev = base("bullet_miss", shooter)
                .put("bullet_id", String.valueOf(id))
                .put("reason", reason)
                .put("ticks_lived", bullet.getTicksLived())
                .put("bounce_index", bullet.getBounceCount())
                .put("last_position", locationList(bullet.getLastLocation()));
        actorEvent(shooter, ev);
        roundEvent(ev);
    }

    public void onDamageTaken(Player victim, Entity attacker, String cause, double damage,
                              double hpBefore, double hpAfter, boolean blocked, boolean saved) {
        if (!active || victim == null) return;
        if (attacker != null) {
            double angle = directionToDegrees(victim, attacker.getLocation());
            lastDamageDirection.put(victim.getUniqueId(), angle);
            addSound(victim, "damage", victim.getLocation().distance(attacker.getLocation()), attacker.getLocation());
        }
        TelemetryJson.Obj ev = base("damage_taken", victim)
                .put("attacker", attacker != null ? actorId(attacker) : null)
                .put("attacker_name", attacker != null ? sanitize(attacker.getName()) : null)
                .put("cause", cause)
                .put("damage", round2(damage))
                .put("hp_before", round2(hpBefore))
                .put("hp_after", round2(hpAfter))
                .put("blocked", blocked)
                .put("saved", saved);
        actorEvent(victim, ev);
        roundEvent(ev);
        if (!isBot(victim)) {
            HumanBehaviorStats stats = behavior(victim);
            stats.damageTaken += damage;
            stats.samples++;
        }
        TelemetryJson.Obj hc = base("health_change", victim)
                .put("hp_before", round2(hpBefore))
                .put("hp_after", round2(hpAfter))
                .put("cause", cause)
                .put("attacker", attacker != null ? actorId(attacker) : null);
        actorEvent(victim, hc);
    }

    public void onBlockStart(Player player, int charges, long cooldownMs) {
        if (!active || player == null) return;
        if (!isBot(player)) {
            behavior(player).blocks++;
        }
        TelemetryJson.Obj ev = base("block_start", player)
                .put("charges", charges)
                .put("cooldown_ms", cooldownMs);
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onBlockEnd(Player player, String reason) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("block_end", player).put("reason", reason);
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onBlockParry(Player player, double incomingDamage) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("block_parry", player).put("incoming_damage", round2(incomingDamage));
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onReloadStart(Player player, int durationTicks) {
        if (!active || player == null) return;
        if (!isBot(player)) {
            behavior(player).reloads++;
        }
        TelemetryJson.Obj ev = base("reload_start", player)
                .put("duration_ticks", durationTicks)
                .put("ammo", round2(data(player) != null ? data(player).ammo : 0));
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onReloadEnd(Player player) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("reload_end", player)
                .put("ammo", round2(data(player) != null ? data(player).ammo : 0));
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onReloadCancel(Player player, String reason) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("reload_cancel", player).put("reason", reason);
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onAbilityUse(Player player, String ability, String trigger, double value) {
        if (!active || player == null || !settings.recordP1Events) return;
        TelemetryJson.Obj ev = base("ability_use", player)
                .put("ability", ability)
                .put("trigger", trigger)
                .put("value", round2(value));
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onSaveTrigger(Player player, String card, double hpAfter) {
        if (!active || player == null) return;
        TelemetryJson.Obj ev = base("save_trigger", player)
                .put("card", card)
                .put("hp_after", round2(hpAfter));
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onCardOffer(Player player, List<Card> cards, boolean auto) {
        if (!active || player == null || cards == null) return;
        if (isBot(player) ? !settings.recordBots : !settings.recordHumans) return;
        ensureDraftRound();
        if (roundDir == null) return;
        DraftInfo info = new DraftInfo(new ArrayList<>(cards), System.currentTimeMillis(), auto);
        drafts.put(player.getUniqueId(), info);
        TelemetryJson.Obj draftStart = base("draft_start", player)
                .put("count", cards.size())
                .put("auto", auto)
                .put("limit_ms", plugin.getRoundsConfig().getCardChoiceTimeSeconds() * 1000L);
        actorEvent(player, draftStart);
        cardEvent(player, draftStart);
        TelemetryJson.Obj ev = base("card_offer", player)
                .put("offered", cardList(cards))
                .put("owned", ownedCards(player))
                .put("playstyle", botPlaystyle(player))
                .put("level", botLevel(player))
                .put("hp", round2(player.getHealth()))
                .put("scores", currentScores())
                .put("auto", auto)
                .put("limit_ms", plugin.getRoundsConfig().getCardChoiceTimeSeconds() * 1000L);
        actorEvent(player, ev);
        cardEvent(player, ev);
        roundEvent(ev);
    }

    public void onCardScore(FakeBot bot, List<Card> cards, double[] scores, String reason) {
        if (!active || bot == null || cards == null || !settings.recordBotCandidates || !settings.recordBots) return;
        Player p = bot.getBukkitPlayer();
        if (p == null) return;
        Map<String, Double> scored = new LinkedHashMap<>();
        for (int i = 0; i < cards.size(); i++) {
            if (cards.get(i) != null) scored.put(String.valueOf(cards.get(i).getId()), round2(i < scores.length ? scores[i] : 0.0));
        }
        lastCardScores.put(p.getUniqueId(), scored);
        TelemetryJson.Obj ev = base("card_score", p)
                .put("scores", scored)
                .put("reason", reason)
                .put("playstyle", bot.getPlaystyle().name())
                .put("level", bot.getLevel());
        actorEvent(p, ev);
        cardEvent(p, ev);
    }

    public void onCardPick(Player player, Card chosen, int slot, boolean auto, Map<String, Double> scores, String reason) {
        if (!active || player == null || chosen == null) return;
        if (isBot(player) ? !settings.recordBots : !settings.recordHumans) return;
        DraftInfo info = drafts.remove(player.getUniqueId());
        long decisionMs = info != null ? Math.max(0L, System.currentTimeMillis() - info.startedMs) : 0L;
        List<Card> offered = info != null ? info.cards : List.of(chosen);
        TelemetryJson.Obj ev = base("card_pick", player)
                .put("offered", cardList(offered))
                .put("offered_ids", cardIds(offered))
                .put("chosen_id", chosen.getId())
                .put("chosen_family", chosen.getFamilyId())
                .put("chosen_rarity", chosen.getRarity() != null ? chosen.getRarity().name() : null)
                .put("slot", slot)
                .put("decision_ms", decisionMs)
                .put("auto", auto)
                .put("scores", scores != null ? scores : lastCardScores.getOrDefault(player.getUniqueId(), Map.of()))
                .put("reason", reason);
        actorEvent(player, ev);
        cardEvent(player, ev);
        roundEvent(ev);
        TelemetryJson.Obj draftEnd = base("draft_end", player)
                .put("chosen_id", chosen.getId())
                .put("auto", auto)
                .put("decision_ms", decisionMs);
        actorEvent(player, draftEnd);
        cardEvent(player, draftEnd);
        if (auto) {
            TelemetryJson.Obj autoEv = base("card_auto_pick", player)
                    .put("chosen_id", chosen.getId())
                    .put("slot", slot);
            actorEvent(player, autoEv);
            cardEvent(player, autoEv);
        }
    }

    public void onCardHover(Player player, Card card, long hoverMs) {
        if (!active || player == null || card == null || !settings.recordP1Events) return;
        if (isBot(player) ? !settings.recordBots : !settings.recordHumans) return;
        TelemetryJson.Obj ev = base("card_hover", player)
                .put("card_id", card.getId())
                .put("family", card.getFamilyId())
                .put("hover_ms", hoverMs);
        actorEvent(player, ev);
        cardEvent(player, ev);
    }

    public void onTacticChange(FakeBot bot, String from, String to, String reason) {
        if (!active || bot == null || !settings.recordP1Events) return;
        Player p = bot.getBukkitPlayer();
        if (p == null) return;
        TelemetryJson.Obj ev = base("tactic_change", p)
                .put("from", from)
                .put("to", to)
                .put("reason", reason)
                .put("level", bot.getLevel())
                .put("playstyle", bot.getPlaystyle().name());
        actorEvent(p, ev);
        roundEvent(ev);
    }

    public void onThreatDetected(FakeBot bot, Location origin, String kind, double distance) {
        if (!active || bot == null || !settings.recordP1Events) return;
        Player p = bot.getBukkitPlayer();
        if (p == null || origin == null) return;
        TelemetryJson.Obj ev = base("threat_detected", p)
                .put("kind", kind)
                .put("direction_deg", round2(directionToDegrees(p, origin)))
                .put("distance", round2(distance));
        actorEvent(p, ev);
        roundEvent(ev);
    }

    public void onJumpPad(Player player, boolean parried) {
        if (!active || player == null || !settings.recordP1Events) return;
        TelemetryJson.Obj ev = base("jump_pad", player).put("parried", parried);
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public void onWrongMapTeleport(Player player) {
        if (!active || player == null || !settings.recordP1Events) return;
        TelemetryJson.Obj ev = base("wrong_map_teleport", player)
                .put("position", locationList(player.getLocation()));
        actorEvent(player, ev);
        roundEvent(ev);
    }

    public String statusLine() {
        if (!settings.enabled) return "telemetry disabled";
        if (!active) return "telemetry enabled, no active recording";
        return "game=" + gameId + " round=" + currentRound
                + " lines=" + totalWritten() + " dropped=" + totalDropped()
                + " queue=" + (roundEvents != null ? roundEvents.getQueueSize() : 0)
                + " root=" + (rootEvents != null ? rootEvents.getStatus() + "/" + rootEvents.getWritten() : "null")
                + " round_status=" + (roundEvents != null ? roundEvents.getStatus() : "null")
                + " humans=" + hasHumans
                + " input_taps=" + (plugin.getInputCapture() != null
                        ? plugin.getInputCapture().stats().taps() : 0)
                + " raw_events=" + rawInputEvents;
    }

    public long totalWritten() {
        long n = humanLineCount.get() + botLineCount.get();
        if (rootEvents != null) n += rootEvents.getWritten();
        if (cardsWriter != null) n += cardsWriter.getWritten();
        if (roundEvents != null) n += roundEvents.getWritten();
        return n;
    }

    public long totalDropped() {
        long n = 0L;
        if (rootEvents != null) n += rootEvents.getDropped();
        if (roundEvents != null) n += roundEvents.getDropped();
        if (botsWriter != null) n += botsWriter.getDropped();
        if (cardsWriter != null) n += cardsWriter.getDropped();
        for (AsyncJsonlWriter w : humanWriters.values()) n += w.getDropped();
        return n;
    }

    // ------------------------------------------------------------------
    // Sampling
    // ------------------------------------------------------------------

    private void sampleTick() {
        if (plugin.getInputCapture() != null) {
            plugin.getInputCapture().drainAll(this::recordRawInput);
        }
        if (!active || !gameOpen) return;
        GameManager gm = plugin.getGameManager();
        if (gm == null || gm.getState() != GameState.PLAYING) return;
        tick++;
        long now = System.currentTimeMillis();

        if (settings.recordHumans) {
            int normalEvery = samplesForHz(settings.sampleRateHumanHz);
            int combatEvery = samplesForHz(settings.humanCombatHz);
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (isBot(p) || p.getGameMode() == GameMode.SPECTATOR || !gm.isTargetable(p)) continue;
                if (plugin.getTeamManager().getPlayerTeam(p.getUniqueId()) == null) continue;
                boolean combat = settings.behaviorCloning && isHumanInCombat(p);
                int every = combat ? combatEvery : normalEvery;
                if (tick % every != 0) continue;
                sampleActor(p, false, now);
            }
        }

        if (settings.recordBots) {
            int sampled = 0;
            for (FakeBot bot : plugin.getBotManager().getBots()) {
                if (sampled >= settings.maxBotsSampledPerTick) break;
                Player p = bot.getBukkitPlayer();
                if (p == null || !p.isOnline() || p.isDead() || p.getGameMode() == GameMode.SPECTATOR) continue;
                boolean combat = isBotInCombat(bot, p);
                int rate = combat ? settings.observationRateBotCombatHz : settings.observationRateBotHz;
                int interval = samplesForHz(rate);
                if (plugin.getBotManager().getBots().size() > 100 && !combat) interval = Math.max(interval, samplesForHz(1));
                if (tick % interval != 0) continue;
                sampleActor(p, true, now);
                sampled++;
            }
        }

        if (now - lastPerfMs >= 10000L) {
            lastPerfMs = now;
            perfEvent();
        }
    }

    private void sampleActor(Player p, boolean bot, long now) {
        PlayerData data = data(p);
        Location loc = p.getLocation();
        Sample prev = lastSample.get(p.getUniqueId());
        boolean hasPrevious = prev != null && prev.tick > 0;

        TelemetryJson.Obj state = stateObject(p, data, loc);
        if (hasPrevious && (!bot || tick % 10 == 0)) {
            double dtSec = Math.max(0.05, (now - prev.timeMs) / 1000.0);
            double dx = loc.getX() - prev.x;
            double dz = loc.getZ() - prev.z;
            double dist = Math.sqrt(dx * dx + dz * dz);
            double speed = dist / dtSec;
            double dyaw = normalizeAngle(loc.getYaw() - prev.yaw);
            double dpitch = normalizeAngle(loc.getPitch() - prev.pitch);
            if (!bot) {
                behavior(p).movement(dx, dz, Math.abs(dyaw) + Math.abs(dpitch));
            }
            state.put("vx", round2(dx / dtSec)).put("vz", round2(dz / dtSec));
            double intentX = dx;
            double intentZ = dz;
            if (bot) {
                FakeBot fb = botByPlayer(p);
                if (fb != null) {
                    intentX = fb.getCurrentMoveX();
                    intentZ = fb.getCurrentMoveZ();
                }
            }
            TelemetryJson.Obj move = base("move_intent", p)
                    .put("input_inferred", !bot)
                    .put("dx", round2(intentX))
                    .put("dz", round2(intentZ))
                    .put("distance", round2(dist))
                    .put("speed", round2(speed))
                    .put("direction_deg", (Math.abs(intentX) + Math.abs(intentZ)) > 1e-5
                            ? round2(Math.toDegrees(Math.atan2(-intentX, intentZ))) : null)
                    .put("sprinting", p.isSprinting())
                    .put("sneaking", p.isSneaking())
                    .put("on_ground", p.isOnGround())
                    .put("source", bot ? "bot_intent" : "observed_position");
            actorEvent(p, move);
            TelemetryJson.Obj look = base("look_delta", p)
                    .put("input_inferred", !bot)
                    .put("dyaw", round2(dyaw))
                    .put("dpitch", round2(dpitch))
                    .put("angular_speed_deg_s", round2((Math.abs(dyaw) + Math.abs(dpitch)) / dtSec));
            actorEvent(p, look);
        }

        if (hasPrevious && settings.recordP1Events && prev.onGround != p.isOnGround()) {
            boolean landing = p.isOnGround();
            TelemetryJson.Obj vertical = base(landing ? "land" : "jump", p)
                    .put("position", locationList(loc))
                    .put("vy", round2(p.getVelocity().getY()))
                    .put("fall_distance", round2(p.getFallDistance()));
            actorEvent(p, vertical);
            roundEvent(vertical);
        }

        actorEvent(p, state);

        if (settings.recordP1Events) {
            Map<String, Integer> currentEffects = effectLevels(p);
            Map<String, Integer> previousEffects = lastEffectLevels.put(p.getUniqueId(), currentEffects);
            if (previousEffects != null) {
                for (Map.Entry<String, Integer> e : currentEffects.entrySet()) {
                    if (!e.getValue().equals(previousEffects.get(e.getKey()))) {
                        actorEvent(p, base("status_effect", p)
                                .put("effect", e.getKey())
                                .put("amplifier", e.getValue())
                                .put("action", "applied"));
                    }
                }
                for (String old : previousEffects.keySet()) {
                    if (!currentEffects.containsKey(old)) {
                        actorEvent(p, base("status_effect", p)
                                .put("effect", old)
                                .put("action", "expired"));
                    }
                }
            }
        }

        boolean decisionTick = bot && tick % Math.max(1, (int) Math.round(samplesPerSecond)) == 0;
        boolean humanCombatDetail = !bot && settings.behaviorCloning && isHumanInCombat(p);
        int humanObsHz = humanCombatDetail
                ? Math.max(settings.observationRateHumanHz, settings.humanCombatHz)
                : settings.observationRateHumanHz;
        boolean observe = settings.recordObservations && (bot
                ? tick % samplesForHz(isBotInCombat(botByPlayer(p), p)
                        ? settings.observationRateBotCombatHz : settings.observationRateBotHz) == 0
                : tick % samplesForHz(humanObsHz) == 0);
        List<Player> visible = (observe || decisionTick) ? visibleEnemies(p, bot) : List.of();
        if (observe) {
            Crosshair crosshair = settings.recordCrosshair ? resolveCrosshair(p) : null;
            TelemetryJson.Obj obs = observationObject(p, bot, visible, crosshair);
            actorEvent(p, obs);
            trackVisibility(p, visible, now);
            Player nearest = nearest(visible, p);
            LivingEntity crosshairTarget = crosshair != null && crosshair.entity instanceof LivingEntity living
                    ? living : null;
            LivingEntity aimTarget = crosshairTarget != null ? crosshairTarget : nearest;
            if (aimTarget != null) {
                Location eye = p.getEyeLocation();
                double dx = aimTarget.getX() - p.getX();
                double dy = aimTarget.getEyeLocation().getY() - eye.getY();
                double dz = aimTarget.getZ() - p.getZ();
                double horizontal = Math.sqrt(dx * dx + dz * dz);
                double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
                double targetPitch = Math.toDegrees(-Math.atan2(dy, Math.max(0.001, horizontal)));
                TelemetryJson.Obj aim = base("aim_sample", p)
                        .put("target", actorId(aimTarget))
                        .put("target_name", sanitize(aimTarget.getName()))
                        .put("target_source", crosshairTarget != null ? "crosshair" : "nearest_visible")
                        .put("target_type", aimTarget instanceof Player ? "player" : aimTarget.getType().name())
                        .put("target_pos", List.of(round2(dx), round2(dy), round2(dz)))
                        .put("target_velocity", List.of(
                                round2(aimTarget.getVelocity().getX()),
                                round2(aimTarget.getVelocity().getY()),
                                round2(aimTarget.getVelocity().getZ())))
                        .put("target_health_ratio", round2(aimTarget.getHealth()
                                / Math.max(1.0, aimTarget.getMaxHealth())))
                        .put("relative_yaw", round2(normalizeAngle(targetYaw - p.getLocation().getYaw())))
                        .put("relative_pitch", round2(normalizeAngle(targetPitch - p.getLocation().getPitch())))
                        .put("crosshair_on_target", crosshairTarget == aimTarget)
                        .put("distance", round2(eye.distance(aimTarget.getEyeLocation())))
                        .put("aim_error_deg", round2(aimErrorDegrees(p, aimTarget)))
                        .put("target_moving", aimTarget.getVelocity().lengthSquared() > 0.0025)
                        .put("target_sneaking", aimTarget instanceof Player targetPlayer && targetPlayer.isSneaking())
                        .put("crosshair_distance", crosshair != null ? round2(crosshair.distance) : null)
                        .put("crosshair_kind", crosshair != null ? crosshair.kind : null);
                actorEvent(p, aim);
            }
        }

        if (bot) {
            FakeBot fb = botByPlayer(p);
            if (fb != null) {
                sampleBotExtras(fb, p, data, visible, now);
            }
        }

        lastSample.put(p.getUniqueId(), new Sample(loc.getX(), loc.getY(), loc.getZ(),
                loc.getYaw(), loc.getPitch(), now, tick, p.getHealth(), p.isOnGround()));
    }

    private void sampleBotExtras(FakeBot bot, Player p, PlayerData data, List<Player> visible, long now) {
        BotAI ai = bot.getAi();
        if (ai == null) return;
        if (personaLogged.add(p.getUniqueId())) {
            actorEvent(p, base("bot_persona", p)
                    .put("level", bot.getLevel())
                    .put("playstyle", bot.getPlaystyle().name())
                    .put("aim_multiplier", round2(bot.getPersonaAimMultiplier()))
                    .put("reaction_multiplier", round2(bot.getPersonaReactionMultiplier()))
                    .put("strafe_multiplier", round2(bot.getPersonaStrafeMultiplier())));
        }
        String tactic = ai.getActiveTactic() != null ? ai.getActiveTactic().name() : "NONE";
        String previousTactic = lastTactic.put(p.getUniqueId(), tactic);

        boolean pursuing = ai.isPursuing();
        Boolean prevPursuing = lastPursuing.put(p.getUniqueId(), pursuing);
        boolean covering = ai.isSeekingCover();
        Boolean prevCover = lastCover.put(p.getUniqueId(), covering);
        if (prevCover != null && prevCover != covering) {
            roundEvent(base(covering ? "cover_enter" : "cover_exit", p)
                    .put("cover", locationList(ai.getCoverLocation()))
                    .put("distance", bot.getBukkitPlayer() != null && ai.getCurrentTarget() != null
                            ? round2(p.getLocation().distance(ai.getCurrentTarget().getLocation())) : 0.0));
        }
        boolean ambushing = ai.isAmbushing();
        Boolean prevAmbush = lastAmbush.put(p.getUniqueId(), ambushing);
        if (prevAmbush != null && prevAmbush != ambushing) {
            roundEvent(base(ambushing ? "ambush_start" : "ambush_end", p)
                    .put("position", locationList(p.getLocation())));
        }

        // A compact decision snapshot every second or immediately after a tactic change.
        if (tick % 10 == 0 || (previousTactic != null && !previousTactic.equals(tactic))) {
            LivingEntity target = ai.getCurrentTarget();
            List<Player> decisionVisible = visible.isEmpty() ? visibleEnemies(p, true) : visible;
            TelemetryJson.Obj decision = base("bot_decision", p)
                    .put("level", bot.getLevel())
                    .put("playstyle", bot.getPlaystyle().name())
                    .put("tactic", tactic)
                    .put("target", target != null ? actorId(target) : null)
                    .put("distance", target != null ? round2(p.getLocation().distance(target.getLocation())) : 0.0)
                    .put("reaction_ticks", ai.getReactionTicks())
                    .put("shoot_cooldown", ai.getShootCooldown())
                    .put("is_pursuing", pursuing)
                    .put("is_ambushing", ambushing)
                    .put("is_seeking_cover", covering)
                    .put("lod", ai.getLodLevel())
                    .put("visible_enemies", decisionVisible.size())
                    .put("decision", tactic.toLowerCase(Locale.ROOT));
            actorEvent(p, decision);
            if (settings.recordBotCandidates) {
                TelemetryJson.Obj targets = base("bot_target_candidates", p)
                        .put("candidates", candidateList(p, decisionVisible, target))
                        .put("chosen", target != null ? actorId(target) : null)
                        .put("reason", target != null ? "current_target" : "none_visible")
                        .put("derived", true);
                actorEvent(p, targets);
                TelemetryJson.Obj actions = base("bot_action_candidates", p)
                        .put("candidates", actionCandidates(data, tactic))
                        .put("chosen", tactic.toLowerCase(Locale.ROOT))
                        .put("reason", "tactic_state")
                        .put("derived", true);
                actorEvent(p, actions);
            }
        }

        // Navigation health: position stagnation is a cheap stuck detector.
        BotStuckState stuck = botStuck.computeIfAbsent(p.getUniqueId(), k -> new BotStuckState());
        double moved = stuck.lastX == Double.NaN ? 0 : p.getLocation().distanceSquared(
                new Location(p.getWorld(), stuck.lastX, stuck.lastY, stuck.lastZ));
        boolean wasStuck = stuck.stillTicks >= 40;
        if (moved < 0.04) stuck.stillTicks += 2; else stuck.stillTicks = 0;
        if (wasStuck && moved >= 0.04) {
            actorEvent(p, base("bot_unstuck", p).put("position", locationList(p.getLocation())));
        }
        stuck.lastX = p.getLocation().getX();
        stuck.lastY = p.getLocation().getY();
        stuck.lastZ = p.getLocation().getZ();
        if (stuck.stillTicks >= 40 && tick % 10 == 0) {
            TelemetryJson.Obj nav = base("bot_stuck", p)
                    .put("still_ticks", stuck.stillTicks)
                    .put("target", ai.getCurrentTarget() != null ? actorId(ai.getCurrentTarget()) : null)
                    .put("tactic", tactic);
            actorEvent(p, nav);
        }
        if (prevPursuing != null && prevPursuing != pursuing) {
            TelemetryJson.Obj nav = base("navigation", p)
                    .put("pursuing", pursuing)
                    .put("has_last_known_target", ai.getLastKnownTargetLoc() != null);
            actorEvent(p, nav);
        }
    }

    public ShotTarget resolveShotTarget(Player player) {
        if (player == null || !active) return new ShotTarget(null, "none");
        if (isBot(player)) {
            FakeBot bot = botByPlayer(player);
            if (bot != null && bot.getAi() != null && bot.getAi().getCurrentTarget() != null) {
                return new ShotTarget(bot.getAi().getCurrentTarget(), "bot_target");
            }
        } else if (settings.recordCrosshair) {
            Crosshair crosshair = resolveCrosshair(player);
            if (crosshair.entity instanceof LivingEntity living) {
                return new ShotTarget(living, "crosshair");
            }
        }
        List<Player> visible = visibleEnemies(player, isBot(player));
        return new ShotTarget(nearest(visible, player), "nearest_visible");
    }

    public org.bukkit.entity.LivingEntity nearestVisibleTarget(Player player) {
        return resolveShotTarget(player).entity();
    }

    private TelemetryJson.Obj stateObject(Player p, PlayerData data, Location loc) {
        TelemetryJson.Obj o = base("state", p)
                .put("x", round2(loc.getX()))
                .put("y", round2(loc.getY()))
                .put("z", round2(loc.getZ()))
                .put("yaw", round2(loc.getYaw()))
                .put("pitch", round2(loc.getPitch()))
                .put("vx", 0.0)
                .put("vy", round2(p.getVelocity().getY()))
                .put("vz", 0.0)
                .put("on_ground", p.isOnGround())
                .put("sneaking", p.isSneaking())
                .put("sprinting", p.isSprinting())
                .put("hp", round2(p.getHealth()))
                .put("max_hp", round2(p.getMaxHealth()))
                .put("alive", !p.isDead())
                .put("round_time_ms", Math.max(0L, System.currentTimeMillis() - roundStartMs))
                .put("effects", effects(p));
        if (data != null) {
            o.put("ammo", round2(data.ammo))
                    .put("max_ammo", round2(data.maxAmmo))
                    .put("cards", new ArrayList<>(data.getOwnedCards()))
                    .put("shield_active", data.shieldActive)
                    .put("reloading", GunItem.isReloading(p.getUniqueId()))
                    .put("shoot_cooldown_ms", com.rounds.player.PlayerDataManager.GunCooldowns.getRemainingMs(
                            p.getUniqueId(), Math.max(1.0, data.atks)))
                    .put("block_cooldown_ms", Math.max(0L, Math.round(data.blockCd * 1000.0)))
                    .put("hp_cost", round2(data.hpCost));
        }
        if (!isBot(p)) {
            HumanBehaviorStats stats = humanBehavior.get(p.getUniqueId());
            if (stats != null) {
                o.put("style_hint", stats.styleHint())
                        .put("style_confidence", stats.styleConfidence());
            }
        }
        FakeBot bot = botByPlayer(p);
        if (bot != null) {
            BotAI ai = bot.getAi();
            o.put("bot_profile", TelemetryJson.obj()
                    .put("level", bot.getLevel())
                    .put("playstyle", bot.getPlaystyle().name())
                    .put("tactic", ai != null && ai.getActiveTactic() != null ? ai.getActiveTactic().name() : "NONE")
                    .put("reaction_ticks", ai != null ? ai.getReactionTicks() : 0)
                    .put("lod", ai != null ? ai.getLodLevel() : 1));
        }
        return o;
    }

    private TelemetryJson.Obj observationObject(Player p, boolean bot, List<Player> visible, Crosshair crosshair) {
        List<Object> enemies = new ArrayList<>();
        for (Player e : visible) {
            double dist = p.getEyeLocation().distance(e.getEyeLocation());
            double dx = e.getX() - p.getX();
            double dy = e.getEyeLocation().getY() - p.getEyeLocation().getY();
            double dz = e.getZ() - p.getZ();
            double horizontal = Math.sqrt(dx * dx + dz * dz);
            double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
            double targetPitch = Math.toDegrees(-Math.atan2(dy, Math.max(0.001, horizontal)));
            Vector velocity = e.getVelocity();
            enemies.add(TelemetryJson.obj()
                    .put("id", actorId(e))
                    .put("name", sanitize(e.getName()))
                    .put("position", List.of(round2(dx), round2(dy), round2(dz)))
                    .put("velocity", List.of(round2(velocity.getX()), round2(velocity.getY()), round2(velocity.getZ())))
                    .put("distance", round2(dist))
                    .put("height_diff", round2(dy))
                    .put("angle_deg", round2(directionToDegrees(p, e.getLocation())))
                    .put("relative_yaw", round2(normalizeAngle(targetYaw - p.getLocation().getYaw())))
                    .put("relative_pitch", round2(normalizeAngle(targetPitch - p.getLocation().getPitch())))
                    .put("has_los", true)
                    .put("in_cover", e.isSneaking())
                    .put("sneaking", e.isSneaking())
                    .put("on_ground", e.isOnGround())
                    .put("aiming_at_me", isAimingAt(e, p))
                    .put("hp_estimate", round2(e.getHealth() / Math.max(1.0, e.getMaxHealth()))));
        }
        List<Object> allies = new ArrayList<>();
        for (Player ally : p.getWorld().getPlayers()) {
            if (ally.equals(p) || ally.isDead() || !ally.isOnline()) continue;
            if (!sameTeam(p, ally)) continue;
            double dist = p.getLocation().distance(ally.getLocation());
            if (dist > 35.0) continue;
            allies.add(TelemetryJson.obj()
                    .put("id", actorId(ally))
                    .put("distance", round2(dist))
                    .put("hp", round2(ally.getHealth())));
            if (allies.size() >= 6) break;
        }
        List<Object> sounds = new ArrayList<>();
        for (SoundRecord sound : recentSounds.getOrDefault(p.getUniqueId(), List.of())) {
            if (System.currentTimeMillis() - sound.timeMs > 1200L) continue;
            sounds.add(TelemetryJson.obj()
                    .put("kind", sound.kind)
                    .put("direction_deg", round2(sound.direction))
                    .put("distance", round2(sound.distance))
                    .put("age_ms", Math.max(0L, System.currentTimeMillis() - sound.timeMs)));
            if (sounds.size() >= 6) break;
        }
        List<Object> covers = new ArrayList<>();
        FakeBot fb = botByPlayer(p);
        if (fb != null && fb.getAi() != null && fb.getAi().getCoverLocation() != null) {
            covers.add(TelemetryJson.obj()
                    .put("position", locationList(fb.getAi().getCoverLocation()))
                    .put("distance", round2(p.getLocation().distance(fb.getAi().getCoverLocation()))));
        }
        List<String> scoresList = new ArrayList<>();
        for (Map.Entry<String, Integer> e : currentScores().entrySet()) {
            scoresList.add(e.getKey() + ":" + e.getValue());
        }
        TelemetryJson.Obj crosshairObj = null;
        if (crosshair != null) {
            crosshairObj = TelemetryJson.obj()
                    .put("kind", crosshair.kind)
                    .put("distance", round2(crosshair.distance))
                    .put("entity", crosshair.entity != null ? actorId(crosshair.entity) : null)
                    .put("entity_name", crosshair.entity != null ? sanitize(crosshair.entity.getName()) : null)
                    .put("block_type", crosshair.blockType);
        }
        return base("observation", p)
                .put("enemies", enemies)
                .put("allies", allies)
                .put("sounds", sounds)
                .put("crosshair", crosshairObj)
                .put("world_context", settings.recordWorldContext
                        ? worldContext(p, bot && !settings.recordBotWorldContext) : null)
                .put("navmesh", settings.recordWorldContext && (!bot || settings.recordBotWorldContext)
                        ? navMeshContext(p) : null)
                .put("damage_from_deg", lastDamageDirection.get(p.getUniqueId()))
                .put("covers", covers)
                .put("zone_center", locationList(plugin.getGameManager().getCurrentZoneCenter()))
                .put("scores", scoresList)
                .put("alive_allies", countAlive(p, true))
                .put("alive_enemies", countAlive(p, false))
                .put("input_inferred", true)
                .put("observer_bot", bot)
                .put("style_hint", !bot && humanBehavior.get(p.getUniqueId()) != null
                        ? humanBehavior.get(p.getUniqueId()).styleHint() : null)
                .put("style_confidence", !bot && humanBehavior.get(p.getUniqueId()) != null
                        ? humanBehavior.get(p.getUniqueId()).styleConfidence() : null);
    }

    private void trackVisibility(Player p, List<Player> visible, long now) {
        Set<UUID> current = new HashSet<>();
        for (Player e : visible) current.add(e.getUniqueId());
        Set<UUID> previous = visibleEnemies.put(p.getUniqueId(), current);
        Map<UUID, Long> seen = seenSince.computeIfAbsent(p.getUniqueId(), k -> new HashMap<>());
        for (Player e : visible) {
            if (previous == null || !previous.contains(e.getUniqueId())) {
                seen.put(e.getUniqueId(), now);
                roundEvent(base("enemy_visible", p)
                        .put("enemy", actorId(e))
                        .put("distance", round2(p.getEyeLocation().distance(e.getEyeLocation())))
                        .put("angle_deg", round2(directionToDegrees(p, e.getLocation())))
                        .put("has_los", true)
                        .put("detection", "sight"));
            }
        }
        if (previous != null) {
            for (UUID old : previous) {
                if (current.contains(old)) continue;
                seen.remove(old);
                Player lost = Bukkit.getPlayer(old);
                roundEvent(base("enemy_lost", p)
                        .put("enemy", lost != null ? actorId(lost) : old.toString())
                        .put("reason", "no_los_or_out_of_view"));
            }
        }
    }

    private Crosshair resolveCrosshair(Player p) {
        Location eye = p.getEyeLocation();
        Vector dir = eye.getDirection().normalize();
        double maxDistance = 64.0;
        RayTraceResult blockHit = p.getWorld().rayTraceBlocks(eye, dir, maxDistance, FluidCollisionMode.NEVER, true);
        double blockDistance = blockHit != null && blockHit.getHitBlock() != null
                ? blockHit.getHitPosition().distance(eye.toVector()) : maxDistance;

        RayTraceResult entityHit = p.getWorld().rayTraceEntities(eye, dir, blockDistance, 0.35,
                entity -> {
                    if (entity.equals(p) || !(entity instanceof LivingEntity living) || living.isDead()) return false;
                    if (entity instanceof Player target) {
                        return plugin.getGameManager().isTargetable(target) && !sameTeam(p, target);
                    }
                    return true;
                });
        if (entityHit != null && entityHit.getHitEntity() != null) {
            Entity hit = entityHit.getHitEntity();
            return new Crosshair("entity", hit, null,
                    entityHit.getHitPosition().distance(eye.toVector()));
        }
        if (blockHit != null && blockHit.getHitBlock() != null) {
            return new Crosshair("block", null, blockHit.getHitBlock().getType().name(), blockDistance);
        }
        return new Crosshair("air", null, null, maxDistance);
    }

    private TelemetryJson.Obj worldContext(Player p, boolean bot) {
        Location loc = p.getLocation();
        double yaw = Math.toRadians(loc.getYaw());
        double fx = -Math.sin(yaw);
        double fz = Math.cos(yaw);
        double rx = -fz;
        double rz = fx;
        TelemetryJson.Obj context = TelemetryJson.obj()
                .put("feet", blockName(loc.clone().subtract(0, 0.2, 0)))
                .put("body", blockName(loc.clone().add(0, 1.0, 0)))
                .put("head", blockName(loc.clone().add(0, 1.7, 0)))
                .put("ahead", blockName(loc.clone().add(fx * 1.2, 0, fz * 1.2)))
                .put("left", blockName(loc.clone().add(-rx * 1.2, 0, -rz * 1.2)))
                .put("right", blockName(loc.clone().add(rx * 1.2, 0, rz * 1.2)))
                .put("above", blockName(loc.clone().add(0, 2.2, 0)));
        if (!bot) {
            context.put("terrain", terrainContext(p));
        }
        return context;
    }

    /**
     * Compact 8-direction probe of the local terrain. It is intentionally
     * cheaper than a full voxel snapshot: the model gets walls, drops and cover
     * in the player's own frame instead of a raw block grid.
     */
    private TelemetryJson.Obj terrainContext(Player p) {
        Location base = p.getLocation();
        int obstacleMask = 0;
        int dropMask = 0;
        int coverMask = 0;
        List<Double> wallDistances = new ArrayList<>(8);
        List<String> directions = List.of(
                "front", "front_right", "right", "back_right",
                "back", "back_left", "left", "front_left");
        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(base.getYaw() + i * 45.0);
            double dx = -Math.sin(angle);
            double dz = Math.cos(angle);
            double wall = 4.0;
            for (double distance = 0.6; distance <= 4.0; distance += 0.4) {
                Location feet = base.clone().add(dx * distance, 0, dz * distance);
                if (feet.getBlock().getType().isSolid()
                        || feet.clone().add(0, 1.0, 0).getBlock().getType().isSolid()
                        || feet.clone().add(0, 1.7, 0).getBlock().getType().isSolid()) {
                    wall = distance;
                    break;
                }
            }
            wallDistances.add(round2(wall));
            if (wall <= 1.6) obstacleMask |= (1 << i);
            if (wall <= 2.6) coverMask |= (1 << i);

            Location ahead = base.clone().add(dx * 1.6, 0, dz * 1.6);
            boolean noFloor = !ahead.clone().subtract(0, 0.25, 0).getBlock().getType().isSolid()
                    && !ahead.clone().subtract(0, 1.25, 0).getBlock().getType().isSolid()
                    && !ahead.clone().subtract(0, 3.0, 0).getBlock().getType().isSolid();
            boolean liquid = ahead.getBlock().isLiquid()
                    || ahead.clone().subtract(0, 1.0, 0).getBlock().isLiquid();
            if (noFloor || liquid) dropMask |= (1 << i);
        }
        com.rounds.blocks.BlockStorage.ZoneBounds bounds = plugin.getGameManager().getCurrentZoneBounds();
        boolean insideZone = bounds != null && bounds.contains(base);
        return TelemetryJson.obj()
                .put("directions", directions)
                .put("wall_distance", wallDistances)
                .put("obstacle_mask", obstacleMask)
                .put("cover_mask", coverMask)
                .put("drop_mask", dropMask)
                .put("obstacle_directions", Integer.bitCount(obstacleMask))
                .put("cover_directions", Integer.bitCount(coverMask))
                .put("drop_directions", Integer.bitCount(dropMask))
                .put("inside_zone", insideZone);
    }

    private TelemetryJson.Obj navMeshContext(Player p) {
        com.rounds.bot.ArenaNavMesh mesh = plugin.getBotManager() != null
                ? plugin.getBotManager().getNavMesh() : null;
        if (mesh == null || mesh.isEmpty()) return null;
        com.rounds.bot.ArenaNavMesh.NavNode nearest = mesh.getNearestNode(p.getLocation());
        int covers = 0;
        double nearestCover = 99.0;
        for (com.rounds.bot.ArenaNavMesh.NavNode node : mesh.getCoverNodes()) {
            double distance = node.loc.distance(p.getLocation());
            if (distance <= 8.0) covers++;
            if (distance < nearestCover) nearestCover = distance;
        }
        com.rounds.blocks.BlockStorage.ZoneBounds bounds = plugin.getGameManager().getCurrentZoneBounds();
        TelemetryJson.Obj zone = null;
        double edgeDistance = 0.0;
        double relativeX = 0.0;
        double relativeZ = 0.0;
        if (bounds != null) {
            edgeDistance = Math.min(Math.min(p.getX() - bounds.minX, bounds.maxX - p.getX()),
                    Math.min(p.getZ() - bounds.minZ, bounds.maxZ - p.getZ()));
            relativeX = (p.getX() - bounds.minX) / Math.max(1.0, bounds.width());
            relativeZ = (p.getZ() - bounds.minZ) / Math.max(1.0, bounds.depth());
            zone = TelemetryJson.obj()
                    .put("min_x", bounds.minX).put("max_x", bounds.maxX)
                    .put("min_z", bounds.minZ).put("max_z", bounds.maxZ)
                    .put("width", bounds.width()).put("depth", bounds.depth());
        }
        return TelemetryJson.obj()
                .put("nodes", mesh.getAllNodes().size())
                .put("nearest_node", nearest != null ? nearest.id : null)
                .put("nearest_distance", nearest != null
                        ? round2(Math.sqrt(nearest.distanceSquared(p.getLocation()))) : null)
                .put("cover_nodes_8m", covers)
                .put("nearest_cover_m", nearestCover < 99.0 ? round2(nearestCover) : null)
                .put("zone", zone)
                .put("distance_to_edge", round2(Math.max(0.0, edgeDistance)))
                .put("zone_relative_x", round2(relativeX))
                .put("zone_relative_z", round2(relativeZ));
    }

    private String blockName(Location loc) {
        Block block = loc.getBlock();
        return block.getType().name();
    }

    private List<Player> visibleEnemies(Player p, boolean bot) {
        List<Player> result = new ArrayList<>(8);
        double maxSq = Math.pow(plugin.getRoundsConfig().getBotMaxVisionDistance(), 2);
        double fovHalf = plugin.getRoundsConfig().getBotVisionFov() / 2.0;
        for (Player other : p.getWorld().getPlayers()) {
            if (other.equals(p) || other.isDead() || !other.isOnline()) continue;
            if (other.getGameMode() == GameMode.SPECTATOR || other.getGameMode() == GameMode.CREATIVE) continue;
            if (other.isInvisible() || other.hasPotionEffect(org.bukkit.potion.PotionEffectType.INVISIBILITY)) continue;
            if (sameTeam(p, other)) continue;
            if (!plugin.getGameManager().isTargetable(other)) continue;
            double distSq = p.getEyeLocation().distanceSquared(other.getEyeLocation());
            if (distSq > maxSq) continue;
            if (directionToDegrees(p, other.getLocation()) > fovHalf) continue;
            if (!p.hasLineOfSight(other)) continue;
            result.add(other);
            if (result.size() >= 8) break;
        }
        result.sort(Comparator.comparingDouble(a -> p.getEyeLocation().distanceSquared(a.getEyeLocation())));
        return result;
    }

    private HumanBehaviorStats behavior(Player player) {
        return humanBehavior.computeIfAbsent(player.getUniqueId(), ignored -> new HumanBehaviorStats());
    }

    private void emitBehaviorProfiles() {
        if (!settings.recordStyleProfile || behaviorProfilesEmitted) return;
        behaviorProfilesEmitted = true;
        long now = System.currentTimeMillis();
        double minutes = Math.max(1.0 / 60.0, (now - roundStartMs) / 60000.0);
        for (Map.Entry<UUID, HumanBehaviorStats> entry : humanBehavior.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || !player.isOnline() || isBot(player)) continue;
            HumanBehaviorStats stats = entry.getValue();
            TelemetryJson.Obj ev = base("behavior_profile", player)
                    .put("shots", stats.shots)
                    .put("hits", stats.hits)
                    .put("damage_dealt", round2(stats.damageDealt))
                    .put("damage_taken", round2(stats.damageTaken))
                    .put("blocks", stats.blocks)
                    .put("reloads", stats.reloads)
                    .put("strafe_changes", stats.strafeChanges)
                    .put("average_shot_distance", stats.averageShotDistance())
                    .put("shots_per_minute", round2(stats.shots / minutes))
                    .put("strafe_changes_per_minute", round2(stats.strafeChanges / minutes))
                    .put("aim_speed_avg_deg", stats.averageAimSpeed())
                    .put("raw_packets", stats.rawPackets)
                    .put("packet_interval_avg_ms", stats.averagePacketIntervalMs())
                    .put("raw_aim_speed_avg_deg_s", stats.averageRawAimSpeed())
                    .put("aim_speed_p50_deg_s", stats.percentileAimSpeed(0.50))
                    .put("aim_speed_p90_deg_s", stats.percentileAimSpeed(0.90))
                    .put("aim_speed_p99_deg_s", stats.percentileAimSpeed(0.99))
                    .put("aim_speed_max_deg_s", round2(stats.maxAimSpeed))
                    .put("flick_count", stats.flicks)
                    .put("flick_ratio", stats.rawPackets > 0
                            ? round2(stats.flicks / (double) stats.rawPackets) : 0.0)
                    .put("has_raw_input", stats.rawPackets > 0)
                    .put("style_hint", stats.styleHint())
                    .put("style_confidence", stats.styleConfidence())
                    .put("derived", true);
            actorEvent(player, ev);
            roundEvent(ev);
        }
    }

    private void recordRawInput(RawInput frame) {
        if (!active || frame == null || !settings.recordHumans || !settings.behaviorCloning) return;
        Player player = Bukkit.getPlayer(frame.playerId());
        if (player == null || !player.isOnline() || isBot(player)) return;
        if (player.getGameMode() == GameMode.SPECTATOR) return;
        GameManager gm = plugin.getGameManager();
        if (gm == null || gm.getState() != GameState.PLAYING || !gm.isTargetable(player)) return;

        RawState previous = lastRaw.put(frame.playerId(),
                new RawState(frame.nanoTime(), frame.x(), frame.y(), frame.z(), frame.yaw(), frame.pitch()));
        long lagMs = Math.max(0L, (System.nanoTime() - frame.nanoTime()) / 1_000_000L);
        long timestamp = System.currentTimeMillis() - lagMs;
        double dtMs = previous != null ? (frame.nanoTime() - previous.nanoTime) / 1_000_000.0 : 0.0;
        double dx = previous != null ? frame.x() - previous.x : 0.0;
        double dy = previous != null ? frame.y() - previous.y : 0.0;
        double dz = previous != null ? frame.z() - previous.z : 0.0;
        double dyaw = previous != null ? normalizeAngle(frame.yaw() - previous.yaw) : 0.0;
        double dpitch = previous != null ? normalizeAngle(frame.pitch() - previous.pitch) : 0.0;
        double dtSec = dtMs / 1000.0;
        double angularSpeed = dtSec > 1e-6 ? (Math.abs(dyaw) + Math.abs(dpitch)) / dtSec : 0.0;

        TelemetryJson.Obj event = base("input_raw", player)
                .put("seq", frame.sequence())
                .put("nano_time", frame.nanoTime())
                .put("ts_ms", timestamp)
                .put("arrival_lag_ms", lagMs)
                .put("dt_ms", round3(dtMs))
                .put("x", round2(frame.x()))
                .put("y", round2(frame.y()))
                .put("z", round2(frame.z()))
                .put("yaw", round2(frame.yaw()))
                .put("pitch", round2(frame.pitch()))
                .put("dx", round2(dx))
                .put("dy", round2(dy))
                .put("dz", round2(dz))
                .put("dyaw", round2(dyaw))
                .put("dpitch", round2(dpitch))
                .put("angular_speed_deg_s", round2(angularSpeed))
                .put("on_ground", frame.onGround())
                .put("has_pos", frame.hasPos())
                .put("has_rot", frame.hasRot())
                .put("packet", frame.packetType());
        actorEvent(player, event);
        rawInputEvents++;
        behavior(player).rawInput(dtMs, dyaw, dpitch, angularSpeed);
    }

    private int samplesForHz(int hz) {
        return Math.max(1, (int) Math.round(samplesPerSecond / Math.max(1, hz)));
    }

    private boolean isHumanInCombat(Player p) {
        for (Player other : p.getWorld().getPlayers()) {
            if (other.equals(p) || other.isDead() || !other.isOnline()) continue;
            if (other.getGameMode() == GameMode.SPECTATOR || other.getGameMode() == GameMode.CREATIVE) continue;
            if (sameTeam(p, other)) continue;
            if (p.getLocation().distanceSquared(other.getLocation()) <= 400.0) return true;
        }
        return false;
    }

    private boolean isBotInCombat(FakeBot bot, Player p) {
        if (bot == null || bot.getAi() == null) return false;
        if (bot.getAi().getCurrentTarget() != null) return true;
        // A live target is the reliable combat signal. Nearby allies/enemies are
        // still captured by the regular 5 Hz observation cadence, so this method
        // must stay O(1) when 500 bots are recorded.
        return false;
    }

    private Player nearest(List<Player> list, Player from) {
        Player best = null;
        double bestSq = Double.MAX_VALUE;
        for (Player p : list) {
            double d = from.getEyeLocation().distanceSquared(p.getEyeLocation());
            if (d < bestSq) {
                bestSq = d;
                best = p;
            }
        }
        return best;
    }

    private List<Object> candidateList(Player p, List<Player> visible, LivingEntity target) {
        List<Object> list = new ArrayList<>();
        for (Player e : visible) {
            double dist = p.getLocation().distance(e.getLocation());
            double threat = Math.max(0.0, 1.0 - dist / 30.0);
            list.add(TelemetryJson.obj()
                    .put("id", actorId(e))
                    .put("distance", round2(dist))
                    .put("angle_deg", round2(directionToDegrees(p, e.getLocation())))
                    .put("has_los", true)
                    .put("threat", round2(threat))
                    .put("score", round2(threat + (target != null && target.getUniqueId().equals(e.getUniqueId()) ? 0.5 : 0.0))));
        }
        return list;
    }

    private List<Object> actionCandidates(PlayerData data, String tactic) {
        List<Object> list = new ArrayList<>();
        list.add(TelemetryJson.obj().put("action", "shoot").put("score", round2(data != null && data.ammo > 0 ? 0.9 : 0.1)));
        list.add(TelemetryJson.obj().put("action", tactic.toLowerCase(Locale.ROOT)).put("score", 0.7));
        list.add(TelemetryJson.obj().put("action", "take_cover").put("score", 0.3));
        list.add(TelemetryJson.obj().put("action", "reload").put("score", round2(data != null && data.ammo <= 0 ? 0.8 : 0.1)));
        return list;
    }

    // ------------------------------------------------------------------
    // Writers and events
    // ------------------------------------------------------------------

    private TelemetryJson.Obj base(String type, Player actor) {
        TelemetryJson.Obj o = TelemetryJson.obj()
                .put("schema", SCHEMA)
                .put("game", gameId)
                .put("round", currentRound)
                .put("tick", tick)
                .put("ts_ms", System.currentTimeMillis())
                .put("type", type);
        if (actor != null) {
            boolean bot = isBot(actor);
            o.put("actor", actorId(actor))
                    .put("actor_name", sanitize(actor.getName()))
                    .put("bot", bot)
                    .put("team", teamName(actor));
        }
        return o;
    }

    private void actorEvent(Player actor, TelemetryJson.Obj event) {
        if (!active || event == null) return;
        boolean bot = isBot(actor);
        if (bot ? !settings.recordBots : !settings.recordHumans) return;
        AsyncJsonlWriter writer = bot ? botsWriter : humanWriter(actor);
        if (writer != null) {
            writer.write(event.json());
            if (bot) botLineCount.incrementAndGet();
            else humanLineCount.incrementAndGet();
        }
        if (!bot) hasHumans = true;
    }

    private void cardEvent(Player actor, TelemetryJson.Obj event) {
        if (cardsWriter != null) cardsWriter.write(event.json());
    }

    private void roundEvent(TelemetryJson.Obj event) {
        if (roundEvents != null) roundEvents.write(event.json());
    }

    private void gameEvent(TelemetryJson.Obj event) {
        if (rootEvents != null) rootEvents.write(event.json());
    }

    private AsyncJsonlWriter humanWriter(Player player) {
        if (player == null || roundDir == null) return null;
        return humanWriters.computeIfAbsent(player.getUniqueId(), uuid -> {
            File playersDir = new File(roundDir, "players");
            playersDir.mkdirs();
            File f = new File(playersDir, sanitize(player.getName()) + "_player.jsonl");
            AsyncJsonlWriter w = newWriter(f, settings.maxQueueSize);
            return w;
        });
    }

    private AsyncJsonlWriter newWriter(File plainFile, int queue) {
        File file = plainFile;
        if (settings.gzipOnClose) {
            file = new File(plainFile.getParentFile(), plainFile.getName() + ".gz");
        }
        AsyncJsonlWriter w = new AsyncJsonlWriter(file, settings.gzipOnClose, queue);
        w.start();
        return w;
    }

    private void openRootWriter() {
        rootEvents = newWriter(new File(gameDir, "events.jsonl"), settings.maxQueueSize);
    }

    private void closeRoundWriters(boolean wait) {
        if (roundEvents != null) { if (wait) roundEvents.closeAndWait(1500L); else roundEvents.close(); roundEvents = null; }
        if (botsWriter != null) { if (wait) botsWriter.closeAndWait(1500L); else botsWriter.close(); botsWriter = null; }
        if (cardsWriter != null) { if (wait) cardsWriter.closeAndWait(1500L); else cardsWriter.close(); cardsWriter = null; }
        for (AsyncJsonlWriter w : humanWriters.values()) {
            if (wait) w.closeAndWait(1500L); else w.close();
        }
        humanWriters.clear();
    }

    private void writeDeckSnapshots() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (isBot(p) ? !settings.recordBots : !settings.recordHumans) continue;
            PlayerData d = data(p);
            if (d == null || d.getOwnedCards().isEmpty()) continue;
            TelemetryJson.Obj ev = base("deck_snapshot", p).put("cards", new ArrayList<>(d.getOwnedCards()));
            actorEvent(p, ev);
            roundEvent(ev);
        }
    }

    private void perfEvent() {
        if (!active) return;
        TelemetryJson.Obj ev = base("perf_sample", null)
                .put("tps", round2(Bukkit.getTPS()[0]))
                .put("players", Bukkit.getOnlinePlayers().size())
                .put("bots", plugin.getBotManager() != null ? plugin.getBotManager().getBots().size() : 0)
                .put("heap_used_mb", Runtime.getRuntime().totalMemory() / 1024 / 1024)
                .put("heap_max_mb", Runtime.getRuntime().maxMemory() / 1024 / 1024)
                .put("telemetry_written", totalWritten())
                .put("telemetry_dropped", totalDropped())
                .put("raw_input_events", rawInputEvents)
                .put("input_taps", plugin.getInputCapture() != null
                        ? plugin.getInputCapture().stats().taps() : 0);
        gameEvent(ev);
        gameEvent(base("record_status", null)
                .put("written", totalWritten())
                .put("dropped", totalDropped())
                .put("queue", roundEvents != null ? roundEvents.getQueueSize() : 0)
                .put("root_status", rootEvents != null ? rootEvents.getStatus() : "closed")
                .put("round_status", roundEvents != null ? roundEvents.getStatus() : "closed"));
    }

    private void writeSummary(String winner, String reason) {
        if (gameDir == null) return;
        long humanLines = humanLineCount.get();
        long botLines = botLineCount.get();
        TelemetryJson.Obj summary = TelemetryJson.obj()
                .put("schema", SCHEMA)
                .put("game", gameId)
                .put("winner", winner)
                .put("reason", reason)
                .put("rounds", currentRound)
                .put("has_humans", hasHumans)
                .put("debug_only", !hasHumans)
                .put("duration_ms", Math.max(0L, System.currentTimeMillis() - gameStartMs))
                .put("human_lines", humanLines)
                .put("bot_lines", botLines)
                .put("raw_input_events", rawInputEvents)
                .put("input_taps", plugin.getInputCapture() != null
                        ? plugin.getInputCapture().stats().taps() : 0)
                .put("behavior_cloning", settings.behaviorCloning)
                .put("telemetry_features", "raw_input_v1")
                .put("dropped_lines", totalDropped())
                .put("status", "complete");
        writeDirect(new File(gameDir, "summary.json"), summary.json());
    }

    private TelemetryJson.Obj metaObject(java.util.Collection<? extends Player> participants) {
        List<Object> list = participantList(participants);
        Location center = plugin.getGameManager().getCurrentZoneCenter();
        com.rounds.blocks.BlockStorage.ZoneBounds bounds = plugin.getGameManager().getCurrentZoneBounds();
        return TelemetryJson.obj()
                .put("schema", SCHEMA)
                .put("game", gameId)
                .put("plugin_version", plugin.getDescription().getVersion())
                .put("server", Bukkit.getName() + " " + Bukkit.getVersion())
                .put("minecraft", Bukkit.getMinecraftVersion())
                .put("started_ms", gameStartMs)
                .put("world", center != null && center.getWorld() != null ? center.getWorld().getName() : null)
                .put("zone_center", locationList(center))
                .put("zone_bounds", bounds != null
                        ? TelemetryJson.obj().put("min_x", bounds.minX).put("max_x", bounds.maxX)
                        .put("min_z", bounds.minZ).put("max_z", bounds.maxZ)
                        .put("width", bounds.width()).put("depth", bounds.depth())
                        : null)
                .put("teams", plugin.getRoundsConfig().getEnabledTeams().stream().map(Enum::name).toList())
                .put("rounds_to_win", plugin.getGameManager().getRounds())
                .put("round_time_seconds", plugin.getRoundsConfig().getRoundTimeSeconds())
                .put("card_choice_seconds", plugin.getRoundsConfig().getCardChoiceTimeSeconds())
                .put("config_hash", configHash())
                .put("seed", null)
                .put("participants", list)
                .put("has_humans", hasHumans)
                .put("debug_only", !hasHumans)
                .put("behavior_cloning", settings.behaviorCloning)
                .put("telemetry_features", "raw_input_v1")
                .put("anonymize_uuids", settings.anonymizeUuids);
    }

    private List<Object> participantList(java.util.Collection<? extends Player> participants) {
        List<Object> list = new ArrayList<>();
        if (participants == null) return list;
        for (Player p : participants) {
            boolean bot = isBot(p);
            if (!bot) hasHumans = true;
            list.add(TelemetryJson.obj()
                    .put("id", actorId(p))
                    .put("name", sanitize(p.getName()))
                    .put("bot", bot)
                    .put("team", teamName(p))
                    .put("uuid", settings.anonymizeUuids ? null : p.getUniqueId().toString()));
        }
        return list;
    }

    private List<Object> cardList(List<Card> cards) {
        List<Object> list = new ArrayList<>();
        if (cards == null) return list;
        for (Card c : cards) {
            if (c == null) continue;
            list.add(TelemetryJson.obj()
                    .put("id", c.getId())
                    .put("family", c.getFamilyId())
                    .put("rarity", c.getRarity() != null ? c.getRarity().name() : null)
                    .put("effects", c.getEffects()));
        }
        return list;
    }

    private List<Integer> cardIds(List<Card> cards) {
        List<Integer> list = new ArrayList<>();
        if (cards != null) for (Card c : cards) if (c != null) list.add(c.getId());
        return list;
    }

    private Map<String, Integer> effectLevels(Player p) {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (PotionEffect effect : p.getActivePotionEffects()) {
            map.put(effect.getType().getName().toLowerCase(Locale.ROOT), effect.getAmplifier() + 1);
        }
        return map;
    }

    private Map<String, Object> effects(Player p) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (PotionEffect effect : p.getActivePotionEffects()) {
            map.put(effect.getType().getName().toLowerCase(Locale.ROOT), effect.getAmplifier() + 1);
        }
        return map;
    }

    private List<Integer> ownedCards(Player p) {
        PlayerData d = data(p);
        return d != null ? new ArrayList<>(d.getOwnedCards()) : new ArrayList<>();
    }

    private Map<String, Integer> currentScores() {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (GameTeam team : GameTeam.values()) {
            map.put(team.name(), plugin.getTeamManager().getWins(team));
        }
        return map;
    }

    private int countAlive(Player p, boolean allies) {
        int n = 0;
        for (Player other : p.getWorld().getPlayers()) {
            if (other.equals(p) || other.isDead() || !other.isOnline()) continue;
            if (other.getGameMode() == GameMode.SPECTATOR) continue;
            if (sameTeam(p, other) == allies && plugin.getGameManager().isTargetable(other)) n++;
        }
        return n;
    }

    private boolean sameTeam(Player a, Player b) {
        GameTeam ta = plugin.getTeamManager().getPlayerTeam(a.getUniqueId());
        GameTeam tb = plugin.getTeamManager().getPlayerTeam(b.getUniqueId());
        return ta != null && ta == tb;
    }

    private boolean isAimingAt(Player shooter, Player target) {
        Vector to = target.getEyeLocation().toVector().subtract(shooter.getEyeLocation().toVector());
        if (to.lengthSquared() < 1e-4) return false;
        return shooter.getEyeLocation().getDirection().normalize().dot(to.normalize()) > 0.985;
    }

    private double aimErrorDegrees(Player shooter, LivingEntity target) {
        Vector to = target.getEyeLocation().toVector().subtract(shooter.getEyeLocation().toVector());
        if (to.lengthSquared() < 1e-6) return 0.0;
        double dot = shooter.getEyeLocation().getDirection().normalize().dot(to.normalize());
        dot = Math.max(-1.0, Math.min(1.0, dot));
        return Math.toDegrees(Math.acos(dot));
    }

    private double directionToDegrees(Player viewer, Location target) {
        double dx = target.getX() - viewer.getX();
        double dz = target.getZ() - viewer.getZ();
        double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
        double delta = normalizeAngle(targetYaw - viewer.getLocation().getYaw());
        return Math.abs(delta);
    }

    private static double normalizeAngle(double angle) {
        angle = angle % 360.0;
        if (angle > 180.0) angle -= 360.0;
        if (angle < -180.0) angle += 360.0;
        return angle;
    }

    private void addSound(Player source, String kind, double distance, Location location) {
        if (!settings.recordP1Events || source == null || location == null) return;
        for (Player listener : source.getWorld().getPlayers()) {
            if (listener.equals(source) || listener.isDead()) continue;
            double dist = listener.getLocation().distance(location);
            if (dist > 30.0) continue;
            recentSounds.computeIfAbsent(listener.getUniqueId(), k -> new ArrayList<>())
                    .add(new SoundRecord(kind, directionToDegrees(listener, location), dist, System.currentTimeMillis()));
            List<SoundRecord> list = recentSounds.get(listener.getUniqueId());
            if (list.size() > 12) list.remove(0);
        }
    }

    private String actorId(Entity entity) {
        if (entity == null) return null;
        UUID uuid = entity.getUniqueId();
        String cached = actorIds.get(uuid);
        if (cached != null) return cached;
        String id;
        if (!settings.anonymizeUuids) {
            id = uuid.toString();
        } else {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-1");
                byte[] digest = md.digest(uuid.toString().getBytes(StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder(16);
                for (int i = 0; i < 8; i++) sb.append(String.format("%02x", digest[i]));
                id = "sha1:" + sb;
            } catch (Exception e) {
                id = "sha1:" + Integer.toHexString(uuid.hashCode());
            }
        }
        actorIds.put(uuid, id);
        return id;
    }

    private String botPlaystyle(Player p) {
        FakeBot bot = botByPlayer(p);
        return bot != null ? bot.getPlaystyle().name() : null;
    }

    private int botLevel(Player p) {
        FakeBot bot = botByPlayer(p);
        return bot != null ? bot.getLevel() : 0;
    }

    private String shooterTactic(Player p) {
        FakeBot bot = botByPlayer(p);
        if (bot == null || bot.getAi() == null || bot.getAi().getActiveTactic() == null) return null;
        return bot.getAi().getActiveTactic().name();
    }

    private FakeBot botByPlayer(Player p) {
        if (p == null || plugin.getBotManager() == null) return null;
        // Names are the bot manager's primary key; this avoids an O(N) UUID scan
        // when telemetry samples hundreds of players.
        FakeBot bot = plugin.getBotManager().getBot(p.getName());
        if (bot != null) return bot;
        return plugin.getBotManager().getBot(p.getUniqueId());
    }

    private boolean isBot(Player p) {
        return p != null && plugin.getBotManager() != null && plugin.getBotManager().isBot(p);
    }

    private PlayerData data(Player p) {
        return p != null && plugin.getPlayerDataManager() != null
                ? plugin.getPlayerDataManager().getData(p.getUniqueId()) : null;
    }

    private String teamName(Player p) {
        FakeBot bot = botByPlayer(p);
        if (bot != null && bot.getAssignedTeam() != null) return bot.getAssignedTeam().name();
        GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
        return team != null ? team.name() : null;
    }

    private static double round2(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return 0.0;
        return Math.round(value * 100.0) / 100.0;
    }

    private static double round3(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return 0.0;
        return Math.round(value * 1000.0) / 1000.0;
    }

    private static String sanitize(String name) {
        if (name == null) return "unknown";
        String clean = name.replaceAll("[^A-Za-z0-9_.-]", "_");
        return clean.length() > 32 ? clean.substring(0, 32) : clean;
    }

    private List<Object> locationList(Location loc) {
        if (loc == null) return null;
        return List.of(round2(loc.getX()), round2(loc.getY()), round2(loc.getZ()));
    }

    private List<Object> vectorList(Vector v) {
        if (v == null) return null;
        return List.of(round2(v.getX()), round2(v.getY()), round2(v.getZ()));
    }

    private void writeDirect(File file, String content) {
        try {
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();
            Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not write telemetry file " + file.getName() + ": " + e.getMessage());
        }
    }

    private File uniqueDir(File parent, String base) {
        File dir = new File(parent, base);
        int n = 2;
        while (dir.exists()) {
            dir = new File(parent, base + "_" + n++);
        }
        dir.mkdirs();
        return dir;
    }

    private void writeReadme() {
        File readme = new File(rootDir, "README.txt");
        if (readme.exists()) return;
        String text = "Rounds gameplay telemetry (developer-only)\n\n"
                + "This folder is created only when record_players_gameplay_for_training_bots is true.\n"
                + "It contains structured JSON Lines with player and bot gameplay events.\n"
                + "No chat messages, IP addresses, passwords or credentials are recorded.\n"
                + "UUIDs are hashed by default (training-recording.anonymize-uuids).\n"
                + "Real players are the target dataset; bots are a comparison baseline.\n"
                + "Delete this folder at any time to remove all recordings.\n";
        writeDirect(readme, text);
    }

    private void pruneOldGames() {
        if (rootDir == null || settings.maxGamesKeep <= 0) return;
        File[] dirs = rootDir.listFiles(f -> f.isDirectory() && f.getName().startsWith("game_"));
        if (dirs == null || dirs.length <= settings.maxGamesKeep) return;
        java.util.Arrays.sort(dirs, Comparator.comparingLong(File::lastModified));
        int remove = dirs.length - settings.maxGamesKeep;
        for (int i = 0; i < remove; i++) deleteRecursive(dirs[i]);
    }

    private void deleteRecursive(File file) {
        if (file == null) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteRecursive(child);
        }
        file.delete();
    }

    private String configHash() {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(plugin.getConfig().saveToString().getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(12);
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", digest[i]));
            return sb.toString();
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static final class HumanBehaviorStats {
        int shots;
        int hits;
        int blocks;
        int reloads;
        int strafeChanges;
        int movementSamples;
        double damageDealt;
        double damageTaken;
        double distanceSum;
        double aimSpeedSum;
        double samples;
        int lastDirX;
        int lastDirZ;
        int rawPackets;
        double rawIntervalSum;
        int rawIntervalSamples;
        double rawAimSpeedSum;
        int rawAimSpeedSamples;
        double maxAimSpeed;
        int flicks;
        final double[] rawSpeeds = new double[2048];
        int rawSpeedCount;
        int rawSpeedIndex;

        void rawInput(double dtMs, double dyaw, double dpitch, double angularSpeed) {
            rawPackets++;
            if (dtMs <= 0.5 || dtMs > 250.0) return;
            rawIntervalSum += dtMs;
            rawIntervalSamples++;
            rawAimSpeedSum += angularSpeed;
            rawAimSpeedSamples++;
            rawSpeeds[rawSpeedIndex++ % rawSpeeds.length] = angularSpeed;
            if (rawSpeedCount < rawSpeeds.length) rawSpeedCount++;
            if (angularSpeed > maxAimSpeed) maxAimSpeed = angularSpeed;
            if (angularSpeed >= 400.0) flicks++;
        }

        double averagePacketIntervalMs() {
            return rawIntervalSamples > 0
                    ? Math.round((rawIntervalSum / rawIntervalSamples) * 100.0) / 100.0 : 0.0;
        }

        double averageRawAimSpeed() {
            return rawAimSpeedSamples > 0
                    ? Math.round((rawAimSpeedSum / rawAimSpeedSamples) * 100.0) / 100.0 : 0.0;
        }

        double percentileAimSpeed(double percentile) {
            if (rawSpeedCount == 0) return 0.0;
            double[] copy = new double[rawSpeedCount];
            System.arraycopy(rawSpeeds, 0, copy, 0, rawSpeedCount);
            java.util.Arrays.sort(copy);
            int index = (int) Math.round(percentile * (copy.length - 1));
            index = Math.max(0, Math.min(copy.length - 1, index));
            return Math.round(copy[index] * 100.0) / 100.0;
        }

        void movement(double dx, double dz, double lookDegrees) {
            movementSamples++;
            samples++;
            aimSpeedSum += lookDegrees;
            if (Math.abs(dx) < 0.01 && Math.abs(dz) < 0.01) return;
            int sx = dx > 0 ? 1 : -1;
            int sz = dz > 0 ? 1 : -1;
            if (lastDirX != 0 && lastDirZ != 0 && (sx != lastDirX || sz != lastDirZ)) {
                strafeChanges++;
            }
            lastDirX = sx;
            lastDirZ = sz;
        }

        double averageShotDistance() {
            return shots > 0 ? Math.round((distanceSum / shots) * 100.0) / 100.0 : 0.0;
        }

        double averageAimSpeed() {
            return movementSamples > 0 ? Math.round((aimSpeedSum / movementSamples) * 100.0) / 100.0 : 0.0;
        }

        String styleHint() {
            if (samples < 5) return null;
            double avgDistance = shots > 0 ? distanceSum / shots : 0.0;
            double defenseRatio = (blocks + reloads) / (double) Math.max(1, shots);
            double strafeRatio = strafeChanges / (double) Math.max(1, movementSamples);
            if (avgDistance >= 16.0) return "TACTICAL_SNIPER";
            if (defenseRatio >= 0.45 || (blocks + reloads >= 3 && shots <= 3)) return "DEFENSIVE_TURTLE";
            if (strafeRatio >= 0.22) return "ERRATIC_BRAWLER";
            return "AGGRESSIVE_FLANKER";
        }

        double styleConfidence() {
            return Math.round(Math.min(1.0, samples / 30.0) * 100.0) / 100.0;
        }
    }

    public record ShotTarget(LivingEntity entity, String source) {}
    private record Crosshair(String kind, Entity entity, String blockType, double distance) {}
    private record Sample(double x, double y, double z, float yaw, float pitch, long timeMs,
                          long tick, double hp, boolean onGround) {}
    private record RawState(long nanoTime, double x, double y, double z, float yaw, float pitch) {}
    private record DraftInfo(List<Card> cards, long startedMs, boolean auto) {}
    private record SoundRecord(String kind, double direction, double distance, long timeMs) {}
    private static final class BotStuckState {
        double lastX = Double.NaN, lastY = Double.NaN, lastZ = Double.NaN;
        int stillTicks;
    }
}
