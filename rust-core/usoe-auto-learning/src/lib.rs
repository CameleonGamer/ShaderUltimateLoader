//! Auto-Learning Engine (Spec §3.4, §5, F-02, F-03, F-04):
//! - Versioned, shaderpack-specific profiles bound to the exact hardware/software fingerprint.
//! - NO blind auto-activation: only `StrictBitExact` (0 ULP) validation proofs may activate a pass.
//! - Prudent in-game observation: a single contradicting observation immediately downgrades
//!   the pass to `DynamicUnsafe` and records the event locally.
//! - Explicit tracking of both tested AND untested scenarios (never claiming exhaustiveness).

use serde::{Deserialize, Serialize};
use usoe_common::{PassClass, UsoeEnvironment, UsoeError};
use usoe_comparator::{ComparisonPolicy, FrameComparisonReport};
use usoe_dependency_tracker::{ClassificationReport, PassClassification};
use usoe_sandbox_mc::SandboxScenario;

pub const PROFILE_SCHEMA_VERSION: u32 = 1;

/// Minimum net GPU speedup required before activating any optimization (Spec §14.3).
/// Prevents activating strictly equivalent (`0 ULP`) optimizations that hurt performance
/// (e.g., `photon::blackbody()` LUT measured at `0.60x` on RTX 4070).
pub const MIN_REQUIRED_SPEEDUP: f64 = 1.05;

/// Measured local GPU timing evidence comparing baseline vs candidate execution (Spec §14.3).
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct PerformanceEvidence {
    pub baseline_gpu_ms: f64,
    pub candidate_gpu_ms: f64,
    pub speedup_factor: f64,
}

impl PerformanceEvidence {
    pub fn from_timings(baseline_gpu_ms: f64, candidate_gpu_ms: f64) -> Self {
        let speedup_factor = if candidate_gpu_ms > 0.0 {
            baseline_gpu_ms / candidate_gpu_ms
        } else {
            0.0
        };
        Self {
            baseline_gpu_ms,
            candidate_gpu_ms,
            speedup_factor,
        }
    }

    pub fn meets_threshold(&self) -> bool {
        self.baseline_gpu_ms.is_finite()
            && self.candidate_gpu_ms.is_finite()
            && self.baseline_gpu_ms > 0.0
            && self.candidate_gpu_ms > 0.0
            && self.speedup_factor >= MIN_REQUIRED_SPEEDUP
    }
}

/// Reproducible evidence justifying enabling or rejecting an optimization (Spec §5.3, F-02, §14.3).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ValidationEvidence {
    pub env_fingerprint_hex: String,
    pub policy: ComparisonPolicy,
    pub passed: bool,
    pub performance: Option<PerformanceEvidence>,
    pub summary: String,
    pub scenarios_tested: Vec<SandboxScenario>,
    pub scenarios_not_tested: Vec<SandboxScenario>,
}

/// Per-pass learning state inside a shaderpack profile.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct LearnedPassEntry {
    pub pass_id: u64,
    pub pass_name: String,
    pub class: PassClass,
    pub activated: bool,
    pub tracked_dependencies: Vec<String>,
    pub evidence: Option<ValidationEvidence>,
    pub rejection_or_downgrade_reason: Option<String>,
}

/// Local audit log entry for learning decisions, rejections, and runtime invalidations.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LearningEvent {
    pub pass_name: String,
    pub kind: String,
    pub detail: String,
}

/// Versioned optimization profile for a single shaderpack + environment pair (Spec §5.3, §13.1).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ShaderpackProfile {
    pub schema_version: u32,
    pub shaderpack_hash_hex: String,
    pub options_hash_hex: String,
    pub env_fingerprint_hex: String,
    pub environment: UsoeEnvironment,
    pub passes: Vec<LearnedPassEntry>,
    pub learning_events: Vec<LearningEvent>,
    pub known_limits: Vec<String>,
}

impl ShaderpackProfile {
    /// Creates a conservative initial profile where NOTHING is activated yet (waiting for proof).
    pub fn from_classification(
        env: UsoeEnvironment,
        options_hash_hex: String,
        report: &ClassificationReport,
    ) -> Self {
        let env_fp = env.fingerprint();
        let env_fp_hex = env_fp.iter().map(|b| format!("{b:02x}")).collect();
        let passes = report
            .passes
            .iter()
            .map(|p: &PassClassification| LearnedPassEntry {
                pass_id: p.pass_id,
                pass_name: p.pass_name.clone(),
                class: p.class,
                activated: false, // STRICT: never auto-activate without Sandbox B 0 ULP proof!
                tracked_dependencies: p.tracked_dependencies.clone(),
                evidence: None,
                rejection_or_downgrade_reason: if p.class == PassClass::DynamicUnsafe {
                    Some(p.reasons.join("; "))
                } else {
                    Some("awaiting strict 0 ULP validation proof".into())
                },
            })
            .collect();

        Self {
            schema_version: PROFILE_SCHEMA_VERSION,
            shaderpack_hash_hex: report.shaderpack_root_hash_hex.clone(),
            options_hash_hex,
            env_fingerprint_hex: env_fp_hex,
            environment: env,
            passes,
            learning_events: Vec::new(),
            known_limits: vec![
                "Strict 0 ULP validity applies only within the recorded GPU/driver/version fingerprint.".into(),
                "Untested scenarios are never assumed equivalent.".into(),
            ],
        }
    }

