package manhunt;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.LodestoneTracker;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import vexbot.api.VexBotApi;
import vexbot.bot.BotManager;
import vexbot.bot.ai.PathFollower;

final class Game {
    private static final String COMPASS = "Runner Tracker";

    private record Spot(ServerLevel level, Vec3 pos) {}

    private static final class Hunter {
        final boolean bot;
        ServerPlayer last;
        Spot hold;
        Gatherer ai;
        boolean fighting;
        int farTicks = 0;
        Hunter(boolean bot) { this.bot = bot; }
    }

    private final Map<String, Hunter> hunters = new LinkedHashMap<>();
    private final Map<ResourceKey<Level>, Vec3> lastSeen = new HashMap<>();
    private final Deque<Spot> trail = new ArrayDeque<>();
    private String runner;
    private int near = 32;
    private int far = 64;
    private boolean runnerBot;
    private boolean running;
    private String pendingStop;
    private int ticks;
    private int headStartTicks;

    private ServerPlayer runnerLast;
    private PathFollower runnerPath;
    private Vec3 fleeGoal;
    private Gatherer runnerAi;

    int addBot(CommandSourceStack source, String name, boolean asRunner) {
        if (running) return fail(source, "Stop the current manhunt first.");
        MinecraftServer server = source.getServer();
        String bad = BotManager.invalidBotNameReason(name);
        if (bad != null) return fail(source, bad);
        String dimension = source.getLevel().dimension().identifier().toString();
        Vec3 p = source.getPosition();
        if (!VexBotApi.isBot(server, name)
                && !BotManager.spawn(server, name, p.x, p.y, p.z, 0f, 0f, dimension)) {
            return fail(source, "VexBot refused to spawn " + name + " (see server log).");
        }
        if (asRunner) setRunner(name, true); else hunters.put(name, new Hunter(true));
        ManhuntMod.reply(source, name + " added as " + (asRunner ? "runner" : "hunter") + ".");
        return 1;
    }

    int addPlayer(CommandSourceStack source, ServerPlayer player, boolean asRunner) {
        if (running) return fail(source, "Stop the current manhunt first.");
        String name = player.getName().getString();
        boolean bot = VexBotApi.isBot(source.getServer(), name);
        if (asRunner) setRunner(name, bot);
        else {
            if (name.equals(runner)) runner = null;
            hunters.put(name, new Hunter(bot));
        }
        ManhuntMod.reply(source, name + " is now a " + (asRunner ? "runner" : "hunter") + ".");
        return 1;
    }

    private void setRunner(String name, boolean bot) {
        hunters.remove(name);
        runner = name;
        runnerBot = bot;
    }

    int range(CommandSourceStack source, int newNear, int newFar) {
        if (newFar <= newNear) return fail(source, "The far distance must be bigger than the near distance.");
        near = newNear;
        far = newFar;
        ManhuntMod.reply(source, "Bot gathers beyond " + far + " blocks and chases again within " + near + ".");
        return 1;
    }

    int start(CommandSourceStack source, int headStartSeconds) {
        MinecraftServer server = source.getServer();
        if (running) return fail(source, "Already running.");
        if (runner == null || hunters.isEmpty()) return fail(source, "Add one runner and at least one hunter.");
        if (find(server, runner) == null) return fail(source, "Runner is not online yet. Try again in a second.");
        for (String name : hunters.keySet()) {
            if (find(server, name) == null) return fail(source, name + " is not online yet.");
        }
        ticks = 0;
        headStartTicks = headStartSeconds * 20;
        pendingStop = null;
        trail.clear();
        lastSeen.clear();
        for (var entry : hunters.entrySet()) {
            ServerPlayer p = find(server, entry.getKey());
            Hunter h = entry.getValue();
            h.hold = new Spot(p.level(), p.position());
            h.fighting = true;
            h.farTicks = 0;
            h.last = p;
            if (h.bot) {
                BotManager.clearAttackTarget(entry.getKey());
                p.getInventory().clearContent();
                h.ai = new Gatherer(entry.getKey(), server);
            } else {
                giveCompass(p);
            }
        }
        if (runnerBot) {
            find(server, runner).getInventory().clearContent();
            runnerAi = new Gatherer(runner, server);
        }
        running = true;
        say(server, "Manhunt started! " + runner + " has " + headStartSeconds + " seconds.");
        return 1;
    }

