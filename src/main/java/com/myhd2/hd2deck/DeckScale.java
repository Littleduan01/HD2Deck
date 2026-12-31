package com.myhd2.hd2deck;

import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Player;

/** One scoped multiplier, never change the user's base value or another modifier. */
final class DeckScale {
    private static final NamespacedKey KEY = NamespacedKey.fromString("hd2deck:aboard");
    private static final double FACTOR = 1.50;

    private DeckScale() {}

    static void apply(Player player) {
        var scale = player.getAttribute(Attribute.GENERIC_SCALE);
        if (scale != null && scale.getModifier(KEY) == null) {
            scale.addTransientModifier(new AttributeModifier(KEY, FACTOR - 1,
                    AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        }
    }

    static void remove(Player player) {
        var scale = player.getAttribute(Attribute.GENERIC_SCALE);
        if (scale != null && scale.getModifier(KEY) != null) scale.removeModifier(KEY);
    }
}
