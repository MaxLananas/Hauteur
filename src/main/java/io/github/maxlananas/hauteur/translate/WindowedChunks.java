package io.github.maxlananas.hauteur.translate;

import io.github.maxlananas.hauteur.chunk.SectionCodec;
import io.github.maxlananas.hauteur.window.WindowRules;
import org.geysermc.mcprotocollib.protocol.data.game.level.block.BlockEntityInfo;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundLevelChunkWithLightPacket;

import java.util.ArrayList;
import java.util.List;

/** Rebuilds Java chunks in the Bedrock-visible section range used by Geyser's chunk cache. */
public final class WindowedChunks {
    private WindowedChunks() {
    }

    public record Params(int offset, int javaMinY, int sectionCount, int outputMinY, int outputSectionCount) {
        /** Legacy same-bounds reslice, also used when restoring the Java frame. */
        public static Params of(int offset, int javaMinY, int javaHeightY) {
            return of(offset, javaMinY, javaHeightY, javaMinY, javaHeightY);
        }

        public static Params of(int offset, int javaMinY, int javaHeightY, int outputMinY, int outputHeightY) {
            return new Params(offset, javaMinY, Math.max(1, javaHeightY / WindowRules.SECTION),
                outputMinY, Math.max(1, outputHeightY / WindowRules.SECTION));
        }
    }

    /** Packet plus the anomaly flag from the tolerant section walk. */
    public record Outcome(ClientboundLevelChunkWithLightPacket packet, boolean anomaly) {
    }

    /**
     * Never throws: the section walk pads/truncates to exactly the section count Geyser expects, so a
     * short, long or mid-payload-corrupt chunk degrades to (possibly holed) air instead of a decoder
     * exception on Geyser's packet thread. The flag reports that normalization happened.
     */
    public static Outcome window(ClientboundLevelChunkWithLightPacket packet, Params p) {
        int shiftSections = (p.outputMinY() + p.offset() - p.javaMinY()) >> 4;
        SectionCodec.Result resliced =
            SectionCodec.resliceTolerant(packet.getChunkData(), p.sectionCount(), shiftSections, p.outputSectionCount());
        BlockEntityInfo[] out = shiftBlockEntities(packet.getBlockEntities(), p);
        ClientboundLevelChunkWithLightPacket w = packet.withChunkData(resliced.data());
        if (out != null) {
            w = w.withBlockEntities(out);
        }
        return new Outcome(w, resliced.anomaly());
    }

    /**
     * Block entity Y moves with the blocks. Entries whose shifted Y would index Geyser's per-chunk
     * section array out of bounds ({@code javaChunks[(y >> 4) - javaMinSection]}) are dropped: those
     * blocks are outside the payload window and the client could not show their block entities anyway.
     *
     * @return the replacement array, or null when nothing needed changing
     */
    public static BlockEntityInfo[] shiftBlockEntities(BlockEntityInfo[] input, Params p) {
        if (input.length == 0) {
            return null;
        }
        if (p.offset() == 0 && p.outputMinY() == p.javaMinY() && p.outputSectionCount() == p.sectionCount()) {
            return null;
        }
        int maxIndex = p.outputSectionCount();
        int javaMinSection = p.outputMinY() >> 4;
        List<BlockEntityInfo> kept = new ArrayList<>(input.length);
        for (BlockEntityInfo info : input) {
            int shiftedY = info.getY() - p.offset();
            int sectionIndex = (shiftedY >> 4) - javaMinSection;
            if (sectionIndex < 0 || sectionIndex >= maxIndex) {
                continue;
            }
            kept.add(withY(info, shiftedY));
        }
        return kept.toArray(new BlockEntityInfo[0]);
    }

    private static BlockEntityInfo withY(BlockEntityInfo info, int y) {
        return new BlockEntityInfo(info.getX(), y, info.getZ(), info.getType(), info.getNbt());
    }
}
