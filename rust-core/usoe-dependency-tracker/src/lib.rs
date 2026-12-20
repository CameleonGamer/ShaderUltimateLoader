//! Conservative pass dependency tracker and three-class classifier (Spec §2.3, §6).
//!
//! Guiding rule: when in doubt, classify as `DynamicUnsafe` so the original shader executes untouched.

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use usoe_common::PassClass;
use usoe_shader_analyzer::{AnalyzedPass, ShaderpackAnalysis};

/// Uniforms known to be strictly conditional (cacheable only when every value matches the key).
const CONDITIONAL_UNIFORMS: &[&str] = &[
    "worldTime",
    "worldDay",
    "sunAngle",
    "moonPhase",
    "rainStrength",
    "wetness",
    "shadowAngle",
    "fogColor",
    "skyColor",
    "viewWidth",
    "viewHeight",
    "aspectRatio",
    "isEyeInWater",
    "blindness",
    "nightVision",
];

/// Uniforms that force immediate `DynamicUnsafe` classification (camera/frame/entity/continuous motion).
const DYNAMIC_UNIFORMS: &[&str] = &[
    "cameraPosition",
    "previousCameraPosition",
    "gbufferModelView",
    "gbufferModelViewInverse",
    "gbufferPreviousModelView",
    "gbufferProjection",
    "gbufferPreviousProjection",
    "frameCounter",
    "frameTime",
    "frameTimeCounter",
    "entityId",
    "entityColor",
    "heldItemId",
    "heldBlockLightValue",
];

/// Classification verdict for a single pass, including explicit dependencies and fallback reasons.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PassClassification {
    pub pass_id: u64,
    pub pass_name: String,
    pub class: PassClass,
    pub tracked_dependencies: Vec<String>,
    pub reasons: Vec<String>,
    pub requires_sandbox_b_proof: bool,
}

/// Complete conservative classification report for a shaderpack.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ClassificationReport {
    pub shaderpack_root_hash_hex: String,
    pub passes: Vec<PassClassification>,
}

/// Classifies every pass in a `ShaderpackAnalysis` conservatively in stage order.
/// Downstream passes inherit at least the dynamicity of their upstream framebuffer dependencies.
pub fn classify_analysis(analysis: &ShaderpackAnalysis) -> ClassificationReport {
    let mut by_target: BTreeMap<String, PassClass> = BTreeMap::new();
    let mut results = Vec::with_capacity(analysis.passes.len());

    let mut ordered = analysis.passes.clone();
    ordered.sort_by_key(|p| (p.stage_order, p.pass_name.clone()));

    for pass in &ordered {
        let classification = classify_pass(pass, &by_target);
        for target in &pass.write_targets {
            by_target.insert(target.clone(), classification.class);
        }
        results.push(classification);
    }

    ClassificationReport {
        shaderpack_root_hash_hex: analysis.manifest.root_hash_hex.clone(),
        passes: results,
    }
}

fn is_geometry_driven_stage(pass_name: &str) -> bool {
    let bare = pass_name.rsplit_once('/').map(|(_, n)| n).unwrap_or(pass_name);
    bare.starts_with("shadow")
        || bare.starts_with("clrwl_shadow")
        || bare.starts_with("gbuffers_")
        || bare.starts_with("clrwl_gbuffers")
        || bare.starts_with("dh_")
}

