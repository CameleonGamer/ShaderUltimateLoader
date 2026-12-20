//! Runtime Engine (Spec §3.3, §8, §9.2, §10, F-06, F-07):
//! - Strictly separates camera visibility, lighting contribution, and memory residency.
//! - Forbids approximate LOD/mipmap replacement in strict mode unless identical to original sampler.
//! - Dynamically schedules/defers precomputation tasks based on GPU frame time and memory pressure.

use serde::{Deserialize, Serialize};
use usoe_common::VisibilityMasks;
use usoe_memory_manager::MemorySnapshot;

/// Per-resource scheduling decision produced by the Runtime Engine.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct CullingDecision {
    pub draw_in_camera_pass: bool,
    pub keep_in_lighting_shadow_pass: bool,
    pub eligible_for_residency_eviction: bool,
}

/// Evaluates culling independently per pass category (Spec §8.1, §8.2, F-06, F-07).
/// An off-screen element that casts shadows, contributes to GI, or appears in reflections
/// MUST keep `keep_in_lighting_shadow_pass == true`.
pub fn evaluate_culling(masks: VisibilityMasks) -> CullingDecision {
    CullingDecision {
        draw_in_camera_pass: masks.render_visible,
        keep_in_lighting_shadow_pass: masks.must_keep_for_lighting(),
        eligible_for_residency_eviction: masks.can_evict_residency(),
    }
}

/// Strict-mode LOD policy check (Spec §9.2, F-07).
/// Never allows approximate resolution reduction unless explicitly proven identical to the original sampler.
pub fn is_lod_reduction_allowed(strict_mode: bool, matches_original_sampler_exactly: bool) -> bool {
    if strict_mode {
        matches_original_sampler_exactly
    } else {
        true
    }
}

/// Priority class for background precomputation / streaming tasks.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TaskPriority {
    /// Required to preserve frame correctness (never dropped by budget pressure).
    Critical,
    /// Useful soon (e.g., visible chunk lighting cache fill).
    Normal,
    /// Speculative prefetch or distant background precomputation.
    Background,
}

/// Action taken by the adaptive dynamic GPU/CPU budget scheduler (Spec §10.2).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SchedulerAction {
    RunNow,
    DeferNextFrame,
    CancelSpeculative,
}

/// Observed frame timing & memory pressure inputs to the adaptive scheduler.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct FrameBudgetContext {
    pub target_frame_ms: f32,
    pub observed_gpu_frame_ms: f32,
    pub observed_cpu_frame_ms: f32,
    pub memory: MemorySnapshot,
}

/// Adaptive scheduler preserving real-time headroom for the original shaderpack.
pub fn schedule_task(priority: TaskPriority, ctx: &FrameBudgetContext) -> SchedulerAction {
    if priority == TaskPriority::Critical {
        return SchedulerAction::RunNow;
    }

    let frame_overloaded = ctx.target_frame_ms > 0.0
        && (ctx.observed_gpu_frame_ms >= ctx.target_frame_ms * 0.85
            || ctx.observed_cpu_frame_ms >= ctx.target_frame_ms * 0.85);
    let mem_pressured = ctx.memory.should_defer_precomputation();

    if frame_overloaded || mem_pressured {
        match priority {
            TaskPriority::Background => SchedulerAction::CancelSpeculative,
            TaskPriority::Normal => SchedulerAction::DeferNextFrame,
            TaskPriority::Critical => SchedulerAction::RunNow,
        }
    } else {
        SchedulerAction::RunNow
    }
}

/// Portable GPU capability profile used to select conservative fallbacks across vendors/drivers (§10.3).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct GpuCapabilities {
    pub supports_gl_timer_query: bool,
    pub supports_compute_shaders: bool,
    pub supports_persistent_mapped_buffers: bool,
    pub conservative_fallback_active: bool,
}

impl GpuCapabilities {
    pub fn conservative() -> Self {
        Self {
            supports_gl_timer_query: false,
            supports_compute_shaders: false,
            supports_persistent_mapped_buffers: false,
            conservative_fallback_active: true,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn f06_offscreen_shadow_caster_never_culled_from_lighting_pass() {
        let caster = VisibilityMasks {
            render_visible: false,
            lighting_contribution: true,
            memory_resident: true,
        };
        let d = evaluate_culling(caster);
        assert!(!d.draw_in_camera_pass);
        assert!(d.keep_in_lighting_shadow_pass);
        assert!(!d.eligible_for_residency_eviction);
    }

    #[test]
    fn f07_strict_mode_blocks_approximate_lod_reduction() {
        assert!(!is_lod_reduction_allowed(true, false));
        assert!(is_lod_reduction_allowed(true, true));
        assert!(is_lod_reduction_allowed(false, false));
    }

    #[test]
    fn scheduler_defers_or_cancels_under_gpu_or_memory_pressure() {
        let busy = FrameBudgetContext {
            target_frame_ms: 16.6,
            observed_gpu_frame_ms: 15.0,
            observed_cpu_frame_ms: 8.0,
            memory: MemorySnapshot {
                cpu_used_bytes: 100,
                cpu_budget_bytes: 1000,
                gpu_used_bytes: 100,
                gpu_budget_bytes: 1000,
            },
        };
        assert_eq!(schedule_task(TaskPriority::Background, &busy), SchedulerAction::CancelSpeculative);
        assert_eq!(schedule_task(TaskPriority::Normal, &busy), SchedulerAction::DeferNextFrame);
        assert_eq!(schedule_task(TaskPriority::Critical, &busy), SchedulerAction::RunNow);

        let calm = FrameBudgetContext {
            observed_gpu_frame_ms: 6.0,
            ..busy
        };
        assert_eq!(schedule_task(TaskPriority::Background, &calm), SchedulerAction::RunNow);
    }
}
