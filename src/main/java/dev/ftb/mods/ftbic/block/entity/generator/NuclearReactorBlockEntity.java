package dev.ftb.mods.ftbic.block.entity.generator;

import dev.ftb.mods.ftbic.FTBICConfig;
import dev.ftb.mods.ftbic.block.BurntReinforcedCableBlock;
import dev.ftb.mods.ftbic.block.FTBICElectricBlocks;
import dev.ftb.mods.ftbic.block.NuclearReactorChamberBlock;
import dev.ftb.mods.ftbic.block.ReinforcedCableBlock;
import dev.ftb.mods.ftbic.item.reactor.NuclearReactor;
import dev.ftb.mods.ftbic.item.reactor.ReactorItem;
import dev.ftb.mods.ftbic.screen.NuclearReactorMenu;
import dev.ftb.mods.ftbic.sound.FTBICSounds;
import dev.ftb.mods.ftbic.util.FTBICUtils;
import dev.ftb.mods.ftbic.util.NuclearExplosion;
import dev.ftb.mods.ftbic.util.NuclearFallout;
import dev.ftb.mods.ftbic.util.ReactorDesign;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.Containers;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import org.jetbrains.annotations.Nullable;

public class NuclearReactorBlockEntity extends GeneratorBlockEntity {
    public static final int TICKS_PER_CYCLE = 20;

    public final NuclearReactor reactor;
    public int timeUntilNextCycle;
    public int debugSpeed;
    private boolean pendingChamberRecompute = true;
    private double cachedEnvCooling = 1.0D;

    @Nullable
    private ReactorDesign plannedDesign;

    @Nullable
    public ReactorDesign getPlannedDesign() {
        return plannedDesign;
    }

    public boolean setPlannedDesign(@Nullable ReactorDesign design) {
        if (design != null && !design.isValid()) return false;
        plannedDesign = design;
        setChanged();
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
        return true;
    }

    /** Fill empty slots only; existing components and their data are never replaced. */
    public int buildPlannedDesign(Inventory inventory) {
        if (plannedDesign == null || !plannedDesign.isValid() || !reactor.paused || reactor.allowRedstoneControl)
            return -1;
        recomputeActiveColumns();
        if (plannedDesign.chambers() + 3 > reactor.activeColumns) return -2;
        int placed = 0;
        for (ReactorDesign.DesignSlot target : plannedDesign.slots()) {
            if (!inputItems[target.slot()].isEmpty()) continue;
            var required = ReactorDesign.resolveItem(target);
            for (int i = 0; i < 36; i++) {
                ItemStack source = inventory.getItem(i);
                if (source.is(required) && !((ReactorItem) required).isItemBroken(source)) {
                    setStackInSlot(target.slot(), source.split(1));
                    placed++;
                    break;
                }
            }
        }
        if (placed > 0) {
            inventory.setChanged();
            setChanged();
        }
        return placed;
    }

    public NuclearReactorBlockEntity(BlockPos pos, BlockState state) {
        super(FTBICElectricBlocks.NUCLEAR_REACTOR, pos, state);
        reactor = new NuclearReactor(inputItems);
    }

    @Override
    public AbstractContainerMenu createMenu(int id, Inventory inv) {
        recomputeActiveColumns();
        return new NuclearReactorMenu(id, inv, this);
    }

    @Override
    public void initProperties() {
        super.initProperties();
        maxEnergyOutputTransfer = FTBICConfig.ENERGY.IV_TRANSFER_RATE.get();
    }

    @Override
    public boolean savePlacer() {
        return true;
    }

    @Override
    public boolean isItemValid(int slot, ItemStack stack) {
        if (slot < 0 || slot >= reactor.inputItems.length) return false;
        int col = slot % NuclearReactor.MAX_COLUMNS;
        int row = slot / NuclearReactor.MAX_COLUMNS;
        if (row >= NuclearReactor.ROWS) return false;
        if (col >= reactor.activeColumns) return false;
        return stack.isEmpty() || stack.getItem() instanceof ReactorItem;
    }

    @Override
    public boolean isSlotExtractable(int slot) {
        if (slot < 0 || slot >= reactor.inputItems.length) return false;
        int col = slot % NuclearReactor.MAX_COLUMNS;
        return col < reactor.activeColumns;
    }

    @Override
    protected List<BlockPos> energyOutputPositions() {
        List<BlockPos> positions = new ArrayList<>();
        positions.add(worldPosition);
        if (level != null) {
            for (Direction dir : FTBICUtils.DIRECTIONS) {
                BlockPos pos = worldPosition.relative(dir);
                if (level.getBlockState(pos).getBlock() instanceof NuclearReactorChamberBlock) {
                    positions.add(pos);
                }
            }
        }
        return positions;
    }