fn classify_pass(
    pass: &AnalyzedPass,
    upstream_targets: &BTreeMap<String, PassClass>,
) -> PassClassification {
    let mut reasons = Vec::new();
    let mut deps = Vec::new();
    let mut class = PassClass::ExactStatic;

    if is_geometry_driven_stage(&pass.pass_name) {
        class = PassClass::DynamicUnsafe;
        reasons.push(
            "geometry-driven vertex/fragment stage (depends on world mesh / camera / .vsh stage not yet analyzed)"
                .into(),
        );
    }

    if pass.has_unknown_directive {
        class = PassClass::DynamicUnsafe;
        reasons.push("side-effecting or unknown GLSL construct detected".into());
    }

    if pass.reads_previous_frame {
        class = PassClass::DynamicUnsafe;
        reasons.push(format!(
            "reads previous-frame/temporal inputs: {:?}",
            pass.temporal_inputs
        ));
        for t in &pass.temporal_inputs {
            deps.push(format!("temporal:{t}"));
        }
    }

    // Check upstream framebuffer dependencies
    for buf in &pass.sampled_buffers {
        deps.push(format!("buffer:{buf}"));
        match upstream_targets.get(buf) {
            Some(PassClass::DynamicUnsafe) => {
                class = PassClass::DynamicUnsafe;
                reasons.push(format!("depends on dynamic_unsafe buffer '{buf}'"));
            }
            Some(PassClass::Conditional) => {
                if class == PassClass::ExactStatic {
                    class = PassClass::Conditional;
                }
                reasons.push(format!("depends on conditional buffer '{buf}'"));
            }
            Some(PassClass::ExactStatic) => {
                reasons.push(format!("depends on exact_static candidate buffer '{buf}'"));
            }
            None => {
                if !pass.temporal_inputs.contains(buf) {
                    class = PassClass::DynamicUnsafe;
                    reasons.push(format!(
                        "depends on external/untracked framebuffer '{buf}'"
                    ));
                }
            }
        }
    }

    // Check uniform declarations
    for u in &pass.uniforms {
        if u.glsl_type.starts_with("sampler")
            || u.glsl_type.starts_with("isampler")
            || u.glsl_type.starts_with("usampler")
            || u.glsl_type.starts_with("image")
        {
            if !pass.sampled_buffers.contains(&u.name) {
                // External texture asset (noise, atlas, custom texture) — conditional on texture hash.
                deps.push(format!("texture:{}", u.name));
                if class == PassClass::ExactStatic {
                    class = PassClass::Conditional;
                }
                reasons.push(format!("samples external texture asset '{}'", u.name));
            }
            continue;
        }

        deps.push(format!("uniform:{}", u.name));
        if DYNAMIC_UNIFORMS.contains(&u.name.as_str()) {
            class = PassClass::DynamicUnsafe;
            reasons.push(format!("reads dynamic uniform '{}'", u.name));
        } else if CONDITIONAL_UNIFORMS.contains(&u.name.as_str()) {
            if class == PassClass::ExactStatic {
                class = PassClass::Conditional;
            }
            reasons.push(format!("reads conditional uniform '{}'", u.name));
        } else {
            // Unknown uniform -> conservative fallback (Rule F-04)
            class = PassClass::DynamicUnsafe;
            reasons.push(format!(
                "reads unknown/unclassified uniform '{}' (conservative fallback)",
                u.name
            ));
        }
    }

    if reasons.is_empty() && class == PassClass::ExactStatic {
        reasons.push("no dynamic, temporal, or external uniform dependencies found".into());
    }

    deps.sort();
    deps.dedup();

    // Even ExactStatic candidates require Sandbox B proof before activation (Spec §4.1, F-02).
    let requires_sandbox_b_proof = class != PassClass::DynamicUnsafe;

    PassClassification {
        pass_id: pass.pass_id,
        pass_name: pass.pass_name.clone(),
        class,
        tracked_dependencies: deps,
        reasons,
        requires_sandbox_b_proof,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::Path;
    use usoe_shader_analyzer::analyze_shaderpack;

    #[test]
    fn classifies_micro_shaderpack_passes_correctly() {
        let pack = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../test-assets/micro-shaderpack");
        let analysis = analyze_shaderpack(&pack).unwrap();
        let report = classify_analysis(&analysis);

        let composite = report.passes.iter().find(|p| p.pass_name == "composite").unwrap();
        assert_eq!(composite.class, PassClass::ExactStatic);
        assert!(composite.requires_sandbox_b_proof);

        let composite1 = report.passes.iter().find(|p| p.pass_name == "composite1").unwrap();
        assert_eq!(composite1.class, PassClass::Conditional);
        assert!(composite1.tracked_dependencies.contains(&"uniform:worldTime".to_string()));
        assert!(composite1.tracked_dependencies.contains(&"uniform:sunAngle".to_string()));
        assert!(composite1.tracked_dependencies.contains(&"buffer:colortex1".to_string()));

        let final_pass = report.passes.iter().find(|p| p.pass_name == "final").unwrap();
        assert_eq!(final_pass.class, PassClass::DynamicUnsafe);
        assert!(!final_pass.requires_sandbox_b_proof);
    }
}
