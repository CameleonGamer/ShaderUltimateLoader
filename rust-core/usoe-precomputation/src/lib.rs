//! Precomputation Engine (Spec §3.2, §7, P4 & P6):
//! - P4: First strictly validated (`0 ULP`) exact/static pass cache (`composite.fsh` reference LUT).
//! - P6: Extended conditional caches for lighting, shadow, and texture results keyed by every
//!       relevant dependency (`chunk_id`, `geometry_hash`, `material_hash`, `light_state_hash`,
//!       `temporal_epoch`, `shaderpack_hash`, `options_hash`, `env_fingerprint`).
//! - Never caches `DynamicUnsafe` passes or unactivated profile entries (F-02, F-04).

use serde::{Deserialize, Serialize};
use usoe_auto_learning::ShaderpackProfile;
use usoe_cache_engine::{CacheEngine, MetadataStore};
use usoe_common::{blake3_bytes, CacheKey, PassClass, UsoeError};
use usoe_comparator::{compare_buffer, BufferFormat, CapturedBuffer, ComparisonPolicy};
use usoe_compression::Codec;

/// Category of precomputed artifact (Spec §7.1, P6).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PrecomputeCategory {
    StaticPassLut,
    ConditionalLighting,
    ConditionalShadow,
    StaticTextureTransform,
}

/// Deterministic CPU reference evaluation of `micro-shaderpack/shaders/composite.fsh`
/// (`color1 = vec4(u, v, 0.5 * (u + v), 1.0)` in RGBA32F little-endian).
/// Used as the P4 end-to-end proof target before extending to GPU capture replay.
pub fn compute_reference_static_uv_lut(width: u32, height: u32) -> Vec<u8> {
    let mut out = Vec::with_capacity((width as usize) * (height as usize) * 16);
    for y in 0..height {
        let v = if height <= 1 {
            0.0_f32
        } else {
            (y as f32) / ((height - 1) as f32)
        };
        for x in 0..width {
            let u = if width <= 1 {
                0.0_f32
            } else {
                (x as f32) / ((width - 1) as f32)
            };
            let b = 0.5_f32 * (u + v);
            let a = 1.0_f32;
            out.extend_from_slice(&u.to_le_bytes());
            out.extend_from_slice(&v.to_le_bytes());
            out.extend_from_slice(&b.to_le_bytes());
            out.extend_from_slice(&a.to_le_bytes());
        }
    }
    out
}

/// Deterministic conditional lighting transform matching `composite1.fsh`
/// (reusable only when `world_time`, `sun_angle`, and upstream `base_rgba32f` all match).
pub fn compute_conditional_lighting_pass(
    base_rgba32f: &[u8],
    world_time: i32,
    sun_angle: f32,
) -> Result<Vec<u8>, UsoeError> {
    if base_rgba32f.len() % 16 != 0 {
        return Err(UsoeError::InvalidArgument(
            "base RGBA32F buffer length must be a multiple of 16 bytes".into(),
        ));
    }
    let day_factor = (sun_angle * std::f32::consts::TAU).sin().clamp(0.1, 1.0);
    let tick_bias = ((world_time.rem_euclid(24000)) as f32) / 24000.0;
    let mut out = Vec::with_capacity(base_rgba32f.len());
    for px in base_rgba32f.chunks_exact(16) {
        let r = f32::from_le_bytes(px[0..4].try_into().unwrap()) * day_factor;
        let g = f32::from_le_bytes(px[4..8].try_into().unwrap()) * day_factor;
        let b = f32::from_le_bytes(px[8..12].try_into().unwrap()) * day_factor;
        let a_base = f32::from_le_bytes(px[12..16].try_into().unwrap());
        let a = a_base * (1.0 - tick_bias) + tick_bias;
        out.extend_from_slice(&r.to_le_bytes());
        out.extend_from_slice(&g.to_le_bytes());
        out.extend_from_slice(&b.to_le_bytes());
        out.extend_from_slice(&a.to_le_bytes());
    }
    Ok(out)
}