    /// Evaluates a validation comparison report AND measured local GPU performance for a candidate pass.
    ///
    /// Dual-gate activation rule (F-02, F-05, §14.3):
    /// Activates ONLY when:
    /// 1. Pass is not `DynamicUnsafe`,
    /// 2. Comparison policy is `StrictBitExact` (`0 ULP`) AND `all_passed == true`,
    /// 3. Environment fingerprint matches exactly,
    /// 4. Local measured GPU `PerformanceEvidence` is present AND `speedup_factor >= 1.05x`.
    #[allow(clippy::too_many_arguments)]
    pub fn apply_validation_result(
        &mut self,
        pass_name: &str,
        comparison_env_fingerprint_hex: &str,
        report: &FrameComparisonReport,
        performance: Option<PerformanceEvidence>,
        scenarios_tested: Vec<SandboxScenario>,
        scenarios_not_tested: Vec<SandboxScenario>,
    ) -> Result<bool, UsoeError> {
        if comparison_env_fingerprint_hex != self.env_fingerprint_hex {
            return Err(UsoeError::InvalidArgument(
                "cannot apply validation evidence from a different GPU/driver environment".into(),
            ));
        }

        let Some(entry) = self.passes.iter_mut().find(|p| p.pass_name == pass_name) else {
            return Err(UsoeError::InvalidArgument(format!(
                "unknown pass '{pass_name}' in profile"
            )));
        };

        let evidence = ValidationEvidence {
            env_fingerprint_hex: comparison_env_fingerprint_hex.to_string(),
            policy: report.policy,
            passed: report.all_passed,
            performance,
            summary: report.summary.clone(),
            scenarios_tested,
            scenarios_not_tested,
        };
        entry.evidence = Some(evidence);

        let strict_ok = entry.class != PassClass::DynamicUnsafe
            && matches!(report.policy, ComparisonPolicy::StrictBitExact)
            && report.all_passed;
        let perf_ok = performance.map(|p| p.meets_threshold()).unwrap_or(false);

        if strict_ok && perf_ok {
            entry.activated = true;
            entry.rejection_or_downgrade_reason = None;
            let sp = performance.unwrap().speedup_factor;
            self.learning_events.push(LearningEvent {
                pass_name: pass_name.to_string(),
                kind: "activated".into(),
                detail: format!("{} | speedup={sp:.2}x (>= {MIN_REQUIRED_SPEEDUP:.2}x)", report.summary),
            });
            Ok(true)
        } else {
            entry.activated = false;
            let reason = if entry.class == PassClass::DynamicUnsafe {
                "pass classified as dynamic_unsafe".to_string()
            } else if !matches!(report.policy, ComparisonPolicy::StrictBitExact) {
                "non-strict policy cannot activate optimization in strict mode".to_string()
            } else if !report.all_passed {
                format!("validation failed: {}", report.summary)
            } else if let Some(p) = performance {
                format!(
                    "0 ULP passed, but measured GPU speedup {:.2}x < {:.2}x threshold (§14.3)",
                    p.speedup_factor, MIN_REQUIRED_SPEEDUP
                )
            } else {
                "missing local GPU performance measurement (§14.3)".to_string()
            };
            entry.rejection_or_downgrade_reason = Some(reason.clone());
            self.learning_events.push(LearningEvent {
                pass_name: pass_name.to_string(),
                kind: "rejected".into(),
                detail: reason,
            });
            Ok(false)
        }
    }

    /// Prudent in-game observation hook (Spec §5.2):
    /// if runtime observes an unexpected dependency or output divergence, immediately downgrade
    /// the pass to `DynamicUnsafe` and deactivate it.
    pub fn record_contradicting_observation(&mut self, pass_name: &str, reason: &str) {
        if let Some(entry) = self.passes.iter_mut().find(|p| p.pass_name == pass_name) {
            entry.class = PassClass::DynamicUnsafe;
            entry.activated = false;
            entry.rejection_or_downgrade_reason = Some(format!("runtime downgrade: {reason}"));
            self.learning_events.push(LearningEvent {
                pass_name: pass_name.to_string(),
                kind: "downgraded".into(),
                detail: reason.to_string(),
            });
        }
    }

