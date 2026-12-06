package com.exemplo.revolve;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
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
import com.sk89q.worldedit.world.block.BlockType;
import com.sk89q.worldedit.world.block.BlockTypes;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.util.Locale;
import java.util.Random;

/**
 * Terragen: gera terreno natural feito só do bloco escolhido, usando vários
 * tipos de ruído. A seleção do WorldEdit define a área (X e Z) e o Y de baixo.
 *
 * - Só preenche blocos de AR (não apaga nem troca nada que já existe).
 * - Respeita a máscara global do WorldEdit (//gmask).
 * - Usa o histórico do WorldEdit: //undo e //redo funcionam.
 *
 * Uso: /terragen <bloco> [tipo] [escala] [altura] [seed]
 */
public class TerragenMod implements ModInitializer {

    private static final long MAX_BLOCKS = 5_000_000L;
    private static final int DEFAULT_SCALE = 40;
    private static final int DEFAULT_HEIGHT = 30;

    enum Algo {
        PERLIN("colinas suaves e naturais"),
        SIMPLEX("parecido com perlin, menos regular"),
        VALUE("blocoso e arredondado"),
        CELLULAR("cones e montes, um por célula"),
        VORONOI("platôs planos, estilo mesa"),
        RIDGED("cordilheiras com cristas afiadas"),
        BILLOW("morros arredondados e fofos");

        final String descricao;

        Algo(String descricao) {
            this.descricao = descricao;
        }

        String nome() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            var bloco = Commands.argument("bloco", StringArgumentType.word())
                    .executes(ctx -> run(ctx.getSource(),
                            StringArgumentType.getString(ctx, "bloco"),
                            Algo.PERLIN, DEFAULT_SCALE, -1, null));

            // /terragen <bloco> <tipo> [escala] [altura] [seed]
            for (Algo algo : Algo.values()) {
                bloco.then(algoNode(algo));
            }

