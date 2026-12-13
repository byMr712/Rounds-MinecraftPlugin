package com.rounds.cards;

import java.util.Locale;
import java.util.Set;

/**
 * Central rule for which card families may be taken more than once.
 *
 * <p>Stackable cards add their effect on every copy. Non-stackable cards are
 * unique mechanics: a second copy would not make sense (for example a second
 * "explosive bullets" flag or a second poison cloud trigger). The list is
 * intentionally effect-based so custom cards with purely numeric effects such
 * as "+5 bullets, -30% damage" stack automatically, while a custom card with a
 * unique trigger does not.</p>
 */
public final class CardStacking {

    private static final Set<String> NON_STACKABLE_EFFECTS = Set.of(
            // Unique flags / one-shot abilities.
            "empower", "emp", "implode", "shockwave", "stun", "silence-aura", "cold-aura",
            "homing-on-block", "teleport", "sneaky", "heal", "cold",
            "bomb-bullet", "bomb-on-block", "toxic-cloud", "refresh", "tactical-reload",
            "no-party", "highlight", "chameleon", "skyfall", "overheat",
            "bullet-time", "temporal-recall", "radiance",
            // Meta / command cards.
            "abyssal", "card-bonus", "random-legendary"
    );

    private CardStacking() {}

    public static boolean isStackable(Card card) {
        if (card == null || card.getEffects() == null || card.getEffects().isEmpty()) return false;
        for (String raw : card.getEffects().keySet()) {
            if (NON_STACKABLE_EFFECTS.contains(canonical(raw))) return false;
        }
        return true;
    }

    public static String canonical(String key) {
        if (key == null) return "";
        String normalized = key.toLowerCase(Locale.ROOT).replace('_', '-');
        return switch (normalized) {
            case "max-ammo" -> "ammo";
            case "bullet-speed" -> "bullet-speed";
            case "hp-cost" -> "hp-cost";
            case "cold-level" -> "cold-level";
            case "poison-level" -> "poison-level";
            case "homing-on-block" -> "homing-on-block";
            case "big-bullet" -> "big-bullet";
            case "bomb-bullet" -> "bomb-bullet";
            case "bomb-on-block" -> "bomb-on-block";
            case "target-bounce", "tg-bounce" -> "bounce";
            case "truster", "truster-lvl" -> "truster";
            case "attack-speed-reload" -> "reload";
            case "lifesteal-aura" -> "lifesteal-aura";
            case "block-cd", "block-cooldown", "shield-cooldown", "shield-cd" -> "block-cd";
            case "reload-speed" -> "reload-speed";
            case "hp-boost-on-hit" -> "hp-boost-on-hit";
            case "ammo-per-hit" -> "ammo-per-hit";
            case "blood-furry" -> "blood-furry";
            case "storm-caller" -> "storm-caller";
            case "second-wind" -> "second-wind";
            case "bullet-rain" -> "bullet-rain";
            case "frost-armor" -> "frost-armor";
            case "no-party" -> "no-party";
            case "blood-cartridge" -> "blood-cartridge";
            case "blood-cartridge-hp-cost" -> "blood-cartridge-hp-cost";
            case "blood-cartridge-dmg-bonus" -> "blood-cartridge-dmg-bonus";
            case "spite-razorwire" -> "spite-razorwire";
            case "razorwire-shards" -> "razorwire-shards";
            case "razorwire-radius" -> "razorwire-radius";
            case "razorwire-damage" -> "razorwire-damage";
            case "razorwire-homing" -> "razorwire-homing";
            case "razorwire-lifesteal" -> "razorwire-lifesteal";
            case "temporal-recall" -> "temporal-recall";
            case "bullet-time" -> "bullet-time";
            case "tactical-reload" -> "tactical-reload";
            case "parazit-level" -> "parazit-level";
            default -> normalized;
        };
    }
}