    void tick(MinecraftServer server) {
        if (pendingStop != null) {
            finish(server, pendingStop);
            return;
        }
        if (!running) return;
        ticks++;
        ServerPlayer target = find(server, runner);
        if (target == null) return;

        if (target.isAlive()) {
            lastSeen.put(target.level().dimension(), target.position());
            if (ticks % 40 == 0) {
                trail.addLast(new Spot(target.level(), target.position()));
                while (trail.size() > 15) trail.removeFirst(); // about 30 seconds of history
            }
        }

        boolean released = ticks >= headStartTicks;
        if (ticks == headStartTicks) say(server, "The hunters are released!");

        for (var entry : hunters.entrySet()) {
            String name = entry.getKey();
            Hunter h = entry.getValue();
            ServerPlayer p = find(server, name);
            if (p == null || !p.isAlive()) continue;

            if (!released) {
                if (p.level() != h.hold.level() || p.position().distanceTo(h.hold.pos()) > 1.0) teleport(p, h.hold);
                continue;
            }
            if (p != h.last) { // respawned: lose one gear stage
                h.last = p;
                if (h.bot) {
                    h.ai.reset();
                    h.fighting = true;
                } else {
                    giveCompass(p);
                }
            }
            if (h.bot) tickHunterBot(server, name, h, p, target);
            else if (ticks % 20 == 0) updateCompass(p);
        }

        if (runnerBot && target.isAlive()) tickRunnerBot(server, target);
    }

    private void tickHunterBot(MinecraftServer server, String name, Hunter h, ServerPlayer p, ServerPlayer target) {
        boolean sameWorld = p.level() == target.level();
        double distance = sameWorld ? p.distanceTo(target) : Double.MAX_VALUE;
        // Chase first. Gather only once the runner gets far away; resume when close or fully geared.
        boolean opening = ticks - headStartTicks < 90 * 20; // always chase for the first 90 seconds
        boolean fight = opening || h.ai.done() || p.level().dimension() != Level.OVERWORLD || !sameWorld
                || distance < (h.fighting ? far : near);
        if (fight) {
            boolean switched = Gatherer.PAUSED.remove(name);
            if (switched) h.ai.interrupt();
            if (switched || ticks % 20 == 0) BotManager.setAttackTarget(name, runner, true);
        } else {
            if (Gatherer.PAUSED.add(name)) BotManager.clearAttackTarget(name);
            h.ai.tick(p);
        }
        h.fighting = fight;

        // Portals are not supported yet, so follow across dimensions by teleport.
        h.farTicks = sameWorld ? 0 : h.farTicks + 1;
        if (h.farTicks >= 300 && !trail.isEmpty()) {
            teleport(p, trail.peekFirst());
            h.farTicks = 0;
        }
    }

