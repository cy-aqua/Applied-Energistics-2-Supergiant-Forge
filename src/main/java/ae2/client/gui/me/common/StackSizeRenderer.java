/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2014, AlgorithmX2, All rights reserved.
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

package ae2.client.gui.me.common;

import ae2.client.gui.GuiRenderLayers;
import ae2.core.AEConfig;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;

/**
 * @author AlgorithmX2
 * @author thatsIch
 * @version rv2
 * @since rv0
 */
public class StackSizeRenderer {
    private static void renderSizeLabelInternal(FontRenderer fontRenderer, float xPos, float yPos, String text,
                                                boolean largeFonts) {
        GlStateManager.setActiveTexture(net.minecraft.client.renderer.OpenGlHelper.defaultTexUnit);
        GlStateManager.enableTexture2D();
        GlStateManager.enableAlpha();
        GlStateManager.colorMask(true, true, true, true);
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.disableLighting();
        GlStateManager.disableDepth();
        // The glyph texture carries its shape in the alpha channel, so the text has to be blended;
        // drawing it with blending off renders the quads without any visible glyphs.
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA,
            GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA, GlStateManager.SourceFactor.ONE,
            GlStateManager.DestFactor.ZERO);
        var layout = labelLayout(xPos, yPos, fontRenderer.getStringWidth(text), largeFonts);
        final int x = layout.x();
        final int y = layout.y();
        fontRenderer.drawString(text, x + 1, y + 1, 0x413f54);
        fontRenderer.drawString(text, x, y, 0xffffff);
        GlStateManager.enableBlend();
        GlStateManager.enableDepth();
        GlStateManager.enableLighting();
    }

    public static void renderSizeLabel(FontRenderer fontRenderer, float xPos, float yPos, String text) {
        renderSizeLabel(fontRenderer, xPos, yPos, text, AEConfig.instance().isUseLargeFonts());
    }

    public static void renderSizeLabel(FontRenderer fontRenderer, float xPos, float yPos, String text,
                                       boolean largeFonts) {
        final float scaleFactor = largeFonts ? 0.85f : 0.666f;

        GlStateManager.pushMatrix();
        GlStateManager.translate(0, 0, GuiRenderLayers.ITEM_AMOUNT);
        GlStateManager.scale(scaleFactor, scaleFactor, scaleFactor);

        try {
            renderSizeLabelInternal(fontRenderer, xPos, yPos, text, largeFonts);
        } finally {
            GlStateManager.popMatrix();
        }
    }

    static LabelLayout labelLayout(float xPos, float yPos, int textWidth, boolean largeFonts) {
        float scale = largeFonts ? 0.85f : 0.666f;
        int offset = largeFonts ? 0 : -1;
        return new LabelLayout((int) ((xPos + offset + 18 - textWidth * scale) / scale),
            (int) ((yPos + offset + 16 - 5 * scale) / scale), scale);
    }
    record LabelLayout(int x, int y, float scale) {}
}