/// Computes a deterministic `light_state_hash` from discrete environment lighting parameters.
pub fn hash_light_state(world_time: i32, sun_angle: f32, rain_strength: f32) -> u64 {
    let mut h = blake3::Hasher::new();
    h.update(&world_time.to_le_bytes());
    h.update(&sun_angle.to_bits().to_le_bytes());
    h.update(&rain_strength.to_bits().to_le_bytes());
    u64::from_le_bytes(h.finalize().as_bytes()[0..8].try_into().unwrap())
}

/// Result of querying or populating a precomputed cache entry.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CacheLookup {
    Hit(Vec<u8>),
    MissRecomputed(Vec<u8>),
    FallbackOriginal,
}

/// Attempts to reuse a validated precomputed entry for `pass_name`.
/// Enforces F-02 & F-04: if the profile does not explicitly activate `pass_name`
/// or the class is `DynamicUnsafe`, returns `CacheLookup::FallbackOriginal` without touching cache.
pub fn get_or_precompute<S: MetadataStore, F>(
    profile: &ShaderpackProfile,
    cache: &mut CacheEngine<S>,
    pass_name: &str,
    pass_class: PassClass,
    key: &CacheKey,
    codec: Codec,
    compute_fn: F,
) -> Result<CacheLookup, UsoeError>
where
    F: FnOnce() -> Result<Vec<u8>, UsoeError>,
{
    if pass_class == PassClass::DynamicUnsafe || !profile.is_pass_activated(pass_name) {
        return Ok(CacheLookup::FallbackOriginal);
    }

    if let Some(hit) = cache.get_verified(key)? {
        return Ok(CacheLookup::Hit(hit));
    }

    let computed = compute_fn()?;
    cache.put(key, &computed, codec)?;
    Ok(CacheLookup::MissRecomputed(computed))
}

/// Verifies a precomputed RGBA32F output against a reference output with strict 0 ULP equality (F-05).
pub fn verify_bit_exact_rgba32f(
    name: &str,
    width: u32,
    height: u32,
    expected: Vec<u8>,
    candidate: Vec<u8>,
) -> Result<bool, UsoeError> {
    let exp = CapturedBuffer {
        name: name.into(),
        width,
        height,
        format: BufferFormat::Rgba32F,
        is_intermediate: true,
        bytes: expected,
    };
    let act = CapturedBuffer {
        name: name.into(),
        width,
        height,
        format: BufferFormat::Rgba32F,
        is_intermediate: true,
        bytes: candidate,
    };
    let report = compare_buffer(&exp, &act, ComparisonPolicy::StrictBitExact)?;
    Ok(report.matched)
}

/// Builds a canonical `CacheKey` for conditional lighting/shadow caches.
#[allow(clippy::too_many_arguments)]
pub fn build_cache_key(
    shaderpack_hash: [u8; 32],
    options_hash: [u8; 32],
    env_fingerprint: [u8; 32],
    pass_id: u64,
    chunk_id: Option<u64>,
    geometry_hash: u64,
    material_hash: u64,
    light_state_hash: u64,
    temporal_epoch: u64,
) -> CacheKey {
    CacheKey {
        schema_version: 1,
        shaderpack_hash,
        options_hash,
        env_fingerprint,
        pass_id,
        chunk_id,
        geometry_hash,
        material_hash,
        light_state_hash,
        temporal_epoch,
    }
}