    /// Returns true if the profile is still valid for the current shaderpack, options, and environment (F-03).
    pub fn is_valid_for(
        &self,
        shaderpack_hash_hex: &str,
        options_hash_hex: &str,
        env_fingerprint_hex: &str,
    ) -> bool {
        self.schema_version == PROFILE_SCHEMA_VERSION
            && self.shaderpack_hash_hex == shaderpack_hash_hex
            && self.options_hash_hex == options_hash_hex
            && self.env_fingerprint_hex == env_fingerprint_hex
    }

    pub fn is_pass_activated(&self, pass_name: &str) -> bool {
        self.passes
            .iter()
            .find(|p| p.pass_name == pass_name)
            .map(|p| p.activated && p.class != PassClass::DynamicUnsafe)
            .unwrap_or(false)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::Path;
    use usoe_common::USOE_ABI_VERSION;
    use usoe_comparator::{compare_frame_set, BufferFormat, CapturedBuffer};
    use usoe_dependency_tracker::classify_analysis;
    use usoe_shader_analyzer::analyze_shaderpack;

    fn sample_env() -> UsoeEnvironment {
        UsoeEnvironment {
            abi_version: USOE_ABI_VERSION,
            minecraft_version: "1.21.4".into(),
            fabric_loader_version: "0.16.10".into(),
            iris_version: "1.8.8".into(),
            usoe_version: "0.1.0".into(),
            java_version: "21".into(),
            gpu_vendor: "TestVendor".into(),
            gpu_renderer: "TestGPU".into(),
            gl_version: "4.6".into(),
            gl_driver: "1.0.0".into(),
        }
    }

    #[test]
    fn profile_activates_only_on_strict_proof_and_downgrades_on_contradiction() {
        let pack = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../test-assets/micro-shaderpack");
        let analysis = analyze_shaderpack(&pack).unwrap();
        let report = classify_analysis(&analysis);
        let env = sample_env();
        let fp_hex: String = env.fingerprint().iter().map(|b| format!("{b:02x}")).collect();

        let mut profile = ShaderpackProfile::from_classification(env, "opts-v1".into(), &report);
        // Never auto-activated before proof
        assert!(!profile.is_pass_activated("composite"));

        let buf = CapturedBuffer {
            name: "colortex1".into(),
            width: 2,
            height: 2,
            format: BufferFormat::Rgba8,
            is_intermediate: true,
            bytes: vec![10u8; 16],
        };
        let diag_report = compare_frame_set(
            &[buf.clone()],
            &[buf.clone()],
            ComparisonPolicy::DiagnosticEpsilon { max_abs_delta: 0.01 },
        )
        .unwrap();
        // Non-strict evidence MUST NOT activate in strict mode
        assert!(!profile
            .apply_validation_result(
                "composite",
                &fp_hex,
                &diag_report,
                Some(PerformanceEvidence::from_timings(1.0, 0.2)),
                vec![SandboxScenario::StaticAndMovingCamera],
                vec![SandboxScenario::RainFogAndWeather],
            )
            .unwrap());
        assert!(!profile.is_pass_activated("composite"));

        // Strict 0 ULP proof WITHOUT positive net speedup (like RTX 4070 blackbody LUT 0.60x) MUST be rejected (§14.3)
        let strict_ok = compare_frame_set(
            &[buf.clone()],
            &[buf],
            ComparisonPolicy::StrictBitExact,
        )
        .unwrap();
        assert!(!profile
            .apply_validation_result(
                "composite",
                &fp_hex,
                &strict_ok,
                Some(PerformanceEvidence::from_timings(0.085, 0.141)),
                vec![SandboxScenario::StaticAndMovingCamera],
                vec![SandboxScenario::RainFogAndWeather],
            )
            .unwrap());
        assert!(!profile.is_pass_activated("composite"));

        // Missing perf evidence MUST also be rejected
        assert!(!profile
            .apply_validation_result(
                "composite",
                &fp_hex,
                &strict_ok,
                None,
                vec![SandboxScenario::StaticAndMovingCamera],
                vec![SandboxScenario::RainFogAndWeather],
            )
            .unwrap());

        // Strict 0 ULP proof WITH measured speedup >= 1.05x activates composite
        assert!(profile
            .apply_validation_result(
                "composite",
                &fp_hex,
                &strict_ok,
                Some(PerformanceEvidence::from_timings(1.0, 0.2)),
                vec![SandboxScenario::StaticAndMovingCamera],
                vec![SandboxScenario::RainFogAndWeather],
            )
            .unwrap());
        assert!(profile.is_pass_activated("composite"));

        // Prudent runtime contradiction immediately downgrades & disables
        profile.record_contradicting_observation("composite", "unexpected uniform change");
        assert!(!profile.is_pass_activated("composite"));
        assert!(!profile.is_valid_for(&report.shaderpack_root_hash_hex, "opts-v2", &fp_hex));
    }
}
