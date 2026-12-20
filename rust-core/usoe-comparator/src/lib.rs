//! Multi-level image & intermediate buffer comparator (Spec §2.1, §14.1, F-05).
//!
//! Strict mode requires exact bit-for-bit (`0 ULP`) equality across BOTH the final image
//! AND every relevant intermediate buffer inside the same hardware/software environment.
//! Epsilon tolerances are strictly forbidden in pure strict mode and exposed only for diagnostics.

use serde::{Deserialize, Serialize};
use usoe_common::{blake3_bytes, UsoeError};

/// Buffer storage format for exact bit-level comparisons.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum BufferFormat {
    Rgba8,
    Rgba16F,
    Rgba32F,
    Depth32F,
}

impl BufferFormat {
    pub fn bytes_per_pixel(&self) -> usize {
        match self {
            Self::Rgba8 => 4,
            Self::Rgba16F => 8,
            Self::Rgba32F => 16,
            Self::Depth32F => 4,
        }
    }
}

/// Captured buffer snapshot (final image or intermediate render target).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CapturedBuffer {
    pub name: String,
    pub width: u32,
    pub height: u32,
    pub format: BufferFormat,
    pub is_intermediate: bool,
    pub bytes: Vec<u8>,
}

impl CapturedBuffer {
    pub fn validate(&self) -> Result<(), UsoeError> {
        let expected = (self.width as usize)
            .checked_mul(self.height as usize)
            .and_then(|px| px.checked_mul(self.format.bytes_per_pixel()))
            .ok_or_else(|| UsoeError::InvalidArgument("buffer dimensions overflow".into()))?;
        if self.bytes.len() != expected {
            return Err(UsoeError::InvalidArgument(format!(
                "buffer '{}' byte length {} does not match {}x{} ({:?} -> expected {})",
                self.name, self.bytes.len(), self.width, self.height, self.format, expected
            )));
        }
        Ok(())
    }
}

/// Comparison policy: strict 0 ULP (default) or diagnostic epsilon (non-strict only).
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ComparisonPolicy {
    StrictBitExact,
    DiagnosticEpsilon { max_abs_delta: f64 },
}

impl Default for ComparisonPolicy {
    fn default() -> Self {
        Self::StrictBitExact
    }
}

/// Exact mismatch descriptor for the first diverging byte/sample.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FirstMismatch {
    pub byte_offset: usize,
    pub pixel_index: usize,
    pub expected_byte: u8,
    pub actual_byte: u8,
}

/// Detailed comparison result for a single buffer.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct BufferComparisonReport {
    pub name: String,
    pub is_intermediate: bool,
    pub matched: bool,
    pub expected_hash_hex: String,
    pub actual_hash_hex: String,
    pub diverging_bytes: usize,
    pub first_mismatch: Option<FirstMismatch>,
    pub max_abs_delta: Option<f64>,
    pub mean_abs_error: Option<f64>,
    pub psnr_db: Option<f64>,
}

/// Full multi-buffer frame comparison report.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct FrameComparisonReport {
    pub policy: ComparisonPolicy,
    pub all_passed: bool,
    pub final_image_passed: bool,
    pub intermediates_passed: bool,
    pub buffers: Vec<BufferComparisonReport>,
    pub summary: String,
}

