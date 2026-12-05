package com.exemplo.revolve;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.IncompleteRegionException;
import com.sk89q.worldedit.LocalSession;
import com.sk89q.worldedit.MaxChangedBlocksException;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.entity.Player;
import com.sk89q.worldedit.fabric.FabricAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.Region;
import com.sk89q.worldedit.world.World;
import com.sk89q.worldedit.world.block.BlockState;
import com.sk89q.worldedit.world.block.BlockTypes;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.util.Random;

/**
 * Terragen: gera terreno natural (colinas e montanhas) dentro da seleção do
 * WorldEdit. Usa o histórico do WorldEdit, então //undo e //redo funcionam.
 *
 * Uso: /terragen [escala] [altura] [seed]
 */
public class TerragenMod implements ModInitializer {

    private static final long MAX_VOLUME = 5_000_000L;
    private static final int DEFAULT_SCALE = 40;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("terragen")
                .executes(ctx -> run(ctx.getSource(), DEFAULT_SCALE, -1, null))
                .then(Commands.argument("escala", IntegerArgumentType.integer(4, 500))
                    .executes(ctx -> run(ctx.getSource(),
                            IntegerArgumentType.getInteger(ctx, "escala"), -1, null))
                    .then(Commands.argument("altura", IntegerArgumentType.integer(1, 400))
                        .executes(ctx -> run(ctx.getSource(),
                                IntegerArgumentType.getInteger(ctx, "escala"),
                                IntegerArgumentType.getInteger(ctx, "altura"), null))
                        .then(Commands.argument("seed", LongArgumentType.longArg())
                            .executes(ctx -> run(ctx.getSource(),
                                    IntegerArgumentType.getInteger(ctx, "escala"),
                                    IntegerArgumentType.getInteger(ctx, "altura"),
                                    LongArgumentType.getLong(ctx, "seed"))))))));
    }

    private int run(CommandSourceStack src, int scale, int heightArg, Long seedArg)
            throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        Player actor = FabricAdapter.get().fromNativePlayer(sp);
        World world = FabricAdapter.get().fromNativeWorld(src.getLevel());

        if (!actor.hasPermission("worldedit.region.set")) {
            return err(sp, "Você não tem permissão para editar regiões com o WorldEdit.");
        }

        LocalSession session = WorldEdit.getInstance().getSessionManager().get(actor);
        Region region;
        try {
            region = session.getSelection(world);
        } catch (IncompleteRegionException e) {
            return err(sp, "Selecione uma região com o WorldEdit primeiro (//pos1 e //pos2 ou //wand).");
        }

        if (region.getVolume() > MAX_VOLUME) {
            return err(sp, "A região é grande demais (" + region.getVolume() + " blocos).");
        }

        BlockVector3 min = region.getMinimumPoint();
        BlockVector3 max = region.getMaximumPoint();
        int minY = min.y();
        int maxY = max.y();
        int fullRange = maxY - minY;
        int heightRange = heightArg < 0 ? fullRange : Math.min(heightArg, fullRange);

        long seed = seedArg != null ? seedArg : new Random().nextLong();
        Noise noise = new Noise(seed);

        BlockState grass = BlockTypes.GRASS_BLOCK.getDefaultState();
        BlockState dirt = BlockTypes.DIRT.getDefaultState();
        BlockState stone = BlockTypes.STONE.getDefaultState();
        BlockState air = BlockTypes.AIR.getDefaultState();

        int changed = 0;
        boolean hitLimit = false;
        try (EditSession es = session.createEditSession(actor)) {
            try {
                for (int x = min.x(); x <= max.x(); x++) {
                    for (int z = min.z(); z <= max.z(); z++) {
                        double n = noise.height01(x / (double) scale, z / (double) scale);
                        int h = minY + (int) Math.round(n * heightRange);
                        for (int y = minY; y <= maxY; y++) {
                            BlockVector3 p = BlockVector3.at(x, y, z);
                            if (!region.contains(p)) continue;
                            BlockState st;
                            if (y > h) st = air;
                            else if (y == h) st = grass;
                            else if (y >= h - 3) st = dirt;
                            else st = stone;
                            if (es.setBlock(p, st)) changed++;
                        }
                    }
                }
            } catch (MaxChangedBlocksException e) {
                hitLimit = true;
            } finally {
                session.remember(es);
            }
        }

        if (hitLimit) {
            err(sp, "Atingiu o limite de blocos do WorldEdit. Terreno incompleto (use //undo para desfazer).");
        }
        msg(sp, changed + " blocos alterados. Escala " + scale + ", seed " + seed
                + ". Use //undo para desfazer.");
        return 1;
    }

    // ---------- Ruído (Perlin 2D com camadas) ----------

    private static final class Noise {
        private final int[] perm = new int[512];

        Noise(long seed) {
            Random r = new Random(seed);
            int[] p = new int[256];
            for (int i = 0; i < 256; i++) p[i] = i;
            for (int i = 255; i > 0; i--) {
                int j = r.nextInt(i + 1);
                int t = p[i];
                p[i] = p[j];
                p[j] = t;
            }
            for (int i = 0; i < 512; i++) perm[i] = p[i & 255];
        }

        private static double fade(double t) {
            return t * t * t * (t * (t * 6 - 15) + 10);
        }

        private static double lerp(double a, double b, double t) {
            return a + t * (b - a);
        }

        private static double grad(int hash, double x, double y) {
            return switch (hash & 7) {
                case 0 -> x + y;
                case 1 -> x - y;
                case 2 -> -x + y;
                case 3 -> -x - y;
                case 4 -> x;
                case 5 -> -x;
                case 6 -> y;
                default -> -y;
            };
        }

        private double perlin(double x, double y) {
            int xi = (int) Math.floor(x) & 255;
            int yi = (int) Math.floor(y) & 255;
            double xf = x - Math.floor(x);
            double yf = y - Math.floor(y);
            double u = fade(xf);
            double v = fade(yf);
            int aa = perm[perm[xi] + yi];
            int ab = perm[perm[xi] + yi + 1];
            int ba = perm[perm[xi + 1] + yi];
            int bb = perm[perm[xi + 1] + yi + 1];
            double x1 = lerp(grad(aa, xf, yf), grad(ba, xf - 1, yf), u);
            double x2 = lerp(grad(ab, xf, yf - 1), grad(bb, xf - 1, yf - 1), u);
            return lerp(x1, x2, v);
        }

        /** Altura normalizada entre 0 e 1, com 4 camadas de detalhe. */
        double height01(double x, double y) {
            double sum = 0, amp = 1, freq = 1, total = 0;
            for (int i = 0; i < 4; i++) {
                sum += perlin(x * freq, y * freq) * amp;
                total += amp;
                amp *= 0.5;
                freq *= 2;
            }
            double v = 0.5 + 0.5 * (sum / total) * 1.6;
            return Math.max(0, Math.min(1, v));
        }
    }

    // ---------- Mensagens ----------

    private static void msg(ServerPlayer p, String text) {
        p.sendSystemMessage(Component.literal("[Terragen] ").withStyle(ChatFormatting.GREEN)
                .append(Component.literal(text)));
    }

    private static int err(ServerPlayer p, String text) {
        p.sendSystemMessage(Component.literal("[Terragen] ").withStyle(ChatFormatting.GREEN)
                .append(Component.literal(text).withStyle(ChatFormatting.RED)));
        return 0;
    }
}
