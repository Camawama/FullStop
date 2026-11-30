package net.camacraft.fullstop.server.physics.ship;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;

import java.lang.ref.WeakReference;

/**
 * Ships that take no weight from what is on them ({@code /fullstop ship weight <ship> on|off}): their crew's standing and
 * seated weight, their jumps off the deck and their landings on it push nothing. Every ship takes weight unless a staff
 * member or a mod switched it off for that ship. Kept with the world ({@code fullstop_ship_weight}, the ship ids switched
 * off); a ship's switch stays as long as the ship does, whatever dimension it goes to.
 *
 * <p>The question is asked once per ship a tick by the weight pass: one look into a set, none at all while no ship has
 * its weight off.
 *
 * @since 2.0.9
 */
public final class ShipWeightSwitch {
    private static final String NAME = "fullstop_ship_weight";

    private static WeakReference<MinecraftServer> server = new WeakReference<>(null);
    private static Data data;

    private ShipWeightSwitch() {
    }

    /** Whether the ship takes weight from what stands or sits on it, jumps off it or lands on it. */
    public static boolean weighs(ServerLevel level, long shipId) {
        Data d = data(level.getServer());
        return d == null || d.off.isEmpty() || !d.off.contains(shipId);
    }

    /** Switches the ship's weight on or off; false when nothing changed. */
    public static boolean set(ServerLevel level, long shipId, boolean on) {
        Data d = data(level.getServer());
        if (d == null) return false;
        boolean changed = on ? d.off.remove(shipId) : d.off.add(shipId);
        if (changed) d.setDirty();
        return changed;
    }

    /** The ships with their weight off. */
    public static long[] offShips(MinecraftServer srv) {
        Data d = data(srv);
        return d == null ? new long[0] : d.off.toLongArray();
    }

    private static Data data(MinecraftServer srv) {
        if (srv == null) return null;
        if (server.get() != srv || data == null) {
            ServerLevel overworld = srv.overworld();
            if (overworld == null) return null;
            data = overworld.getDataStorage().computeIfAbsent(Data::load, Data::new, NAME);
            server = new WeakReference<>(srv);
        }
        return data;
    }

    private static final class Data extends SavedData {
        final LongSet off = new LongOpenHashSet();

        static Data load(CompoundTag tag) {
            Data d = new Data();
            for (long id : tag.getLongArray("off")) d.off.add(id);
            return d;
        }

        @Override
        public CompoundTag save(CompoundTag tag) {
            tag.put("off", new LongArrayTag(off.toLongArray()));
            return tag;
        }
    }
}
