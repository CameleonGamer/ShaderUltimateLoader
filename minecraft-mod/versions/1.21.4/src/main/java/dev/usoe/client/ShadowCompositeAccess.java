package dev.usoe.client;

import java.util.Set;

/**
 * Lightweight zero-reflection accessor implemented by {@code ShadowCompositeCacheMixin}
 * so {@link ShadowPassCache} can safely inspect Iris {@code ShadowCompositeRenderer}
 * custom image IDs and detect compute passes without touching private fields.
 */
public interface ShadowCompositeAccess {
    boolean usoe$hasComputePasses();

    Set<Integer> usoe$getCustomImageIds();

    Set<Integer> usoe$getDoubleBuffered3dImageIds();

    boolean usoe$hasAnyClearedCustomImages();
}