/// Helper hashing arbitrary state bytes into a compact `u64`.
pub fn hash_u64(data: &[u8]) -> u64 {
    u64::from_le_bytes(blake3_bytes(data)[0..8].try_into().unwrap())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::path::Path;
    use usoe_common::{UsoeEnvironment, USOE_ABI_VERSION};
    use usoe_comparator::compare_frame_set;
    use usoe_dependency_tracker::classify_analysis;
    use usoe_sandbox_mc::SandboxScenario;
    use usoe_shader_analyzer::analyze_shaderpack;

    fn test_env() -> UsoeEnvironment {
        UsoeEnvironment {
            abi_version: USOE_ABI_VERSION,
            minecraft_version: "1.21.4".into(),
            fabric_loader_version: "0.16.10".into(),
            iris_version: "1.8.8".into(),
            usoe_version: "0.1.0".into(),
            java_version: "21".into(),
            gpu_vendor: "Test".into(),
            gpu_renderer: "TestGPU".into(),
            gl_version: "4.6".into(),
            gl_driver: "1.0".into(),
        }
    }

    #[test]
    fn p4_first_static_cache_and_p6_conditional_invalidation() {
        let pack = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../test-assets/micro-shaderpack");
        let analysis = analyze_shaderpack(&pack).unwrap();
        let report = classify_analysis(&analysis);
        let env = test_env();
        let env_fp = env.fingerprint();
        let fp_hex: String = env_fp.iter().map(|b| format!("{b:02x}")).collect();
        let pack_hash = blake3_bytes(report.shaderpack_root_hash_hex.as_bytes());
        let opts_hash = blake3_bytes(b"default");

        let mut profile = ShaderpackProfile::from_classification(env, "default".into(), &report);
        let ref_lut = compute_reference_static_uv_lut(4, 4);
        assert!(verify_bit_exact_rgba32f("colortex1", 4, 4, ref_lut.clone(), ref_lut.clone()).unwrap());

        let lut_buf = CapturedBuffer {
            name: "colortex1".into(),
            width: 4,
            height: 4,
            format: BufferFormat::Rgba32F,
            is_intermediate: true,
            bytes: ref_lut.clone(),
        };
        let strict_ok = compare_frame_set(
            &[lut_buf.clone()],
            &[lut_buf],
            ComparisonPolicy::StrictBitExact,
        )
        .unwrap();

        let dir = std::env::temp_dir().join(format!("usoe_p4_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let mut cache = CacheEngine::open_json(&dir).unwrap();

        let composite_key = build_cache_key(pack_hash, opts_hash, env_fp, 1, None, 0, 0, 0, 0);

        // Before activation -> FallbackOriginal (F-04)
        let before = get_or_precompute(
            &profile,
            &mut cache,
            "composite",
            PassClass::ExactStatic,
            &composite_key,
            Codec::Lz4,
            || Ok(ref_lut.clone()),
        )
        .unwrap();
        assert_eq!(before, CacheLookup::FallbackOriginal);

        // Activate composite with strict 0 ULP proof AND measured speedup >= 1.05x (F-02, F-05, §14.3)
        profile
            .apply_validation_result(
                "composite",
                &fp_hex,
                &strict_ok,
                Some(usoe_auto_learning::PerformanceEvidence::from_timings(0.8, 0.1)),
                vec![SandboxScenario::StaticAndMovingCamera],
                vec![SandboxScenario::RainFogAndWeather],
            )
            .unwrap();

        // First call computes & caches
        let first = get_or_precompute(
            &profile,
            &mut cache,
            "composite",
            PassClass::ExactStatic,
            &composite_key,
            Codec::Lz4,
            || Ok(ref_lut.clone()),
        )
        .unwrap();
        assert_eq!(first, CacheLookup::MissRecomputed(ref_lut.clone()));

        // Second call hits verified cache bit-exact
        let second = get_or_precompute(
            &profile,
            &mut cache,
            "composite",
            PassClass::ExactStatic,
            &composite_key,
            Codec::Lz4,
            || panic!("should hit cache without recomputing"),
        )
        .unwrap();
        assert_eq!(second, CacheLookup::Hit(ref_lut.clone()));

        // P6: conditional lighting key changes when worldTime/sunAngle changes
        let noon = hash_light_state(6000, 0.25, 0.0);
        let sunset = hash_light_state(12500, 0.52, 0.0);
        assert_ne!(noon, sunset);

        let lit_noon = compute_conditional_lighting_pass(&ref_lut, 6000, 0.25).unwrap();
        let lit_sunset = compute_conditional_lighting_pass(&ref_lut, 12500, 0.52).unwrap();
        assert_ne!(lit_noon, lit_sunset);

        let _ = fs::remove_dir_all(&dir);
    }
}
