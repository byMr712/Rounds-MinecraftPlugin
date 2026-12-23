package com.rounds;

import com.rounds.blocks.BlockListener;
import com.rounds.bot.BotManager;
import com.rounds.cards.CardManager;
import com.rounds.command.DebugCommands;
import com.rounds.command.RBotCommand;
import com.rounds.entity.RoundsEntities;
import com.rounds.game.GameManager;
import com.rounds.gui.CardGUIListener;
import com.rounds.gui.carddisplay.CardDisplayManager;
import com.rounds.item.GunItem;
import com.rounds.listener.JumpListener;
import com.rounds.placeholder.RoundsPlaceholders;
import com.rounds.player.PlayerDataManager;
import com.rounds.teams.TeamManager;
import com.rounds.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

public class RoundsPlugin extends JavaPlugin {

    private static RoundsPlugin instance;
    private RoundsConfig roundsConfig;
    private com.rounds.nms.NmsBridge nmsBridge;
    private GameManager gameManager;
    private TeamManager teamManager;
    private PlayerDataManager playerDataManager;
    private CardManager cardManager;
    private CardGUIListener cardGUIListener;
    private CardDisplayManager cardDisplayManager;
    private com.rounds.music.RoundMusicManager roundMusicManager;
    private BlockListener blockListener;
    private BotManager botManager;
    private com.rounds.telemetry.GameplayRecorder telemetry;
    private com.rounds.telemetry.InputCaptureService inputCapture;
    private com.rounds.bot.LearnedBehavior learnedBehavior;
    private com.rounds.bot.BotCardEvaluator botCardEvaluator;
    private com.rounds.api.impl.CustomDataManager customDataManager;
    private com.rounds.api.impl.RoundsServiceImpl roundsService;

    @Override
    public void onEnable() {
        instance = this;
        saveDefaultConfig();
        Messages.init(this);
        roundsConfig = new RoundsConfig(this);

        nmsBridge = com.rounds.nms.NmsBridgeLoader.load();
        if (nmsBridge == null) {
            getLogger().warning("No NMS bridge found on classpath (server: " + Bukkit.getMinecraftVersion()
                    + ") - bots, fake players and spectator glow will be disabled on this server");
        }

        customDataManager = new com.rounds.api.impl.CustomDataManager();
        roundsService = new com.rounds.api.impl.RoundsServiceImpl(this);
        getServer().getServicesManager().register(
            com.rounds.api.RoundsService.class,
            roundsService,
            this,
            org.bukkit.plugin.ServicePriority.Normal
        );

        teamManager = new TeamManager(this);
        playerDataManager = new PlayerDataManager(this);
        cardManager = new CardManager(this);
        gameManager = new GameManager(this);
        telemetry = new com.rounds.telemetry.GameplayRecorder(this);
        com.rounds.map.MapAutoPatcher.checkAndPatch(this, null, false, null);
        // Entities of the lobby chunk may not be registered yet during onEnable,
        // so refresh the localized map labels one tick later as well.
        getServer().getScheduler().runTaskLater(this,
                com.rounds.map.MapAutoPatcher::applyMapTextDisplaysAllWorlds, 20L);
        blockListener = new BlockListener(this);
        cardGUIListener = new CardGUIListener(this);
        cardDisplayManager = new CardDisplayManager(this);
        roundMusicManager = new com.rounds.music.RoundMusicManager(this);
        botManager = new BotManager(this);
        inputCapture = new com.rounds.telemetry.InputCaptureService(this);
        learnedBehavior = new com.rounds.bot.LearnedBehavior(this);
        botCardEvaluator = new com.rounds.bot.BotCardEvaluator(this);
        telemetry.start();

        DebugCommands.register(this);
        GunItem.register(this);
        RoundsEntities.register(this);

        var rbot = getCommand("rbot");
        if (rbot != null) {
            RBotCommand rbotCmd = new RBotCommand(botManager);
            rbot.setExecutor(rbotCmd);
            rbot.setTabCompleter(rbotCmd);
        }

        getServer().getPluginManager().registerEvents(blockListener, this);
        getServer().getPluginManager().registerEvents(cardGUIListener, this);
        getServer().getPluginManager().registerEvents(cardDisplayManager, this);
        getServer().getPluginManager().registerEvents(roundMusicManager, this);
        getServer().getPluginManager().registerEvents(gameManager, this);
        getServer().getPluginManager().registerEvents(playerDataManager, this);
        getServer().getPluginManager().registerEvents(botManager, this);
        getServer().getPluginManager().registerEvents(new com.rounds.api.impl.PluginDisableListener(this), this);
        GunItem gunItem = new GunItem();
        GunItem.setInstance(gunItem);
        getServer().getPluginManager().registerEvents(gunItem, this);
        getServer().getPluginManager().registerEvents(new RoundsEntities(), this);
        getServer().getPluginManager().registerEvents(new JumpListener(this), this);
        getServer().getPluginManager().registerEvents(new com.rounds.listener.LegendaryEffects(this), this);
        getServer().getPluginManager().registerEvents(new com.rounds.telemetry.TelemetryListener(this), this);

        // Load declarative YAML cards
        new com.rounds.api.impl.YamlCustomCardLoader(this).loadCustomCards();

        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            new RoundsPlaceholders(this).register();
            getLogger().info("PlaceholderAPI found - placeholders registered (%rounds_%)");
        } else {
            getLogger().info("PlaceholderAPI not found - builtin scoreboard or TAB integration unavailable");
        }