    /** Experimental: the runner only flees and roams. It cannot beat the game. */
    private void tickRunnerBot(MinecraftServer server, ServerPlayer bot) {
        if (bot != runnerLast || runnerPath == null) {
            runnerLast = bot;
            runnerPath = new PathFollower(bot, server);
            fleeGoal = null;
        }
        double nearest = Double.MAX_VALUE;
        for (String name : hunters.keySet()) {
            ServerPlayer h = find(server, name);
            if (h != null && h.level() == bot.level()) nearest = Math.min(nearest, h.distanceTo(bot));
        }
        if (nearest < 5) { // cornered: let VexBot fight
            Gatherer.PAUSED.remove(runner);
            return;
        }
        Gatherer.PAUSED.add(runner);
        if (nearest > 48 && !runnerAi.done() && bot.level().dimension() == Level.OVERWORLD) {
            runnerAi.tick(bot);
            return;
        }
        if (ticks % 40 == 1 || fleeGoal == null || bot.position().distanceTo(fleeGoal) < 3) {
            Vec3 away = null;
            double best = 64;
            for (String name : hunters.keySet()) {
                ServerPlayer h = find(server, name);
                if (h != null && h.level() == bot.level() && h.distanceTo(bot) < best) {
                    best = h.distanceTo(bot);
                    away = bot.position().subtract(h.position());
                }
            }
            double angle = away != null ? Math.atan2(away.z, away.x) : (ticks / 1200) * 1.7;
            angle += (bot.getRandom().nextDouble() - 0.5) * 0.8;
            double x = bot.getX() + Math.cos(angle) * 24;
            double z = bot.getZ() + Math.sin(angle) * 24;
            double y = bot.getY();
            if (bot.level().dimension() == Level.OVERWORLD) {
                y = bot.level().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, (int) Math.floor(x), (int) Math.floor(z));
            }
            fleeGoal = new Vec3(x, y, z);
        }
        runnerPath.chase(fleeGoal);
    }

    void onDeath(LivingEntity entity) {
        if (!running) return;
        if (entity.getType() == EntityType.ENDER_DRAGON) {
            requestStop("The Ender Dragon is dead. " + runner + " wins!");
        } else if (entity instanceof ServerPlayer p && p.getName().getString().equals(runner)) {
            requestStop(runner + " died. The hunters win!");
        }
    }

    /** Stopping is deferred to the next tick so bots are not removed inside a death event. */
    void requestStop(String message) {
        pendingStop = message;
    }

    private void finish(MinecraftServer server, String message) {
        for (var entry : hunters.entrySet()) {
            if (entry.getValue().bot) {
                BotManager.clearAttackTarget(entry.getKey());
                VexBotApi.despawnBot(server, entry.getKey());
            }
        }
        if (runnerBot && runner != null) VexBotApi.despawnBot(server, runner);
        say(server, message);
        clear();
    }

    void clear() {
        running = false;
        Gatherer.PAUSED.clear();
        runnerAi = null;
        runnerBot = false;
        runner = null;
        pendingStop = null;
        runnerLast = null;
        runnerPath = null;
        hunters.clear();
        trail.clear();
        lastSeen.clear();
    }

    String status() {
        StringBuilder text = new StringBuilder(running ? "Running" : "Setup").append(" | runner: ").append(runner);
        hunters.forEach((name, h) -> {
            text.append(" | ").append(name);
            if (running && h.ai != null) text.append(": ").append(h.fighting ? "hunting you" : h.ai.task());
        });
        return text.toString();
    }

    private void giveCompass(ServerPlayer player) {
        var inventory = player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            if (isTracker(inventory.getItem(i))) return;
        }
        ItemStack compass = new ItemStack(Items.COMPASS);
        compass.set(DataComponents.CUSTOM_NAME, Component.literal(COMPASS));
        inventory.add(compass);
    }

    private static boolean isTracker(ItemStack stack) {
        return stack.is(Items.COMPASS) && COMPASS.equals(stack.getHoverName().getString());
    }

    private void updateCompass(ServerPlayer player) {
        Vec3 seen = lastSeen.get(player.level().dimension());
        if (seen == null) return;
        GlobalPos pos = GlobalPos.of(player.level().dimension(),
                net.minecraft.core.BlockPos.containing(seen.x, seen.y, seen.z));
        var inventory = player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (isTracker(stack)) {
                stack.set(DataComponents.LODESTONE_TRACKER, new LodestoneTracker(Optional.of(pos), false));
            }
        }
    }

    private static void teleport(ServerPlayer player, Spot spot) {
        player.teleportTo(spot.level(), spot.pos().x, spot.pos().y, spot.pos().z,
                Set.of(), player.getYRot(), player.getXRot(), true);
    }

    private static ServerPlayer find(MinecraftServer server, String name) {
        ServerPlayer p = server.getPlayerList().getPlayerByName(name);
        return p != null ? p : VexBotApi.resolveBot(server, name);
    }

    private static void say(MinecraftServer server, String text) {
        server.getPlayerList().broadcastSystemMessage(Component.literal("[Manhunt] " + text), false);
    }

    private static int fail(CommandSourceStack source, String text) {
        source.sendFailure(Component.literal(text));
        return 0;
    }
}
