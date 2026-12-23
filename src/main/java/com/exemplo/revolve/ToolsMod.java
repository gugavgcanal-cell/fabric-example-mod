package com.exemplo.revolve;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.logging.LogUtils;
import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.EmptyClipboardException;
import com.sk89q.worldedit.IncompleteRegionException;
import com.sk89q.worldedit.LocalSession;
import com.sk89q.worldedit.MaxChangedBlocksException;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.WorldEditException;
import com.sk89q.worldedit.command.tool.BrushTool;
import com.sk89q.worldedit.command.tool.Tool;
import com.sk89q.worldedit.command.tool.brush.Brush;
import com.sk89q.worldedit.command.tool.brush.ClipboardBrush;
import com.sk89q.worldedit.entity.Player;
import com.sk89q.worldedit.event.platform.CommandEvent;
import com.sk89q.worldedit.extension.input.InputParseException;
import com.sk89q.worldedit.extension.input.ParserContext;
import com.sk89q.worldedit.fabric.FabricAdapter;
import com.sk89q.worldedit.extent.clipboard.BlockArrayClipboard;
import com.sk89q.worldedit.extent.clipboard.Clipboard;
import com.sk89q.worldedit.extent.transform.BlockTransformExtent;
import com.sk89q.worldedit.math.Vector3;
import com.sk89q.worldedit.regions.CuboidRegion;
import com.sk89q.worldedit.util.eventbus.EventHandler;
import com.sk89q.worldedit.util.eventbus.Subscribe;
import com.sk89q.worldedit.world.block.BaseBlock;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import com.sk89q.worldedit.function.mask.Mask;
import com.sk89q.worldedit.function.pattern.Pattern;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.math.transform.AffineTransform;
import com.sk89q.worldedit.math.transform.Transform;
import com.sk89q.worldedit.regions.Region;
import com.sk89q.worldedit.session.ClipboardHolder;
import com.sk89q.worldedit.util.HandSide;
import com.sk89q.worldedit.world.World;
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
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import com.sk89q.worldedit.function.pattern.RandomPattern;
import com.sk89q.worldedit.internal.registry.InputParser;
import com.sk89q.worldedit.util.formatting.text.TextComponent;
import java.util.Arrays;
import java.util.stream.Stream;

/**
 * Ferramentas inspiradas no Arceon, integradas ao WorldEdit:
 *
 *  1) /terragen  - terreno natural de um bloco só (7 tipos de ruído), só preenche ar,
 *                  respeita //gmask e o //undo do WorldEdit.
 *  2) //brush spike - espinho apontado para o jogador, com -m (máscara) e -n (curvas).
 *  3) //paste -ra e //brush clipboard -ra - colam com rotação aleatória.
 *  4) //brush cliff (montanha embaixo de um objeto) e //brush pad (terraplanagem).
 *  5) //brush sweep - repete o clipboard ao longo de uma curva.
 *  6) //brush fold - dobras (cristas e vales) em montanhas.
 *  + //rotate com ângulos quebrados sem buracos; //brush clipboard cola pela origem do //copy.
 */
public class ToolsMod implements ModInitializer {

    private static final Logger LOGGER = LogUtils.getLogger();

