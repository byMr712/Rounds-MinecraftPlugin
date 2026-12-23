package com.rounds.game;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;
import org.bukkit.util.Vector;
import com.rounds.RoundsConfig;
import com.rounds.RoundsPlugin;
import com.rounds.blocks.BlockStorage;
import com.rounds.blocks.SpawnManager;
import com.rounds.bot.FakeBot;
import com.rounds.entity.RoundsEntities;
import com.rounds.item.GunItem;
import com.rounds.player.PlayerData;
import com.rounds.player.PlayerDataManager;
import com.rounds.teams.TeamManager;
import com.rounds.game.GameStateManager.SavedState;
import com.rounds.teams.TeamManager.GameTeam;
import com.rounds.util.Messages;
import com.rounds.nms.NmsBridge;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.GameRule;
import org.bukkit.World;
import org.bukkit.block.Block;
import com.rounds.RoundsKeys;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Phantom;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scoreboard.*;
import org.bukkit.util.Vector;

import org.bukkit.Location;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Random;

public class GameManager implements Listener {

    public enum GameState { WAITING, PLAYING, CARDS, ROUND_END, GAME_END }

    private final RoundsPlugin plugin;
    private GameState state = GameState.WAITING;
    private int roundsToWin;
    private int currentRound = 0;
    private double musicTick = 0;
    private int tickTaskId = -1;
    private final Set<UUID> deadPlayers = new HashSet<>();
    private final Set<UUID> pendingAutoDeaths = new HashSet<>();
    private final Map<UUID, Location> abyssalLastLocations = new HashMap<>();
    private final Map<UUID, Long> lastSilenceAuraTime = new HashMap<>();
    private final Map<UUID, Integer> syncedHearts = new HashMap<>();
    private final Map<UUID, Long> highlightGlowUntil = new HashMap<>();
    private final Set<GameTeam> losingTeams = new HashSet<>();
    private final GameStateManager stateManager;
    private final com.rounds.util.TabCompat tabCompat;
    private boolean wheelEnabled = false;
    private final Set<Integer> scheduledTaskIds = new HashSet<>();
    private final Set<Integer> phantomTaskIds = new HashSet<>();
    private int gameGeneration = 0;
    private static final Random RANDOM = new Random();
    private final Set<UUID> pendingCardJoiners = new HashSet<>();
    private final Set<UUID> returningJoiners = new HashSet<>();
    private final Map<GameRule<?>, Object> savedGameRules = new HashMap<>();
    private final Map<GameTeam, Location> teamSpawns = new HashMap<>();
    private Location currentZoneCenter = null;
    private BlockStorage.ZoneBounds currentZoneBounds = null;
    private List<String> pendingZoneDebugLines = Collections.emptyList();

    private static class WrongMapTeleportTask {
        final UUID playerId;
        final int startRound;
        final int startGeneration;
        final Location startZoneCenter;
        final long finishTimeMs;
        int lastAnnouncedSecond;

        WrongMapTeleportTask(UUID playerId, int startRound, int startGeneration, Location startZoneCenter) {
            this.playerId = playerId;
            this.startRound = startRound;
            this.startGeneration = startGeneration;
            this.startZoneCenter = startZoneCenter != null ? startZoneCenter.clone() : null;
            this.finishTimeMs = System.currentTimeMillis() + 3000L;
            this.lastAnnouncedSecond = 3;
        }
    }

    private final Map<UUID, WrongMapTeleportTask> wrongMapTasks = new HashMap<>();
    private final Map<UUID, Long> lastWrongMapCheckTime = new HashMap<>();
    private final Map<UUID, Boolean> lastWrongMapResult = new HashMap<>();
    private final Map<UUID, Location> chameleonLastLoc = new HashMap<>();
    private final Map<UUID, Integer> chameleonStillTicks = new HashMap<>();
    /** Players whose off-hand shield is currently hidden from other clients because they are invisible. */
    private final Set<UUID> hiddenInvisibleShields = new HashSet<>();
    private final Map<UUID, Long> afkLastActivity = new HashMap<>();
    private final Map<UUID, Integer> afkWarningSeconds = new HashMap<>();
    private boolean afkActive = false;
    private static final UUID SNOWBALL_MOD_ID = UUID.nameUUIDFromBytes("rounds_snowball".getBytes());
    private boolean gameActive = false;
    private boolean statsPromptSent = false;
    private boolean autoDeathEnabled = true;
    private long autoDeathNextEvent = 0;
    private boolean autoDeathNextIsKill = false;
    private boolean autoDeathInitialPhase = true;
    private long autoDeathPhaseDurationMs = 180000L;
    private BossBar autoDeathBossBar = null;
    private long cardDraftStartTime = 0L;
    private long cardDraftDurationMs = 30000L;
    private static final long AUTO_DEATH_DELAY_MS = 240_000L;
    private static final long AUTO_DEATH_INTERVAL_MS = 30_000L;

    public GameManager(RoundsPlugin plugin) {
        this.plugin = plugin;
        this.roundsToWin = plugin.getRoundsConfig().getDefaultRounds();
        this.stateManager = new GameStateManager(plugin);
        this.tabCompat = new com.rounds.util.TabCompat();
        startScoreboardTask();
    }

    public boolean isWheelEnabled() { return wheelEnabled; }
    public void setWheelEnabled(boolean enabled) { this.wheelEnabled = enabled; }
    public boolean isAutoDeathEnabled() { return autoDeathEnabled; }
    public void setAutoDeathEnabled(boolean enabled) { this.autoDeathEnabled = enabled; }

    public Location getGroundLocation(Location loc) {
        if (loc == null || loc.getWorld() == null) return loc;
        World w = loc.getWorld();
        Location ground = loc.clone();
        int startY = Math.min(loc.getBlockY(), w.getMaxHeight() - 1);
        int minY = w.getMinHeight();
        for (int y = startY; y >= minY; y--) {
            Material mat = w.getBlockAt(loc.getBlockX(), y, loc.getBlockZ()).getType();
            if (mat.isSolid()) {
                ground.setY(y + 1.0);
                return ground;
            }
        }
        ground.setY(w.getHighestBlockYAt(loc) + 1.0);
        return ground;
    }

    private void cancelScheduledTasks() {
        for (int id : scheduledTaskIds) {
            Bukkit.getScheduler().cancelTask(id);
        }
        scheduledTaskIds.clear();
    }

