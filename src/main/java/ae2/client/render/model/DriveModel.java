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
package ae2.client.render.model;

import ae2.api.client.StorageCellModels;
import ae2.client.render.BasicUnbakedModel;
import ae2.core.AppEng;
import com.google.common.collect.ImmutableSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.model.ModelLoaderRegistry;
import net.minecraftforge.common.model.IModelState;
import net.minecraftforge.common.model.TRSRTransformation;

import org.jetbrains.annotations.NotNull;


import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

public class DriveModel implements BasicUnbakedModel {
    private static final org.apache.logging.log4j.Logger LOGGER =
        org.apache.logging.log4j.LogManager.getLogger(DriveModel.class);
    private static final ResourceLocation MODEL_BASE = AppEng.makeId("block/drive/drive_base");
    private static final ResourceLocation MODEL_CELL_EMPTY = AppEng.makeId("block/drive/drive_cell_empty");

    @Override
    public @NotNull Collection<ResourceLocation> getDependencies() {
        return ImmutableSet.<ResourceLocation>builder()
                           .add(MODEL_BASE)
                           .add(MODEL_CELL_EMPTY)
                           .add(StorageCellModels.getDefaultModel())
                           .addAll(StorageCellModels.models().values())
                           .build();
    }

    @Override
    public @NotNull IBakedModel bake(@NotNull IModelState state, @NotNull VertexFormat format,
                                     @NotNull Function<ResourceLocation, TextureAtlasSprite> bakedTextureGetter) {
        Map<Item, IBakedModel> cellModels = new Reference2ObjectOpenHashMap<>();

        // A cell model this client cannot bake must not take the drive (or the game) down: skip it
        // and let the default cell model stand in for that item.
        for (var entry : StorageCellModels.models().entrySet()) {
            try {
                cellModels.put(entry.getKey(),
                    ModelLoaderRegistry.getModel(entry.getValue()).bake(state, format, bakedTextureGetter));
            } catch (Exception skip) {
                LOGGER.warn("Skipping unbakeable drive cell model {}", entry.getValue(), skip);
            }
        }

        IBakedModel baseModel = bakeOrMissing(MODEL_BASE, state, format, bakedTextureGetter);
        IBakedModel defaultCellModel = bakeOrMissing(StorageCellModels.getDefaultModel(), state, format,
            bakedTextureGetter);
        IBakedModel emptyCell = bakeOrMissing(MODEL_CELL_EMPTY, state, format, bakedTextureGetter);
        cellModels.put(Items.AIR, emptyCell == null ? defaultCellModel : emptyCell);
        TRSRTransformation transform = state.apply(Optional.empty())
                                            .orElse(TRSRTransformation.identity());
        return new DriveBakedModel(baseModel, cellModels, defaultCellModel, transform);
    }

    /** Bake one model, falling back to the missing model so a bad resource never crashes startup. */
    private static IBakedModel bakeOrMissing(ResourceLocation model, IModelState state, VertexFormat format,
                                             Function<ResourceLocation, TextureAtlasSprite> textures) {
        try {
            return ModelLoaderRegistry.getModel(model).bake(state, format, textures);
        } catch (Exception broken) {
            LOGGER.warn("Falling back to the missing model for {}", model, broken);
            return net.minecraft.client.Minecraft.getMinecraft().getBlockRendererDispatcher()
                .getBlockModelShapes().getModelManager().getMissingModel();
        }
    }
}
