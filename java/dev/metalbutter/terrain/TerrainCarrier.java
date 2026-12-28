package dev.metalbutter.terrain;

/** Added to vanilla's ChunkSectionsToRender.DrawIndirect, so that our frame travels through vanilla's own path without an access widener. */
public interface TerrainCarrier {
    /** CPU address of the mf_terrain_frame, 0 = these are vanilla's own draws. */
    long metalbutter$frame();
    /** GPU address of the same struct. */
    long metalbutter$frameAddress();
    void metalbutter$carry(long frame, long frameAddress);
}