    private int scheduleDelayed(Runnable runnable, long delay) {
        final int[] idHolder = {-1};
        int id = Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> {
            scheduledTaskIds.remove(idHolder[0]);
            runnable.run();
        }, delay);
        idHolder[0] = id;
        scheduledTaskIds.add(id);
        return id;
    }

    public void startGame() {
        try {
            int cur = (int) getCurrentRound();
            if (!com.rounds.debug.DebugSession.active && !com.rounds.debug.DebugSession.triggered && com.rounds.debug.DebugSession.startAt == cur) {
                com.rounds.debug.DebugSession.triggered = true;
                com.rounds.debug.DebugSession.active = true;
                com.rounds.debug.DebugLog.initSession();
                com.rounds.debug.DebugLog.log("DEBUG", "AUTO-START triggered at round start of R#" + cur);
            }
            if (com.rounds.debug.DebugSession.active) {
                com.rounds.debug.DebugLog.log("GAME", "GAME-START");
            }
        } catch (Throwable ignored) {}
        List<Player> readyPlayers = getReadyPlayers();
        if (readyPlayers.size() < 2) {
            plugin.getServer().broadcastMessage(ChatColor.RED + Messages.get("game.not-enough-players"));
            return;
        }

        Set<GameTeam> teamsWithPlayers = new HashSet<>();
        for (Player p : readyPlayers) {
            GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (team != null) teamsWithPlayers.add(team);
        }
        if (teamsWithPlayers.size() < 2) {
            plugin.getServer().broadcastMessage(ChatColor.RED + Messages.get("game.not-enough-teams"));
            return;
        }
        if (isGameActive()) return;
        gameActive = true;
        statsPromptSent = false;
        List<Player> telemetryParticipants = new ArrayList<>(readyPlayers);
        if (plugin.getBotManager() != null) {
            for (com.rounds.bot.FakeBot bot : plugin.getBotManager().getBots()) {
                Player bp = bot.getBukkitPlayer();
                if (bp != null && !telemetryParticipants.contains(bp)) telemetryParticipants.add(bp);
            }
        }
        plugin.getTelemetry().startGame(telemetryParticipants);
        plugin.getTelemetry().phase("COUNTDOWN");
        if (plugin.getRoundMusicManager() != null) {
            plugin.getRoundMusicManager().resetPlaylist();
        }

        resetWins();
        resetAllCards();
        plugin.getPlayerDataManager().resetAllData();
        gameGeneration++;
        musicTick = 0;
        currentRound = 0;
        deadPlayers.clear();
        pendingAutoDeaths.clear();
        abyssalLastLocations.clear();
        lastSilenceAuraTime.clear();
        syncedHearts.clear();
        teamSpawns.clear();
        chameleonLastLoc.clear();
        chameleonStillTicks.clear();
        restoreInvisibleShields();
        com.rounds.listener.LegendaryEffects.resetAll();
        com.rounds.stats.MatchStatsManager.onGameStart();

        saveState();
        updateScoreboard();
        showNameTagsInGame();

        plugin.getCardManager().clearPendingPicks();
        applyGameRules();

        for (Player p : readyPlayers) {
            com.rounds.stats.MatchStatsManager.registerParticipant(p.getUniqueId(), p.getName());
            GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            plugin.getPlayerDataManager().trackPlayer(p.getUniqueId());
            plugin.getPlayerDataManager().savePlayerFullData(p.getUniqueId(), team, null);
        }

        BlockStorage bs = plugin.getBlockListener().getBlockStorage();
        Location lobby = bs.getLobbyBlock();

        if (lobby != null) {
            Location lobbyTp = getGroundLocation(lobby);
            for (Player p : readyPlayers) {
                p.teleport(lobbyTp);
            }
        }

        startCountdown(readyPlayers, teamsWithPlayers);
    }

    private void startCountdown(List<Player> readyPlayers, Set<GameTeam> teamsWithPlayers) {
        state = GameState.WAITING;
        applyDarkness();

        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (plugin.getTeamManager().getPlayerTeam(p.getUniqueId()) == null) {
                p.setGameMode(GameMode.SPECTATOR);
                p.setInvulnerable(true);
                p.setAllowFlight(true);
                p.setFlying(true);
                if (currentZoneCenter != null && currentZoneCenter.getWorld() != null) {
                    p.teleport(currentZoneCenter.clone().add(0, 3.0, 0));
                }
            }
        }

        BukkitRunnable countdown = new BukkitRunnable() {
            int count = (plugin != null) ? plugin.getRoundsConfig().getCountdownSeconds() : 3;
            final int gen = gameGeneration;

            @Override
            public void run() {
                if (gen != gameGeneration) {
                    // Игра была остановлена/перезапущена во время отсчёта — отменяем.
                    scheduledTaskIds.remove(getTaskId());
                    cancel();
                    return;
                }
                if (count <= 0) {
                    scheduledTaskIds.remove(getTaskId());
                    cancel();
                    finishStart(readyPlayers, teamsWithPlayers);
                    return;
                }

                plugin.getServer().broadcastMessage(ChatColor.YELLOW + "" + count);
                applyDarkness();

                for (Player p : plugin.getServer().getOnlinePlayers()) {
                    GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
                    if (team == null) {
                        p.setGameMode(GameMode.SPECTATOR);
                        p.setAllowFlight(true);
                        p.setFlying(true);
                    } else {
                        p.setGameMode(GameMode.ADVENTURE);
                        p.setAllowFlight(false);
                        p.setFlying(false);
                    }
                    p.setInvulnerable(true);
                }
                count--;
            }
        };
        countdown.runTaskTimer(plugin, 20L, 20L);
        scheduledTaskIds.add(countdown.getTaskId());
    }

    private void finishStart(List<Player> readyPlayers, Set<GameTeam> teamsWithPlayers) {
        broadcastBox(
            Messages.get("game.started"),
            Messages.get("game.rounds-to-win", roundsToWin),
            null
        );

        state = GameState.CARDS;
        plugin.getTelemetry().phase("CARDS");
        cardDraftStartTime = System.currentTimeMillis();
        int limitSec = (plugin != null) ? plugin.getRoundsConfig().getCardChoiceTimeSeconds() : 30;
        if (limitSec < 10) limitSec = 30;
        cardDraftDurationMs = limitSec * 1000L;
        startGameTick();
        currentRound = 0;
        com.rounds.hud.HudEngineCustomRealisation.refresh();
        updateMatchBossBar(cardDraftStartTime);

        pickRandomZoneAndAssignSpawns();

        removeDarkness();

        for (Player p : plugin.getServer().getOnlinePlayers()) {
            GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (team == null) {
                p.setGameMode(GameMode.SPECTATOR);
                p.setAllowFlight(true);
                p.setFlying(true);
                p.setInvulnerable(true);
                if (currentZoneCenter != null && currentZoneCenter.getWorld() != null) {
                    p.teleport(currentZoneCenter.clone().add(0, 3.0, 0));
                }
            }
        }

        Map<GameTeam, Integer> startTeamMemberCount = new HashMap<>();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (team != null) {
                ensureTeamSpawn(team);
                Location baseSpawn = teamSpawns.get(team);
                if (baseSpawn == null && currentZoneCenter != null) {
                    baseSpawn = currentZoneCenter.clone().add(0.5, 1.0, 0.5);
                }
                if (baseSpawn == null) {
                    baseSpawn = getGroundLocation(p.getLocation());
                }
                if (baseSpawn != null && baseSpawn.getWorld() != null) {
                    baseSpawn.getChunk().load();
                }
                int memberIdx = startTeamMemberCount.getOrDefault(team, 0);
                startTeamMemberCount.put(team, memberIdx + 1);
                Location spawn = (baseSpawn != null) ? getTeammateSpawnLocation(baseSpawn, memberIdx) : p.getLocation();
                p.teleport(spawn);
                com.rounds.bot.FakeBot bot = (plugin.getBotManager() != null) ? plugin.getBotManager().getBot(p.getName()) : null;
                if (bot != null) {
                    bot.resetPhysics();
                    bot.setRotation(spawn.getYaw(), spawn.getPitch());
                }
                p.setGameMode(GameMode.ADVENTURE);
                p.setAllowFlight(false);
                p.setFlying(false);
                p.setFoodLevel(20);
                p.setSaturation(5.0f);
                p.setExhaustion(0f);
                p.setFireTicks(0);
                p.setHealth(p.getMaxHealth());
                p.setInvulnerable(true);
                p.setVelocity(new Vector(0, 0, 0));
                p.setNoDamageTicks(0);
                giveGun(p);
                plugin.getCardManager().openCardSelection(p, team);
            }
        }
        showNameTagsInGame();
        updateScoreboard();
        saveState();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.RECORDS, 0.7f, 1.0f);
        }
    }

    public void giveGun(Player player) {
        boolean isBot = (plugin.getBotManager() != null && plugin.getBotManager().getBot(player.getName()) != null);
        ItemStack gun = GunItem.createGunItem();
        if (isBot) {
            for (int slot = 0; slot < 9; slot++) {
                player.getInventory().setItem(slot, gun.clone());
            }
        } else {
            for (int i = 0; i < player.getInventory().getSize(); i++) {
                ItemStack cur = player.getInventory().getItem(i);
                if (GunItem.isGun(cur) && cur.getType() != gun.getType()) {
                    player.getInventory().setItem(i, null);
                }
            }
            player.getInventory().setItem(0, gun.clone());
            ItemStack slot22 = player.getInventory().getItem(22);
            if (!GunItem.isGun(slot22) || slot22.getType() != gun.getType()) {
                player.getInventory().setItem(22, gun.clone());
            }
        }
        GunItem.initPlayerShield(player);
    }

    public void applyPlayerHP(Player player) {
        PlayerData data = plugin.getPlayerDataManager().getData(player);
        double baseMaxHP = data.getMaxHealth();
        double maxHP = baseMaxHP;
        if (data.pristinePerseverance > 0) {
            maxHP = baseMaxHP * (1.0 + data.pristinePerseverance);
        }
        maxHP = com.rounds.player.PlayerData.clampMaxHealth(maxHP);
        var attr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
        if (attr != null) {
            attr.setBaseValue(maxHP);
            player.setHealth(Math.min(maxHP, attr.getValue()));
        }
        com.rounds.player.PlayerDataManager.syncPlayerScale(player, data);
    }

    private void applyRoundEffects(Player player) {
        PlayerData data = plugin.getPlayerDataManager().getData(player);
        if (data != null) {
            data.phoenixUses = (int) data.phoenix;
            // Bullet Rain: +1 (or more) max ammo at the start of every round, permanently.
            if (data.bulletRain > 0) {
                data.maxAmmo += data.bulletRain;
                data.ammo = Math.min(data.ammo + data.bulletRain, data.maxAmmo);
            }
        }
    }

    private void applyPeriodicEffects() {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (!p.isValid()) continue;
            if (plugin.getTeamManager().getPlayerTeam(p.getUniqueId()) == null) continue;
            if (deadPlayers.contains(p.getUniqueId())) continue;
            PlayerData data = plugin.getPlayerDataManager().getData(p);
            GameTeam myTeam = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());

            if (plugin.getRoundsConfig().isColorNicknames()) {
                int hearts = getHeartCount(p);
                Integer lastSent = syncedHearts.get(p.getUniqueId());
                if (lastSent == null || lastSent != hearts) {
                    syncedHearts.put(p.getUniqueId(), hearts);
                    updateColoredName(p, myTeam);
                }
            }

            // Один общий запрос сущностей по максимальному нужному радиусу.
            double maxRadius = 0;
            if (data.highlight > 0) maxRadius = Math.max(maxRadius, 8.0);
            if (data.lifestealAura > 0) maxRadius = Math.max(maxRadius, 2.5);
            if (data.silenceAura > 0) maxRadius = Math.max(maxRadius, 5.0);
            if (data.coldAura > 0) maxRadius = Math.max(maxRadius, 8.0);
            if (data.speed > 0) maxRadius = Math.max(maxRadius, 5.0 + data.speed * 3.0);
            List<Entity> nearby = maxRadius > 0 ? p.getNearbyEntities(maxRadius, maxRadius, maxRadius)
                    : Collections.emptyList();

            if (data.highlight > 0) {
                for (Entity entity : nearby) {
                    if (!(entity instanceof Player radTarget) || radTarget.equals(p)) continue;
                    if (radTarget.getLocation().distanceSquared(p.getLocation()) > 64.0) continue; // 8^2
                    if (radTarget.getGameMode() == GameMode.SPECTATOR) continue;
                    GameTeam targetTeam = plugin.getTeamManager().getPlayerTeam(radTarget.getUniqueId());
                    if (myTeam != targetTeam) {
                        highlightGlowUntil.put(radTarget.getUniqueId(), (long) musicTick + 200L); // 10 seconds limit after leaving
                        radTarget.addPotionEffect(new org.bukkit.potion.PotionEffect(
                            PotionEffectType.GLOWING, 200, 0), true);
                    }
                }
            }
            if (data.autoReload > 0 && p.getGameMode() != GameMode.SPECTATOR) {
                if (data.ammo < data.maxAmmo && !GunItem.isReloading(p.getUniqueId())) {
                    data.ammo = Math.min(data.ammo + data.autoReload * 0.1, data.maxAmmo);
                }
                data.ammo = Math.min(data.ammo, data.maxAmmo);
            }
            if (data.lifestealAura > 0) {
                for (Entity entity : nearby) {
                    if (!(entity instanceof Player enemy)) continue;
                    if (enemy.getUniqueId().equals(p.getUniqueId())) continue;
                    if (enemy.getLocation().distanceSquared(p.getLocation()) > 6.25) continue; // 2.5^2
                    if (enemy.getGameMode() == GameMode.SPECTATOR) continue;
                    if (!enemy.isOnline() || !enemy.isValid() || enemy.getHealth() <= 0) continue;
                    if (deadPlayers.contains(enemy.getUniqueId()) || pendingCardJoiners.contains(enemy.getUniqueId())) continue;
                    GameTeam enemyTeam = plugin.getTeamManager().getPlayerTeam(enemy.getUniqueId());
                    if (myTeam != null && enemyTeam != null && myTeam != enemyTeam) {
                        var victimAttr = enemy.getAttribute(Attribute.GENERIC_MAX_HEALTH);
                        double victimMaxHp = victimAttr != null ? victimAttr.getValue() : enemy.getMaxHealth();
                        double steal = victimMaxHp * 0.05 * data.lifestealAura;
                        enemy.setNoDamageTicks(0);
                        enemy.damage(steal);
                        p.setHealth(Math.min(p.getHealth() + steal, p.getMaxHealth()));
                        break;
                    }
                }
            }
            if (data.silenceAura > 0) {
                long now = System.currentTimeMillis();
                for (Entity entity : nearby) {
                    if (!(entity instanceof LivingEntity enemy) || enemy.getUniqueId().equals(p.getUniqueId())) continue;
                    if (enemy.getLocation().distanceSquared(p.getLocation()) > 25.0) continue; // 5^2
                    if (entity instanceof Player silenceTarget) {
                        if (silenceTarget.getGameMode() == GameMode.SPECTATOR) continue;
                        GameTeam enemyTeam = plugin.getTeamManager().getPlayerTeam(silenceTarget.getUniqueId());
                        if (myTeam != null && enemyTeam != null && myTeam != enemyTeam) {
                            Long lastSilence = lastSilenceAuraTime.get(silenceTarget.getUniqueId());
                            if (lastSilence == null || now - lastSilence >= 2500) {
                                GunItem.silencePlayer(silenceTarget.getUniqueId());
                                GunItem.cancelReload(silenceTarget.getUniqueId());
                                GunItem.resetShieldActive(silenceTarget.getUniqueId());
                                lastSilenceAuraTime.put(silenceTarget.getUniqueId(), now);
                                Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> {
                                    GunItem.unsilencePlayer(silenceTarget.getUniqueId());
                                }, 60L);
                            }
                        }
                    }
                }
            }
            if (data.coldAura > 0) {
                // Chilling Presence: passively slows enemies within 8 blocks (refreshed every second).
                for (Entity entity : nearby) {
                    if (!(entity instanceof Player enemy) || enemy.getUniqueId().equals(p.getUniqueId())) continue;
                    if (enemy.getLocation().distanceSquared(p.getLocation()) > 64.0) continue; // 8^2
                    if (enemy.getGameMode() == GameMode.SPECTATOR) continue;
                    if (!enemy.isOnline() || !enemy.isValid() || enemy.getHealth() <= 0) continue;
                    if (deadPlayers.contains(enemy.getUniqueId()) || pendingCardJoiners.contains(enemy.getUniqueId())) continue;
                    GameTeam enemyTeam = plugin.getTeamManager().getPlayerTeam(enemy.getUniqueId());
                    if (myTeam != null && enemyTeam != null && myTeam != enemyTeam) {
                        enemy.addPotionEffect(new org.bukkit.potion.PotionEffect(
                            PotionEffectType.SLOW, 40, 1, true, false, false));
                    }
                }
            }
            if (data.abyssal > 0) {
                Location lastLoc = abyssalLastLocations.get(p.getUniqueId());
                Location currentLoc = p.getLocation();
                if (lastLoc != null && lastLoc.distanceSquared(currentLoc) < 0.25) {
                    data.abyssalTicks++;
                    int remaining = 10 - data.abyssalTicks;
                    if (remaining > 0) {
                        boolean ru = "ru".equalsIgnoreCase(Messages.getLanguageCode());
                        p.sendTitle("", ChatColor.DARK_PURPLE + (ru ? "Призыв... " + remaining + "с" : "Summoning... " + remaining + "s"), 0, 25, 0);
                    }
                    if (data.abyssalTicks >= 10) {
                        data.abyssalTicks = 0;
                        spawnAbyssalPhantom(p, data);
                    }
                } else {
                    if (data.abyssalTicks > 0) {
                        p.sendTitle("", ChatColor.RED + ("ru".equalsIgnoreCase(Messages.getLanguageCode()) ? "Призыв сброшен!" : "Summon cancelled!"), 0, 20, 0);
                    }
                    data.abyssalTicks = 0;
                }
                abyssalLastLocations.put(p.getUniqueId(), currentLoc.clone());
            }
            if (data.pristinePerseverance > 0) {
                var attr = p.getAttribute(Attribute.GENERIC_MAX_HEALTH);
                if (attr == null) continue;

                double baseMaxHP = data.getMaxHealth();
                double enhancedMaxHP = com.rounds.player.PlayerData.clampMaxHealth(baseMaxHP * (1.0 + data.pristinePerseverance));
                double currentMaxHP = attr.getValue();
                double currentHP = p.getHealth();
                boolean pristineActive = currentMaxHP > baseMaxHP + 0.5;

                if (currentHP >= 0.9 * enhancedMaxHP) {
                    if (!pristineActive && currentMaxHP < enhancedMaxHP - 0.5) {
                        attr.setBaseValue(enhancedMaxHP);
                        p.setHealth(Math.min(p.getHealth(), attr.getValue()));
                    }
                } else {
                    if (pristineActive) {
                        attr.setBaseValue(baseMaxHP);
                        p.setHealth(Math.min(p.getHealth(), attr.getValue()));
                    }
                }
            }
            if (data.chameleon > 0) {
                Location cur = p.getLocation();
                Location last = chameleonLastLoc.get(p.getUniqueId());
                if (last != null && last.distanceSquared(cur) < 0.01) {
                    int still = chameleonStillTicks.getOrDefault(p.getUniqueId(), 0) + 1;
                    if (still >= 5) {
                        still = 0;
                        p.addPotionEffect(new org.bukkit.potion.PotionEffect(
                            PotionEffectType.INVISIBILITY, 140, 0, false, false, false));
                    }
                    chameleonStillTicks.put(p.getUniqueId(), still);
                } else {
                    chameleonStillTicks.remove(p.getUniqueId());
                }
                chameleonLastLoc.put(p.getUniqueId(), cur.clone());
            }
            if (data.speed > 0) {
                double speedRangeSq = Math.pow(5.0 + data.speed * 3.0, 2);
                // Speed potions step by 20%, so map the card's authored bonus to the closest
                // amplifier instead of always granting a flat Speed I.
                int speedAmp = Math.max(0, Math.min(2, (int) Math.round(data.speed / 0.2) - 1));
                for (Entity entity : nearby) {
                    if (entity instanceof LivingEntity enemy && !enemy.getUniqueId().equals(p.getUniqueId())) {
                        if (enemy.getLocation().distanceSquared(p.getLocation()) > speedRangeSq) continue;
                        GameTeam enemyTeam = plugin.getTeamManager().getPlayerTeam(enemy.getUniqueId());
                        if (myTeam != null && enemyTeam != null && myTeam != enemyTeam) {
                            p.addPotionEffect(new org.bukkit.potion.PotionEffect(
                                PotionEffectType.SPEED, 40, speedAmp, true, false, false));
                            break;
                        }
                    }
                }
            }
        }
    }

    private void spawnAbyssalPhantom(Player summoner, PlayerData data) {
        GameTeam summonerTeam = plugin.getTeamManager().getPlayerTeam(summoner.getUniqueId());
        int phantomCount = Math.max((int) Math.round(data.abyssal), 1);

        Location baseLoc = summoner.getLocation().add(0, 3, 0);
        boolean ru = "ru".equalsIgnoreCase(Messages.getLanguageCode());
        summoner.sendTitle("", ChatColor.DARK_PURPLE + (ru
                ? (phantomCount > 1 ? "Призвано фантомов: " + phantomCount + "!" : "Фантом призван!")
                : (phantomCount > 1 ? "Phantoms summoned: " + phantomCount + "!" : "Phantom summoned!")), 10, 40, 10);
        summoner.getWorld().playSound(baseLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.RECORDS, 0.7f, 0.5f);

        for (int i = 0; i < phantomCount; i++) {
            double angle = phantomCount > 1 ? (2 * Math.PI * i / phantomCount) : 0;
            Location spawnLoc = baseLoc.clone().add(Math.cos(angle) * 1.5, 0, Math.sin(angle) * 1.5);

            Phantom phantom = summoner.getWorld().spawn(spawnLoc, Phantom.class, p -> {
                var attr = p.getAttribute(Attribute.GENERIC_MAX_HEALTH);
                if (attr != null) attr.setBaseValue(10);
                p.setHealth(10);
                var dmgAttr = p.getAttribute(Attribute.GENERIC_ATTACK_DAMAGE);
                if (dmgAttr != null) dmgAttr.setBaseValue(12.0);
                p.getPersistentDataContainer().set(RoundsKeys.SUMMONED_PHANTOM,
                    org.bukkit.persistence.PersistentDataType.STRING, summoner.getUniqueId().toString());
            });

            BukkitRunnable phantomTask = new BukkitRunnable() {
                int ticks = 0;
                boolean hasDamaged = false;
                int deathCountdown = -1;
                LivingEntity target = null;

                @Override
                public void run() {
                    if (!phantom.isValid() || phantom.isDead() || ticks >= 400) {
                        if (phantom.isValid()) phantom.remove();
                        phantomTaskIds.remove(getTaskId());
                        cancel();
                        return;
                    }

                    if (deathCountdown >= 0) {
                        deathCountdown++;
                        if (deathCountdown >= 100) {
                            if (phantom.isValid()) phantom.remove();
                            phantomTaskIds.remove(getTaskId());
                            cancel();
                            return;
                        }
                    }

                    boolean targetInvalid = target == null || !target.isValid() || target.isDead()
                            || (target instanceof Player tp && (!tp.isOnline() || tp.getGameMode() == GameMode.SPECTATOR))
                            || deadPlayers.contains(target.getUniqueId());
                    // Цель ищем раз в 10 тиков или когда кэш стал невалиден — не каждый тик.
                    if (targetInvalid || ticks % 10 == 0) {
                        target = findNearestEnemyForPhantom(phantom, summoner, summonerTeam);
                    }

                    if (target != null) {
                        phantom.setTarget(target);
                        Vector direction = target.getLocation().add(0, 1, 0).toVector()
                            .subtract(phantom.getLocation().toVector());
                        if (direction.length() > 0) {
                            phantom.setVelocity(direction.normalize().multiply(0.4));
                        }
                        double dist = phantom.getLocation().distance(target.getLocation());
                        if (dist < 3.0 && ticks % 20 == 0) {
                            com.rounds.stats.MatchStatsManager.recordLastDamager(target.getUniqueId(), summoner.getUniqueId());
                            target.damage(12.0, phantom);
                            RoundsEntities.applyHitRedEffects(target, phantom.getLocation(), target.getLocation());
                            if (!hasDamaged) {
                                hasDamaged = true;
                                deathCountdown = 0;
                            }
                        }
                    } else {
                        phantom.setTarget(null);
                    }

                    ticks++;
                }
            };
            phantomTask.runTaskTimer(plugin, 0L, 1L);
            phantomTaskIds.add(phantomTask.getTaskId());
        }
    }

    public void removeAllPhantoms() {
        for (int id : phantomTaskIds) {
            Bukkit.getScheduler().cancelTask(id);
        }
        phantomTaskIds.clear();
        for (World world : Bukkit.getWorlds()) {
            for (Phantom phantom : world.getEntitiesByClass(Phantom.class)) {
                if (phantom.getPersistentDataContainer().has(RoundsKeys.SUMMONED_PHANTOM,
                        org.bukkit.persistence.PersistentDataType.STRING)
                        || phantom.getPersistentDataContainer().has(RoundsKeys.SUMMONED_PHANTOM,
                        org.bukkit.persistence.PersistentDataType.BYTE)) {
                    phantom.remove();
                }
            }
        }
    }

    private static final double PHANTOM_TARGET_RADIUS = 100.0;

    private LivingEntity findNearestEnemyForPhantom(Phantom phantom, Player summoner, GameTeam summonerTeam) {
        double closest = Double.MAX_VALUE;
        LivingEntity nearest = null;
        for (Entity entity : phantom.getNearbyEntities(PHANTOM_TARGET_RADIUS, PHANTOM_TARGET_RADIUS, PHANTOM_TARGET_RADIUS)) {
            if (!(entity instanceof Player p)) continue;
            if (p.getUniqueId().equals(summoner.getUniqueId())) continue;
            if (p.getGameMode() == GameMode.SPECTATOR) continue;
            if (!p.isOnline() || !p.isValid() || p.getHealth() <= 0) continue;
            if (deadPlayers.contains(p.getUniqueId()) || pendingCardJoiners.contains(p.getUniqueId())) continue;
            if (!isParticipant(p.getUniqueId())) continue;
            GameTeam targetTeam = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (summonerTeam != null && targetTeam != null && summonerTeam == targetTeam) continue;
            double dist = p.getLocation().distanceSquared(phantom.getLocation());
            if (dist < closest) {
                closest = dist;
                nearest = p;
            }
        }
        return nearest;
    }

    private void startGameTick() {
        if (tickTaskId != -1) Bukkit.getScheduler().cancelTask(tickTaskId);
        tickTaskId = Bukkit.getScheduler().scheduleSyncRepeatingTask(plugin, () -> {
            if (state == GameState.WAITING || state == GameState.GAME_END) return;
            // Авто-финиш: кто-то в сети, но продолжать не может меньше двух участников
            // (например, после ничьей вышли оба, а затем зашёл только один игрок).
            if (!plugin.getServer().getOnlinePlayers().isEmpty() && countContinuablePlayers() < 2) {
                autoStopInsufficientPlayers();
                return;
            }
            if (state == GameState.PLAYING) gameTick();
            else if (state == GameState.CARDS) cardTick();
        }, 0L, 1L);
    }

    /**
     * Сколько игроков в сети могут продолжать игру: состоят в команде,
     * выбирают карты или ожидают выбора карт после переподключения.
     */
    private int countContinuablePlayers() {
        var cm = plugin.getCardManager();
        int count = 0;
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (plugin.getTeamManager().getPlayerTeam(p.getUniqueId()) != null
                    || cm.isPendingPick(p.getUniqueId())
                    || pendingCardJoiners.contains(p.getUniqueId())) {
                count++;
            }
        }
        return count;
    }

    private void autoStopInsufficientPlayers() {
        if (com.rounds.stats.MatchStatsManager.hasActiveMatchData()) {
            for (Player p : plugin.getServer().getOnlinePlayers()) {
            com.rounds.stats.MatchStatsManager.registerParticipant(p.getUniqueId(), p.getName());
        }
        com.rounds.stats.MatchStatsManager.onGameEnd(plugin.getPlayerDataManager());
        }
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (plugin.getTeamManager().getPlayerTeam(p.getUniqueId()) != null) {
                p.sendTitle(Messages.get("title.game-won"), "", 10, 100, 20);
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.RECORDS, 0.7f, 1.0f);
            }
        }
        broadcastBox(Messages.get("game.auto-stop-single"), null, null);
        stopGame();
        plugin.getTeamManager().clearAll();
        getStateManager().clear();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            plugin.getPlayerDataManager().resetPlayerToLobby(p);
        }
    }

    private void gameTick() {
        musicTick++;
        GunItem.tickShields();
        if (autoDeathEnabled) checkAutoDeath();
        if (musicTick % 5 == 0) {
            updateSpectatorGlow();
            tickInvisibleShields();
        }
        if (musicTick % 10 == 0) {
            checkRoundEnd();
            updateAllPlayerNametags();
            tickWrongMapCheck();
            tickHighlightGlowExpires();
        }
        if (musicTick % 20 == 0) {
            applyPeriodicEffects();
            tickAfk();
        }
        if (musicTick % 40 == 0) {
            sendSpectatorActionbar();
        }
    }

    /**
     * The vanilla invisibility effect still renders the held shield, so an invisible player
     * (Chameleon) is betrayed by a floating shield. Send an empty off-hand slot to every
     * viewer while the effect is active and restore the real shield once it fades.
     */
    /**
     * AFK monitoring starts only when the card-selection phase is fully over
     * (startRound), never while players are still choosing or skipping cards.
     */
    private void startAfkMonitoring() {
        afkLastActivity.clear();
        afkWarningSeconds.clear();
        afkActive = true;
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (isAfkCandidate(p)) {
                afkLastActivity.put(p.getUniqueId(), now);
            }
        }
    }

    private void stopAfkMonitoring() {
        afkActive = false;
        afkLastActivity.clear();
        afkWarningSeconds.clear();
    }

    private boolean isAfkCandidate(Player p) {
        if (p == null || !p.isOnline() || !p.isValid() || p.isDead()) return false;
        if (p.getGameMode() == GameMode.SPECTATOR || p.getGameMode() == GameMode.CREATIVE) return false;
        UUID uuid = p.getUniqueId();
        return state == GameState.PLAYING
                && plugin.getTeamManager().getPlayerTeam(uuid) != null
                && !deadPlayers.contains(uuid)
                && !pendingCardJoiners.contains(uuid);
    }

    private void tickAfk() {
        if (!afkActive || state != GameState.PLAYING) return;
        long now = System.currentTimeMillis();
        for (Player p : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            UUID uuid = p.getUniqueId();
            if (!afkLastActivity.containsKey(uuid)) continue;
            if (!isAfkCandidate(p)) {
                afkLastActivity.remove(uuid);
                afkWarningSeconds.remove(uuid);
                continue;
            }

            int warning = afkWarningSeconds.getOrDefault(uuid, 0);
            if (warning <= 0) {
                Long last = afkLastActivity.get(uuid);
                if (last != null && now - last >= 60_000L) {
                    afkWarningSeconds.put(uuid, 6);
                    plugin.getTelemetry().onAfkWarning(p, 6);
                    p.sendTitle(Messages.get("afk.title"), Messages.get("afk.subtitle"), 5, 70, 10);
                }
                continue;
            }

            int next = warning - 1;
            if (next <= 0) {
                afkLastActivity.remove(uuid);
                afkWarningSeconds.remove(uuid);
                plugin.getTelemetry().onAfkKick(p);
                p.playSound(p.getLocation(), Sound.BLOCK_ANVIL_LAND, SoundCategory.PLAYERS, 1.0f, 0.8f);
                p.kickPlayer(Messages.get("afk.kick"));
            } else {
                afkWarningSeconds.put(uuid, next);
                String key = next == 1 ? "afk.countdown-one" : "afk.countdown";
                p.sendMessage(Messages.get(key, next));
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.PLAYERS, 0.8f, 1.2f);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAfkMove(PlayerMoveEvent event) {
        if (!afkActive) return;
        Player p = event.getPlayer();
        UUID uuid = p.getUniqueId();
        if (!afkLastActivity.containsKey(uuid)) return;
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) return;
        boolean changed = from.getWorld() != to.getWorld()
                || from.getX() != to.getX()
                || from.getY() != to.getY()
                || from.getZ() != to.getZ()
                || from.getYaw() != to.getYaw()
                || from.getPitch() != to.getPitch();
        if (changed) {
            afkLastActivity.put(uuid, System.currentTimeMillis());
            afkWarningSeconds.remove(uuid);
        }
    }

    private void tickInvisibleShields() {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            UUID id = p.getUniqueId();
            if (p.hasPotionEffect(PotionEffectType.INVISIBILITY)) {
                hiddenInvisibleShields.add(id);
                sendOffHand(p, new ItemStack(Material.AIR));
            } else if (hiddenInvisibleShields.remove(id)) {
                sendOffHand(p, p.getInventory().getItemInOffHand());
            }
        }
    }

    private void sendOffHand(Player owner, ItemStack offHand) {
        for (Player viewer : owner.getWorld().getPlayers()) {
            if (viewer.equals(owner)) continue;
            viewer.sendEquipmentChange(owner, EquipmentSlot.OFF_HAND, offHand);
        }
    }

    private void restoreInvisibleShields() {
        if (hiddenInvisibleShields.isEmpty()) return;
        for (UUID id : new ArrayList<>(hiddenInvisibleShields)) {
            Player p = Bukkit.getPlayer(id);
            if (p != null && p.isOnline()) {
                sendOffHand(p, p.getInventory().getItemInOffHand());
            }
        }
        hiddenInvisibleShields.clear();
    }

    private void tickHighlightGlowExpires() {
        if (highlightGlowUntil.isEmpty()) return;
        Iterator<Map.Entry<UUID, Long>> it = highlightGlowUntil.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Long> entry = it.next();
            if (musicTick >= entry.getValue()) {
                Player p = Bukkit.getPlayer(entry.getKey());
                if (p != null && p.isOnline()) {
                    p.removePotionEffect(PotionEffectType.GLOWING);
                }
                it.remove();
            }
        }
    }

    private void checkAutoDeath() {
        if (!autoDeathEnabled || (plugin != null && !plugin.getRoundsConfig().isAutoDeathEnabled())) {
            hideAutoDeathBossBar();
            return;
        }
        long now = System.currentTimeMillis();
        long intervalMs = (plugin != null) ? plugin.getRoundsConfig().getAutoDeathIntervalSeconds() * 1000L : AUTO_DEATH_INTERVAL_MS;
        int guard = 0;
        while (now >= autoDeathNextEvent && guard++ < 10) {
            if (autoDeathNextIsKill) {
                killRandomPlayer();
                autoDeathNextIsKill = false;
            } else {
                Bukkit.broadcastMessage(ChatColor.DARK_RED + Messages.get("game.auto-death-warning"));
                for (Player p : Bukkit.getOnlinePlayers()) {
                    p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.RECORDS, 0.7f, 1.0f);
                }
                autoDeathNextIsKill = true;
            }
            autoDeathInitialPhase = false;
            autoDeathPhaseDurationMs = intervalMs;
            autoDeathNextEvent += intervalMs;
            if (autoDeathBossBar != null) {
                autoDeathBossBar.setColor(BarColor.RED);
                autoDeathBossBar.setTitle(Messages.get("game.bossbar-auto-death"));
                autoDeathBossBar.setProgress(1.0);
            }
        }
        if (now - autoDeathNextEvent > intervalMs * 10) autoDeathNextEvent = now;
        updateMatchBossBar(now);
    }

    public void updateMatchBossBar(long now) {
        if (!isGameActive() || state == GameState.WAITING || state == GameState.GAME_END) {
            hideAutoDeathBossBar();
            return;
        }

        String title;
        BarColor color;
        double progress;

        if (state == GameState.CARDS) {
            long remainingMs = Math.max(0, (cardDraftStartTime + cardDraftDurationMs) - now);
            int remainingSec = (int) Math.ceil(remainingMs / 1000.0);
            progress = Math.max(0.0, Math.min(1.0, (double) remainingMs / cardDraftDurationMs));

            long yellowThresholdMs = cardDraftDurationMs / 2;
            long redThresholdMs = Math.min(5000L, yellowThresholdMs);

            ChatColor timerColor;
            if (remainingMs <= redThresholdMs) {
                color = BarColor.RED;
                timerColor = ChatColor.RED;
            } else if (remainingMs <= yellowThresholdMs) {
                color = BarColor.YELLOW;
                timerColor = ChatColor.YELLOW;
            } else {
                color = BarColor.GREEN;
                timerColor = ChatColor.GREEN;
            }
            title = timerColor + Messages.get("game.bossbar-cards") + " (" + remainingSec + "s)";
        } else if (state == GameState.ROUND_END) {
            title = Messages.get("game.bossbar-round-end");
            color = BarColor.YELLOW;
            progress = 1.0;
        } else {
            // PLAYING
            title = autoDeathInitialPhase
                    ? Messages.get("game.round-start", currentRound)
                    : Messages.get("game.bossbar-auto-death");
            color = autoDeathInitialPhase ? BarColor.YELLOW : BarColor.RED;
            double remainingMs = Math.max(0, autoDeathNextEvent - now);
            double durationMs = Math.max(1000L, autoDeathPhaseDurationMs);
            progress = Math.max(0.0, Math.min(1.0, remainingMs / durationMs));
        }

        if (autoDeathBossBar == null) {
            autoDeathBossBar = Bukkit.createBossBar(title, color, BarStyle.SOLID);
        } else {
            if (!title.equals(autoDeathBossBar.getTitle())) {
                autoDeathBossBar.setTitle(title);
            }
            if (color != autoDeathBossBar.getColor()) {
                autoDeathBossBar.setColor(color);
            }
        }

        double curProg = autoDeathBossBar.getProgress();
        if ((progress <= 0.0 && curProg > 0.0)
                || (progress >= 1.0 && curProg < 1.0)
                || Math.abs(progress - curProg) > 0.005) {
            autoDeathBossBar.setProgress(progress);
        }
        autoDeathBossBar.setVisible(true);

        for (Player p : Bukkit.getOnlinePlayers()) {
            if (plugin.getBotManager() != null && plugin.getBotManager().isBot(p)) continue;
            if (!autoDeathBossBar.getPlayers().contains(p)) {
                autoDeathBossBar.addPlayer(p);
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (isGameActive()) {
                        com.rounds.hud.HudEngineCustomRealisation.setHudVisible(p, true);
                    }
                }, 1L);
            }
        }
        for (Player p : autoDeathBossBar.getPlayers()) {
            if (!p.isOnline()) {
                autoDeathBossBar.removePlayer(p);
            }
        }
    }

    public void hideAutoDeathBossBar() {
        if (autoDeathBossBar != null) {
            autoDeathBossBar.setVisible(false);
            autoDeathBossBar.removeAll();
        }
    }

    public boolean isPendingAutoDeath(UUID uuid) {
        return uuid != null && pendingAutoDeaths.contains(uuid);
    }

    private void killRandomPlayer() {
        List<Player> alive = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            UUID uuid = p.getUniqueId();
            if (plugin.getTeamManager().getPlayerTeam(uuid) == null) continue;
            if (p.getGameMode() == GameMode.SPECTATOR) continue;
            if (deadPlayers.contains(uuid) || pendingCardJoiners.contains(uuid)) continue;
            if (!p.isValid() || p.isDead() || p.getHealth() <= 0) continue;
            alive.add(p);
        }
        if (alive.size() <= 1) return;
        Player victim = alive.get(RANDOM.nextInt(alive.size()));

        // Mark as auto-death BEFORE dealing damage so kill attribution and listeners know.
        // The reaper's kill cannot be prevented: no card may revive or protect the victim.
        pendingAutoDeaths.add(victim.getUniqueId());
        victim.setInvulnerable(false);
        victim.setNoDamageTicks(0);
        victim.damage(1_000_000.0);
        if (!victim.isDead()) {
            victim.setHealth(0.0);
        }

        Bukkit.broadcastMessage(ChatColor.DARK_RED + Messages.get("game.auto-death-killed", victim.getName()));
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.playSound(p.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.RECORDS, 0.7f, 1.0f);
        }
    }

    /**
     * Who gets credited for an auto-death kill. The reaper is the game itself, so the kill
     * is always credited to a RANDOM surviving enemy-team participant, independent of
     * who hit the victim last (deliberate design choice, see user requirement).
     */
    private Player findAutoDeathExecutioner(Player victim) {
        GameTeam victimTeam = plugin.getTeamManager().getPlayerTeam(victim.getUniqueId());
        List<Player> enemies = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.equals(victim) || p.isDead() || !p.isValid()) continue;
            if (p.getGameMode() == GameMode.SPECTATOR) continue;
            if (deadPlayers.contains(p.getUniqueId()) || pendingCardJoiners.contains(p.getUniqueId())) continue;
            GameTeam pt = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (pt == null) continue;
            if (victimTeam != null && pt == victimTeam) continue;
            enemies.add(p);
        }
        return enemies.isEmpty() ? null : enemies.get(RANDOM.nextInt(enemies.size()));
    }

    private void cardTick() {
        musicTick++;
        updateMatchBossBar(System.currentTimeMillis());
        if (wheelEnabled && musicTick % 120 == 0) {
            plugin.getCardGUI().rotateAllCards();
        }

        // Anti-fall and flight enforcement for Spectators during card selection
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (p.getGameMode() == GameMode.SPECTATOR) {
                if (!p.getAllowFlight()) p.setAllowFlight(true);
                if (!p.isFlying()) p.setFlying(true);

                GameTeam t = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
                if (t == null) continue;
                Location safe = teamSpawns.get(t);
                if (safe != null && safe.getWorld() != null && safe.getWorld().equals(p.getWorld())) {
                    if (p.getLocation().getY() < safe.getY() - 1.5) {
                        p.teleport(safe.clone().add(0, 1.2, 0));
                        p.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
                    }
                }
            }
        }

        if (musicTick % 40 == 0) {
            sendSpectatorActionbar();
            for (Player p : plugin.getServer().getOnlinePlayers()) {
                if (!plugin.getCardManager().isPendingPick(p.getUniqueId())) {
                    sendEnemyPickingCardsTitle(p, 60);
                }
            }
        }
    }

    private void sendSpectatorActionbar() {
        String msg = Messages.get("game.spectator-hint");
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (plugin.getTeamManager().getPlayerTeam(p.getUniqueId()) == null
                    && !deadPlayers.contains(p.getUniqueId())) {
                p.sendActionBar(ChatColor.GREEN + msg);
            }
        }
    }

    public void sendEnemyPickingCardsTitle(Player p, int stay) {
        String full = Messages.get("game.enemy-picking-cards");
        String[] parts = full.split("\n", 2);
        p.sendTitle(ChatColor.YELLOW + parts[0], parts.length > 1 ? ChatColor.YELLOW + parts[1] : "", 10, stay, 20);
    }

    public void onAllCardsPicked() {
        if (state != GameState.CARDS) return;
        startRound();
    }

    private void startRound() {
        currentRound++;
        state = GameState.PLAYING;
        plugin.getTelemetry().startRound(currentRound);
        com.rounds.hud.HudEngineCustomRealisation.refresh();
        deadPlayers.clear();
        pendingCardJoiners.clear();
        returningJoiners.clear();
        saveState();

        // /rdebug debug start <round>: the auth-check must live here, NOT in startGame().
        // startGame() runs once per game (round counter reset to 0 there), every new round
        // begins via startRound(), so a planned session can only trigger from here.
        try {
            int cur = (int) getCurrentRound();
            if (!com.rounds.debug.DebugSession.active && !com.rounds.debug.DebugSession.triggered
                    && com.rounds.debug.DebugSession.startAt != -1 && com.rounds.debug.DebugSession.startAt <= cur) {
                com.rounds.debug.DebugSession.triggered = true;
                com.rounds.debug.DebugSession.active = true;
                com.rounds.debug.DebugLog.initSession();
                com.rounds.debug.DebugLog.log("DEBUG", "AUTO-START triggered at round start of R#" + cur);
            }
            if (com.rounds.debug.DebugSession.active) {
                com.rounds.debug.DebugLog.log("GAME", "ROUND-START round=" + cur);
            }
        } catch (Throwable ignored) {}

        // Fire RoundsRoundStartEvent
        com.rounds.api.event.RoundsRoundStartEvent startEvent =
            new com.rounds.api.event.RoundsRoundStartEvent(currentRound, Bukkit.getOnlinePlayers());
        Bukkit.getPluginManager().callEvent(startEvent);

        // Call onRoundStart for custom cards
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerData pData = plugin.getPlayerDataManager().getData(p);
            if (pData != null && !pData.getOwnedCards().isEmpty() && plugin.getCustomDataManager() != null) {
                var container = plugin.getCustomDataManager().getOrCreate(p.getUniqueId());
                var context = new com.rounds.api.impl.CardContextImpl(plugin, p, container);
                for (int cid : pData.getOwnedCards()) {
                    com.rounds.cards.Card c = plugin.getCardManager().getRegistry().getCard(cid);
                    if (c instanceof com.rounds.api.impl.CustomCardAdapter cca) {
                        try { cca.getCustomCard().onRoundStart(context); } catch (Throwable ignored) {}
                    }
                }
            }
        }
        GunItem.resetRoundState();
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerDataManager.GunCooldowns.recordShot(p.getUniqueId());
        }
        com.rounds.listener.LegendaryEffects.clearRoundState();
        chameleonStillTicks.clear();
        if (plugin.getRoundMusicManager() != null) {
            plugin.getRoundMusicManager().onRoundStart();
        }
        long roundTimeMs = (plugin != null) ? plugin.getRoundsConfig().getRoundTimeSeconds() * 1000L : 180_000L;
        autoDeathPhaseDurationMs = Math.max(1000L, roundTimeMs);
        autoDeathNextEvent = System.currentTimeMillis() + autoDeathPhaseDurationMs;
        autoDeathNextIsKill = false;
        autoDeathInitialPhase = true;
        if (autoDeathBossBar != null) {
            autoDeathBossBar.setColor(BarColor.YELLOW);
            autoDeathBossBar.setTitle(Messages.get("game.round-start", currentRound));
            autoDeathBossBar.setProgress(1.0);
        }

        String roundMsg = ChatColor.YELLOW + Messages.get("game.round-start", currentRound);
        boolean bossBarOn = plugin != null && plugin.getRoundsConfig().isAutoDeathBossBarEnabled();
        if (bossBarOn) {
            Bukkit.getConsoleSender().sendMessage(roundMsg);
        } else {
            plugin.getServer().broadcastMessage(roundMsg);
        }
        try {
            if (com.rounds.debug.DebugSession.active) {
                com.rounds.debug.DebugLog.log("GAME", "ROUND " + currentRound + ": " + ChatColor.stripColor(roundMsg));
            }
            if (!pendingZoneDebugLines.isEmpty()) {
                com.rounds.debug.DebugLog.raw("==================================================");
                for (String line : pendingZoneDebugLines) {
                    com.rounds.debug.DebugLog.log("MAP", line);
                }
                com.rounds.debug.DebugLog.raw("==================================================");
                pendingZoneDebugLines = Collections.emptyList();
            }
        } catch (Throwable ignored) {}

        if (plugin.getBotManager() != null) {
            plugin.getBotManager().randomizeBotLevels();
        }

        Map<GameTeam, Integer> roundTeamMemberCount = new HashMap<>();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (team != null) {
                ensureTeamSpawn(team);
                Location baseSpawn = teamSpawns.get(team);
                if (baseSpawn == null && currentZoneCenter != null) {
                    baseSpawn = currentZoneCenter.clone().add(0.5, 1.0, 0.5);
                }
                if (baseSpawn == null) {
                    baseSpawn = getGroundLocation(p.getLocation());
                }
                int memberIdx = roundTeamMemberCount.getOrDefault(team, 0);
                roundTeamMemberCount.put(team, memberIdx + 1);
                Location spawn = getTeammateSpawnLocation(baseSpawn, memberIdx);
                Location curLoc = p.getLocation();
                spawn.setYaw(curLoc.getYaw());
                spawn.setPitch(curLoc.getPitch());
                p.teleport(spawn);
                com.rounds.bot.FakeBot bot = (plugin.getBotManager() != null) ? plugin.getBotManager().getBot(p.getName()) : null;
                if (bot != null) {
                    bot.resetPhysics();
                    bot.setRotation(curLoc.getYaw(), curLoc.getPitch());
                }
                p.setAllowFlight(false);
                p.setFlying(false);
                boolean isBot = (plugin.getBotManager() != null && plugin.getBotManager().getBot(p.getName()) != null);
                if (isBot) {
                    if (!GunItem.isGun(p.getInventory().getItem(0))) {
                        giveGun(p);
                    }
                } else {
                    giveGun(p);
                }
                PlayerData roundData = plugin.getPlayerDataManager().getData(p);
                if (roundData != null) {
                    roundData.maxAmmo = Math.max(roundData.maxAmmo, 1);
                    roundData.ammo = roundData.maxAmmo;
                    applySnowballSpeed(p, roundData);
                }
                clearCardEffects(p);
                applyPlayerHP(p);
                applyRoundEffects(p);
                applyTeamColor(p, false);
                p.setGameMode(GameMode.ADVENTURE);
                p.setFoodLevel(20);
                p.setSaturation(5.0f);
                p.setExhaustion(0f);
                p.setInvulnerable(false);
                p.setNoDamageTicks(0);
            } else {
                p.setPlayerListName(p.getName());
                p.setGameMode(GameMode.SPECTATOR);
                p.setAllowFlight(true);
                p.setFlying(true);
                p.setInvulnerable(true);
                if (currentZoneCenter != null && currentZoneCenter.getWorld() != null) {
                    if (p.getWorld() == null || !p.getWorld().equals(currentZoneCenter.getWorld())
                            || p.getLocation().distanceSquared(currentZoneCenter) > 80.0 * 80.0) {
                        p.teleport(currentZoneCenter.clone().add(0, 3.0, 0));
                    }
                }
                if (plugin.getRoundMusicManager() != null && plugin.getRoundMusicManager().isPlaying()) {
                    plugin.getRoundMusicManager().playTrackForPlayer(p, plugin.getRoundMusicManager().getCurrentTrack());
                }
                UUID pUuid = p.getUniqueId();
                scheduleDelayed(() -> {
                    Player target = Bukkit.getPlayer(pUuid);
                    if (target != null && target.isOnline() && isGameStarted()
                            && plugin.getTeamManager().getPlayerTeam(pUuid) == null) {
                        sendJoinPrompt(target);
                    }
                }, 200L);
            }
        }
        applyNightVisionToAll();
        clearAllSpectatorGlow();
        updateSpectatorGlow();
        musicTick = 0;
        showNameTagsInGame();
        updateScoreboard();
        if (plugin.getBotManager() != null) {
            plugin.getBotManager().onRoundStart();
        }
        startAfkMonitoring();
    }

    public Location getTeammateSpawnLocation(Location baseSpawn, int memberIndex) {
        if (baseSpawn == null || memberIndex <= 0) return baseSpawn != null ? baseSpawn.clone() : null;
        World world = baseSpawn.getWorld();
        if (world == null) return baseSpawn.clone();

        // Distribute teammates in rings around the team spawn point:
        // Ring 1 (indices 1-6): 6 slots at 1.4m radius
        // Ring 2 (indices 7-18): 12 slots at 2.6m radius
        double radius;
        double angle;
        if (memberIndex <= 6) {
            radius = 1.4;
            angle = (memberIndex - 1) * (2.0 * Math.PI / 6.0);
        } else {
            radius = 2.6;
            angle = (memberIndex - 7) * (2.0 * Math.PI / 12.0);
        }

        double ox = Math.cos(angle) * radius;
        double oz = Math.sin(angle) * radius;

        Location candidate = baseSpawn.clone().add(ox, 0, oz);
        if (currentZoneCenter != null) {
            SpawnManager.faceLocation(candidate, currentZoneCenter);
        }
        Block feet = candidate.getBlock();
        Block head = candidate.clone().add(0, 1, 0).getBlock();
        Block floor = candidate.clone().subtract(0, 1, 0).getBlock();

        if (!feet.getType().isSolid() && !head.getType().isSolid() && floor.getType().isSolid()) {
            return candidate;
        }

        // Try Y+1 if on a step
        Block floorUp = feet;
        Block feetUp = head;
        Block headUp = candidate.clone().add(0, 2, 0).getBlock();
        if (floorUp.getType().isSolid() && !feetUp.getType().isSolid() && !headUp.getType().isSolid()) {
            return candidate.add(0, 1, 0);
        }

        // Try Y-1 if on a slope
        Block floorDown = candidate.clone().subtract(0, 2, 0).getBlock();
        if (floorDown.getType().isSolid() && !floor.getType().isSolid() && !feet.getType().isSolid()) {
            return candidate.subtract(0, 1, 0);
        }

        return baseSpawn.clone();
    }

    private void pickRandomZoneAndAssignSpawns() {
        BlockStorage bs = plugin.getBlockListener().getBlockStorage();
        List<BlockStorage.MapBlock> zones = bs.getMapBlocks();
        Set<GameTeam> teams = getAvailableTeams();
        teamSpawns.clear();

        if (!zones.isEmpty()) {
            int chosen = RANDOM.nextInt(zones.size());
            BlockStorage.MapBlock chosenZone = zones.get(chosen);
            currentZoneCenter = chosenZone.center.clone();

            BlockStorage.ZoneResolution resolution = bs.resolveZoneBounds(chosenZone);
            currentZoneBounds = resolution.bounds;
            // The debug block is logged at the beginning of the round it belongs to, not during
            // the previous round/startGame phase (when currentRound has not been incremented yet).
            pendingZoneDebugLines = resolution.debugLines;
            if (resolution.warningKey != null) {
                warnMapBorderConfig(resolution.warningKey, resolution.warningNumber, chosenZone.size);
            }

            List<Location> spawns = bs.getSpawnBlocksInZone(currentZoneBounds);
            if (!spawns.isEmpty()) {
                teamSpawns.putAll(SpawnManager.assignSpawns(teams, spawns, currentZoneCenter));
            }
            // Stay on the chosen map even if it has no spawn blocks: ensureTeamSpawn will
            // place missing teams at the map center instead of silently moving the game
            // to the lobby.
            return;
        }

        // Fallback when no map zones/spawns are configured
        Location base = bs.getLobbyBlock();
        if (base == null && !plugin.getServer().getOnlinePlayers().isEmpty()) {
            base = plugin.getServer().getOnlinePlayers().iterator().next().getLocation();
        }
        if (base != null) {
            Location ground = getGroundLocation(base);
            currentZoneCenter = ground.clone();
            currentZoneBounds = BlockStorage.around(ground, BlockStorage.DEFAULT_MAP_SIZE);
            Location red = ground.clone().add(-2.0, 0, 0);
            Location blue = ground.clone().add(2.0, 0, 0);
            SpawnManager.faceLocation(red, currentZoneCenter);
            SpawnManager.faceLocation(blue, currentZoneCenter);
            teamSpawns.put(GameTeam.RED, red);
            teamSpawns.put(GameTeam.BLUE, blue);
        }
    }

    /**
     * Warns admins (and the console) that the border blocks could not be applied and the map
     * fell back to its default square. Includes the explicit "ignore if everything works" note.
     */
    private void warnMapBorderConfig(String reasonKey, int number, int fallbackSize) {
        String reason = Messages.get(reasonKey, number);
        String message = Messages.get("block.map-border-warning", reason, fallbackSize);
        plugin.getLogger().warning(ChatColor.stripColor(message));
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            if (online.hasPermission("rounds.admin") || online.isOp()) {
                online.sendMessage(ChatColor.YELLOW + message);
            }
        }
    }

    public void checkRoundEnd() {
        if (state != GameState.PLAYING) return;
        Set<GameTeam> aliveTeams = new HashSet<>();
        int totalAlive = 0;
        for (GameTeam team : GameTeam.values()) {
            int alive = 0;
            for (UUID uuid : plugin.getTeamManager().getTeamPlayers(team)) {
                if (isPendingCardJoiner(uuid)) continue;
                Player p = Bukkit.getPlayer(uuid);
                if (p != null && p.isOnline() && p.isValid()
                        && (p.getGameMode() != GameMode.SPECTATOR || plugin.getCardManager().isPendingPick(uuid))
                        && p.getHealth() > 0
                        && !p.isDead()
                        && !deadPlayers.contains(uuid)) {
                    alive++;
                }
            }
            if (alive > 0) {
                aliveTeams.add(team);
            }
            totalAlive += alive;
        }

        if (totalAlive == 0) {
            drawRound();
            return;
        }

        if (aliveTeams.size() == 1) {
            Set<UUID> participants = new HashSet<>();
            for (UUID uuid : plugin.getPlayerDataManager().getActivePlayers()) {
                if (!isPendingCardJoiner(uuid)) participants.add(uuid);
            }
            for (GameTeam team : GameTeam.values()) {
                for (UUID uuid : plugin.getTeamManager().getTeamPlayers(team)) {
                    if (!isPendingCardJoiner(uuid)) participants.add(uuid);
                }
            }
            if (participants.size() > 1) {
                GameTeam winner = aliveTeams.iterator().next();
                endRound(winner);
            }
        }
    }

    /**
     * Мгновенная очистка боевого состояния: пули, кольца/облака, фантомы,
     * таймеры (пилы, перезарядка, hpBoost), зелья-эффекты.
     * Вызывается при конце раунда, конце игры и /rdebug stop.
     */
    public void cleanupRoundCombatState() {
        stopAfkMonitoring();
        cancelAllWrongMapTasks(state == GameState.WAITING || state == GameState.GAME_END ? "game-ended" : "round-ended");
        lastWrongMapCheckTime.clear();
        lastWrongMapResult.clear();
        cancelScheduledTasks();
        removeAllPhantoms();
        RoundsEntities.clearAllState();
        GunItem.resetRoundState();
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerDataManager.GunCooldowns.recordShot(p.getUniqueId());
        }
        com.rounds.listener.LegendaryEffects.clearRoundState();
        highlightGlowUntil.clear();
        if (plugin.getRoundMusicManager() != null) {
            plugin.getRoundMusicManager().stop();
        }
        updateMatchBossBar(System.currentTimeMillis());
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            clearCardEffects(p);
            p.setNoDamageTicks(0);
        }
    }

    private void endRound(GameTeam winner) {
        try {
            int cur = (int) getCurrentRound();
            if (com.rounds.debug.DebugSession.active) {
                com.rounds.debug.DebugLog.log("GAME", "END round=" + cur + " winner=" + (winner == null ? "NONE" : winner.name()));
                com.rounds.debug.DebugLog.flushRoundEnd(cur);
                com.rounds.debug.DebugLog.log("CLEAN", "Beginning cleanup for R#" + cur + " ...");
            }
            if (com.rounds.debug.DebugSession.active && com.rounds.debug.DebugSession.stopAt != -1 && cur >= com.rounds.debug.DebugSession.stopAt) {
                com.rounds.debug.DebugLog.flushFinal("AUTO-STOP at end of R#" + cur);
                com.rounds.debug.DebugSession.clear();
                // will continue cleanup but debug stopped
            }
        } catch (Throwable ignored) {}
        plugin.getTeamManager().addWin(winner);
        plugin.getTelemetry().endRound(winner != null ? winner.name() : "DRAW", null);
        if (plugin.getBotManager() != null && plugin.getBotCardEvaluator() != null) {
            for (com.rounds.bot.FakeBot bot : plugin.getBotManager().getBots()) {
                var stats = com.rounds.stats.MatchStatsManager.getActiveStats(bot.getUniqueId());
                boolean won = winner != null && winner == bot.getAssignedTeam();
                plugin.getBotCardEvaluator().onRoundEnd(bot, won,
                        stats != null ? stats.damageDealt : 0.0,
                        stats != null ? stats.kills : 0);
            }
        }
        com.rounds.hud.HudEngineCustomRealisation.refresh();
        state = GameState.ROUND_END;
        losingTeams.clear();
        saveState();
        cleanupRoundCombatState();
        applyNightVisionToAll();
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        }

        List<Player> winners = new ArrayList<>();
        if (winner != null) {
            for (UUID u : plugin.getTeamManager().getTeamPlayers(winner)) {
                Player wp = Bukkit.getPlayer(u);
                if (wp != null && wp.isOnline()) winners.add(wp);
            }
        }
        Map<String, Integer> teamScores = new HashMap<>();
        for (GameTeam t : GameTeam.values()) {
            teamScores.put(t.name(), plugin.getTeamManager().getWins(t));
        }
        com.rounds.api.event.RoundsRoundEndEvent endEvent =
            new com.rounds.api.event.RoundsRoundEndEvent(currentRound, winner != null ? winner.name() : null, winners, teamScores);
        Bukkit.getPluginManager().callEvent(endEvent);

        for (Player p : Bukkit.getOnlinePlayers()) {
            GameTeam pTeam = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            boolean teamWon = (winner != null && winner == pTeam);
            PlayerData pData = plugin.getPlayerDataManager().getData(p);
            if (pData != null && !pData.getOwnedCards().isEmpty() && plugin.getCustomDataManager() != null) {
                var container = plugin.getCustomDataManager().getOrCreate(p.getUniqueId());
                var context = new com.rounds.api.impl.CardContextImpl(plugin, p, container);
                for (int cid : pData.getOwnedCards()) {
                    com.rounds.cards.Card c = plugin.getCardManager().getRegistry().getCard(cid);
                    if (c instanceof com.rounds.api.impl.CustomCardAdapter cca) {
                        try { cca.getCustomCard().onRoundEnd(context, teamWon); } catch (Throwable ignored) {}
                    }
                }
            }
        }

        for (UUID uuid : plugin.getTeamManager().getTeamPlayers(winner)) {
            Player wp = Bukkit.getPlayer(uuid);
            if (wp == null || !wp.isOnline() || !wp.isValid()) continue;
            PlayerData wd = plugin.getPlayerDataManager().getData(wp);
            if (wd.snowball > 0) {
                wd.snowballWins++;
                applySnowballSpeed(wp, wd);
            }
        }

        for (GameTeam team : GameTeam.values()) {
            if (team != winner && (plugin.getTeamManager().getPlayerCount(team) > 0 || !plugin.getTeamManager().getTeamPlayers(team).isEmpty())) {
                losingTeams.add(team);
            }
        }
        if (losingTeams.isEmpty()) {
            for (UUID uuid : plugin.getPlayerDataManager().getActivePlayers()) {
                GameTeam t = plugin.getTeamManager().getPlayerTeam(uuid);
                if (t != null && t != winner) {
                    losingTeams.add(t);
                }
            }
        }

        for (GameTeam team : GameTeam.values()) {
            if (plugin.getTeamManager().getWins(team) >= roundsToWin) {
                endGame(team);
                return;
            }
        }

        String teamName = Messages.get("team." + winner.name().toLowerCase());
        boolean screenIndicators = (plugin.getRoundsConfig() != null && plugin.getRoundsConfig().isScreenIndicatorsEnabled());
        if (!screenIndicators) {
            broadcastBox(
                ChatColor.WHITE + "\u2502 " + teamName + " " + Messages.get("game.round-won"),
                null,
                getActiveTeamScores()
            );
        }

        for (Player p : plugin.getServer().getOnlinePlayers()) {
            GameTeam pTeam = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (pTeam == winner) {
                p.sendTitle(Messages.get("title.won"), "", 10, 60, 20);
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.RECORDS, 0.7f, 1.0f);
            } else if (losingTeams.contains(pTeam)) {
                p.sendTitle(Messages.get("title.lost"), "", 10, 60, 20);
                p.playSound(p.getLocation(), Sound.BLOCK_ANVIL_LAND, SoundCategory.RECORDS, 0.7f, 1.0f);
            } else {
                String specTitle = Messages.get("title.spectator-won", winner.getColor() + "§l", teamName.toLowerCase());
                if (specTitle.equals("title.spectator-won")) {
                    specTitle = winner.getColor() + "§l" + ("ru".equalsIgnoreCase(Messages.getLanguageCode()) ? "Победили " : "Winner: ") + teamName.toLowerCase();
                }
                p.sendTitle(specTitle, "", 10, 60, 20);
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.RECORDS, 0.7f, 1.0f);
            }
        }

        scheduleDelayed(() -> {
            state = GameState.CARDS;
            plugin.getTelemetry().phase("CARDS");
            cardDraftStartTime = System.currentTimeMillis();
            int limitSec = (plugin != null) ? plugin.getRoundsConfig().getCardChoiceTimeSeconds() : 30;
            if (limitSec < 10) limitSec = 30;
            cardDraftDurationMs = limitSec * 1000L;
            deadPlayers.clear();
            saveState();
            musicTick = 0;
            plugin.getCardManager().clearPendingPicks();
            updateMatchBossBar(cardDraftStartTime);
            pickRandomZoneAndAssignSpawns();
            applyDarkness();
            for (Player p : plugin.getServer().getOnlinePlayers()) {
                GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
                if (team != null) {
                    p.setGameMode(GameMode.ADVENTURE);
                    p.setAllowFlight(false);
                    p.setFlying(false);
                    Location spawn = teamSpawns.get(team);
                    if (spawn != null) {
                        p.teleport(spawn);
                        com.rounds.bot.FakeBot bot = (plugin.getBotManager() != null) ? plugin.getBotManager().getBot(p.getName()) : null;
                        if (bot != null) {
                            bot.resetPhysics();
                            bot.setRotation(spawn.getYaw(), spawn.getPitch());
                        }
                    }
                    p.setFireTicks(0);
                    p.setHealth(p.getMaxHealth());
                    p.setInvulnerable(true);
                    p.setVelocity(new Vector(0, 0, 0));
                    p.setFoodLevel(20);
                    p.setSaturation(5.0f);
                    p.setExhaustion(0f);
                } else {
                    p.setGameMode(GameMode.SPECTATOR);
                    p.setAllowFlight(true);
                    p.setFlying(true);
                    p.setInvulnerable(true);
                    if (currentZoneCenter != null && currentZoneCenter.getWorld() != null) {
                        p.teleport(currentZoneCenter.clone().add(0, 3.0, 0));
                    }
                }
            }
            openCardGUIs();
            showNameTagsInGame();
            updateScoreboard();
        }, 60L);
    }

    private void drawRound() {
        plugin.getTelemetry().endRound("DRAW", null);
        state = GameState.ROUND_END;
        losingTeams.clear();
        saveState();
        cleanupRoundCombatState();
        applyNightVisionToAll();
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        }
        com.rounds.hud.HudEngineCustomRealisation.refresh();
        broadcastBox(
            ChatColor.YELLOW + "\u2502 " + Messages.get("game.draw-title", Messages.get("game.draw")),
            null,
            getActiveTeamScores()
        );

        for (Player p : plugin.getServer().getOnlinePlayers()) {
            p.sendTitle(Messages.get("title.draw"), "", 10, 60, 20);
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.RECORDS, 0.7f, 1.0f);
        }

        scheduleDelayed(() -> {
            state = GameState.CARDS;
            plugin.getTelemetry().phase("CARDS");
            cardDraftStartTime = System.currentTimeMillis();
            int limitSec = (plugin != null) ? plugin.getRoundsConfig().getCardChoiceTimeSeconds() : 30;
            if (limitSec < 10) limitSec = 30;
            cardDraftDurationMs = limitSec * 1000L;
            deadPlayers.clear();
            saveState();
            musicTick = 0;
            plugin.getCardManager().clearPendingPicks();
            updateMatchBossBar(cardDraftStartTime);
            pickRandomZoneAndAssignSpawns();
            applyDarkness();
            for (Player p : plugin.getServer().getOnlinePlayers()) {
                GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
                if (team != null) {
                    p.setGameMode(GameMode.ADVENTURE);
                    p.setAllowFlight(false);
                    p.setFlying(false);
                    Location spawn = teamSpawns.get(team);
                    if (spawn != null) {
                        p.teleport(spawn);
                        com.rounds.bot.FakeBot bot = (plugin.getBotManager() != null) ? plugin.getBotManager().getBot(p.getName()) : null;
                        if (bot != null) {
                            bot.resetPhysics();
                            bot.setRotation(spawn.getYaw(), spawn.getPitch());
                        }
                    }
                    p.setFireTicks(0);
                    p.setHealth(p.getMaxHealth());
                    p.setInvulnerable(true);
                    p.setVelocity(new Vector(0, 0, 0));
                    p.setFoodLevel(20);
                    p.setSaturation(5.0f);
                    p.setExhaustion(0f);
                } else {
                    p.setGameMode(GameMode.SPECTATOR);
                    p.setAllowFlight(true);
                    p.setFlying(true);
                    p.setInvulnerable(true);
                    if (currentZoneCenter != null && currentZoneCenter.getWorld() != null) {
                        p.teleport(currentZoneCenter.clone().add(0, 3.0, 0));
                    }
                }
            }
            openCardGUIs(true);
            showNameTagsInGame();
            updateScoreboard();
        }, 60L);
    }

    private void endGame(GameTeam winner) {
        plugin.getTelemetry().endGame(winner != null ? winner.name() : null, "match-end");
        if (plugin.getBotCardEvaluator() != null) plugin.getBotCardEvaluator().onGameEnd();
        state = GameState.GAME_END;
        saveState();
        stopGameTick();
        hideAutoDeathBossBar();
        com.rounds.hud.HudEngineCustomRealisation.hideAll();
        com.rounds.hud.HudEngineCustomRealisation.refresh();
        cleanupRoundCombatState();
        removeAllPotionEffectsFromAll();

        if (com.rounds.debug.DebugSession.active) {
            com.rounds.debug.DebugLog.log("GAME", "MATCH END winner=" + (winner == null ? "NONE" : winner.name()));
            com.rounds.debug.DebugLog.flushFinal("GAME-END: match concluded");
            com.rounds.debug.DebugSession.clear();
        }

        for (Player p : plugin.getServer().getOnlinePlayers()) {
            com.rounds.stats.MatchStatsManager.registerParticipant(p.getUniqueId(), p.getName());
        }
        com.rounds.stats.MatchStatsManager.onGameEnd(plugin.getPlayerDataManager());

        List<String> finalScores = getActiveTeamScores();

        if (plugin.getBotManager() != null) {
            plugin.getBotManager().despawnAll();
        }

        String teamName = Messages.get("team." + winner.name().toLowerCase());
        broadcastBox(
            ChatColor.WHITE + "\u2502 " + teamName + " " + Messages.get("game.game-won"),
            null,
            finalScores
        );

        scheduleDelayed(() -> {
            sendStatsPromptOnce();
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (isAdmin(p)) {
                    sendAdminPrompt(p);
                }
            }
        }, 60L);

        for (Player p : plugin.getServer().getOnlinePlayers()) {
            GameTeam pTeam = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (pTeam == winner) {
                p.sendTitle(Messages.get("title.game-won"), "", 10, 100, 20);
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.RECORDS, 0.7f, 1.0f);
            } else if (pTeam != null) {
                p.sendTitle(Messages.get("title.game-lost"), "", 10, 100, 20);
                p.playSound(p.getLocation(), Sound.BLOCK_ANVIL_LAND, SoundCategory.RECORDS, 0.7f, 1.0f);
            } else {
                String specTitle = Messages.get("title.spectator-won", winner.getColor() + "§l", teamName.toLowerCase());
                if (specTitle.equals("title.spectator-won")) {
                    specTitle = winner.getColor() + "§l" + ("ru".equalsIgnoreCase(Messages.getLanguageCode()) ? "Победили " : "Winner: ") + teamName.toLowerCase();
                }
                p.sendTitle(specTitle, "", 10, 100, 20);
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.RECORDS, 0.7f, 1.0f);
            }
        }

        scheduleDelayed(() -> {
            state = GameState.WAITING;
            gameActive = false;
            hideAutoDeathBossBar();
            com.rounds.hud.HudEngineCustomRealisation.hideAll();
            clearAllSpectatorGlow();
            saveState();
            removeScoreboard();
        RoundsEntities.clearAllDamageVignettes();
            plugin.getCardManager().resetAllCards();
            plugin.getPlayerDataManager().resetAllData();
            if (plugin.getBotManager() != null) {
                plugin.getBotManager().despawnAll();
            }
            plugin.getTeamManager().clearAll();
            resetAllNameColors();
            GunItem.resetRoundState();
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerDataManager.GunCooldowns.recordShot(p.getUniqueId());
        }
            RoundsEntities.clearAllState();
            restoreGameRules();
            teamSpawns.clear();
            resetWins();
            deadPlayers.clear();
            abyssalLastLocations.clear();
            lastSilenceAuraTime.clear();
            syncedHearts.clear();
            chameleonLastLoc.clear();
            chameleonStillTicks.clear();
            restoreInvisibleShields();
            com.rounds.listener.LegendaryEffects.resetAll();
            for (Player p : plugin.getServer().getOnlinePlayers()) {
                p.getInventory().clear();
                var attr = p.getAttribute(Attribute.GENERIC_MAX_HEALTH);
                if (attr != null) attr.setBaseValue(20);
                PlayerDataManager.syncPlayerScale(p, null);
                p.setHealth(Math.min(p.getHealth(), 20));
                p.setFoodLevel(20);
                p.setInvulnerable(false);
                p.setNoDamageTicks(0);
                p.setGameMode(GameMode.ADVENTURE);
                p.setAllowFlight(false);
                p.setFlying(false);
                clearCardEffects(p);
                removeSnowballModifiers(p);
                Location lobby = plugin.getBlockListener().getBlockStorage().getLobbyBlock();
                if (lobby != null) p.teleport(lobby.clone().add(0, 1, 0));
            }
        }, 100L);
    }

    private void openCardGUIs() {
        openCardGUIs(false);
    }

    private void openCardGUIs(boolean allTeams) {
        removeDarkness();
        Set<UUID> pickers = new HashSet<>();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            boolean shouldPick = team != null && (allTeams || losingTeams.contains(team) || pendingCardJoiners.contains(p.getUniqueId()));
            if (shouldPick) {
                pickers.add(p.getUniqueId());
            }
        }

        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (pickers.contains(p.getUniqueId())) {
                p.setGameMode(GameMode.ADVENTURE);
                p.setAllowFlight(false);
                p.setFlying(false);
                p.setInvulnerable(true);
                GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
                if (!p.isDead()) {
                    plugin.getCardManager().openCardSelection(p, team);
                }
            } else {
                // Not picking this round: team members wait in Adventure mode at spawn, true spectators stay in Spectator
                GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
                if (team != null) {
                    p.setGameMode(GameMode.ADVENTURE);
                    p.setAllowFlight(false);
                    p.setFlying(false);
                    p.setInvulnerable(true);
                    p.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
                    Location safe = teamSpawns.get(team);
                    if (safe != null && safe.getWorld() != null && safe.getWorld().equals(p.getWorld())) {
                        Location cur = p.getLocation();
                        if (cur.distanceSquared(safe) > 1.0) {
                            safe = safe.clone();
                            safe.setYaw(cur.getYaw());
                            safe.setPitch(cur.getPitch());
                            p.teleport(safe);
                        }
                    }
                    sendEnemyPickingCardsTitle(p, 100);
                } else {
                    p.setGameMode(GameMode.SPECTATOR);
                    p.setAllowFlight(true);
                    p.setFlying(true);
                    p.setInvulnerable(true);
                }
            }
        }
        pendingCardJoiners.clear();
        returningJoiners.clear();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.RECORDS, 0.7f, 1.0f);
        }
    }

    private void openCardGUIsDraw() {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (team == null) {
                p.setGameMode(GameMode.SPECTATOR);
                p.setAllowFlight(true);
                p.setFlying(true);
                p.setInvulnerable(true);
            } else {
                p.setGameMode(GameMode.ADVENTURE);
                p.setAllowFlight(false);
                p.setFlying(false);
                p.setInvulnerable(true);
            }
        }
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (team != null || pendingCardJoiners.contains(p.getUniqueId())) {
                if (p.isDead()) continue;
                plugin.getCardManager().openCardSelection(p, team);
            }
        }
        pendingCardJoiners.clear();
        returningJoiners.clear();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.RECORDS, 0.7f, 1.0f);
        }
    }

    /**
     * Gives a player permanent Night Vision with hidden particles. Applied at the start
     * of every round and kept until the current game ends.
     */
    public void applyNightVision(Player player) {
        if (player == null || !player.isOnline()) return;
        player.addPotionEffect(new PotionEffect(
                PotionEffectType.NIGHT_VISION,
                PotionEffect.INFINITE_DURATION,
                0,
                false,
                false,
                true
        ), true);
    }

    public void applyNightVisionToAll() {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            applyNightVision(p);
        }
    }

    public void removeAllPotionEffects(Player player) {
        if (player == null) return;
        for (PotionEffectType type : PotionEffectType.values()) {
            if (type != null) player.removePotionEffect(type);
        }
        for (PotionEffect effect : new ArrayList<>(player.getActivePotionEffects())) {
            player.removePotionEffect(effect.getType());
        }
    }

    public void removeAllPotionEffectsFromAll() {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            removeAllPotionEffects(p);
        }
    }

    public void clearCardEffects(Player player) {
        removeAllPotionEffects(player);
        PlayerDataManager.syncPlayerScale(player, null);
    }

    private void applySnowballSpeed(Player player, PlayerData data) {
        var attr = player.getAttribute(Attribute.GENERIC_MOVEMENT_SPEED);
        if (attr == null) return;
        removeSnowballModifiers(player);
        if (data.snowballWins > 0) {
            AttributeModifier mod = new AttributeModifier(SNOWBALL_MOD_ID, "rounds_snowball",
                0.05 * data.snowballWins * Math.max(data.snowball, 1.0), AttributeModifier.Operation.ADD_SCALAR);
            try {
                attr.addModifier(mod);
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private void removeSnowballModifiers(Player player) {
        var attr = player.getAttribute(Attribute.GENERIC_MOVEMENT_SPEED);
        if (attr == null) return;
        for (AttributeModifier mod : new ArrayList<>(attr.getModifiers())) {
            if (!isSnowballModifier(mod)) continue;
            try {
                attr.removeModifier(mod);
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private boolean isSnowballModifier(AttributeModifier mod) {
        try {
            if (SNOWBALL_MOD_ID.equals(mod.getUniqueId())) return true;
        } catch (Throwable ignored) {
        }
        String name = mod.getName();
        return name != null && name.toLowerCase(Locale.ROOT).contains("rounds_snowball");
    }

    private void applyDarkness() {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            p.addPotionEffect(new org.bukkit.potion.PotionEffect(
                PotionEffectType.DARKNESS, 200, 0, false, false, false));
        }
    }

    private void removeDarkness() {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            p.removePotionEffect(PotionEffectType.DARKNESS);
        }
    }

    @EventHandler
    public void onFoodLevelChange(FoodLevelChangeEvent event) {
        if (!(event.getEntity() instanceof Player)) return;
        if (!isGameStarted()) return;
        int oldLevel = ((Player) event.getEntity()).getFoodLevel();
        if (event.getFoodLevel() < oldLevel) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onEntityRegainHealth(org.bukkit.event.entity.EntityRegainHealthEvent event) {
        if (!isGameStarted()) return;
        if (event.getRegainReason() == org.bukkit.event.entity.EntityRegainHealthEvent.RegainReason.SATIATED) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onEntityDamage(EntityDamageEvent event) {
        if (state == GameState.CARDS && event.getEntity() instanceof Player player) {
            event.setCancelled(true);
            if (event.getCause() == EntityDamageEvent.DamageCause.VOID) {
                GameTeam team = plugin.getTeamManager().getPlayerTeam(player.getUniqueId());
                Location spawn = (team != null) ? teamSpawns.get(team) : null;
                if (spawn != null) {
                    player.teleport(spawn);
                } else if (currentZoneCenter != null) {
                    player.teleport(currentZoneCenter);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (state != GameState.CARDS && state != GameState.ROUND_END) return;
        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.SPECTATOR) return;
        if (!isParticipant(player.getUniqueId()) && plugin.getTeamManager().getPlayerTeam(player.getUniqueId()) == null) return;

        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) return;

        if (state == GameState.ROUND_END) {
            if (event.hasChangedPosition()) {
                Location lockLoc = from.clone();
                lockLoc.setYaw(to.getYaw());
                lockLoc.setPitch(to.getPitch());
                event.setTo(lockLoc);
            }
            return;
        }

        // Freeze position (X, Y, Z) while cards are being picked, allow looking around (yaw, pitch).
        // Keep player strictly on the draft horizontal plane (origin.getY()) while picking cards,
        // so approaching cards over slopes/cliffs/jump-blocks never drops them into an endless fall loop.
        if (event.hasChangedPosition()) {
            if (plugin.getCardDisplay() != null && plugin.getCardDisplay().hasActiveScene(player.getUniqueId())) {
                Location origin = plugin.getCardDisplay().getSceneOrigin(player.getUniqueId());
                if (origin != null) {
                    Location target = to.clone();
                    target.setY(origin.getY());
                    if (plugin.getCardDisplay().isWithinSelectionBounds(player, target)) {
                        if (Math.abs(to.getY() - origin.getY()) > 1e-4) {
                            event.setTo(target);
                        }
                        return;
                    }
                }
            }
            // Freeze players who are NOT currently drafting (waiting team or finished pick)
            // Keep them securely on their spawn point with smooth camera rotation (no cancelled event jitter)
            GameTeam team = plugin.getTeamManager().getPlayerTeam(player.getUniqueId());
            Location spawn = (team != null) ? teamSpawns.get(team) : null;
            Location lockPos = (spawn != null && spawn.getWorld() != null && spawn.getWorld().equals(player.getWorld()))
                    ? spawn
                    : from;
            Location target = lockPos.clone();
            target.setYaw(to.getYaw());
            target.setPitch(to.getPitch());
            event.setTo(target);
        }
    }

    private void resetWins() {         plugin.getTeamManager().resetWins();
        currentRound = 0; }
    private void resetAllCards() { plugin.getCardManager().resetAllCards(); }

    public String getScoreDisplay() {
        StringBuilder sb = new StringBuilder();
        for (GameTeam gt : GameTeam.values()) {
            String teamName = Messages.get("team." + gt.name().toLowerCase());
            sb.append(gt.getColor().toString()).append(teamName).append(": ").append((int) plugin.getTeamManager().getWins(gt)).append(" ");
        }
        return sb.toString();
    }

    // ═══ Box Broadcast Helpers (matches /rdebug status style) ═══
    public static final String BOX_B = "\u00A76"; // ChatColor.GOLD
    public static final String BOX_W = "\u00A7f"; // ChatColor.WHITE
    public static final String BOX_TOP = BOX_B + "\u2554\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550";
    public static final String BOX_SEP = BOX_B + "\u2560\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550";
    public static final String BOX_BOT = BOX_B + "\u255A\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550\u2550";
    public static final String BOX_MID = BOX_B + "\u2551 ";

    public void broadcastBox(String title, String sectionTitle, List<String> lines) {
        plugin.getServer().broadcastMessage(BOX_TOP);
        boolean hasPrev = false;
        if (title != null && !title.isEmpty()) {
            if (title.contains("\u2502")) {
                plugin.getServer().broadcastMessage(BOX_MID + title);
            } else {
                plugin.getServer().broadcastMessage(BOX_MID + BOX_W + "\u2502 " + BOX_W + title);
            }
            hasPrev = true;
        }
        if (sectionTitle != null && !sectionTitle.isEmpty()) {
            if (hasPrev) {
                plugin.getServer().broadcastMessage(BOX_SEP);
            }
            if (sectionTitle.contains("\u2502")) {
                plugin.getServer().broadcastMessage(BOX_MID + sectionTitle);
            } else {
                plugin.getServer().broadcastMessage(BOX_MID + BOX_W + "\u2502 " + BOX_W + sectionTitle);
            }
            hasPrev = true;
        }
        if (lines != null && !lines.isEmpty()) {
            if (hasPrev) {
                plugin.getServer().broadcastMessage(BOX_SEP);
            }
            for (String line : lines) {
                if (line.contains("\u2502")) {
                    plugin.getServer().broadcastMessage(BOX_MID + line);
                } else {
                    plugin.getServer().broadcastMessage(BOX_MID + "  " + BOX_W + line);
                }
            }
        }
        plugin.getServer().broadcastMessage(BOX_BOT);
    }

    public void broadcastAttachedBox(List<String> lines) {
        if (lines == null || lines.isEmpty()) return;
        for (String line : lines) {
            if (line != null && !line.isEmpty()) {
                plugin.getServer().broadcastMessage(BOX_MID + line);
            }
        }
        plugin.getServer().broadcastMessage(BOX_BOT);
    }

    public void broadcastAttachedBox(net.md_5.bungee.api.chat.BaseComponent firstLine, List<String> lines) {
        if (firstLine == null) {
            broadcastAttachedBox(lines);
            return;
        }
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            p.spigot().sendMessage(firstLine);
            if (lines != null) {
                for (String line : lines) {
                    if (line != null && !line.isEmpty()) {
                        p.sendMessage(BOX_MID + line);
                    }
                }
            }
            p.sendMessage(BOX_BOT);
        }
        plugin.getServer().getConsoleSender().sendMessage(firstLine.toLegacyText());
        if (lines != null) {
            for (String line : lines) {
                if (line != null && !line.isEmpty()) {
                    plugin.getServer().getConsoleSender().sendMessage(BOX_MID + line);
                }
            }
        }
        plugin.getServer().getConsoleSender().sendMessage(BOX_BOT);
    }

    public void broadcastAttachedBox(String... lines) {
        if (lines == null || lines.length == 0) return;
        broadcastAttachedBox(Arrays.asList(lines));
    }

    private void sendStatsPromptOnce() {
        if (statsPromptSent || !com.rounds.stats.MatchStatsManager.hasLastMatchStats()) return;
        statsPromptSent = true;
        sendClickableStatsPrompt();
    }

    public void sendClickableStatsPrompt() {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            sendClickableStatsPrompt(p);
        }

        String header = Messages.get("debug.statsend-prompt-header");
        String clickText = Messages.get("debug.statsend-click");
        plugin.getServer().getConsoleSender().sendMessage(BOX_MID + BOX_W + header);
        plugin.getServer().getConsoleSender().sendMessage(BOX_MID + clickText + " (/rdebug statsend)");
        plugin.getServer().getConsoleSender().sendMessage(BOX_BOT);
    }

    public void sendClickableStatsPrompt(Player p) {
        if (p == null || !p.isOnline()) return;
        if (p.hasMetadata("NPC")) return;
        if (plugin.getBotManager() != null && plugin.getBotManager().isBot(p)) return;

        String header = Messages.get("debug.statsend-prompt-header");
        String clickText = Messages.get("debug.statsend-click");
        String hoverText = Messages.get("debug.statsend-hover");

        p.sendMessage(BOX_MID + BOX_W + header);

        net.md_5.bungee.api.chat.TextComponent midComp = new net.md_5.bungee.api.chat.TextComponent(BOX_MID);
        net.md_5.bungee.api.chat.BaseComponent[] extras = net.md_5.bungee.api.chat.TextComponent.fromLegacyText(clickText);
        for (net.md_5.bungee.api.chat.BaseComponent extra : extras) {
            extra.setClickEvent(new net.md_5.bungee.api.chat.ClickEvent(
                    net.md_5.bungee.api.chat.ClickEvent.Action.RUN_COMMAND, "/rdebug statsend"));
            extra.setHoverEvent(new net.md_5.bungee.api.chat.HoverEvent(
                    net.md_5.bungee.api.chat.HoverEvent.Action.SHOW_TEXT,
                    new net.md_5.bungee.api.chat.ComponentBuilder(hoverText).create()));
            midComp.addExtra(extra);
        }
        p.spigot().sendMessage(midComp);
        p.sendMessage(BOX_BOT);
    }

    public static boolean isAdmin(Player player) {
        if (player == null) return false;
        return player.isOp() || player.hasPermission("admin.rounds") || player.hasPermission("rounds.admin");
    }

    private net.md_5.bungee.api.chat.TextComponent createClickableBoxLine(String text, String command, String hover) {
        net.md_5.bungee.api.chat.TextComponent line = new net.md_5.bungee.api.chat.TextComponent(BOX_MID);
        net.md_5.bungee.api.chat.BaseComponent[] extras = net.md_5.bungee.api.chat.TextComponent.fromLegacyText(text);
        for (net.md_5.bungee.api.chat.BaseComponent extra : extras) {
            extra.setClickEvent(new net.md_5.bungee.api.chat.ClickEvent(
                    net.md_5.bungee.api.chat.ClickEvent.Action.RUN_COMMAND, command));
            extra.setHoverEvent(new net.md_5.bungee.api.chat.HoverEvent(
                    net.md_5.bungee.api.chat.HoverEvent.Action.SHOW_TEXT,
                    new net.md_5.bungee.api.chat.ComponentBuilder(hover).create()));
            line.addExtra(extra);
        }
        return line;
    }

    public void sendJoinPrompt(Player player) {
        if (player == null || !player.isOnline()) return;
        if (player.hasMetadata("NPC")) return;
        if (plugin.getBotManager() != null && plugin.getBotManager().isBot(player)) return;

        player.sendMessage(BOX_TOP);
        player.sendMessage(BOX_MID + BOX_W + Messages.get("debug.join-prompt-header"));
        player.spigot().sendMessage(createClickableBoxLine(
                Messages.get("debug.join-prompt-click"),
                "/rdebug join",
                Messages.get("debug.join-prompt-hover")
        ));
        player.sendMessage(BOX_BOT);
    }

    public void sendAdminPrompt(Player player) {
        if (player == null || !player.isOnline()) return;
        if (player.hasMetadata("NPC")) return;
        if (plugin.getBotManager() != null && plugin.getBotManager().isBot(player)) return;

        player.sendMessage(BOX_TOP);
        player.sendMessage(BOX_MID + BOX_W + Messages.get("debug.admin-prompt-header"));
        player.spigot().sendMessage(createClickableBoxLine(
                Messages.get("debug.admin-prompt-start-click"),
                "/rdebug start",
                Messages.get("debug.admin-prompt-start-hover")
        ));
        player.spigot().sendMessage(createClickableBoxLine(
                Messages.get("debug.admin-prompt-bot-click"),
                "/rbot spawn",
                Messages.get("debug.admin-prompt-bot-hover")
        ));
        player.sendMessage(BOX_BOT);
    }

    public void sendWelcomePrompt(Player player) {
        if (player == null || !player.isOnline()) return;
        if (player.hasMetadata("NPC")) return;
        if (plugin.getBotManager() != null && plugin.getBotManager().isBot(player)) return;

        if (isGameStarted()) {
            if (plugin.getTeamManager().getPlayerTeam(player.getUniqueId()) == null) {
                sendJoinPrompt(player);
            }
        } else {
            if (isAdmin(player)) {
                sendAdminPrompt(player);
            }
            if (com.rounds.stats.MatchStatsManager.hasLastMatchStats()) {
                sendClickableStatsPrompt(player);
            }
        }
    }

    public List<String> getActiveTeamScores() {
        List<String> list = new ArrayList<>();
        TeamManager tm = plugin.getTeamManager();
        for (GameTeam team : GameTeam.values()) {
            boolean active = tm.getPlayerCount(team) > 0 || tm.getWins(team) > 0
                    || (plugin.getBotManager() != null && plugin.getBotManager().getBotCount(team) > 0);
            if (active) {
                String teamName = Messages.get("team." + team.name().toLowerCase());
                list.add(team.getColor() + "\u2502 " + team.getColor() + teamName + BOX_W + ": " + (int) tm.getWins(team));
            }
        }
        if (list.isEmpty()) {
            for (GameTeam team : new GameTeam[]{GameTeam.BLUE, GameTeam.RED}) {
                String teamName = Messages.get("team." + team.name().toLowerCase());
                list.add(team.getColor() + "\u2502 " + team.getColor() + teamName + BOX_W + ": " + (int) tm.getWins(team));
            }
        }
        return list;
    }

    private List<Player> getReadyPlayers() {
        List<Player> result = new ArrayList<>();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (plugin.getTeamManager().getPlayerTeam(p.getUniqueId()) != null) {
                result.add(p);
            }
        }
        return result;
    }

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent event) {
        Player dead = event.getEntity();
        PlayerData deadData = plugin.getPlayerDataManager().getData(dead);

        // Last-line rescue for deaths that bypassed the damage listener
        // (direct health writes, executioner kills, void, etc.).
        double reviveHp = com.rounds.listener.LegendaryEffects.tryEmergencySave(dead, deadData);
        if (reviveHp > 0.0) {
            event.setCancelled(true);
            event.setReviveHealth(reviveHp);
            event.getDrops().clear();
            event.setDroppedExp(0);
            event.setDeathMessage(null);
            return;
        }

        if (state != GameState.PLAYING) return;
        GameTeam deadTeam = plugin.getTeamManager().getPlayerTeam(dead.getUniqueId());
        if (deadTeam == null) return;
        event.getDrops().clear();
        event.setDroppedExp(0);
        String vanillaDeathMsg = event.getDeathMessage();
        event.setDeathMessage(null);

        if (deadData.implode > 0) {
            Location deathLoc = dead.getLocation();
            deathLoc.getWorld().spawnParticle(Particle.EXPLOSION_HUGE, deathLoc, 1, 0, 0, 0, 0);
            deathLoc.getWorld().spawnParticle(Particle.EXPLOSION_LARGE, deathLoc, 3, 0.5, 0.5, 0.5, 0.05);
            for (Entity entity : dead.getNearbyEntities(4.0, 4.0, 4.0)) {
                if (entity instanceof LivingEntity target && !target.getUniqueId().equals(dead.getUniqueId())) {
                    if (target instanceof Player tp) {
                        if (tp.getGameMode() == GameMode.SPECTATOR) continue;
                        GameTeam targetTeam = plugin.getTeamManager().getPlayerTeam(tp.getUniqueId());
                        if (deadTeam != null && targetTeam != null && deadTeam == targetTeam) continue;
                    }
                    try {
                        double dist = target.getLocation().distance(deathLoc);
                        double dmg = Math.max(0, 8.0 * Math.max(deadData.implode, 1.0) * (1.0 - dist / 4.0));
                        if (dmg > 0) target.damage(dmg);
                    } catch (IllegalArgumentException ignored) {}
                }
            }
            dead.getWorld().playSound(deathLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.RECORDS, 0.7f, 0.8f);
        }

        deadPlayers.add(dead.getUniqueId());
        GunItem.resetPlayerHud(dead);
        com.rounds.listener.LegendaryEffects.clearDecay(dead.getUniqueId());
        com.rounds.stats.MatchStatsManager.recordDeath(dead.getUniqueId());
        highlightGlowUntil.remove(dead.getUniqueId());
        updateTeamNametagVisibility();
        refreshTeamScoreboards();

        Player killer = dead.getKiller();
        boolean autoDeath = pendingAutoDeaths.remove(dead.getUniqueId());
        if (killer != null) {
            com.rounds.stats.MatchStatsManager.consumeLastDamager(dead.getUniqueId());
        } else if (autoDeath) {
            // The game itself reaped this victim: credit the reaper's kill to the best
            // candidate (last damager regardless of age, else random surviving enemy).
            Player executioner = findAutoDeathExecutioner(dead);
            if (executioner != null) killer = executioner;
        } else {
            // Vanilla getKiller() is lost when the killing blow bypasses hurt()
            // (shield-canceled damage reapplied via direct health set, TNT/shard damage and so on).
            UUID lastAttacker = com.rounds.stats.MatchStatsManager.getLastDamager(dead.getUniqueId());
            if (lastAttacker != null && !lastAttacker.equals(dead.getUniqueId())) {
                Player attributed = Bukkit.getPlayer(lastAttacker);
                if (attributed != null && attributed.isOnline()) {
                    killer = attributed;
                }
            }
        }

        plugin.getTelemetry().onDeath(dead, killer, event.getEntity().getLastDamageCause() != null
                ? event.getEntity().getLastDamageCause().getCause().name() : "UNKNOWN");
        String loggedDeathMsg = (vanillaDeathMsg != null && !vanillaDeathMsg.isBlank())
                ? vanillaDeathMsg
                : ((killer != null)
                        ? dead.getName() + " was eliminated by " + killer.getName()
                        : dead.getName() + " was eliminated");
        plugin.getLogger().info("[Death] " + ChatColor.stripColor(loggedDeathMsg));
        try {
            if (com.rounds.debug.DebugSession.active) {
                com.rounds.debug.DebugLog.log("GAME", "DEATH: " + ChatColor.stripColor(loggedDeathMsg));
            }
        } catch (Throwable ignored) {}

        if (killer != null) {
            GameTeam killerTeam = plugin.getTeamManager().getPlayerTeam(killer.getUniqueId());
            PlayerData killerData = plugin.getPlayerDataManager().getData(killer);
            if (killerTeam != null && killerTeam != deadTeam) {
                com.rounds.stats.MatchStatsManager.recordKill(killer.getUniqueId());
                if (killerData.refresh > 0) {
                    killerData.ammo = killerData.maxAmmo;
                    GunItem.cancelReload(killer.getUniqueId());
                    killer.sendMessage(ChatColor.GREEN + Messages.get("game.refresh-ammo"));
                }
                if (killerData.tacticalReload > 0) {
                    killerData.ammo = killerData.maxAmmo;
                    GunItem.cancelReload(killer.getUniqueId());
                }
            }
        }
        checkRoundEnd();
    }

    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        if (state != GameState.PLAYING && state != GameState.ROUND_END && state != GameState.CARDS) return;
        Player player = event.getPlayer();
        plugin.getTelemetry().onRespawn(player);

        if ((state == GameState.PLAYING || state == GameState.ROUND_END) && deadPlayers.contains(player.getUniqueId())) {
            Location specSpawn = (currentZoneCenter != null && currentZoneCenter.getWorld() != null)
                    ? currentZoneCenter.clone().add(0, 20.0, 0)
                    : player.getWorld().getSpawnLocation().clone().add(0, 20.0, 0);
            specSpawn.setYaw(player.getLocation().getYaw());
            specSpawn.setPitch(90.0f);
            event.setRespawnLocation(specSpawn);
            Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> {
                player.setGameMode(GameMode.SPECTATOR);
                player.setInvulnerable(true);
                player.setAllowFlight(true);
                player.setFlying(true);
                player.teleport(specSpawn);
                if (plugin.getRoundMusicManager() != null && plugin.getRoundMusicManager().isPlaying()) {
                    plugin.getRoundMusicManager().playTrackForPlayer(player, plugin.getRoundMusicManager().getCurrentTrack());
                }
            }, 1L);
            return;
        }

        event.setRespawnLocation(player.getWorld().getSpawnLocation());

        GameTeam team = plugin.getTeamManager().getPlayerTeam(player.getUniqueId());
        if (team == null) {
            Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> {
                player.setGameMode(GameMode.SPECTATOR);
                player.setInvulnerable(true);
                player.setAllowFlight(true);
                player.setFlying(true);
                Player target = findRandomAlivePlayer();
                if (target != null) {
                    player.teleport(target.getLocation());
                } else if (currentZoneCenter != null && currentZoneCenter.getWorld() != null) {
                    Location specSpawn = currentZoneCenter.clone().add(0, 20.0, 0);
                    specSpawn.setPitch(90.0f);
                    player.teleport(specSpawn);
                }
                if (plugin.getRoundMusicManager() != null && plugin.getRoundMusicManager().isPlaying()) {
                    plugin.getRoundMusicManager().playTrackForPlayer(player, plugin.getRoundMusicManager().getCurrentTrack());
                }
            }, plugin.getRoundsConfig().getRespawnDelayTicks());
            return;
        }

        Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> {
            if (state == GameState.PLAYING) {
                giveGun(player);
                applyPlayerHP(player);
            } else if (state == GameState.CARDS) {
                if (team != null && (losingTeams.contains(team) || plugin.getCardManager().isPendingPick(player.getUniqueId()))) {
                    plugin.getCardManager().openCardSelection(player, team);
                }
                player.setInvulnerable(true);
            } else if (state == GameState.ROUND_END) {
                player.setInvulnerable(true);
            }
            player.setGameMode(GameMode.ADVENTURE);
            player.setFoodLevel(20);
            player.setSaturation(5.0f);
            player.setExhaustion(0f);
        }, plugin.getRoundsConfig().getRespawnDelayTicks());
    }

    @EventHandler
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if (state != GameState.PLAYING) return;
        Player p = event.getPlayer();
        GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
        if (team == null || p.getGameMode() == GameMode.SPECTATOR || deadPlayers.contains(p.getUniqueId()) || p.isDead()) return;

        Bukkit.getScheduler().runTask(plugin, () -> {
            if (state == GameState.PLAYING && isPlayerOnWrongMap(p)) {
                triggerWrongMapTask(p);
            }
        });
    }

    public boolean isPlayerOnWrongMap(Player p) {
        if (p == null || currentZoneCenter == null || currentZoneCenter.getWorld() == null) {
            return false;
        }
        UUID uuid = p.getUniqueId();
        long now = System.currentTimeMillis();
        Long lastTime = lastWrongMapCheckTime.get(uuid);
        if (lastTime != null && (now - lastTime) < 3000L) {
            return lastWrongMapResult.getOrDefault(uuid, false);
        }
        lastWrongMapCheckTime.put(uuid, now);

        boolean result = computeIsPlayerOnWrongMap(p);
        lastWrongMapResult.put(uuid, result);
        return result;
    }

    public boolean isInsideCurrentMap(Location loc) {
        return currentZoneBounds != null && currentZoneBounds.contains(loc);
    }

    private boolean computeIsPlayerOnWrongMap(Player p) {
        // Only the current round's bounds matter. Any position outside them (including
        // another world, behind the map or far away) is treated as "off the map".
        return currentZoneBounds != null && !currentZoneBounds.contains(p.getLocation());
    }

    private String checkCancellationReason(WrongMapTeleportTask task, Player p) {
        if (task.startGeneration != gameGeneration || !gameActive || state == GameState.WAITING || state == GameState.GAME_END) {
            return "game-ended";
        }
        if (state != GameState.PLAYING || currentRound != task.startRound) {
            return "round-ended";
        }
        if (currentZoneCenter == null || task.startZoneCenter == null
                || !task.startZoneCenter.getWorld().equals(currentZoneCenter.getWorld())
                || task.startZoneCenter.getBlockX() != currentZoneCenter.getBlockX()
                || task.startZoneCenter.getBlockY() != currentZoneCenter.getBlockY()
                || task.startZoneCenter.getBlockZ() != currentZoneCenter.getBlockZ()) {
            return "map-changed";
        }
        if (p == null || !p.isOnline() || !p.isValid()) {
            return "player-offline";
        }
        if (p.isDead() || p.getHealth() <= 0 || deadPlayers.contains(p.getUniqueId())) {
            return "player-died";
        }
        GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
        if (team == null || p.getGameMode() == GameMode.SPECTATOR) {
            return "player-spectator";
        }
        if (isInsideCurrentMap(p.getLocation())) {
            return "player-returned";
        }
        return null;
    }

    private Location getWrongMapTeleportTarget(Player p) {
        if (p == null) return null;

        // Primary target: a safe spot within a 10-block radius of the map center.
        Location nearCenter = findSafeTeleportNearCenter();
        if (nearCenter != null) {
            return nearCenter;
        }

        // Fallback: the usual team spawn / spawn block / map center chain.
        GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
        if (team == null) return null;

        Location teamSpawn = teamSpawns.get(team);
        if (teamSpawn != null && teamSpawn.getWorld() != null && isInsideCurrentMap(teamSpawn)) {
            return teamSpawn.clone();
        }

        BlockStorage bs = plugin.getBlockListener().getBlockStorage();
        if (bs != null && currentZoneBounds != null) {
            List<Location> spawns = bs.getSpawnBlocksInZone(currentZoneBounds);
            List<Location> inside = new ArrayList<>();
            for (Location s : spawns) {
                if (isInsideCurrentMap(s)) inside.add(s);
            }
            if (!inside.isEmpty()) {
                Location chosen = inside.get(RANDOM.nextInt(inside.size())).clone();
                return chosen.add(0.5, 1.0, 0.5);
            }
        }

        if (currentZoneCenter != null && currentZoneCenter.getWorld() != null) {
            Location fallback = getGroundLocation(currentZoneCenter.clone().add(0.5, 0, 0.5));
            if (fallback != null && isInsideCurrentMap(fallback)) {
                return fallback;
            }
        }
        if (currentZoneBounds != null) {
            Location boundsCenter = currentZoneBounds.center();
            if (currentZoneCenter != null) {
                boundsCenter.setY(currentZoneCenter.getY());
            }
            return getGroundLocation(boundsCenter);
        }

        return null;
    }

    /**
     * Finds a safe landing spot within a 10-block radius of the current map center.
     * Candidates are checked for solid, non-hazardous ground, two free blocks above,
     * no liquids, and no jump/elevator blocks. Returns null if nothing safe is found.
     */
    private Location findSafeTeleportNearCenter() {
        Location center = currentZoneCenter;
        if (center == null || center.getWorld() == null) return null;

        List<int[]> offsets = new ArrayList<>();
        int radius = 10;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx * dx + dz * dz <= radius * radius) {
                    offsets.add(new int[]{dx, dz});
                }
            }
        }
        Collections.shuffle(offsets, RANDOM);

        for (int[] offset : offsets) {
            Location safe = findSafeGround(center.clone().add(offset[0], 0, offset[1]));
            if (safe != null && isInsideCurrentMap(safe)) {
                SpawnManager.faceLocation(safe, center);
                return safe;
            }
        }
        return null;
    }

    private Location findSafeGround(Location base) {
        if (base == null || base.getWorld() == null) return null;
        World world = base.getWorld();
        int x = base.getBlockX();
        int z = base.getBlockZ();
        int startY = Math.min(base.getBlockY() + 4, world.getMaxHeight() - 2);
        int minY = Math.max(world.getMinHeight() + 1, base.getBlockY() - 24);

        for (int y = startY; y >= minY; y--) {
            Material groundType = world.getBlockAt(x, y, z).getType();
            if (!groundType.isSolid() || isUnsafeTeleportMaterial(groundType)) continue;

            Block feet = world.getBlockAt(x, y + 1, z);
            Block head = world.getBlockAt(x, y + 2, z);
            if (!feet.isPassable() || !head.isPassable()) continue;
            if (feet.isLiquid() || head.isLiquid()) continue;
            if (isUnsafeTeleportMaterial(feet.getType()) || isUnsafeTeleportMaterial(head.getType())) continue;

            Location groundLoc = new Location(world, x, y, z);
            com.rounds.blocks.BlockListener bl = plugin.getBlockListener();
            if (bl != null && (bl.isJumpBlock(groundLoc) || bl.isUpBlock(groundLoc))) continue;

            return new Location(world, x + 0.5, y + 1.0, z + 0.5);
        }
        return null;
    }

    private boolean isUnsafeTeleportMaterial(Material type) {
        switch (type) {
            case LAVA:
            case MAGMA_BLOCK:
            case CACTUS:
            case FIRE:
            case SOUL_FIRE:
            case CAMPFIRE:
            case SOUL_CAMPFIRE:
            case SWEET_BERRY_BUSH:
            case POWDER_SNOW:
            case COBWEB:
            case WITHER_ROSE:
            case POINTED_DRIPSTONE:
            case BUBBLE_COLUMN:
                return true;
            default:
                return false;
        }
    }

    private void triggerWrongMapTask(Player p) {
        if (p == null || wrongMapTasks.containsKey(p.getUniqueId())) return;
        WrongMapTeleportTask task = new WrongMapTeleportTask(p.getUniqueId(), currentRound, gameGeneration, currentZoneCenter);
        wrongMapTasks.put(p.getUniqueId(), task);
        p.sendMessage(Messages.get("game.wrong-map-warning", task.lastAnnouncedSecond));
        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, SoundCategory.RECORDS, 0.7f, 1.0f);
    }

    private void cancelAllWrongMapTasks(String reasonKey) {
        if (wrongMapTasks.isEmpty()) return;
        String reasonText = Messages.get("game.cancel-reason." + reasonKey);
        String cancelMsg = Messages.get("game.wrong-map-cancelled", reasonText);
        for (UUID uuid : wrongMapTasks.keySet()) {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null && p.isOnline()) {
                p.sendMessage(cancelMsg);
            }
        }
        wrongMapTasks.clear();
    }

    private void tickWrongMapCheck() {
        if (state != GameState.PLAYING) {
            cancelAllWrongMapTasks("round-ended");
            return;
        }

        long now = System.currentTimeMillis();
        Iterator<Map.Entry<UUID, WrongMapTeleportTask>> it = wrongMapTasks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, WrongMapTeleportTask> entry = it.next();
            UUID uuid = entry.getKey();
            WrongMapTeleportTask task = entry.getValue();
            Player p = Bukkit.getPlayer(uuid);

            String cancelReason = checkCancellationReason(task, p);
            if (cancelReason != null) {
                it.remove();
                if (p != null && p.isOnline()) {
                    String reasonText = Messages.get("game.cancel-reason." + cancelReason);
                    p.sendMessage(Messages.get("game.wrong-map-cancelled", reasonText));
                }
                continue;
            }

            long remainingMs = task.finishTimeMs - now;
            int remainingSec = (int) Math.max(0, Math.ceil(remainingMs / 1000.0));
            if (remainingMs <= 0) {
                it.remove();
                if (p != null && p.isOnline()) {
                    Location target = getWrongMapTeleportTarget(p);
                    if (target == null) {
                        String reasonText = Messages.get("game.cancel-reason.no-spawns");
                        p.sendMessage(Messages.get("game.wrong-map-cancelled", reasonText));
                    } else {
                        p.teleport(target);
                        plugin.getTelemetry().onWrongMapTeleport(p);
                        lastWrongMapCheckTime.remove(p.getUniqueId());
                        lastWrongMapResult.remove(p.getUniqueId());
                        p.sendMessage(Messages.get("game.wrong-map-teleported"));
                        p.playSound(p.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, SoundCategory.RECORDS, 0.7f, 1.0f);
                    }
                }
            } else if (remainingSec < task.lastAnnouncedSecond) {
                task.lastAnnouncedSecond = remainingSec;
                if (p != null && p.isOnline()) {
                    p.sendMessage(Messages.get("game.wrong-map-warning", remainingSec));
                }
            }
        }

        // Periodic wrong map scan: evaluated every 3 seconds (60 ticks)
        if (musicTick % 60 == 0) {
            for (Player p : plugin.getServer().getOnlinePlayers()) {
                if (wrongMapTasks.containsKey(p.getUniqueId())) continue;
                GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
                if (team == null) continue;
                if (p.getGameMode() == GameMode.SPECTATOR || deadPlayers.contains(p.getUniqueId()) || p.isDead()) continue;

                if (isPlayerOnWrongMap(p)) {
                    triggerWrongMapTask(p);
                }
            }
        }
    }

    public void shutdown() {
        stopScoreboardTask();
        removeScoreboard();
        stopGameTick();
        cancelScheduledTasks();
        removeAllPhantoms();
        restoreGameRules();
        cleanupRoundCombatState();
        removeAllPotionEffectsFromAll();
    }

    @SuppressWarnings("unchecked")
    private <T> void saveAndSet(World world, GameRule<T> rule, T value) {
        T original = world.getGameRuleValue(rule);
        if (!savedGameRules.containsKey(rule)) {
            savedGameRules.put(rule, original);
        }
        world.setGameRule(rule, value);
    }

    private void applyGameRules() {
        RoundsConfig config = plugin.getRoundsConfig();
        if (!config.isGameRulesEnabled()) return;
        for (World world : Bukkit.getWorlds()) {
            if (config.isGrInstantRespawn()) saveAndSet(world, GameRule.DO_IMMEDIATE_RESPAWN, true);
            if (config.isGrKeepInventory()) saveAndSet(world, GameRule.KEEP_INVENTORY, true);
            if (config.isGrFreezeTime()) {
                saveAndSet(world, GameRule.DO_DAYLIGHT_CYCLE, false);
                try { world.setTime(1000); } catch (IllegalArgumentException ignored) {}
            }
            if (config.isGrDisableWeather()) {
                saveAndSet(world, GameRule.DO_WEATHER_CYCLE, false);
                try { world.setClearWeatherDuration(6000); } catch (IllegalArgumentException ignored) {}
            }
            if (config.isGrDisableMobSpawning()) saveAndSet(world, GameRule.DO_MOB_SPAWNING, false);
            saveAndSet(world, GameRule.NATURAL_REGENERATION, false);
        }
    }

    @SuppressWarnings("unchecked")
    private void restoreGameRules() {
        for (World world : Bukkit.getWorlds()) {
            for (Map.Entry<GameRule<?>, Object> entry : savedGameRules.entrySet()) {
                GameRule<Object> rule = (GameRule<Object>) entry.getKey();
                world.setGameRule(rule, entry.getValue());
            }
        }
        savedGameRules.clear();
    }

    public void stopGame() {
        plugin.getTelemetry().endGame(null, "stopped");
        if (com.rounds.debug.DebugSession.active) {
            com.rounds.debug.DebugLog.flushFinal("GAME-STOP: game stopped by command");
            com.rounds.debug.DebugSession.clear();
        }
        if (com.rounds.stats.MatchStatsManager.hasActiveMatchData()) {
            for (Player p : plugin.getServer().getOnlinePlayers()) {
                com.rounds.stats.MatchStatsManager.registerParticipant(p.getUniqueId(), p.getName());
            }
            com.rounds.stats.MatchStatsManager.onGameEnd(plugin.getPlayerDataManager());
        }
        plugin.getCardManager().clearPendingPicks();
        plugin.getCardManager().resetAllCards();
        plugin.getPlayerDataManager().resetAllData();
        if (plugin.getBotManager() != null) {
            plugin.getBotManager().despawnAll();
        }
        cleanupRoundCombatState();
        removeAllPotionEffectsFromAll();
        restoreGameRules();
        removeDarkness();
        teamSpawns.clear();
        resetWins();
        deadPlayers.clear();
        abyssalLastLocations.clear();
        lastSilenceAuraTime.clear();
        syncedHearts.clear();
        chameleonLastLoc.clear();
        chameleonStillTicks.clear();
        restoreInvisibleShields();
        com.rounds.listener.LegendaryEffects.resetAll();
        state = GameState.WAITING;
        // stopGame() can be reached without endGame() (auto-stop on too few players,
        // /rounds stop, /rdebug stop). Leaving gameActive true makes the next player
        // who picks a team look like a mid-game joiner and get forced into spectator.
        gameActive = false;
        hideAutoDeathBossBar();
        com.rounds.hud.HudEngineCustomRealisation.hideAll();
        clearAllSpectatorGlow();
        if (plugin.getCustomDataManager() != null) {
            plugin.getCustomDataManager().clearAll();
        }
        saveState();
        removeScoreboard();
        RoundsEntities.clearAllDamageVignettes();
        plugin.getTeamManager().clearAll();
        plugin.getPlayerDataManager().clearActivePlayers();
        resetAllNameColors();
        Location lobbyLoc = plugin.getBlockListener().getBlockStorage().getLobbyBlock();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            PlayerData data = plugin.getPlayerDataManager().getData(p.getUniqueId());
            if (data != null) data.resetStats();
            GunItem.cancelReload(p.getUniqueId());
            p.getInventory().clear();
            var attr = p.getAttribute(Attribute.GENERIC_MAX_HEALTH);
            if (attr != null) attr.setBaseValue(20);
            PlayerDataManager.syncPlayerScale(p, null);
            p.setHealth(Math.min(p.getHealth(), 20));
            p.setFoodLevel(20);
            p.setSaturation(5.0f);
            p.setExhaustion(0f);
            p.setInvulnerable(false);
            p.setNoDamageTicks(0);
            p.setGameMode(GameMode.ADVENTURE);
            p.setAllowFlight(false);
            p.setFlying(false);
            clearCardEffects(p);
            removeSnowballModifiers(p);
            if (lobbyLoc != null) {
                p.teleport(getGroundLocation(lobbyLoc));
            }
        }
        plugin.getPlayerDataManager().clearActivePlayers();
        sendStatsPromptOnce();
    }

    private void stopGameTick() {
        if (tickTaskId != -1) {
            Bukkit.getScheduler().cancelTask(tickTaskId);
            tickTaskId = -1;
        }
    }

    public GameState getState() { return state; }
    public boolean isGameActive() { return gameActive || state != GameState.WAITING; }
    public Map<GameTeam, Location> getTeamSpawns() { return teamSpawns; }
    public int getRounds() { return roundsToWin; }
    public void setRounds(int rounds) { this.roundsToWin = rounds; }
    public double getCurrentRound() { return currentRound; }
    public boolean isGameStarted() { return state != GameState.WAITING; }
    public Location getCurrentZoneCenter() { return currentZoneCenter != null ? currentZoneCenter.clone() : null; }
    public com.rounds.blocks.BlockStorage.ZoneBounds getCurrentZoneBounds() { return currentZoneBounds; }
    public void addDeadPlayer(UUID uuid) { deadPlayers.add(uuid); }
    public void removeDeadPlayer(UUID uuid) { deadPlayers.remove(uuid); }
    public Set<GameTeam> getLosingTeams() { return Collections.unmodifiableSet(losingTeams); }
    public Set<UUID> getDeadPlayers() { return Collections.unmodifiableSet(deadPlayers); }
    public GameStateManager getStateManager() { return stateManager; }

    public boolean isParticipant(UUID uuid) {
        return plugin.getPlayerDataManager().isActive(uuid);
    }

    public boolean isTargetable(Player player) {
        if (player == null || !player.isOnline() || !player.isValid() || player.isDead() || player.getGameMode() == GameMode.SPECTATOR) {
            return false;
        }
        if (plugin.getTeamManager().getPlayerTeam(player.getUniqueId()) != null) {
            return true;
        }
        return isParticipant(player.getUniqueId()) || (plugin.getBotManager() != null && plugin.getBotManager().isBot(player));
    }

    public Player findRandomAlivePlayer() {
        List<Player> alive = new ArrayList<>();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (team != null && p.isOnline() && p.isValid()
                    && p.getGameMode() != GameMode.SPECTATOR
                    && p.getHealth() > 0
                    && !p.isDead()
                    && !deadPlayers.contains(p.getUniqueId())) {
                alive.add(p);
            }
        }
        if (alive.isEmpty()) return null;
        return alive.get(RANDOM.nextInt(alive.size()));
    }

    public Set<GameTeam> getAvailableTeams() {
        Set<GameTeam> available = new LinkedHashSet<>();
        if (plugin.getBlockListener() != null) {
            Set<GameTeam> placed = plugin.getBlockListener().getJoinBlockTeams();
            if (placed != null && !placed.isEmpty()) {
                available.addAll(placed);
            }
        }
        Collection<GameTeam> configTeams = plugin.getRoundsConfig().getEnabledTeams();
        if (configTeams != null && !configTeams.isEmpty()) {
            available.addAll(configTeams);
        }
        if (available.isEmpty()) {
            available.addAll(Arrays.asList(GameTeam.values()));
        }
        return available;
    }

    public void ensureTeamSpawn(GameTeam team) {
        if (team == null) return;
        if (teamSpawns.containsKey(team) && teamSpawns.get(team) != null) return;
        if (currentZoneCenter != null && currentZoneCenter.getWorld() != null) {
            BlockStorage bs = plugin.getBlockListener() != null ? plugin.getBlockListener().getBlockStorage() : null;
            if (bs != null && currentZoneBounds != null) {
                List<Location> spawns = bs.getSpawnBlocksInZone(currentZoneBounds);
                if (!spawns.isEmpty()) {
                    Location best = null;
                    for (Location s : spawns) {
                        boolean used = false;
                        for (Location u : teamSpawns.values()) {
                            if (u != null && u.getBlockX() == s.getBlockX()
                                    && u.getBlockY() == s.getBlockY()
                                    && u.getBlockZ() == s.getBlockZ()) {
                                used = true;
                                break;
                            }
                        }
                        if (!used) {
                            best = s;
                            break;
                        }
                    }
                    if (best == null) best = spawns.get(RANDOM.nextInt(spawns.size()));
                    Location assigned = best.clone().add(0.5, 1.0, 0.5);
                    SpawnManager.faceLocation(assigned, currentZoneCenter);
                    teamSpawns.put(team, assigned);
                    return;
                }
            }
            Location fallback = currentZoneCenter.clone().add(0.5, 1.0, 0.5);
            teamSpawns.put(team, fallback);
        }
    }

    public GameTeam findSmallestTeam() {
        Set<GameTeam> available = getAvailableTeams();
        int minCount = Integer.MAX_VALUE;
        List<GameTeam> candidates = new ArrayList<>();
        for (GameTeam team : available) {
            int count = plugin.getTeamManager().getPlayerCount(team);
            if (count < minCount) {
                minCount = count;
                candidates.clear();
                candidates.add(team);
            } else if (count == minCount) {
                candidates.add(team);
            }
        }
        if (candidates.isEmpty()) return GameTeam.BLUE;
        return candidates.get(RANDOM.nextInt(candidates.size()));
    }

    public void markPendingCardJoiner(UUID uuid, boolean returning) {
        pendingCardJoiners.add(uuid);
        if (returning) returningJoiners.add(uuid); else returningJoiners.remove(uuid);
    }

    public void removePendingCardJoiner(UUID uuid) {
        pendingCardJoiners.remove(uuid);
        returningJoiners.remove(uuid);
    }

    public boolean isPendingCardJoiner(UUID uuid) {
        return pendingCardJoiners.contains(uuid);
    }

    public boolean isReturningJoiner(UUID uuid) {
        return returningJoiners.contains(uuid);
    }

    public Location getLobbySpawn() {
        if (plugin.getBlockListener() != null && plugin.getBlockListener().getBlockStorage() != null) {
            Location lobby = plugin.getBlockListener().getBlockStorage().getLobbyBlock();
            if (lobby != null) return getGroundLocation(lobby);
        }
        return null;
    }

    public void showNameTagsInGame() {
        refreshTeamScoreboards();
        if (tabCompat.isActive()) {
            for (Player p : plugin.getServer().getOnlinePlayers()) {
                GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
                boolean isBot = (plugin.getBotManager() != null && plugin.getBotManager().getBot(p.getName()) != null);
                if ((team != null && plugin.getRoundsConfig().isColorNicknames()) || isBot) {
                    updateColoredName(p, team);
                } else {
                    tabCompat.resetName(p);
                }
            }
            updateTeamNametagVisibility();
        } else {
            for (Player p : plugin.getServer().getOnlinePlayers()) {
                updateColoredName(p, plugin.getTeamManager().getPlayerTeam(p.getUniqueId()));
            }
        }
    }

    public void updateAllPlayerNametags() {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            GameTeam team = plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            boolean isBot = (plugin.getBotManager() != null && plugin.getBotManager().getBot(p.getName()) != null);
            if (team != null || isBot) {
                updateColoredName(p, team);
            }
        }
    }

    public void updateTeamNametagVisibility() {
        if (!isGameStarted() && !isGameActive()) {
            if (tabCompat.isActive()) {
                tabCompat.resetAllNametagVisibilities();
            }
            return;
        }
        if (!tabCompat.isActive()) return;

        List<? extends Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        for (Player target : players) {
            for (Player viewer : players) {
                if (target.equals(viewer)) continue;
                // Only send nametag visibility packets to real players who actually have client viewports!
                if (plugin.getBotManager() != null && plugin.getBotManager().getBot(viewer.getName()) != null) continue;

                boolean isSpectator = (viewer.getGameMode() == GameMode.SPECTATOR || deadPlayers.contains(viewer.getUniqueId()));
                boolean isTeammate = RoundsEntities.isTeammate(target.getUniqueId(), viewer.getUniqueId());

                if (isSpectator || isTeammate) {
                    tabCompat.showNametagTo(target, viewer);
                } else {
                    tabCompat.hideNametagFrom(target, viewer);
                }
            }
        }
    }

    public static int getHeartCount(Player p) {
        return Math.max(0, (int) Math.ceil(p.getHealth() / 2.0));
    }

    /** Current health rendered as a heart count, e.g. {@code 10♥} (used in TAB). */
    public static String formatHearts(Player p) {
        return getHeartCount(p) + "\u2665";
    }

    /** Current health as a plain heart count without the symbol, e.g. {@code 10}. */
    public static String formatHeartCount(Player p) {
        return String.valueOf(getHeartCount(p));
    }

    private String heartsPrefix(ChatColor color, Player p) {
        return color + "" + getHeartCount(p) + "\u2665 " + color;
    }

    private void updateColoredName(Player p, GameTeam team) {
        FakeBot bot = (plugin.getBotManager() != null) ? plugin.getBotManager().getBot(p.getName()) : null;
        ChatColor c = (team != null) ? team.getColor() : (bot != null && bot.getAssignedTeam() != null ? bot.getAssignedTeam().getColor() : ChatColor.GRAY);
        String prefix = (team != null || bot != null) ? heartsPrefix(c, p) : "";
        String suffix = (bot != null) ? " " + c + "§l[L" + bot.getLevel() + "]" : "";

        if (tabCompat.isActive()) {
            int ping = 0;
            try { ping = p.getPing(); } catch (Throwable ignored) {}
            if (team != null || bot != null) {
                tabCompat.setColoredName(p, c, prefix, suffix);
                tabCompat.setPlayerPing(p, ping, c + String.valueOf(ping) + " ms");
            } else {
                tabCompat.resetName(p);
                tabCompat.setPlayerPing(p, ping, String.valueOf(ping) + " ms");
            }
        }
        if (team != null || bot != null) {
            p.setPlayerListName(prefix + p.getName() + suffix);
        } else {
            p.setPlayerListName(p.getName());
        }

        Scoreboard mainSb = Bukkit.getScoreboardManager().getMainScoreboard();
        org.bukkit.scoreboard.Team t = mainSb.getEntryTeam(p.getName());
        if (t != null) {
            t.setPrefix(prefix);
            t.setSuffix(suffix);
        }
        for (Scoreboard psb : playerScoreboards.values()) {
            org.bukkit.scoreboard.Team pt = psb.getEntryTeam(p.getName());
            if (pt != null) {
                pt.setPrefix(prefix);
                pt.setSuffix(suffix);
            }
        }
    }

    public void restoreNameTags() {
        refreshTeamScoreboards();
        if (tabCompat.isActive()) {
            tabCompat.resetAllNametagVisibilities();
            for (Player p : plugin.getServer().getOnlinePlayers()) {
                tabCompat.showNametag(p);
                updateColoredName(p, plugin.getTeamManager().getPlayerTeam(p.getUniqueId()));
            }
            return;
        }
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            updateColoredName(p, plugin.getTeamManager().getPlayerTeam(p.getUniqueId()));
        }
    }

    public void applyTeamColor(Player player) {
        applyTeamColor(player, true);
    }

    public void applyTeamColor(Player player, boolean refreshScoreboard) {
        if (!plugin.getRoundsConfig().isColorNicknames()) return;
        updateColoredName(player, plugin.getTeamManager().getPlayerTeam(player.getUniqueId()));
        if (refreshScoreboard) {
            refreshTeamScoreboards();
        }
    }

    public void resetAllNameColors() {
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            p.setPlayerListName(p.getName());
            if (tabCompat.isActive()) {
                tabCompat.resetName(p);
                tabCompat.showNametag(p);
            }
        }
        Scoreboard mainSb = Bukkit.getScoreboardManager().getMainScoreboard();
        for (org.bukkit.scoreboard.Team t : new ArrayList<>(mainSb.getTeams())) {
            if (t.getName().startsWith("rounds_") || t.getName().startsWith("rb_") || t.getName().startsWith("rp_")) {
                t.unregister();
            }
        }
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            Scoreboard pSb = p.getScoreboard();
            if (pSb != null && !pSb.equals(mainSb)) {
                for (org.bukkit.scoreboard.Team t : new ArrayList<>(pSb.getTeams())) {
                    if (t.getName().startsWith("rounds_") || t.getName().startsWith("rb_") || t.getName().startsWith("rp_")) {
                        t.unregister();
                    }
                }
            }
        }
    }

    public void setupTeamsOnScoreboard(Scoreboard sb) {
        setupTeamsOnScoreboard(sb, null);
    }

    public void setupTeamsOnScoreboard(Scoreboard sb, Player viewer) {
        if (sb == null) return;
        boolean gameRunning = isGameStarted() || isGameActive();
        boolean isViewerSpectator = viewer != null && (viewer.getGameMode() == GameMode.SPECTATOR || deadPlayers.contains(viewer.getUniqueId()));

        for (GameTeam gt : GameTeam.values()) {
            String teamName = "rounds_" + gt.name().toLowerCase();
            org.bukkit.scoreboard.Team team = sb.getTeam(teamName);
            if (team == null) {
                team = sb.registerNewTeam(teamName);
            }
            team.setColor(gt.getColor());
            if (plugin.getRoundsConfig().isColorNicknames()) {
                team.setPrefix(gt.getColor().toString());
            }
            team.setOption(org.bukkit.scoreboard.Team.Option.NAME_TAG_VISIBILITY, gameRunning
                    ? org.bukkit.scoreboard.Team.OptionStatus.FOR_OWN_TEAM
                    : org.bukkit.scoreboard.Team.OptionStatus.ALWAYS);
        }
        org.bukkit.scoreboard.Team noTeam = sb.getTeam("rounds_noteam");
        if (noTeam != null) noTeam.unregister();

        for (Player p : plugin.getServer().getOnlinePlayers()) {
            FakeBot bot = (plugin.getBotManager() != null) ? plugin.getBotManager().getBot(p.getName()) : null;
            GameTeam pTeam = (bot != null) ? bot.getAssignedTeam() : plugin.getTeamManager().getPlayerTeam(p.getUniqueId());
            if (pTeam == null && bot == null) continue;

            String targetTeamName = (bot != null) ? "rb_" + p.getName().toLowerCase() : "rp_" + p.getName().toLowerCase();
            org.bukkit.scoreboard.Team targetTeam = sb.getTeam(targetTeamName);
            if (targetTeam == null) {
                targetTeam = sb.registerNewTeam(targetTeamName);
            }

            ChatColor c = (pTeam != null) ? pTeam.getColor() : ChatColor.GRAY;
            int hearts = getHeartCount(p);
            String prefix = c + "" + hearts + "\u2665 " + c;
            String suffix = (bot != null) ? " " + c + "§l[L" + bot.getLevel() + "]" : "";

            org.bukkit.scoreboard.Team.OptionStatus targetVis;
            if (!gameRunning) {
                targetVis = org.bukkit.scoreboard.Team.OptionStatus.ALWAYS;
            } else if (viewer == null) {
                targetVis = org.bukkit.scoreboard.Team.OptionStatus.FOR_OWN_TEAM;
            } else if (isViewerSpectator || RoundsEntities.isTeammate(p.getUniqueId(), viewer.getUniqueId())) {
                targetVis = org.bukkit.scoreboard.Team.OptionStatus.ALWAYS;
            } else {
                targetVis = org.bukkit.scoreboard.Team.OptionStatus.NEVER;
            }

            targetTeam.setColor(c);
            targetTeam.setPrefix(prefix);
            targetTeam.setSuffix(suffix);
            targetTeam.setOption(org.bukkit.scoreboard.Team.Option.NAME_TAG_VISIBILITY, targetVis);
            targetTeam.setOption(org.bukkit.scoreboard.Team.Option.COLLISION_RULE, org.bukkit.scoreboard.Team.OptionStatus.NEVER);
            targetTeam.setAllowFriendlyFire(false);

            if (!targetTeam.hasEntry(p.getName())) {
                org.bukkit.scoreboard.Team current = sb.getEntryTeam(p.getName());
                if (current != null && !current.equals(targetTeam)) {
                    current.removeEntry(p.getName());
                }
                targetTeam.addEntry(p.getName());
            }
        }
    }

    public void refreshTeamScoreboards() {
        Scoreboard mainSb = Bukkit.getScoreboardManager().getMainScoreboard();
        setupTeamsOnScoreboard(mainSb, null);
        for (Map.Entry<UUID, Scoreboard> entry : playerScoreboards.entrySet()) {
            Scoreboard sb = entry.getValue();
            if (sb != null && !sb.equals(mainSb)) {
                Player p = Bukkit.getPlayer(entry.getKey());
                if (p != null && p.isOnline()) {
                    setupTeamsOnScoreboard(sb, p);
                }
            }
        }
    }

    private final Set<UUID> playersWithSpectatorGlow = new HashSet<>();

    @EventHandler
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        if (event.getNewGameMode() == GameMode.SPECTATOR) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                updateSpectatorGlow();
                updateTeamNametagVisibility();
                refreshTeamScoreboards();
            });
        } else {
            clearSpectatorGlow(event.getPlayer());
            playersWithSpectatorGlow.remove(event.getPlayer().getUniqueId());
            Bukkit.getScheduler().runTask(plugin, () -> {
                updateTeamNametagVisibility();
                refreshTeamScoreboards();
            });
        }
    }

    public void updateSpectatorGlow() {
        if (!isGameStarted() && !isGameActive()) return;

        // Auto-clear glow for anyone who is no longer a spectator
        Iterator<UUID> it = playersWithSpectatorGlow.iterator();
        while (it.hasNext()) {
            UUID id = it.next();
            Player p = Bukkit.getPlayer(id);
            if (p == null || !p.isOnline() || p.getGameMode() != GameMode.SPECTATOR) {
                if (p != null && p.isOnline()) {
                    clearSpectatorGlow(p);
                }
                it.remove();
            }
        }

        List<Player> spectators = new ArrayList<>();
        List<Player> livingPlayers = new ArrayList<>();

        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getGameMode() == GameMode.SPECTATOR) {
                spectators.add(p);
            } else if (!p.isDead() && plugin.getTeamManager().getPlayerTeam(p.getUniqueId()) != null) {
                livingPlayers.add(p);
            }
        }

        if (spectators.isEmpty() || livingPlayers.isEmpty()) return;

        NmsBridge bridge = plugin.getNmsBridge();
        if (bridge == null) return;

        for (Player target : livingPlayers) {
            byte flags = getEntitySharedFlags(target, true);

            for (Player spectator : spectators) {
                bridge.sendEntityFlags(spectator, target, flags);
                playersWithSpectatorGlow.add(spectator.getUniqueId());
            }
        }
    }

    public void clearSpectatorGlow(Player formerSpectator) {
        if (formerSpectator == null) return;

        NmsBridge bridge = plugin.getNmsBridge();
        if (bridge == null) return;

        for (Player target : Bukkit.getOnlinePlayers()) {
            if (target.equals(formerSpectator)) continue;
            boolean hasCardGlow = target.hasPotionEffect(PotionEffectType.GLOWING);
            byte flags = getEntitySharedFlags(target, hasCardGlow);
            bridge.sendEntityFlags(formerSpectator, target, flags);
        }
    }

    public byte getEntitySharedFlags(Player target, boolean glow) {
        byte flags = 0;
        if (target.getFireTicks() > 0) flags |= 0x01;
        if (target.isSneaking()) flags |= 0x02;
        if (target.isSprinting()) flags |= 0x08;
        if (target.isSwimming()) flags |= 0x10;
        if (target.isInvisible()) flags |= 0x20;
        if (glow) flags |= 0x40;
        if (target.isGliding()) flags |= 0x80;
        return flags;
    }

    public void clearAllSpectatorGlow() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            clearSpectatorGlow(p);
        }
        playersWithSpectatorGlow.clear();
    }

    private void saveState() {
        if (state == GameState.WAITING) {
            stateManager.clear();
        } else {
            stateManager.save(this);
        }
    }

    public void restoreGame() {
        SavedState saved = stateManager.load();
        if (saved == null) return;

        state = saved.state;
        gameActive = state != GameState.WAITING;
        currentRound = saved.currentRound;
        roundsToWin = saved.roundsToWin;
        losingTeams.addAll(saved.lastLosers);
        deadPlayers.addAll(saved.deadPlayers);

        for (Map.Entry<GameTeam, Integer> entry : saved.wins.entrySet()) {
            for (int i = 0; i < entry.getValue(); i++) {
                plugin.getTeamManager().addWin(entry.getKey());
            }
        }

        plugin.getLogger().info("Restored game state: " + state.name() + " round " + currentRound);

        updateScoreboard();
        startGameTick();

        Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> {
            for (UUID uuid : plugin.getPlayerDataManager().getActivePlayers()) {
                Player player = Bukkit.getPlayer(uuid);
                if (player == null || !player.isOnline()) continue;

                PlayerDataManager.SavedPlayerData playerSaved =
                    plugin.getPlayerDataManager().loadPlayerFullData(uuid);
                if (playerSaved == null) continue;

                if (playerSaved.team != null) {
                    plugin.getTeamManager().joinTeam(uuid, playerSaved.team);
                }

                plugin.getPlayerDataManager().applySavedData(uuid, playerSaved);
                if (state != GameState.WAITING && state != GameState.GAME_END) {
                    applyNightVision(player);
                }
                if (state == GameState.CARDS) {
                    plugin.getCardManager().restorePendingPick(uuid, playerSaved.pendingCardIds);
                } else {
                    plugin.getCardManager().cleanupPlayer(uuid);
                    plugin.getCardDisplay().cleanupPlayer(uuid);
                }

                if (state == GameState.PLAYING) {
                    giveGun(player);
                    applyPlayerHP(player);
                    player.setGameMode(GameMode.ADVENTURE);
                } else if (state == GameState.CARDS) {
                    player.setGameMode(GameMode.ADVENTURE);
                }
            }
            updateScoreboard();
        }, 5L);
    }

    // ===== Built-in Scoreboard =====
    private final Map<UUID, Scoreboard> playerScoreboards = new HashMap<>();
    private final Map<UUID, String> lastScoreboardRender = new HashMap<>();
    private final Map<UUID, String> playerObjTracker = new HashMap<>();
    private int scoreboardTaskId = -1;
    private boolean forceScoreboardPreview = false;

    public void startScoreboardTask() {
        if (scoreboardTaskId != -1) {
            Bukkit.getScheduler().cancelTask(scoreboardTaskId);
        }
        scoreboardTaskId = Bukkit.getScheduler().scheduleSyncRepeatingTask(plugin, this::scoreboardTick, 20L, 20L);
    }

    public void stopScoreboardTask() {
        if (scoreboardTaskId != -1) {
            Bukkit.getScheduler().cancelTask(scoreboardTaskId);
            scoreboardTaskId = -1;
        }
    }

    public boolean shouldShowBuiltinScoreboard() {
        if (!plugin.getRoundsConfig().isBuiltinScoreboard()) return false;
        org.bukkit.plugin.Plugin tab = Bukkit.getPluginManager().getPlugin("TAB");
        if (tab != null && tab.isEnabled()) return false;
        return true;
    }

    public boolean isScoreboardActive() {
        return shouldShowBuiltinScoreboard();
    }

    public void setForceScoreboardPreview(boolean force) {
        this.forceScoreboardPreview = force;
    }

    public void scoreboardTick() {
        if (!isScoreboardActive()) {
            if (!playerScoreboards.isEmpty()) {
                removeScoreboard();
            }
            return;
        }
        updateScoreboard();
    }

    public void updateScoreboard() {
        if (!isScoreboardActive()) return;
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (plugin.getBotManager() != null && plugin.getBotManager().getBot(p.getName()) != null) continue;
            buildScoreboard(p);
        }
    }

    public void buildScoreboard(Player player) {
        if (!isScoreboardActive()) return;
        if (player == null || !player.isOnline()) return;
        if (plugin.getBotManager() != null && plugin.getBotManager().getBot(player.getName()) != null) return;

        Scoreboard sb = playerScoreboards.computeIfAbsent(player.getUniqueId(),
                k -> Objects.requireNonNull(Bukkit.getScoreboardManager()).getNewScoreboard());

        long sec = System.currentTimeMillis() / 1000L;
        int page = (int) ((sec / 5) % 2); // 0 = Game, 1 = Stats

        String title;
        List<String> lines = new ArrayList<>();

        if (page == 0) {
            String cfgTitle = plugin.getRoundsConfig().getBuiltinScoreboardTitle();
            title = (cfgTitle != null && !cfgTitle.isEmpty() && !cfgTitle.equalsIgnoreCase("&6&lROUNDS"))
                    ? ChatColor.translateAlternateColorCodes('&', cfgTitle)
                    : Messages.get("scoreboard.game-title");
            lines.add("\u00A77\u00A7m════════");

            GameTeam myTeam = plugin.getTeamManager().getPlayerTeam(player.getUniqueId());
            String teamPart = (myTeam != null)
                    ? myTeam.getColor() + Messages.raw("team." + myTeam.name().toLowerCase())
                    : Messages.raw("team.none");
            lines.add(" \u00A7f" + Messages.raw("scoreboard.you") + ": " + teamPart);
            lines.add(" ");
            lines.add("     \u00A7f" + Messages.raw("scoreboard.wins") + "  ");
            lines.add(" \u00A7b" + Messages.raw("team.blue") + ": \u00A7b" + (int) plugin.getTeamManager().getWins(GameTeam.BLUE));
            lines.add(" \u00A7c" + Messages.raw("team.red") + ": \u00A7c" + (int) plugin.getTeamManager().getWins(GameTeam.RED));
            lines.add(" \u00A7e" + Messages.raw("team.yellow") + ": \u00A7e" + (int) plugin.getTeamManager().getWins(GameTeam.YELLOW));
            lines.add(" \u00A7a" + Messages.raw("team.green") + ": \u00A7a" + (int) plugin.getTeamManager().getWins(GameTeam.GREEN));
            lines.add("\u00A77\u00A7m════════\u00A7r");
        } else {
            String cfgStatsTitle = plugin.getRoundsConfig().getBuiltinScoreboardStatsTitle();
            title = (cfgStatsTitle != null && !cfgStatsTitle.isEmpty() && !cfgStatsTitle.equalsIgnoreCase("&b&lМои статы"))
                    ? ChatColor.translateAlternateColorCodes('&', cfgStatsTitle)
                    : Messages.get("scoreboard.stats-title");
            lines.add("\u00A77\u00A7m════════");

            PlayerData data = plugin.getPlayerDataManager().getData(player.getUniqueId());
            String statHp = (player.isValid() && player.getHealth() > 0)
                    ? formatHeartCount(player)
                    : (data != null ? String.valueOf((int) Math.round(data.hp / 2.0)) : "10");
            String statDmg = (data != null) ? formatStat(data.getEffectiveDamage(player)) : "1";
            String statCards = (data != null && data.getOwnedCards() != null)
                    ? String.valueOf(data.getOwnedCards().size()) : "0";
            String statBullets = (data != null) ? formatStat(data.bullets) : "1";
            String statMaxAmmo = (data != null) ? formatStat(data.maxAmmo) : "3";

            lines.add(" \u00A7f" + Messages.raw("scoreboard.stat-hp") + ": \u00A7a" + statHp);
            lines.add(" \u00A7f" + Messages.raw("scoreboard.stat-dmg") + ": \u00A7c" + statDmg);
            lines.add(" \u00A7f" + Messages.raw("scoreboard.stat-cards") + ": \u00A7d" + statCards);
            lines.add(" \u00A7f" + Messages.raw("scoreboard.stat-bullets") + ": \u00A76" + statBullets);
            lines.add(" \u00A7f" + Messages.raw("scoreboard.stat-max-ammo") + ": \u00A7e" + statMaxAmmo);
            lines.add("\u00A77\u00A7m════════\u00A7r");
        }

        // PlaceholderAPI expansion support if installed (graceful native fallback if absent)
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            try {
                Class<?> papiClass = Class.forName("me.clip.placeholderapi.PlaceholderAPI");
                java.lang.reflect.Method setPlaceholders = papiClass.getMethod("setPlaceholders", Player.class, String.class);
                for (int i = 0; i < lines.size(); i++) {
                    lines.set(i, (String) setPlaceholders.invoke(null, player, lines.get(i)));
                }
            } catch (Throwable ignored) {}
        }

        String contentHash = title + "::" + String.join(";", lines);
        if (contentHash.equals(lastScoreboardRender.get(player.getUniqueId()))) {
            if (player.getScoreboard() != sb) {
                player.setScoreboard(sb);
            }
            return;
        }
        lastScoreboardRender.put(player.getUniqueId(), contentHash);

        String curObj = playerObjTracker.getOrDefault(player.getUniqueId(), "r_obj_b");
        String nextObjName = curObj.equals("r_obj_a") ? "r_obj_b" : "r_obj_a";

        Objective nextObj = sb.getObjective(nextObjName);
        if (nextObj != null) nextObj.unregister();

        nextObj = sb.registerNewObjective(nextObjName, Criteria.DUMMY, title);

        // Reflection for Paper 1.20.5+ blank number format
        try {
            Class<?> nfClass = Class.forName("io.papermc.paper.scoreboard.numbers.NumberFormat");
            java.lang.reflect.Method blankMethod = nfClass.getMethod("blank");
            Object blank = blankMethod.invoke(null);
            java.lang.reflect.Method setNf = nextObj.getClass().getMethod("numberFormat", nfClass);
            setNf.invoke(nextObj, blank);
        } catch (Throwable ignored) {}

        int score = lines.size();
        for (String line : lines) {
            nextObj.getScore(line).setScore(score--);
        }

        nextObj.setDisplaySlot(DisplaySlot.SIDEBAR);

        Objective oldObj = sb.getObjective(curObj);
        if (oldObj != null) oldObj.unregister();

        playerObjTracker.put(player.getUniqueId(), nextObjName);

        setupTeamsOnScoreboard(sb, player);
        if (player.getScoreboard() != sb) {
            player.setScoreboard(sb);
        }
    }

    private static String formatStat(double v) {
        if (v == Math.floor(v) && !Double.isInfinite(v)) {
            return String.valueOf((long) v);
        }
        return String.format(Locale.US, "%.1f", v);
    }

    public void onPlayerQuit(UUID uuid) {
        playerScoreboards.remove(uuid);
        lastScoreboardRender.remove(uuid);
        playerObjTracker.remove(uuid);
        deadPlayers.remove(uuid);
        syncedHearts.remove(uuid);
        playersWithSpectatorGlow.remove(uuid);
        abyssalLastLocations.remove(uuid);
        lastSilenceAuraTime.remove(uuid);
        highlightGlowUntil.remove(uuid);
        wrongMapTasks.remove(uuid);
        lastWrongMapCheckTime.remove(uuid);
        lastWrongMapResult.remove(uuid);
        chameleonLastLoc.remove(uuid);
        chameleonStillTicks.remove(uuid);
        hiddenInvisibleShields.remove(uuid);
        pendingCardJoiners.remove(uuid);
        returningJoiners.remove(uuid);
        if (autoDeathBossBar != null) {
            Player qp = Bukkit.getPlayer(uuid);
            if (qp != null) autoDeathBossBar.removePlayer(qp);
        }
    }

    public void removeScoreboard() {
        for (Scoreboard sb : playerScoreboards.values()) {
            Scoreboard empty = Bukkit.getScoreboardManager().getNewScoreboard();
            for (Player p : plugin.getServer().getOnlinePlayers()) {
                if (p.getScoreboard() == sb) p.setScoreboard(empty);
            }
        }
        playerScoreboards.clear();
        lastScoreboardRender.clear();
        playerObjTracker.clear();
    }
}
