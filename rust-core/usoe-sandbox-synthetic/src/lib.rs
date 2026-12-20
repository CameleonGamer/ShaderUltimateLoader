//! Sandbox A — lightweight synthetic simulation and perturbation harness (Spec §4.1).
//!
//! IMPORTANT LIMIT: synthetic scenes formulate hypotheses and perturbation tests only;
//! they NEVER alone certify strict compatibility. Sandbox B proof is always required.

use serde::{Deserialize, Serialize};
use usoe_common::PassClass;
use usoe_dependency_tracker::ClassificationReport;

/// Controlled synthetic scene parameters swept by Sandbox A.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SyntheticSceneState {
    pub label: String,
    pub world_time: i32,
    pub sun_angle: f32,
    pub rain_strength: f32,
    pub camera_pos: [f32; 3],
    pub geometry_version: u64,
    pub material_version: u64,
    pub frame_index: u64,
}

impl SyntheticSceneState {
    /// Generates a deterministic baseline + perturbation suite covering Spec §4.4 dimensions.
    pub fn default_perturbation_suite() -> Vec<Self> {
        let base = Self {
            label: "baseline_noon_clear".into(),
            world_time: 6000,
            sun_angle: 0.25,
            rain_strength: 0.0,
            camera_pos: [0.0, 64.0, 0.0],
            geometry_version: 1,
            material_version: 1,
            frame_index: 0,
        };
        vec![
            base.clone(),
            Self {
                label: "sunset_time_shift".into(),
                world_time: 12500,
                sun_angle: 0.52,
                ..base.clone()
            },
            Self {
                label: "rain_weather_shift".into(),
                rain_strength: 1.0,
                ..base.clone()
            },
            Self {
                label: "camera_moved".into(),
                camera_pos: [12.5, 70.0, -34.0],
                ..base.clone()
            },
            Self {
                label: "geometry_changed".into(),
                geometry_version: 2,
                ..base.clone()
            },
            Self {
                label: "material_changed".into(),
                material_version: 2,
                ..base.clone()
            },
            Self {
                label: "next_frame_temporal".into(),
                frame_index: 1,
                ..base
            },
        ]
    }
}

/// Hypothesis emitted by Sandbox A for a pass based on static classification + perturbation plan.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyntheticHypothesis {
    pub pass_id: u64,
    pub pass_name: String,
    pub predicted_class: PassClass,
    pub perturbations_sensitive: Vec<String>,
    /// Always `true`: Sandbox A alone can never certify strict-mode activation (Spec §4.1).
    pub hypothesis_only: bool,
    pub requires_sandbox_b_validation: bool,
}

/// Generates deterministic Sandbox A perturbation hypotheses from a classification report.
pub fn generate_hypotheses(report: &ClassificationReport) -> Vec<SyntheticHypothesis> {
    let suite = SyntheticSceneState::default_perturbation_suite();
    let baseline = &suite[0];

    report
        .passes
        .iter()
        .map(|pass| {
            let mut sensitive = Vec::new();
            for scene in &suite[1..] {
                let changed_time =
                    scene.world_time != baseline.world_time || scene.sun_angle != baseline.sun_angle;
                let changed_weather = scene.rain_strength != baseline.rain_strength;
                let changed_camera = scene.camera_pos != baseline.camera_pos;
                let changed_geom = scene.geometry_version != baseline.geometry_version;
                let changed_mat = scene.material_version != baseline.material_version;
                let changed_frame = scene.frame_index != baseline.frame_index;

                let affects = match pass.class {
                    PassClass::ExactStatic => false,
                    PassClass::Conditional => {
                        (changed_time
                            && pass
                                .tracked_dependencies
                                .iter()
                                .any(|d| d == "uniform:worldTime" || d == "uniform:sunAngle"))
                            || (changed_weather
                                && pass
                                    .tracked_dependencies
                                    .iter()
                                    .any(|d| d == "uniform:rainStrength" || d == "uniform:wetness"))
                            || (changed_mat
                                && pass
                                    .tracked_dependencies
                                    .iter()
                                    .any(|d| d.starts_with("texture:")))
                    }
                    PassClass::DynamicUnsafe => {
                        changed_time
                            || changed_weather
                            || changed_camera
                            || changed_geom
                            || changed_mat
                            || changed_frame
                    }
                };

                if affects {
                    sensitive.push(scene.label.clone());
                }
            }

            SyntheticHypothesis {
                pass_id: pass.pass_id,
                pass_name: pass.pass_name.clone(),
                predicted_class: pass.class,
                perturbations_sensitive: sensitive,
                hypothesis_only: true,
                requires_sandbox_b_validation: pass.class != PassClass::DynamicUnsafe,
            }
        })
        .collect()
}

/// Evaluates an observed deterministic output hash perturbation check:
/// if a candidate claimed to be `ExactStatic` produces different hashes when any scene dimension shifts,
/// immediately downgrade it to `DynamicUnsafe` (Spec §16 hidden-dependency mitigation).
pub fn verify_perturbation_invariance(
    claimed: PassClass,
    baseline_output_hash: [u8; 32],
    perturbed_output_hashes: &[([u8; 32], &str)],
) -> (PassClass, Option<String>) {
    if claimed == PassClass::ExactStatic {
        for (hash, label) in perturbed_output_hashes {
            if *hash != baseline_output_hash {
                return (
                    PassClass::DynamicUnsafe,
                    Some(format!(
                        "hidden dependency detected under perturbation '{label}': downgraded to dynamic_unsafe"
                    )),
                );
            }
        }
    }
    (claimed, None)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::Path;
    use usoe_dependency_tracker::classify_analysis;
    use usoe_shader_analyzer::analyze_shaderpack;

    #[test]
    fn generates_hypothesis_only_results_for_micro_shaderpack() {
        let pack = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../test-assets/micro-shaderpack");
        let analysis = analyze_shaderpack(&pack).unwrap();
        let report = classify_analysis(&analysis);
        let hyps = generate_hypotheses(&report);

        assert_eq!(hyps.len(), 3);
        assert!(hyps.iter().all(|h| h.hypothesis_only));

        let c = hyps.iter().find(|h| h.pass_name == "composite").unwrap();
        assert!(c.perturbations_sensitive.is_empty());
        assert!(c.requires_sandbox_b_validation);

        let c1 = hyps.iter().find(|h| h.pass_name == "composite1").unwrap();
        assert_eq!(c1.perturbations_sensitive, vec!["sunset_time_shift"]);

        let f = hyps.iter().find(|h| h.pass_name == "final").unwrap();
        assert!(!f.requires_sandbox_b_validation);
        assert!(f.perturbations_sensitive.contains(&"camera_moved".to_string()));
    }

    #[test]
    fn downgrades_exact_static_when_perturbation_changes_hash() {
        let base = [1u8; 32];
        let diff = [2u8; 32];
        let (class, note) =
            verify_perturbation_invariance(PassClass::ExactStatic, base, &[(diff, "rain_weather_shift")]);
        assert_eq!(class, PassClass::DynamicUnsafe);
        assert!(note.unwrap().contains("hidden dependency"));
    }
}
