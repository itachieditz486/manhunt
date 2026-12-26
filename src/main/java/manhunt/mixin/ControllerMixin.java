package manhunt.mixin;

import manhunt.Gatherer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Pauses VexBot's combat AI for bots that are currently gathering. */
@Mixin(targets = "vexbot.bot.ai.SwordPvpController", remap = false)
public class ControllerMixin {
    @Shadow(remap = false) @Final private String botName;

    @Inject(method = "tick()V", at = @At("HEAD"), cancellable = true, remap = false)
    private void vexmanhunt$pause(CallbackInfo ci) {
        if (Gatherer.PAUSED.contains(botName)) ci.cancel();
    }
}