    public int countAttachedChambers() {
        if (level == null) return 0;
        int n = 0;
        for (Direction dir : FTBICUtils.DIRECTIONS) {
            if (level.getBlockState(worldPosition.relative(dir)).getBlock() instanceof NuclearReactorChamberBlock) {
                n++;
            }
        }
        return Math.min(6, n);
    }

    public void recomputeActiveColumns() {
        if (level == null) return;
        cachedEnvCooling = computeEnvCooling();
        int target = 3 + countAttachedChambers();
        if (target == reactor.activeColumns) return;
        int previous = reactor.activeColumns;
        reactor.activeColumns = target;
        if (target < previous) {
            ejectFromColumns(target, previous);
        }
        setChanged();
        level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
    }

    public double computeEnvCooling() {
        if (level == null) return 1.0D;
        double max = FTBICConfig.NUCLEAR.WATER_COOLING_MULTIPLIER.get();
        if (max <= 1.0D) return 1.0D;
        int waterFaces = 0;
        int totalFaces = 0;
        for (Direction dir : FTBICUtils.DIRECTIONS) {
            BlockPos neighborPos = worldPosition.relative(dir);
            if (level.getBlockState(neighborPos).getBlock() instanceof NuclearReactorChamberBlock) {
                for (Direction chamberDir : FTBICUtils.DIRECTIONS) {
                    if (chamberDir == dir.getOpposite()) continue;
                    BlockPos chamberNeighbor = neighborPos.relative(chamberDir);
                    if (isNeutralForCooling(chamberNeighbor)) continue;
                    totalFaces++;
                    if (isWater(level.getFluidState(chamberNeighbor))) waterFaces++;
                }
            } else {
                if (isNeutralForCooling(neighborPos)) continue;
                totalFaces++;
                if (isWater(level.getFluidState(neighborPos))) waterFaces++;
            }
        }
        if (totalFaces <= 0) return 1.0D;
        return 1.0D + ((double) waterFaces / (double) totalFaces) * (max - 1.0D);
    }

    private static boolean isWater(FluidState fluid) {
        return !fluid.isEmpty() && fluid.is(FluidTags.WATER);
    }

    private boolean isNeutralForCooling(BlockPos pos) {
        var block = level.getBlockState(pos).getBlock();
        return block instanceof ReinforcedCableBlock || block instanceof BurntReinforcedCableBlock;
    }

    private void ejectFromColumns(int fromCol, int toColExclusive) {
        if (level == null || level.isClientSide()) return;
        for (int y = 0; y < NuclearReactor.ROWS; y++) {
            for (int x = fromCol; x < toColExclusive; x++) {
                int idx = NuclearReactor.slotIndex(x, y);
                ItemStack stack = inputItems[idx];
                if (!stack.isEmpty()) {
                    Containers.dropItemStack(
                            level,
                            worldPosition.getX() + 0.5,
                            worldPosition.getY() + 0.5,
                            worldPosition.getZ() + 0.5,
                            stack);
                    inputItems[idx] = ItemStack.EMPTY;
                }
            }
        }
    }

    @Override
    public void onPlacedBy(@Nullable LivingEntity entity, ItemStack stack) {
        super.onPlacedBy(entity, stack);
        pendingChamberRecompute = true;
    }

    @Override
    public void neighborChanged(BlockPos neighborPos, Block neighborBlock) {
        super.neighborChanged(neighborPos, neighborBlock);
        pendingChamberRecompute = true;
    }

    @Override
    protected void saveAdditional(ValueOutput output) {
        super.saveAdditional(output);
        output.putInt("TimeUntilNextCycle", timeUntilNextCycle);
        output.putBoolean("Paused", reactor.paused);
        output.putBoolean("AllowRedstoneControl", reactor.allowRedstoneControl);
        output.putDouble("EnergyOutput", reactor.energyOutput);
        if (plannedDesign != null) output.store("PlannedDesign", ReactorDesign.CODEC, plannedDesign);
        output.putInt("Heat", reactor.heat);
        output.putInt("ActiveColumns", reactor.activeColumns);
        if (debugSpeed > 0) output.putInt("DebugSpeed", debugSpeed);
    }

