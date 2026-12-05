package com.exemplo.revolve;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.*;

/**
 * Revolve: pega um perfil 2D de blocos (uma "fatia") e gira em torno de um
 * eixo vertical, criando vasos, cúpulas, torres, taças, colunas etc.
 */
public class RevolveMod implements ModInitializer {

    private static final String WAND_NAME = "Varinha Revolve";
    private static final int MAX_BLOCKS = 200_000;
    private static final int MAX_RADIUS = 100;
    private static final long MAX_PROFILE_VOLUME = 1_000_000;
    private static final int MAX_UNDO = 10;

    private record Point(ResourceKey<Level> dim, BlockPos pos) {}
    private record Change(BlockPos pos, BlockState state) {}
    private record UndoEntry(ResourceKey<Level> dim, List<Change> changes) {}

    private static class Session {
        Point pos1, pos2, axis;
        final Deque<UndoEntry> undo = new ArrayDeque<>();
    }

    private final Map<UUID, Session> sessions = new HashMap<>();

    private Session session(Player p) {
        return sessions.computeIfAbsent(p.getUUID(), k -> new Session());
    }

    @Override
    public void onInitialize() {
        // Clique direito com a varinha = pos2
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (hand != InteractionHand.MAIN_HAND || !isWand(player.getItemInHand(hand))) {
                return InteractionResult.PASS;
            }
            if (!level.isClientSide()) {
                BlockPos pos = hit.getBlockPos();
                session(player).pos2 = new Point(level.dimension(), pos);
                msg(player, "Posição 2 definida: " + fmt(pos));
            }
            return InteractionResult.SUCCESS;
        });

        // Clique esquerdo com a varinha = pos1 (e não quebra o bloco)
        AttackBlockCallback.EVENT.register((player, level, hand, pos, direction) -> {
            if (hand != InteractionHand.MAIN_HAND || !isWand(player.getItemInHand(hand))) {
                return InteractionResult.PASS;
            }
            if (!level.isClientSide()) {
                session(player).pos1 = new Point(level.dimension(), pos);
                msg(player, "Posição 1 definida: " + fmt(pos));
            }
            return InteractionResult.FAIL;
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("revolve")
                .executes(ctx -> help(ctx.getSource()))
                .then(Commands.literal("wand").executes(ctx -> wand(ctx.getSource())))
                .then(Commands.literal("pos1").executes(ctx -> setPos(ctx.getSource(), 1)))
                .then(Commands.literal("pos2").executes(ctx -> setPos(ctx.getSource(), 2)))
                .then(Commands.literal("axis").executes(ctx -> setAxis(ctx.getSource())))
                .then(Commands.literal("info").executes(ctx -> info(ctx.getSource())))
                .then(Commands.literal("undo").executes(ctx -> undo(ctx.getSource())))
                .then(Commands.literal("do")
                    .executes(ctx -> revolve(ctx.getSource(), 360))
                    .then(Commands.argument("angulo", DoubleArgumentType.doubleArg(1, 360))
                        .executes(ctx -> revolve(ctx.getSource(),
                                DoubleArgumentType.getDouble(ctx, "angulo")))))));
    }

    // ---------- Comandos ----------

    private int help(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer p = src.getPlayerOrException();
        p.sendSystemMessage(Component.literal("=== Revolve ===").withStyle(ChatFormatting.AQUA));
        p.sendSystemMessage(Component.literal("/revolve wand - pega a varinha (esq: pos1, dir: pos2)"));
        p.sendSystemMessage(Component.literal("/revolve pos1 | pos2 - define posições onde você está"));
        p.sendSystemMessage(Component.literal("/revolve axis - define o eixo na sua posição"));
        p.sendSystemMessage(Component.literal("/revolve do [ângulo] - gira o perfil (padrão 360)"));
        p.sendSystemMessage(Component.literal("/revolve undo - desfaz a última revolução"));
        p.sendSystemMessage(Component.literal("/revolve info - mostra a configuração atual"));
        return 1;
    }

    private int wand(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer p = src.getPlayerOrException();
        ItemStack stack = new ItemStack(Items.STICK);
        stack.set(DataComponents.CUSTOM_NAME,
                Component.literal(WAND_NAME).withStyle(ChatFormatting.AQUA));
        if (!p.getInventory().add(stack)) {
            p.drop(stack, false);
        }
        msg(p, "Você recebeu a varinha. Esquerdo: pos1, direito: pos2.");
        return 1;
    }

    private int setPos(CommandSourceStack src, int which) throws CommandSyntaxException {
        ServerPlayer p = src.getPlayerOrException();
        Point pt = new Point(src.getLevel().dimension(), p.blockPosition());
        if (which == 1) session(p).pos1 = pt; else session(p).pos2 = pt;
        msg(p, "Posição " + which + " definida: " + fmt(pt.pos()));
        return 1;
    }

    private int setAxis(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer p = src.getPlayerOrException();
        BlockPos pos = p.blockPosition();
        session(p).axis = new Point(src.getLevel().dimension(), pos);
        msg(p, "Eixo definido em X=" + pos.getX() + " Z=" + pos.getZ());
        return 1;
    }

    private int info(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer p = src.getPlayerOrException();
        Session s = session(p);
        msg(p, "pos1: " + (s.pos1 == null ? "-" : fmt(s.pos1.pos())));
        msg(p, "pos2: " + (s.pos2 == null ? "-" : fmt(s.pos2.pos())));
        msg(p, "eixo: " + (s.axis == null ? "-"
                : "X=" + s.axis.pos().getX() + " Z=" + s.axis.pos().getZ()));
        return 1;
    }

    // ---------- Algoritmo ----------

    private static long key(int r, int y) {
        return ((long) r << 32) | (y & 0xFFFFFFFFL);
    }

    private int revolve(CommandSourceStack src, double angleDeg) throws CommandSyntaxException {
        ServerPlayer p = src.getPlayerOrException();
        ServerLevel level = src.getLevel();
        Session s = session(p);

        if (s.pos1 == null || s.pos2 == null) {
            return err(p, "Defina pos1 e pos2 primeiro (perfil).");
        }
        if (s.axis == null) {
            return err(p, "Defina o eixo com /revolve axis.");
        }
        ResourceKey<Level> dim = level.dimension();
        if (!dim.equals(s.pos1.dim()) || !dim.equals(s.pos2.dim()) || !dim.equals(s.axis.dim())) {
            return err(p, "pos1, pos2 e eixo precisam estar na dimensão onde você está.");
        }

        BlockPos a = s.pos1.pos(), b = s.pos2.pos();
        int x1 = Math.min(a.getX(), b.getX()), x2 = Math.max(a.getX(), b.getX());
        int y1 = Math.min(a.getY(), b.getY()), y2 = Math.max(a.getY(), b.getY());
        int z1 = Math.min(a.getZ(), b.getZ()), z2 = Math.max(a.getZ(), b.getZ());

        long volume = (long) (x2 - x1 + 1) * (y2 - y1 + 1) * (z2 - z1 + 1);
        if (volume > MAX_PROFILE_VOLUME) {
            return err(p, "A região do perfil é grande demais (" + volume + " blocos).");
        }

        int ax = s.axis.pos().getX();
        int az = s.axis.pos().getZ();
        double cx = ax + 0.5;
        double cz = az + 0.5;

        // 1) Lê o perfil: (raio, altura) -> bloco
        Map<Long, BlockState> profile = new HashMap<>();
        int maxR = 0, count = 0;
        double sumX = 0, sumZ = 0;
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int x = x1; x <= x2; x++) {
            for (int y = y1; y <= y2; y++) {
                for (int z = z1; z <= z2; z++) {
                    BlockState st = level.getBlockState(mp.set(x, y, z));
                    if (st.isAir()) continue;
                    double dx = x + 0.5 - cx;
                    double dz = z + 0.5 - cz;
                    int r = (int) Math.round(Math.hypot(dx, dz));
                    profile.putIfAbsent(key(r, y), st);
                    maxR = Math.max(maxR, r);
                    sumX += dx;
                    sumZ += dz;
                    count++;
                }
            }
        }
        if (count == 0) {
            return err(p, "O perfil está vazio (só ar).");
        }
        if (maxR > MAX_RADIUS) {
            return err(p, "Raio " + maxR + " passa do limite de " + MAX_RADIUS + ".");
        }

        // Direção central do perfil, usada como ponto de partida do ângulo
        double refAngle = Math.atan2(sumZ, sumX);
        double halfRange = Math.toRadians(angleDeg) / 2.0;

        // 2) Calcula tudo antes de colocar qualquer bloco
        List<Change> changes = new ArrayList<>();
        List<BlockState> newStates = new ArrayList<>();
        for (int x = ax - maxR - 1; x <= ax + maxR + 1; x++) {
            for (int z = az - maxR - 1; z <= az + maxR + 1; z++) {
                double dx = x + 0.5 - cx;
                double dz = z + 0.5 - cz;
                int r = (int) Math.round(Math.hypot(dx, dz));
                if (r > maxR) continue;

                if (angleDeg < 360) {
                    double diff = Math.atan2(dz, dx) - refAngle;
                    while (diff > Math.PI) diff -= 2 * Math.PI;
                    while (diff < -Math.PI) diff += 2 * Math.PI;
                    if (Math.abs(diff) > halfRange) continue;
                }

                for (int y = y1; y <= y2; y++) {
                    BlockState st = profile.get(key(r, y));
                    if (st == null) continue;
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState current = level.getBlockState(pos);
                    if (current == st) continue;
                    changes.add(new Change(pos, current));
                    newStates.add(st);
                    if (changes.size() > MAX_BLOCKS) {
                        return err(p, "Passaria do limite de " + MAX_BLOCKS
                                + " blocos. Nada foi alterado.");
                    }
                }
            }
        }

        // 3) Aplica e guarda o estado antigo para o undo
        for (int i = 0; i < changes.size(); i++) {
            level.setBlock(changes.get(i).pos(), newStates.get(i), Block.UPDATE_CLIENTS);
        }
        s.undo.push(new UndoEntry(dim, changes));
        while (s.undo.size() > MAX_UNDO) {
            s.undo.removeLast();
        }
        msg(p, changes.size() + " blocos alterados (raio máx. " + maxR + ").");
        return 1;
    }

    private int undo(CommandSourceStack src) throws CommandSyntaxException {
        ServerPlayer p = src.getPlayerOrException();
        UndoEntry entry = session(p).undo.poll();
        if (entry == null) {
            return err(p, "Nada para desfazer.");
        }
        ServerLevel level = src.getServer().getLevel(entry.dim());
        if (level == null) {
            return err(p, "A dimensão desse desfazer não está disponível.");
        }
        List<Change> list = entry.changes();
        for (int i = list.size() - 1; i >= 0; i--) {
            level.setBlock(list.get(i).pos(), list.get(i).state(), Block.UPDATE_CLIENTS);
        }
        msg(p, list.size() + " blocos restaurados.");
        return 1;
    }

    // ---------- Utilidades ----------

    private static boolean isWand(ItemStack stack) {
        if (!stack.is(Items.STICK)) return false;
        Component name = stack.get(DataComponents.CUSTOM_NAME);
        return name != null && WAND_NAME.equals(name.getString());
    }

    private static String fmt(BlockPos pos) {
        return pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
    }

    private static void msg(Player p, String text) {
        p.sendSystemMessage(Component.literal("[Revolve] ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal(text)));
    }

    private static int err(Player p, String text) {
        p.sendSystemMessage(Component.literal("[Revolve] ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal(text).withStyle(ChatFormatting.RED)));
        return 0;
    }
}