    @Override
    public void onInitialize() {
        PerlinPattern.register(); // #perlin
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            registerTerragen(dispatcher);
            registerSpike(dispatcher);
            registerRandomAngleLiterals(dispatcher);
            registerTerrainBrushes(dispatcher);
            registerSweep(dispatcher);
            registerFold(dispatcher);
        });
        ServerTickEvents.END_SERVER_TICK.register(this::tickSweep);
        // Depois que o servidor sobe, o WorldEdit já registrou os comandos dele:
        // aí encaixamos o -ra no //paste e no //brush clipboard.
        ServerLifecycleEvents.SERVER_STARTED.register(this::installRandomAngleHooks);
    }

    // =====================================================================
    //  1) TERRAGEN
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
    //  2) //brush spike
    // =====================================================================

    private static final double SPIKE_MAX_HEIGHT = 300;
    private static final double SPIKE_MAX_WIDTH = 100;
    private static final int SPIKE_MAX_BLOCKS = 500_000;

    private void registerSpike(CommandDispatcher<CommandSourceStack> dispatcher) {
        // Acrescenta "spike" ao //brush do WorldEdit. O Brigadier junta os dois
        // comandos, então a ordem de registro não importa.
        for (String name : List.of("brush", "br", "/brush", "/br")) {
            dispatcher.register(Commands.literal(name)
                    .then(Commands.literal("spike")
                            .executes(ctx -> spikeUsage(ctx.getSource()))
                            .then(Commands.argument("args", StringArgumentType.greedyString())
                                    .executes(ctx -> spike(ctx.getSource(),
                                            StringArgumentType.getString(ctx, "args"))))));
        }
    }

    private int spikeUsage(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        msg(sp, "Spike", "Uso: //brush spike <bloco> <altura> <grossura-início> <grossura-fim> [-m máscara] [-n [intensidade]]");
        msg(sp, "Spike", "Exemplo: //brush spike stone 20 5 0");
        msg(sp, "Spike", "Com curvas e máscara: //brush spike deepslate 25 6 1 -n 0.6 -m !air");
        msg(sp, "Spike", "-n deixa o espinho curvo (intensidade de 0 a 1, padrão 0.5).");
        msg(sp, "Spike", "O espinho nasce no bloco que você mira e aponta na sua direção.");
        return 1;
    }

    private int spike(CommandSourceStack src, String rawArgs) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        Player actor = FabricAdapter.get().fromNativePlayer(sp);
        World world = FabricAdapter.get().fromNativeWorld(src.getLevel());

        if (!actor.hasPermission("worldedit.brush.sphere")) {
            return err(sp, "Spike", "Você não tem permissão para usar brushes do WorldEdit.");
        }

        String[] t = rawArgs.trim().split("\\s+");
        if (t.length < 4) {
            return spikeUsage(src);
        }

        double height, baseWidth, tipWidth;
        try {
            height = Double.parseDouble(t[1]);
            baseWidth = Double.parseDouble(t[2]);
            tipWidth = Double.parseDouble(t[3]);
        } catch (NumberFormatException e) {
            return err(sp, "Spike", "Altura e grossuras precisam ser números. Exemplo: //brush spike stone 20 5 0");
        }
        if (height < 1 || height > SPIKE_MAX_HEIGHT) {
            return err(sp, "Spike", "A altura deve estar entre 1 e " + (int) SPIKE_MAX_HEIGHT + ".");
        }
        if (baseWidth < 0 || tipWidth < 0 || baseWidth > SPIKE_MAX_WIDTH || tipWidth > SPIKE_MAX_WIDTH) {
            return err(sp, "Spike", "As grossuras devem estar entre 0 e " + (int) SPIKE_MAX_WIDTH + ".");
        }

        String maskInput = null;
        double curve = 0;
        for (int i = 4; i < t.length; i++) {
            switch (t[i]) {
                case "-m" -> {
                    if (i + 1 >= t.length) {
                        return err(sp, "Spike", "Faltou a máscara depois de -m.");
                    }
                    maskInput = t[++i];
                }
                case "-n" -> {
                    curve = 0.5;
                    if (i + 1 < t.length && isNumber(t[i + 1])) {
                        curve = Math.max(0, Math.min(1, Double.parseDouble(t[++i])));
                    }
                }
                default -> {
                    return err(sp, "Spike", "Opção desconhecida: " + t[i] + " (use -m ou -n)");
                }
            }
        }

        LocalSession session = WorldEdit.getInstance().getSessionManager().get(actor);
        ParserContext pc = new ParserContext();
        pc.setActor(actor);
        pc.setWorld(world);
        pc.setSession(session);
        pc.setExtent(world);

        Pattern pattern;
        Mask mask = null;
        try {
            pattern = WorldEdit.getInstance().getPatternFactory().parseFromInput(t[0], pc);
            if (maskInput != null) {
                mask = WorldEdit.getInstance().getMaskFactory().parseFromInput(maskInput, pc);
            }
        } catch (InputParseException e) {
            return err(sp, "Spike", "Bloco ou máscara inválido: " + e.getMessage());
        }

        SpikeBrush brush = new SpikeBrush(src.getServer(), sp.getUUID(),
                height, baseWidth / 2.0, tipWidth / 2.0, curve);
        try {
            BrushTool tool = session.forceBrush(
                    actor.getItemInHand(HandSide.MAIN_HAND).getType(),
                    brush,
                    "worldedit.brush.sphere");
            tool.setFill(pattern);
            tool.setSize(1);
            if (mask != null) {
                tool.setMask(mask);
            }
        } catch (WorldEditException e) {
            return err(sp, "Spike", "Não foi possível ligar o brush a este item: " + e.getMessage());
        }

        msg(sp, "Spike", "Brush spike ligado ao item na sua mão: altura " + trim(height) + ", base "
                + trim(baseWidth) + ", ponta " + trim(tipWidth)
                + (curve > 0 ? ", curvas " + trim(curve) : "")
                + (mask != null ? ", com máscara" : "")
                + ". Clique com o botão direito num bloco. Para remover: //none");
        return 1;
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

    private static final class SpikeBrush implements Brush {
        private final MinecraftServer server;
        private final UUID playerId;
        private final double height;
        private final double baseRadius;
        private final double tipRadius;
        private final double curve;

        SpikeBrush(MinecraftServer server, UUID playerId, double height,
                   double baseRadius, double tipRadius, double curve) {
            this.server = server;
            this.playerId = playerId;
            this.height = height;
            this.baseRadius = baseRadius;
            this.tipRadius = tipRadius;
            this.curve = curve;
        }

        @Override
        public void build(EditSession es, BlockVector3 position, Pattern pattern, double size)
                throws MaxChangedBlocksException {
            ServerPlayer sp = server.getPlayerList().getPlayer(playerId);
            if (sp == null) return;

            // Base do espinho: centro do bloco mirado
            double px = position.x() + 0.5;
            double py = position.y() + 0.5;
            double pz = position.z() + 0.5;

            // Direção: da base até os olhos do jogador
            double dx = sp.getX() - px;
            double dy = sp.getEyeY() - py;
            double dz = sp.getZ() - pz;
            double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len < 1.0E-6) {
                dx = 0;
                dy = 1;
                dz = 0;
            } else {
                dx /= len;
                dy /= len;
                dz /= len;
            }

            // Dois eixos perpendiculares à direção, para poder curvar o espinho
            double hx = 0, hy = 1, hz = 0;
            if (Math.abs(dy) > 0.9) {
                hx = 1;
                hy = 0;
            }
            double ux = dy * hz - dz * hy;
            double uy = dz * hx - dx * hz;
            double uz = dx * hy - dy * hx;
            double ul = Math.sqrt(ux * ux + uy * uy + uz * uz);
            ux /= ul;
            uy /= ul;
            uz /= ul;
            double vx = dy * uz - dz * uy;
            double vy = dz * ux - dx * uz;
            double vz = dx * uy - dy * ux;

            Random rnd = new Random();
            double ph1 = rnd.nextDouble() * Math.PI * 2;
            double ph2 = rnd.nextDouble() * Math.PI * 2;
            double f1 = Math.PI * 2 * (0.5 + 0.8 * rnd.nextDouble());
            double f2 = Math.PI * 2 * (0.5 + 0.8 * rnd.nextDouble());
            double amp = curve * height * 0.2;

            int steps = Math.max(2, (int) Math.ceil(height * 2 * (1 + 2 * curve)));
            Set<BlockVector3> cells = new HashSet<>();

            // Carimba esferas ao longo da linha central (reta ou curva)
            for (int i = 0; i <= steps; i++) {
                double t = i / (double) steps;
                double w1 = Math.sin(f1 * t + ph1) - Math.sin(ph1);
                double w2 = Math.sin(f2 * t + ph2) - Math.sin(ph2);
                double cx = px + dx * height * t + (ux * w1 + vx * w2) * amp;
                double cy = py + dy * height * t + (uy * w1 + vy * w2) * amp;
                double cz = pz + dz * height * t + (uz * w1 + vz * w2) * amp;

                double r = baseRadius + (tipRadius - baseRadius) * t;
                double rr = Math.max(r + 0.3, 0.75);
                double rr2 = rr * rr;

                int x0 = (int) Math.floor(cx - rr);
                int x1 = (int) Math.ceil(cx + rr);
                int y0 = (int) Math.floor(cy - rr);
                int y1 = (int) Math.ceil(cy + rr);
                int z0 = (int) Math.floor(cz - rr);
                int z1 = (int) Math.ceil(cz + rr);
                for (int x = x0; x <= x1; x++) {
                    double ex = x + 0.5 - cx;
                    for (int y = y0; y <= y1; y++) {
                        double ey = y + 0.5 - cy;
                        for (int z = z0; z <= z1; z++) {
                            double ez = z + 0.5 - cz;
                            if (ex * ex + ey * ey + ez * ez <= rr2) {
                                cells.add(BlockVector3.at(x, y, z));
                            }
                        }
                    }
                }
                if (cells.size() > SPIKE_MAX_BLOCKS) {
                    sp.sendSystemMessage(Component.literal("[Spike] ").withStyle(ChatFormatting.GREEN)
                            .append(Component.literal("Espinho grande demais. Reduza altura ou grossura.")
                                    .withStyle(ChatFormatting.RED)));
                    return;
                }
            }

            for (BlockVector3 p : cells) {
                es.setBlock(p, pattern.applyBlock(p));
            }
        }
    }

    // =====================================================================
    //  3) -ra no //paste e no //brush clipboard
    // =====================================================================

    /**
     * Caminho principal: adiciona NOVOS nós de comando ao lado dos do WorldEdit
     * (mesmo método que o //brush spike usa), sem trocar nada que já existe.
     *
     *  - //paste -ra [outras opções]            (o -ra vem logo depois do //paste)
     *  - //brush clipboard -ra [outras opções]  (também vale //brush copy e //br)
     */
    private void registerRandomAngleLiterals(CommandDispatcher<CommandSourceStack> dispatcher) {
        RandomAngleCommand paste = new RandomAngleCommand(null, false);
        dispatcher.register(Commands.literal("/paste")
                .then(Commands.literal("-ra")
                        .executes(paste)
                        .then(Commands.argument("rest", StringArgumentType.greedyString())
                                .executes(paste))));

        RandomAngleCommand brush = new RandomAngleCommand(null, true);
        for (String name : List.of("brush", "br", "/brush", "/br")) {
            for (String sub : List.of("clipboard", "copy")) {
                dispatcher.register(Commands.literal(name)
                        .then(Commands.literal(sub)
                                .executes(brush)
                                .then(Commands.argument("args", StringArgumentType.greedyString())
                                        .executes(brush))));
            }
        }
    }

    private void installRandomAngleHooks(MinecraftServer server) {
        serverRef = server;
        if (!eventsRegistered) {
            WorldEdit.getInstance().getEventBus().register(new ClipboardEvents());
            eventsRegistered = true;
        }
        CommandDispatcher<CommandSourceStack> dispatcher = server.getCommands().getDispatcher();
        hook(dispatcher, "/paste", false);
        for (String name : List.of("brush", "br", "/brush", "/br")) {
            hook(dispatcher, name, true);
        }
    }

    /**
     * Troca o executor do argumento "args" do comando do WorldEdit por um que
     * entende o -ra e, quando ele não aparece, repassa tudo ao executor original.
     */
    private void hook(CommandDispatcher<CommandSourceStack> dispatcher, String name, boolean brush) {
        CommandNode<CommandSourceStack> base = dispatcher.getRoot().getChild(name);
        if (base == null) {
            LOGGER.warn("[Revolve] Comando {} não encontrado; -ra indisponível nele.", name);
            return;
        }
        CommandNode<CommandSourceStack> args = base.getChild("args");
        if (args == null || args.getCommand() == null) {
            LOGGER.warn("[Revolve] Comando {} sem argumento 'args'; -ra indisponível nele.", name);
            return;
        }
        Command<CommandSourceStack> original = args.getCommand();
        if (original instanceof RandomAngleCommand) {
            return;
        }
        // Registrar de novo o mesmo caminho faz o Brigadier juntar com o nó existente
        // e trocar apenas o executor.
        dispatcher.register(Commands.literal(name)
                .then(Commands.argument("args", StringArgumentType.greedyString())
                        .executes(new RandomAngleCommand(original, brush))));
        LOGGER.info("[Revolve] -ra instalado em {}", name);
    }

    private static final class RandomAngleCommand implements Command<CommandSourceStack> {
        private final Command<CommandSourceStack> original;
        private final boolean brush;

        RandomAngleCommand(Command<CommandSourceStack> original, boolean brush) {
            this.original = original;
            this.brush = brush;
        }

        @Override
        public int run(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
            String[] tok = ctx.getInput().trim().split("\\s+");

            boolean hasRa = false;
            boolean center = false;
            List<String> rest = new ArrayList<>();
            for (int i = 0; i < tok.length; i++) {
                if (i > 0 && tok[i].equals("-ra")) {
                    hasRa = true;
                } else if (brush && i > 0 && tok[i].equals("-c")) {
                    center = true;
                } else {
                    rest.add(tok[i]);
                }
            }
            boolean isClipboardBrush = tok.length > 1
                    && (tok[1].equals("clipboard") || tok[1].equals("copy"));

            // Brush que não é clipboard, ou //paste sem -ra: comportamento normal do WorldEdit
            if (brush ? !isClipboardBrush : !hasRa) {
                return forward(ctx);
            }
            if (!(ctx.getSource().getEntity() instanceof ServerPlayer sp)) {
                return forward(ctx);
            }

            Player actor = FabricAdapter.get().fromNativePlayer(sp);
            LocalSession session = WorldEdit.getInstance().getSessionManager().get(actor);

            if (brush) {
                // Por padrão o clipboard brush cola pela posição do //copy (como o -o do WorldEdit)
                if (!center && !hasOriginFlag(rest)) {
                    rest.add("-o");
                }
                return runBrush(sp, actor, session, "/" + String.join(" ", rest), hasRa, !center);
            }
            return runPaste(sp, actor, session, "/" + String.join(" ", rest));
        }

        private static boolean hasOriginFlag(List<String> tokens) {
            for (int i = 2; i < tokens.size(); i++) {
                String t = tokens.get(i);
                if (t.length() > 1 && t.startsWith("-") && !t.equals("-m") && t.indexOf('o') >= 1) {
                    return true;
                }
            }
            return false;
        }

        /** Repassa o comando ao WorldEdit exatamente como ele mesmo faria. */
        private int forward(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
            if (original != null) {
                return original.run(ctx);
            }
            if (ctx.getSource().getEntity() instanceof ServerPlayer sp) {
                Player actor = FabricAdapter.get().fromNativePlayer(sp);
                WorldEdit.getInstance().getEventBus().post(
                        new CommandEvent(actor, "/" + ctx.getInput()));
                return 1;
            }
            return 0;
        }

        private int runPaste(ServerPlayer sp, Player actor, LocalSession session, String cleaned) {
            if (!actor.hasPermission("worldedit.clipboard.paste")) {
                err(sp, "Paste", "Você não tem permissão para colar com o WorldEdit.");
                return 0;
            }
            ClipboardHolder holder;
            try {
                holder = session.getClipboard();
            } catch (EmptyClipboardException e) {
                err(sp, "Paste", "Seu clipboard está vazio. Use //copy primeiro.");
                return 0;
            }

            double angle = ThreadLocalRandom.current().nextDouble() * 360.0;
            ClipboardHolder rotated;
            try {
                // Gira o clipboard de verdade (sem buracos) e cola o resultado
                rotated = bake(holder.getClipboard(),
                        holder.getTransform().combine(new AffineTransform().rotateY(angle)));
            } catch (IllegalArgumentException | WorldEditException e) {
                err(sp, "Paste", "Não foi possível girar o clipboard: " + e.getMessage());
                return 0;
            }

            session.setClipboard(rotated);
            try {
                // Executa o //paste normal do WorldEdit (todas as outras opções funcionam)
                WorldEdit.getInstance().getEventBus().post(new CommandEvent(actor, cleaned));
            } finally {
                session.setClipboard(holder);
            }
            msg(sp, "Paste", "Colado com rotação aleatória de " + Math.round(angle) + "°.");
            return 1;
        }

        private int runBrush(ServerPlayer sp, Player actor, LocalSession session, String cleaned,
                             boolean random, boolean shiftUp) {
            var itemType = actor.getItemInHand(HandSide.MAIN_HAND).getType();
            Tool before = session.getTool(itemType);
            Brush beforeBrush = before instanceof BrushTool bt ? bt.getBrush() : null;

            // Deixa o WorldEdit criar o clipboard brush normalmente
            WorldEdit.getInstance().getEventBus().post(new CommandEvent(actor, cleaned));

            Tool after = session.getTool(itemType);
            if (!(after instanceof BrushTool tool)) {
                return 0;
            }
            Brush current = tool.getBrush();
            if (current == beforeBrush || !(current instanceof ClipboardBrush clipboardBrush)) {
                // O WorldEdit não criou o brush (erro já mostrado por ele)
                return 0;
            }

            try {
                tool.setBrush(OriginClipboardBrush.from(clipboardBrush, random, shiftUp),
                        "worldedit.brush.clipboard");
                msg(sp, "Paste", "Clipboard brush pronto: cola pela posição do //copy"
                        + (random ? ", com rotação aleatória a cada clique" : "") + ".");
                return 1;
            } catch (ReflectiveOperationException | ClassCastException e) {
                LOGGER.error("[Revolve] Não foi possível ajustar o clipboard brush", e);
                err(sp, "Paste", "Não foi possível ajustar este brush (veja o log).");
                return 0;
            }
        }
    }

    /**
     * Envolve o clipboard brush do WorldEdit para (1) apoiar a origem do //copy no bloco
     * logo acima do que você mira e (2) girar o clipboard de verdade, sem buracos, quando
     * o -ra é usado.
     */
    private static final class OriginClipboardBrush implements Brush {
        private final ClipboardBrush delegate;
        private final ClipboardHolder holder;
        private final boolean ignoreAir;
        private final boolean ignoreVoid;
        private final boolean usingOrigin;
        private final boolean entities;
        private final boolean biomes;
        private final Mask sourceMask;
        private final boolean random;
        private final boolean shiftUp;

        private OriginClipboardBrush(ClipboardBrush delegate, ClipboardHolder holder,
                                     boolean ignoreAir, boolean ignoreVoid, boolean usingOrigin,
                                     boolean entities, boolean biomes, Mask sourceMask,
                                     boolean random, boolean shiftUp) {
            this.delegate = delegate;
            this.holder = holder;
            this.ignoreAir = ignoreAir;
            this.ignoreVoid = ignoreVoid;
            this.usingOrigin = usingOrigin;
            this.entities = entities;
            this.biomes = biomes;
            this.sourceMask = sourceMask;
            this.random = random;
            this.shiftUp = shiftUp;
        }

        static OriginClipboardBrush from(ClipboardBrush cb, boolean random, boolean shiftUp)
                throws ReflectiveOperationException {
            return new OriginClipboardBrush(cb,
                    (ClipboardHolder) field(cb, "holder"),
                    (boolean) field(cb, "ignoreAirBlocks"),
                    (boolean) field(cb, "ignoreStructureVoidBlocks"),
                    (boolean) field(cb, "usingOrigin"),
                    (boolean) field(cb, "pasteEntities"),
                    (boolean) field(cb, "pasteBiomes"),
                    (Mask) field(cb, "sourceMask"),
                    random, shiftUp);
        }

        private static Object field(Object target, String name) throws ReflectiveOperationException {
            Field f = ClipboardBrush.class.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        }

        @Override
        public void build(EditSession es, BlockVector3 position, Pattern pattern, double size)
                throws MaxChangedBlocksException {
            BlockVector3 pos = shiftUp ? position.add(0, 1, 0) : position;
            if (!random) {
                delegate.build(es, pos, pattern, size);
                return;
            }
            double angle = ThreadLocalRandom.current().nextDouble() * 360.0;
            ClipboardHolder rotated;
            try {
                rotated = bake(holder.getClipboard(),
                        holder.getTransform().combine(new AffineTransform().rotateY(angle)));
            } catch (IllegalArgumentException | WorldEditException e) {
                delegate.build(es, pos, pattern, size);
                return;
            }
            new ClipboardBrush(rotated, ignoreAir, ignoreVoid, usingOrigin, entities, biomes, sourceMask)
                    .build(es, pos, pattern, size);
        }
    }

    // ----- Girar o clipboard de verdade (sem buracos) -----

    private static final long BAKE_MAX_VOLUME = 8_000_000L;

    private record Baked(Clipboard source, Transform total, int sourceFacing) {}

    /** Direção "para frente" do perfil (0=sul, 1=oeste, 2=norte, 3=leste) quando o clipboard foi criado. */
    private static final Map<ClipboardHolder, Integer> FACING =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<ClipboardHolder, Baked> BAKED =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static volatile MinecraftServer serverRef;
    private static boolean eventsRegistered;

    private static int cardinal(double yaw) {
        return Math.floorMod((int) Math.round(yaw / 90.0), 4);
    }

    private static int cardinalFromVector(double x, double z) {
        if (Math.abs(z) >= Math.abs(x)) {
            return z >= 0 ? 0 : 2;
        }
        return x > 0 ? 3 : 1;
    }

    private static double[] cardinalVector(int q) {
        return switch (q) {
            case 1 -> new double[]{-1, 0};
            case 2 -> new double[]{0, -1};
            case 3 -> new double[]{1, 0};
            default -> new double[]{0, 1};
        };
    }

    private static int rotateCardinal(int q, Transform t) {
        double[] f = cardinalVector(q);
        Vector3 r = t.apply(Vector3.at(f[0], 0, f[1])).subtract(t.apply(Vector3.ZERO));
        return cardinalFromVector(r.x(), r.z());
    }

    private static boolean nearInt(double v) {
        return Math.abs(v - Math.rint(v)) < 1.0E-4;
    }

    /** true se a transformação só tem giros de 90° (o WorldEdit já trata esses bem). */
    private static boolean isQuarterTurns(Transform t) {
        Vector3 o = t.apply(Vector3.ZERO);
        for (Vector3 v : new Vector3[]{Vector3.UNIT_X, Vector3.UNIT_Y, Vector3.UNIT_Z}) {
            Vector3 r = t.apply(v).subtract(o);
            if (!nearInt(r.x()) || !nearInt(r.y()) || !nearInt(r.z())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Gira o clipboard por amostragem inversa: para cada bloco do resultado, procura de qual
     * bloco original ele veio. Assim não sobram buracos em ângulos como 45°.
     */
    private static ClipboardHolder bake(Clipboard src, Transform total) throws WorldEditException {
        Region sr = src.getRegion();
        BlockVector3 origin = src.getOrigin();
        BlockVector3 smin = sr.getMinimumPoint();
        BlockVector3 smax = sr.getMaximumPoint();

        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        for (int i = 0; i < 8; i++) {
            double cx = ((i & 1) == 0 ? smin.x() - 0.5 : smax.x() + 0.5) - origin.x();
            double cy = ((i & 2) == 0 ? smin.y() - 0.5 : smax.y() + 0.5) - origin.y();
            double cz = ((i & 4) == 0 ? smin.z() - 0.5 : smax.z() + 0.5) - origin.z();
            Vector3 r = total.apply(Vector3.at(cx, cy, cz));
            minX = Math.min(minX, r.x());
            minY = Math.min(minY, r.y());
            minZ = Math.min(minZ, r.z());
            maxX = Math.max(maxX, r.x());
            maxY = Math.max(maxY, r.y());
            maxZ = Math.max(maxZ, r.z());
        }
        BlockVector3 dmin = BlockVector3.at((int) Math.floor(minX), (int) Math.floor(minY), (int) Math.floor(minZ));
        BlockVector3 dmax = BlockVector3.at((int) Math.ceil(maxX), (int) Math.ceil(maxY), (int) Math.ceil(maxZ));
        long volume = (long) (dmax.x() - dmin.x() + 1) * (dmax.y() - dmin.y() + 1) * (dmax.z() - dmin.z() + 1);
        if (volume > BAKE_MAX_VOLUME) {
            throw new IllegalArgumentException("o clipboard ficaria grande demais depois de girar");
        }

        BlockVector3 amin = origin.add(dmin);
        BlockVector3 amax = origin.add(dmax);
        BlockArrayClipboard dst = new BlockArrayClipboard(new CuboidRegion(amin, amax));
        dst.setOrigin(origin);
        Transform inv = total.inverse();

        for (int x = amin.x(); x <= amax.x(); x++) {
            for (int y = amin.y(); y <= amax.y(); y++) {
                for (int z = amin.z(); z <= amax.z(); z++) {
                    Vector3 s = inv.apply(Vector3.at(x - origin.x(), y - origin.y(), z - origin.z()));
                    BlockVector3 from = origin.add((int) Math.round(s.x()), (int) Math.round(s.y()),
                            (int) Math.round(s.z()));
                    if (!sr.contains(from)) continue;
                    BaseBlock b = src.getFullBlock(from);
                    if (b.getBlockType().getMaterial().isAir()) continue;
                    dst.setBlock(BlockVector3.at(x, y, z), BlockTransformExtent.transform(b, total));
                }
            }
        }
        return new ClipboardHolder(dst);
    }

    /**
     * Ouve os comandos do WorldEdit para (1) corrigir o //rotate com ângulos que não são
     * múltiplos de 90° e (2) guardar a direção em que o jogador olhava quando o clipboard
     * foi criado (usada pelo //brush sweep).
     */
    public static final class ClipboardEvents {
        @Subscribe(priority = EventHandler.Priority.VERY_LATE)
        public void onCommand(CommandEvent event) {
            try {
                handle(event);
            } catch (Exception e) {
                LOGGER.error("[Revolve] Erro ao processar comando do WorldEdit", e);
            }
        }

        private void handle(CommandEvent event) {
            if (!(event.getActor() instanceof Player player)) return;
            MinecraftServer srv = serverRef;
            if (srv == null) return;
            ServerPlayer sp = srv.getPlayerList().getPlayer(player.getUniqueId());
            if (sp == null) return;

            LocalSession session = WorldEdit.getInstance().getSessionManager().get(player);
            ClipboardHolder holder;
            try {
                holder = session.getClipboard();
            } catch (EmptyClipboardException e) {
                return;
            }

            String args = event.getArguments();
            String cmd = args == null ? "" : args.trim().split("\\s+")[0];
            if (cmd.equals("//rotate")) {
                fixRotate(sp, session, holder);
                return;
            }

            // Clipboard novo: guarda para onde o jogador olhava neste momento
            if (!FACING.containsKey(holder)) {
                FACING.put(holder, cardinal(sp.getYRot()));
            }
        }

        private void fixRotate(ServerPlayer sp, LocalSession session, ClipboardHolder holder) {
            Transform now = holder.getTransform();
            if (isQuarterTurns(now)) {
                return; // giros de 90° o WorldEdit já faz certo
            }

            Baked prev = BAKED.get(holder);
            Clipboard source;
            Transform total;
            int sourceFacing;
            if (prev != null) {
                source = prev.source();
                total = prev.total().combine(now);
                sourceFacing = prev.sourceFacing();
            } else {
                source = holder.getClipboard();
                total = now;
                sourceFacing = FACING.getOrDefault(holder, cardinal(sp.getYRot()));
            }

            try {
                ClipboardHolder baked = bake(source, total);
                FACING.put(baked, rotateCardinal(sourceFacing, total));
                BAKED.put(baked, new Baked(source, total, sourceFacing));
                session.setClipboard(baked);
                msg(sp, "Rotate", "Clipboard girado sem buracos. Pode colar com //paste.");
            } catch (IllegalArgumentException | WorldEditException e) {
                err(sp, "Rotate", "Não foi possível girar o clipboard: " + e.getMessage());
            }
        }
    }

    // =====================================================================
    //  4) //brush cliff e //brush pad (terreno)
    // =====================================================================

    private static final int CLIFF_MAX_WIDTH = 100;
    private static final double CLIFF_STEEPNESS = 1.5;
    private static final int CLIFF_MAX_DEPTH = 320;
    private static final int TERRAIN_MAX_BLOCKS = 1_000_000;
    private static final int PAD_MAX_SIZE = 64;
    private static final int PAD_MAX_SMOOTH = 16;
    private static final int PAD_DEFAULT_SMOOTH = 4;
    private static final int PAD_REACH = 48;

    private record Op(int x, int y, int z, BlockState state) {}

    private void registerTerrainBrushes(CommandDispatcher<CommandSourceStack> dispatcher) {
        for (String name : List.of("brush", "br", "/brush", "/br")) {
            dispatcher.register(Commands.literal(name)
                    .then(Commands.literal("cliff")
                            .executes(ctx -> cliffUsage(ctx.getSource()))
                            .then(Commands.argument("args", StringArgumentType.greedyString())
                                    .executes(ctx -> cliff(ctx.getSource(),
                                            StringArgumentType.getString(ctx, "args")))))
                    .then(Commands.literal("pad")
                            .executes(ctx -> padUsage(ctx.getSource()))
                            .then(Commands.argument("args", StringArgumentType.greedyString())
                                    .executes(ctx -> pad(ctx.getSource(),
                                            StringArgumentType.getString(ctx, "args"))))));
        }
    }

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

    /** Blocos de superfície que, no miolo do terreno, viram terra. */
    private static boolean isGrassLike(BlockState s) {
        String id = s.getBlockType().id();
        return id.equals("minecraft:grass_block") || id.equals("minecraft:podzol")
                || id.equals("minecraft:mycelium") || id.equals("minecraft:dirt_path")
                || id.equals("minecraft:farmland");
    }

    /** Chão de verdade: sólido, que não seja líquido, folha, tronco etc. */
    private static boolean isGround(BlockState s) {
        var m = s.getBlockType().getMaterial();
        if (m.isAir() || m.isLiquid() || !m.isMovementBlocker()) return false;
        String id = s.getBlockType().id();
        return !(id.endsWith("_leaves") || id.endsWith("_log") || id.endsWith("_wood")
                || id.endsWith("_stem") || id.endsWith("_hyphae"));
    }

    private static void applyOps(EditSession es, List<Op> ops) throws MaxChangedBlocksException {
        for (Op o : ops) {
            es.setBlock(BlockVector3.at(o.x(), o.y(), o.z()), o.state());
        }
    }

    // ----- cliff -----

    private int cliffUsage(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        msg(sp, "Cliff", "Uso: //brush cliff <largura> [-m máscara]");
        msg(sp, "Cliff", "Exemplo: //brush cliff 20");
        msg(sp, "Cliff", "Mire num objeto no alto e clique: nasce uma montanha embaixo dele, com os blocos do chão.");
        return 1;
    }

    private int cliff(CommandSourceStack src, String rawArgs) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        Player actor = FabricAdapter.get().fromNativePlayer(sp);
        World world = FabricAdapter.get().fromNativeWorld(src.getLevel());

        if (!actor.hasPermission("worldedit.brush.sphere")) {
            return err(sp, "Cliff", "Você não tem permissão para usar brushes do WorldEdit.");
        }

        String[] t = rawArgs.trim().split("\\s+");
        int width;
        try {
            width = Integer.parseInt(t[0]);
        } catch (NumberFormatException e) {
            return err(sp, "Cliff", "A largura precisa ser um número. Exemplo: //brush cliff 20");
        }
        if (width < 2 || width > CLIFF_MAX_WIDTH) {
            return err(sp, "Cliff", "A largura deve estar entre 2 e " + CLIFF_MAX_WIDTH + ".");
        }

        String maskInput = null;
        for (int i = 1; i < t.length; i++) {
            if (t[i].equals("-m")) {
                if (i + 1 >= t.length) {
                    return err(sp, "Cliff", "Faltou a máscara depois de -m.");
                }
                maskInput = t[++i];
            } else {
                return err(sp, "Cliff", "Opção desconhecida: " + t[i] + " (use apenas -m)");
            }
        }

        LocalSession session = WorldEdit.getInstance().getSessionManager().get(actor);
        Mask mask = null;
        try {
            if (maskInput != null) {
                mask = parseMask(maskInput, actor, world, session);
            }
        } catch (InputParseException e) {
            return err(sp, "Cliff", "Máscara inválida: " + e.getMessage());
        }

        return bindBrush(sp, actor, session,
                new CliffBrush(src.getServer(), sp.getUUID(), width), mask, "Cliff",
                "Brush cliff ligado ao item na sua mão: largura " + width);
    }

    private static final class CliffBrush implements Brush {
        private final MinecraftServer server;
        private final UUID playerId;
        private final int width;

        CliffBrush(MinecraftServer server, UUID playerId, int width) {
            this.server = server;
            this.playerId = playerId;
            this.width = width;
        }

        @Override
        public void build(EditSession es, BlockVector3 position, Pattern pattern, double size)
                throws MaxChangedBlocksException {
            ServerPlayer sp = server.getPlayerList().getPlayer(playerId);
            if (sp == null) return;

            // A montanha começa logo abaixo do bloco mirado
            int topY = position.y() - 1;
            double cx = position.x() + 0.5;
            double cz = position.z() + 0.5;
            double maxR = width / 2.0;
            double topR = Math.min(maxR, Math.max(1.0, width * 0.12));
            int minWorldY = es.getMinimumPoint().y();

            int x0 = (int) Math.floor(cx - maxR);
            int x1 = (int) Math.ceil(cx + maxR);
            int z0 = (int) Math.floor(cz - maxR);
            int z1 = (int) Math.ceil(cz + maxR);

            BlockState dirt = BlockTypes.DIRT.getDefaultState();
            List<Op> ops = new ArrayList<>();

            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    double d = Math.hypot(x + 0.5 - cx, z + 0.5 - cz);
                    if (d > maxR) continue;

                    // Altura onde esta coluna começa: topo estreito, depois cai no declive fixo
                    int startY = d <= topR ? topY
                            : topY - (int) Math.floor((d - topR) * CLIFF_STEEPNESS);
                    if (startY < minWorldY) continue;

                    // Desce pelo ar até achar o chão
                    int limit = Math.max(minWorldY, startY - CLIFF_MAX_DEPTH);
                    int y = startY;
                    while (y >= limit && isAirAt(es, x, y, z)) {
                        y--;
                    }
                    if (y == startY || y < limit) continue; // já há terreno mais alto, ou não há chão

                    BlockState ground = es.getBlock(BlockVector3.at(x, y, z));
                    if (ground.getBlockType().getMaterial().isLiquid()) continue;

                    BlockState body = isGrassLike(ground) ? dirt : ground;
                    for (int yy = y + 1; yy <= startY; yy++) {
                        ops.add(new Op(x, yy, z, yy == startY ? ground : body));
                    }
                    if (ops.size() > TERRAIN_MAX_BLOCKS) {
                        err(sp, "Cliff", "Cliff grande demais. Reduza a largura. Nada foi alterado.");
                        return;
                    }
                }
            }

            if (ops.isEmpty()) {
                msg(sp, "Cliff", "Nada para preencher aqui (já há terreno, ou não há chão embaixo).");
                return;
            }
            applyOps(es, ops);
            msg(sp, "Cliff", ops.size() + " blocos colocados.");
        }
    }

    // ----- pad (terraplanagem) -----

    private int padUsage(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        msg(sp, "Pad", "Uso: //brush pad <largura> [comprimento] [-s suavização] [-m máscara]");
        msg(sp, "Pad", "Exemplo: //brush pad 12 16 -s 5   (lote de 12x16, borda suave de 5 blocos)");
        msg(sp, "Pad", "Só a largura faz um lote redondo. Com o comprimento, vira retângulo na direção em que você olha.");
        msg(sp, "Pad", "O bloco que você mira define o nível do lote.");
        return 1;
    }

    private int pad(CommandSourceStack src, String rawArgs) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        Player actor = FabricAdapter.get().fromNativePlayer(sp);
        World world = FabricAdapter.get().fromNativeWorld(src.getLevel());

        if (!actor.hasPermission("worldedit.brush.sphere")) {
            return err(sp, "Pad", "Você não tem permissão para usar brushes do WorldEdit.");
        }

        String[] t = rawArgs.trim().split("\\s+");
        int width;
        try {
            width = Integer.parseInt(t[0]);
        } catch (NumberFormatException e) {
            return err(sp, "Pad", "A largura precisa ser um número. Exemplo: //brush pad 12 16");
        }
        int length = 0;
        int next = 1;
        if (t.length > 1 && !t[1].startsWith("-")) {
            try {
                length = Integer.parseInt(t[1]);
            } catch (NumberFormatException e) {
                return err(sp, "Pad", "O comprimento precisa ser um número.");
            }
            next = 2;
        }
        if (width < 1 || width > PAD_MAX_SIZE || (next == 2 && (length < 1 || length > PAD_MAX_SIZE))) {
            return err(sp, "Pad", "Largura e comprimento devem estar entre 1 e " + PAD_MAX_SIZE + ".");
        }

        int smooth = PAD_DEFAULT_SMOOTH;
        String maskInput = null;
        for (int i = next; i < t.length; i++) {
            switch (t[i]) {
                case "-s" -> {
                    if (i + 1 >= t.length || !isNumber(t[i + 1])) {
                        return err(sp, "Pad", "Faltou o número depois de -s.");
                    }
                    smooth = (int) Double.parseDouble(t[++i]);
                    if (smooth < 0 || smooth > PAD_MAX_SMOOTH) {
                        return err(sp, "Pad", "A suavização deve estar entre 0 e " + PAD_MAX_SMOOTH + ".");
                    }
                }
                case "-m" -> {
                    if (i + 1 >= t.length) {
                        return err(sp, "Pad", "Faltou a máscara depois de -m.");
                    }
                    maskInput = t[++i];
                }
                default -> {
                    return err(sp, "Pad", "Opção desconhecida: " + t[i] + " (use -s ou -m)");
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
            return err(sp, "Pad", "Máscara inválida: " + e.getMessage());
        }

        String shape = length > 0 ? width + "x" + length : "redondo de " + width;
        return bindBrush(sp, actor, session,
                new PadBrush(src.getServer(), sp.getUUID(), width, length, smooth), mask, "Pad",
                "Brush pad ligado ao item na sua mão: lote " + shape + ", borda suave " + smooth);
    }

    private static final class PadBrush implements Brush {
        private final MinecraftServer server;
        private final UUID playerId;
        private final int width;
        private final int length; // 0 = lote redondo
        private final int smooth;

        PadBrush(MinecraftServer server, UUID playerId, int width, int length, int smooth) {
            this.server = server;
            this.playerId = playerId;
            this.width = width;
            this.length = length;
            this.smooth = smooth;
        }

        @Override
        public void build(EditSession es, BlockVector3 position, Pattern pattern, double size)
                throws MaxChangedBlocksException {
            ServerPlayer sp = server.getPlayerList().getPlayer(playerId);
            if (sp == null) return;

            boolean rect = length > 0;

            // Direção em que o jogador olha, encaixada nos eixos do mundo (norte/sul/leste/oeste)
            int q = Math.floorMod((int) Math.round(sp.getYRot() / 90.0), 4);
            int fx = q == 1 ? -1 : (q == 3 ? 1 : 0);
            int fz = q == 0 ? 1 : (q == 2 ? -1 : 0);
            int rx = -fz;
            int rz = fx;

            double halfW = width / 2.0;
            double halfL = length / 2.0;
            double cx = position.x() + 0.5;
            double cz = position.z() + 0.5;

            int level = position.y(); // o bloco mirado é a superfície do lote
            int minWorldY = es.getMinimumPoint().y();
            int maxWorldY = es.getMaximumPoint().y();
            int top = Math.min(level + PAD_REACH, maxWorldY);
            int bottom = Math.max(level - PAD_REACH, minWorldY);

            double extent = rect ? Math.max(halfW, halfL) : halfW;
            int reach = (int) Math.ceil(extent + smooth) + 1;

            BlockState dirt = BlockTypes.DIRT.getDefaultState();
            BlockState air = BlockTypes.AIR.getDefaultState();
            List<Op> ops = new ArrayList<>();
            int ignored = 0;

            for (int x = (int) Math.floor(cx) - reach; x <= (int) Math.floor(cx) + reach; x++) {
                for (int z = (int) Math.floor(cz) - reach; z <= (int) Math.floor(cz) + reach; z++) {
                    double dx = x + 0.5 - cx;
                    double dz = z + 0.5 - cz;

                    // Distância até a borda do lote (0 = dentro do lote)
                    double dist;
                    if (rect) {
                        double along = dx * fx + dz * fz;
                        double across = dx * rx + dz * rz;
                        double ox = Math.max(Math.abs(across) - halfW, 0);
                        double oz = Math.max(Math.abs(along) - halfL, 0);
                        dist = Math.hypot(ox, oz);
                    } else {
                        dist = Math.max(0, Math.hypot(dx, dz) - halfW);
                    }
                    if (dist > smooth) continue;

                    // Altura natural do chão nesta coluna
                    int h = Integer.MIN_VALUE;
                    for (int y = top; y >= bottom; y--) {
                        if (isGround(es.getBlock(BlockVector3.at(x, y, z)))) {
                            h = y;
                            break;
                        }
                    }
                    if (h == Integer.MIN_VALUE || h >= top) {
                        ignored++;
                        continue;
                    }

                    // Altura final: o nível dentro do lote, e uma rampa suave na borda
                    int target;
                    if (dist <= 0) {
                        target = level;
                    } else {
                        double s = dist / smooth;
                        s = s * s * (3 - 2 * s);
                        target = (int) Math.round(level + (h - level) * s);
                    }
                    target = Math.max(bottom, Math.min(top - 1, target));

                    BlockState surface = es.getBlock(BlockVector3.at(x, h, z));
                    BlockState body = isGrassLike(surface) ? dirt : surface;

                    if (target > h) {
                        // aterro
                        for (int y = h + 1; y <= target; y++) {
                            ops.add(new Op(x, y, z, y == target ? surface : body));
                        }
                    } else if (target < h) {
                        // corte
                        for (int y = target + 1; y <= h; y++) {
                            ops.add(new Op(x, y, z, air));
                        }
                        if (isGrassLike(surface)) {
                            ops.add(new Op(x, target, z, surface));
                        }
                    }

                    // Limpa o que sobrar acima (árvores, folhas, plantas)
                    for (int y = Math.max(target, h) + 1; y <= top; y++) {
                        if (!isAirAt(es, x, y, z)) {
                            ops.add(new Op(x, y, z, air));
                        }
                    }

                    if (ops.size() > TERRAIN_MAX_BLOCKS) {
                        err(sp, "Pad", "Lote grande demais para este terreno. Reduza o tamanho. Nada foi alterado.");
                        return;
                    }
                }
            }

            if (ops.isEmpty()) {
                msg(sp, "Pad", "O terreno aqui já está no nível do lote.");
            } else {
                applyOps(es, ops);
                msg(sp, "Pad", ops.size() + " blocos alterados.");
            }
            if (ignored > 0) {
                err(sp, "Pad", ignored + " colunas foram ignoradas (terreno a mais de "
                        + PAD_REACH + " blocos de diferença do nível). Escolha um ponto mais central.");
            }
        }
    }

    // =====================================================================
    //  5) //brush sweep
    // =====================================================================

    private static final double SWEEP_STEP = 0.35;
    private static final int SWEEP_MAX_VOXELS = 20_000;
    private static final double SWEEP_MAX_LENGTH = 800;
    private static final long SWEEP_MAX_WORK = 60_000_000L;
    private static final int SWEEP_MAX_BLOCKS = 2_000_000;
    private static final long SWEEP_DEBOUNCE_MS = 350;
    private static final Map<UUID, SweepBrush> SWEEP_ACTIVE = new ConcurrentHashMap<>();
    private static int sweepTicks;

    private record V3(double x, double y, double z) {
        V3 add(V3 o) {
            return new V3(x + o.x, y + o.y, z + o.z);
        }

        V3 sub(V3 o) {
            return new V3(x - o.x, y - o.y, z - o.z);
        }

        V3 mul(double k) {
            return new V3(x * k, y * k, z * k);
        }

        double dot(V3 o) {
            return x * o.x + y * o.y + z * o.z;
        }

        V3 cross(V3 o) {
            return new V3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x);
        }

        double len() {
            return Math.sqrt(dot(this));
        }

        V3 norm() {
            double l = len();
            return l < 1.0E-9 ? this : mul(1.0 / l);
        }
    }

    private static double catmullAxis(double a, double b, double c, double d, double t) {
        double t2 = t * t;
        double t3 = t2 * t;
        return 0.5 * ((2 * b) + (-a + c) * t + (2 * a - 5 * b + 4 * c - d) * t2
                + (-a + 3 * b - 3 * c + d) * t3);
    }

    private static V3 catmull(V3 p0, V3 p1, V3 p2, V3 p3, double t) {
        return new V3(catmullAxis(p0.x(), p1.x(), p2.x(), p3.x(), t),
                catmullAxis(p0.y(), p1.y(), p2.y(), p3.y(), t),
                catmullAxis(p0.z(), p1.z(), p2.z(), p3.z(), t));
    }

    /** Curva suave que passa por todos os pontos, com posição, tangente e quadro (direita/cima) em cada amostra. */
    private static final class Curve {
        final V3[] pos;
        final V3[] tan;
        final V3[] right;
        final V3[] up;
        final double length;

        private Curve(V3[] pos, V3[] tan, V3[] right, V3[] up, double length) {
            this.pos = pos;
            this.tan = tan;
            this.right = right;
            this.up = up;
            this.length = length;
        }

        static Curve build(List<V3> pts) {
            int n = pts.size();
            if (n < 2) return null;

            List<V3> e = new ArrayList<>();
            e.add(pts.get(0).mul(2).sub(pts.get(1)));
            e.addAll(pts);
            e.add(pts.get(n - 1).mul(2).sub(pts.get(n - 2)));

            // 1) Curva densa (Catmull-Rom)
            List<V3> dense = new ArrayList<>();
            for (int i = 0; i < n - 1; i++) {
                V3 p0 = e.get(i);
                V3 p1 = e.get(i + 1);
                V3 p2 = e.get(i + 2);
                V3 p3 = e.get(i + 3);
                int m = Math.max(8, (int) Math.ceil(p2.sub(p1).len() * 6));
                for (int k = 0; k < m; k++) {
                    dense.add(catmull(p0, p1, p2, p3, k / (double) m));
                }
            }
            dense.add(pts.get(n - 1));

            int dn = dense.size();
            double[] cum = new double[dn];
            for (int i = 1; i < dn; i++) {
                cum[i] = cum[i - 1] + dense.get(i).sub(dense.get(i - 1)).len();
            }
            double total = cum[dn - 1];
            if (total < 1.0E-6) return null;

            // 2) Reamostra com espaçamento igual
            int count = Math.max(2, (int) Math.ceil(total / SWEEP_STEP) + 1);
            V3[] pos = new V3[count];
            V3[] tan = new V3[count];
            V3[] right = new V3[count];
            V3[] up = new V3[count];

            int k = 0;
            V3 lastTan = new V3(0, 0, 1);
            for (int j = 0; j < count; j++) {
                double s = total * j / (count - 1);
                while (k < dn - 2 && cum[k + 1] < s) k++;
                double segLen = cum[k + 1] - cum[k];
                double u = segLen < 1.0E-9 ? 0 : (s - cum[k]) / segLen;
                V3 a = dense.get(k);
                V3 b = dense.get(k + 1);
                pos[j] = a.add(b.sub(a).mul(u));
                V3 t = dense.get(Math.min(k + 2, dn - 1)).sub(dense.get(Math.max(k - 1, 0)));
                if (t.len() < 1.0E-9) {
                    t = lastTan;
                }
                tan[j] = t.norm();
                lastTan = tan[j];
            }

            // 3) Quadros por transporte paralelo (o perfil não torce à toa)
            V3 r = Math.abs(tan[0].y()) > 0.99
                    ? new V3(1, 0, 0)
                    : new V3(0, 1, 0).cross(tan[0]).norm();
            for (int j = 0; j < count; j++) {
                if (j > 0) {
                    V3 rp = right[j - 1];
                    V3 proj = rp.sub(tan[j].mul(rp.dot(tan[j])));
                    if (proj.len() > 1.0E-6) {
                        r = proj.norm();
                    }
                } else {
                    V3 proj = r.sub(tan[0].mul(r.dot(tan[0])));
                    if (proj.len() > 1.0E-6) {
                        r = proj.norm();
                    }
                }
                right[j] = r;
                up[j] = tan[j].cross(r).norm();
            }
            return new Curve(pos, tan, right, up, total);
        }
    }

    private record Voxel(int lx, int ly, int lz, BaseBlock block) {}

    private void registerSweep(CommandDispatcher<CommandSourceStack> dispatcher) {
        for (String name : List.of("brush", "br", "/brush", "/br")) {
            dispatcher.register(Commands.literal(name)
                    .then(Commands.literal("sweep")
                            .executes(ctx -> sweep(ctx.getSource(), ""))
                            .then(Commands.argument("args", StringArgumentType.greedyString())
                                    .executes(ctx -> sweep(ctx.getSource(),
                                            StringArgumentType.getString(ctx, "args"))))));
        }
        dispatcher.register(Commands.literal("sweep")
                .executes(ctx -> sweepFinish(ctx.getSource()))
                .then(Commands.literal("clear").executes(ctx -> sweepClear(ctx.getSource()))));
    }

    private int sweep(CommandSourceStack src, String rawArgs) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        Player actor = FabricAdapter.get().fromNativePlayer(sp);
        World world = FabricAdapter.get().fromNativeWorld(src.getLevel());

        if (!actor.hasPermission("worldedit.brush.sphere")) {
            return err(sp, "Sweep", "Você não tem permissão para usar brushes do WorldEdit.");
        }

        String[] t = rawArgs.trim().isEmpty() ? new String[0] : rawArgs.trim().split("\\s+");
        int copies = -1;
        boolean carve = false;
        String maskInput = null;
        int i = 0;
        if (t.length > 0 && t[0].matches("-?\\d+")) {
            copies = Integer.parseInt(t[0]);
            i = 1;
            if (copies != -1 && (copies < 1 || copies > 2000)) {
                return err(sp, "Sweep", "O número de cópias deve ser -1 (contínuo) ou de 1 a 2000.");
            }
        }
        for (; i < t.length; i++) {
            switch (t[i]) {
                case "-c" -> carve = true;
                case "-m" -> {
                    if (i + 1 >= t.length) {
                        return err(sp, "Sweep", "Faltou a máscara depois de -m.");
                    }
                    maskInput = t[++i];
                }
                default -> {
                    return err(sp, "Sweep", "Opção desconhecida: " + t[i] + " (use -c ou -m)");
                }
            }
        }

        LocalSession session = WorldEdit.getInstance().getSessionManager().get(actor);
        ClipboardHolder holder;
        try {
            holder = session.getClipboard();
        } catch (EmptyClipboardException e) {
            return err(sp, "Sweep", "Seu clipboard está vazio. Faça //copy do perfil primeiro.");
        }

        Mask mask = null;
        try {
            if (maskInput != null) {
                mask = parseMask(maskInput, actor, world, session);
            }
        } catch (InputParseException e) {
            return err(sp, "Sweep", "Máscara inválida: " + e.getMessage());
        }

        // Perfil em coordenadas locais: lx = lado, ly = altura, lz = "para frente"
        Clipboard clip = holder.getClipboard();
        Region reg = clip.getRegion();
        BlockVector3 origin = clip.getOrigin();
        Transform tr = holder.getTransform();
        int q0 = rotateCardinal(FACING.getOrDefault(holder, 0), tr);
        double[] f = cardinalVector(q0);
        int fx = (int) Math.round(f[0]);
        int fz = (int) Math.round(f[1]);
        int rx = fz;
        int rz = -fx;

        List<Voxel> voxels = new ArrayList<>();
        for (BlockVector3 p : reg) {
            BaseBlock b = clip.getFullBlock(p);
            boolean air = b.getBlockType().getMaterial().isAir();
            if (air && !carve) continue;
            Vector3 d = tr.apply(Vector3.at(p.x() - origin.x(), p.y() - origin.y(), p.z() - origin.z()));
            int dx = (int) Math.round(d.x());
            int dy = (int) Math.round(d.y());
            int dz = (int) Math.round(d.z());
            voxels.add(new Voxel(dx * rx + dz * rz, dy, dx * fx + dz * fz,
                    BlockTransformExtent.transform(b, tr)));
            if (voxels.size() > SWEEP_MAX_VOXELS) {
                return err(sp, "Sweep", "O perfil é grande demais (máximo " + SWEEP_MAX_VOXELS + " blocos).");
            }
        }
        if (voxels.isEmpty()) {
            return err(sp, "Sweep", "O perfil está vazio (só ar). Use -c para incluir o ar.");
        }

        SweepBrush brush = new SweepBrush(src.getServer(), sp.getUUID(), sp.getMainHandItem().getItem(),
                copies, voxels, q0);
        int ok = bindBrush(sp, actor, session, brush, mask, "Sweep",
                "Brush sweep ligado ao item na sua mão: " + voxels.size() + " blocos de perfil, "
                        + (copies == -1 ? "contínuo" : copies + " cópias"));
        if (ok == 1) {
            SWEEP_ACTIVE.put(sp.getUUID(), brush);
            msg(sp, "Sweep", "Clique com o botão direito para marcar pontos. Clique de novo no último ponto (ou use /sweep) para finalizar.");
        }
        return ok;
    }

    private int sweepFinish(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        SweepBrush brush = SWEEP_ACTIVE.get(sp.getUUID());
        if (brush == null) {
            return err(sp, "Sweep", "Nenhum brush sweep ativo. Use //brush sweep primeiro.");
        }
        Player actor = FabricAdapter.get().fromNativePlayer(sp);
        LocalSession session = WorldEdit.getInstance().getSessionManager().get(actor);
        try (EditSession es = session.createEditSession(actor)) {
            try {
                brush.finish(es, sp);
            } finally {
                session.remember(es);
            }
        } catch (MaxChangedBlocksException e) {
            return err(sp, "Sweep", "Atingiu o limite de blocos do WorldEdit.");
        }
        return 1;
    }

    private int sweepClear(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        SweepBrush brush = SWEEP_ACTIVE.get(sp.getUUID());
        if (brush == null) {
            return err(sp, "Sweep", "Nenhum brush sweep ativo.");
        }
        brush.clear();
        msg(sp, "Sweep", "Pontos apagados.");
        return 1;
    }

    /** Desenha, a cada meio segundo, os pontos marcados e a curva prevista. */
    private void tickSweep(MinecraftServer server) {
        if (SWEEP_ACTIVE.isEmpty()) return;
        if (++sweepTicks % 8 != 0) return;
        for (Iterator<Map.Entry<UUID, SweepBrush>> it = SWEEP_ACTIVE.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<UUID, SweepBrush> e = it.next();
            SweepBrush b = e.getValue();
            ServerPlayer sp = server.getPlayerList().getPlayer(e.getKey());
            if (sp == null) {
                it.remove();
                continue;
            }
            if (sp.getMainHandItem().getItem() != b.boundItem) continue;
            if (!b.stillBound(sp)) {
                it.remove();
                continue;
            }
            if (sp.level() instanceof ServerLevel level) {
                b.drawPreview(level, sp);
            }
        }
    }

    private static final class SweepBrush implements Brush {
        private final MinecraftServer server;
        private final UUID playerId;
        final Item boundItem;
        private final int copies;
        private final List<Voxel> voxels;
        private final int facing0;
        private final List<BlockVector3> clicked = new ArrayList<>();
        private BlockVector3 lastBlock;
        private long lastClick;
        private volatile List<V3> dots = List.of();

        SweepBrush(MinecraftServer server, UUID playerId, Item boundItem, int copies,
                   List<Voxel> voxels, int facing0) {
            this.server = server;
            this.playerId = playerId;
            this.boundItem = boundItem;
            this.copies = copies;
            this.voxels = voxels;
            this.facing0 = facing0;
        }

        @Override
        public void build(EditSession es, BlockVector3 position, Pattern pattern, double size)
                throws MaxChangedBlocksException {
            ServerPlayer sp = server.getPlayerList().getPlayer(playerId);
            if (sp == null) return;

            // Segurar o botão repete o clique sozinho; ignoramos cliques muito próximos
            long now = System.currentTimeMillis();
            boolean quick = now - lastClick < SWEEP_DEBOUNCE_MS;
            lastClick = now;
            if (quick) return;

            if (lastBlock != null && lastBlock.equals(position)) {
                finish(es, sp);
                return;
            }
            clicked.add(position);
            lastBlock = position;
            refreshPreview();
            msg(sp, "Sweep", "Ponto " + clicked.size()
                    + " marcado. Clique de novo no mesmo ponto (ou use /sweep) para finalizar.");
        }

        void clear() {
            clicked.clear();
            lastBlock = null;
            refreshPreview();
        }

        private List<V3> points() {
            List<V3> out = new ArrayList<>();
            for (BlockVector3 b : clicked) {
                // o pivô do perfil fica no bloco logo acima do que foi clicado
                out.add(new V3(b.x() + 0.5, b.y() + 1.5, b.z() + 0.5));
            }
            return out;
        }

        private void refreshPreview() {
            List<V3> pts = points();
            Curve c = pts.size() < 2 ? null : Curve.build(pts);
            if (c == null) {
                dots = List.of();
                return;
            }
            int every = Math.max(1, (int) Math.round(1.0 / SWEEP_STEP));
            List<V3> out = new ArrayList<>();
            for (int i = 0; i < c.pos.length; i += every) {
                out.add(c.pos[i]);
            }
            dots = out;
        }

        boolean stillBound(ServerPlayer sp) {
            Player p = FabricAdapter.get().fromNativePlayer(sp);
            LocalSession s = WorldEdit.getInstance().getSessionManager().get(p);
            Tool t = s.getTool(p.getItemInHand(HandSide.MAIN_HAND).getType());
            return t instanceof BrushTool bt && bt.getBrush() == this;
        }

        void drawPreview(ServerLevel level, ServerPlayer sp) {
            double maxD2 = 40.0 * 40.0;
            for (V3 c : points()) {
                if (dist2(sp, c) <= maxD2) {
                    level.sendParticles(ParticleTypes.HAPPY_VILLAGER, c.x(), c.y(), c.z(),
                            4, 0.2, 0.2, 0.2, 0.0);
                }
            }
            int budget = 220;
            for (V3 d : dots) {
                if (budget-- <= 0) break;
                if (dist2(sp, d) <= maxD2) {
                    level.sendParticles(ParticleTypes.END_ROD, d.x(), d.y(), d.z(), 1, 0.0, 0.0, 0.0, 0.0);
                }
            }
        }

        private static double dist2(ServerPlayer sp, V3 c) {
            double dx = sp.getX() - c.x();
            double dy = sp.getY() - c.y();
            double dz = sp.getZ() - c.z();
            return dx * dx + dy * dy + dz * dz;
        }

        private AffineTransform[] rotations() {
            AffineTransform[] r = new AffineTransform[4];
            double[] f0 = cardinalVector(facing0);
            for (int q = 0; q < 4; q++) {
                double[] target = cardinalVector(q);
                for (int deg = 0; deg < 360; deg += 90) {
                    AffineTransform t = new AffineTransform().rotateY(deg);
                    Vector3 v = t.apply(Vector3.at(f0[0], 0, f0[1]));
                    if (Math.abs(v.x() - target[0]) < 0.01 && Math.abs(v.z() - target[1]) < 0.01) {
                        r[q] = t;
                        break;
                    }
                }
                if (r[q] == null) {
                    r[q] = new AffineTransform();
                }
            }
            return r;
        }

        void finish(EditSession es, ServerPlayer sp) throws MaxChangedBlocksException {
            if (clicked.size() < 2) {
                err(sp, "Sweep", "Marque pelo menos 2 pontos antes de finalizar.");
                return;
            }
            Curve curve = Curve.build(points());
            if (curve == null) {
                err(sp, "Sweep", "Os pontos estão todos no mesmo lugar.");
                return;
            }
            if (curve.length > SWEEP_MAX_LENGTH) {
                err(sp, "Sweep", "Caminho comprido demais (máximo " + (int) SWEEP_MAX_LENGTH + " blocos).");
                return;
            }

            int n = curve.pos.length;
            boolean continuous = copies < 1;
            int[] picks;
            if (continuous) {
                picks = new int[n];
                for (int i = 0; i < n; i++) picks[i] = i;
            } else {
                picks = new int[copies];
                for (int k = 0; k < copies; k++) {
                    picks[k] = copies == 1 ? 0 : (int) Math.round(k * (n - 1.0) / (copies - 1));
                }
            }
            int subs = continuous ? 4 : 8;
            if ((long) picks.length * voxels.size() * subs > SWEEP_MAX_WORK) {
                err(sp, "Sweep", "Trabalho demais: reduza o perfil ou o caminho.");
                return;
            }

            AffineTransform[] rot = rotations();
            BaseBlock[][] cache = new BaseBlock[voxels.size()][4];
            Map<BlockVector3, BaseBlock> ops = new LinkedHashMap<>();
            double[] offs = {-0.25, 0.25};
            double[] zs = continuous ? new double[]{0.0} : offs;
            int q = facing0;

            for (int j : picks) {
                V3 t = curve.tan[j];
                V3 r = curve.right[j];
                V3 u = curve.up[j];
                V3 p = curve.pos[j];
                if (t.x() * t.x() + t.z() * t.z() > 0.09) {
                    q = cardinalFromVector(t.x(), t.z());
                }
                for (int vi = 0; vi < voxels.size(); vi++) {
                    Voxel v = voxels.get(vi);
                    BaseBlock b = cache[vi][q];
                    if (b == null) {
                        b = BlockTransformExtent.transform(v.block(), rot[q]);
                        cache[vi][q] = b;
                    }
                    for (double sx : offs) {
                        for (double sy : offs) {
                            for (double sz : zs) {
                                double lx = v.lx() + sx;
                                double ly = v.ly() + sy;
                                double lz = v.lz() + sz;
                                double cx = p.x() + r.x() * lx + u.x() * ly + t.x() * lz;
                                double cy = p.y() + r.y() * lx + u.y() * ly + t.y() * lz;
                                double cz = p.z() + r.z() * lx + u.z() * ly + t.z() * lz;
                                ops.put(BlockVector3.at((int) Math.floor(cx), (int) Math.floor(cy),
                                        (int) Math.floor(cz)), b);
                            }
                        }
                    }
                }
                if (ops.size() > SWEEP_MAX_BLOCKS) {
                    err(sp, "Sweep", "Blocos demais. Reduza o perfil ou o caminho. Nada foi alterado.");
                    return;
                }
            }

            for (Map.Entry<BlockVector3, BaseBlock> e : ops.entrySet()) {
                es.setBlock(e.getKey(), e.getValue());
            }
            msg(sp, "Sweep", "Sweep concluído: " + ops.size() + " blocos. Use //undo para desfazer.");
            clear();
        }
    }

    // =====================================================================
    //  6) //brush fold (dobras de montanha)
    // =====================================================================

    private static final int FOLD_MAX_RADIUS = 64;
    private static final int FOLD_SCAN_UP = 40;
    private static final int FOLD_SCAN_DOWN = 100;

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

    /** Altura de uma coluna do chão: o primeiro bloco de chão de cima para baixo, ou MIN_VALUE. */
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

            if (ops.isEmpty()) {
                msg(sp, "Fold", "Nada para alterar aqui. Clique no topo da montanha.");
                return;
            }
            applyOps(es, ops);
            msg(sp, "Fold", ops.size() + " blocos alterados.");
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
    //  Mensagens
    // =====================================================================

    private static void msg(ServerPlayer p, String tag, String text) {
        p.sendSystemMessage(Component.literal("[" + tag + "] ").withStyle(ChatFormatting.GREEN)
                .append(Component.literal(text)));
    }

    private static int err(ServerPlayer p, String tag, String text) {
        p.sendSystemMessage(Component.literal("[" + tag + "] ").withStyle(ChatFormatting.GREEN)
                .append(Component.literal(text).withStyle(ChatFormatting.RED)));
        return 0;
    }

    // ===================== #perlin =====================

    /** Padrão do WorldEdit que escolhe o sub-padrão pelo ruído Perlin na posição. */
    private static final class PerlinPattern implements Pattern {

        private final PerlinNoise3D noise;
        private final double scale;
        private final WeightedSelector<Pattern> selector;

        public PerlinPattern(double scale, long seed, List<WeightedSelector.Entry<Pattern>> entries) {
            if (!(scale > 0) || Double.isInfinite(scale)) {
                throw new IllegalArgumentException("A escala precisa ser maior que zero");
            }
            this.scale = scale;
            this.noise = new PerlinNoise3D(seed);
            this.selector = new WeightedSelector<>(entries);
        }

        /** Chamar uma única vez no onInitialize do mod. */
        public static void register() {
            WorldEdit we = WorldEdit.getInstance();
            PerlinPatternParser parser = new PerlinPatternParser(we);
            // Precisa vir antes do leitor de listas do WorldEdit, que corta o texto nas vírgulas.
            // register() só adiciona no fim, então inserimos no começo da lista por reflexão.
            try {
                Field campo = com.sk89q.worldedit.internal.registry.AbstractFactory.class.getDeclaredField("parsers");
                campo.setAccessible(true);
                @SuppressWarnings("unchecked")
                List<InputParser<Pattern>> parsers = (List<InputParser<Pattern>>) campo.get(we.getPatternFactory());
                parsers.add(0, parser);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Não foi possível registrar o #perlin", e);
            }
        }

        @Override
        public BaseBlock applyBlock(BlockVector3 p) {
            double t = noise.uniform(p.x() / scale, p.y() / scale, p.z() / scale);
            return selector.select(t).applyBlock(p);
        }

        /**
         * Sintaxe: #perlin[escala][lista] ou #perlin[escala][lista][seed]
         * Escala vazia ou omitida = 10. Sub-mistura aleatória: 30%[50%stone,50%cobblestone]
         */
        private static final class PerlinPatternParser extends InputParser<Pattern> {

            private static final String PREFIXO = "#perlin";
            private static final double ESCALA_PADRAO = 10.0;
            private static final long SEED_PADRAO = 0L;

            private PerlinPatternParser(WorldEdit worldEdit) {
                super(worldEdit);
            }

            @Override
            public Stream<String> getSuggestions(String input, ParserContext context) {
                return PREFIXO.startsWith(input) && !input.isEmpty() ? Stream.of(PREFIXO + "[10][") : Stream.empty();
            }

            @Override
            public Pattern parseFromInput(String input, ParserContext context) throws InputParseException {
                if (!input.startsWith(PREFIXO + "[")) return null;

                List<String> args = argumentos(input.substring(PREFIXO.length()));
                if (args.size() > 3) throw erro("Use #perlin[escala][blocos] ou #perlin[escala][blocos][seed]");

                double scale = ESCALA_PADRAO;
                long seed = SEED_PADRAO;
                String lista = args.get(args.size() == 1 ? 0 : 1);
                try {
                    if (args.size() > 1 && !args.get(0).isEmpty()) scale = Double.parseDouble(args.get(0));
                    if (args.size() == 3) seed = Long.parseLong(args.get(2));
                    return new PerlinPattern(scale, seed, entradas(lista, context));
                } catch (IllegalArgumentException e) { // inclui NumberFormatException
                    throw erro(e.getMessage());
                }
            }

            private List<WeightedSelector.Entry<Pattern>> entradas(String lista, ParserContext context)
                    throws InputParseException {
                List<WeightedSelector.Entry<Pattern>> result = new ArrayList<>();
                for (String token : separarPorVirgula(lista)) {
                    double peso = 1;
                    if (token.matches("[0-9]+(\\.[0-9]*)?%.*")) {
                        int i = token.indexOf('%');
                        peso = Double.parseDouble(token.substring(0, i));
                        token = token.substring(i + 1);
                    }
                    if (token.isEmpty()) throw erro("Falta um bloco na lista: " + lista);
                    result.add(new WeightedSelector.Entry<>(subPadrao(token, context), peso));
                }
                return result;
            }

            /** Separa por vírgula, ignorando as que estão dentro de [] ou {}. */
            private static List<String> separarPorVirgula(String s) {
                List<String> partes = new ArrayList<>();
                int nivel = 0, inicio = 0;
                for (int i = 0; i < s.length(); i++) {
                    char c = s.charAt(i);
                    if (c == '[' || c == '{') nivel++;
                    else if (c == ']' || c == '}') nivel--;
                    else if (c == ',' && nivel == 0) {
                        partes.add(s.substring(inicio, i));
                        inicio = i + 1;
                    }
                }
                partes.add(s.substring(inicio));
                return partes;
            }

            private Pattern subPadrao(String token, ParserContext context) throws InputParseException {
                if (token.startsWith("[") && token.endsWith("]")) {
                    RandomPattern mistura = new RandomPattern();
                    for (var e : entradas(token.substring(1, token.length() - 1), context)) {
                        mistura.add(e.value(), e.weight());
                    }
                    return mistura;
                }
                return worldEdit.getPatternFactory().parseFromInput(token, context);
            }

            /** Separa "[a][b][c]" respeitando colchetes internos. */
            private static List<String> argumentos(String s) throws InputParseException {
                List<String> args = new ArrayList<>();
                int nivel = 0, inicio = 0;
                for (int i = 0; i < s.length(); i++) {
                    char c = s.charAt(i);
                    if (nivel == 0 && c != '[') throw erro("Era esperado '[' em: " + s);
                    if (c == '[') {
                        if (nivel++ == 0) inicio = i + 1;
                    } else if (c == ']') {
                        if (--nivel == 0) args.add(s.substring(inicio, i));
                    }
                }
                if (nivel != 0 || args.isEmpty()) throw erro("Colchetes não fechados em: " + s);
                return args;
            }

            private static InputParseException erro(String mensagem) {
                return new InputParseException(TextComponent.of(mensagem));
            }
        }

        /** Converte pesos em intervalos acumulados dentro de [0, 1]. */
        private static final class WeightedSelector<T> {

            public record Entry<T>(T value, double weight) {}

            private final List<T> values = new ArrayList<>();
            private final double[] limites;

            public WeightedSelector(List<Entry<T>> entries) {
                double total = 0;
                for (Entry<T> e : entries) {
                    if (!(e.weight() >= 0) || Double.isInfinite(e.weight())) {
                        throw new IllegalArgumentException("Peso inválido: " + e.weight());
                    }
                    total += e.weight();
                }
                if (!(total > 0) || Double.isInfinite(total)) {
                    throw new IllegalArgumentException("A soma dos pesos precisa ser maior que zero");
                }
                List<Double> acumulados = new ArrayList<>();
                double soma = 0;
                for (Entry<T> e : entries) {
                    if (e.weight() == 0) continue;
                    soma += e.weight();
                    values.add(e.value());
                    acumulados.add(soma / total);
                }
                limites = acumulados.stream().mapToDouble(Double::doubleValue).toArray();
                limites[limites.length - 1] = 1.0; // protege contra erro de arredondamento
            }

            /** @param t valor em [0, 1] */
            public T select(double t) {
                int baixo = 0, alto = limites.length - 1;
                while (baixo < alto) {
                    int meio = (baixo + alto) >>> 1;
                    if (t < limites[meio]) alto = meio;
                    else baixo = meio + 1;
                }
                return values.get(baixo);
            }
        }

        /** Perlin 3D ("improved noise", Ken Perlin 2002). Imutável e thread-safe. */
        private static final class PerlinNoise3D {

            private static final int QUANTIS = 1024;
            private static final double[] TABELA = criarTabela();

            private final int[] perm = new int[512];
            // Deslocamento vindo da seed; evita que coordenadas inteiras caiam nos nós (onde o ruído é sempre 0)
            private final double offX, offY, offZ;

            public PerlinNoise3D(long seed) {
                Random r = new Random(seed); // usado só para montar a permutação
                for (int i = 0; i < 256; i++) perm[i] = i;
                for (int i = 255; i > 0; i--) {
                    int j = r.nextInt(i + 1);
                    int t = perm[i];
                    perm[i] = perm[j];
                    perm[j] = t;
                }
                System.arraycopy(perm, 0, perm, 256, 256);
                offX = r.nextDouble() * 256;
                offY = r.nextDouble() * 256;
                offZ = r.nextDouble() * 256;
            }

            /** Ruído bruto linearizado para [0, 1]. Os valores se concentram perto de 0.5. */
            public double normalized(double x, double y, double z) {
                double v = (noise(x + offX, y + offY, z + offZ) + 1.0) * 0.5;
                return Math.max(0.0, Math.min(1.0, v));
            }

            /**
             * Mesmo ruído, redistribuído para ficar aproximadamente uniforme em [0, 1].
             * A função é crescente, então as manchas continuam contínuas e os pesos viram porcentagens reais.
             */
            public double uniform(double x, double y, double z) {
                double v = normalized(x, y, z);
                int i = Arrays.binarySearch(TABELA, v);
                if (i >= 0) return (double) i / QUANTIS;
                int alto = -i - 1;
                if (alto == 0) return 0.0;
                if (alto > QUANTIS) return 1.0;
                double a = TABELA[alto - 1], b = TABELA[alto];
                return (alto - 1 + (v - a) / (b - a)) / QUANTIS;
            }

            private double noise(double x, double y, double z) {
                int fx = floor(x), fy = floor(y), fz = floor(z);
                int X = fx & 255, Y = fy & 255, Z = fz & 255;
                x -= fx;
                y -= fy;
                z -= fz;
                double u = fade(x), v = fade(y), w = fade(z);

                int a = perm[X] + Y, aa = perm[a] + Z, ab = perm[a + 1] + Z;
                int b = perm[X + 1] + Y, ba = perm[b] + Z, bb = perm[b + 1] + Z;

                return lerp(w,
                        lerp(v,
                                lerp(u, grad(perm[aa], x, y, z), grad(perm[ba], x - 1, y, z)),
                                lerp(u, grad(perm[ab], x, y - 1, z), grad(perm[bb], x - 1, y - 1, z))),
                        lerp(v,
                                lerp(u, grad(perm[aa + 1], x, y, z - 1), grad(perm[ba + 1], x - 1, y, z - 1)),
                                lerp(u, grad(perm[ab + 1], x, y - 1, z - 1), grad(perm[bb + 1], x - 1, y - 1, z - 1))));
            }

            /** Amostra o ruído uma vez para descobrir sua distribuição (quantis). */
            private static double[] criarTabela() {
                PerlinNoise3D n = new PerlinNoise3D(0L, true);
                Random r = new Random(1234L);
                double[] amostras = new double[200_000];
                for (int i = 0; i < amostras.length; i++) {
                    amostras[i] = n.normalized(r.nextDouble() * 256, r.nextDouble() * 256, r.nextDouble() * 256);
                }
                Arrays.sort(amostras);
                double[] t = new double[QUANTIS + 1];
                for (int i = 0; i <= QUANTIS; i++) {
                    t[i] = amostras[(int) ((long) i * (amostras.length - 1) / QUANTIS)];
                }
                return t;
            }

            // Construtor usado só na criação da tabela (TABELA ainda não existe aqui)
            private PerlinNoise3D(long seed, boolean interno) {
                this(seed);
            }

            private static int floor(double v) {
                int i = (int) v;
                return v < i ? i - 1 : i;
            }

            private static double fade(double t) {
                return t * t * t * (t * (t * 6 - 15) + 10);
            }

            private static double lerp(double t, double a, double b) {
                return a + t * (b - a);
            }

            private static double grad(int hash, double x, double y, double z) {
                int h = hash & 15;
                double u = h < 8 ? x : y;
                double v = h < 4 ? y : (h == 12 || h == 14 ? x : z);
                return ((h & 1) == 0 ? u : -u) + ((h & 2) == 0 ? v : -v);
            }
        }
    }
}
