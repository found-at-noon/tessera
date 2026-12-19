package dev.tessera.render.chunk;

/**
 * Cache of the Tessera section corresponding to a vanilla {@code BuiltChunk}, stored
 * directly on the built chunk (via mixin) so the per-frame visible-section collection
 * avoids tens of thousands of hash-map lookups.
 */
public interface BuiltChunkAccess {
    long tessera$getOriginKey();

    RenderSection tessera$getSection();

    int tessera$getAddVersion();

    void tessera$setCached(long originKey, RenderSection section, int addVersion);
}
