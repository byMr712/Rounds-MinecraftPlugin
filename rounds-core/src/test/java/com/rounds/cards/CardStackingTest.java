package com.rounds.cards;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CardStackingTest {

    private static Card card(int id, double value, String effect) {
        return new Card(
                id, id,
                Map.of("en", "Test " + id),
                Map.of("en", "Test card"),
                Material.BLAZE_POWDER,
                CardRegistry.Rarity.COMMON,
                true,
                Map.of(effect, value),
                List.of(),
                null
        );
    }

    @Test
    void reviveAndNumericCardsStack() {
        assertTrue(CardStacking.isStackable(card(37, 1, "phoenix")));
        assertTrue(CardStacking.isStackable(card(89, 1, "second-wind")));
        assertTrue(CardStacking.isStackable(card(2, 4, "bullets")));
        assertTrue(CardStacking.isStackable(card(69, 0.2, "damage")));
        assertTrue(CardStacking.isStackable(card(5, 2, "bounce")));
        assertTrue(CardStacking.isStackable(card(15, 3, "decay")));
    }

    @Test
    void uniqueOrMeaninglessDuplicatesDoNotStack() {
        assertFalse(CardStacking.isStackable(card(22, 1, "bomb-bullet")));
        assertFalse(CardStacking.isStackable(card(65, 1, "toxic-cloud")));
        assertFalse(CardStacking.isStackable(card(21, 1, "empower")));
        assertFalse(CardStacking.isStackable(card(99, 1, "heal")));
        assertTrue(CardStacking.isStackable(card(50, 1, "shields-up")));
    }
}
