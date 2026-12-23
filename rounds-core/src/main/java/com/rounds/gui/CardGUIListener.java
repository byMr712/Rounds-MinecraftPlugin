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
    private final Map<UUID, ItemStack[]> savedPlayerInventories = new ConcurrentHashMap<>();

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
        restoreInventory(event.getPlayer());
        packLoadedPlayers.remove(event.getPlayer().getUniqueId());
    }

    private void hideInventory(Player player) {
        UUID uuid = player.getUniqueId();
        if (savedPlayerInventories.containsKey(uuid)) return;
        ItemStack[] contents = player.getInventory().getStorageContents();
        ItemStack[] copy = new ItemStack[contents.length];
        for (int i = 0; i < contents.length; i++) {
            copy[i] = contents[i] != null ? contents[i].clone() : null;
        }
        savedPlayerInventories.put(uuid, copy);
        player.getInventory().setStorageContents(new ItemStack[contents.length]);
    }

    private void restoreInventory(Player player) {
        if (player == null) return;
        ItemStack[] saved = savedPlayerInventories.remove(player.getUniqueId());
        if (saved != null) {
            player.getInventory().setStorageContents(saved);
        }
    }

    public void restoreAllInventories() {
        for (UUID uuid : new ArrayList<>(savedPlayerInventories.keySet())) {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null) restoreInventory(p);
            else savedPlayerInventories.remove(uuid);
        }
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

        boolean rp = hasResourcePack(viewer);
        Inventory inv;
        if (rp) {
            int glyphPage = Math.min(Math.max(1, curPage), 5);
            char pageGlyph = (char) (0xE910 + glyphPage);
            net.kyori.adventure.text.Component titleComp = net.kyori.adventure.text.Component.empty()
                    .append(net.kyori.adventure.text.Component.text("\uF008" + pageGlyph + "\uF080")
                            .font(GUI_FONT)
                            .color(net.kyori.adventure.text.format.NamedTextColor.WHITE))
                    .append(net.kyori.adventure.text.Component.text(Messages.get("card.show-title", target.getName()))
                            .color(net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY));
            inv = Bukkit.createInventory(new CardsShowHolder(target.getUniqueId(), curPage, maxPage), 54, titleComp);
        } else {
            String title = "\u00A78[\u00A76Rounds\u00A78] " + Messages.get("card.show-title", target.getName());
            inv = Bukkit.createInventory(new CardsShowHolder(target.getUniqueId(), curPage, maxPage), 54, title);
        }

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

        boolean ru = "ru".equalsIgnoreCase(Messages.getLanguageCode());
        // Bottom control row (slots 45..53): Back (45..47), Page cycle (48..50), Exit (51..53)
        List<String> infoLore = new ArrayList<>();
        infoLore.add(ChatColor.YELLOW + Messages.get("card.show-total-cards", owned.size()));
        if (maxPage > 1) {
            infoLore.add(ChatColor.GRAY + (ru ? "Нажмите, чтобы переключить страницу" : "Click to switch page"));
        }
        if (viewer.hasPermission("rounds.admin")) {
            infoLore.add("");
            infoLore.add(ChatColor.GRAY + Messages.get("card.show-admin-hint"));
        }

        String backLabel = ru ? "Назад" : "Back";
        String exitLabel = ru ? "Выход" : "Exit";
        if (rp) {
            ItemStack backBtn = invisibleButton(ChatColor.YELLOW + backLabel, List.of());
            ItemStack pageBtn = invisibleButton(ChatColor.GOLD + Messages.get("card.show-page", curPage, maxPage), infoLore);
            ItemStack exitBtn = invisibleButton(ChatColor.RED + exitLabel, List.of());
            for (int s = 45; s <= 47; s++) inv.setItem(s, backBtn);
            for (int s = 48; s <= 50; s++) inv.setItem(s, pageBtn);
            for (int s = 51; s <= 53; s++) inv.setItem(s, exitBtn);
        } else {
            ItemStack filler = makePane(Material.GRAY_STAINED_GLASS_PANE);
            for (int slot = 45; slot < 54; slot++) {
                inv.setItem(slot, filler);
            }
            ItemStack back = new ItemStack(Material.ARROW);
            ItemMeta backMeta = back.getItemMeta();
            backMeta.setDisplayName(ChatColor.YELLOW + backLabel);
            back.setItemMeta(backMeta);
            inv.setItem(46, back);

            ItemStack info = new ItemStack(Material.BOOK);
            ItemMeta infoMeta = info.getItemMeta();
            infoMeta.setDisplayName(ChatColor.GOLD + Messages.get("card.show-page", curPage, maxPage));
            infoMeta.setLore(infoLore);
            info.setItemMeta(infoMeta);
            inv.setItem(49, info);

            ItemStack exit = new ItemStack(Material.BARRIER);
            ItemMeta exitMeta = exit.getItemMeta();
            exitMeta.setDisplayName(ChatColor.RED + exitLabel);
            exit.setItemMeta(exitMeta);
            inv.setItem(52, exit);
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
        boolean ru = "ru".equalsIgnoreCase(Messages.getLanguageCode());
        String playerWord = ru ? "Игрок " : "Player ";
        Inventory inv;
        if (rp) {
            net.kyori.adventure.text.Component titleComp = net.kyori.adventure.text.Component.empty()
                    .append(net.kyori.adventure.text.Component.text("\uF008\uE901\uF080")
                            .font(GUI_FONT)
                            .color(net.kyori.adventure.text.format.NamedTextColor.WHITE))
                    .append(net.kyori.adventure.text.Component.text(playerWord + target.getName())
                            .color(net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY));
            inv = Bukkit.createInventory(new PlayerMenuHolder(target.getUniqueId()), 27, titleComp);
        } else {
            String title = "\u00A78[\u00A76Rounds\u00A78] \u00A7f" + playerWord + target.getName();
            inv = Bukkit.createInventory(new PlayerMenuHolder(target.getUniqueId()), 27, title);
            ItemStack border = makePane(Material.GRAY_STAINED_GLASS_PANE);
            for (int i = 0; i < 27; i++) {
                inv.setItem(i, border);
            }
        }

        int count = plugin.getPlayerDataManager().getData(target).getOwnedCards().size();
        String playerPrefix = ru ? "Игрок: " : "Player: ";
        String clickOpen = ru ? "Нажмите, чтобы открыть" : "Click to open";
        List<String> cl = List.of(
                ChatColor.GRAY + playerPrefix + ChatColor.WHITE + target.getName(),
                ChatColor.GRAY + (ru ? "Карт в колоде: " : "Cards in deck: ") + ChatColor.WHITE + count,
                "",
                ChatColor.DARK_GRAY + clickOpen
        );
        List<String> sl = List.of(
                ChatColor.GRAY + playerPrefix + ChatColor.WHITE + target.getName(),
                ChatColor.GRAY + (ru ? "Боевые параметры, щит и эффекты" : "Combat stats, shield and effects"),
                "",
                ChatColor.DARK_GRAY + clickOpen
        );
        String viewCards = ru ? "Посмотреть карточки" : "View cards";
        String viewStats = ru ? "Посмотреть статистику" : "View stats";
        String closeLabel = ru ? "Закрыть" : "Close";

        if (rp) {
            ItemStack cardsBtn = invisibleButton(ChatColor.GOLD + viewCards, cl);
            ItemStack statsBtn = invisibleButton(ChatColor.AQUA + viewStats, sl);
            ItemStack closeBtn = invisibleButton(ChatColor.RED + closeLabel, List.of());
            // Entire orange tile (cols 0-3, rows 0-1), blue tile (cols 5-8, rows 0-1),
            // and full-width close bar (row 2, slots 18-26) are clickable.
            for (int s : new int[]{0, 1, 2, 3, 9, 10, 11, 12}) inv.setItem(s, cardsBtn);
            for (int s : new int[]{5, 6, 7, 8, 14, 15, 16, 17}) inv.setItem(s, statsBtn);
            for (int s = 18; s <= 26; s++) inv.setItem(s, closeBtn);
        } else {
            ItemStack cardsBtn = new ItemStack(Material.BOOK);
            ItemMeta cm = cardsBtn.getItemMeta();
            cm.setDisplayName(ChatColor.GOLD + viewCards);
            cm.setLore(cl);
            cardsBtn.setItemMeta(cm);

            ItemStack statsBtn = new ItemStack(Material.COMPASS);
            ItemMeta sm = statsBtn.getItemMeta();
            sm.setDisplayName(ChatColor.AQUA + viewStats);
            sm.setLore(sl);
            statsBtn.setItemMeta(sm);

            ItemStack closeBtn = new ItemStack(Material.BARRIER);
            ItemMeta clm = closeBtn.getItemMeta();
            clm.setDisplayName(ChatColor.RED + closeLabel);
            closeBtn.setItemMeta(clm);

            inv.setItem(11, cardsBtn);
            inv.setItem(15, statsBtn);
            inv.setItem(22, closeBtn);
        }

        if (rp) {
            hideInventory(viewer);
        }
        viewer.openInventory(inv);
    }

    /**
     * Strict, structured stats viewer matching the card viewer layout.
     */
    public void openStats(Player viewer, Player target) {
        var data = plugin.getPlayerDataManager().getData(target);
        boolean rp = hasResourcePack(viewer);
        boolean ru = "ru".equalsIgnoreCase(Messages.getLanguageCode());
        String lvl = ru ? "ур. " : "lvl ";
        String backLabel = ru ? "Назад" : "Back";
        String viewCards = ru ? "Посмотреть карточки" : "View cards";
        String closeLabel = ru ? "Закрыть" : "Close";
        Inventory inv;
        if (rp) {
            net.kyori.adventure.text.Component titleComp = net.kyori.adventure.text.Component.text("\uF008\uE902")
                    .font(GUI_FONT)
                    .color(net.kyori.adventure.text.format.NamedTextColor.WHITE);
            inv = Bukkit.createInventory(new StatsViewHolder(target.getUniqueId()), 54, titleComp);
        } else {
            String title = "\u00A78[\u00A76Rounds\u00A78] \u00A7f" + (ru ? "Статистика: " : "Stats: ") + target.getName();
            inv = Bukkit.createInventory(new StatsViewHolder(target.getUniqueId()), 54, title);
            ItemStack dark = makePane(Material.BLACK_STAINED_GLASS_PANE);
            ItemStack gray = makePane(Material.GRAY_STAINED_GLASS_PANE);
            for (int i = 0; i < 54; i++) {
                inv.setItem(i, (i < 9 || i >= 45) ? gray : dark);
            }
        }

        if (rp) {
            // Put crisp invisible hitboxes over all 3 banners and 3 bottom buttons so no
            // vanilla icons clutter the artwork; hovering any pixel of a banner shows its numbers.
            var team = plugin.getTeamManager() != null ? plugin.getTeamManager().getPlayerTeam(target.getUniqueId()) : null;
            String teamLabel = formatTeamLabel(team);

            List<String> attackLore = new ArrayList<>();
            attackLore.add(ChatColor.GRAY + (ru ? "Игрок: " : "Player: ") + ChatColor.WHITE + target.getName() + " " + ChatColor.DARK_GRAY + "(" + teamLabel + ChatColor.DARK_GRAY + ")");
            attackLore.add(ChatColor.GRAY + (ru ? "Урон: " : "Damage: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.getEffectiveDamage(target)));
            attackLore.add(ChatColor.GRAY + (ru ? "Задержка атаки: " : "Attack delay: ") + ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getAttackCooldownSeconds(data)));
            if (data.atkSpeed != 0.0) {
                attackLore.add(ChatColor.GRAY + (ru ? "Модификатор: " : "Modifier: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%+.0f%%", data.atkSpeed * 100.0));
            }
            attackLore.add(ChatColor.GRAY + (ru ? "Обойма: " : "Ammo: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f / %.0f", data.ammo, data.maxAmmo));
            attackLore.add(ChatColor.GRAY + (ru ? "Пуль за выстрел: " : "Bullets/shot: ") + ChatColor.WHITE + (int) Math.max(data.bullets, 1));
            attackLore.add(ChatColor.GRAY + (ru ? "Карт в колоде: " : "Cards in deck: ") + ChatColor.WHITE + data.getOwnedCards().size());
            ItemStack attackBtn = invisibleButton(ChatColor.RED + (ru ? "Атака" : "Attack"), attackLore);

            int extraCharges = (int) Math.max(data.shieldCharge + data.doubleBlock, 0);
            int currentCharges = com.rounds.item.GunItem.getShieldCharges(target.getUniqueId());
            List<String> defenseLore = new ArrayList<>();
            defenseLore.add(ChatColor.GRAY + (ru ? "Здоровье: " : "Health: ") + ChatColor.WHITE + GameManager.formatHeartCount(target));
            defenseLore.add(ChatColor.GRAY + (ru ? "Длительность щита: " : "Shield duration: ") + ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getShieldDurationSeconds(plugin, data)));
            defenseLore.add(ChatColor.GRAY + (ru ? "КД щита: " : "Shield CD: ") + ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getActualShieldCooldownMs(plugin, data) / 1000.0));
            defenseLore.add(ChatColor.GRAY + (ru ? "Заряды щита: " : "Shield charges: ") + ChatColor.WHITE + currentCharges + " / " + (1 + extraCharges));
            defenseLore.add(ChatColor.GRAY + (ru ? "Высота прыжка: " : "Jump height: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", 2.0 + data.jumpHeight));
            if (data.decay > 0) defenseLore.add(ChatColor.GRAY + (ru ? "Распад: " : "Decay: ") + ChatColor.WHITE + fmtSec(data.decay));
            if (data.echo > 0) defenseLore.add(ChatColor.GRAY + (ru ? "Эхо блока: " : "Block echo: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.echo));
            ItemStack defenseBtn = invisibleButton(ChatColor.AQUA + (ru ? "Защита" : "Defense"), defenseLore);

            List<String> bulletLore = new ArrayList<>();
            bulletLore.add(ChatColor.GRAY + (ru ? "Перезарядка: " : "Reload: ") + ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getReloadDurationSeconds(data)));
            bulletLore.add(ChatColor.GRAY + (ru ? "Скорость пули: " : "Bullet speed: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.bulletSpeed));
            bulletLore.add(ChatColor.GRAY + (ru ? "Размер пули: " : "Bullet size: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.bigBullet));
            bulletLore.add(ChatColor.GRAY + (ru ? "Отскоки: " : "Bounces: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.bouncePl));
            bulletLore.add(ChatColor.GRAY + (ru ? "Самонаведение: " : "Homing: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.homing));
            bulletLore.add(ChatColor.GRAY + (ru ? "Дальность: " : "Range: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.atkr));
            if (data.cold > 0) bulletLore.add(ChatColor.GRAY + (ru ? "Холод: " : "Cold: ") + ChatColor.WHITE + lvl + String.format(java.util.Locale.US, "%.0f", Math.max(1, data.coldLvl)));
            if (data.poison > 0) bulletLore.add(ChatColor.GRAY + (ru ? "Яд: " : "Poison: ") + ChatColor.WHITE + lvl + String.format(java.util.Locale.US, "%.0f", Math.max(1, data.poisonLvl)));
            if (data.parazit > 0) bulletLore.add(ChatColor.GRAY + (ru ? "Паразит: " : "Parasite: ") + ChatColor.WHITE + lvl + String.format(java.util.Locale.US, "%.0f", Math.max(1, data.parazitLvl)));
            if (data.leech > 0) bulletLore.add(ChatColor.GRAY + (ru ? "Вампиризм: " : "Lifesteal: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f%%", data.leech));
            if (data.trusterLvl > 0) bulletLore.add(ChatColor.GRAY + (ru ? "Отбрасывание: " : "Knockback: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.trusterLvl));
            if (data.grow > 0) bulletLore.add(ChatColor.GRAY + (ru ? "Рост: " : "Grow: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.grow));
            if (data.empower > 0) bulletLore.add(ChatColor.GRAY + (ru ? "Усиление: " : "Empower: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.empower));
            if (data.bombBullet > 0) bulletLore.add(ChatColor.GRAY + (ru ? "Взрывные пули: " : "Explosive bullets: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.bombBullet));
            ItemStack bulletsBtn = invisibleButton(ChatColor.GOLD + (ru ? "Пули" : "Bullets"), bulletLore);

            for (int r = 0; r < 5; r++) {
                for (int c = 0; c < 3; c++) inv.setItem(r * 9 + c, attackBtn);
                for (int c = 3; c < 6; c++) inv.setItem(r * 9 + c, defenseBtn);
                for (int c = 6; c < 9; c++) inv.setItem(r * 9 + c, bulletsBtn);
            }
            ItemStack backBtn = invisibleButton(ChatColor.YELLOW + backLabel, List.of());
            ItemStack cardsBtn = invisibleButton(ChatColor.GOLD + viewCards, List.of());
            ItemStack closeBtn = invisibleButton(ChatColor.RED + closeLabel, List.of());
            for (int s = 45; s <= 47; s++) inv.setItem(s, backBtn);
            for (int s = 48; s <= 50; s++) inv.setItem(s, cardsBtn);
            for (int s = 51; s <= 53; s++) inv.setItem(s, closeBtn);

            hideInventory(viewer);
            viewer.openInventory(inv);
            return;
        }

        // Slot 4: Player header
        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        if (head.getItemMeta() instanceof org.bukkit.inventory.meta.SkullMeta skull) {
            skull.setOwningPlayer(target);
            var team = plugin.getTeamManager() != null ? plugin.getTeamManager().getPlayerTeam(target.getUniqueId()) : null;
            String teamLabel = formatTeamLabel(team);
            skull.setDisplayName(ChatColor.GOLD + target.getName());
            skull.setLore(List.of(
                    ChatColor.GRAY + (ru ? "Команда: " : "Team: ") + teamLabel,
                    ChatColor.GRAY + (ru ? "Карт: " : "Cards: ") + ChatColor.WHITE + data.getOwnedCards().size()
            ));
            head.setItemMeta(skull);
        }
        inv.setItem(4, head);

        // Row 2: Core combat stats
        inv.setItem(19, statItem(Material.RED_DYE, ru ? "Здоровье" : "Health",
                ChatColor.WHITE + GameManager.formatHeartCount(target)));
        inv.setItem(20, statItem(Material.IRON_SWORD, ru ? "Урон" : "Damage",
                ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.getEffectiveDamage(target))));
        List<String> atkLore = new ArrayList<>();
        atkLore.add(ChatColor.GRAY + (ru ? "Задержка: " : "Delay: ") + ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getAttackCooldownSeconds(data)));
        if (data.atkSpeed != 0.0) {
            atkLore.add(ChatColor.GRAY + (ru ? "Модификатор: " : "Modifier: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%+.0f%%", data.atkSpeed * 100.0));
        }
        inv.setItem(21, statItem(Material.FEATHER, ru ? "Скорость атаки" : "Attack speed", atkLore));
        inv.setItem(22, statItem(Material.ARROW, ru ? "Патроны и пули" : "Ammo and bullets", List.of(
                ChatColor.GRAY + (ru ? "Обойма: " : "Ammo: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f / %.0f", data.ammo, data.maxAmmo),
                ChatColor.GRAY + (ru ? "Пуль за выстрел: " : "Bullets/shot: ") + ChatColor.WHITE + (int) Math.max(data.bullets, 1)
        )));
        inv.setItem(23, statItem(Material.SPECTRAL_ARROW, ru ? "Баллистика" : "Ballistics", List.of(
                ChatColor.GRAY + (ru ? "Скорость пули: " : "Bullet speed: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.bulletSpeed),
                ChatColor.GRAY + (ru ? "Размер пули: " : "Bullet size: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.bigBullet)
        )));
        inv.setItem(24, statItem(Material.CLOCK, ru ? "Перезарядка" : "Reload",
                ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getReloadDurationSeconds(data))));
        inv.setItem(25, statItem(Material.SLIME_BALL, ru ? "Рикошет и наводка" : "Bounce and homing", List.of(
                ChatColor.GRAY + (ru ? "Отскоки: " : "Bounces: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.bouncePl),
                ChatColor.GRAY + (ru ? "Самонаведение: " : "Homing: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.homing)
        )));

        // Row 3: Shield, Mobility & Effects
        int extraCharges = (int) Math.max(data.shieldCharge + data.doubleBlock, 0);
        int currentCharges = com.rounds.item.GunItem.getShieldCharges(target.getUniqueId());
        inv.setItem(29, statItem(Material.SHIELD, ru ? "Щит" : "Shield", List.of(
                ChatColor.GRAY + (ru ? "Длительность: " : "Duration: ") + ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getShieldDurationSeconds(plugin, data)),
                ChatColor.GRAY + (ru ? "Перезарядка: " : "Cooldown: ") + ChatColor.WHITE + fmtSec(com.rounds.item.GunItem.getActualShieldCooldownMs(plugin, data) / 1000.0),
                ChatColor.GRAY + (ru ? "Заряды: " : "Charges: ") + ChatColor.WHITE + currentCharges + " / " + (1 + extraCharges)
        )));
        inv.setItem(31, statItem(Material.RABBIT_FOOT, ru ? "Мобильность и дальность" : "Mobility and range", List.of(
                ChatColor.GRAY + (ru ? "Высота прыжка: " : "Jump height: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", 2.0 + data.jumpHeight),
                ChatColor.GRAY + (ru ? "Дальность атаки: " : "Attack range: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.atkr)
        )));

        List<String> effLore = new ArrayList<>();
        if (data.cold > 0) effLore.add(ChatColor.GRAY + (ru ? "Холод: " : "Cold: ") + ChatColor.WHITE + lvl + String.format(java.util.Locale.US, "%.0f", Math.max(1, data.coldLvl)));
        if (data.poison > 0) effLore.add(ChatColor.GRAY + (ru ? "Яд: " : "Poison: ") + ChatColor.WHITE + lvl + String.format(java.util.Locale.US, "%.0f", Math.max(1, data.poisonLvl)));
        if (data.parazit > 0) effLore.add(ChatColor.GRAY + (ru ? "Паразит: " : "Parasite: ") + ChatColor.WHITE + lvl + String.format(java.util.Locale.US, "%.0f", Math.max(1, data.parazitLvl)));
        if (data.leech > 0) effLore.add(ChatColor.GRAY + (ru ? "Вампиризм: " : "Lifesteal: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f%%", data.leech));
        if (data.trusterLvl > 0) effLore.add(ChatColor.GRAY + (ru ? "Отбрасывание: " : "Knockback: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.trusterLvl));
        if (effLore.isEmpty()) effLore.add(ChatColor.DARK_GRAY + (ru ? "Нет активных эффектов" : "No active effects"));
        inv.setItem(33, statItem(Material.BREWING_STAND, ru ? "Боевые эффекты" : "Combat effects", effLore));

        // Row 4: Special mechanics
        List<String> specLore = new ArrayList<>();
        if (data.grow > 0) specLore.add(ChatColor.GRAY + (ru ? "Рост: " : "Grow: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.1f", data.grow));
        if (data.empower > 0) specLore.add(ChatColor.GRAY + (ru ? "Усиление: " : "Empower: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.empower));
        if (data.bombBullet > 0) specLore.add(ChatColor.GRAY + (ru ? "Взрывные пули: " : "Explosive bullets: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.bombBullet));
        if (data.bombOnBlock > 0) specLore.add(ChatColor.GRAY + (ru ? "Бомбы при блоке: " : "Block bombs: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.bombOnBlock));
        if (data.decay > 0) specLore.add(ChatColor.GRAY + (ru ? "Распад: " : "Decay: ") + ChatColor.WHITE + fmtSec(data.decay));
        if (data.echo > 0) specLore.add(ChatColor.GRAY + (ru ? "Эхо блока: " : "Block echo: ") + ChatColor.WHITE + String.format(java.util.Locale.US, "%.0f", data.echo));
        if (specLore.isEmpty()) specLore.add(ChatColor.DARK_GRAY + (ru ? "Нет особых эффектов" : "No special effects"));
        inv.setItem(40, statItem(Material.ENCHANTED_BOOK, ru ? "Особые эффекты" : "Special effects", specLore));

        // Bottom control row
        ItemStack back = new ItemStack(Material.ARROW);
        ItemMeta bm = back.getItemMeta();
        bm.setDisplayName(ChatColor.YELLOW + backLabel);
        back.setItemMeta(bm);
        inv.setItem(45, back);

        ItemStack cardsBtn = new ItemStack(Material.BOOK);
        ItemMeta cm = cardsBtn.getItemMeta();
        cm.setDisplayName(ChatColor.GOLD + viewCards);
        cardsBtn.setItemMeta(cm);
        inv.setItem(49, cardsBtn);

        ItemStack close = new ItemStack(Material.BARRIER);
        ItemMeta clm = close.getItemMeta();
        clm.setDisplayName(ChatColor.RED + closeLabel);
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

    private static String formatTeamLabel(com.rounds.teams.TeamManager.GameTeam team) {
        boolean ru = "ru".equalsIgnoreCase(Messages.getLanguageCode());
        if (team == null) return ChatColor.GRAY + (ru ? "БЕЗ КОМАНДЫ" : "NONE");
        String label = switch (team) {
            case BLUE -> ru ? "СИНЯЯ" : "BLUE";
            case RED -> ru ? "КРАСНАЯ" : "RED";
            case YELLOW -> ru ? "ЖЁЛТАЯ" : "YELLOW";
            case GREEN -> ru ? "ЗЕЛЁНАЯ" : "GREEN";
        };
        return team.getColor() + label;
    }

    private static String fmtSec(double seconds) {
        String unit = "ru".equalsIgnoreCase(Messages.getLanguageCode()) ? "с" : "s";
        return String.format(java.util.Locale.US, "%.2f " + unit, Math.max(0.0, seconds));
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
            if (rawSlot >= 45 && rawSlot <= 47 && target != null) {
                openPlayerMenu(player, target);
                player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, SoundCategory.RECORDS, 0.7f, 1.0f);
            } else if (rawSlot >= 48 && rawSlot <= 50 && target != null) {
                openShow(player, target, 1);
                player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, SoundCategory.RECORDS, 0.7f, 1.0f);
            } else if (rawSlot >= 51 && rawSlot <= 53) {
                player.closeInventory();
            }
            return;
        }

        if (event.getInventory().getHolder() instanceof CardsShowHolder showHolder) {
            event.setCancelled(true);
            int rawSlot = event.getRawSlot();
            Player target = Bukkit.getPlayer(showHolder.getTargetId());

            if (rawSlot >= 45 && rawSlot <= 47) {
                if (target != null) {
                    openPlayerMenu(player, target);
                    player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, SoundCategory.RECORDS, 0.7f, 1.0f);
                }
                return;
            } else if (rawSlot >= 48 && rawSlot <= 50) {
                if (target != null && showHolder.getMaxPage() > 1) {
                    int nextPage = (showHolder.getPage() % showHolder.getMaxPage()) + 1;
                    openShow(player, target, nextPage);
                    player.playSound(player.getLocation(), org.bukkit.Sound.ITEM_BOOK_PAGE_TURN, SoundCategory.RECORDS, 0.7f, 1.2f);
                }
                return;
            } else if (rawSlot >= 51 && rawSlot <= 53) {
                player.closeInventory();
                player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, SoundCategory.RECORDS, 0.7f, 1.0f);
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
        InventoryHolder holder = event.getInventory().getHolder();
        if (holder instanceof PlayerMenuHolder || holder instanceof StatsViewHolder) {
            UUID uuid = player.getUniqueId();
            Bukkit.getScheduler().runTask(plugin, () -> {
                Player p = Bukkit.getPlayer(uuid);
                if (p == null || !p.isOnline()) return;
                InventoryHolder top = p.getOpenInventory().getTopInventory().getHolder();
                if (!(top instanceof PlayerMenuHolder) && !(top instanceof StatsViewHolder)) {
                    restoreInventory(p);
                }
            });
            return;
        }
        if (!(holder instanceof CardGUIHolder)) return;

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