        com.rounds.hud.HudEngineCustomRealisation.init(this);
        gameManager.restoreGame();

        com.rounds.metrics.RoundsMetrics.init(this);

        getLogger().info("RoundsPlugin v" + getDescription().getVersion() + " enabled!");
    }

    @Override
    public void onDisable() {
        if (cardGUIListener != null) {
            cardGUIListener.restoreAllInventories();
        }
        if (com.rounds.debug.DebugSession.active) {
            com.rounds.debug.DebugLog.flushFinal("PLUGIN-DISABLE: server stopping");
            com.rounds.debug.DebugSession.clear();
        }
        com.rounds.metrics.RoundsMetrics.shutdown();
        if (telemetry != null) {
            telemetry.shutdown();
        }
        if (inputCapture != null) {
            inputCapture.shutdown();
        }
        if (botCardEvaluator != null) {
            botCardEvaluator.shutdown();
        }
        if (botManager != null) {
            botManager.despawnAll();
        }
        if (gameManager != null) {
            if (gameManager.isGameStarted()) {
                playerDataManager.saveAllFullData(null);
                gameManager.getStateManager().save(gameManager);
            }
            gameManager.shutdown();
        }
        if (playerDataManager != null) playerDataManager.saveAll();
        if (teamManager != null) teamManager.unregisterAll();
        RoundsEntities.stopCentralizedTick();
        RoundsEntities.clearAllState();
        com.rounds.listener.LegendaryEffects.resetAll();
        if (roundsService != null) {
            getServer().getServicesManager().unregister(com.rounds.api.RoundsService.class, roundsService);
        }
        if (customDataManager != null) {
            customDataManager.clearAll();
        }
        if (roundMusicManager != null) {
            roundMusicManager.stop();
        }
        com.rounds.hud.HudEngineCustomRealisation.shutdown(this);
        instance = null;
    }

    public static RoundsPlugin getInstance() { return instance; }
    public RoundsConfig getRoundsConfig() { return roundsConfig; }
    public com.rounds.nms.NmsBridge getNmsBridge() { return nmsBridge; }
    public GameManager getGameManager() { return gameManager; }
    public TeamManager getTeamManager() { return teamManager; }
    public PlayerDataManager getPlayerDataManager() { return playerDataManager; }
    public CardManager getCardManager() { return cardManager; }
    public CardGUIListener getCardGUI() { return cardGUIListener; }
    public CardDisplayManager getCardDisplay() { return cardDisplayManager; }
    public com.rounds.music.RoundMusicManager getRoundMusicManager() { return roundMusicManager; }
    public BlockListener getBlockListener() { return blockListener; }
    public BotManager getBotManager() { return botManager; }
    public com.rounds.telemetry.GameplayRecorder getTelemetry() { return telemetry; }
    public com.rounds.telemetry.InputCaptureService getInputCapture() { return inputCapture; }
    public com.rounds.bot.LearnedBehavior getLearnedBehavior() { return learnedBehavior; }
    public com.rounds.bot.BotCardEvaluator getBotCardEvaluator() { return botCardEvaluator; }
    public com.rounds.api.impl.CustomDataManager getCustomDataManager() { return customDataManager; }
    public com.rounds.api.impl.RoundsServiceImpl getRoundsService() { return roundsService; }
}
