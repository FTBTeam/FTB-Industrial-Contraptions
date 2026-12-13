package dev.ftb.mods.ftbic.block.entity.machine;

import dev.ftb.mods.ftbic.FTBICConfig;
import dev.ftb.mods.ftbic.block.FTBICElectricBlocks;
import dev.ftb.mods.ftbic.screen.PumpMenu;
import dev.ftb.mods.ftbic.util.FTBICUtils;
import dev.ftb.mods.ftbic.util.SideConfiguration;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BucketPickup;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.neoforged.neoforge.capabilities.BlockCapabilityCache;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.fluids.FluidType;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.access.ItemAccess;
import net.neoforged.neoforge.transfer.fluid.FluidResource;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.item.ItemStacksResourceHandler;
import net.neoforged.neoforge.transfer.transaction.Transaction;

public class PumpBlockEntity extends DiggingBaseBlockEntity {
    public Fluid storedFluid = Fluids.EMPTY;
    public int fluidAmount = 0;
    private BlockCapabilityCache<ResourceHandler<FluidResource>, Direction>[] fluidEjectCaches;

    public PumpBlockEntity(BlockPos pos, BlockState state) {
        super(FTBICElectricBlocks.PUMP, pos, state);
    }

    @Override
    public AbstractContainerMenu createMenu(int id, Inventory inv) {
        return new PumpMenu(id, inv, this);
    }

    @Override
    public void initProperties() {
        super.initProperties();
        diggingMineTicks = FTBICConfig.MACHINES.PUMP_MINE_TICKS.get();
        diggingMoveTicks = FTBICConfig.MACHINES.PUMP_MOVE_TICKS.get();
    }

    @Override
    protected boolean replaceFluidWithExfluid() {
        return FTBICConfig.MACHINES.PUMP_REPLACE_FLUID_EXFLUID.get();
    }

    public int getTankCapacity() {
        return FTBICConfig.MACHINES.PUMP_TANK_CAPACITY.get();
    }

    @Override
    protected void saveAdditional(ValueOutput output) {
        super.saveAdditional(output);
        if (fluidAmount > 0 && storedFluid != Fluids.EMPTY) {
            output.putInt("FluidAmount", fluidAmount);
            Identifier fluidId = BuiltInRegistries.FLUID.getKey(storedFluid);
            output.putString("Fluid", fluidId.toString());
        }
    }

    @Override
    protected void loadAdditional(ValueInput input) {
        super.loadAdditional(input);
        fluidAmount = input.getIntOr("FluidAmount", 0);
        String fluidStr = input.getStringOr("Fluid", "");
        if (!fluidStr.isEmpty()) {
            Identifier id = Identifier.parse(fluidStr);
            storedFluid = BuiltInRegistries.FLUID.getValue(ResourceKey.create(Registries.FLUID, id));
            if (storedFluid == null) storedFluid = Fluids.EMPTY;
        } else {
            storedFluid = Fluids.EMPTY;
            fluidAmount = 0;
        }
    }

    @Override
    public boolean isValidBlock(BlockState state, BlockPos pos) {
        FluidState fluid = state.getFluidState();
        return !fluid.isEmpty()
                && fluid.isSource()
                && (storedFluid == Fluids.EMPTY || fluid.getType() == storedFluid)
                && getTankCapacity() - fluidAmount >= FluidType.BUCKET_VOLUME;
    }

    @Override
    public void digBlock(BlockState state, BlockPos miningPos) {
        if (level == null || !isValidBlock(state, miningPos)) return;
        if (state.getValueOrElse(BlockStateProperties.WATERLOGGED, false)) {
            if (!level.setBlock(miningPos, state.setValue(BlockStateProperties.WATERLOGGED, false), 3)) return;
        } else if (state.getBlock() instanceof BucketPickup pickup && !(state.getBlock() instanceof LiquidBlock)) {
            if (pickup.pickupBlock(null, level, miningPos, state).isEmpty()) return;
        } else if (!level.setBlock(miningPos, fluidReplacement(), 3)) {
            return;
        }

        storedFluid = state.getFluidState().getType();
        fluidAmount += FluidType.BUCKET_VOLUME;
        setChanged();
        tryFillBucket();
    }

    public void tryFillBucket() {
        if (fluidAmount <= 0 || storedFluid == Fluids.EMPTY || inputItems.length == 0) return;
        ItemStack input = inputItems[0];
        if (input.isEmpty()) return;

        // A container may change item type when filled, as a bucket does.
        var slot = new ItemStacksResourceHandler(1);
        slot.set(0, ItemResource.of(input), 1);
        var access = ItemAccess.forHandlerIndexStrict(slot, 0);
        var handler = access.getCapability(Capabilities.Fluid.ITEM);
        if (handler == null) return;

        int inserted;
        try (Transaction tx = Transaction.openRoot()) {
            inserted = handler.insert(FluidResource.of(storedFluid), fluidAmount, tx);
            if (inserted == 0 || access.getAmount() != 1) return;
            ItemStack filled = access.getResource().toStack();
            if (!addToOutputs(filled).isEmpty()) return;
            tx.commit();
        }
        input.shrink(1);
        if (input.isEmpty()) inputItems[0] = ItemStack.EMPTY;
        fluidAmount -= inserted;
        if (fluidAmount == 0) storedFluid = Fluids.EMPTY;
        setChanged();
    }

    @Override
    public void tick() {
        super.tick();
        if (level != null && !level.isClientSide() && !isEffectivelyPaused()) tryFillBucket();
        if (autoEject) ejectFluid();
    }

    private void ejectFluid() {
        if (!(level instanceof ServerLevel serverLevel)) return;

        for (Direction dir : FTBICUtils.DIRECTIONS) {
            if (fluidAmount <= 0 || storedFluid == Fluids.EMPTY) return;
            if (!allowsTransfer(SideConfiguration.Resource.FLUIDS, dir, false)) continue;
            ResourceHandler<FluidResource> handler =
                    fluidEjectCache(serverLevel, dir).getCapability();
            if (handler == null) continue;

            int inserted;
            try (Transaction txn = Transaction.openRoot()) {
                inserted = handler.insert(FluidResource.of(storedFluid), fluidAmount, txn);
                if (inserted > 0) txn.commit();
            }
            if (inserted > 0) {
                fluidAmount -= inserted;
                if (fluidAmount <= 0) {
                    fluidAmount = 0;
                    storedFluid = Fluids.EMPTY;
                }
                setChanged();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private BlockCapabilityCache<ResourceHandler<FluidResource>, Direction> fluidEjectCache(
            ServerLevel serverLevel, Direction dir) {
        if (fluidEjectCaches == null) {
            fluidEjectCaches = new BlockCapabilityCache[FTBICUtils.DIRECTIONS.length];
        }
        BlockCapabilityCache<ResourceHandler<FluidResource>, Direction> c = fluidEjectCaches[dir.ordinal()];
        if (c == null) {
            c = BlockCapabilityCache.create(
                    Capabilities.Fluid.BLOCK, serverLevel, worldPosition.relative(dir), dir.getOpposite());
            fluidEjectCaches[dir.ordinal()] = c;
        }
        return c;
    }
}
