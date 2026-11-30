package com.example.ancientbeam;

import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.Box;
import net.minecraft.item.Items;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.Entity;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.sound.SoundEvent;
import net.minecraft.sound.SoundEvents;
import net.minecraft.util.Identifier;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;

import java.util.*;

public class Debris {
    public static final int RADIUS = 256;

    public static boolean enabled = true;
    public static boolean sound = true;          // phím L bật/tắt
    public static final float SOUND_VOLUME = 1.0f;
    public static int mined = 0;
    public static int seen = 0;
    public static final List<Cluster> clusters = new ArrayList<>();
    public static final List<Box> items = new ArrayList<>(); // ancient debris dạng item rơi trên đất
    public static final List<BlockPos> fakes = new ArrayList<>(); // debris giả (anti-xray): kề quặng thạch anh/vàng nether

    private static long selKey = Long.MIN_VALUE;
    private static final Set<Long> known = new HashSet<>();
    private static final Set<Long> notified = new HashSet<>();
    private static ClientWorld lastWorld;
    private static int tick = 0;

    public static class Cluster {
        public final List<BlockPos> blocks;
        public final Vec3d center;
        public final boolean buried;
        public final long key;
        public double dist;

        Cluster(List<BlockPos> blocks, ClientWorld w) {
            this.blocks = blocks;
            double x = 0, y = 0, z = 0;
            long min = Long.MAX_VALUE;
            boolean exposed = false;
            for (BlockPos b : blocks) {
                x += b.getX() + 0.5; y += b.getY() + 0.5; z += b.getZ() + 0.5;
                min = Math.min(min, b.asLong());
                if (!exposed) for (Direction d : Direction.values())
                    if (w.getBlockState(b.offset(d)).isAir()) { exposed = true; break; }
            }
            int n = blocks.size();
            this.center = new Vec3d(x / n, y / n, z / n);
            this.buried = !exposed;
            this.key = min;
        }
    }

    public static Cluster selected() {
        if (clusters.isEmpty()) return null;
        for (Cluster c : clusters) if (c.key == selKey) return c;
        selKey = clusters.get(0).key;
        return clusters.get(0);
    }

    public static void cycle() {
        if (clusters.isEmpty()) return;
        int i = clusters.indexOf(selected());
        selKey = clusters.get((i + 1) % clusters.size()).key;
    }

    public static void tick(MinecraftClient mc) {
        if (mc.world == null || mc.player == null) { lastWorld = null; return; }
        if (mc.world != lastWorld) {
            lastWorld = mc.world;
            known.clear(); notified.clear(); clusters.clear(); fakes.clear(); items.clear();
            mined = 0; seen = 0; selKey = Long.MIN_VALUE;
        }
        if (!enabled) return;
        tick++;
        if (tick % 40 == 1) scan(mc);
        Vec3d pp = mc.player.getPos();
        for (Cluster c : clusters) c.dist = c.center.distanceTo(pp);
        clusters.sort(Comparator.comparingDouble(c -> c.dist));
        fakes.sort(Comparator.comparingDouble(f -> Vec3d.ofCenter(f).squaredDistanceTo(pp)));

        // ancient debris dạng item rơi dưới đất
        items.clear();
        double r2i = (double) RADIUS * RADIUS;
        for (Entity e : mc.world.getEntities()) {
            if (e instanceof ItemEntity ie && ie.getStack().isOf(Items.ANCIENT_DEBRIS) && ie.squaredDistanceTo(mc.player) <= r2i)
                items.add(ie.getBoundingBox());
        }
        items.sort(Comparator.comparingDouble(bx -> bx.getCenter().squaredDistanceTo(pp)));
    }

    private static void scan(MinecraftClient mc) {
        ClientWorld w = mc.world;
        Vec3d pp = mc.player.getPos();
        int pcx = mc.player.getBlockX() >> 4, pcz = mc.player.getBlockZ() >> 4;
        int cr = (RADIUS >> 4) + 1;
        double r2 = (double) RADIUS * RADIUS;
        Set<Long> found = new HashSet<>();

        for (int cx = pcx - cr; cx <= pcx + cr; cx++) {
            for (int cz = pcz - cr; cz <= pcz + cr; cz++) {
                WorldChunk ch = w.getChunkManager().getWorldChunk(cx, cz);
                if (ch == null) continue;
                ChunkSection[] secs = ch.getSectionArray();
                for (int i = 0; i < secs.length; i++) {
                    ChunkSection s = secs[i];
                    if (s == null || s.isEmpty()) continue;
                    if (!s.hasAny(st -> st.isOf(Blocks.ANCIENT_DEBRIS))) continue;
                    int baseY = ch.getBottomY() + i * 16;
                    for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) {
                        if (!s.getBlockState(x, y, z).isOf(Blocks.ANCIENT_DEBRIS)) continue;
                        BlockPos p = new BlockPos(cx * 16 + x, baseY + y, cz * 16 + z);
                        if (p.toCenterPos().squaredDistanceTo(pp) <= r2) found.add(p.asLong());
                    }
                }
            }
        }

