package manhunt;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import vexbot.bot.ai.PathFollower;
import vexbot.util.BotCommands;

/** Offline rule-based survival AI: chop, mine, hunt for food, craft, smelt. */
public final class Gatherer {
    public static final Set<String> PAUSED = new HashSet<>();

    private record Recipe(Item item, int planks, int cobble, int iron, int diamond, EquipmentSlot armor) {}

    private static final Recipe[] PLAN = {
        new Recipe(Items.WOODEN_PICKAXE, 4, 0, 0, 0, null),
        new Recipe(Items.STONE_PICKAXE, 1, 3, 0, 0, null),
        new Recipe(Items.STONE_SWORD, 1, 2, 0, 0, null),
        new Recipe(Items.STONE_AXE, 1, 3, 0, 0, null),
        new Recipe(Items.FURNACE, 0, 8, 0, 0, null),
        new Recipe(Items.IRON_PICKAXE, 1, 0, 3, 0, null),
        new Recipe(Items.IRON_SWORD, 1, 0, 2, 0, null),
        new Recipe(Items.SHIELD, 6, 0, 1, 0, EquipmentSlot.OFFHAND),
        new Recipe(Items.IRON_CHESTPLATE, 0, 0, 8, 0, EquipmentSlot.CHEST),
        new Recipe(Items.IRON_LEGGINGS, 0, 0, 7, 0, EquipmentSlot.LEGS),
        new Recipe(Items.IRON_HELMET, 0, 0, 5, 0, EquipmentSlot.HEAD),
        new Recipe(Items.IRON_BOOTS, 0, 0, 4, 0, EquipmentSlot.FEET),
        new Recipe(Items.DIAMOND_SWORD, 1, 0, 0, 2, null),
        new Recipe(Items.DIAMOND_CHESTPLATE, 0, 0, 0, 8, EquipmentSlot.CHEST)
    };

    private final String name;
    private final MinecraftServer server;
    private PathFollower path;
    private ServerPlayer bot;
    private int step;
    private BlockPos table;       // placed crafting table
    private BlockPos furnace;     // placed furnace
    private int craftDelay;

    private BlockPos target;      // block we want
    private String wanted = "";   // what kind of block that is
    private BlockPos breaking;
    private float progress;
    private int age;
    private int stuck;
    private Vec3 lastPos = Vec3.ZERO;
    private Direction heading = Direction.NORTH;
    private final Set<BlockPos> skip = new HashSet<>();
    private String task = "starting";

    Gatherer(String name, MinecraftServer server) {
        this.name = name;
        this.server = server;
    }

    boolean done() { return step >= PLAN.length; }

    String task() { return task; }

    /** Death drops everything, so the plan starts over. */
    void reset() {
        step = 0;
        table = null;
        furnace = null;
        craftDelay = 0;
        target = null;
        breaking = null;
        skip.clear();
    }

    /** Called when the bot stops gathering to chase. */
    void interrupt() {
        if (bot == null) return;
        if (breaking != null) bot.level().destroyBlockProgress(bot.getId(), breaking, -1);
        breaking = null;
        target = null;
        craftDelay = 0;
        if (path != null) path.reset();
        holdBest(0, Items.DIAMOND_SWORD, Items.IRON_SWORD, Items.STONE_SWORD, Items.STONE_AXE);
    }

    void tick(ServerPlayer player) {
        if (player != bot || path == null) {
            bot = player;
            path = new PathFollower(player, server);
            target = null;
            breaking = null;
        }
        if (done()) return;
        age++;
        eat();
        if (breaking != null) { mine(); return; }
        if (collectDrops()) return;
        if (count(Gatherer::isFood) < 3 && huntAnimal()) return;

        Recipe r = PLAN[step];

        // Tools wear out: replace a broken pickaxe before mining.
        boolean needStone = stones() < r.cobble;
        boolean needIron = count(x -> x.is(Items.IRON_INGOT) || x.is(Items.RAW_IRON)) < r.iron;
        boolean needDiamond = count(x -> x.is(Items.DIAMOND)) < r.diamond;
        if (step > 0 && (needStone || needIron || needDiamond) && !hasPickaxe(needDiamond ? 2 : needIron ? 1 : 0)) {
            if (needDiamond && count(x -> x.is(Items.IRON_INGOT)) >= 3) craftAtTable(PLAN[5], false);
            else if (stones() >= 3) craftAtTable(PLAN[1], false);
            else craftAtTable(PLAN[0], false);
            return;
        }

        if (units() < r.planks + (tableReady() ? 0 : 4)) { gather("wood"); return; }
        if (needStone) { gather("stone"); return; }
        if (count(x -> x.is(Items.IRON_INGOT)) < r.iron) {
            if (needIron && !furnaceHasIron()) gather("iron");
            else useFurnace();
            return;
        }
        if (needDiamond) { gather("diamond"); return; }
        craftAtTable(r, true);
    }

