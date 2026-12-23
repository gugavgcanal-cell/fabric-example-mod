package com.exemplo.revolve;

import com.mojang.brigadier.CommandDispatcher;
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
import com.sk89q.worldedit.WorldEditException;
import com.sk89q.worldedit.command.tool.BrushTool;
import com.sk89q.worldedit.command.tool.brush.Brush;
import com.sk89q.worldedit.entity.Player;
import com.sk89q.worldedit.extension.input.InputParseException;
import com.sk89q.worldedit.extension.input.ParserContext;
import com.sk89q.worldedit.extent.clipboard.BlockArrayClipboard;
import com.sk89q.worldedit.extent.clipboard.Clipboard;
import com.sk89q.worldedit.extent.transform.BlockTransformExtent;
import com.sk89q.worldedit.fabric.FabricAdapter;
import com.sk89q.worldedit.function.mask.Mask;
import com.sk89q.worldedit.function.pattern.Pattern;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.math.Vector3;
import com.sk89q.worldedit.math.transform.AffineTransform;
import com.sk89q.worldedit.math.transform.Transform;
import com.sk89q.worldedit.regions.CuboidRegion;
import com.sk89q.worldedit.regions.Region;
import com.sk89q.worldedit.util.HandSide;
import com.sk89q.worldedit.world.World;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockState;
import com.sk89q.worldedit.world.block.BlockType;
import com.sk89q.worldedit.world.block.BlockTypes;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * Ferramentas integradas ao WorldEdit:
 *  /terragen      - terreno de um bloco só, preenche apenas ar.
 *  //brush fold   - dobras (cristas e vales) em montanhas.
 *  //revolve      - cópias da seleção girando em volta do jogador.
 */