        // tách debris giả: có mặt kề (6 hướng, không tính chéo) là quặng thạch anh nether hoặc quặng vàng nether
        fakes.clear();
        Iterator<Long> fit = found.iterator();
        while (fit.hasNext()) {
            BlockPos fp = BlockPos.fromLong(fit.next());
            if (isFake(w, fp)) {
                fakes.add(fp);
                fit.remove();
            }
        }

        // đếm block đã đào: biến mất khỏi danh sách trong khi chunk vẫn load và block không còn là debris
        for (long k : known) {
            if (found.contains(k)) continue;
            BlockPos p = BlockPos.fromLong(k);
            if (w.getChunkManager().getWorldChunk(p.getX() >> 4, p.getZ() >> 4) != null
                    && !w.getBlockState(p).isOf(Blocks.ANCIENT_DEBRIS)) mined++;
        }
        known.clear();
        known.addAll(found);
        seen = found.size();

        // gom cụm (26 hướng kề nhau)
        clusters.clear();
        Set<Long> visited = new HashSet<>();
        for (long k : found) {
            if (!visited.add(k)) continue;
            List<BlockPos> blocks = new ArrayList<>();
            ArrayDeque<Long> q = new ArrayDeque<>();
            q.add(k);
            while (!q.isEmpty()) {
                BlockPos b = BlockPos.fromLong(q.poll());
                blocks.add(b);
                for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    long n = b.add(dx, dy, dz).asLong();
                    if (found.contains(n) && visited.add(n)) q.add(n);
                }
            }
            clusters.add(new Cluster(blocks, w));
        }

        // thông báo chat khi có debris mới
        List<BlockPos> fresh = new ArrayList<>();
        for (long k : found) if (notified.add(k)) fresh.add(BlockPos.fromLong(k));
        if (!fresh.isEmpty()) {
            StringBuilder sb = new StringBuilder("§b[AncientBeam] §fTìm thấy §e" + fresh.size() + "§f ancient debris mới: ");
            for (int i = 0; i < Math.min(5, fresh.size()); i++) {
                BlockPos p = fresh.get(i);
                sb.append("§a").append(p.getX()).append(' ').append(p.getY()).append(' ').append(p.getZ()).append("§f; ");
            }
            if (fresh.size() > 5) sb.append("...");
            mc.player.sendMessage(Text.literal(sb.toString()), false);
            if (sound) playSound(mc);
        }
    }


    private static final Identifier CUSTOM_FILE = Identifier.of("ancientbeam", "sounds/ding.ogg");
    private static final SoundEvent CUSTOM_SOUND = SoundEvent.of(Identifier.of("ancientbeam", "debris_found"));

    private static void playSound(MinecraftClient mc) {
        // Có file ding.ogg của bạn trong mod -> dùng file đó, không thì dùng tiếng mặc định của Minecraft
        if (mc.getResourceManager().getResource(CUSTOM_FILE).isPresent()) {
            mc.getSoundManager().play(PositionedSoundInstance.master(CUSTOM_SOUND, 1.0f, SOUND_VOLUME));
            return;
        }
        boolean anyExposed = false;
        for (Cluster c : clusters) if (!c.buried) { anyExposed = true; break; }
        float pitch = anyExposed ? 1.6f : 1.0f;
        mc.getSoundManager().play(PositionedSoundInstance.master(SoundEvents.ENTITY_EXPERIENCE_ORB_PICKUP, pitch, SOUND_VOLUME));
    }


    private static boolean isFake(ClientWorld w, BlockPos p) {
        for (Direction d : Direction.values()) {
            BlockPos n = p.offset(d);
            if (w.getBlockState(n).isOf(Blocks.NETHER_QUARTZ_ORE) || w.getBlockState(n).isOf(Blocks.NETHER_GOLD_ORE)) return true;
        }
        return false;
    }
}