            dispatcher.register(Commands.literal("terragen")
                    .executes(ctx -> usage(ctx.getSource()))
                    .then(bloco));
        });
    }

    private LiteralArgumentBuilder<CommandSourceStack> algoNode(Algo algo) {
        return Commands.literal(algo.nome())
                .executes(ctx -> run(ctx.getSource(),
                        StringArgumentType.getString(ctx, "bloco"),
                        algo, DEFAULT_SCALE, -1, null))
                .then(Commands.argument("escala", IntegerArgumentType.integer(4, 500))
                        .executes(ctx -> run(ctx.getSource(),
                                StringArgumentType.getString(ctx, "bloco"),
                                algo, IntegerArgumentType.getInteger(ctx, "escala"), -1, null))
                        .then(Commands.argument("altura", IntegerArgumentType.integer(1, 400))
                                .executes(ctx -> run(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "bloco"),
                                        algo, IntegerArgumentType.getInteger(ctx, "escala"),
                                        IntegerArgumentType.getInteger(ctx, "altura"), null))
                                .then(Commands.argument("seed", LongArgumentType.longArg())
                                        .executes(ctx -> run(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "bloco"),
                                                algo, IntegerArgumentType.getInteger(ctx, "escala"),
                                                IntegerArgumentType.getInteger(ctx, "altura"),
                                                LongArgumentType.getLong(ctx, "seed"))))));
    }

    private int usage(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        msg(sp, "Uso: /terragen <bloco> [tipo] [escala] [altura] [seed]");
        msg(sp, "Exemplo: /terragen stone ridged 40 30");
        for (Algo a : Algo.values()) {
            msg(sp, "  " + a.nome() + " - " + a.descricao);
        }
        msg(sp, "Selecione a área com //pos1 e //pos2. Só preenche ar e respeita //gmask.");
        return 1;
    }

    private int run(CommandSourceStack src, String blockName, Algo algo, int scale,
                    int heightArg, Long seedArg) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        Player actor = FabricAdapter.get().fromNativePlayer(sp);
        World world = FabricAdapter.get().fromNativeWorld(src.getLevel());

        if (!actor.hasPermission("worldedit.region.set")) {
            return err(sp, "Você não tem permissão para editar regiões com o WorldEdit.");
        }

        // Bloco escolhido (aceita "stone" ou "minecraft:stone")
        String id = blockName.toLowerCase(Locale.ROOT);
        if (!id.contains(":")) id = "minecraft:" + id;
        BlockType type = BlockTypes.get(id);
        if (type == null) {
            return err(sp, "Bloco desconhecido: " + blockName + " (exemplo: stone, sand, minecraft:dirt)");
        }
        BlockState fill = type.getDefaultState();

        LocalSession session = WorldEdit.getInstance().getSessionManager().get(actor);
        Region region;
        try {
            region = session.getSelection(world);
        } catch (IncompleteRegionException e) {
            return err(sp, "Selecione uma região com o WorldEdit primeiro (//pos1 e //pos2 ou //wand).");
        }

        BlockVector3 min = region.getMinimumPoint();
        BlockVector3 max = region.getMaximumPoint();
        int baseY = min.y();
        int selectionHeight = max.y() - min.y();

        // Altura do terreno: a que você digitou; senão a altura da seleção; se a seleção
        // for plana (pos1 e pos2 no mesmo nível), usa o padrão.
        int heightRange = heightArg > 0 ? heightArg
                : (selectionHeight > 0 ? selectionHeight : DEFAULT_HEIGHT);
        int topY = baseY + heightRange;

        long columns = (long) (max.x() - min.x() + 1) * (max.z() - min.z() + 1);
        if (columns * (heightRange + 1) > MAX_BLOCKS) {
            return err(sp, "A área é grande demais para essa altura. Reduza a seleção ou a altura.");
        }

        long seed = seedArg != null ? seedArg : new Random().nextLong();
        Noise noise = new Noise(seed);

        int changed = 0;
        boolean hitLimit = false;
        // createEditSession já aplica a máscara global (//gmask) do jogador
        try (EditSession es = session.createEditSession(actor)) {
            try {
                for (int x = min.x(); x <= max.x(); x++) {
                    for (int z = min.z(); z <= max.z(); z++) {
                        // A seleção define apenas a área horizontal (X e Z)
                        if (!region.contains(BlockVector3.at(x, baseY, z))) continue;

                        double n = noise.sample(algo, x / (double) scale, z / (double) scale);
                        int h = baseY + (int) Math.round(n * heightRange);
                        for (int y = baseY; y <= Math.min(h, topY); y++) {
                            BlockVector3 p = BlockVector3.at(x, y, z);
                            // Só afeta o ar
                            if (!es.getBlock(p).getBlockType().getMaterial().isAir()) continue;
                            if (es.setBlock(p, fill)) changed++;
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
        msg(sp, changed + " blocos colocados. Bloco " + id + ", tipo " + algo.nome()
                + ", escala " + scale + ", altura " + heightRange + ", Y " + baseY + " a "
                + topY + ", seed " + seed + ". Use //undo para desfazer.");
        return 1;
    }

    // ---------- Ruídos ----------

    private static final class Noise {
        private static final double F2 = 0.5 * (Math.sqrt(3.0) - 1.0);
        private static final double G2 = (3.0 - Math.sqrt(3.0)) / 6.0;

        private final int[] perm = new int[512];
        private final long seed;

        Noise(long seed) {
            this.seed = seed;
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

        /** Altura normalizada entre 0 e 1 para o tipo escolhido. */
        double sample(Algo algo, double x, double y) {
            return switch (algo) {
                case CELLULAR -> cellular(x, y, false);
                case VORONOI -> cellular(x, y, true);
                default -> fbm(algo, x, y);
            };
        }

        // ----- Camadas (fractal) para perlin, simplex, value, ridged e billow -----

        private double fbm(Algo algo, double x, double y) {
            double sum = 0, amp = 1, freq = 1, total = 0;
            for (int i = 0; i < 4; i++) {
                double fx = x * freq;
                double fy = y * freq;
                double n = switch (algo) {
                    case SIMPLEX -> simplex(fx, fy);
                    case VALUE -> value(fx, fy);
                    case RIDGED -> 1 - 2 * Math.abs(perlin(fx, fy));
                    case BILLOW -> 2 * Math.abs(perlin(fx, fy)) - 1;
                    default -> perlin(fx, fy);
                };
                sum += n * amp;
                total += amp;
                amp *= 0.5;
                freq *= 2;
            }
            double v = 0.5 + 0.5 * (sum / total) * 1.6;
            return clamp01(v);
        }

        // ----- Perlin 2D -----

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

        // ----- Simplex 2D -----

        private double simplex(double xin, double yin) {
            double s = (xin + yin) * F2;
            int i = (int) Math.floor(xin + s);
            int j = (int) Math.floor(yin + s);
            double t = (i + j) * G2;
            double x0 = xin - (i - t);
            double y0 = yin - (j - t);
            int i1 = x0 > y0 ? 1 : 0;
            int j1 = x0 > y0 ? 0 : 1;
            double x1 = x0 - i1 + G2;
            double y1 = y0 - j1 + G2;
            double x2 = x0 - 1.0 + 2.0 * G2;
            double y2 = y0 - 1.0 + 2.0 * G2;
            int ii = i & 255;
            int jj = j & 255;
            int g0 = perm[ii + perm[jj]];
            int g1 = perm[ii + i1 + perm[jj + j1]];
            int g2 = perm[ii + 1 + perm[jj + 1]];
            return 70.0 * (corner(g0, x0, y0) + corner(g1, x1, y1) + corner(g2, x2, y2));
        }

        private static double corner(int g, double x, double y) {
            double t = 0.5 - x * x - y * y;
            if (t < 0) return 0;
            t *= t;
            return t * t * grad(g, x, y);
        }

        // ----- Value noise -----

        private int hash(int x, int y) {
            long h = seed * 0x9E3779B97F4A7C15L;
            h ^= x * 0x632BE59BD9B4E019L;
            h = (h ^ (h >>> 29)) * 0xBF58476D1CE4E5B9L;
            h ^= y * 0xD6E8FEB86659FD93L;
            h = (h ^ (h >>> 32)) * 0x94D049BB133111EBL;
            return (int) (h ^ (h >>> 31));
        }

        private double rnd(int x, int y) {
            return ((hash(x, y) >>> 8) & 0xFFFFFF) / (double) 0xFFFFFF;
        }

        private double value(double x, double y) {
            int xi = (int) Math.floor(x);
            int yi = (int) Math.floor(y);
            double u = fade(x - xi);
            double v = fade(y - yi);
            double a = rnd(xi, yi);
            double b = rnd(xi + 1, yi);
            double c = rnd(xi, yi + 1);
            double d = rnd(xi + 1, yi + 1);
            return lerp(lerp(a, b, u), lerp(c, d, u), v) * 2 - 1;
        }

        // ----- Celular (Worley) e Voronoi -----

        private double cellular(double x, double y, boolean plateau) {
            int ix = (int) Math.floor(x);
            int iy = (int) Math.floor(y);
            double best = Double.MAX_VALUE;
            int bestHash = 0;
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    int cx = ix + dx;
                    int cy = iy + dy;
                    int h = hash(cx, cy);
                    double px = cx + (h & 0xFFFF) / 65535.0;
                    double py = cy + ((h >>> 16) & 0xFFFF) / 65535.0;
                    double d = Math.hypot(x - px, y - py);
                    if (d < best) {
                        best = d;
                        bestHash = h;
                    }
                }
            }
            if (plateau) {
                // cada célula vira um platô com altura própria
                return ((bestHash >>> 8) & 0xFFFF) / 65535.0;
            }
            return clamp01(1.0 - best);
        }

        private static double clamp01(double v) {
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
