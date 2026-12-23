package com.rounds.gui;

import com.rounds.RoundsPlugin;
import com.rounds.cards.Card;
import com.rounds.cards.CardManager;
import com.rounds.game.GameManager;
import com.rounds.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.SoundCategory;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class CardGUIListener implements Listener {

    private final RoundsPlugin plugin;
    private final Map<UUID, List<Card>> openGUIs = new ConcurrentHashMap<>();
    private final java.util.Set<UUID> pendingBotChoices = ConcurrentHashMap.newKeySet();
    private final java.util.Set<UUID> packLoadedPlayers = ConcurrentHashMap.newKeySet();

    private static final int SIZE = 27;
    private static final net.kyori.adventure.key.Key CARD_LARGE_FONT = net.kyori.adventure.key.Key.key("rounds", "card_large");
    private static final net.kyori.adventure.key.Key GUI_FONT = net.kyori.adventure.key.Key.key("rounds", "gui");

    public boolean hasResourcePack(Player player) {
        if (player == null) return false;
        if (packLoadedPlayers.contains(player.getUniqueId())) return true;
        // Fallback: server.properties packs finish loading in CONFIGURATION phase before PLAY,
        // so ask Paper's live status directly when available.
        try {
            Object status = player.getClass().getMethod("getResourcePackStatus").invoke(player);
            if (status == org.bukkit.event.player.PlayerResourcePackStatusEvent.Status.SUCCESSFULLY_LOADED) {
                packLoadedPlayers.add(player.getUniqueId());
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static int[] getCardSlots(int count) {
        if (count <= 0) return new int[0];
        count = Math.min(count, 9);
        int[] slots = new int[count];
        int start = 13 - count / 2;
        for (int i = 0; i < count; i++) {
            slots[i] = start + i;
        }
        return slots;
    }

    public CardGUIListener(RoundsPlugin plugin) {
        this.plugin = plugin;
    }

    public void cleanupPlayer(UUID uuid) {
        openGUIs.remove(uuid);
        pendingBotChoices.remove(uuid);
        packLoadedPlayers.remove(uuid);
    }

    @EventHandler
    public void onPlayerQuitPack(org.bukkit.event.player.PlayerQuitEvent event) {
        packLoadedPlayers.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onResourcePackStatus(org.bukkit.event.player.PlayerResourcePackStatusEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        switch (event.getStatus()) {
            case SUCCESSFULLY_LOADED -> packLoadedPlayers.add(uuid);
            case DECLINED, FAILED_DOWNLOAD, FAILED_RELOAD, INVALID_URL, DISCARDED -> packLoadedPlayers.remove(uuid);
            default -> {}
        }
    }

    public void open(Player player, List<Card> cards) {
        String title = "\u00A78[\u00A76Rounds\u00A78] " + Messages.get("card.gui-title");
        Inventory inv = Bukkit.createInventory(new CardGUIHolder(), SIZE, title);

        int[] slots = getCardSlots(cards.size());
        for (int i = 0; i < cards.size() && i < slots.length; i++) {
            inv.setItem(slots[i], cards.get(i).createItemStack());
        }

        openGUIs.put(player.getUniqueId(), cards);
        player.openInventory(inv);

        if (plugin.getBotManager() != null && plugin.getBotManager().isBot(player)) {
            if (!pendingBotChoices.add(player.getUniqueId())) return;
            // Human-like card thinking delay: 1 to 10 seconds, average around 3-5s
            double delaySec = 1.0 + java.util.concurrent.ThreadLocalRandom.current().nextDouble() * 3.0
                    + java.util.concurrent.ThreadLocalRandom.current().nextDouble() * 4.0;
            if (java.util.concurrent.ThreadLocalRandom.current().nextDouble() < 0.20) {
                delaySec += java.util.concurrent.ThreadLocalRandom.current().nextDouble() * 2.0;
            }
            long maxTicks = (plugin != null && plugin.getRoundsConfig() != null)
                    ? plugin.getRoundsConfig().getCardSelectionTicks()
                    : 200L;
            long delayTicks = Math.min(maxTicks, Math.max(20L, (long) (delaySec * 20.0)));

            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                pendingBotChoices.remove(player.getUniqueId());
                if (player.isOnline() && !player.isDead()) {
                    com.rounds.bot.FakeBot bot = plugin.getBotManager().getBot(player.getName());
                    int slot;
                    String reason = "random";
                    if (bot != null && plugin.getBotCardEvaluator() != null) {
                        com.rounds.bot.BotCardEvaluator.Choice choice =
                                plugin.getBotCardEvaluator().choose(bot, cards);
                        slot = Math.max(0, Math.min(cards.size() - 1, choice.slot()));
                        reason = choice.reason();
                        plugin.getTelemetry().onCardScore(bot, cards, choice.scores(), reason);
                    } else {
                        slot = java.util.concurrent.ThreadLocalRandom.current().nextInt(Math.max(1, cards.size()));
                    }
                    plugin.getCardManager().selectCard(player, slot);
                    player.closeInventory();
                }
            }, delayTicks);
        }
    }

    public void openShow(Player viewer, Player target) {
        openShow(viewer, target, 1);
    }

    public void openShow(Player viewer, Player target, int page) {
        List<Card> owned = new ArrayList<>();
        // Chronological order: preserves the exact order cards were obtained (oldest first, newest last)
        for (int id : plugin.getPlayerDataManager().getData(target).getOwnedCards()) {
            Card card = plugin.getCardManager().getRegistry().getCard(id);
            if (card != null) owned.add(card);
        }

        int pageSize = 45;
        int maxPage = Math.max(1, (int) Math.ceil((double) owned.size() / pageSize));
        int curPage = Math.min(Math.max(1, page), maxPage);

        String title = "\u00A78[\u00A76Rounds\u00A78] " + Messages.get("card.show-title", target.getName());
        Inventory inv = Bukkit.createInventory(new CardsShowHolder(target.getUniqueId(), curPage, maxPage), 54, title);

        if (owned.isEmpty()) {
            ItemStack empty = new ItemStack(Material.BARRIER);
            ItemMeta meta = empty.getItemMeta();
            meta.setDisplayName(ChatColor.RED + Messages.get("card.show-empty"));
            empty.setItemMeta(meta);
            inv.setItem(22, empty);
        } else {
            String lang = Messages.getLanguageCode();
            int startIndex = (curPage - 1) * pageSize;
            int endIndex = Math.min(startIndex + pageSize, owned.size());
            for (int i = startIndex; i < endIndex; i++) {
                Card card = owned.get(i);
                ItemStack item = card.createItemStack(lang, false);
                ItemMeta meta = item.getItemMeta();
                if (meta != null) {
                    int cp = card.getGlyphCodepoint();
                    if (card instanceof com.rounds.api.impl.CustomCardAdapter adapter
                            && adapter.getCustomCard().getGlyph() != null) {
                        cp = adapter.getCustomCard().getGlyph();
                    }
                    if (cp > 0) {
                        // 2x card glyph as the sole tooltip line (no overlapping description text).
                        meta.displayName(net.kyori.adventure.text.Component.text(String.valueOf((char) cp))
                                .font(CARD_LARGE_FONT)
                                .color(net.kyori.adventure.text.format.NamedTextColor.WHITE)
                                .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
                        meta.lore(java.util.Collections.emptyList());
                        meta.addItemFlags(org.bukkit.inventory.ItemFlag.values());
                    }
                    item.setItemMeta(meta);
                }
                inv.setItem(i - startIndex, item);
            }
        }

        // Bottom control row (slots 45..53)
        ItemStack filler = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta fillerMeta = filler.getItemMeta();
        fillerMeta.setDisplayName(" ");
        filler.setItemMeta(fillerMeta);

        for (int slot = 45; slot < 54; slot++) {
            inv.setItem(slot, filler);
        }

        if (curPage > 1) {
            ItemStack prev = new ItemStack(Material.ARROW);
            ItemMeta prevMeta = prev.getItemMeta();
            prevMeta.setDisplayName(ChatColor.GREEN + Messages.get("card.show-prev", curPage - 1, maxPage));
            prev.setItemMeta(prevMeta);
            inv.setItem(45, prev);
        } else {
            ItemStack prevInactive = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
            ItemMeta prevMeta = prevInactive.getItemMeta();
            prevMeta.setDisplayName(ChatColor.GRAY + Messages.get("card.show-no-prev"));
            prevInactive.setItemMeta(prevMeta);
            inv.setItem(45, prevInactive);
        }

        ItemStack info = new ItemStack(Material.BOOK);
        ItemMeta infoMeta = info.getItemMeta();
        infoMeta.setDisplayName(ChatColor.GOLD + Messages.get("card.show-page", curPage, maxPage));
        List<String> infoLore = new ArrayList<>();
        infoLore.add(ChatColor.YELLOW + Messages.get("card.show-total-cards", owned.size()));
        if (viewer.hasPermission("rounds.admin")) {
            infoLore.add("");
            infoLore.add(ChatColor.GRAY + Messages.get("card.show-admin-hint"));
        }
        infoMeta.setLore(infoLore);
        info.setItemMeta(infoMeta);
        inv.setItem(49, info);

        if (curPage < maxPage) {
            ItemStack next = new ItemStack(Material.ARROW);
            ItemMeta nextMeta = next.getItemMeta();
            nextMeta.setDisplayName(ChatColor.GREEN + Messages.get("card.show-next", curPage + 1, maxPage));
            next.setItemMeta(nextMeta);
            inv.setItem(53, next);
        } else {
            ItemStack nextInactive = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
            ItemMeta nextMeta = nextInactive.getItemMeta();
            nextMeta.setDisplayName(ChatColor.GRAY + Messages.get("card.show-no-next"));
            nextInactive.setItemMeta(nextMeta);
            inv.setItem(53, nextInactive);
        }

        viewer.openInventory(inv);
    }

    /**
     * Compact choice menu opened when clicking a player's name in the card-picked chat message.
     */
    private static ItemStack invisibleButton(String name, List<String> lore) {
        ItemStack item = new ItemStack(Material.PAPER);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(name);
        if (lore != null) meta.setLore(lore);
        meta.setCustomModelData(71200);
        // Paper 1.21.4+ / 26.x modern item_model component (safe fallback via reflection)
        try {
            meta.getClass().getMethod("setItemModel", org.bukkit.NamespacedKey.class)
                    .invoke(meta, new org.bukkit.NamespacedKey("rounds", "invisible"));
        } catch (Throwable ignored) {}
        meta.addItemFlags(org.bukkit.inventory.ItemFlag.values());
        item.setItemMeta(meta);
        return item;
    }

    public void openPlayerMenu(Player viewer, Player target) {
        boolean rp = hasResourcePack(viewer);
        Inventory inv;
        if (rp) {
            net.kyori.adventure.text.Component titleComp = net.kyori.adventure.text.Component.empty()
                    .append(net.kyori.adventure.text.Component.text("\uF008\uE901\uF080")
                            .font(GUI_FONT)
                            .color(net.kyori.adventure.text.format.NamedTextColor.WHITE))
                    .append(net.kyori.adventure.text.Component.text("Игрок " + target.getName())
                            .color(net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY));
            inv = Bukkit.createInventory(new PlayerMenuHolder(target.getUniqueId()), 27, titleComp);
        } else {
            String title = "\u00A78[\u00A76Rounds\u00A78] \u00A7fИгрок " + target.getName();
            inv = Bukkit.createInventory(new PlayerMenuHolder(target.getUniqueId()), 27, title);
            ItemStack border = makePane(Material.GRAY_STAINED_GLASS_PANE);
            for (int i = 0; i < 27; i++) {
                inv.setItem(i, border);
            }
        }

        int count = plugin.getPlayerDataManager().getData(target).getOwnedCards().size();
        List<String> cl = List.of(
                ChatColor.GRAY + "Игрок: " + ChatColor.WHITE + target.getName(),
                ChatColor.GRAY + "Карт в колоде: " + ChatColor.WHITE + count,
                "",
                ChatColor.DARK_GRAY + "Нажмите, чтобы открыть"
        );
        List<String> sl = List.of(
                ChatColor.GRAY + "Игрок: " + ChatColor.WHITE + target.getName(),
                ChatColor.GRAY + "Боевые параметры, щит и эффекты",
                "",
                ChatColor.DARK_GRAY + "Нажмите, чтобы открыть"
        );

        if (rp) {
            ItemStack cardsBtn = invisibleButton(ChatColor.GOLD + "Посмотреть карточки", cl);
            ItemStack statsBtn = invisibleButton(ChatColor.AQUA + "Посмотреть статистику", sl);
            ItemStack closeBtn = invisibleButton(ChatColor.RED + "Закрыть", List.of());
            // Entire orange tile (cols 0-3, rows 0-1), blue tile (cols 5-8, rows 0-1),
            // and full-width close bar (row 2, slots 18-26) are clickable.
            for (int s : new int[]{0, 1, 2, 3, 9, 10, 11, 12}) inv.setItem(s, cardsBtn);
            for (int s : new int[]{5, 6, 7, 8, 14, 15, 16, 17}) inv.setItem(s, statsBtn);
            for (int s = 18; s <= 26; s++) inv.setItem(s, closeBtn);
        } else {
            ItemStack cardsBtn = new ItemStack(Material.BOOK);
            ItemMeta cm = cardsBtn.getItemMeta();
            cm.setDisplayName(ChatColor.GOLD + "Посмотреть карточки");
            cm.setLore(cl);
            cardsBtn.setItemMeta(cm);

            ItemStack statsBtn = new ItemStack(Material.COMPASS);
            ItemMeta sm = statsBtn.getItemMeta();
            sm.setDisplayName(ChatColor.AQUA + "Посмотреть статистику");
            sm.setLore(sl);
            statsBtn.setItemMeta(sm);

            ItemStack closeBtn = new ItemStack(Material.BARRIER);
            ItemMeta clm = closeBtn.getItemMeta();
            clm.setDisplayName(ChatColor.RED + "Закрыть");
            closeBtn.setItemMeta(clm);

            inv.setItem(11, cardsBtn);
            inv.setItem(15, statsBtn);
            inv.setItem(22, closeBtn);
        }

        viewer.openInventory(inv);
    }

    /**
     * Strict, structured stats viewer matching the card viewer layout.
     */
    public void openStats(Player viewer, Player target) {
        var data = plugin.getPlayerDataManager().getData(target);
        boolean rp = hasResourcePack(viewer);
        Inventory inv;
        if (rp) {
            net.kyori.adventure.text.Component titleComp = net.kyori.adventure.text.Component.text("\uF008\uE902")
                    .font(GUI_FONT)
                    .color(net.kyori.adventure.text.format.NamedTextColor.WHITE);
            inv = Bukkit.createInventory(new StatsViewHolder(target.getUniqueId()), 54, titleComp);
        } else {
            String title = "\u00A78[\u00A76Rounds\u00A78] \u00A7fСтатистика: " + target.getName();
            inv = Bukkit.createInventory(new StatsViewHolder(target.getUniqueId()), 54, title);
            ItemStack dark = makePane(Material.BLACK_STAINED_GLASS_PANE);
            ItemStack gray = makePane(Material.GRAY_STAINED_GLASS_PANE);
            for (int i = 0; i < 54; i++) {
                inv.setItem(i, (i < 9 || i >= 45) ? gray : dark);
            }
        }

        // Slot 4: Player header
        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        if (head.getItemMeta() instanceof org.bukkit.inventory.meta.SkullMeta skull) {
            skull.setOwningPlayer(target);
            var team = plugin.getTeamManager() != null ? plugin.getTeamManager().getPlayerTeam(target.getUniqueId()) : null;
            String teamLabel = team != null ? team.getColor() + team.name() : ChatColor.GRAY + "NONE";
            skull.setDisplayName(ChatColor.GOLD + target.getName());
            skull.setLore(List.of(
                    ChatColor.GRAY + "Команда: " + teamLabel,
                    ChatColor.GRAY + "Карт: " + ChatColor.WHITE + data.getOwnedCards().size()
            ));
            head.setItemMeta(skull);
        }
        inv.setItem(4, head);

        // Row 2: Core combat stats
        inv.setItem(19, statItem(Material.RED_DYE, "Здоровье",
                ChatColor.WHITE + GameManager.formatHeartCount(target)));
        inv.setItem(20, statItem(Material.IRON_SWORD, "Урон",
                ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.getEffectiveDamage(target))));
        List<String> atkLore = new ArrayList<>();
        atkLore.add(ChatColor.GRAY + "Задержка: " + ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getAttackCooldownSeconds(data)));
        if (data.atkSpeed != 0.0) {
            atkLore.add(ChatColor.GRAY + "Модификатор: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%+.0f%%", data.atkSpeed * 100.0));
        }
        inv.setItem(21, statItem(Material.FEATHER, "Скорость атаки", atkLore));
        inv.setItem(22, statItem(Material.ARROW, "Патроны и пули", List.of(
                ChatColor.GRAY + "Обойма: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f / %.0f", data.ammo, data.maxAmmo),
                ChatColor.GRAY + "Пуль за выстрел: " + ChatColor.WHITE + (int) Math.max(data.bullets, 1)
        )));
        inv.setItem(23, statItem(Material.SPECTRAL_ARROW, "Баллистика", List.of(
                ChatColor.GRAY + "Скорость пули: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.bulletSpeed),
                ChatColor.GRAY + "Размер пули: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.bigBullet)
        )));
        inv.setItem(24, statItem(Material.CLOCK, "Перезарядка",
                ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getReloadDurationSeconds(data))));
        inv.setItem(25, statItem(Material.SLIME_BALL, "Рикошет и наводка", List.of(
                ChatColor.GRAY + "Отскоки: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.bouncePl),
                ChatColor.GRAY + "Самонаведение: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.homing)
        )));

        // Row 3: Shield, Mobility & Effects
        int extraCharges = (int) Math.max(data.shieldCharge + data.doubleBlock, 0);
        int currentCharges = com.rounds.item.GunItem.getShieldCharges(target.getUniqueId());
        inv.setItem(29, statItem(Material.SHIELD, "Щит", List.of(
                ChatColor.GRAY + "Длительность: " + ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getShieldDurationSeconds(plugin, data)),
                ChatColor.GRAY + "Перезарядка: " + ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getActualShieldCooldownMs(plugin, data) / 1000.0),
                ChatColor.GRAY + "Заряды: " + ChatColor.WHITE + currentCharges + " / " + (1 + extraCharges)
        )));
        inv.setItem(31, statItem(Material.RABBIT_FOOT, "Мобильность и дальность", List.of(
                ChatColor.GRAY + "Высота прыжка: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", 2.0 + data.jumpHeight),
                ChatColor.GRAY + "Дальность атаки: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.atkr)
        )));

        List<String> effLore = new ArrayList<>();
        if (data.cold > 0) effLore.add(ChatColor.GRAY + "Холод: " + ChatColor.WHITE + "ур. " + String.format(java.util.Locale.US, "%.0f", Math.max(1, data.coldLvl)));
        if (data.poison > 0) effLore.add(ChatColor.GRAY + "Яд: " + ChatColor.WHITE + "ур. " + String.format(java.util.Locale.US, "%.0f", Math.max(1, data.poisonLvl)));
        if (data.parazit > 0) effLore.add(ChatColor.GRAY + "Паразит: " + ChatColor.WHITE + "ур. " + String.format(java.util.Locale.US, "%.0f", Math.max(1, data.parazitLvl)));
        if (data.leech > 0) effLore.add(ChatColor.GRAY + "Вампиризм: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f%%", data.leech));
        if (data.trusterLvl > 0) effLore.add(ChatColor.GRAY + "Отбрасывание: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.trusterLvl));
        if (effLore.isEmpty()) effLore.add(ChatColor.DARK_GRAY + "Нет активных эффектов");
        inv.setItem(33, statItem(Material.BREWING_STAND, "Боевые эффекты", effLore));

        // Row 4: Special mechanics
        List<String> specLore = new ArrayList<>();
        if (data.grow > 0) specLore.add(ChatColor.GRAY + "Рост: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.grow));
        if (data.empower > 0) specLore.add(ChatColor.GRAY + "Усиление: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.empower));
        if (data.bombBullet > 0) specLore.add(ChatColor.GRAY + "Взрывные пули: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.bombBullet));
        if (data.bombOnBlock > 0) specLore.add(ChatColor.GRAY + "Бомбы при блоке: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.bombOnBlock));
        if (data.decay > 0) specLore.add(ChatColor.GRAY + "Распад: " + ChatColor.WHITE + fmtSec(data.decay));
        if (data.echo > 0) specLore.add(ChatColor.GRAY + "Эхо блока: " + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.echo));
        if (specLore.isEmpty()) specLore.add(ChatColor.DARK_GRAY + "Нет особых эффектов");
        inv.setItem(40, statItem(Material.ENCHANTED_BOOK, "Особые эффекты", specLore));

        // Bottom control row
        ItemStack back = new ItemStack(Material.ARROW);
        ItemMeta bm = back.getItemMeta();
        bm.setDisplayName(ChatColor.YELLOW + "Назад");
        back.setItemMeta(bm);
        inv.setItem(45, back);

        ItemStack cardsBtn = new ItemStack(Material.BOOK);
        ItemMeta cm = cardsBtn.getItemMeta();
        cm.setDisplayName(ChatColor.GOLD + "Посмотреть карточки");
        cardsBtn.setItemMeta(cm);
        inv.setItem(49, cardsBtn);

        ItemStack close = new ItemStack(Material.BARRIER);
        ItemMeta clm = close.getItemMeta();
        clm.setDisplayName(ChatColor.RED + "Закрыть");
        close.setItemMeta(clm);
        inv.setItem(53, close);

        viewer.openInventory(inv);
    }

    private static ItemStack makePane(Material mat) {
        ItemStack pane = new ItemStack(mat);
        ItemMeta meta = pane.getItemMeta();
        meta.setDisplayName(" ");
        pane.setItemMeta(meta);
        return pane;
    }

    private static ItemStack statItem(Material mat, String name, String value) {
        return statItem(mat, name, List.of(value));
    }

    private static ItemStack statItem(Material mat, String name, List<String> lore) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.GOLD + name);
        meta.setLore(lore);
        meta.addItemFlags(org.bukkit.inventory.ItemFlag.HIDE_ATTRIBUTES);
        item.setItemMeta(meta);
        return item;
    }

    private static String fmtSec(double seconds) {
        return String.format(java.util.Locale.US, "%.2f с", Math.max(0.0, seconds));
    }    public void openCardActionMenu(Player admin, Player target, Card card, int cardIndex, int returnPage) {
        String lang = Messages.getLanguageCode();
        String title = "\u00A78[\u00A76Rounds\u00A78] " + Messages.get("card.action-menu-title");
        Inventory inv = Bukkit.createInventory(new CardActionHolder(target.getUniqueId(), card.getId(), cardIndex, returnPage), 27, title);

        ItemStack filler = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta fillerMeta = filler.getItemMeta();
        fillerMeta.setDisplayName(" ");
        filler.setItemMeta(fillerMeta);
        for (int i = 0; i < 27; i++) {
            inv.setItem(i, filler);
        }

        // Slot 13: Card info
        inv.setItem(13, card.createItemStack(lang, false));

        // Slot 11: Duplicate button
        ItemStack dupItem = new ItemStack(Material.EMERALD_BLOCK);
        ItemMeta dupMeta = dupItem.getItemMeta();
        dupMeta.setDisplayName(ChatColor.GREEN + "" + ChatColor.BOLD + Messages.get("card.action-duplicate-title"));
        List<String> dupLore = new ArrayList<>();
        dupLore.add(ChatColor.GRAY + Messages.get("card.action-duplicate-desc", target.getName()));
        dupLore.add("");
        dupLore.add(ChatColor.YELLOW + Messages.get("card.action-click-duplicate"));
        dupMeta.setLore(dupLore);
        dupItem.setItemMeta(dupMeta);
        inv.setItem(11, dupItem);

        // Slot 15: Delete button
        ItemStack delItem = new ItemStack(Material.REDSTONE_BLOCK);
        ItemMeta delMeta = delItem.getItemMeta();
        delMeta.setDisplayName(ChatColor.RED + "" + ChatColor.BOLD + Messages.get("card.action-delete-title"));
        List<String> delLore = new ArrayList<>();
        delLore.add(ChatColor.GRAY + Messages.get("card.action-delete-desc", target.getName()));
        delLore.add("");
        delLore.add(ChatColor.RED + Messages.get("card.action-click-delete"));
        delMeta.setLore(delLore);
        delItem.setItemMeta(delMeta);
        inv.setItem(15, delItem);

        // Slot 22: Back button
        ItemStack backItem = new ItemStack(Material.ARROW);
        ItemMeta backMeta = backItem.getItemMeta();
        backMeta.setDisplayName(ChatColor.YELLOW + Messages.get("card.action-back"));
        backItem.setItemMeta(backMeta);
        inv.setItem(22, backItem);

        admin.openInventory(inv);
    }

    public void rotateAllCards() {
        for (Map.Entry<UUID, List<Card>> entry : openGUIs.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) continue;
            if (!(player.getOpenInventory().getTopInventory().getHolder() instanceof CardGUIHolder)) continue;

            int count = (plugin != null && plugin.getRoundsConfig() != null)
                    ? plugin.getRoundsConfig().getCardSelectionCount()
                    : 5;
            List<Card> newCards = plugin.getCardManager().getRegistry().getRandomCards(count, player);
            entry.setValue(newCards);
            plugin.getCardManager().replacePendingCards(entry.getKey(), newCards);

            Inventory inv = player.getOpenInventory().getTopInventory();
            inv.clear();
            int[] slots = getCardSlots(newCards.size());
            for (int i = 0; i < newCards.size() && i < slots.length; i++) {
                inv.setItem(slots[i], newCards.get(i).createItemStack());
            }
        }
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;

        if (event.getInventory().getHolder() instanceof PlayerMenuHolder menuHolder) {
            event.setCancelled(true);
            int rawSlot = event.getRawSlot();
            Player target = Bukkit.getPlayer(menuHolder.getTargetId());
            int col = rawSlot % 9;
            if (rawSlot >= 18 && rawSlot <= 26) {
                player.closeInventory();
            } else if (rawSlot >= 0 && rawSlot < 18 && col <= 3 && target != null) {
                openShow(player, target, 1);
                player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, SoundCategory.RECORDS, 0.7f, 1.0f);
            } else if (rawSlot >= 0 && rawSlot < 18 && col >= 5 && target != null) {
                openStats(player, target);
                player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, SoundCategory.RECORDS, 0.7f, 1.0f);
            }
            return;
        }

        if (event.getInventory().getHolder() instanceof StatsViewHolder statsHolder) {
            event.setCancelled(true);
            int rawSlot = event.getRawSlot();
            Player target = Bukkit.getPlayer(statsHolder.getTargetId());
            if (rawSlot == 45 && target != null) {
                openPlayerMenu(player, target);
                player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, SoundCategory.RECORDS, 0.7f, 1.0f);
            } else if (rawSlot == 49 && target != null) {
                openShow(player, target, 1);
                player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, SoundCategory.RECORDS, 0.7f, 1.0f);
            } else if (rawSlot == 53) {
                player.closeInventory();
            }
            return;
        }

        if (event.getInventory().getHolder() instanceof CardsShowHolder showHolder) {
            event.setCancelled(true);
            int rawSlot = event.getRawSlot();
            Player target = Bukkit.getPlayer(showHolder.getTargetId());

            if (rawSlot == 45 && showHolder.getPage() > 1) {
                if (target != null) {
                    openShow(player, target, showHolder.getPage() - 1);
                    player.playSound(player.getLocation(), org.bukkit.Sound.ITEM_BOOK_PAGE_TURN, SoundCategory.RECORDS, 0.7f, 1.2f);
                }
                return;
            } else if (rawSlot == 53 && showHolder.getPage() < showHolder.getMaxPage()) {
                if (target != null) {
                    openShow(player, target, showHolder.getPage() + 1);
                    player.playSound(player.getLocation(), org.bukkit.Sound.ITEM_BOOK_PAGE_TURN, SoundCategory.RECORDS, 0.7f, 1.2f);
                }
                return;
            }

            // Check if admin clicked a card (slots 0..44)
            if (rawSlot >= 0 && rawSlot < 45 && player.hasPermission("rounds.admin")) {
                if (target == null) return;
                var data = plugin.getPlayerDataManager().getData(target);
                int cardIndex = (showHolder.getPage() - 1) * 45 + rawSlot;
                List<Integer> owned = data.getOwnedCards();
                if (cardIndex < 0 || cardIndex >= owned.size()) return;

                int cardId = owned.get(cardIndex);
                Card card = plugin.getCardManager().getRegistry().getCard(cardId);
                if (card != null) {
                    openCardActionMenu(player, target, card, cardIndex, showHolder.getPage());
                    player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, SoundCategory.RECORDS, 0.7f, 1.0f);
                }
            }
            return;
        }

        if (event.getInventory().getHolder() instanceof CardActionHolder actionHolder) {
            event.setCancelled(true);
            int rawSlot = event.getRawSlot();
            Player target = Bukkit.getPlayer(actionHolder.getTargetId());
            Card card = plugin.getCardManager().getRegistry().getCard(actionHolder.getCardId());
            String lang = Messages.getLanguageCode();

            if (rawSlot == 11) { // Duplicate card
                if (target != null && card != null) {
                    boolean ok = plugin.getCardManager().duplicateCardToPlayer(target, card);
                    if (ok) {
                        player.sendMessage(ChatColor.GREEN + Messages.get("card.action-duplicated-msg", card.getColoredName(lang), target.getName()));
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, SoundCategory.RECORDS, 0.7f, 1.2f);
                    }
                    openShow(player, target, actionHolder.getReturnPage());
                }
            } else if (rawSlot == 15) { // Delete card
                if (target != null && card != null) {
                    plugin.getCardManager().removeCardFromPlayer(target, actionHolder.getCardIndex());
                    player.sendMessage(ChatColor.RED + Messages.get("card.action-deleted-msg", card.getColoredName(lang), target.getName()));
                    player.playSound(player.getLocation(), org.bukkit.Sound.BLOCK_ANVIL_BREAK, SoundCategory.RECORDS, 0.7f, 1.0f);
                    openShow(player, target, actionHolder.getReturnPage());
                }
            } else if (rawSlot == 22) { // Back
                if (target != null) {
                    openShow(player, target, actionHolder.getReturnPage());
                    player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, SoundCategory.RECORDS, 0.7f, 1.0f);
                }
            }
            return;
        }

        if (!(event.getInventory().getHolder() instanceof CardGUIHolder)) return;
        event.setCancelled(true);

        if (event.getClick() == org.bukkit.event.inventory.ClickType.NUMBER_KEY) {
            return;
        }

        int rawSlot = event.getRawSlot();
        if (rawSlot < 0 || rawSlot >= SIZE) return;

        List<Card> cards = openGUIs.get(player.getUniqueId());
        if (cards == null || cards.isEmpty()) return;

        int[] slots = getCardSlots(cards.size());
        int cardIndex = -1;
        for (int i = 0; i < slots.length; i++) {
            if (rawSlot == slots[i]) {
                cardIndex = i;
                break;
            }
        }
        if (cardIndex < 0 || cardIndex >= cards.size()) return;

        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || clicked.getType() == Material.BLACK_STAINED_GLASS_PANE
                || clicked.getType() == Material.GRAY_STAINED_GLASS_PANE) return;

        plugin.getCardManager().selectCard(player, cardIndex);
        openGUIs.remove(player.getUniqueId());
        player.closeInventory();
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player)) return;
        if (event.getInventory().getHolder() instanceof CardGUIHolder
                || event.getInventory().getHolder() instanceof CardsShowHolder
                || event.getInventory().getHolder() instanceof CardActionHolder
                || event.getInventory().getHolder() instanceof PlayerMenuHolder
                || event.getInventory().getHolder() instanceof StatsViewHolder) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        if (!(event.getInventory().getHolder() instanceof CardGUIHolder)) return;

        openGUIs.remove(player.getUniqueId());

        CardManager cm = plugin.getCardManager();
        if (!cm.isPendingPick(player.getUniqueId())) return;

        GameManager gm = plugin.getGameManager();
        if (gm.getState() != GameManager.GameState.CARDS) return;

        List<Card> cards = cm.getPendingCards(player.getUniqueId());
        if (cards == null) return;

        UUID uuid = player.getUniqueId();
        Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null && p.isOnline() && gm.getState() == GameManager.GameState.CARDS && cm.isPendingPick(uuid)) {
                open(p, cm.getPendingCards(uuid));
            }
        }, 1L);
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        CardManager cm = plugin.getCardManager();
        if (!cm.isPendingPick(player.getUniqueId())) return;

        GameManager gm = plugin.getGameManager();
        if (gm.getState() != GameManager.GameState.CARDS) return;

        List<Card> cards = cm.getPendingCards(player.getUniqueId());
        if (cards == null) return;

        UUID uuid = player.getUniqueId();
        Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null && p.isOnline() && gm.getState() == GameManager.GameState.CARDS && cm.isPendingPick(uuid)) {
                open(p, cm.getPendingCards(uuid));
            }
        }, 10L);
    }

    public static class CardGUIHolder implements InventoryHolder {
        @Override
        public Inventory getInventory() {
            return null;
        }
    }

    public static class CardsShowHolder implements InventoryHolder {
        private final UUID targetId;
        private final int page;
        private final int maxPage;

        public CardsShowHolder(UUID targetId, int page, int maxPage) {
            this.targetId = targetId;
            this.page = page;
            this.maxPage = maxPage;
        }

        public UUID getTargetId() { return targetId; }
        public int getPage() { return page; }
        public int getMaxPage() { return maxPage; }

        @Override
        public Inventory getInventory() {
            return null;
        }
    }

    public static class PlayerMenuHolder implements InventoryHolder {
        private final UUID targetId;
        public PlayerMenuHolder(UUID targetId) { this.targetId = targetId; }
        public UUID getTargetId() { return targetId; }
        @Override public Inventory getInventory() { return null; }
    }

    public static class StatsViewHolder implements InventoryHolder {
        private final UUID targetId;
        public StatsViewHolder(UUID targetId) { this.targetId = targetId; }
        public UUID getTargetId() { return targetId; }
        @Override public Inventory getInventory() { return null; }
    }

    public static class CardActionHolder implements InventoryHolder {
        private final UUID targetId;
        private final int cardId;
        private final int cardIndex;
        private final int returnPage;

        public CardActionHolder(UUID targetId, int cardId, int cardIndex, int returnPage) {
            this.targetId = targetId;
            this.cardId = cardId;
            this.cardIndex = cardIndex;
            this.returnPage = returnPage;
        }

        public UUID getTargetId() { return targetId; }
        public int getCardId() { return cardId; }
        public int getCardIndex() { return cardIndex; }
        public int getReturnPage() { return returnPage; }

        @Override
        public Inventory getInventory() {
            return null;
        }
    }
}