/// Compares a single buffer pair according to the requested policy.
pub fn compare_buffer(
    expected: &CapturedBuffer,
    actual: &CapturedBuffer,
    policy: ComparisonPolicy,
) -> Result<BufferComparisonReport, UsoeError> {
    expected.validate()?;
    actual.validate()?;
    if expected.name != actual.name
        || expected.width != actual.width
        || expected.height != actual.height
        || expected.format != actual.format
    {
        return Err(UsoeError::InvalidArgument(format!(
            "buffer metadata mismatch between expected '{}' ({}x{} {:?}) and actual '{}' ({}x{} {:?})",
            expected.name,
            expected.width,
            expected.height,
            expected.format,
            actual.name,
            actual.width,
            actual.height,
            actual.format
        )));
    }

    let expected_hash_hex = blake3::Hash::from(blake3_bytes(&expected.bytes))
        .to_hex()
        .to_string();
    let actual_hash_hex = blake3::Hash::from(blake3_bytes(&actual.bytes))
        .to_hex()
        .to_string();

    let bpp = expected.format.bytes_per_pixel();
    let mut diverging_bytes = 0usize;
    let mut first_mismatch = None;

    for (idx, (e, a)) in expected.bytes.iter().zip(actual.bytes.iter()).enumerate() {
        if e != a {
            diverging_bytes += 1;
            if first_mismatch.is_none() {
                first_mismatch = Some(FirstMismatch {
                    byte_offset: idx,
                    pixel_index: idx / bpp,
                    expected_byte: *e,
                    actual_byte: *a,
                });
            }
        }
    }

    let (max_abs_delta, mean_abs_error, psnr_db) =
        compute_diagnostic_metrics(expected, actual);

    let matched = match policy {
        ComparisonPolicy::StrictBitExact => {
            diverging_bytes == 0 && expected_hash_hex == actual_hash_hex
        }
        ComparisonPolicy::DiagnosticEpsilon { max_abs_delta: tol } => {
            match max_abs_delta {
                Some(delta) => delta <= tol,
                None => diverging_bytes == 0,
            }
        }
    };

    Ok(BufferComparisonReport {
        name: expected.name.clone(),
        is_intermediate: expected.is_intermediate,
        matched,
        expected_hash_hex,
        actual_hash_hex,
        diverging_bytes,
        first_mismatch,
        max_abs_delta,
        mean_abs_error,
        psnr_db,
    })
}

/// Compares a complete set of frame buffers (final image + intermediate targets).
/// Fails if any buffer is missing, extra, or diverges.
pub fn compare_frame_set(
    expected: &[CapturedBuffer],
    actual: &[CapturedBuffer],
    policy: ComparisonPolicy,
) -> Result<FrameComparisonReport, UsoeError> {
    if expected.len() != actual.len() {
        return Err(UsoeError::InvalidArgument(format!(
            "buffer set size mismatch: expected {}, got {}",
            expected.len(),
            actual.len()
        )));
    }

    let mut reports = Vec::with_capacity(expected.len());
    let mut final_passed = true;
    let mut intermediates_passed = true;

    for exp in expected {
        let act = actual
            .iter()
            .find(|b| b.name == exp.name)
            .ok_or_else(|| {
                UsoeError::InvalidArgument(format!(
                    "missing buffer '{}' in candidate capture",
                    exp.name
                ))
            })?;
        let rep = compare_buffer(exp, act, policy)?;
        if !rep.matched {
            if rep.is_intermediate {
                intermediates_passed = false;
            } else {
                final_passed = false;
            }
        }
        reports.push(rep);
    }

    let all_passed = final_passed && intermediates_passed;
    let summary = if all_passed {
        format!("PASS ({} buffers verified under {:?})", reports.len(), policy)
    } else {
        format!(
            "FAIL (final_ok={}, intermediates_ok={}, buffers={})",
            final_passed,
            intermediates_passed,
            reports.len()
        )
    };

    Ok(FrameComparisonReport {
        policy,
        all_passed,
        final_image_passed: final_passed,
        intermediates_passed,
        buffers: reports,
        summary,
    })
}

