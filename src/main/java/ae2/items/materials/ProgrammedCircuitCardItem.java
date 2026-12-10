/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2021, TeamAppliedEnergistics, All rights reserved.
 */

package ae2.items.materials;

import ae2.items.AEBaseItem;
import net.minecraft.client.util.ITooltipFlag;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ActionResult;
import net.minecraft.util.EnumActionResult;
import net.minecraft.util.EnumHand;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.world.World;

import java.util.List;

/**
 * Upgrade card that carries a GregTech programmed-circuit number (0-31).
 * <p>
 * The card is inserted into a pattern provider. Whenever the provider pushes a pattern it also hands
 * the configured circuit to the machine, input bus or input hatch it feeds, through GregTech's
 * {@code IGhostCircuitConfigurable} (resolved reflectively, so this mod keeps no hard dependency on
 * GregTech). Right-clicking the card in hand cycles the number; sneak-right-click cycles backwards.
 */
public class ProgrammedCircuitCardItem extends AEBaseItem {

    public static final String NBT_CIRCUIT = "programmed_circuit";
    /** GregTech uses -1 for "no circuit configured". */
    public static final int NO_CIRCUIT = -1;
    public static final int MIN_CIRCUIT = NO_CIRCUIT;
    public static final int MAX_CIRCUIT = 32;

    public ProgrammedCircuitCardItem() {
        super();
        this.setMaxStackSize(1);
    }

    public static int getCircuit(ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof ProgrammedCircuitCardItem)) {
            return 0;
        }
        NBTTagCompound tag = stack.getTagCompound();
        if (tag == null || !tag.hasKey(NBT_CIRCUIT)) {
            return 0;
        }
        return clamp(tag.getInteger(NBT_CIRCUIT));
    }

    public static void setCircuit(ItemStack stack, int circuit) {
        if (stack.isEmpty() || !(stack.getItem() instanceof ProgrammedCircuitCardItem)) {
            return;
        }
        NBTTagCompound tag = stack.getTagCompound();
        if (tag == null) {
            tag = new NBTTagCompound();
            stack.setTagCompound(tag);
        }
        tag.setInteger(NBT_CIRCUIT, clamp(circuit));
    }

    private static int clamp(int circuit) {
        if (circuit < MIN_CIRCUIT) {
            return MIN_CIRCUIT;
        }
        return Math.min(circuit, MAX_CIRCUIT);
    }

    @Override
    public ActionResult<ItemStack> onItemRightClick(World world, EntityPlayer player, EnumHand hand) {
        ItemStack held = player.getHeldItem(hand);
        if (!world.isRemote) {
            int next = getCircuit(held) + (player.isSneaking() ? -1 : 1);
            if (next > MAX_CIRCUIT) {
                next = MIN_CIRCUIT;
            } else if (next < MIN_CIRCUIT) {
                next = MAX_CIRCUIT;
            }
            setCircuit(held, next);
        }
        return new ActionResult<>(EnumActionResult.SUCCESS, held);
    }

    @Override
    public void addCheckedInformation(ItemStack stack, World world, List<String> lines, ITooltipFlag advanced) {
        super.addCheckedInformation(stack, world, lines, advanced);
        lines.add(TextFormatting.GRAY + new TextComponentTranslation("item.ae2.programmed_circuit_card.circuit",
            getCircuit(stack)).getFormattedText());
    }
}