public class ToolsMod implements ModInitializer {

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            registerTerragen(dispatcher);
            registerFold(dispatcher);
        });
        // Depois do WorldEdit registrar os comandos dele, para o nosso //revolve ficar por cima
        ServerLifecycleEvents.SERVER_STARTED.register(
                server -> registerRevolve(server.getCommands().getDispatcher()));
    }

    // =====================================================================
    //  TERRAGEN
    // =====================================================================

    private static final long TERRA_MAX_BLOCKS = 5_000_000L;
    private static final int TERRA_DEFAULT_SCALE = 40;
    private static final int TERRA_DEFAULT_HEIGHT = 30;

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

    private void registerTerragen(CommandDispatcher<CommandSourceStack> dispatcher) {
        var bloco = Commands.argument("bloco", StringArgumentType.string())
                .executes(ctx -> terragen(ctx.getSource(),
                        StringArgumentType.getString(ctx, "bloco"),
                        Algo.PERLIN, TERRA_DEFAULT_SCALE, -1, null));

        for (Algo algo : Algo.values()) {
            bloco.then(terragenAlgoNode(algo));
        }

        dispatcher.register(Commands.literal("terragen")
                .executes(ctx -> terragenUsage(ctx.getSource()))
                .then(bloco));
    }

    private LiteralArgumentBuilder<CommandSourceStack> terragenAlgoNode(Algo algo) {
        return Commands.literal(algo.nome())
                .executes(ctx -> terragen(ctx.getSource(),
                        StringArgumentType.getString(ctx, "bloco"),
                        algo, TERRA_DEFAULT_SCALE, -1, null))
                .then(Commands.argument("escala", IntegerArgumentType.integer(4, 500))
                        .executes(ctx -> terragen(ctx.getSource(),
                                StringArgumentType.getString(ctx, "bloco"),
                                algo, IntegerArgumentType.getInteger(ctx, "escala"), -1, null))
                        .then(Commands.argument("altura", IntegerArgumentType.integer(1, 400))
                                .executes(ctx -> terragen(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "bloco"),
                                        algo, IntegerArgumentType.getInteger(ctx, "escala"),
                                        IntegerArgumentType.getInteger(ctx, "altura"), null))
                                .then(Commands.argument("seed", LongArgumentType.longArg())
                                        .executes(ctx -> terragen(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "bloco"),
                                                algo, IntegerArgumentType.getInteger(ctx, "escala"),
                                                IntegerArgumentType.getInteger(ctx, "altura"),
                                                LongArgumentType.getLong(ctx, "seed"))))));
    }

    private int terragenUsage(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        msg(sp, "Terragen", "Uso: /terragen <bloco> [tipo] [escala] [altura] [seed]");
        msg(sp, "Terragen", "Exemplo: /terragen stone ridged 40 30");
        for (Algo a : Algo.values()) {
            msg(sp, "Terragen", "  " + a.nome() + " - " + a.descricao);
        }
        msg(sp, "Terragen", "Selecione a área com //pos1 e //pos2. Só preenche ar e respeita //gmask.");
        return 1;
    }

    private int terragen(CommandSourceStack src, String blockName, Algo algo, int scale,
                         int heightArg, Long seedArg) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        Player actor = FabricAdapter.get().fromNativePlayer(sp);
        World world = FabricAdapter.get().fromNativeWorld(src.getLevel());

        if (!actor.hasPermission("worldedit.region.set")) {
            return err(sp, "Terragen", "Você não tem permissão para editar regiões com o WorldEdit.");
        }

        String id = blockName.toLowerCase(Locale.ROOT);
        if (!id.contains(":")) id = "minecraft:" + id;
        BlockType type = BlockTypes.get(id);
        if (type == null) {
            return err(sp, "Terragen", "Bloco desconhecido: " + blockName + " (exemplo: stone, sand, \"minecraft:dirt\")");
        }
        BlockState fill = type.getDefaultState();

        LocalSession session = WorldEdit.getInstance().getSessionManager().get(actor);
        Region region;
        try {
            region = session.getSelection(world);
        } catch (IncompleteRegionException e) {
            return err(sp, "Terragen", "Selecione uma região com o WorldEdit primeiro (//pos1 e //pos2 ou //wand).");
        }

        BlockVector3 min = region.getMinimumPoint();
        BlockVector3 max = region.getMaximumPoint();
        int baseY = min.y();
        int selectionHeight = max.y() - min.y();

        int heightRange = heightArg > 0 ? heightArg
                : (selectionHeight > 0 ? selectionHeight : TERRA_DEFAULT_HEIGHT);
        int topY = baseY + heightRange;

        long columns = (long) (max.x() - min.x() + 1) * (max.z() - min.z() + 1);
        if (columns * (heightRange + 1) > TERRA_MAX_BLOCKS) {
            return err(sp, "Terragen", "A área é grande demais para essa altura. Reduza a seleção ou a altura.");
        }

        long seed = seedArg != null ? seedArg : new Random().nextLong();
        TerraNoise noise = new TerraNoise(seed);

        int changed = 0;
        boolean hitLimit = false;
        // createEditSession já aplica a máscara global (//gmask) do jogador
        try (EditSession es = session.createEditSession(actor)) {
            try {
                for (int x = min.x(); x <= max.x(); x++) {
                    for (int z = min.z(); z <= max.z(); z++) {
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
            err(sp, "Terragen", "Atingiu o limite de blocos do WorldEdit. Terreno incompleto (use //undo para desfazer).");
        }
        msg(sp, "Terragen", changed + " blocos colocados. Bloco " + id + ", tipo " + algo.nome()
                + ", escala " + scale + ", altura " + heightRange + ", Y " + baseY + " a "
                + topY + ", seed " + seed + ". Use //undo para desfazer.");
        return 1;
    }

    private static final class TerraNoise {
        private static final double F2 = 0.5 * (Math.sqrt(3.0) - 1.0);
        private static final double G2 = (3.0 - Math.sqrt(3.0)) / 6.0;

        private final int[] perm = new int[512];
        private final long seed;

        TerraNoise(long seed) {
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

        double sample(Algo algo, double x, double y) {
            return switch (algo) {
                case CELLULAR -> cellular(x, y, false);
                case VORONOI -> cellular(x, y, true);
                default -> fbm(algo, x, y);
            };
        }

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
            return clamp01(0.5 + 0.5 * (sum / total) * 1.6);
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
                return ((bestHash >>> 8) & 0xFFFF) / 65535.0;
            }
            return clamp01(1.0 - best);
        }

        private static double clamp01(double v) {
            return Math.max(0, Math.min(1, v));
        }
    }

    // =====================================================================
    //  //revolve <quantidade> [inicio] [fim] [altura] [-r] [-m máscara]
    // =====================================================================

    private static final int REVOLVE_MAX_COPIES = 360;
    private static final long REVOLVE_MAX_VOLUME = 2_000_000L;
    private static final long REVOLVE_MAX_WORK = 40_000_000L;

    private void registerRevolve(CommandDispatcher<CommandSourceStack> dispatcher) {
        // Registrar o mesmo caminho troca o executor do //revolve do WorldEdit pelo nosso
        dispatcher.register(Commands.literal("/revolve")
                .executes(ctx -> revolveUsage(ctx.getSource()))
                .then(Commands.argument("args", StringArgumentType.greedyString())
                        .executes(ctx -> revolve(ctx.getSource(),
                                StringArgumentType.getString(ctx, "args")))));
    }

    private int revolveUsage(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        msg(sp, "Revolve", "Uso: //revolve <quantidade> [início] [fim] [altura] [-r] [-m máscara]");
        msg(sp, "Revolve", "Exemplo: //revolve 8   (8 cópias em volta de você)");
        msg(sp, "Revolve", "Espiral: //revolve 24 0 360 20   |   Meio círculo: //revolve 7 0 180");
        return 1;
    }

    private int revolve(CommandSourceStack src, String rawArgs) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        Player actor = FabricAdapter.get().fromNativePlayer(sp);
        World world = FabricAdapter.get().fromNativeWorld(src.getLevel());

        if (!actor.hasPermission("worldedit.revolve")) {
            return err(sp, "Revolve", "Você não tem permissão para usar o //revolve.");
        }

        List<Double> nums = new ArrayList<>();
        boolean reverse = false;
        String maskInput = null;
        String[] t = rawArgs.trim().split("\\s+");
        for (int i = 0; i < t.length; i++) {
            if (t[i].equals("-r")) {
                reverse = true;
            } else if (t[i].equals("-m") && i + 1 < t.length) {
                maskInput = t[++i];
            } else if (isNumber(t[i]) && nums.size() < 4) {
                nums.add(Double.parseDouble(t[i]));
            } else {
                return err(sp, "Revolve", "Não entendi: " + t[i]);
            }
        }
        if (nums.isEmpty()) return revolveUsage(src);

        int amount = (int) Math.round(nums.get(0));
        double start = nums.size() > 1 ? nums.get(1) : 0;
        double end = nums.size() > 2 ? nums.get(2) : 360;
        double heightDiff = nums.size() > 3 ? nums.get(3) : 0;
        if (amount < 1 || amount > REVOLVE_MAX_COPIES) {
            return err(sp, "Revolve", "A quantidade deve estar entre 1 e " + REVOLVE_MAX_COPIES + ".");
        }

        LocalSession session = WorldEdit.getInstance().getSessionManager().get(actor);
        Region region;
        try {
            region = session.getSelection(world);
        } catch (IncompleteRegionException e) {
            return err(sp, "Revolve", "Selecione o que será repetido com //pos1 e //pos2 primeiro.");
        }
        Mask mask = null;
        try {
            if (maskInput != null) mask = parseMask(maskInput, actor, world, session);
        } catch (InputParseException e) {
            return err(sp, "Revolve", "Máscara inválida: " + e.getMessage());
        }

        BlockVector3 min = region.getMinimumPoint();
        BlockVector3 max = region.getMaximumPoint();
        long volume = (long) (max.x() - min.x() + 1) * (max.y() - min.y() + 1) * (max.z() - min.z() + 1);
        if (volume > REVOLVE_MAX_VOLUME || volume * amount > REVOLVE_MAX_WORK) {
            return err(sp, "Revolve", "Grande demais. Reduza a seleção ou a quantidade.");
        }

        // O eixo é a coluna onde o jogador está
        BlockVector3 center = BlockVector3.at((int) Math.floor(sp.getX()), min.y(),
                (int) Math.floor(sp.getZ()));

        // Volta completa sem altura não repete a primeira cópia no final
        boolean fullLoop = Math.abs(end - start) >= 360 && heightDiff == 0;
        double divisor = fullLoop ? amount : Math.max(1, amount - 1);

        try (EditSession es = session.createEditSession(actor)) {
            try {
                BlockArrayClipboard clip = new BlockArrayClipboard(new CuboidRegion(min, max));
                clip.setOrigin(center);
                if (mask != null) es.disableBuffering();
                for (BlockVector3 p : region) {
                    if (mask != null && !mask.test(p)) continue;
                    clip.setBlock(p, es.getFullBlock(p));
                }
                for (int i = 0; i < amount; i++) {
                    double f = i / divisor;
                    double angle = start + (end - start) * f;
                    if (reverse) angle = -angle;
                    int dy = (int) Math.round(heightDiff * f);
                    // ângulo negativo = sentido horário, como no //rotate
                    stampRotated(es, clip, new AffineTransform().rotateY(-angle), dy);
                }
            } catch (MaxChangedBlocksException e) {
                err(sp, "Revolve", "Atingiu o limite de blocos do WorldEdit (use //undo).");
            } catch (WorldEditException e) {
                return err(sp, "Revolve", "Não foi possível girar: " + e.getMessage());
            } finally {
                session.remember(es);
            }
        }
        msg(sp, "Revolve", amount + " cópias feitas em volta de você. Use //undo para desfazer.");
        return 1;
    }

    /**
     * Cola uma cópia girada em volta da origem do clipboard. Para cada bloco do destino,
     * procura o bloco original (amostragem inversa), então não sobram buracos.
     */
    private static void stampRotated(EditSession es, Clipboard src, Transform turn, int dy)
            throws WorldEditException {
        Region sr = src.getRegion();
        BlockVector3 origin = src.getOrigin();
        BlockVector3 smin = sr.getMinimumPoint();
        BlockVector3 smax = sr.getMaximumPoint();

        double minX = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            double cx = ((i & 1) == 0 ? smin.x() - 0.5 : smax.x() + 0.5) - origin.x();
            double cz = ((i & 2) == 0 ? smin.z() - 0.5 : smax.z() + 0.5) - origin.z();
            Vector3 r = turn.apply(Vector3.at(cx, 0, cz));
            minX = Math.min(minX, r.x());
            minZ = Math.min(minZ, r.z());
            maxX = Math.max(maxX, r.x());
            maxZ = Math.max(maxZ, r.z());
        }

        Transform inv = turn.inverse();
        for (int x = (int) Math.floor(minX); x <= (int) Math.ceil(maxX); x++) {
            for (int z = (int) Math.floor(minZ); z <= (int) Math.ceil(maxZ); z++) {
                Vector3 s = inv.apply(Vector3.at(x, 0, z));
                int sx = origin.x() + (int) Math.round(s.x());
                int sz = origin.z() + (int) Math.round(s.z());
                for (int y = smin.y(); y <= smax.y(); y++) {
                    BlockVector3 from = BlockVector3.at(sx, y, sz);
                    if (!sr.contains(from)) continue;
                    BaseBlock b = src.getFullBlock(from);
                    if (b.getBlockType().getMaterial().isAir()) continue;
                    es.setBlock(BlockVector3.at(origin.x() + x, y + dy, origin.z() + z),
                            BlockTransformExtent.transform(b, turn));
                }
            }
        }
    }

    // =====================================================================
    //  //brush fold
    // =====================================================================

    private static final int FOLD_MAX_RADIUS = 64;
    private static final int FOLD_SCAN_UP = 40;
    private static final int FOLD_SCAN_DOWN = 100;
    private static final int TERRAIN_MAX_BLOCKS = 1_000_000;

    private record Op(int x, int y, int z, BlockState state) {}

    private void registerFold(CommandDispatcher<CommandSourceStack> dispatcher) {
        for (String name : List.of("brush", "br", "/brush", "/br")) {
            dispatcher.register(Commands.literal(name)
                    .then(Commands.literal("fold")
                            .executes(ctx -> foldUsage(ctx.getSource()))
                            .then(Commands.argument("args", StringArgumentType.greedyString())
                                    .executes(ctx -> fold(ctx.getSource(),
                                            StringArgumentType.getString(ctx, "args"))))));
        }
    }

    private int foldUsage(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        msg(sp, "Fold", "Uso: //brush fold <raio> [intensidade] [dobras] [-s suavização] [-m máscara]");
        msg(sp, "Fold", "Exemplo: //brush fold 30 5 8");
        msg(sp, "Fold", "Clique no topo da montanha: nascem cristas e vales descendo em volta dele.");
        msg(sp, "Fold", "Antes de criar as dobras, o brush alisa o terreno (o -s controla quanto).");
        return 1;
    }

    private int fold(CommandSourceStack src, String rawArgs) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        Player actor = FabricAdapter.get().fromNativePlayer(sp);
        World world = FabricAdapter.get().fromNativeWorld(src.getLevel());

        if (!actor.hasPermission("worldedit.brush.sphere")) {
            return err(sp, "Fold", "Você não tem permissão para usar brushes do WorldEdit.");
        }

        String[] t = rawArgs.trim().split("\\s+");
        List<Double> nums = new ArrayList<>();
        int i = 0;
        while (i < t.length && !t[i].startsWith("-") && nums.size() < 3) {
            if (!isNumber(t[i])) {
                return err(sp, "Fold", "Esperava um número, mas recebi: " + t[i]);
            }
            nums.add(Double.parseDouble(t[i]));
            i++;
        }
        if (nums.isEmpty()) {
            return foldUsage(src);
        }
        int radius = (int) Math.round(nums.get(0));
        double intensity = nums.size() > 1 ? nums.get(1) : 4.0;
        int folds = nums.size() > 2 ? (int) Math.round(nums.get(2)) : 8;
        if (radius < 4 || radius > FOLD_MAX_RADIUS) {
            return err(sp, "Fold", "O raio deve estar entre 4 e " + FOLD_MAX_RADIUS + ".");
        }
        if (intensity < 0.5 || intensity > 20) {
            return err(sp, "Fold", "A intensidade deve estar entre 0.5 e 20.");
        }
        if (folds < 2 || folds > 40) {
            return err(sp, "Fold", "O número de dobras deve estar entre 2 e 40.");
        }

        int smooth = 3;
        String maskInput = null;
        for (; i < t.length; i++) {
            switch (t[i]) {
                case "-s" -> {
                    if (i + 1 >= t.length || !isNumber(t[i + 1])) {
                        return err(sp, "Fold", "Faltou o número depois de -s.");
                    }
                    smooth = (int) Double.parseDouble(t[++i]);
                    if (smooth < 0 || smooth > 8) {
                        return err(sp, "Fold", "A suavização deve estar entre 0 e 8.");
                    }
                }
                case "-m" -> {
                    if (i + 1 >= t.length) {
                        return err(sp, "Fold", "Faltou a máscara depois de -m.");
                    }
                    maskInput = t[++i];
                }
                default -> {
                    return err(sp, "Fold", "Opção desconhecida: " + t[i] + " (use -s ou -m)");
                }
            }
        }

        LocalSession session = WorldEdit.getInstance().getSessionManager().get(actor);
        Mask mask = null;
        try {
            if (maskInput != null) {
                mask = parseMask(maskInput, actor, world, session);
            }
        } catch (InputParseException e) {
            return err(sp, "Fold", "Máscara inválida: " + e.getMessage());
        }

        return bindBrush(sp, actor, session,
                new FoldBrush(src.getServer(), sp.getUUID(), radius, intensity, folds, smooth,
                        new Random().nextLong()),
                mask, "Fold",
                "Brush fold ligado ao item na sua mão: raio " + radius + ", intensidade "
                        + trim(intensity) + ", " + folds + " dobras, suavização " + smooth);
    }

    private static final class FoldBrush implements Brush {
        private final MinecraftServer server;
        private final UUID playerId;
        private final int radius;
        private final double intensity;
        private final int folds;
        private final int smooth;
        private final long seed;

        FoldBrush(MinecraftServer server, UUID playerId, int radius, double intensity,
                  int folds, int smooth, long seed) {
            this.server = server;
            this.playerId = playerId;
            this.radius = radius;
            this.intensity = intensity;
            this.folds = folds;
            this.smooth = smooth;
            this.seed = seed;
        }

        @Override
        public void build(EditSession es, BlockVector3 position, Pattern pattern, double size)
                throws MaxChangedBlocksException {
            ServerPlayer sp = server.getPlayerList().getPlayer(playerId);
            if (sp == null) return;

            int cx = position.x();
            int cz = position.z();
            int ext = radius + smooth;
            int side = ext * 2 + 1;
            int top = Math.min(position.y() + FOLD_SCAN_UP, es.getMaximumPoint().y());
            int bottom = Math.max(position.y() - FOLD_SCAN_DOWN, es.getMinimumPoint().y());

            // 1) Mapa de alturas do chão
            int[][] h = new int[side][side];
            for (int gx = 0; gx < side; gx++) {
                for (int gz = 0; gz < side; gz++) {
                    int hh = groundHeight(es, cx - ext + gx, cz - ext + gz, top, bottom);
                    h[gx][gz] = hh >= top ? Integer.MIN_VALUE : hh;
                }
            }

            BlockState dirt = BlockTypes.DIRT.getDefaultState();
            BlockState air = BlockTypes.AIR.getDefaultState();
            Map<BlockVector3, BlockState> changes = new LinkedHashMap<>();
            List<Op> ops = new ArrayList<>();

            for (int gx = smooth; gx < side - smooth; gx++) {
                for (int gz = smooth; gz < side - smooth; gz++) {
                    int hc = h[gx][gz];
                    if (hc == Integer.MIN_VALUE) continue;

                    double dx = gx - ext;
                    double dz = gz - ext;
                    double r = Math.hypot(dx, dz);
                    if (r > radius) continue;

                    // 2) Altura suavizada (média da vizinhança)
                    double sum = 0;
                    int cnt = 0;
                    for (int ax = gx - smooth; ax <= gx + smooth; ax++) {
                        for (int az = gz - smooth; az <= gz + smooth; az++) {
                            int v = h[ax][az];
                            if (v != Integer.MIN_VALUE) {
                                sum += v;
                                cnt++;
                            }
                        }
                    }
                    double smoothed = cnt > 0 ? sum / cnt : hc;

                    // 3) Dobras: cristas e vales que descem em volta do ponto clicado
                    double theta = Math.atan2(dz, dx);
                    double k = folds * 0.35;
                    double a = Math.cos(theta) * k + r * 0.02;
                    double b = Math.sin(theta) * k;
                    double r1 = 1 - 2 * Math.abs(noise2(a, b));
                    double r2 = 1 - 2 * Math.abs(noise2(a * 2.1 + 7.3, b * 2.1 + 3.1));
                    double fold = 0.7 * r1 + 0.3 * r2;

                    double w = smooth01(r / (0.2 * radius))
                            * (1 - smooth01((r - 0.65 * radius) / (0.35 * radius)));
                    double edge = 1 - smooth01((r - 0.75 * radius) / (0.25 * radius));

                    double target = smoothed + intensity * fold * w;
                    double blended = hc + (target - hc) * edge;
                    int t = (int) Math.round(blended);
                    t = Math.max(bottom, Math.min(top - 1, t));

                    int x = cx - ext + gx;
                    int z = cz - ext + gz;
                    adjustColumn(es, ops, x, z, hc, t, top, dirt, air);

                    if (ops.size() > TERRAIN_MAX_BLOCKS) {
                        err(sp, "Fold", "Área grande demais para este terreno. Reduza o raio. Nada foi alterado.");
                        return;
                    }
                }
            }

            // A última operação em cada posição é a que vale
            for (Op o : ops) {
                changes.put(BlockVector3.at(o.x(), o.y(), o.z()), o.state());
            }
            if (changes.isEmpty()) {
                msg(sp, "Fold", "Nada para alterar aqui. Clique no topo da montanha.");
                return;
            }
            for (Map.Entry<BlockVector3, BlockState> e : changes.entrySet()) {
                es.setBlock(e.getKey(), e.getValue());
            }
            msg(sp, "Fold", changes.size() + " blocos alterados.");
        }

        private static double smooth01(double v) {
            double c = Math.max(0, Math.min(1, v));
            return c * c * (3 - 2 * c);
        }

        // Ruído de valor 2D (resultado entre -1 e 1)

        private double hash01(int x, int y) {
            long h = seed * 0x9E3779B97F4A7C15L;
            h ^= x * 0x632BE59BD9B4E019L;
            h = (h ^ (h >>> 29)) * 0xBF58476D1CE4E5B9L;
            h ^= y * 0xD6E8FEB86659FD93L;
            h = (h ^ (h >>> 32)) * 0x94D049BB133111EBL;
            return ((h >>> 11) & ((1L << 53) - 1)) / (double) (1L << 53);
        }

        private double noise2(double x, double y) {
            int xi = (int) Math.floor(x);
            int yi = (int) Math.floor(y);
            double u = x - xi;
            double v = y - yi;
            u = u * u * u * (u * (u * 6 - 15) + 10);
            v = v * v * v * (v * (v * 6 - 15) + 10);
            double c00 = hash01(xi, yi);
            double c10 = hash01(xi + 1, yi);
            double c01 = hash01(xi, yi + 1);
            double c11 = hash01(xi + 1, yi + 1);
            double top = c00 + u * (c10 - c00);
            double bot = c01 + u * (c11 - c01);
            return (top + v * (bot - top)) * 2 - 1;
        }
    }

    // =====================================================================
    //  Apoio
    // =====================================================================

    private static Mask parseMask(String input, Player actor, World world, LocalSession session)
            throws InputParseException {
        ParserContext pc = new ParserContext();
        pc.setActor(actor);
        pc.setWorld(world);
        pc.setSession(session);
        pc.setExtent(world);
        return WorldEdit.getInstance().getMaskFactory().parseFromInput(input, pc);
    }

    private static int bindBrush(ServerPlayer sp, Player actor, LocalSession session,
                                 Brush brush, Mask mask, String tag, String info) {
        try {
            BrushTool tool = session.forceBrush(
                    actor.getItemInHand(HandSide.MAIN_HAND).getType(),
                    brush,
                    "worldedit.brush.sphere");
            tool.setFill(BlockTypes.STONE.getDefaultState());
            tool.setSize(1);
            if (mask != null) {
                tool.setMask(mask);
            }
        } catch (WorldEditException e) {
            return err(sp, tag, "Não foi possível ligar o brush a este item: " + e.getMessage());
        }
        msg(sp, tag, info + (mask != null ? ", com máscara" : "")
                + ". Clique com o botão direito num bloco. Para remover: //none");
        return 1;
    }

    private static boolean isAirAt(EditSession es, int x, int y, int z) {
        return es.getBlock(BlockVector3.at(x, y, z)).getBlockType().getMaterial().isAir();
    }

    private static boolean isGrassLike(BlockState s) {
        String id = s.getBlockType().id();
        return id.equals("minecraft:grass_block") || id.equals("minecraft:podzol")
                || id.equals("minecraft:mycelium") || id.equals("minecraft:dirt_path")
                || id.equals("minecraft:farmland");
    }

    private static boolean isGround(BlockState s) {
        var m = s.getBlockType().getMaterial();
        if (m.isAir() || m.isLiquid() || !m.isMovementBlocker()) return false;
        String id = s.getBlockType().id();
        return !(id.endsWith("_leaves") || id.endsWith("_log") || id.endsWith("_wood")
                || id.endsWith("_stem") || id.endsWith("_hyphae"));
    }

    private static int groundHeight(EditSession es, int x, int z, int top, int bottom) {
        for (int y = top; y >= bottom; y--) {
            if (isGround(es.getBlock(BlockVector3.at(x, y, z)))) {
                return y;
            }
        }
        return Integer.MIN_VALUE;
    }

    /** Sobe ou desce uma coluna até a altura alvo, usando os blocos do próprio chão. */
    private static void adjustColumn(EditSession es, List<Op> ops, int x, int z, int h, int target,
                                     int top, BlockState dirt, BlockState air) {
        BlockState surface = es.getBlock(BlockVector3.at(x, h, z));
        BlockState body = isGrassLike(surface) ? dirt : surface;
        if (target > h) {
            for (int y = h + 1; y <= target; y++) {
                ops.add(new Op(x, y, z, y == target ? surface : body));
            }
        } else if (target < h) {
            for (int y = target + 1; y <= h; y++) {
                ops.add(new Op(x, y, z, air));
            }
            if (isGrassLike(surface)) {
                ops.add(new Op(x, target, z, surface));
            }
        }
        for (int y = Math.max(target, h) + 1; y <= top; y++) {
            if (!isAirAt(es, x, y, z)) {
                ops.add(new Op(x, y, z, air));
            }
        }
    }

    private static boolean isNumber(String s) {
        try {
            Double.parseDouble(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String trim(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.format(Locale.ROOT, "%.2f", v);
    }

    private static void msg(ServerPlayer p, String tag, String text) {
        p.sendSystemMessage(Component.literal("[" + tag + "] ").withStyle(ChatFormatting.GREEN)
                .append(Component.literal(text)));
    }

    private static int err(ServerPlayer p, String tag, String text) {
        p.sendSystemMessage(Component.literal("[" + tag + "] ").withStyle(ChatFormatting.GREEN)
                .append(Component.literal(text).withStyle(ChatFormatting.RED)));
        return 0;
    }
}
