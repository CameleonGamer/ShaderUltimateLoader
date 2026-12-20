package dev.usoe.client;

import net.irisshaders.iris.shadows.ShadowCompositeRenderer;
import net.irisshaders.iris.shadows.ShadowRenderTargets;

/**
 * Lightweight zero-reflection accessor implemented by {@code ShadowRendererCacheMixin}
 * so {@code IrisPipelineShadowCacheMixin} can synchronize {@code clearImages} decisions
 * with {@link ShadowPassCache}.
 */
public interface ShadowRendererAccess {
    ShadowRenderTargets usoe$getTargets();

    ShadowCompositeRenderer usoe$getCompositeRenderer();

    int usoe$getResolution();

    float usoe$getHalfPlaneLength();
}
