package dev.ftb.mods.ftbic.screen;

import dev.ftb.mods.ftbic.block.entity.ElectricBlockEntity;
import dev.ftb.mods.ftbic.block.entity.machine.PumpBlockEntity;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.DataSlot;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.fluids.FluidStack;

public class PumpMenu extends ElectricBlockMenu {
    public final DataSlot fluidAmount = DataSlot.standalone();
    public final DataSlot tankCapacity = DataSlot.standalone();
    public final DataSlot fluidId = DataSlot.standalone();
    public final DataSlot pausedSlot = DataSlot.standalone();

    public PumpMenu(int id, Inventory playerInv, FriendlyByteBuf buf) {
        super(FTBICMenus.PUMP.get(), id, playerInv, buf);
        addDataSlot(fluidAmount);
        addDataSlot(fluidId);
        addDataSlot(pausedSlot);
        addDataSlot(tankCapacity);
    }

    public PumpMenu(int id, Inventory playerInv, ElectricBlockEntity be) {
        super(FTBICMenus.PUMP.get(), id, playerInv, be);
        addDataSlot(fluidAmount);
        addDataSlot(fluidId);
        addDataSlot(pausedSlot);
        addDataSlot(tankCapacity);
    }

    @Override
    protected void addMachineSlots(Inventory playerInv) {
        if (blockEntity == null || blockEntity.getSlotCount() == 0) {
            machineSlotCount = 0;
            return;
        }
        ElectricBlockEntityContainer container = new ElectricBlockEntityContainer(blockEntity);
        int inputs = blockEntity.inputItems.length;
        int outputs = blockEntity.outputItems.length;
        if (inputs > 0) addSlot(new InputSlot(container, 0, 53, 17));
        if (outputs > 0) addSlot(new OutputSlot(container, inputs, 53, 53));
        machineSlotCount = inputs + outputs;
        addBatterySlot(107, 53);
        addUpgradeSlots(152);
    }

    @Override
    public void broadcastChanges() {
        if (blockEntity instanceof PumpBlockEntity pump) {
            fluidAmount.set(pump.fluidAmount);
            tankCapacity.set(pump.getTankCapacity());
            fluidId.set(BuiltInRegistries.FLUID.getId(pump.storedFluid));
            pausedSlot.set(pump.isEffectivelyPaused() ? 1 : 0);
        }
        super.broadcastChanges();
    }

    public FluidStack getStoredFluid() {
        var fluid = BuiltInRegistries.FLUID.byId(fluidId.get());
        return fluid == null || fluid == Fluids.EMPTY ? FluidStack.EMPTY : new FluidStack(fluid, fluidAmount.get());
    }

    public boolean isPaused() {
        return pausedSlot.get() == 1;
    }

    @Override
    public boolean clickMenuButton(Player player, int id) {
        if (id == 0 && blockEntity instanceof PumpBlockEntity pump) {
            if (pump.redstonePaused) {
                if (player instanceof ServerPlayer sp) {
                    sp.sendSystemMessage(
                            Component.literal("Pause is currently overridden by an active redstone signal"), true);
                }
                return true;
            }
            pump.paused = !pump.paused;
            pump.setChanged();
            return true;
        }
        return super.clickMenuButton(player, id);
    }
}
