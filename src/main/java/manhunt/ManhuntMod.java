package manhunt;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

public class ManhuntMod implements ModInitializer {
    @Override
    public void onInitialize() {
        Game game = new Game();

        // Run after VexBot's own tick so the runner's movement is not overwritten.
        Identifier late = Identifier.fromNamespaceAndPath("vexmanhunt", "late");
        ServerTickEvents.END_SERVER_TICK.addPhaseOrdering(Event.DEFAULT_PHASE, late);
        ServerTickEvents.END_SERVER_TICK.register(late, game::tick);

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> game.onDeath(entity));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> game.clear());

        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) -> dispatcher.register(
            Commands.literal("manhunt")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("bot")
                    .then(Commands.literal("hunter")
                        .executes(c -> game.addBot(c.getSource(), "manhuntbot", false))
                        .then(Commands.argument("name", StringArgumentType.word())
                            .executes(c -> game.addBot(c.getSource(), StringArgumentType.getString(c, "name"), false))))
                    .then(Commands.literal("runner")
                        .executes(c -> game.addBot(c.getSource(), "runnerbot", true))
                        .then(Commands.argument("name", StringArgumentType.word())
                            .executes(c -> game.addBot(c.getSource(), StringArgumentType.getString(c, "name"), true)))))
                .then(Commands.literal("hunter")
                    .then(Commands.argument("player", EntityArgument.player())
                        .executes(c -> game.addPlayer(c.getSource(), EntityArgument.getPlayer(c, "player"), false))))
                .then(Commands.literal("runner")
                    .then(Commands.argument("player", EntityArgument.player())
                        .executes(c -> game.addPlayer(c.getSource(), EntityArgument.getPlayer(c, "player"), true))))
                .then(Commands.literal("start")
                    .executes(c -> game.start(c.getSource(), 30))
                    .then(Commands.argument("headstart", IntegerArgumentType.integer(0, 600))
                        .executes(c -> game.start(c.getSource(), IntegerArgumentType.getInteger(c, "headstart")))))
                .then(Commands.literal("range")
                    .then(Commands.argument("near", IntegerArgumentType.integer(8, 200))
                        .then(Commands.argument("far", IntegerArgumentType.integer(16, 300))
                            .executes(c -> game.range(c.getSource(),
                                    IntegerArgumentType.getInteger(c, "near"),
                                    IntegerArgumentType.getInteger(c, "far"))))))
                .then(Commands.literal("stop").executes(c -> {
                    game.requestStop("Manhunt stopped.");
                    return 1;
                }))
                .then(Commands.literal("status").executes(c -> {
                    reply(c.getSource(), game.status());
                    return 1;
                }))));
    }

    static void reply(CommandSourceStack source, String text) {
        source.sendSystemMessage(Component.literal(text));
    }
}
