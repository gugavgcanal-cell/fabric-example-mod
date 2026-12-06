package com.exemplo.revolve;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.LocalSession;
import com.sk89q.worldedit.MaxChangedBlocksException;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.WorldEditException;
import com.sk89q.worldedit.command.tool.BrushTool;
import com.sk89q.worldedit.command.tool.brush.Brush;
import com.sk89q.worldedit.entity.Player;
import com.sk89q.worldedit.extension.input.InputParseException;
import com.sk89q.worldedit.extension.input.ParserContext;
import com.sk89q.worldedit.fabric.FabricAdapter;
import com.sk89q.worldedit.function.mask.Mask;
import com.sk89q.worldedit.function.pattern.Pattern;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.util.HandSide;
import com.sk89q.worldedit.world.World;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * Brush "spike" para o WorldEdit: cria um espinho (cone) que aponta na direção
 * do jogador.
 *
 * Uso: //brush spike <bloco> <altura> <grossura-início> <grossura-fim> [-m máscara] [-n [intensidade]]
 *
 * - bloco: qualquer padrão do WorldEdit (stone, minecraft:dirt, 50%stone,50%andesite...)
 * - -m: máscara do WorldEdit (só altera blocos que combinam com ela)
 * - -n: adiciona ruído (espinho irregular e torto). Intensidade de 0 a 1, padrão 0.5
 *
 * O brush é um BrushTool normal do WorldEdit, então //mask, //gmask, //range,
 * //tool none e //undo funcionam com ele.
 */
public class SpikeMod implements ModInitializer {

