//! Dynamic CPU/GPU memory budget tracking and optional `mimalloc` allocator support.

use serde::{Deserialize, Serialize};
use std::sync::atomic::{AtomicU64, Ordering};

#[cfg(feature = "mimalloc")]
#[global_allocator]
static GLOBAL: mimalloc::MiMalloc = mimalloc::MiMalloc;

/// Returns the active global allocator name for diagnostics/benchmarks.
pub fn active_allocator_name() -> &'static str {
    if cfg!(feature = "mimalloc") {
        "mimalloc"
    } else {
        "system"
    }
}

/// Snapshot of current memory usage against dynamic soft/hard budgets.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct MemorySnapshot {
    pub cpu_used_bytes: u64,
    pub cpu_budget_bytes: u64,
    pub gpu_used_bytes: u64,
    pub gpu_budget_bytes: u64,
}

impl MemorySnapshot {
    pub fn under_cpu_pressure(&self) -> bool {
        self.cpu_budget_bytes > 0 && self.cpu_used_bytes >= (self.cpu_budget_bytes * 4) / 5
    }

    pub fn under_gpu_pressure(&self) -> bool {
        self.gpu_budget_bytes > 0 && self.gpu_used_bytes >= (self.gpu_budget_bytes * 4) / 5
    }

    pub fn should_defer_precomputation(&self) -> bool {
        self.under_cpu_pressure() || self.under_gpu_pressure()
    }
}

/// Lock-free tracker for USOE-owned CPU and GPU memory budgets.
pub struct MemoryBudgetTracker {
    cpu_used: AtomicU64,
    cpu_budget: AtomicU64,
    gpu_used: AtomicU64,
    gpu_budget: AtomicU64,
}

impl MemoryBudgetTracker {
    pub fn new(cpu_budget_bytes: u64, gpu_budget_bytes: u64) -> Self {
        Self {
            cpu_used: AtomicU64::new(0),
            cpu_budget: AtomicU64::new(cpu_budget_bytes),
            gpu_used: AtomicU64::new(0),
            gpu_budget: AtomicU64::new(gpu_budget_bytes),
        }
    }

    pub fn try_reserve_cpu(&self, bytes: u64) -> bool {
        let budget = self.cpu_budget.load(Ordering::Acquire);
        let mut current = self.cpu_used.load(Ordering::Acquire);
        loop {
            let Some(next) = current.checked_add(bytes) else {
                return false;
            };
            if budget > 0 && next > budget {
                return false;
            }
            match self
                .cpu_used
                .compare_exchange_weak(current, next, Ordering::AcqRel, Ordering::Acquire)
            {
                Ok(_) => return true,
                Err(actual) => current = actual,
            }
        }
    }

    pub fn release_cpu(&self, bytes: u64) {
        self.cpu_used
            .try_update(Ordering::AcqRel, Ordering::Acquire, |cur| {
                Some(cur.saturating_sub(bytes))
            })
            .ok();
    }

    pub fn set_gpu_budget(&self, bytes: u64) {
        self.gpu_budget.store(bytes, Ordering::Release);
    }

    pub fn set_gpu_used(&self, bytes: u64) {
        self.gpu_used.store(bytes, Ordering::Release);
    }

    pub fn snapshot(&self) -> MemorySnapshot {
        MemorySnapshot {
            cpu_used_bytes: self.cpu_used.load(Ordering::Acquire),
            cpu_budget_bytes: self.cpu_budget.load(Ordering::Acquire),
            gpu_used_bytes: self.gpu_used.load(Ordering::Acquire),
            gpu_budget_bytes: self.gpu_budget.load(Ordering::Acquire),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn budget_reservation_and_pressure() {
        let tracker = MemoryBudgetTracker::new(1000, 1000);
        assert!(tracker.try_reserve_cpu(700));
        assert!(!tracker.snapshot().under_cpu_pressure());

        assert!(tracker.try_reserve_cpu(150));
        assert!(tracker.snapshot().under_cpu_pressure());
        assert!(tracker.snapshot().should_defer_precomputation());

        // Exceeds hard limit
        assert!(!tracker.try_reserve_cpu(200));
        tracker.release_cpu(500);
        assert_eq!(tracker.snapshot().cpu_used_bytes, 350);
    }
}