fn compute_diagnostic_metrics(
    expected: &CapturedBuffer,
    actual: &CapturedBuffer,
) -> (Option<f64>, Option<f64>, Option<f64>) {
    match expected.format {
        BufferFormat::Rgba8 => {
            let n = expected.bytes.len() as f64;
            if n == 0.0 {
                return (Some(0.0), Some(0.0), None);
            }
            let mut max_d = 0.0_f64;
            let mut sum_abs = 0.0_f64;
            let mut sum_sq = 0.0_f64;
            for (e, a) in expected.bytes.iter().zip(actual.bytes.iter()) {
                let d = ((*e as f64) - (*a as f64)).abs() / 255.0;
                if d > max_d {
                    max_d = d;
                }
                sum_abs += d;
                sum_sq += d * d;
            }
            let mse = sum_sq / n;
            let psnr = if mse == 0.0 {
                None
            } else {
                Some(-10.0 * mse.log10())
            };
            (Some(max_d), Some(sum_abs / n), psnr)
        }
        BufferFormat::Rgba32F | BufferFormat::Depth32F => {
            let count = expected.bytes.len() / 4;
            if count == 0 {
                return (Some(0.0), Some(0.0), None);
            }
            let mut max_d = 0.0_f64;
            let mut sum_abs = 0.0_f64;
            let mut sum_sq = 0.0_f64;
            let mut has_non_finite_mismatch = false;

            for i in 0..count {
                let eb = expected.bytes[i * 4..i * 4 + 4].try_into().unwrap();
                let ab = actual.bytes[i * 4..i * 4 + 4].try_into().unwrap();
                let ef = f32::from_le_bytes(eb) as f64;
                let af = f32::from_le_bytes(ab) as f64;
                if !ef.is_finite() || !af.is_finite() {
                    if ef.to_bits() != af.to_bits() {
                        has_non_finite_mismatch = true;
                    }
                    continue;
                }
                let d = (ef - af).abs();
                if d > max_d {
                    max_d = d;
                }
                sum_abs += d;
                sum_sq += d * d;
            }
            if has_non_finite_mismatch {
                return (Some(f64::INFINITY), Some(f64::INFINITY), None);
            }
            let mse = sum_sq / (count as f64);
            let psnr = if mse == 0.0 {
                None
            } else {
                Some(-10.0 * mse.log10())
            };
            (Some(max_d), Some(sum_abs / (count as f64)), psnr)
        }
        BufferFormat::Rgba16F => (None, None, None),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_buf(name: &str, intermediate: bool, bytes: Vec<u8>) -> CapturedBuffer {
        CapturedBuffer {
            name: name.into(),
            width: 2,
            height: 2,
            format: BufferFormat::Rgba8,
            is_intermediate: intermediate,
            bytes,
        }
    }

    #[test]
    fn detects_single_bit_divergence_in_intermediate_even_when_final_matches() {
        let final_buf = mk_buf("final", false, vec![100u8; 16]);
        let inter_exp = mk_buf("colortex1", true, vec![42u8; 16]);
        let mut inter_act_bytes = vec![42u8; 16];
        inter_act_bytes[9] ^= 0x01; // 1-bit flip in intermediate buffer
        let inter_act = mk_buf("colortex1", true, inter_act_bytes);

        let report = compare_frame_set(
            &[final_buf.clone(), inter_exp],
            &[final_buf, inter_act],
            ComparisonPolicy::StrictBitExact,
        )
        .unwrap();

        assert!(report.final_image_passed);
        assert!(!report.intermediates_passed);
        assert!(!report.all_passed);

        let inter_rep = report.buffers.iter().find(|b| b.name == "colortex1").unwrap();
        let mismatch = inter_rep.first_mismatch.as_ref().unwrap();
        assert_eq!(mismatch.byte_offset, 9);
        assert_eq!(mismatch.pixel_index, 2);
        assert_eq!(inter_rep.diverging_bytes, 1);
    }

    #[test]
    fn diagnostic_epsilon_is_explicitly_separate_from_strict_mode() {
        let exp = mk_buf("final", false, vec![100u8; 16]);
        let mut act_bytes = vec![100u8; 16];
        act_bytes[0] = 101;
        let act = mk_buf("final", false, act_bytes);

        let strict = compare_buffer(&exp, &act, ComparisonPolicy::StrictBitExact).unwrap();
        assert!(!strict.matched);

        let diag = compare_buffer(
            &exp,
            &act,
            ComparisonPolicy::DiagnosticEpsilon {
                max_abs_delta: 1.0 / 255.0 + 1e-9,
            },
        )
        .unwrap();
        assert!(diag.matched);
    }

    #[test]
    fn bit_exact_f32_rejects_negative_zero_vs_positive_zero() {
        let exp = CapturedBuffer {
            name: "colortex2".into(),
            width: 1,
            height: 1,
            format: BufferFormat::Depth32F,
            is_intermediate: true,
            bytes: (0.0_f32).to_le_bytes().to_vec(),
        };
        let act = CapturedBuffer {
            name: "colortex2".into(),
            width: 1,
            height: 1,
            format: BufferFormat::Depth32F,
            is_intermediate: true,
            bytes: (-0.0_f32).to_le_bytes().to_vec(),
        };
        let report = compare_buffer(&exp, &act, ComparisonPolicy::StrictBitExact).unwrap();
        assert!(!report.matched);
    }
}