    private static final double MAX_HEIGHT = 300;
    private static final double MAX_WIDTH = 100;
    private static final long MAX_VOLUME = 3_000_000L;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            // Acrescenta "spike" ao //brush do WorldEdit. O Brigadier junta os dois
            // comandos, então a ordem de registro não importa.
            for (String name : List.of("brush", "br", "/brush", "/br")) {
                dispatcher.register(Commands.literal(name)
                        .then(Commands.literal("spike")
                                .executes(ctx -> usage(ctx.getSource()))
                                .then(Commands.argument("args", StringArgumentType.greedyString())
                                        .executes(ctx -> spike(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "args"))))));
            }
        });
    }

    private int usage(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        msg(sp, "Uso: //brush spike <bloco> <altura> <grossura-início> <grossura-fim> [-m máscara] [-n [intensidade]]");
        msg(sp, "Exemplo: //brush spike stone 20 5 0");
        msg(sp, "Exemplo com ruído e máscara: //brush spike deepslate 25 6 1 -n 0.6 -m !air");
        msg(sp, "O espinho nasce no bloco que você mira e aponta na sua direção.");
        return 1;
    }

    private int spike(CommandSourceStack src, String rawArgs) throws CommandSyntaxException {
        ServerPlayer sp = src.getPlayerOrException();
        Player actor = FabricAdapter.get().fromNativePlayer(sp);
        World world = FabricAdapter.get().fromNativeWorld(src.getLevel());

        if (!actor.hasPermission("worldedit.brush.sphere")) {
            return err(sp, "Você não tem permissão para usar brushes do WorldEdit.");
        }

        String[] t = rawArgs.trim().split("\\s+");
        if (t.length < 4) {
            return usage(src);
        }

        double height, baseWidth, tipWidth;
        try {
            height = Double.parseDouble(t[1]);
            baseWidth = Double.parseDouble(t[2]);
            tipWidth = Double.parseDouble(t[3]);
        } catch (NumberFormatException e) {
            return err(sp, "Altura e grossuras precisam ser números. Exemplo: //brush spike stone 20 5 0");
        }
        if (height < 1 || height > MAX_HEIGHT) {
            return err(sp, "A altura deve estar entre 1 e " + (int) MAX_HEIGHT + ".");
        }
        if (baseWidth < 0 || tipWidth < 0 || baseWidth > MAX_WIDTH || tipWidth > MAX_WIDTH) {
            return err(sp, "As grossuras devem estar entre 0 e " + (int) MAX_WIDTH + ".");
        }

        // Flags: -m <máscara> e -n [intensidade]
        String maskInput = null;
        double noise = 0;
        for (int i = 4; i < t.length; i++) {
            switch (t[i]) {
                case "-m" -> {
                    if (i + 1 >= t.length) {
                        return err(sp, "Faltou a máscara depois de -m.");
                    }
                    maskInput = t[++i];
                }
                case "-n" -> {
                    noise = 0.5;
                    if (i + 1 < t.length && isNumber(t[i + 1])) {
                        noise = Math.max(0, Math.min(1, Double.parseDouble(t[++i])));
                    }
                }
                default -> {
                    return err(sp, "Opção desconhecida: " + t[i] + " (use -m ou -n)");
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
            return err(sp, "Bloco ou máscara inválido: " + e.getMessage());
        }

        SpikeBrush brush = new SpikeBrush(src.getServer(), sp.getUUID(),
                height, baseWidth / 2.0, tipWidth / 2.0, noise);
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
            return err(sp, "Não foi possível ligar o brush a este item: " + e.getMessage());
        }

        msg(sp, "Brush spike ligado ao item na sua mão: altura " + trim(height) + ", base "
                + trim(baseWidth) + ", ponta " + trim(tipWidth)
                + (noise > 0 ? ", ruído " + trim(noise) : "")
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
        return v == Math.rint(v) ? String.valueOf((long) v) : String.format("%.2f", v);
    }

    // ---------- O brush ----------

    private static final class SpikeBrush implements Brush {
        private final MinecraftServer server;
        private final UUID playerId;
        private final double height;
        private final double baseRadius;
        private final double tipRadius;
        private final double noise;

        SpikeBrush(MinecraftServer server, UUID playerId, double height,
                   double baseRadius, double tipRadius, double noise) {
            this.server = server;
            this.playerId = playerId;
            this.height = height;
            this.baseRadius = baseRadius;
            this.tipRadius = tipRadius;
            this.noise = noise;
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

            double tipX = px + dx * height;
            double tipY = py + dy * height;
            double tipZ = pz + dz * height;

            double maxR = Math.max(baseRadius, tipRadius);
            double pad = maxR * (1 + noise) + 2 + noise * height * 0.1;
            int minX = (int) Math.floor(Math.min(px, tipX) - pad);
            int maxX = (int) Math.ceil(Math.max(px, tipX) + pad);
            int minY = (int) Math.floor(Math.min(py, tipY) - pad);
            int maxY = (int) Math.ceil(Math.max(py, tipY) + pad);
            int minZ = (int) Math.floor(Math.min(pz, tipZ) - pad);
            int maxZ = (int) Math.ceil(Math.max(pz, tipZ) + pad);

            long volume = (long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1);
            if (volume > MAX_VOLUME) {
                sp.sendSystemMessage(Component.literal("[Spike] ").withStyle(ChatFormatting.GREEN)
                        .append(Component.literal("Espinho grande demais. Reduza altura ou grossura.")
                                .withStyle(ChatFormatting.RED)));
                return;
            }

            long seed = new Random().nextLong();
            double bend = noise * height * 0.08;

            for (int x = minX; x <= maxX; x++) {
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        double qx = x + 0.5;
                        double qy = y + 0.5;
                        double qz = z + 0.5;

                        if (noise > 0) {
                            // entorta o espinho com ruído de baixa frequência
                            qx += noise3(seed + 11, qx * 0.12, qy * 0.12, qz * 0.12) * bend;
                            qy += noise3(seed + 23, qx * 0.12, qy * 0.12, qz * 0.12) * bend;
                            qz += noise3(seed + 37, qx * 0.12, qy * 0.12, qz * 0.12) * bend;
                        }

                        double vx = qx - px;
                        double vy = qy - py;
                        double vz = qz - pz;
                        double s = vx * dx + vy * dy + vz * dz;
                        if (s < -0.5 || s > height + 0.5) continue;

                        double t = Math.max(0, Math.min(1, s / height));
                        double r = baseRadius + (tipRadius - baseRadius) * t;

                        if (noise > 0) {
                            // deixa a superfície áspera e irregular
                            double n = noise3(seed, qx * 0.45, qy * 0.45, qz * 0.45);
                            r = Math.max(0, r * (1 + noise * n) + 0.6 * noise * n);
                        }

                        double ax = vx - dx * s;
                        double ay = vy - dy * s;
                        double az = vz - dz * s;
                        double dist = Math.sqrt(ax * ax + ay * ay + az * az);
                        if (dist <= r + 0.3) {
                            BlockVector3 p = BlockVector3.at(x, y, z);
                            es.setBlock(p, pattern.applyBlock(p));
                        }
                    }
                }
            }
        }

        // ----- Ruído de valor 3D, resultado entre -1 e 1 -----

        private static double hash01(long seed, int x, int y, int z) {
            long h = seed * 0x9E3779B97F4A7C15L;
            h ^= x * 0x632BE59BD9B4E019L;
            h = (h ^ (h >>> 29)) * 0xBF58476D1CE4E5B9L;
            h ^= y * 0xD6E8FEB86659FD93L;
            h = (h ^ (h >>> 32)) * 0x94D049BB133111EBL;
            h ^= z * 0xA24BAED4963EE407L;
            h = (h ^ (h >>> 31)) * 0x9FB21C651E98DF25L;
            return ((h >>> 11) & ((1L << 53) - 1)) / (double) (1L << 53);
        }

        private static double fade(double t) {
            return t * t * t * (t * (t * 6 - 15) + 10);
        }

        private static double lerp(double a, double b, double t) {
            return a + t * (b - a);
        }

        private static double noise3(long seed, double x, double y, double z) {
            int xi = (int) Math.floor(x);
            int yi = (int) Math.floor(y);
            int zi = (int) Math.floor(z);
            double u = fade(x - xi);
            double v = fade(y - yi);
            double w = fade(z - zi);
            double c000 = hash01(seed, xi, yi, zi);
            double c100 = hash01(seed, xi + 1, yi, zi);
            double c010 = hash01(seed, xi, yi + 1, zi);
            double c110 = hash01(seed, xi + 1, yi + 1, zi);
            double c001 = hash01(seed, xi, yi, zi + 1);
            double c101 = hash01(seed, xi + 1, yi, zi + 1);
            double c011 = hash01(seed, xi, yi + 1, zi + 1);
            double c111 = hash01(seed, xi + 1, yi + 1, zi + 1);
            double x00 = lerp(c000, c100, u);
            double x10 = lerp(c010, c110, u);
            double x01 = lerp(c001, c101, u);
            double x11 = lerp(c011, c111, u);
            return lerp(lerp(x00, x10, v), lerp(x01, x11, v), w) * 2 - 1;
        }
    }

    // ---------- Mensagens ----------

    private static void msg(ServerPlayer p, String text) {
        p.sendSystemMessage(Component.literal("[Spike] ").withStyle(ChatFormatting.GREEN)
                .append(Component.literal(text)));
    }

    private static int err(ServerPlayer p, String text) {
        p.sendSystemMessage(Component.literal("[Spike] ").withStyle(ChatFormatting.GREEN)
                .append(Component.literal(text).withStyle(ChatFormatting.RED)));
        return 0;
    }
}