    // ---- crafting table and furnace ----

    private boolean tableReady() {
        if (table != null && (!bot.level().getBlockState(table).is(Blocks.CRAFTING_TABLE)
                || bot.blockPosition().distSqr(table) > 24 * 24)) {
            table = null; // broken or left too far behind: make a new one
        }
        return table != null || count(x -> x.is(Items.CRAFTING_TABLE)) > 0;
    }

    /** Crafts only while standing next to a placed crafting table. */
    private void craftAtTable(Recipe r, boolean advance) {
        if (!tableReady()) {
            if (units() < 4) { gather("wood"); return; }
            takePlanks(4);
            give(new ItemStack(Items.CRAFTING_TABLE));
        }
        if (table == null) {
            task = "placing crafting table";
            table = place(Items.CRAFTING_TABLE, Blocks.CRAFTING_TABLE);
            return;
        }
        if (units() < r.planks) { gather("wood"); return; }
        if (!reach(table)) return;
        task = "crafting " + new ItemStack(r.item).getHoverName().getString();
        if (++craftDelay < 30) {
            if (craftDelay % 6 == 0) bot.swing(InteractionHand.MAIN_HAND, true);
            return;
        }
        craftDelay = 0;
        takePlanks(r.planks);
        take(Gatherer::isStone, r.cobble);
        take(x -> x.is(Items.IRON_INGOT), r.iron);
        take(x -> x.is(Items.DIAMOND), r.diamond);
        ItemStack made = new ItemStack(r.item);
        if (r.armor != null) bot.setItemSlot(r.armor, made);
        else give(made);
        if (advance) step++;
    }

    private FurnaceBlockEntity furnaceEntity() {
        if (furnace == null) return null;
        return bot.level().getBlockEntity(furnace) instanceof FurnaceBlockEntity f ? f : null;
    }

    private boolean furnaceHasIron() {
        FurnaceBlockEntity f = furnaceEntity();
        return f != null && (f.getItem(0).is(Items.RAW_IRON) || f.getItem(2).is(Items.IRON_INGOT));
    }

    private void useFurnace() {
        if (furnace != null && (furnaceEntity() == null || bot.blockPosition().distSqr(furnace) > 48 * 48)) furnace = null;
        if (furnace == null) {
            if (count(x -> x.is(Items.FURNACE)) > 0) {
                task = "placing furnace";
                furnace = place(Items.FURNACE, Blocks.FURNACE);
            } else if (stones() >= 8) {
                craftAtTable(PLAN[4], false);
            } else {
                gather("stone");
            }
            return;
        }
        if (!reach(furnace)) return;
        FurnaceBlockEntity f = furnaceEntity();
        if (f == null) return;
        task = "smelting";
        halt();
        if (!f.getItem(2).isEmpty()) {
            give(f.removeItemNoUpdate(2));
            bot.swing(InteractionHand.MAIN_HAND, true);
        }
        int raw = count(x -> x.is(Items.RAW_IRON));
        if (f.getItem(0).isEmpty() && raw > 0) {
            f.setItem(0, new ItemStack(Items.RAW_IRON, raw));
            take(x -> x.is(Items.RAW_IRON), raw);
        }
        // One plank smelts 1.5 items; add fuel only when the furnace has run out.
        if (!f.getItem(0).isEmpty() && f.getItem(1).isEmpty()
                && !bot.level().getBlockState(furnace).getValue(AbstractFurnaceBlock.LIT)) {
            int planks = (f.getItem(0).getCount() * 2 + 2) / 3;
            planks = Math.min(planks, units());
            if (planks == 0) { gather("wood"); return; }
            takePlanks(planks);
            f.setItem(1, new ItemStack(Items.OAK_PLANKS, planks));
        }
        f.setChanged();
    }

