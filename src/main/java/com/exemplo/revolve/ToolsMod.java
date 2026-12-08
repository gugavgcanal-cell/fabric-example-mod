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

/**
 * Ferramentas inspiradas no Arceon, integradas ao WorldEdit:
 *
 *  1) /terragen  - terreno natural de um bloco só (7 tipos de ruído), só preenche ar,
 *                  respeita //gmask e o //undo do WorldEdit.
 *  2) //brush spike - espinho apontado para o jogador, com -m (máscara) e -n (curvas).
 *  3) //paste -ra e //brush clipboard -ra - colam com rotação aleatória.
 *  4) //brush cliff (montanha embaixo de um objeto) e //brush pad (terraplanagem).
 */
public class ToolsMod implements ModInitializer {

    private static final Logger LOGGER = LogUtils.getLogger();

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            registerTerragen(dispatcher);
            registerSpike(dispatcher);
            registerRandomAngleLiterals(dispatcher);
            registerTerrainBrushes(dispatcher);
        });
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
            List<String> rest = new ArrayList<>();
            for (int i = 0; i < tok.length; i++) {
                if (i > 0 && tok[i].equals("-ra")) {
                    hasRa = true;
                } else {
                    rest.add(tok[i]);
                }
            }
            boolean isClipboardBrush = tok.length > 1
                    && (tok[1].equals("clipboard") || tok[1].equals("copy"));

            // Sem -ra (ou brush que não é clipboard): comportamento normal do WorldEdit
            if (!hasRa || (brush && !isClipboardBrush)) {
                return forward(ctx);
            }
            if (!(ctx.getSource().getEntity() instanceof ServerPlayer sp)) {
                return forward(ctx);
            }

            Player actor = FabricAdapter.get().fromNativePlayer(sp);
            LocalSession session = WorldEdit.getInstance().getSessionManager().get(actor);
            String cleaned = "/" + String.join(" ", rest);

            return brush
                    ? runBrush(sp, actor, session, cleaned)
                    : runPaste(sp, actor, session, cleaned);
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
            Transform original = holder.getTransform();
            holder.setTransform(original.combine(new AffineTransform().rotateY(angle)));
            try {
                // Executa o //paste normal do WorldEdit (todas as outras opções funcionam)
                WorldEdit.getInstance().getEventBus().post(new CommandEvent(actor, cleaned));
            } finally {
                holder.setTransform(original);
            }
            msg(sp, "Paste", "Colado com rotação aleatória de " + Math.round(angle) + "°.");
            return 1;
        }

        private int runBrush(ServerPlayer sp, Player actor, LocalSession session, String cleaned) {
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
                Field f = ClipboardBrush.class.getDeclaredField("holder");
                f.setAccessible(true);
                ClipboardHolder holder = (ClipboardHolder) f.get(clipboardBrush);
                tool.setBrush(new RandomAngleClipboardBrush(clipboardBrush, holder),
                        "worldedit.brush.clipboard");
                msg(sp, "Paste", "Clipboard brush com rotação aleatória a cada clique.");
                return 1;
            } catch (ReflectiveOperationException | ClassCastException e) {
                LOGGER.error("[Revolve] Não foi possível ativar -ra no clipboard brush", e);
                err(sp, "Paste", "Não foi possível ativar o -ra neste brush (veja o log).");
                return 0;
            }
        }
    }

    private static final class RandomAngleClipboardBrush implements Brush {
        private final ClipboardBrush delegate;
        private final ClipboardHolder holder;

        RandomAngleClipboardBrush(ClipboardBrush delegate, ClipboardHolder holder) {
            this.delegate = delegate;
            this.holder = holder;
        }

        @Override
        public void build(EditSession es, BlockVector3 position, Pattern pattern, double size)
                throws MaxChangedBlocksException {
            Transform base = holder.getTransform();
            double angle = ThreadLocalRandom.current().nextDouble() * 360.0;
            holder.setTransform(base.combine(new AffineTransform().rotateY(angle)));
            try {
                delegate.build(es, position, pattern, size);
            } finally {
                holder.setTransform(base);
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
}
