package com.rounds.bot;

import com.rounds.RoundsPlugin;
import com.rounds.blocks.BlockListener;
import com.rounds.entity.RoundsEntities;
import com.rounds.game.GameManager;
import com.rounds.nms.NmsPlayerHandle;
import com.rounds.player.PlayerData;
import com.rounds.teams.TeamManager.GameTeam;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scoreboard.Team;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public class BotAI extends BukkitRunnable {

    public enum CombatTactic {
        RUSH,
        RETREAT,
        STRAFE,
        SNIPE,
        SHIELD,
        BALANCED
    }

    public enum BotPlaystyle {
        AGGRESSIVE_FLANKER,
        TACTICAL_SNIPER,
        DEFENSIVE_TURTLE,
        ERRATIC_BRAWLER
    }

    public static final double MAX_VISION_DISTANCE_SQ = 3600.0; // 60 * 60 (covers entire arena)
    public static final double PROXIMITY_HEARING_DISTANCE_SQ = 6.25; // 2.5 * 2.5
    public static final double FOV_HALF_ANGLE_DEG = 70.0; // 140 degree FOV cone
    public static final double LOW_HEALTH_COVER_THRESHOLD = 0.20; // 20% HP (user requested: 15-20%)
    public static final int PURSUIT_TIMEOUT_TICKS = 120; // 6 seconds pursuit timeout

    private final FakeBot bot;
    private BotPlaystyle playstyle = BotPlaystyle.AGGRESSIVE_FLANKER;
    private boolean manualPlaystyle = false;
    private int tickCount = 0;
    private int strafeDir = 1;
    private double currentStrafeVal = 0.0;
    private int dirTicks = 0;
    private int shootCooldown = 0;
    private int padCooldown = 100;
    private int tacticalJumpCooldown = 0;
    private int coverSearchCooldown = 0;
    private int coverSeekTicks = 0;
    private int holdTicks = 0;
    private int holdCooldown = 0;
    private int coverCacheTicks = 0;
    private double coverNodes8m = 0.0;
    private double nearestCoverM = 16.0;

    // Realistic Vision and Pursuit Tracking (No wallhacks)
    private LivingEntity currentTarget = null;
    private Location lastKnownTargetLoc = null;
    private int searchTicks = 0;
    private float searchScanYaw = 0f;
    private boolean isPursuing = false;

    // Smart Tactical Behaviors (Incoming Fire Reaction, Cover Seeking, Ambush Trap)
    private long lastAttackedTime = 0;
    private Location coverLoc = null;
    private boolean isSeekingCover = false;
    private boolean isAmbushing = false;
    private int ambushTicks = 0;
    private float ambushAimYaw = 0f;

    // Patrol exploration navigation
    private float patrolHeading = Float.NaN;
    private int patrolStuckTicks = 0;
    private Location lastPatrolPos = null;

    // Round start warmup reaction delay
    private int roundWarmupTicks = 0;
    private int reactionTicks = 0;
    private CombatTactic activeTactic = CombatTactic.BALANCED;
    private int lastTacticChangeTick = -100;

    // Corridor cul-de-sac & ping-pong wall escape
    private int consecutiveBounces = 0;
    private float lastTurnSign = 0f;
    private float wallDetourSign = 0f;
    private int lockedHeadingTicks = 0;

    // Red Rooms & Pockets: enclosed spaces (1x1 alcoves, 3x3 to 5x5 rooms) marked as red
    private static class RedZone {
        final int x, y, z;
        final double radius;
        long expireTick;

        RedZone(int x, int y, int z, double radius, long expireTick) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.radius = radius;
            this.expireTick = expireTick;
        }

        boolean contains(Location loc) {
            if (loc == null) return false;
            double dx = loc.getX() - (x + 0.5);
            double dy = Math.abs(loc.getY() - y);
            double dz = loc.getZ() - (z + 0.5);
            return (dy <= 3.5) && (dx * dx + dz * dz <= radius * radius);
        }

        double distanceSq(Location loc) {
            if (loc == null) return Double.MAX_VALUE;
            double dx = loc.getX() - (x + 0.5);
            double dz = loc.getZ() - (z + 0.5);
            return dx * dx + dz * dz;
        }
    }

    private final List<RedZone> redZones = new ArrayList<>();

    public void markRedZone(Location loc, double radius, int durationTicks) {
        if (loc == null) return;
        redZones.removeIf(z -> z.expireTick <= tickCount);
        for (RedZone z : redZones) {
            if (z.contains(loc)) {
                z.expireTick = Math.max(z.expireTick, tickCount + durationTicks);
                return;
            }
        }
        redZones.add(new RedZone(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), radius, tickCount + durationTicks));
        penalizePath(loc, 6);
    }

    public boolean isInsideOrHeadingTowardsRedZone(Location from, float heading, double dist) {
        if (redZones.isEmpty()) return false;
        // Bypassed if actively pursuing or fighting an enemy (only enter for important reasons)
        if (currentTarget != null) return false;

        redZones.removeIf(z -> z.expireTick <= tickCount);
        double rad = Math.toRadians(-heading);
        Location testLoc = from.clone().add(Math.sin(rad) * dist, 0, Math.cos(rad) * dist);
        for (RedZone z : redZones) {
            if (z.contains(testLoc)) {
                // If bot is already inside this red zone, allow movement if moving AWAY from center towards exit
                if (z.contains(from)) {
                    double distFromSq = z.distanceSq(from);
                    double distTestSq = z.distanceSq(testLoc);
                    if (distTestSq >= distFromSq) {
                        continue; // Moving away from center towards exit: allow escape!
                    }
                }
                return true; // Heading into or deeper into red zone: block!
            }
        }
        return false;
    }

    private boolean isNodeInRedZone(Location nodeLoc) {
        if (nodeLoc == null || redZones.isEmpty()) return false;
        for (RedZone z : redZones) {
            if (z.contains(nodeLoc)) return true;
        }
        return false;
    }

    /**
     * Detects if the bot is inside a 1x1x1 alcove / pocket with only one exit side.
     * Returns the exit heading towards the open side, or Float.NaN if not in a 1x1 pocket.
     */
    private float checkSinglePocketEscape(Location loc) {
        if (loc == null || loc.getWorld() == null) return Float.NaN;
        World w = loc.getWorld();
        int bx = loc.getBlockX();
        int by = loc.getBlockY();
        int bz = loc.getBlockZ();

        // 4 cardinal horizontal neighbors around the block:
        // South (+Z, 0 deg), West (-X, 90 deg), North (-Z, 180 deg), East (+X, 270 deg)
        int[][] dirs = new int[][]{
            {0, 1, 0},     // South, 0 deg
            {-1, 0, 90},   // West, 90 deg
            {0, -1, 180},  // North, 180 deg
            {1, 0, 270}    // East, 270 deg
        };

        int blockedCount = 0;
        float openHeading = Float.NaN;

        for (int[] d : dirs) {
            boolean feetSolid = w.getBlockAt(bx + d[0], by, bz + d[1]).getType().isSolid();
            boolean bodySolid = w.getBlockAt(bx + d[0], by + 1, bz + d[1]).getType().isSolid();
            if (feetSolid || bodySolid) {
                blockedCount++;
            } else {
                openHeading = (float) d[2];
            }
        }

        if (blockedCount == 3 && !Float.isNaN(openHeading)) {
            return openHeading;
        }
        return Float.NaN;
    }

    /**
     * Detects if a heading points directly into an inside corner seam between two connected solid blocks.
     */
    private boolean isInsideCorner(Location loc, float testHeading) {
        if (loc == null || loc.getWorld() == null) return false;
        World w = loc.getWorld();
        double rad = Math.toRadians(-testHeading);
        double dx = Math.sin(rad) * 0.9;
        double dz = Math.cos(rad) * 0.9;
        double perpX = Math.cos(rad) * 0.45;
        double perpZ = -Math.sin(rad) * 0.45;

        int by = loc.getBlockY() + 1;
        boolean flank1 = w.getBlockAt((int) Math.floor(loc.getX() + dx - perpX), by, (int) Math.floor(loc.getZ() + dz - perpZ)).getType().isSolid();
        boolean flank2 = w.getBlockAt((int) Math.floor(loc.getX() + dx + perpX), by, (int) Math.floor(loc.getZ() + dz + perpZ)).getType().isSolid();
        return flank1 && flank2;
    }

    /**
     * Checks if a forward direction is an ascending or descending staircase made of blocks.
     * Block stairs rise or fall by at most 1 block per ~0.7-1.1 horizontal blocks with clear headroom.
     */
    private boolean isBlockStaircase(Location start, float heading, double dist) {
        if (start == null || start.getWorld() == null || dist < 0.5) return false;
        World w = start.getWorld();
        double rad = Math.toRadians(-heading);
        double stepLen = 0.75;
        int steps = Math.max(1, (int) Math.round(dist / stepLen));

        int lastBlockY = start.getBlockY() - 1;
        if (start.getBlock().getType().isSolid()) {
            lastBlockY = start.getBlockY();
        }

        for (int i = 1; i <= steps; i++) {
            double curD = Math.min(dist, i * stepLen);
            double dx = Math.sin(rad) * curD;
            double dz = Math.cos(rad) * curD;
            int bx = (int) Math.floor(start.getX() + dx);
            int bz = (int) Math.floor(start.getZ() + dz);

            Integer foundStepY = null;
            for (int dy = 1; dy >= -2; dy--) {
                Block b = w.getBlockAt(bx, lastBlockY + dy, bz);
                if (b.getType().isSolid()) {
                    foundStepY = lastBlockY + dy;
                    break;
                }
            }
            if (foundStepY == null) return false;

            int rise = foundStepY - lastBlockY;
            if (rise > 1 || rise < -2) return false;

            Block above1 = w.getBlockAt(bx, foundStepY + 1, bz);
            Block above2 = w.getBlockAt(bx, foundStepY + 2, bz);
            if (above1.getType().isSolid() || above2.getType().isSolid()) {
                return false;
            }

            lastBlockY = foundStepY;
        }
        return true;
    }

    // Room confinement & 2x2 doorway escape
    private Location roomAnchorLoc = null;
    private int roomConfinementTicks = 0;

    // Per-round unique navigation, gap jumping, and exploration memory
    private final Set<Long> visitedTerritory = new HashSet<>();
    private final Set<Long> blockedEdges = new HashSet<>();
    private final Set<Long> confirmedJumpGaps = new HashSet<>();
    private final Map<Long, Integer> pathReputation = new HashMap<>();
    private Location currentHuntTarget = null;
    private Location currentCorridorWaypoint = null;
    private int huntStuckTicks = 0;
    private int pursuitStuckTicks = 0;
    private Location lastHuntPos = null;

    // Spinning in place detection (circling within small radius)
    private Location spinAnchor = null;
    private int spinTicks = 0;
    private float spinAccumulatedAngle = 0f;
    private float spinLastYaw = 0f;

    public void penalizePath(Location loc, int amount) {
        if (loc == null) return;
        long cell = packCell(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
        pathReputation.merge(cell, -amount, Integer::sum);
    }

    // High-ground vantage hold & parkour stability
    private int highGroundHoldTicks = 0;
    private double lastGroundY = Double.NaN;

    // Optimized landing platform cache & room exit cooldown
    private Location cachedLandingPlatform = null;
    private int landingPlatformCacheTicks = 0;
    private int roomExitCooldown = 0;

    // AI LOD (Level of Detail) tick throttling for distant bots (> 35m)
    private int lodLevel = 1; // 1 = 20 TPS, 2 = 10 TPS, 3 = 7 TPS
    private int lodCheckTicks = 0;
    private double lastMoveX = 0.0;
    private double lastMoveZ = 0.0;

    // Individual patrol waypoint offset to diversify bot movement patterns
    private double personalOffsetX = ThreadLocalRandom.current().nextDouble(-15.0, 15.0);
    private double personalOffsetZ = ThreadLocalRandom.current().nextDouble(-15.0, 15.0);

    public BotAI(FakeBot bot) {
        this.bot = bot;
        this.padCooldown = 100;
    }

    public CombatProfile getProfile() {
        return CombatProfile.get(bot.getLevel(), playstyle);
    }

    public void onRoundStart() {
        bot.resetAttemptDecision();
        // Random start-of-round pad ban between 3s (60t) and 15s (300t), avg ~5s (100t)
        this.padCooldown = 60 + (int) (240.0 * Math.pow(ThreadLocalRandom.current().nextDouble(), 5.0));
        if (!manualPlaystyle) {
            this.playstyle = BotPlaystyle.values()[ThreadLocalRandom.current().nextInt(BotPlaystyle.values().length)];
        }
        this.roundWarmupTicks = ThreadLocalRandom.current().nextInt(4, 10); // 0.2 - 0.5s seamless reaction time
        this.tacticalJumpCooldown = 0;
        this.cachedLandingPlatform = null;
        this.landingPlatformCacheTicks = 0;
        this.roomExitCooldown = 0;
        this.lodLevel = 1;
        this.lodCheckTicks = 0;
        this.lastMoveX = 0.0;
        this.lastMoveZ = 0.0;

        // Waypoint positioning: prefer precomputed ArenaNavMesh nodes if available
        ArenaNavMesh mesh = bot.getManager() != null ? bot.getManager().getNavMesh() : null;
        Location center = bot.getPlugin() != null ? bot.getPlugin().getGameManager().getCurrentZoneCenter() : null;
        if (mesh != null && !mesh.isEmpty() && center != null) {
            ArenaNavMesh.NavNode node = (playstyle == BotPlaystyle.DEFENSIVE_TURTLE) ? mesh.getRandomCoverNode() : mesh.getRandomNode();
            if (node != null) {
                this.personalOffsetX = node.loc.getX() - center.getX();
                this.personalOffsetZ = node.loc.getZ() - center.getZ();
            }
        } else {
            // Differentiated patrol offsets fallback based on playstyle
            switch (playstyle) {
                case AGGRESSIVE_FLANKER -> {
                    double ang = ThreadLocalRandom.current().nextDouble(0, 2 * Math.PI);
                    double rad = ThreadLocalRandom.current().nextDouble(15.0, 22.0);
                    this.personalOffsetX = Math.cos(ang) * rad;
                    this.personalOffsetZ = Math.sin(ang) * rad;
                }
                case TACTICAL_SNIPER -> {
                    this.personalOffsetX = (ThreadLocalRandom.current().nextBoolean() ? 1 : -1) * ThreadLocalRandom.current().nextDouble(14.0, 20.0);
                    this.personalOffsetZ = (ThreadLocalRandom.current().nextBoolean() ? 1 : -1) * ThreadLocalRandom.current().nextDouble(14.0, 20.0);
                }
                case ERRATIC_BRAWLER -> {
                    this.personalOffsetX = ThreadLocalRandom.current().nextDouble(-10.0, 10.0);
                    this.personalOffsetZ = ThreadLocalRandom.current().nextDouble(-10.0, 10.0);
                }
                case DEFENSIVE_TURTLE -> {
                    this.personalOffsetX = ThreadLocalRandom.current().nextDouble(-12.0, 12.0);
                    this.personalOffsetZ = ThreadLocalRandom.current().nextDouble(-12.0, 12.0);
                }
            }
        }

        this.patrolHeading = Float.NaN;
        this.lockedHeadingTicks = 0;
        this.consecutiveBounces = 0;
        this.lastTurnSign = 0f;
        this.wallDetourSign = 0f;
        this.currentStrafeVal = 0.0;
        this.currentTarget = null;
        this.lastKnownTargetLoc = null;
        this.isPursuing = false;
        this.isSeekingCover = false;
        this.isAmbushing = false;
        this.ambushTicks = 0;
        this.ambushAimYaw = 0f;
        this.coverLoc = null;
        this.holdTicks = 0;
        this.holdCooldown = 0;
        this.coverCacheTicks = 0;

        // Clear unique per-round exploration, gaps, and routing map
        this.visitedTerritory.clear();
        this.blockedEdges.clear();
        this.confirmedJumpGaps.clear();
        this.pathReputation.clear();
        this.redZones.clear();
        this.spinAnchor = null;
        this.spinTicks = 0;
        this.spinAccumulatedAngle = 0f;
        this.spinLastYaw = 0f;
        this.currentHuntTarget = null;
        this.currentCorridorWaypoint = null;
        this.huntStuckTicks = 0;
        this.pursuitStuckTicks = 0;
        this.lastHuntPos = null;
        this.highGroundHoldTicks = 0;
        this.lastGroundY = Double.NaN;
    }

    public static long packCell(int blockX, int blockY, int blockZ) {
        return (((long) (blockX >> 2) & 0xFFFFFFL) << 40)
             | (((long) (blockY >> 2) & 0xFFFFL) << 24)
             | ((long) (blockZ >> 2) & 0xFFFFFFL);
    }

    public static long packCell(int blockX, int blockZ) {
        return packCell(blockX, 0, blockZ);
    }

    public static long packEdge(int x1, int z1, int x2, int z2) {
        long c1 = packCell(x1, z1);
        long c2 = packCell(x2, z2);
        return (c1 < c2) ? (c1 * 31L + c2) : (c2 * 31L + c1);
    }

    public void recordJumpGap(Location from, Location to) {
        if (from == null || to == null) return;
        long edge = packEdge(from.getBlockX(), from.getBlockZ(), to.getBlockX(), to.getBlockZ());
        confirmedJumpGaps.add(edge);
    }

    public boolean isKnownJumpGap(Location from, Location to) {
        if (from == null || to == null) return false;
        long edge = packEdge(from.getBlockX(), from.getBlockZ(), to.getBlockX(), to.getBlockZ());
        return confirmedJumpGaps.contains(edge);
    }

    public boolean isPadBanned() {
        return padCooldown > 0;
    }

    public void setPadCooldown(int ticks) {
        this.padCooldown = Math.max(this.padCooldown, ticks);
    }

    public BotPlaystyle getPlaystyle() {
        return playstyle;
    }

    public void setPlaystyle(BotPlaystyle playstyle) {
        if (playstyle != null) {
            this.playstyle = playstyle;
            this.manualPlaystyle = true;
        }
    }

    public LivingEntity getCurrentTarget() {
        return currentTarget;
    }

    public CombatTactic getActiveTactic() {
        return activeTactic;
    }

    public int getReactionTicks() {
        return reactionTicks;
    }

    public int getShootCooldown() {
        return shootCooldown;
    }

    public boolean isPursuing() {
        return isPursuing;
    }

    public boolean isSeekingCover() {
        return isSeekingCover;
    }

    public boolean isAmbushing() {
        return isAmbushing;
    }

    public Location getCoverLocation() {
        return coverLoc != null ? coverLoc.clone() : null;
    }

    public int getLodLevel() {
        return lodLevel;
    }

    private void updateTactic(CombatTactic next, String reason) {
        if (next == null || next == activeTactic) return;
        CombatTactic previous = activeTactic;
        activeTactic = next;
        if (bot != null && bot.getPlugin() != null && tickCount - lastTacticChangeTick >= 10) {
            lastTacticChangeTick = tickCount;
            bot.getPlugin().getTelemetry().onTacticChange(bot, previous.name(), next.name(), reason);
        }
    }

    public boolean canSeeTarget() {
        LivingEntity target = currentTarget;
        Player p = bot.getBukkitPlayer();
        return (target != null && p != null && canSee(p, target));
    }

    public double getDistanceToTarget() {
        LivingEntity target = currentTarget;
        Player p = bot.getBukkitPlayer();
        if (target == null || p == null) return -1.0;
        return p.getLocation().distance(target.getLocation());
    }

    public Location getLastKnownTargetLoc() {
        return lastKnownTargetLoc != null ? lastKnownTargetLoc.clone() : null;
    }

    private boolean isCombatAllowed() {
        RoundsPlugin plugin = bot.getPlugin();
        if (plugin == null) return true;
        if (plugin.getGameManager() != null && plugin.getGameManager().isPendingCardJoiner(bot.getBukkitPlayer().getUniqueId())) {
            return false;
        }
        if (plugin.getRoundsConfig().isFreeplay()) {
            return plugin.getGameManager().isGameStarted();
        }
        return plugin.getGameManager().getState() == GameManager.GameState.PLAYING;
    }

    public double getSmartBehaviorChance() {
        return getProfile().smartChance;
    }

    public double getPursuitChance() {
        return getProfile().pursuitChance;
    }

    public double getJumpErrorChance() {
        return getProfile().jumpErrorChance;
    }

    public double getLandingErrorChance() {
        return getProfile().landingErrorChance;
    }

    /**
     * AI Level of Detail (LOD) tick rate scaling:
     * When distant from enemies/opponents, throttles decision tickrate to 10 TPS, 7 TPS, or 5 TPS,
     * while physics and gravity (bot.moveRel) maintain full 20 FPS continuous fidelity.
     */
    private void updateLod(Player player) {
        if (lodCheckTicks > 0) {
            lodCheckTicks--;
            return;
        }
        lodCheckTicks = 10;

        // Active combat, flight, pursuit, or recent damage strictly enforces full 20 TPS fidelity (LOD 1)
        if (currentTarget != null || isPursuing || isSeekingCover || isAmbushing || bot.isAirborne()
                || (System.currentTimeMillis() - lastAttackedTime < 2500)) {
            lodLevel = 1;
            return;
        }

        double closestEnemyDistSq = Double.MAX_VALUE;
        Location myLoc = player.getLocation();

        for (Player other : player.getWorld().getPlayers()) {
            if (other.equals(player) || other.isDead() || other.getGameMode() == GameMode.SPECTATOR) continue;
            if (isTeammate(player, other)) continue;
            double d = myLoc.distanceSquared(other.getLocation());
            if (d < closestEnemyDistSq) {
                closestEnemyDistSq = d;
            }
        }

        int totalBots = (bot.getManager() != null && bot.getManager().getBots() != null) ? bot.getManager().getBots().size() : 0;
        if (totalBots >= 50) {
            // Adaptive LOD scaling when running 50+ bots on low-core servers:
            if (closestEnemyDistSq > 60.0 * 60.0) {
                lodLevel = 4; // 5 TPS decision rate (every 4th tick)
            } else if (closestEnemyDistSq > 45.0 * 45.0) {
                lodLevel = 3; // 7 TPS decision rate (every 3rd tick)
            } else if (closestEnemyDistSq > 30.0 * 30.0) {
                lodLevel = 2; // 10 TPS decision rate (every 2nd tick)
            } else {
                lodLevel = 1; // 20 TPS full rate
            }
        } else {
            if (closestEnemyDistSq > 50.0 * 50.0) {
                lodLevel = 3;
            } else if (closestEnemyDistSq > 35.0 * 35.0) {
                lodLevel = 2;
            } else {
                lodLevel = 1;
            }
        }
    }

    /**
     * Realistic vision cone (130 degrees), 40m distance, 2.5m footstep proximity, and block raycast LOS.
     */
    public boolean canSee(Player botPlayer, LivingEntity target) {
        if (target == null || !target.isValid() || target.isDead()) return false;
        if (target.isInvisible() || target.hasPotionEffect(PotionEffectType.INVISIBILITY)) return false;
        if (target instanceof Player p) {
            if (!p.isOnline() || p.getGameMode() == GameMode.SPECTATOR || p.getGameMode() == GameMode.CREATIVE) return false;
        }

        Location botEye = botPlayer.getEyeLocation();
        Location targetEye = target.getEyeLocation();
        if (botEye.getWorld() == null || !botEye.getWorld().equals(targetEye.getWorld())) return false;

        double maxDist = (bot.getPlugin() != null) ? bot.getPlugin().getRoundsConfig().getBotMaxVisionDistance() : 60.0;
        double distSq = botEye.distanceSquared(targetEye);
        if (distSq > (maxDist * maxDist)) return false;

        // Field of View check (bypassed if within footstep proximity hearing distance)
        double hearingDist = (bot.getPlugin() != null) ? bot.getPlugin().getRoundsConfig().getBotProximityHearingDistance() : 2.5;
        if (distSq > (hearingDist * hearingDist)) {
            Vector dirToTarget = targetEye.toVector().subtract(botEye.toVector()).normalize();
            Vector lookDir = botEye.getDirection().normalize();
            double angle = Math.toDegrees(dirToTarget.angle(lookDir));
            double fovHalf = (bot.getPlugin() != null) ? (bot.getPlugin().getRoundsConfig().getBotVisionFov() / 2.0) : FOV_HALF_ANGLE_DEG;
            if (angle > fovHalf) {
                return false;
            }
        }

        return botPlayer.hasLineOfSight(target);
    }

    /**
     * Checks if there is a clear physical line of fire from shooter's eyes to target's head or chest,
     * ensuring bots do not shoot directly into walls/obstacles.
     */
    public boolean hasClearLineOfFire(Player shooter, LivingEntity target) {
        if (shooter == null || target == null || !target.isValid() || target.isDead()) return false;
        Location eye = shooter.getEyeLocation();
        Location targetCenter = target.getLocation().add(0, target.getHeight() * 0.5, 0);
        Location targetEye = target.getEyeLocation();

        World world = eye.getWorld();
        if (world == null || !world.equals(target.getWorld())) return false;

        double distEye = eye.distance(targetEye);
        if (distEye > 0.1) {
            Vector dirEye = targetEye.toVector().subtract(eye.toVector()).normalize();
            RayTraceResult hitEye = world.rayTraceBlocks(eye, dirEye, distEye, FluidCollisionMode.NEVER, true);
            if (hitEye == null || hitEye.getHitBlock() == null) {
                return true;
            }
        }

        double distCenter = eye.distance(targetCenter);
        if (distCenter > 0.1) {
            Vector dirCenter = targetCenter.toVector().subtract(eye.toVector()).normalize();
            RayTraceResult hitCenter = world.rayTraceBlocks(eye, dirCenter, distCenter, FluidCollisionMode.NEVER, true);
            if (hitCenter == null || hitCenter.getHitBlock() == null) {
                return true;
            }
        }

        return false;
    }

    /**
     * Reaction to incoming fire / damage source.
     * Turns towards the attacker with angular precision scaled by difficulty.
     */
    private int getPingReactionDelay() {
        Player player = (bot != null) ? bot.getBukkitPlayer() : null;
        if (player == null) return 1;
        int ping = player.getPing();
        if (ping <= 0) return 1;
        return Math.max(1, (int) Math.round(ping / 50.0));
    }

    private int calculateReactionTicks(double multiplier) {
        int base = (int) Math.round((3 + (1.0 - bot.getSkillFactor()) * multiplier) * 0.90);
        double persona = bot.getPersonaReactionMultiplier();
        int jitterMs = 55;
        double longTailChance = 0.08;
        int longTailMs = 220;
        if (bot.getPlugin() != null && bot.getPlugin().getRoundsConfig() != null) {
            jitterMs = bot.getPlugin().getRoundsConfig().getBotReactionJitterMs();
            longTailChance = bot.getPlugin().getRoundsConfig().getBotReactionLongTailChance();
            longTailMs = bot.getPlugin().getRoundsConfig().getBotReactionLongTailMs();
        }
        int jitterTicks = jitterMs > 0
                ? ThreadLocalRandom.current().nextInt(-jitterMs / 50, jitterMs / 50 + 1) : 0;
        int tailTicks = ThreadLocalRandom.current().nextDouble() < longTailChance
                ? Math.max(1, longTailMs / 50) : 0;
        int total = (int) Math.round((base + jitterTicks + tailTicks) * persona);
        return Math.max(1, total + getPingReactionDelay());
    }

    public void onAttacked(Location origin, UUID attackerId) {
        if (origin == null) return;
        Player player = bot.getBukkitPlayer();
        if (attackerId != null) {
            if (attackerId.equals(player.getUniqueId())) return;
            Entity attacker = Bukkit.getEntity(attackerId);
            if (attacker instanceof LivingEntity livingAttacker && isTeammate(player, livingAttacker)) return;
        }

        long now = System.currentTimeMillis();
        if (now - lastAttackedTime < 250) return; // Debounce rapid hits
        lastAttackedTime = now;
        this.isAmbushing = false; // Break out of ambush immediately when attacked
        if (bot.getPlugin() != null && origin.getWorld() != null && player.getWorld().equals(origin.getWorld())) {
            bot.getPlugin().getTelemetry().onThreatDetected(bot, origin, "damage", player.getLocation().distance(origin));
        }

        double smartChance = getSmartBehaviorChance();

        // 1. Chance to react towards the incoming fire direction
        if (ThreadLocalRandom.current().nextDouble() > smartChance) {
            return; // Lower level bot panics or ignores shot direction
        }

        Location myLoc = player.getLocation();

        double dx = origin.getX() - myLoc.getX();
        double dy = origin.getY() - myLoc.getY();
        double dz = origin.getZ() - myLoc.getZ();
        double distXZ = Math.sqrt(dx * dx + dz * dz);

        float idealYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float idealPitch = (float) Math.toDegrees(-Math.atan2(dy, Math.max(0.001, distXZ)));

        // Angular error based on difficulty: level 10 has +-4.5 deg error, level 1-2 has up to +-45 deg error
        float maxError = (float) ((1.0 - smartChance) * 90.0);
        float yawError = (ThreadLocalRandom.current().nextFloat() * 2f - 1f) * (maxError * 0.5f);
        float pitchError = (ThreadLocalRandom.current().nextFloat() * 2f - 1f) * (maxError * 0.3f);

        float reactYaw = idealYaw + yawError;

        // Smooth reaction turn towards incoming fire (no instant 0ms 180-degree teleport)
        patrolHeading = reactYaw;
        lastKnownTargetLoc = origin.clone();
        searchTicks = 0;
        isPursuing = true;
        // Reaction latency scaled relative to difficulty plus network ping delay
        reactionTicks = calculateReactionTicks(4.0);

        // Defensive reactive block when receiving enemy fire (delayed by ping)
        if (bot.canBlock()) {
            double blockChance = Math.min(1.0, ((bot.getSkillFactor() >= 0.8) ? 0.65 : (bot.getSkillFactor() * 0.50)) * 1.10);
            if (ThreadLocalRandom.current().nextDouble() < blockChance) {
                int delay = getPingReactionDelay();
                if (delay <= 1) {
                    bot.block();
                } else {
                    Bukkit.getScheduler().runTaskLater(bot.getPlugin(), () -> {
                        if (bot != null && bot.canBlock()) {
                            bot.block();
                        }
                    }, delay);
                }
            }
        }

        if (attackerId != null) {
            Entity attacker = Bukkit.getEntity(attackerId);
            if (attacker instanceof LivingEntity livingAttacker && !isTeammate(player, livingAttacker)
                    && !livingAttacker.isInvisible()
                    && !livingAttacker.hasPotionEffect(PotionEffectType.INVISIBILITY)) {
                if (currentTarget != livingAttacker) {
                    reactionTicks = calculateReactionTicks(4.0);
                }
                currentTarget = livingAttacker;
            }
        }
    }

    @Override
    public void run() {
        if (bot == null || isCancelled()) {
            try { cancel(); } catch (Throwable ignored) {}
            return;
        }
        Player player = bot.getBukkitPlayer();
        if (player == null || player.isDead() || !player.isOnline() || player.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        NmsPlayerHandle handle = bot.getHandle();
        if (handle == null) {
            return;
        }

        if (currentTarget != null) {
            if (!currentTarget.isValid() || currentTarget.isDead()) {
                currentTarget = null;
                isPursuing = false;
                lastKnownTargetLoc = null;
            } else if (currentTarget instanceof Player targetPlayer) {
                if (!targetPlayer.isOnline()
                        || targetPlayer.getGameMode() == GameMode.SPECTATOR
                        || targetPlayer.getGameMode() == GameMode.CREATIVE
                        || targetPlayer.isInvisible()
                        || targetPlayer.hasPotionEffect(PotionEffectType.INVISIBILITY)
                        || isTeammate(player, targetPlayer)) {
                    currentTarget = null;
                    isPursuing = false;
                    lastKnownTargetLoc = null;
                }
            } else if (isTeammate(player, currentTarget)) {
                currentTarget = null;
                isPursuing = false;
                lastKnownTargetLoc = null;
            }
        }

        if (!isCombatAllowed()) {
            if (tickCount % 40 == 0) {
                float rndYaw = player.getLocation().getYaw() + (ThreadLocalRandom.current().nextFloat() * 40f - 20f);
                bot.setRotation(rndYaw, 0f);
            }
            bot.moveRel(0.0, 0.0, 0.0);
            tickCount++;
            return;
        }

        // Round start warmup delay: natural player-like hesitation / look around
        if (roundWarmupTicks > 0) {
            roundWarmupTicks--;
            float wobbleYaw = player.getLocation().getYaw() + (float) Math.sin(tickCount * 0.2) * 5.0f;
            bot.setRotation(wobbleYaw, 0f);
            bot.moveRel(0.0, 0.0, 0.0);
            tickCooldowns();
            return;
        }

        // AI LOD (Level of Detail): throttle decision ticks for distant bots (> 35m from active players/enemies)
        updateLod(player);
        if (lodLevel > 1 && (tickCount % lodLevel != 0)) {
            // LOD throttled tick: maintain smooth movement and continuous gravity without heavy raycasts
            if (Math.abs(lastMoveX) > 0.001 || Math.abs(lastMoveZ) > 0.001) {
                bot.moveRel(lastMoveX, 0.0, lastMoveZ);
            } else {
                bot.moveRel(0.0, 0.0, 0.0);
            }
            tickCooldowns();
            return;
        }

        // Airborne / flight check: handles falling or special block launch
        boolean isAirborneFlight = bot.isPadLaunched()
                || (roundWarmupTicks <= 0 && !bot.isOnGround() && (bot.getVelY() < -0.30 || bot.getVelY() > 0.40 || player.getFallDistance() > 0.6));
        if (isAirborneFlight) {
            if (bot.isPadLaunched()) {
                padCooldown = 600; // Cooldown prevents repeated launch loops
            }

            if (cachedLandingPlatform == null || landingPlatformCacheTicks <= 0 || !isPlatformValid(cachedLandingPlatform)) {
                cachedLandingPlatform = findSafeLandingTarget(player);
                landingPlatformCacheTicks = 10;
            }

            CombatProfile profile = getProfile();
            boolean landingError = ThreadLocalRandom.current().nextDouble() < profile.landingErrorChance;
            double steerX = 0.0;
            double steerZ = 0.0;

            if (landingError) {
                // Landing error: slight imprecise drift or missing platform
                steerX = (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.14;
                steerZ = (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.14;
            } else if (cachedLandingPlatform != null) {
                double pdx = cachedLandingPlatform.getX() - player.getLocation().getX();
                double pdz = cachedLandingPlatform.getZ() - player.getLocation().getZ();
                double pdist = Math.sqrt(pdx * pdx + pdz * pdz);
                if (pdist > 0.15) {
                    double steerSpeed = Math.min(0.32, Math.max(0.18, pdist * 0.30));
                    steerX = (pdx / pdist) * steerSpeed;
                    steerZ = (pdz / pdist) * steerSpeed;
                }
            }

            // CRITICAL: moveRel must ALWAYS be called so gravity and NMS movement tick every single airborne frame!
            bot.moveRel(steerX, 0.0, steerZ);

            // While airborne/pad launched: orient body and head strictly towards safe landing direction!
            if (Math.abs(steerX) > 0.01 || Math.abs(steerZ) > 0.01) {
                float flightYaw = (float) Math.toDegrees(Math.atan2(-steerX, steerZ));
                bot.setRotation(flightYaw, 5f);
                patrolHeading = flightYaw; // Preserve forward flight heading so bot moves away from edge upon landing
            }

            if (currentTarget != null && !isTeammate(player, currentTarget) && canSee(player, currentTarget) && hasClearLineOfFire(player, currentTarget) && bot.hasGun() && shootCooldown <= 0 && reactionTicks <= 0
                    && tryBotShoot(player, currentTarget)) {
                shootCooldown = 6;
            }

            tickCooldowns();
            return;
        } else {
            cachedLandingPlatform = null;
            landingPlatformCacheTicks = 0;
        }

        // 1. Vision Update: check if current target is still in direct sight
        boolean targetCurrentlyVisible = (currentTarget != null) && canSee(player, currentTarget);

        if (targetCurrentlyVisible) {
            lastKnownTargetLoc = currentTarget.getLocation().clone();
            searchTicks = 0;
            isPursuing = true;
        } else {
            // Check if any other enemy is visible in vision cone (staggered across ticks to halve raycast overhead)
            int botId = Math.abs(player.getUniqueId().hashCode());
            boolean shouldScan = (tickCount + botId) % 2 == 0 || currentTarget == null;
            if (shouldScan) {
                LivingEntity spotted = findVisibleTarget();
                if (spotted != null) {
                    if (currentTarget != spotted) {
                        reactionTicks = calculateReactionTicks(5.0);
                    }
                    currentTarget = spotted;
                    lastKnownTargetLoc = spotted.getLocation().clone();
                    targetCurrentlyVisible = true;
                    searchTicks = 0;
                    isPursuing = true;
                }
            }
        }

        double smartChance = getSmartBehaviorChance();
        double factor = bot.getSkillFactor();
        PlayerData data = bot.getPlugin().getPlayerDataManager().getData(player.getUniqueId());
        double healthRatio = player.getHealth() / bot.getMaxHealth();

        // 2. Ambush Trap handling (standing behind cover, pre-aiming at open corridor / sightline)
        if (isAmbushing) {
            ambushTicks++;
            int maxAmbushTicks = (data != null && data.abyssal > 0) ? 190 : 40;
            if (ambushTicks > maxAmbushTicks) {
                // Time expired and nobody entered the ambush: resume movement!
                isAmbushing = false;
                coverSearchCooldown = 120;
            } else {
                // Hold position behind cover, pre-aim steadily down the open corridor
                bot.setRotation(ambushAimYaw, 0f);

                // If bot has Empower or Homing on block, pre-charge shield!
                if (data != null && bot.canBlock()) {
                    if (data.empower > 0 && !data.shieldActive && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
                        bot.block();
                    } else if (data.homingOnBlock > 0 && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
                        bot.block();
                    }
                }

                if (targetCurrentlyVisible && currentTarget != null && !isTeammate(player, currentTarget) && hasClearLineOfFire(player, currentTarget)) {
                    // AMBUSH TRIGGERED: aim with natural high-alert reaction rather than 50 deg instant snap
                    CombatProfile profile = getProfile();
                    bot.aimAtEntity(currentTarget, currentTarget.getEyeLocation(), profile.turnSpeed * 1.3f, profile.aimInaccuracy * 0.5f);
                    if (bot.hasGun() && reactionTicks <= 0 && tryBotShoot(player, currentTarget)) {
                        shootCooldown = profile.minShootCooldown;
                        isAmbushing = false;
                        coverSearchCooldown = 120;
                    }
                } else {
                    bot.moveRel(0.0, 0.0, 0.0);
                    tickCooldowns();
                    return; // Stand completely still, watching the open ground
                }
            }
        }

        // 3. Seeking Cover / Hiding (to heal or reload)
        if (isSeekingCover && coverLoc != null) {
            coverSeekTicks++;
            double cdx = coverLoc.getX() - player.getLocation().getX();
            double cdz = coverLoc.getZ() - player.getLocation().getZ();
            double cdist = Math.sqrt(cdx * cdx + cdz * cdz);

            if (cdist > 0.8 && coverSeekTicks < 50) {
                float moveYaw = (float) Math.toDegrees(Math.atan2(-cdx, cdz));
                bot.setRotation(moveYaw, 0f);
                double coverSpd = 0.26 * bot.getSpeedMultiplier();
                moveCombatRel((cdx / cdist) * coverSpd, (cdz / cdist) * coverSpd);
                tickCooldowns();
                return;
            } else {
                // Reached cover or timed out (prevent getting stuck against walls)
                isSeekingCover = false;
                coverLoc = null;
                coverSearchCooldown = 120;

                if (cdist <= 1.2) {
                    // Heal on block behind cover if card allows
                    if (data != null && data.heal > 0 && healthRatio < 0.85) {
                        bot.block();
                    }

                    // Chameleon: stand still behind cover to turn invisible
                    if (data != null && data.chameleon > 0 && !targetCurrentlyVisible) {
                        bot.moveRel(0.0, 0.0, 0.0);
                        tickCooldowns();
                        return;
                    }

                    // Set up an Ambush Trap around the corner watching open ground!
                    if (ThreadLocalRandom.current().nextDouble() < smartChance) {
                        float aimYaw = calculateAmbushAimYaw(player, lastKnownTargetLoc);
                        if (!Float.isNaN(aimYaw)) {
                            isAmbushing = true;
                            ambushTicks = 0;
                            ambushAimYaw = aimYaw;
                            bot.moveRel(0.0, 0.0, 0.0);
                            tickCooldowns();
                            return;
                        }
                    }
                }
            }
        }

        // 4. If target is NOT directly visible: handle pursuit or patrol search mode
        if (!targetCurrentlyVisible) {
            if (isPursuing && lastKnownTargetLoc != null) {
                if (searchTicks > 20) {
                    boolean keepChasing = ThreadLocalRandom.current().nextDouble() < getPursuitChance();
                    if (!keepChasing) {
                        isPursuing = false;
                        currentTarget = null;
                        lastKnownTargetLoc = null;
                    }
                }
            }

            if (isPursuing && lastKnownTargetLoc != null && searchTicks < PURSUIT_TIMEOUT_TICKS) {
                searchTicks++;
                executePursuit(player, lastKnownTargetLoc);
                tickCooldowns();
                return;
            } else {
                isPursuing = false;
                currentTarget = null;
                lastKnownTargetLoc = null;
                executeSearchPatrol(player);
                tickCooldowns();
                return;
            }
        }

        // 5. Target IS visible: Tactical combat execution
        LivingEntity target = currentTarget;
        boolean hasLos = player.hasLineOfSight(target);

        Location p1Loc = player.getLocation();
        Location p2Loc = target.getEyeLocation().clone().subtract(0, 0.3, 0);

        double dx = p2Loc.getX() - p1Loc.getX();
        double dy = p2Loc.getY() - p1Loc.getY();
        double dz = p2Loc.getZ() - p1Loc.getZ();
        double distXZ = Math.sqrt(dx * dx + dz * dz);
        double dist3D = Math.sqrt(dx * dx + dy * dy + dz * dz);

        double lenXZ = (distXZ > 0.05) ? distXZ : 1.0;
        double u1_x = dx / lenXZ;
        double u1_z = dz / lenXZ;
        double p1_x = -u1_z;
        double p1_z = u1_x;

        // Tactical decision: check if bot should seek cover to heal (only when very low HP: 15-20%)
        boolean needsCover = (healthRatio <= LOW_HEALTH_COVER_THRESHOLD || (data != null && data.heal > 0 && healthRatio <= 0.25));
        if (needsCover && !isSeekingCover && coverSearchCooldown <= 0 && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            Location cover = findCoverLocation(player, p2Loc);
            if (cover != null) {
                coverLoc = cover;
                isSeekingCover = true;
                coverSeekTicks = 0;
                tickCooldowns();
                return;
            } else {
                coverSearchCooldown = 40; // Don't raycast 16 lines every tick if no cover exists
            }
        }

        // Accuracy, tracking, cooldowns and movement from precomputed CombatProfile
        CombatProfile profile = getProfile();
        float aimInaccuracy = profile.aimInaccuracy;
        float turnSpeed = profile.turnSpeed;
        int minShootCooldown = profile.minShootCooldown;
        double speedMult = bot.getSpeedMultiplier();
        double strafeSpeed = profile.strafeSpeed * speedMult;
        int jukeThreshold = (int) Math.round(profile.jukeThreshold * bot.getPersonaStrafeMultiplier());
        if (bot.getPlugin() != null && bot.getPlugin().getRoundsConfig() != null) {
            double jitter = bot.getPlugin().getRoundsConfig().getBotStrafeJitter();
            if (jitter > 0) {
                jukeThreshold += (int) Math.round(jukeThreshold * jitter
                        * (ThreadLocalRandom.current().nextDouble() * 2.0 - 1.0));
                jukeThreshold = Math.max(22, jukeThreshold);
            }
        }
        double maxShootDist = profile.maxShootDist;
        boolean distanceShootAllowed = (dist3D <= 12.0) || (ThreadLocalRandom.current().nextDouble() < Math.max(0.35, factor));
        boolean canShootAtTarget = hasLos && hasClearLineOfFire(player, target) && bot.hasGun() && (dist3D <= maxShootDist) && distanceShootAllowed && !isTeammate(player, target);

        // Card ability synergies: Intelligent block usage
        handleCardBlockSynergies(data, dist3D, healthRatio, hasLos, shootCooldown);

        // Determine tactic
        CombatTactic tactic;

        boolean sawActive = bot.isSawActive();
        boolean attemptSawRush = false;
        if (sawActive) {
            // User requested: saw card changes bot behavior on block to approach enemy to deal damage with the ability
            if (factor >= 0.75) {
                attemptSawRush = true; // Pro bots always aggressively close in during saw
            } else {
                attemptSawRush = ThreadLocalRandom.current().nextDouble() < (0.45 + factor * 0.55); // Lower bots attempt
            }
        }

        double targetHealthRatio = (target.getMaxHealth() > 0) ? (target.getHealth() / target.getMaxHealth()) : 1.0;
        boolean isTargetLow = targetHealthRatio <= 0.40;
        boolean isBerserkOrRaging = (data != null && (data.berserk > 0 || data.bloodFurry > 0 || com.rounds.listener.LegendaryEffects.isRaging(player.getUniqueId())));

        if (target instanceof org.bukkit.entity.Phantom) {
            tactic = CombatTactic.STRAFE;
            if (dist3D <= 4.0 && bot.canBlock()) {
                bot.block();
            }
        } else if (attemptSawRush) {
            // Saw active: close in to shred enemy with saw blades!
            tactic = CombatTactic.RUSH;
        } else if (data != null && data.lifestealAura > 0 && dist3D > 2.5 && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            // Lifesteal Aura card prefers close proximity (<= 2.5m)
            tactic = CombatTactic.RUSH;
        } else if (data != null && data.silenceAura > 0 && dist3D > 4.5 && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            // Silence Aura card keeps enemy within 4.5m
            tactic = CombatTactic.RUSH;
        } else if (data != null && data.executioner > 0 && isTargetLow && (ThreadLocalRandom.current().nextDouble() < (0.40 + 0.60 * factor))) {
            // Executioner: target is low on HP, relentlessly close in for the execute!
            tactic = CombatTactic.RUSH;
        } else if (isBerserkOrRaging && healthRatio < 0.50 && (ThreadLocalRandom.current().nextDouble() < (0.50 + 0.50 * factor))) {
            // Berserk / Rage: instead of retreating, rush with frenzy!
            tactic = CombatTactic.RUSH;
        } else if (data != null && (data.grow > 0 || data.bulletSpeed >= 2.0) && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            // Sniper / Grow cards prefer sniping distance
            tactic = (dist3D < 10.0) ? CombatTactic.RETREAT : CombatTactic.SNIPE;
        } else {
            boolean smartRetreat = (healthRatio < 0.37) && (ThreadLocalRandom.current().nextDouble() < (0.20 + 0.80 * factor));
            if (smartRetreat) {
                tactic = CombatTactic.RETREAT;
            } else if (data != null && data.ammo <= 0) {
                // Tactical reload: avoid charging without ammo
                tactic = (playstyle == BotPlaystyle.DEFENSIVE_TURTLE) ? CombatTactic.SHIELD : CombatTactic.RETREAT;
            } else {
                boolean blindRush = ThreadLocalRandom.current().nextDouble() > factor;
                if (blindRush && playstyle != BotPlaystyle.TACTICAL_SNIPER) {
                    tactic = CombatTactic.RUSH;
                } else {
                    double rushThreshold = profile.rushThreshold;
                    double retreatThreshold = profile.retreatThreshold;
                    // Brawler / shotgun cards prefer closer engagement range
                    if (data != null && (data.bullets >= 3 || data.toxicCloud > 0)) {
                        rushThreshold = Math.min(rushThreshold, 7.0);
                        retreatThreshold = Math.min(retreatThreshold, 3.0);
                    }
                    if (dist3D > rushThreshold) {
                        tactic = CombatTactic.RUSH;
                    } else if (dist3D < retreatThreshold) {
                        tactic = (playstyle == BotPlaystyle.DEFENSIVE_TURTLE) ? CombatTactic.SHIELD : CombatTactic.RETREAT;
                    } else {
                        tactic = (playstyle == BotPlaystyle.TACTICAL_SNIPER || tickCount % 16 < 4) ? CombatTactic.SNIPE : CombatTactic.STRAFE;
                    }
                }
            }
        }

        // Tactical combat jumping (dodging bullet fire while strafing/moving, realistic cooldown)
        LearnedBehavior learned = bot.getPlugin() != null ? bot.getPlugin().getLearnedBehavior() : null;
        LearnedBehavior.MovementSuggestion learnedMove = learnedMovement(learned, player, data, healthRatio, dist3D, p2Loc);
        LearnedBehavior.GoalSuggestion learnedGoal = learnedGoals(learned, player, data, healthRatio, dist3D);

        if (holdCooldown > 0) holdCooldown--;
        if (tactic != CombatTactic.STRAFE && tactic != CombatTactic.BALANCED) holdTicks = 0;
        if (learnedGoal != null && learned != null && tactic == CombatTactic.STRAFE && !attemptSawRush
                && learned.hasHoldGoal() && holdCooldown <= 0 && bot.isOnGround()
                && learnedGoal.holdProbability() >= learned.getGoalHoldThreshold()) {
            holdTicks = 8 + ThreadLocalRandom.current().nextInt(9);
            holdCooldown = 80 + ThreadLocalRandom.current().nextInt(80);
        }
        if (learnedGoal != null && learned != null && learned.hasRetreatGoal() && !isSeekingCover
                && !attemptSawRush && healthRatio < 0.65 && coverSearchCooldown <= 0
                && learnedGoal.retreatProbability() >= learned.getGoalRetreatThreshold()) {
            Location cover = findCoverLocation(player, p2Loc);
            if (cover != null) {
                coverLoc = cover;
                isSeekingCover = true;
                coverSeekTicks = 0;
            } else {
                coverSearchCooldown = 40;
            }
            if (tactic == CombatTactic.STRAFE || tactic == CombatTactic.SNIPE) {
                tactic = CombatTactic.RETREAT;
            }
        }

        updateTactic(tactic, "combat_state");

        double jumpChance = profile.tacticalJumpChance;
        if (learnedMove != null && learned != null && learned.hasLearnedJump()) {
            double learnedJump = Math.min(0.08, learnedMove.jumpProbability());
            jumpChance = jumpChance * 0.5 + learnedJump * 0.5;
        }

        if (bot.isOnGround() && tacticalJumpCooldown <= 0 && tactic != CombatTactic.SNIPE) {
            if (ThreadLocalRandom.current().nextDouble() < jumpChance) {
                Player bp = bot.getBukkitPlayer();
                if (bp != null) {
                    bp.setVelocity(bp.getVelocity().setY(0.38 * bot.getJumpMultiplier()));
                }
                tacticalJumpCooldown = ThreadLocalRandom.current().nextInt(90, 160);
            }
        }

        // Calm, smooth strafe velocity interpolation (no frantic A/D ping-ponging)
        currentStrafeVal += (strafeDir - currentStrafeVal) * 0.09;

        // Ensure out-of-ammo bots trigger reload immediately, even behind cover without LOS
        if (data != null && data.ammo <= 0 && bot.hasGun()) {
            if (!com.rounds.item.GunItem.isReloading(player.getUniqueId())) {
                bot.shoot();
            }
        }

        // Ground tactical combat
        switch (tactic) {
            case RUSH -> {
                    if (attemptSawRush) {
                        // User requested: saw card changes bot behavior on block to approach enemy to deal damage with the ability
                        if (dist3D > 3.0) {
                            double sawRushSpeed = 0.24 * speedMult;
                            moveCombatRel(u1_x * sawRushSpeed + p1_x * (currentStrafeVal * strafeSpeed * 0.15), u1_z * sawRushSpeed + p1_z * (currentStrafeVal * strafeSpeed * 0.15));
                        } else {
                            // Inside saw damage radius (<= 3.0m): circle and stick close to target
                            moveCombatRel(u1_x * (0.14 * speedMult) + p1_x * (currentStrafeVal * strafeSpeed * 0.7), u1_z * (0.14 * speedMult) + p1_z * (currentStrafeVal * strafeSpeed * 0.7));
                        }
                    } else {
                        double rushX = u1_x * (0.24 * speedMult) + p1_x * (currentStrafeVal * strafeSpeed * 0.3);
                        double rushZ = u1_z * (0.24 * speedMult) + p1_z * (currentStrafeVal * strafeSpeed * 0.3);
                        double[] blended = blendLearnedMovement(learned, learnedMove, player, rushX, rushZ, speedMult);
                        moveCombatRel(blended[0], blended[1]);
                    }
                    bot.aimAtEntity(target, p2Loc, turnSpeed, aimInaccuracy);
                    if (shootCooldown <= 0 && canShootAtTarget && reactionTicks <= 0) {
                        if (tryBotShoot(player, target)) {
                            shootCooldown = minShootCooldown;
                        }
                    }
                }
                case RETREAT -> {
                    moveCombatRel(-u1_x * (0.14 * speedMult) + p1_x * (currentStrafeVal * strafeSpeed * 0.7), -u1_z * (0.14 * speedMult) + p1_z * (currentStrafeVal * strafeSpeed * 0.7));
                    if (tickCount % 30 == 0 && hasLos && ThreadLocalRandom.current().nextDouble() < factor) {
                        bot.block();
                    }
                    bot.aimAtEntity(target, p2Loc, turnSpeed * 0.8f, aimInaccuracy);
                    if (shootCooldown <= 0 && canShootAtTarget && tickCount % 2 == 0 && reactionTicks <= 0) {
                        if (tryBotShoot(player, target)) {
                            shootCooldown = minShootCooldown;
                        }
                    }
                }
                case SHIELD -> {
                    if (tickCount % 20 == 0 && hasLos && ThreadLocalRandom.current().nextDouble() < factor) {
                        bot.block();
                    }
                    moveCombatRel(p1_x * (currentStrafeVal * strafeSpeed * 0.6), p1_z * (currentStrafeVal * strafeSpeed * 0.6));
                    bot.aimAtEntity(target, p2Loc, turnSpeed * 0.7f, aimInaccuracy);
                    if (shootCooldown <= 0 && canShootAtTarget && reactionTicks <= 0) {
                        if (tryBotShoot(player, target)) {
                            shootCooldown = minShootCooldown;
                        }
                    }
                }
                case SNIPE -> {
                    if (dist3D < 8.0) {
                        moveCombatRel(-u1_x * (0.14 * speedMult), -u1_z * (0.14 * speedMult));
                    } else {
                        moveCombatRel(0.0, 0.0);
                    }
                    bot.aimAtEntity(target, p2Loc, turnSpeed * 0.7f, aimInaccuracy * 0.7f);
                    if (shootCooldown <= 0 && canShootAtTarget && reactionTicks <= 0) {
                        if (tryBotShoot(player, target)) {
                            shootCooldown = minShootCooldown;
                        }
                    }
                }
                case STRAFE, BALANCED -> {
                    if (holdTicks > 0) {
                        holdTicks--;
                        moveCombatRel(0.0, 0.0);
                    } else {
                        double strafeX = p1_x * (currentStrafeVal * strafeSpeed * 0.80) + u1_x * (0.03 * speedMult);
                        double strafeZ = p1_z * (currentStrafeVal * strafeSpeed * 0.80) + u1_z * (0.03 * speedMult);
                        double[] blended = blendLearnedMovement(learned, learnedMove, player, strafeX, strafeZ, speedMult);
                        moveCombatRel(blended[0], blended[1]);
                    }
                    bot.aimAtEntity(target, p2Loc, turnSpeed, aimInaccuracy);
                    if (shootCooldown <= 0 && canShootAtTarget && reactionTicks <= 0) {
                        if (tryBotShoot(player, target)) {
                            shootCooldown = minShootCooldown;
                        }
                    }
                    if (tickCount % 40 == 3 && hasLos && ThreadLocalRandom.current().nextDouble() < factor) {
                        bot.block();
                    }
                }
            }

        // Change strafe direction calmly with natural pauses between reversals
        dirTicks++;
        if (dirTicks > jukeThreshold) {
            if (ThreadLocalRandom.current().nextDouble() < 0.35) {
                holdTicks = Math.max(holdTicks, ThreadLocalRandom.current().nextInt(6, 16));
            }
            strafeDir = -strafeDir;
            dirTicks = -ThreadLocalRandom.current().nextInt(4, 18);
        }

        tickCooldowns();
    }

    private void handleCardBlockSynergies(PlayerData data, double dist3D, double healthRatio, boolean hasLos, int shootCooldown) {
        if (data == null || !bot.canBlock()) return;
        double smartChance = getSmartBehaviorChance();
        double factor = bot.getSkillFactor();

        // 1. Tactical reload: empty clip and canBlock -> instant refill!
        if (data.tacticalReload > 0 && data.ammo <= 0) {
            if (ThreadLocalRandom.current().nextDouble() < (0.60 + 0.40 * factor)) {
                bot.block();
                return;
            }
        }

        // 2. Saw synergy: activate saw when closing in (<= 6.5m)
        if (data.saw > 0 && !bot.isSawActive() && dist3D <= 6.5) {
            boolean willUseSaw = (factor >= 0.75) || (ThreadLocalRandom.current().nextDouble() < (0.45 + 0.55 * factor));
            if (willUseSaw) {
                bot.block();
                return;
            }
        }

        // 3. Implode synergy: drag enemy in when within 5.5m
        if (data.implode > 0 && dist3D <= 5.5 && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            bot.block();
            return;
        }

        // 4. Overpower synergy: high HP AoE blast within 5.0m
        if (data.overpower > 0 && dist3D <= 5.0 && healthRatio >= 0.50 && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            bot.block();
            return;
        }

        // 5. Silence & EMP synergy: disable/slow enemy within 5.0m
        if ((data.silence > 0 || data.emp > 0) && dist3D <= 5.0 && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            bot.block();
            return;
        }

        // 6. Bomb on block: drop bombs when enemy is close (<= 6.0m)
        if (data.bombOnBlock > 0 && dist3D <= 6.0 && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            bot.block();
            return;
        }

        // 7. Shield Charge: gap-close dash when rushing (distance 5.0 to 12.0m)
        if (data.shieldCharge > 0 && dist3D >= 5.0 && dist3D <= 12.0 && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            bot.block();
            return;
        }

        // 8. Teleport: forward blink when rushing (distance 7.0 to 14.0m)
        if (data.teleport > 0 && dist3D >= 7.0 && dist3D <= 14.0 && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            bot.block();
            return;
        }

        // 9. Empower: buff next shot right before firing
        if (data.empower > 0 && !data.shieldActive && shootCooldown <= 1 && hasLos && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            bot.block();
        }

        // 10. Homing on block: grant homing right before shooting burst
        if (data.homingOnBlock > 0 && shootCooldown <= 1 && hasLos && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            bot.block();
        }

        // 11. Heal on block: damaged bot heals up
        if (data.heal > 0 && healthRatio < 0.75 && (tickCount % 15 == 0) && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            bot.block();
            return;
        }

        // 12. Shockwave: blow enemy away when dangerously close (<= 4.0m)
        if (data.shockwave > 0 && dist3D <= 4.0 && (ThreadLocalRandom.current().nextDouble() < smartChance)) {
            bot.block();
            return;
        }
    }

    private LearnedBehavior.GoalSuggestion learnedGoals(LearnedBehavior learned, Player player,
                                                        PlayerData data, double healthRatio,
                                                        double dist3D) {
        if (learned == null || !learned.hasGoals()) return null;
        updateCoverCache(player);
        double ammoRatio = (data != null && data.maxAmmo > 0) ? data.ammo / data.maxAmmo : 1.0;
        boolean reloading = com.rounds.item.GunItem.isReloading(player.getUniqueId());
        boolean underFire = lastAttackedTime > 0
                && System.currentTimeMillis() - lastAttackedTime <= 1000;
        Location loc = player.getLocation();
        boolean inside = true;
        double edge = 20.0;
        com.rounds.blocks.BlockStorage.ZoneBounds bounds =
                bot.getPlugin() != null ? bot.getPlugin().getGameManager().getCurrentZoneBounds() : null;
        if (bounds != null) {
            inside = bounds.contains(loc);
            edge = Math.max(0.0, Math.min(Math.min(loc.getX() - bounds.minX, bounds.maxX - loc.getX()),
                    Math.min(loc.getZ() - bounds.minZ, bounds.maxZ - loc.getZ())));
        }
        return learned.suggestGoals(healthRatio, ammoRatio, dist3D, underFire, bot.isOnGround(),
                data != null && data.shieldActive, reloading, inside, edge,
                coverNodes8m, nearestCoverM, getPlaystyle().name());
    }

    private void updateCoverCache(Player player) {
        if (coverCacheTicks > 0) {
            coverCacheTicks--;
            return;
        }
        coverCacheTicks = 20;
        ArenaNavMesh mesh = bot.getPlugin() != null && bot.getPlugin().getBotManager() != null
                ? bot.getPlugin().getBotManager().getNavMesh() : null;
        if (mesh == null || mesh.isEmpty()) {
            coverNodes8m = 0.0;
            nearestCoverM = 16.0;
            return;
        }
        Location loc = player.getLocation();
        int count = 0;
        double nearest = 99.0;
        for (ArenaNavMesh.NavNode node : mesh.getCoverNodes()) {
            double distance = Math.sqrt(node.distanceSquared(loc));
            if (distance <= 8.0) count++;
            if (distance < nearest) nearest = distance;
        }
        coverNodes8m = count;
        nearestCoverM = nearest < 99.0 ? Math.min(16.0, nearest) : 16.0;
    }

    private LearnedBehavior.MovementSuggestion learnedMovement(LearnedBehavior learned, Player player,
                                                               PlayerData data, double healthRatio,
                                                               double dist3D, Location targetLoc) {
        if (learned == null || !(learned.hasMovement() || learned.hasLearnedJump())) return null;
        double ammoRatio = (data != null && data.maxAmmo > 0) ? data.ammo / data.maxAmmo : 1.0;
        boolean reloading = com.rounds.item.GunItem.isReloading(player.getUniqueId());
        boolean underFire = lastAttackedTime > 0
                && System.currentTimeMillis() - lastAttackedTime <= 1000;
        Location loc = player.getLocation();
        double enemyCos = 0.0;
        double enemySin = 0.0;
        if (targetLoc != null) {
            double dx = targetLoc.getX() - loc.getX();
            double dz = targetLoc.getZ() - loc.getZ();
            double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
            double relRad = Math.toRadians(normalizeAngleDeg(targetYaw - loc.getYaw()));
            enemyCos = Math.cos(relRad);
            enemySin = Math.sin(relRad);
        }
        boolean inside = true;
        double edge = 20.0;
        com.rounds.blocks.BlockStorage.ZoneBounds bounds =
                bot.getPlugin() != null ? bot.getPlugin().getGameManager().getCurrentZoneBounds() : null;
        if (bounds != null) {
            inside = bounds.contains(loc);
            edge = Math.max(0.0, Math.min(Math.min(loc.getX() - bounds.minX, bounds.maxX - loc.getX()),
                    Math.min(loc.getZ() - bounds.minZ, bounds.maxZ - loc.getZ())));
        }
        double yaw = Math.toRadians(loc.getYaw());
        double prevForward = (lastMoveX * -Math.sin(yaw) + lastMoveZ * Math.cos(yaw)) / 0.25;
        double prevRight = (lastMoveX * -Math.cos(yaw) + lastMoveZ * -Math.sin(yaw)) / 0.25;
        return learned.suggestMovement(healthRatio, ammoRatio, dist3D, enemyCos, enemySin, underFire,
                bot.isOnGround(), data != null && data.shieldActive, reloading, inside, edge,
                prevForward, prevRight, getPlaystyle().name());
    }

    private double[] blendLearnedMovement(LearnedBehavior learned, LearnedBehavior.MovementSuggestion suggestion,
                                          Player player, double mX, double mZ, double speedMult) {
        if (learned == null || suggestion == null || !learned.hasMovement()) return new double[]{mX, mZ};
        double blend = learned.getMovementBlend();
        if (blend <= 0.0) return new double[]{mX, mZ};
        double yaw = Math.toRadians(player.getLocation().getYaw());
        double fx = -Math.sin(yaw);
        double fz = Math.cos(yaw);
        double rx = -Math.cos(yaw);
        double rz = -Math.sin(yaw);
        double scale = 0.24 * speedMult;
        double learnedX = (fx * suggestion.forward() + rx * suggestion.right()) * scale;
        double learnedZ = (fz * suggestion.forward() + rz * suggestion.right()) * scale;
        return new double[]{
                mX * (1.0 - blend) + learnedX * blend,
                mZ * (1.0 - blend) + learnedZ * blend
        };
    }

    private boolean tryBotShoot(Player player, LivingEntity target) {
        if (player == null || target == null || bot.getPlugin() == null) return false;
        if (shootCooldown > 0 || reactionTicks > 0) return false;
        PlayerData data = bot.getPlugin().getPlayerDataManager().getData(player.getUniqueId());
        if (data == null) return false;
        UUID uuid = player.getUniqueId();
        boolean reloading = com.rounds.item.GunItem.isReloading(uuid);
        boolean reloadShotCard = data.bloodCartridge > 0 || data.overheat > 0;
        if (reloading) {
            if (!reloadShotCard) return false;
        } else if (data.ammo < 1.0) {
            return false;
        }
        double effectiveAtkSpeed = Math.max(1.0 + data.atkSpeed, 0.2);
        double cooldownTicks = Math.max(data.atks / effectiveAtkSpeed, 1.0);
        if (!com.rounds.player.PlayerDataManager.GunCooldowns.canShoot(uuid, cooldownTicks)) {
            return false;
        }
        if (!learnedShootAllowed(player, target)) return false;
        bot.shoot();
        return true;
    }

    private boolean learnedShootAllowed(Player player, LivingEntity target) {
        if (bot.getPlugin() == null) return true;
        LearnedBehavior learned = bot.getPlugin().getLearnedBehavior();
        if (learned == null || !learned.isShootProbabilityActive()) return true;
        Location eye = player.getEyeLocation();
        Vector to = target.getEyeLocation().toVector().subtract(eye.toVector());
        double distance = to.length();
        if (distance < 0.001) return true;
        double horizontal = Math.sqrt(to.getX() * to.getX() + to.getZ() * to.getZ());
        double targetYaw = Math.toDegrees(Math.atan2(-to.getX(), to.getZ()));
        double targetPitch = Math.toDegrees(-Math.atan2(to.getY(), Math.max(0.001, horizontal)));
        double yawError = normalizeAngleDeg(targetYaw - eye.getYaw());
        double pitchError = normalizeAngleDeg(targetPitch - eye.getPitch());
        Vector direction = to.clone().normalize();
        Vector velocity = target.getVelocity();
        double radial = velocity.dot(direction);
        Vector tangential = velocity.clone().subtract(direction.clone().multiply(radial));
        double targetAngular = Math.toDegrees(Math.atan2(tangential.length(), Math.max(0.5, distance)));
        boolean targetMoving = velocity.lengthSquared() > 0.0025;
        double targetHealthRatio = target.getMaxHealth() > 0
                ? target.getHealth() / target.getMaxHealth() : 1.0;
        boolean reloadingNow = com.rounds.item.GunItem.isReloading(player.getUniqueId());
        double probability = learned.shootProbability(distance, yawError, pitchError,
                bot.getPrevAimYawError(), bot.getPrevAimPitchError(),
                bot.getPrevAimYawStep(), bot.getPrevAimPitchStep(),
                targetAngular, targetMoving, bot.isOnGround(), reloadingNow,
                targetHealthRatio, getPlaystyle().name());
        double skill = bot.getSkillFactor();
        boolean onTarget = Math.abs(yawError) <= 8.0 && Math.abs(pitchError) <= 8.0;
        // Blend human trigger discipline with skill so level-10 bots fire decisively when lined up.
        double targetChance = onTarget ? (0.45 + 0.50 * skill) : (0.12 + 0.28 * skill);
        double chance = probability * (1.0 - skill * 0.70) + targetChance * (skill * 0.70);
        chance = Math.max(0.08, Math.min(0.96, chance));
        return ThreadLocalRandom.current().nextDouble() < chance;
    }

    private static double normalizeAngleDeg(double angle) {
        while (angle > 180.0) angle -= 360.0;
        while (angle < -180.0) angle += 360.0;
        return angle;
    }

    private void moveCombatRel(double mX, double mZ) {
        Player player = bot.getBukkitPlayer();
        if (player == null) return;
        Location myLoc = player.getLocation();
        double dist = Math.sqrt(mX * mX + mZ * mZ);
        if (dist < 0.001) {
            bot.moveRel(0.0, 0.0, 0.0);
            return;
        }

        // Cap maximum combat movement speed so combined vector never exceeds realistic sprint
        double maxSpeed = 0.25 * bot.getSpeedMultiplier();
        if (dist > maxSpeed) {
            mX = (mX / dist) * maxSpeed;
            mZ = (mZ / dist) * maxSpeed;
            dist = maxSpeed;
        }

        if (lockedHeadingTicks > 0) {
            lockedHeadingTicks--;
            double rad = Math.toRadians(-patrolHeading);
            lastMoveX = Math.sin(rad) * dist;
            lastMoveZ = Math.cos(rad) * dist;
            bot.moveRel(lastMoveX, 0.0, lastMoveZ);
            return;
        }

        float moveHeading = (float) Math.toDegrees(Math.atan2(-mX, mZ));
        if (!isDirectionClear(myLoc, moveHeading, Math.max(dist, 1.0))) {
            float altHeading = findClearDirection(myLoc, moveHeading);
            patrolHeading = altHeading;
            lockedHeadingTicks = 6; // Maintain detour heading for 6 ticks (~0.3s) to slide smoothly around obstacle
            double rad = Math.toRadians(-altHeading);
            lastMoveX = Math.sin(rad) * dist;
            lastMoveZ = Math.cos(rad) * dist;
            bot.moveRel(lastMoveX, 0.0, lastMoveZ);
            return;
        }
        lastMoveX = mX;
        lastMoveZ = mZ;
        bot.moveRel(mX, 0.0, mZ);
    }

    private Location findCoverLocation(Player player, Location enemyLoc) {
        Location pLoc = player.getLocation();
        if (pLoc == null || enemyLoc == null) return null;

        // 1. Instant precomputed cover lookup from ArenaNavMesh (O(1), zero block raycasts!)
        ArenaNavMesh mesh = bot.getManager() != null ? bot.getManager().getNavMesh() : null;
        if (mesh != null && !mesh.isEmpty()) {
            Location navCover = mesh.findBestCover(pLoc, enemyLoc, 12.0);
            if (navCover != null) return navCover;
        }

        World world = pLoc.getWorld();
        if (world == null) return null;

        double[] distances = {4.0, 6.5};
        double bestDist = -1.0;
        Location bestCover = null;

        for (double dist : distances) {
            for (int angleDeg = 0; angleDeg < 360; angleDeg += 45) {
                double rad = Math.toRadians(angleDeg);
                double cx = pLoc.getX() + Math.cos(rad) * dist;
                double cz = pLoc.getZ() + Math.sin(rad) * dist;
                Location cand = new Location(world, cx, pLoc.getY(), cz);

                if (cand.getBlock().getType().isSolid()) continue;
                if (!cand.clone().subtract(0, 1, 0).getBlock().getType().isSolid()) continue;

                Location candEye = cand.clone().add(0, 1.62, 0);
                Location enemyEye = enemyLoc.clone().add(0, 1.62, 0);
                Vector toEnemy = enemyEye.toVector().subtract(candEye.toVector());
                double len = toEnemy.length();
                if (len < 1.0) continue;

                RayTraceResult hit = world.rayTraceBlocks(candEye, toEnemy.normalize(), len, FluidCollisionMode.NEVER, true);
                if (hit != null && hit.getHitBlock() != null) {
                    double d = cand.distanceSquared(enemyLoc);
                    if (d > bestDist) {
                        bestDist = d;
                        bestCover = cand;
                    }
                }
            }
        }
        return bestCover;
    }

    /**
     * Calculates optimal ambush aim angle pointing outwards towards an open corridor or sightline.
     * Rejects directions facing solid obstacles within 3.5m, prioritizing long open lines of fire
     * oriented towards the expected avenue of enemy approach.
     */
    private float calculateAmbushAimYaw(Player player, Location targetLoc) {
        Location eye = player.getEyeLocation();
        World world = eye.getWorld();
        if (world == null) return Float.NaN;

        Vector toTarget = null;
        if (targetLoc != null && targetLoc.getWorld() != null && targetLoc.getWorld().equals(world)) {
            toTarget = targetLoc.toVector().subtract(eye.toVector()).normalize();
        }

        float bestYaw = Float.NaN;
        double bestScore = -Double.MAX_VALUE;

        // Sweep 16 directions (every 22.5 degrees) to find open sightlines
        for (float deg = 0f; deg < 360f; deg += 22.5f) {
            double rad = Math.toRadians(-deg);
            Vector dir = new Vector(Math.sin(rad), 0.0, Math.cos(rad)).normalize();

            // Raycast up to 25 blocks to measure open distance
            RayTraceResult hit = world.rayTraceBlocks(eye, dir, 25.0, FluidCollisionMode.NEVER, true);
            double clearDist = (hit != null && hit.getHitPosition() != null)
                    ? hit.getHitPosition().distance(eye.toVector())
                    : 25.0;

            // Reject directions facing a solid wall closer than 3.5 blocks (never stare into walls!)
            if (clearDist < 3.5) continue;

            // Score based on open sightline length + alignment towards enemy avenue of approach
            double score = clearDist;
            if (toTarget != null) {
                double dot = dir.dot(toTarget);
                score += dot * 8.0;
            }

            if (score > bestScore) {
                bestScore = score;
                bestYaw = deg;
            }
        }

        return (bestScore > -100.0) ? bestYaw : Float.NaN;
    }

    private void executePursuit(Player player, Location targetLoc) {
        Location myLoc = player.getLocation();
        double dx = targetLoc.getX() - myLoc.getX();
        double dz = targetLoc.getZ() - myLoc.getZ();
        double distXZ = Math.sqrt(dx * dx + dz * dz);

        CombatProfile profile = getProfile();

        if (distXZ > 1.2) {
            // Abort pursuit immediately if stuck running into a wall on ground (not while in mid-air jumping up steps)
            NmsPlayerHandle h = bot.getHandle();
            if (bot.isOnGround() && h != null && h.isHorizontalCollision()) {
                pursuitStuckTicks++;
                if (pursuitStuckTicks > 12) {
                    pursuitStuckTicks = 0;
                    isPursuing = false;
                    currentTarget = null;
                    lastKnownTargetLoc = null;
                    lockedHeadingTicks = 20;
                    patrolHeading = findClearDirection(myLoc, player.getLocation().getYaw() + (ThreadLocalRandom.current().nextBoolean() ? 90f : -90f));
                    return;
                }
            } else {
                pursuitStuckTicks = 0;
            }

            float directHeading = (float) Math.toDegrees(Math.atan2(-dx, dz));
            float moveYaw;
            if (lockedHeadingTicks > 0) {
                // If direct heading towards pursuit target cleared the wall corner, resume direct pursuit immediately
                if (isDirectionClear(myLoc, directHeading, 2.0)) {
                    lockedHeadingTicks = 0;
                    wallDetourSign = 0f;
                    moveYaw = directHeading;
                } else {
                    moveYaw = patrolHeading;
                    lockedHeadingTicks--;
                }
            } else {
                moveYaw = directHeading;
                // Obstacle avoidance during pursuit: route around blocking walls via NavMesh or clear direction
                if (!isDirectionClear(myLoc, moveYaw, 1.2)) {
                    ArenaNavMesh mesh = bot.getManager() != null ? bot.getManager().getNavMesh() : null;
                    Location nextWp = (mesh != null) ? mesh.findNextWaypoint(myLoc, targetLoc, pathReputation) : null;
                    if (nextWp != null) {
                        double wdx = nextWp.getX() - myLoc.getX();
                        double wdz = nextWp.getZ() - myLoc.getZ();
                        moveYaw = (float) Math.toDegrees(Math.atan2(-wdx, wdz));
                    } else {
                        moveYaw = findClearDirection(myLoc, moveYaw);
                    }
                    patrolHeading = moveYaw;
                    lockedHeadingTicks = 35; // Maintain detour heading for up to 35 ticks (~1.75s) to smoothly round corner
                } else {
                    wallDetourSign = 0f;
                }
            }

            double rad = Math.toRadians(-moveYaw);
            double mx = Math.sin(rad);
            double mz = Math.cos(rad);

            bot.setRotation(moveYaw, 0f);

            double pursuitSpd = profile.pursuitSpeed * bot.getSpeedMultiplier();
            lastMoveX = mx * pursuitSpd;
            lastMoveZ = mz * pursuitSpd;
            bot.moveRel(lastMoveX, 0.0, lastMoveZ);
        } else {
            // Reached last known location: hold angle in ambush watching open corridor or scan
            if (searchTicks > 15 && ThreadLocalRandom.current().nextDouble() < (getSmartBehaviorChance() * 0.45)) {
                float aimYaw = calculateAmbushAimYaw(player, null);
                if (!Float.isNaN(aimYaw)) {
                    isPursuing = false;
                    isAmbushing = true;
                    ambushTicks = 0;
                    ambushAimYaw = aimYaw;
                    currentTarget = null;
                    lastKnownTargetLoc = null;
                    bot.moveRel(0.0, 0.0, 0.0);
                    return;
                }
            }

            searchScanYaw += 15f;
            float yaw = player.getLocation().getYaw() + (float) Math.sin(Math.toRadians(searchScanYaw)) * 30f;
            if (!isDirectionClear(myLoc, yaw, 1.8)) {
                yaw = findClearDirection(myLoc, yaw);
            }
            bot.setRotation(yaw, 0f);
            bot.moveRel(0.0, 0.0, 0.0);
            if (searchTicks > 25) {
                // Done searching this spot, resume patrol exploration
                isPursuing = false;
                currentTarget = null;
                lastKnownTargetLoc = null;
            }
        }
    }

    private void executeSearchPatrol(Player player) {
        Location myLoc = player.getLocation();
        if (myLoc == null || myLoc.getWorld() == null) return;

        // 1. Mark current location in this round's visited territory map
        long myCell = packCell(myLoc.getBlockX(), myLoc.getBlockY(), myLoc.getBlockZ());
        visitedTerritory.add(myCell);

        // Detect single 1x1x1 alcove / pocket with 1 open side: immediately escape and blacklist as red
        float pocketExit = checkSinglePocketEscape(myLoc);
        if (!Float.isNaN(pocketExit)) {
            markRedZone(myLoc, 2.0, 1200); // 60s blacklist on 1x1 pocket
            patrolHeading = pocketExit;
            lockedHeadingTicks = 35; // Step out of the pocket
            currentHuntTarget = null;
            currentCorridorWaypoint = null;
            // Instant snap rotation towards open side: never stare into corner/wall!
            bot.setRotation(pocketExit, 0f);
        }

        // High ground vantage hold: survey high ground for 3s instead of immediately jumping back down
        if (bot.isOnGround()) {
            if (!Double.isNaN(lastGroundY) && myLoc.getY() - lastGroundY >= 1.5) {
                highGroundHoldTicks = 60; // 3s hold on elevated vantage point
            }
            lastGroundY = myLoc.getY();
        }
        if (highGroundHoldTicks > 0) {
            highGroundHoldTicks--;
        }

        // 2. Spinning in place detection (circling / rotating repeatedly within small radius <= 1.5m)
        if (spinAnchor == null || !myLoc.getWorld().equals(spinAnchor.getWorld()) || myLoc.distanceSquared(spinAnchor) > 2.25) {
            spinAnchor = myLoc.clone();
            spinTicks = 0;
            spinAccumulatedAngle = 0f;
            spinLastYaw = player.getLocation().getYaw();
        } else {
            spinTicks++;
            float curYaw = player.getLocation().getYaw();
            float diff = ((curYaw - spinLastYaw + 540f) % 360f) - 180f;
            spinAccumulatedAngle += Math.abs(diff);
            spinLastYaw = curYaw;

            // Spinning/circling detected: mark path with negative reputation (red) and break out with doorway escape
            if (spinTicks >= 16) {
                if (spinAccumulatedAngle >= 200f) {
                    penalizePath(myLoc, 4);
                    currentHuntTarget = null;
                    currentCorridorWaypoint = null;
                    float roomExit = findRoomExit(myLoc);
                    if (!Float.isNaN(roomExit)) {
                        patrolHeading = roomExit;
                    } else {
                        patrolHeading = curYaw + 180f;
                    }
                    lockedHeadingTicks = 50; // Lock for 2.5s to completely leave the pocket
                }
                spinTicks = 0;
                spinAccumulatedAngle = 0f;
                spinAnchor = myLoc.clone();
            }
        }

        // 3. Track stuck status (detect getting blocked by walls/corners on ground)
        NmsPlayerHandle h = bot.getHandle();
        boolean physicallyBlocked = bot.isOnGround() && (h != null && h.isHorizontalCollision());
        if (physicallyBlocked || (lastHuntPos != null && myLoc.getWorld().equals(lastHuntPos.getWorld()) && myLoc.distanceSquared(lastHuntPos) < 0.005)) {
            huntStuckTicks++;
        } else {
            huntStuckTicks = 0;
        }
        lastHuntPos = myLoc.clone();

        // 4. If stuck trying to reach current target, penalize path, record edge as blocked and pick a new target
        if (huntStuckTicks > 12) {
            huntStuckTicks = 0;
            penalizePath(myLoc, 3);
            if (currentHuntTarget != null) {
                blockedEdges.add(packCell(currentHuntTarget.getBlockX(), currentHuntTarget.getBlockY(), currentHuntTarget.getBlockZ()));
            }
            currentHuntTarget = null;
            currentCorridorWaypoint = null;
            lockedHeadingTicks = 35;
            float turn = (wallDetourSign != 0f) ? (wallDetourSign * 90f) : (ThreadLocalRandom.current().nextBoolean() ? 90f : -90f);
            patrolHeading = findClearDirection(myLoc, patrolHeading + turn);
        }

        // 5. Macro target selection: Hunt enemy team spawn first, then unvisited NavMesh nodes across the whole arena
        ArenaNavMesh mesh = (bot.getManager() != null) ? bot.getManager().getNavMesh() : null;
        if (currentHuntTarget == null || myLoc.distanceSquared(currentHuntTarget) < 4.0) {
            currentHuntTarget = null;
            currentCorridorWaypoint = null;

            // Priority A: Search enemy team spawn
            GameManager gm = (bot.getPlugin() != null) ? bot.getPlugin().getGameManager() : null;
            GameTeam myTeam = bot.getAssignedTeam();
            if (gm != null) {
                for (Map.Entry<GameTeam, Location> entry : gm.getTeamSpawns().entrySet()) {
                    if (myTeam == null || entry.getKey() != myTeam) {
                        Location sp = entry.getValue();
                        if (sp != null && sp.getWorld() != null && sp.getWorld().equals(myLoc.getWorld())) {
                            long spCell = packCell(sp.getBlockX(), sp.getBlockY(), sp.getBlockZ());
                            if (!visitedTerritory.contains(spCell) && !blockedEdges.contains(spCell)) {
                                currentHuntTarget = sp.clone();
                                break;
                            }
                        }
                    }
                }
            }

            // Priority B: Unvisited ArenaNavMesh node (pro bots / snipers prioritize elevated positions; avoids penalized red paths)
            if (currentHuntTarget == null && mesh != null && !mesh.isEmpty()) {
                ArenaNavMesh.NavNode unvisitedNode = mesh.findNearestUnvisitedNode(myLoc, visitedTerritory, blockedEdges, bot.getLevel(), playstyle == BotPlaystyle.TACTICAL_SNIPER, pathReputation);
                if (unvisitedNode != null) {
                    if (!isNodeInRedZone(unvisitedNode.loc)) {
                        currentHuntTarget = unvisitedNode.loc.clone();
                    } else {
                        // Mark red zone node as visited so we don't pick it again or trigger Priority C wipe
                        visitedTerritory.add(packCell(unvisitedNode.loc.getBlockX(), unvisitedNode.loc.getBlockY(), unvisitedNode.loc.getBlockZ()));
                    }
                }
            }

            // Priority C: If whole map / all nodes were visited this round, clear visited memory and loop
            if (currentHuntTarget == null) {
                visitedTerritory.clear();
                blockedEdges.clear();
                if (mesh != null && !mesh.isEmpty()) {
                    for (int attempt = 0; attempt < 10; attempt++) {
                        ArenaNavMesh.NavNode node = mesh.getRandomNode();
                        if (node != null && !isNodeInRedZone(node.loc)) {
                            currentHuntTarget = node.loc.clone();
                            break;
                        }
                    }
                } else if (gm != null && gm.getCurrentZoneCenter() != null) {
                    Location center = gm.getCurrentZoneCenter();
                    double ang = ThreadLocalRandom.current().nextDouble(0, 2 * Math.PI);
                    double rad = ThreadLocalRandom.current().nextDouble(8.0, 20.0);
                    currentHuntTarget = center.clone().add(Math.cos(ang) * rad, 0, Math.sin(ang) * rad);
                }
            }
        }

        // 6. Corridor micro-routing using NavMesh Dijkstra towards macro hunt target with path reputation
        if (currentHuntTarget != null && mesh != null && !mesh.isEmpty()) {
            if (currentCorridorWaypoint == null || myLoc.distanceSquared(currentCorridorWaypoint) < 2.5) {
                currentCorridorWaypoint = mesh.findNextWaypoint(myLoc, currentHuntTarget, pathReputation);
                if (currentCorridorWaypoint == null && myLoc.distanceSquared(currentHuntTarget) > 16.0) {
                    penalizePath(currentHuntTarget, 3);
                    blockedEdges.add(packCell(currentHuntTarget.getBlockX(), currentHuntTarget.getBlockY(), currentHuntTarget.getBlockZ()));
                    currentHuntTarget = null;
                }
            }
        }

        Location targetPt = (currentCorridorWaypoint != null) ? currentCorridorWaypoint : currentHuntTarget;
        if (targetPt != null) {
            double cdx = targetPt.getX() - myLoc.getX();
            double cdz = targetPt.getZ() - myLoc.getZ();
            float desiredHeading = (float) Math.toDegrees(Math.atan2(-cdx, cdz));

            if (lockedHeadingTicks > 0) {
                // Check if the corner of the wall has been cleared: direct heading towards target is clear!
                if (isDirectionClear(myLoc, desiredHeading, 2.0)) {
                    lockedHeadingTicks = 0;
                    wallDetourSign = 0f;
                    patrolHeading = desiredHeading;
                } else {
                    lockedHeadingTicks--;
                    if (!isDirectionClear(myLoc, patrolHeading, 1.1)) {
                        patrolHeading = findClearDirection(myLoc, patrolHeading);
                        lockedHeadingTicks = 35;
                    }
                }
            } else if (isDirectionClear(myLoc, desiredHeading, 1.2)) {
                patrolHeading = desiredHeading;
                wallDetourSign = 0f;
            } else {
                patrolHeading = findClearDirection(myLoc, desiredHeading);
                lockedHeadingTicks = 35; // Maintain detour heading so bot clears the wall
            }
        } else if (Float.isNaN(patrolHeading)) {
            patrolHeading = myLoc.getYaw();
        }

        // 6. Natural head/body turn towards patrol heading: fast snap away from obstacles/walls!
        float currentYaw = player.getLocation().getYaw();
        float deltaYaw = ((patrolHeading - currentYaw + 540f) % 360f) - 180f;

        boolean facingObstacle = !isDirectionClear(myLoc, currentYaw, 1.2);
        float maxTurn = facingObstacle ? 45.0f : 14.0f;
        float turnStep = deltaYaw * (facingObstacle ? 0.65f : 0.25f);
        float minStep = Math.min(Math.abs(deltaYaw), facingObstacle ? 15.0f : 1.6f);
        if (Math.abs(turnStep) < minStep) turnStep = Math.signum(deltaYaw) * minStep;
        if (turnStep > maxTurn) turnStep = maxTurn;
        if (turnStep < -maxTurn) turnStep = -maxTurn;
        float newYaw = currentYaw + turnStep;

        float curPitch = player.getLocation().getPitch();
        float newPitch = curPitch + (0f - curPitch) * 0.12f;

        h = bot.getHandle();
        if (h != null) {
            h.setRot(newYaw, newPitch);
            h.setYHeadRot(newYaw);

            float bodyYaw = h.getYBodyRot();
            float bodyDiff = ((newYaw - bodyYaw + 540f) % 360f) - 180f;
            if (Math.abs(bodyDiff) > 30.0f) {
                h.setYBodyRot(bodyYaw + (bodyDiff > 0 ? bodyDiff - 30.0f : bodyDiff + 30.0f));
            }
        }

        // 7. Exploration movement: pause forward thrust while facing an obstacle to avoid faceplanting into walls
        CombatProfile profile = getProfile();
        double walkSpeed = profile.walkSpeed * bot.getSpeedMultiplier();
        if (facingObstacle && Math.abs(deltaYaw) > 25.0f) {
            lastMoveX = 0.0;
            lastMoveZ = 0.0;
        } else {
            double radMove = Math.toRadians(-newYaw);
            lastMoveX = Math.sin(radMove) * walkSpeed;
            lastMoveZ = Math.cos(radMove) * walkSpeed;
        }
        bot.moveRel(lastMoveX, 0.0, lastMoveZ);
    }

    private boolean isDirectionClear(Location loc, float heading, double dist) {
        return isDirectionClear(loc, heading, dist, true);
    }

    private boolean isDirectionClear(Location loc, float heading, double dist, boolean checkPlayers) {
        if (loc == null || loc.getWorld() == null) return true;
        if (isInsideOrHeadingTowardsRedZone(loc, heading, dist)) {
            return false; // Avoid entering blacklisted 1x1 pockets or 3x3-5x5 dead-end rooms unless pursuing enemy
        }
        World w = loc.getWorld();
        double rad = Math.toRadians(-heading);
        double dx = Math.sin(rad) * dist;
        double dz = Math.cos(rad) * dist;

        // Normal perpendicular vector for bot width check (hitbox radius ~0.3b)
        double perpX = Math.cos(rad) * 0.28;
        double perpZ = -Math.sin(rad) * 0.28;

        Location feet = loc.clone().add(dx, 0.2, dz);
        Location body = loc.clone().add(dx, 1.2, dz);
        Location head = loc.clone().add(dx, 1.8, dz);
        Location overhead = loc.clone().add(0, 2.1, 0);

        boolean feetSolid = feet.getBlock().getType().isSolid();
        boolean bodySolid = body.getBlock().getType().isSolid();
        boolean headSolid = head.getBlock().getType().isSolid();
        boolean overheadBlocked = overhead.getBlock().getType().isSolid();

        // 1. Center ray & step/stair/obstacle climb check
        if (feetSolid) {
            // Check if this is an ascending or descending block staircase (+30% recognition)
            if (isBlockStaircase(loc, heading, dist)) {
                return true;
            }
            if (feet.clone().add(0, 1.5, 0).getBlock().getType().isSolid()) {
                return false; // Solid wall at eye level
            }
            int obstacleHeight = 0;
            while (obstacleHeight < 4 && feet.clone().add(0, obstacleHeight, 0).getBlock().getType().isSolid()) {
                obstacleHeight++;
            }
            if (obstacleHeight == 0 || !bot.considersObstacleClimbable(obstacleHeight)) {
                return false; // Obstacle too high according to bot cards & skill factor
            }
            boolean spaceAboveObstacle = !feet.clone().add(0, obstacleHeight, 0).getBlock().getType().isSolid()
                    && !feet.clone().add(0, obstacleHeight + 1.0, 0).getBlock().getType().isSolid();
            Location overheadObstacle = loc.clone().add(0, 2.1 + (obstacleHeight - 1) * 0.8, 0);
            if (overheadBlocked || overheadObstacle.getBlock().getType().isSolid() || !spaceAboveObstacle) {
                return false; // Landing surface or ceiling overhead blocked
            }
            // Check shoulder clearance above the obstacle
            Location stepLeft = feet.clone().add(-perpX, obstacleHeight, -perpZ);
            Location stepRight = feet.clone().add(perpX, obstacleHeight, perpZ);
            if (stepLeft.getBlock().getType().isSolid() && stepRight.getBlock().getType().isSolid()) {
                return false;
            }
            // Avoid jump blocks below obstacle
            com.rounds.blocks.BlockListener bl = bot.getPlugin() != null ? bot.getPlugin().getBlockListener() : null;
            if (bl != null && (bl.isJumpBlock(feet.getBlock().getLocation()) || bl.isLocationTouchingJumpBlock(feet))) {
                return false;
            }
            return true; // Step is climbable and clear!
        } else {
            // Flat ground / open air
            if (bodySolid || headSolid) {
                return false;
            }
            // 2. Left and right shoulders width check at body height
            Location bodyLeft = loc.clone().add(dx - perpX, 1.2, dz - perpZ);
            Location bodyRight = loc.clone().add(dx + perpX, 1.2, dz + perpZ);
            if (bodyLeft.getBlock().getType().isSolid() || bodyRight.getBlock().getType().isSolid()) {
                return false;
            }
        }

        // Drop-off / cliff edge check: prevent casually walking off high parkour platforms to the floor
        if (!feetSolid && bot.isOnGround() && dist >= 0.8) {
            boolean hasFloorBelow = false;
            for (int dy = 1; dy <= 2; dy++) {
                if (loc.clone().add(dx, -dy, dz).getBlock().getType().isSolid()) {
                    hasFloorBelow = true;
                    break;
                }
            }
            if (!hasFloorBelow && (currentTarget == null || highGroundHoldTicks > 0)) {
                double dLen = Math.sqrt(dx * dx + dz * dz);
                if (dLen > 0.001 && !bot.hasParkourTargetAhead(dx / dLen, dz / dLen)) {
                    return false; // Cliff edge with steep drop and no parkour landing
                }
            }
        }

        // 3. Midpoint width check for longer rays (catches diagonal pinches along the movement path)
        if (dist >= 0.8) {
            double midDx = dx * 0.5;
            double midDz = dz * 0.5;
            Location midBodyLeft = loc.clone().add(midDx - perpX, 1.1, midDz - perpZ);
            Location midBodyRight = loc.clone().add(midDx + perpX, 1.1, midDz + perpZ);
            if (midBodyLeft.getBlock().getType().isSolid() || midBodyRight.getBlock().getType().isSolid()) {
                return false;
            }
        }

        // 4. Diagonal corner convergence check (two diagonally adjacent solid blocks touching at vertex)
        int curX = loc.getBlockX();
        int curY = loc.getBlockY();
        int curZ = loc.getBlockZ();
        int targetX = feet.getBlockX();
        int targetZ = feet.getBlockZ();

        if (curX != targetX && curZ != targetZ) {
            boolean corner1Solid = w.getBlockAt(targetX, curY + 1, curZ).getType().isSolid();
            boolean corner2Solid = w.getBlockAt(curX, curY + 1, targetZ).getType().isSolid();
            if (corner1Solid && corner2Solid) {
                return false;
            }
        }

        // 5. Strictly avoid walking into jump blocks in front on foot (prevents 20% max HP damage)
        com.rounds.blocks.BlockListener bl = bot.getPlugin() != null ? bot.getPlugin().getBlockListener() : null;
        if (bl != null) {
            Location checkLoc = loc.clone().add(dx, 0.1, dz);
            Location checkBelow = checkLoc.getBlock().getRelative(org.bukkit.block.BlockFace.DOWN).getLocation();
            Location checkAt = checkLoc.getBlock().getLocation();
            boolean touchingPad = bl.isLocationTouchingJumpBlock(checkLoc) || bl.isJumpBlock(checkBelow) || bl.isJumpBlock(checkAt);
            if (touchingPad) {
                double moveLen = Math.sqrt(dx * dx + dz * dz);
                if (moveLen > 0.001 && bot.hasParkourTargetAhead(dx / moveLen, dz / moveLen)) {
                    return true;
                }
                return false;
            }
        }

        // Avoid walking directly into another bot or player in front (avoids snake/conga line)
        if (checkPlayers && dist <= 1.5 && loc.getWorld() != null) {
            Player myPlayer = bot.getBukkitPlayer();
            for (Player other : loc.getWorld().getPlayers()) {
                if (myPlayer != null && other.getUniqueId().equals(myPlayer.getUniqueId())) continue;
                if (other.getGameMode() == GameMode.SPECTATOR || other.isDead()) continue;
                Location otherLoc = other.getLocation();
                if (Math.abs(otherLoc.getY() - loc.getY()) > 1.5) continue;
                double odx = otherLoc.getX() - feet.getX();
                double odz = otherLoc.getZ() - feet.getZ();
                if (odx * odx + odz * odz < 1.0) {
                    return false;
                }
            }
        }

        return true;
    }

    private float findClearDirection(Location loc, float currentHeading) {
        // 1. Check if ahead is a staircase, parkour, or clear step: front is NOT blocked!
        boolean frontStairs = isBlockStaircase(loc, currentHeading, 3.0);
        double radAhead = Math.toRadians(-currentHeading);
        boolean frontParkour = bot.hasParkourTargetAhead(Math.sin(radAhead), Math.cos(radAhead));
        boolean frontClearClose = isDirectionClear(loc, currentHeading, 1.2);

        // Check for 3-sided dead end (cul-de-sac / pocket rooms up to 5x5): front, left, and right blocked
        boolean frontBlocked = !frontStairs && !frontParkour && !frontClearClose && !isDirectionClear(loc, currentHeading, 3.5);
        boolean leftBlocked = !isDirectionClear(loc, currentHeading - 90f, 3.0);
        boolean rightBlocked = !isDirectionClear(loc, currentHeading + 90f, 3.0);
        if (frontBlocked && leftBlocked && rightBlocked) {
            penalizePath(loc, 4);
            consecutiveBounces = 0;
            lastTurnSign = 0f;
            currentHuntTarget = null;
            currentCorridorWaypoint = null;
            float roomExit = findRoomExit(loc);
            if (!Float.isNaN(roomExit)) {
                lockedHeadingTicks = 45;
                return roomExit;
            }
            lockedHeadingTicks = 45;
            return currentHeading + 180f;
        }

        // Try alternating angle deviations: prioritize 90 deg turns (perpendicular corridors) over 45 deg seams
        float[] offsets;
        if (wallDetourSign > 0) {
            offsets = new float[]{90f, 45f, 135f, -90f, -45f, -135f, 180f};
        } else if (wallDetourSign < 0) {
            offsets = new float[]{-90f, -45f, -135f, 90f, 45f, 135f, 180f};
        } else {
            offsets = new float[]{90f, -90f, 45f, -45f, 135f, -135f, 180f};
        }

        for (float off : offsets) {
            float test = currentHeading + off;
            // Reject inside corner seams between connected blocks!
            if (isInsideCorner(loc, test)) continue;

            if (isDirectionClear(loc, test, 1.8) || isBlockStaircase(loc, test, 2.5)) {
                float sign = Math.signum(off);
                if (sign != 0) {
                    wallDetourSign = sign;
                }
                if (sign != 0 && lastTurnSign != 0 && sign != lastTurnSign) {
                    consecutiveBounces++;
                } else if (sign != 0) {
                    consecutiveBounces = 0;
                }
                lastTurnSign = sign;

                if (consecutiveBounces >= 3) {
                    penalizePath(loc, 3);
                    consecutiveBounces = 0;
                    lastTurnSign = 0f;
                    wallDetourSign = 0f;
                    currentHuntTarget = null;
                    currentCorridorWaypoint = null;
                    float roomExit = findRoomExit(loc);
                    if (!Float.isNaN(roomExit)) {
                        lockedHeadingTicks = 45;
                        return roomExit;
                    }
                    lockedHeadingTicks = 45;
                    return currentHeading + 180f;
                }
                return test;
            }
        }

        // If standard angle deviations fail, sweep 360 to find exit or stairs
        currentHuntTarget = null;
        currentCorridorWaypoint = null;
        float roomExit = findRoomExit(loc);
        if (!Float.isNaN(roomExit)) {
            consecutiveBounces = 0;
            lastTurnSign = 0f;
            lockedHeadingTicks = 45;
            return roomExit;
        }

        consecutiveBounces = 0;
        lastTurnSign = 0f;
        lockedHeadingTicks = 45;
        return currentHeading + 180f;
    }

    /**
     * Sweep 360 degrees to detect room exit: prioritizes staircases/parkour leading out/up,
     * then open doorways. Blacklists the enclosed room as red zone for 60s so bot doesn't re-enter.
     */
    private float findRoomExit(Location loc) {
        if (loc == null || loc.getWorld() == null) return Float.NaN;

        // 1. First priority: check if any direction around the room has stairs leading up or parkour platform
        for (float deg = 0f; deg < 360f; deg += 22.5f) {
            if (isBlockStaircase(loc, deg, 3.5)) {
                return deg; // Found stairs to climb out of the room!
            }
            double r = Math.toRadians(-deg);
            if (bot.hasParkourTargetAhead(Math.sin(r), Math.cos(r))) {
                return deg; // Found parkour route out of the room!
            }
        }

        // 2. Second priority: find open doorway with longest clear distance
        float bestHeading = Float.NaN;
        double maxClearDist = 0.0;

        for (float deg = 0f; deg < 360f; deg += 22.5f) {
            double clearDist = 0.0;
            for (double d = 1.5; d <= 8.0; d += 1.0) {
                if (isDirectionClear(loc, deg, d, false)) {
                    clearDist = d;
                } else {
                    break;
                }
            }
            if (clearDist > maxClearDist && clearDist >= 2.2) {
                maxClearDist = clearDist;
                bestHeading = deg;
            }
        }
        if (!Float.isNaN(bestHeading)) {
            // Mark this enclosed room as red zone (blacklist for 60s) so bot doesn't re-enter after exiting
            markRedZone(loc, 5.0, 1200);
        }
        return bestHeading;
    }

    public void onJumpPadLaunched() {
        this.cachedLandingPlatform = null;
        this.landingPlatformCacheTicks = 0;
        this.padCooldown = 600;
    }

    public void onSafeLanding() {
        this.lockedHeadingTicks = 45; // Lock heading for 2.25s into arena interior so bot walks away from edge/wall
        this.currentHuntTarget = null;
        this.currentCorridorWaypoint = null;
        this.cachedLandingPlatform = null;
    }

    public void onCornerStuck(Location loc) {
        if (loc != null) {
            blockedEdges.add(packCell(loc.getBlockX(), loc.getBlockZ()));
        }
        currentHuntTarget = null;
        currentCorridorWaypoint = null;
        patrolStuckTicks = 0;
        patrolHeading = findClearDirection(loc, patrolHeading + (ThreadLocalRandom.current().nextBoolean() ? 90f : -90f));
        lockedHeadingTicks = 35; // Lock heading for 1.75s to walk away from corner
    }

    /**
     * Finds the nearest safe walkable location on the arena to land on during flight or jump pad launch.
     * Evaluates ArenaNavMesh nodes and map geometry, strictly steering towards arena center and away from walls/void.
     */
    public Location findSafeLandingTarget(Player player) {
        if (player == null || player.getWorld() == null) return null;
        Location pLoc = player.getLocation();
        World world = player.getWorld();
        BlockListener bl = bot.getPlugin() != null ? bot.getPlugin().getBlockListener() : null;

        double px = pLoc.getX();
        double py = pLoc.getY();
        double pz = pLoc.getZ();

        Location center = bot.getPlugin() != null && bot.getPlugin().getGameManager() != null
                ? bot.getPlugin().getGameManager().getCurrentZoneCenter()
                : null;

        double toCenterX = 0.0;
        double toCenterZ = 0.0;
        if (center != null && center.getWorld() != null && center.getWorld().equals(world)) {
            double cdx = center.getX() - px;
            double cdz = center.getZ() - pz;
            double cdist = Math.sqrt(cdx * cdx + cdz * cdz);
            if (cdist > 0.1) {
                toCenterX = cdx / cdist;
                toCenterZ = cdz / cdist;
            }
        }

        // 1. Prefer precomputed ArenaNavMesh nodes that lie in the direction of the arena center
        ArenaNavMesh mesh = bot.getManager() != null ? bot.getManager().getNavMesh() : null;
        if (mesh != null && !mesh.isEmpty()) {
            ArenaNavMesh.NavNode bestNode = null;
            double bestScore = -Double.MAX_VALUE;

            for (ArenaNavMesh.NavNode node : mesh.getAllNodes()) {
                if (node.loc.getY() > py + 35.0 || node.loc.getY() < py - 20.0) continue;
                if (bl != null && (bl.isJumpBlock(node.loc) || bl.isUpBlock(node.loc) || bl.isLocationTouchingJumpBlock(node.loc))) continue;
                if (node.breadth < 3) continue; // Require a wide platform, not an isolated 1-block pillar

                double dx = node.loc.getX() - px;
                double dz = node.loc.getZ() - pz;
                double distSq = dx * dx + dz * dz;
                if (distSq < 2.0 * 2.0) continue; // Must be at least 2 blocks away horizontally from pad

                double dot = (toCenterX != 0.0 || toCenterZ != 0.0) ? (dx * toCenterX + dz * toCenterZ) : 1.0;
                if (dot < -0.2) continue; // Do not choose nodes behind the bot towards the void/wall

                // Score balances proximity, alignment towards arena center, and platform breadth (many walkable blocks)
                double score = dot * 20.0 - Math.sqrt(distSq) + node.breadth * 15.0;
                if (score > bestScore) {
                    bestScore = score;
                    bestNode = node;
                }
            }
            if (bestNode != null) {
                return bestNode.loc.clone();
            }
        }

        // 2. Fallback: Raymarch from bot towards arena center to find safe walkable floor
        if (center != null && center.getWorld() != null && center.getWorld().equals(world)) {
            double dirX = center.getX() - px;
            double dirZ = center.getZ() - pz;
            double distToCenter = Math.sqrt(dirX * dirX + dirZ * dirZ);
            if (distToCenter <= 3.5) {
                // Near/on center 1-block island surrounded by jump pads: steer outwards to outer arena floor
                for (double angle = 0; angle < 2 * Math.PI; angle += Math.PI / 4) {
                    double outX = px + Math.cos(angle) * 5.5;
                    double outZ = pz + Math.sin(angle) * 5.5;
                    for (int dy = 2; dy >= -8; dy--) {
                        int by = (int) py + dy;
                        Block fl = world.getBlockAt((int) Math.floor(outX), by, (int) Math.floor(outZ));
                        if (fl.getType().isSolid() && !world.getBlockAt((int) Math.floor(outX), by + 1, (int) Math.floor(outZ)).getType().isSolid()) {
                            Location flLoc = fl.getLocation();
                            if (bl == null || (!bl.isJumpBlock(flLoc) && !bl.isLocationTouchingJumpBlock(flLoc))) {
                                return new Location(world, Math.floor(outX) + 0.5, by + 1.0, Math.floor(outZ) + 0.5);
                            }
                        }
                    }
                }
            } else {
                double nx = dirX / distToCenter;
                double nz = dirZ / distToCenter;
                int startY = (int) Math.max(center.getY() + 3.0, py);

                for (double d = 2.5; d <= distToCenter; d += 1.0) {
                    int bx = (int) Math.floor(px + nx * d);
                    int bz = (int) Math.floor(pz + nz * d);

                    for (int dy = 0; dy >= -18; dy--) {
                        int by = startY + dy;
                        Block floor = world.getBlockAt(bx, by, bz);
                        if (!floor.getType().isSolid()) continue;
                        Block above1 = world.getBlockAt(bx, by + 1, bz);
                        Block above2 = world.getBlockAt(bx, by + 2, bz);
                        if (above1.getType().isSolid() || above2.getType().isSolid()) continue;

                        Location floorLoc = floor.getLocation();
                        if (bl != null && (bl.isJumpBlock(floorLoc) || bl.isUpBlock(floorLoc) || bl.isLocationTouchingJumpBlock(floorLoc))) continue;

                        return new Location(world, bx + 0.5, by + 1.0, bz + 0.5);
                    }
                }
            }
            return center.clone();
        }

        // 3. Last resort fallback: check downward/nearby 8x8 blocks
        return findNearbySolidPlatform(pLoc, world, bl);
    }

    private Location findNearbySolidPlatform(Location pLoc, World world, BlockListener bl) {
        int px = pLoc.getBlockX();
        int py = pLoc.getBlockY();
        int pz = pLoc.getBlockZ();

        Location best = null;
        double minD = Double.MAX_VALUE;

        for (int r = 1; r <= 8; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.abs(dx) != r && Math.abs(dz) != r) continue;
                    int bx = px + dx;
                    int bz = pz + dz;

                    for (int dy = 4; dy >= -12; dy--) {
                        int by = py + dy;
                        Block floor = world.getBlockAt(bx, by, bz);
                        if (!floor.getType().isSolid()) continue;
                        Block above1 = world.getBlockAt(bx, by + 1, bz);
                        Block above2 = world.getBlockAt(bx, by + 2, bz);
                        if (above1.getType().isSolid() || above2.getType().isSolid()) continue;

                        Location floorLoc = floor.getLocation();
                        if (bl != null && (bl.isJumpBlock(floorLoc) || bl.isUpBlock(floorLoc) || bl.isLocationTouchingJumpBlock(floorLoc))) continue;

                        // Check platform breadth: require at least 2 adjacent solid blocks to avoid isolated 1-block pillar
                        int breadth = 0;
                        for (int ox = -1; ox <= 1; ox++) {
                            for (int oz = -1; oz <= 1; oz++) {
                                if (ox == 0 && oz == 0) continue;
                                if (world.getBlockAt(bx + ox, by, bz + oz).getType().isSolid()) breadth++;
                            }
                        }
                        if (breadth < 2) continue;

                        double d = dx * dx + dz * dz;
                        if (d < minD) {
                            minD = d;
                            best = new Location(world, bx + 0.5, by + 1.0, bz + 0.5);
                        }
                        break;
                    }
                }
            }
            if (best != null) return best;
        }
        return best;
    }

    private boolean isPlatformValid(Location loc) {
        if (loc == null || loc.getWorld() == null) return false;
        BlockListener bl = bot.getPlugin() != null ? bot.getPlugin().getBlockListener() : null;
        if (bl != null && (bl.isJumpBlock(loc) || bl.isUpBlock(loc))) return false;
        Block b = loc.getBlock().getRelative(org.bukkit.block.BlockFace.DOWN);
        if (bl != null && (bl.isJumpBlock(b.getLocation()) || bl.isUpBlock(b.getLocation()))) return false;
        return b.getType().isSolid();
    }

    private void tickCooldowns() {
        Player p = bot.getBukkitPlayer();
        if (p == null) return;
        boolean bulletTimeSlow = com.rounds.listener.LegendaryEffects.isBulletTimeActiveFor(p.getUniqueId());
        if (bulletTimeSlow && (tickCount % 6 != 0)) {
            return;
        }
        if (reactionTicks > 0) {
            reactionTicks--;
        }
        if (shootCooldown > 0) {
            shootCooldown--;
        }
        if (padCooldown > 0) {
            padCooldown--;
        }
        if (coverSearchCooldown > 0) {
            coverSearchCooldown--;
        }
        if (tacticalJumpCooldown > 0) {
            tacticalJumpCooldown--;
        }
        if (roomExitCooldown > 0) {
            roomExitCooldown--;
        }
        if (landingPlatformCacheTicks > 0) {
            landingPlatformCacheTicks--;
        }
        tickCount++;
    }

    public boolean isTeammate(Player p1, LivingEntity p2) {
        if (p1 == null || p2 == null) return false;
        if (p1.equals(p2) || p1.getUniqueId().equals(p2.getUniqueId())) return true;
        if (p2 instanceof Player p2Player) {
            // Fast path for this bot: avoid map lookups
            if (p1.equals(bot.getBukkitPlayer())) {
                GameTeam myTeam = bot.getAssignedTeam();
                if (myTeam != null) {
                    FakeBot otherBot = (bot.getManager() != null) ? bot.getManager().getBot(p2Player.getName()) : null;
                    if (otherBot != null) {
                        return myTeam == otherBot.getAssignedTeam();
                    }
                }
            }
            return RoundsEntities.isTeammate(p1.getUniqueId(), p2Player.getUniqueId());
        }
        if (p2.getPersistentDataContainer().has(com.rounds.RoundsKeys.SUMMONED_PHANTOM, org.bukkit.persistence.PersistentDataType.STRING)) {
            String summonerIdStr = p2.getPersistentDataContainer().get(com.rounds.RoundsKeys.SUMMONED_PHANTOM, org.bukkit.persistence.PersistentDataType.STRING);
            if (summonerIdStr != null) {
                try {
                    UUID summonerId = UUID.fromString(summonerIdStr);
                    if (summonerId.equals(p1.getUniqueId())) return true;
                    return RoundsEntities.isTeammate(p1.getUniqueId(), summonerId);
                } catch (IllegalArgumentException ignored) {}
            }
        }
        return false;
    }

    private LivingEntity findVisibleTarget() {
        Player player = bot.getBukkitPlayer();
        if (player == null) return null;
        Location myLoc = player.getLocation();
        LivingEntity closest = null;
        double maxDist = (bot.getPlugin() != null) ? bot.getPlugin().getRoundsConfig().getBotMaxVisionDistance() : 60.0;
        double closestDistSq = maxDist * maxDist;

        Location botEye = player.getEyeLocation();
        Vector lookDir = botEye.getDirection().normalize();
        double fovHalf = (bot.getPlugin() != null) ? (bot.getPlugin().getRoundsConfig().getBotVisionFov() / 2.0) : FOV_HALF_ANGLE_DEG;
        double minDot = Math.cos(Math.toRadians(fovHalf));

        // 1. Phantoms / hostile summons check
        for (org.bukkit.entity.Phantom phantom : player.getWorld().getEntitiesByClass(org.bukkit.entity.Phantom.class)) {
            if (!phantom.isValid() || phantom.isDead() || isTeammate(player, phantom)) continue;
            double distSq = phantom.getLocation().distanceSquared(myLoc);
            if (distSq > 30.0 * 30.0) continue;
            // Prioritize phantom targeting this bot
            if (player.equals(phantom.getTarget()) && player.hasLineOfSight(phantom)) {
                return phantom;
            }
            if (distSq < closestDistSq && player.hasLineOfSight(phantom)) {
                closestDistSq = distSq;
                closest = phantom;
            }
        }
        if (closest != null) {
            return closest;
        }

        // 2. Players check
        for (Player other : player.getWorld().getPlayers()) {
            if (other.equals(player)) continue;
            if (other.isDead() || !other.isOnline()) continue;
            if (other.getGameMode() == GameMode.SPECTATOR || other.getGameMode() == GameMode.CREATIVE) continue;
            // Chameleon / invisibility: bots cannot visually detect an invisible enemy.
            if (other.isInvisible() || other.hasPotionEffect(PotionEffectType.INVISIBILITY)) continue;
            if (bot.getPlugin() != null && bot.getPlugin().getGameManager() != null
                    && bot.getPlugin().getGameManager().isPendingCardJoiner(other.getUniqueId())) continue;
            if (isTeammate(player, other)) continue;

            // 1. Distance check FIRST (O(1) arithmetic, eliminates 90% of checks)
            Location otherLoc = other.getLocation();
            double dx = otherLoc.getX() - myLoc.getX();
            double dz = otherLoc.getZ() - myLoc.getZ();
            double distSq = dx * dx + dz * dz;
            if (distSq >= closestDistSq) continue;

            // 2. FOV cone check SECOND (cheap O(1) dot product, zero raycasts)
            Location otherEye = other.getEyeLocation();
            double edx = otherEye.getX() - botEye.getX();
            double edy = otherEye.getY() - botEye.getY();
            double edz = otherEye.getZ() - botEye.getZ();
            double eLen = Math.sqrt(edx * edx + edy * edy + edz * edz);
            if (eLen < 0.001) continue;
            double dot = (edx * lookDir.getX() + edy * lookDir.getY() + edz * lookDir.getZ()) / eLen;
            if (dot < minDot) continue;

            // 3. Line of sight raycast LAST: only for closest candidates inside vision cone
            if (!player.hasLineOfSight(other)) {
                continue;
            }

            closestDistSq = distSq;
            closest = other;
        }

        return closest;
    }

    public void clearTarget() {
        this.currentTarget = null;
        this.lastKnownTargetLoc = null;
        this.isPursuing = false;
        this.isAmbushing = false;
        this.ambushTicks = 0;
        this.coverLoc = null;
    }

    public void cleanup() {
        this.currentTarget = null;
        this.lastKnownTargetLoc = null;
        this.lastPatrolPos = null;
        this.redZones.clear();
        this.visitedTerritory.clear();
        this.blockedEdges.clear();
        this.confirmedJumpGaps.clear();
        this.pathReputation.clear();
    }
}