    @Override
    protected void loadAdditional(ValueInput input) {
        super.loadAdditional(input);
        timeUntilNextCycle = input.getIntOr("TimeUntilNextCycle", 0);
        reactor.paused = input.getBooleanOr("Paused", true);
        reactor.allowRedstoneControl = input.getBooleanOr("AllowRedstoneControl", false);
        reactor.energyOutput = input.getDoubleOr("EnergyOutput", 0D);
        plannedDesign = input.read("PlannedDesign", ReactorDesign.CODEC)
                .filter(ReactorDesign::isValid)
                .orElse(null);
        reactor.heat = input.getIntOr("Heat", 0);
        reactor.activeColumns = Math.max(3, Math.min(NuclearReactor.MAX_COLUMNS, input.getIntOr("ActiveColumns", 3)));
        debugSpeed = input.getIntOr("DebugSpeed", 0);
        pendingChamberRecompute = true;
    }

    private long nextHeatAlarmTick;

    private void checkPoweredState(Level level, BlockPos pos) {
        if (reactor.allowRedstoneControl) {
            reactor.paused = !hasRedstoneSignal(level, pos);
        }
    }

    private static boolean hasRedstoneSignal(Level level, BlockPos pos) {
        if (level.hasNeighborSignal(pos)) return true;
        for (Direction dir : FTBICUtils.DIRECTIONS) {
            BlockPos chamberPos = pos.relative(dir);
            if (level.getBlockState(chamberPos).getBlock() instanceof NuclearReactorChamberBlock
                    && level.hasNeighborSignal(chamberPos)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void handleGeneration() {
        if (pendingChamberRecompute) {
            pendingChamberRecompute = false;
            recomputeActiveColumns();
        }

        timeUntilNextCycle--;
        if (timeUntilNextCycle <= 0) {
            timeUntilNextCycle = TICKS_PER_CYCLE;
            if (debugSpeed <= 0) runCycle();
        }
        if (debugSpeed > 0) {
            for (int i = 0; i < debugSpeed; i++) runCycle();
        }

        if (reactor.energyOutput > 0) {
            active = true;
            double produced = reactor.energyOutput * FTBICConfig.MACHINES.NUCLEAR_GENERATOR_OUTPUT.get();
            energy += Math.min(produced, energyCapacity - energy);
            setChanged();
        }

        checkPoweredState(level, worldPosition);
        if (reactor.heat <= 0 || reactor.maxHeat <= 0) return;

        float h = reactor.heat / (float) reactor.maxHeat;
        if (h >= 1F) {
            detonate();
        } else if (h >= 0.75F) {
            if (level.getGameTime() >= nextHeatAlarmTick) {
                boolean critical = h >= 0.9F;
                level.playSound(
                        null,
                        worldPosition,
                        critical ? FTBICSounds.REACTOR_CRITICAL.get() : FTBICSounds.REACTOR_WARNING.get(),
                        SoundSource.BLOCKS,
                        0.8F,
                        1F);
                nextHeatAlarmTick = level.getGameTime() + (critical ? 40 : 80);
            }
        }
    }

    private void runCycle() {
        reactor.envCoolingMultiplier = cachedEnvCooling;
        double peo = reactor.energyOutput;
        int ph = reactor.heat;
        reactor.tick();
        if (peo != reactor.energyOutput || ph != reactor.heat) {
            setChanged();
        }
    }

    private void detonate() {
        if (!(level instanceof ServerLevel server)) return;
        Arrays.fill(inputItems, ItemStack.EMPTY);
        setChanged();
        level.removeBlock(worldPosition, false);
        for (Direction direction : FTBICUtils.DIRECTIONS) {
            BlockPos n = worldPosition.relative(direction);
            if (level.getBlockState(n).getBlock() instanceof NuclearReactorChamberBlock) {
                level.removeBlock(n, false);
            }
        }
        server.getServer()
                .getPlayerList()
                .broadcastSystemMessage(
                        Component.translatable("block.ftbic.nuclear_reactor.broadcast", placerName)
                                .withStyle(ChatFormatting.RED),
                        false);

        if (FTBICConfig.NUCLEAR.REACTOR_MELTDOWN_RESPECTS_CLAIMS.get()) {
            NuclearExplosion.explodeWithClaims(
                    server,
                    null,
                    worldPosition.getX() + 0.5,
                    worldPosition.getY() + 0.5,
                    worldPosition.getZ() + 0.5,
                    (float) reactor.explosionRadius);
            NuclearFallout.apply(server, worldPosition, reactor.explosionRadius);
        } else {
            NuclearExplosion.detonate(server, worldPosition, reactor.explosionRadius, placerId, placerName);
        }
    }

    @Override
    public void onBroken(Level level, BlockPos pos) {
        if (debugSpeed <= 0) super.onBroken(level, pos);
    }
}
