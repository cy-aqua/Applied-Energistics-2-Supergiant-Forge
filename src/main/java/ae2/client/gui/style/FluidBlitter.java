/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2021, TeamAppliedEnergistics, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.client.gui.style;

import ae2.api.stacks.AEFluidKey;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidStack;
import org.jetbrains.annotations.Nullable;

/**
 * Creates a {@link Blitter} to draw fluids into the user interface.
 */
public final class FluidBlitter {

    private FluidBlitter() {
    }

    public static Blitter create(AEFluidKey fluidKey) {
        return create(fluidKey.toStack(1));
    }

    public static Blitter create(FluidStack stack) {
        TextureAtlasSprite sprite = getStillSprite(stack);
        Fluid fluid = stack.getFluid();
        return Blitter.sprite(sprite)
                      .colorRgb(fluid.getColor(stack))
                      .blending(true);
    }

    public static TextureAtlasSprite getStillSprite(FluidStack stack) {
        if (stack == null || stack.getFluid() == null) {
            throw new IllegalArgumentException("stack");
        }

        if (stack.amount <= 0) {
            stack = stack.copy();
            stack.amount = 1;
        }

        Fluid fluid = stack.getFluid();
        var atlas = Minecraft.getMinecraft().getTextureMapBlocks();

        TextureAtlasSprite sprite = resolveSprite(atlas, asName(fluid.getStill(stack)));
        if (sprite == null) {
            sprite = resolveSprite(atlas, asName(fluid.getStill()));
        }
        if (sprite == null) {
            sprite = resolveSprite(atlas, asName(fluid.getFlowing(stack)));
        }
        if (sprite == null) {
            sprite = resolveSprite(atlas, asName(fluid.getFlowing()));
        }
        return sprite == null ? atlas.getMissingSprite() : sprite;
    }

    private static String asName(final Object sprite) {
        return sprite == null ? null : sprite.toString();
    }

    /**
     * Forge hands out fluid sprite names both namespaced ({@code minecraft:blocks/water_still}) and
     * bare ({@code water_still}). The block atlas only knows the fully qualified block texture name,
     * so a bare name is completed before the lookup instead of silently falling back to the missing
     * sprite.
     */
    @Nullable
    private static TextureAtlasSprite resolveSprite(TextureMap atlas, @Nullable String spriteName) {
        if (spriteName == null || spriteName.isEmpty()) {
            return null;
        }

        for (String candidate : candidates(spriteName)) {
            TextureAtlasSprite sprite = atlas.getAtlasSprite(candidate);
            if (sprite != null && sprite.getIconWidth() > 0 && sprite.getIconHeight() > 0) {
                return sprite;
            }
        }
        return null;
    }

    private static String[] candidates(String spriteName) {
        String name = spriteName;
        int separator = name.indexOf(':');
        String namespace = "minecraft";
        String path = name;
        if (separator > 0) {
            namespace = name.substring(0, separator);
            path = name.substring(separator + 1);
        }

        ResourceLocation location = new ResourceLocation(namespace, path);
        String direct = location.toString();
        if (path.startsWith("blocks/") || path.startsWith("items/") || path.startsWith("entity/")) {
            return new String[] { direct };
        }
        return new String[] { direct, namespace + ":blocks/" + path };
    }
}
