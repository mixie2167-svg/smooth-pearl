package dev.smoothpearl;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Items;

public class SmoothPearlClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        // Arm the glide only when the local player actually throws a pearl,
        // so chorus fruit, /tp, respawns etc. keep vanilla behaviour.
        UseItemCallback.EVENT.register((player, level, hand) -> {
            if (level.isClientSide() && player.getItemInHand(hand).is(Items.ENDER_PEARL)) {
                PearlGlide.onPearlThrown();
            }
            return InteractionResult.PASS;
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> PearlGlide.reset());
    }
}
