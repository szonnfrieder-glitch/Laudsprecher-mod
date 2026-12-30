package de.speaker;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;

public class SpeakerClient implements ClientModInitializer {
    private static final double RANGE = 32;
    private Spotify spotify;
    private BlockPos active;      // zuletzt angeklickter Lautsprecher
    private Object activeLevel;   // Welt/Dimension dazu
    private int ticks, lastVolume = -1;

    @Override
    public void onInitializeClient() {
        spotify = new Spotify(
                FabricLoader.getInstance().getConfigDir().resolve("spotifyspeaker.json"),
                text -> {
                    Minecraft mc = Minecraft.getInstance();
                    mc.execute(() -> {
                        if (mc.player != null) mc.player.sendSystemMessage(Component.literal("[Lautsprecher] " + text));
                    });
                });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                ClientCommands.literal("speaker")
                        .then(ClientCommands.literal("login")
                                .then(ClientCommands.argument("clientId", StringArgumentType.word())
                                        .executes(c -> {
                                            spotify.login(StringArgumentType.getString(c, "clientId"));
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("play")
                                .then(ClientCommands.argument("link", StringArgumentType.greedyString())
                                        .executes(c -> {
                                            spotify.play(StringArgumentType.getString(c, "link"));
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("pause").executes(c -> { spotify.pause(); return 1; }))
                        .then(ClientCommands.literal("next").executes(c -> { spotify.next(); return 1; }))));

        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!level.isClientSide() || hand != InteractionHand.MAIN_HAND
                    || !player.getMainHandItem().isEmpty()
                    || !level.getBlockState(hit.getBlockPos()).is(SpeakerMod.SPEAKER)) {
                return InteractionResult.PASS;
            }
            active = hit.getBlockPos().immutable();
            activeLevel = level;
            lastVolume = -1;
            if (player.isSecondaryUseActive()) spotify.next(); else spotify.toggle();
            return InteractionResult.SUCCESS;
        });

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (active == null || ++ticks % 20 != 0) return;
            // Welt verlassen oder Block abgebaut: Musik stoppen
            if (mc.player == null || mc.level != activeLevel
                    || (mc.level.isLoaded(active) && !mc.level.getBlockState(active).is(SpeakerMod.SPEAKER))) {
                active = null;
                spotify.pause();
                return;
            }
            double dx = mc.player.getX() - (active.getX() + 0.5);
            double dy = mc.player.getY() - (active.getY() + 0.5);
            double dz = mc.player.getZ() - (active.getZ() + 0.5);
            double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            int volume = (int) Math.round(Math.max(0, 1 - distance / RANGE) * 20) * 5;
            if (volume != lastVolume) {
                lastVolume = volume;
                spotify.volume(volume);
            }
        });
    }
}