    /** Places a block the same way a player right-clicks, on top of a nearby solid block. */
    private BlockPos place(Item item, Block block) {
        ServerLevel level = bot.level();
        BlockPos feet = bot.blockPosition();
        halt();
        for (Direction d : Direction.Plane.HORIZONTAL) {
            for (int dy = 0; dy >= -1; dy--) {
                BlockPos spot = feet.relative(d).above(dy);
                BlockPos support = spot.below();
                BlockState under = level.getBlockState(support);
                if (!level.getBlockState(spot).canBeReplaced() || !level.getFluidState(spot).isEmpty()
                        || !under.isFaceSturdy(level, support, Direction.UP)
                        || under.is(Blocks.CRAFTING_TABLE) || under.is(Blocks.FURNACE)) continue;
                if (!hold(8, item)) return null;
                Vec3 face = Vec3.atCenterOf(support).add(0, 0.5, 0);
                bot.lookAt(EntityAnchorArgument.Anchor.EYES, face);
                bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND,
                        new BlockHitResult(face, Direction.UP, support, false));
                bot.swing(InteractionHand.MAIN_HAND, true);
                if (level.getBlockState(spot).is(block)) return spot.immutable();
            }
        }
        // No room (for example in a tunnel): dig some.
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos wall = feet.relative(d);
            if (!level.getBlockState(wall).isAir() && startMining(wall)) return null;
        }
        heading = heading.getClockWise();
        path.chase(Vec3.atBottomCenterOf(feet.relative(heading, 3)));
        return null;
    }

    /** True when the block is within reach; otherwise walks toward it. */
    private boolean reach(BlockPos p) {
        Vec3 centre = Vec3.atCenterOf(p);
        if (bot.getEyePosition().distanceTo(centre) > 4.0) {
            travel(p);
            return false;
        }
        halt();
        bot.lookAt(EntityAnchorArgument.Anchor.EYES, centre);
        return true;
    }

    // ---- finding and mining blocks ----

    private boolean matches(String kind, BlockState s) {
        return switch (kind) {
            case "wood" -> s.is(BlockTags.LOGS);
            case "stone" -> s.is(Blocks.STONE) || s.is(Blocks.COBBLESTONE) || s.is(Blocks.DEEPSLATE);
            case "iron" -> s.is(BlockTags.IRON_ORES);
            default -> s.is(BlockTags.DIAMOND_ORES);
        };
    }

    private void gather(String kind) {
        task = "getting " + kind;
        ServerLevel level = bot.level();
        if (!kind.equals(wanted)) { target = null; wanted = kind; skip.clear(); }
        if (target != null && !matches(kind, level.getBlockState(target))) target = null;
        if (target != null && age > 1200) { skip.add(target); target = null; }
        if (target == null && age % 20 == 0) {
            target = scan(kind);
            if (target != null) age = 0;
        }
        if (target == null) { explore(kind); return; }

        Vec3 centre = Vec3.atCenterOf(target);
        if (bot.getEyePosition().distanceTo(centre) <= 4.5) {
            // Only break what can be seen: clear whatever is in the way first.
            BlockPos hit = level.clip(new ClipContext(bot.getEyePosition(), centre,
                    ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, bot)).getBlockPos();
            BlockPos next = level.getBlockState(hit).isAir() ? target : hit;
            if (!startMining(next)) { skip.add(target); target = null; }
            return;
        }
        travel(target);
    }

    private BlockPos scan(String kind) {
        ServerLevel level = bot.level();
        BlockPos from = bot.blockPosition();
        int r = kind.equals("wood") ? 40 : 16;
        int down = kind.equals("wood") ? 8 : 16;
        int up = kind.equals("wood") ? 20 : 8;
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (BlockPos p : BlockPos.betweenClosed(from.offset(-r, -down, -r), from.offset(r, up, r))) {
            double d = p.distSqr(from);
            if (d < bestDistance && matches(kind, level.getBlockState(p)) && safeToBreak(p) && !skip.contains(p)) {
                best = p.immutable();
                bestDistance = d;
            }
        }
        return best;
    }

    /** Nothing nearby: walk for wood, or dig toward the right depth for ores. */
    private void explore(String kind) {
        BlockPos from = bot.blockPosition();
        BlockPos ahead = from.relative(heading, 24);
        if (kind.equals("wood")) {
            int y = bot.level().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, ahead.getX(), ahead.getZ());
            travel(new BlockPos(ahead.getX(), y, ahead.getZ()));
            return;
        }
        int depth = kind.equals("diamond") ? -54 : kind.equals("iron") ? 16 : from.getY() - 8;
        travel(new BlockPos(ahead.getX(), depth, ahead.getZ()));
    }

    /** Path to the goal; if not moving, dig a staircase toward it. */
    private void travel(BlockPos goal) {
        if (age % 40 == 0) {
            stuck = bot.position().distanceTo(lastPos) < 1.5 ? stuck + 1 : 0;
            lastPos = bot.position();
        }
        boolean underground = goal.getY() < bot.blockPosition().getY() - 3;
        if (stuck == 0 && !underground) {
            path.chase(Vec3.atBottomCenterOf(goal));
            return;
        }
        BlockPos feet = bot.blockPosition();
        int dx = goal.getX() - feet.getX();
        int dz = goal.getZ() - feet.getZ();
        if (Math.abs(dx) > 1 || Math.abs(dz) > 1) {
            heading = Math.abs(dx) > Math.abs(dz)
                    ? (dx > 0 ? Direction.EAST : Direction.WEST)
                    : (dz > 0 ? Direction.SOUTH : Direction.NORTH);
        }
        BlockPos front = feet.relative(heading);
        int dy = goal.getY() - feet.getY();
        BlockPos[] clear = dy < -1 ? new BlockPos[] {front.above(), front, front.below()}
                : dy > 1 ? new BlockPos[] {feet.above(2), front.above(2), front.above()}
                : new BlockPos[] {front.above(), front};
        for (BlockPos p : clear) {
            BlockState s = bot.level().getBlockState(p);
            if (s.getCollisionShape(bot.level(), p).isEmpty()) continue;
            if (!startMining(p)) heading = heading.getClockWise(); // water, lava or unbreakable
            return;
        }
        BlockPos next = dy < -1 ? front.below() : dy > 1 ? front.above() : front;
        path.chase(Vec3.atBottomCenterOf(next));
        if (stuck > 4) { heading = heading.getClockWise(); stuck = 1; }
    }

    private boolean safeToBreak(BlockPos p) {
        for (Direction d : Direction.values()) {
            if (!bot.level().getFluidState(p.relative(d)).isEmpty()) return false;
        }
        return bot.level().getBlockState(p).getDestroyProgress(bot, bot.level(), p) > 0;
    }

    private boolean startMining(BlockPos p) {
        if (!safeToBreak(p)) return false;
        BlockState s = bot.level().getBlockState(p);
        if (s.is(BlockTags.MINEABLE_WITH_PICKAXE)) {
            holdBest(1, Items.IRON_PICKAXE, Items.STONE_PICKAXE, Items.WOODEN_PICKAXE);
        } else if (s.is(BlockTags.MINEABLE_WITH_AXE)) {
            holdBest(2, Items.STONE_AXE);
        }
        breaking = p.immutable();
        progress = 0;
        return true;
    }

    private void mine() {
        ServerLevel level = bot.level();
        BlockState s = level.getBlockState(breaking);
        if (s.isAir() || bot.getEyePosition().distanceTo(Vec3.atCenterOf(breaking)) > 5.5) {
            breaking = null;
            return;
        }
        halt();
        bot.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(breaking));
        bot.swing(InteractionHand.MAIN_HAND, true);
        progress += s.getDestroyProgress(bot, level, breaking);
        level.destroyBlockProgress(bot.getId(), breaking, (int) (progress * 10));
        if (progress >= 1) {
            level.destroyBlockProgress(bot.getId(), breaking, -1);
            bot.gameMode.destroyBlock(breaking);
            breaking = null;
        }
    }

    // ---- drops and food ----

    private boolean collectDrops() {
        List<ItemEntity> drops = bot.level().getEntitiesOfClass(ItemEntity.class, bot.getBoundingBox().inflate(6, 3, 6),
                e -> useful(e.getItem()) && e.tickCount < 600);
        if (drops.isEmpty() || age % 200 > 120) return false; // give up now and then
        path.chase(drops.get(0).position());
        return true;
    }

    private static boolean useful(ItemStack s) {
        return s.is(ItemTags.LOGS) || s.is(Items.COBBLESTONE) || s.is(Items.COBBLED_DEEPSLATE)
                || s.is(Items.RAW_IRON) || s.is(Items.DIAMOND) || isFood(s);
    }

    private static boolean isFood(ItemStack s) {
        return s.is(Items.BEEF) || s.is(Items.PORKCHOP) || s.is(Items.MUTTON) || s.is(Items.CHICKEN);
    }

    private boolean huntAnimal() {
        List<LivingEntity> animals = bot.level().getEntitiesOfClass(LivingEntity.class, bot.getBoundingBox().inflate(16, 6, 16),
                e -> e.isAlive() && !e.isBaby() && (e.getType() == EntityType.COW || e.getType() == EntityType.PIG
                        || e.getType() == EntityType.SHEEP || e.getType() == EntityType.CHICKEN));
        if (animals.isEmpty()) return false;
        LivingEntity animal = animals.get(0);
        task = "hunting food";
        if (bot.distanceTo(animal) > 3) {
            path.chase(animal.position());
        } else {
            halt();
            holdBest(0, Items.DIAMOND_SWORD, Items.IRON_SWORD, Items.STONE_SWORD, Items.STONE_AXE);
            bot.lookAt(EntityAnchorArgument.Anchor.EYES, animal.getEyePosition());
            if (bot.getAttackStrengthScale(0.5f) >= 1) {
                bot.attack(animal);
                bot.swing(InteractionHand.MAIN_HAND, true);
            }
        }
        return true;
    }

    private void eat() {
        if (bot.getFoodData().getFoodLevel() < 14 && count(Gatherer::isFood) > 0) {
            take(Gatherer::isFood, 1);
            bot.getFoodData().eat(6, 0.6f);
        }
    }

    // ---- inventory ----

    /** Moves the item into a hotbar slot and selects it. Swaps, so nothing is lost. */
    private boolean hold(int slot, Item item) {
        var inv = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            if (!inv.getItem(i).is(item)) continue;
            if (i != slot) {
                ItemStack wantedStack = inv.getItem(i);
                inv.setItem(i, inv.getItem(slot));
                inv.setItem(slot, wantedStack);
            }
            inv.setSelectedSlot(slot);
            return true;
        }
        return false;
    }

    private void holdBest(int slot, Item... best) {
        for (Item item : best) {
            if (hold(slot, item)) return;
        }
    }

    private boolean hasPickaxe(int tier) {
        return count(x -> x.is(Items.DIAMOND_PICKAXE) || x.is(Items.IRON_PICKAXE)
                || (tier < 2 && x.is(Items.STONE_PICKAXE))
                || (tier < 1 && x.is(Items.WOODEN_PICKAXE))) > 0;
    }

    private static boolean isStone(ItemStack s) {
        return s.is(Items.COBBLESTONE) || s.is(Items.COBBLED_DEEPSLATE);
    }

    private int stones() {
        return count(Gatherer::isStone);
    }

    /** Adds to the inventory, dropping on the ground if it is full. */
    private void give(ItemStack stack) {
        if (!bot.getInventory().add(stack)) bot.drop(stack, false);
    }

    private void halt() {
        path.reset();
        BotCommands.stopMoving(server, name);
    }

    private int count(Predicate<ItemStack> test) {
        int total = 0;
        var inv = bot.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (test.test(inv.getItem(i))) total += inv.getItem(i).getCount();
        }
        return total;
    }

    private void take(Predicate<ItemStack> test, int amount) {
        var inv = bot.getInventory();
        for (int i = 0; i < inv.getContainerSize() && amount > 0; i++) {
            ItemStack s = inv.getItem(i);
            if (!test.test(s)) continue;
            int used = Math.min(amount, s.getCount());
            s.shrink(used);
            amount -= used;
        }
    }

    private int units() {
        return count(s -> s.is(ItemTags.PLANKS)) + 4 * count(s -> s.is(ItemTags.LOGS));
    }

    private void takePlanks(int amount) {
        while (count(s -> s.is(ItemTags.PLANKS)) < amount && count(s -> s.is(ItemTags.LOGS)) > 0) {
            take(s -> s.is(ItemTags.LOGS), 1);
            give(new ItemStack(Items.OAK_PLANKS, 4));
        }
        take(s -> s.is(ItemTags.PLANKS), amount);
    }
}
