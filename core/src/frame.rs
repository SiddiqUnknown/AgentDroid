use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};

use jpeg_encoder::{ColorType, Encoder};
use thiserror::Error;

use crate::tree::UiRect;

pub const MAX_LONGEST_EDGE_PX: u32 = 1280;
pub const MAX_INPUT_DIMENSION_PX: u32 = 16_384;
pub const DEFAULT_JPEG_QUALITY: u8 = 78;

#[derive(Debug, Error, Clone, PartialEq, Eq)]
pub enum FrameError {
    #[error("invalid frame dimensions {width}x{height}")]
    InvalidDimensions { width: u32, height: u32 },
    #[error("invalid pixel_stride {pixel_stride} (must be >= 4)")]
    InvalidPixelStride { pixel_stride: u32 },
    #[error("arithmetic overflow computing RGBA buffer bounds")]
    Overflow,
    #[error("row_stride {row_stride} is smaller than width*pixel_stride ({min_row_bytes})")]
    RowStrideTooSmall {
        row_stride: u32,
        min_row_bytes: usize,
    },
    #[error("direct buffer too small: need {required} bytes, got {actual}")]
    BufferTooSmall { required: usize, actual: usize },
    #[error("no active session registered for frame ingest")]
    NoActiveSession,
    #[error("jpeg encoding failed: {0}")]
    EncodeFailed(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FrameMetadata {
    pub rotation_degrees: i32,
    pub display_width: u32,
    pub display_height: u32,
    pub content_left: i32,
    pub content_top: i32,
    pub content_width: u32,
    pub content_height: u32,
}

impl FrameMetadata {
    pub fn fullscreen(width: u32, height: u32) -> Self {
        Self {
            rotation_degrees: 0,
            display_width: width,
            display_height: height,
            content_left: 0,
            content_top: 0,
            content_width: width,
            content_height: height,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FrameGeometry {
    pub capture_width: u32,
    pub capture_height: u32,
    pub encoded_width: u32,
    pub encoded_height: u32,
    pub display_width: u32,
    pub display_height: u32,
    pub rotation_degrees: i32,
    pub content_left: i32,
    pub content_top: i32,
    pub content_width: u32,
    pub content_height: u32,
    pub single_app_cropped: bool,
}

impl FrameGeometry {
    pub fn encoded_to_display(&self, ex: i32, ey: i32) -> (i32, i32) {
        let ew = self.encoded_width.max(1) as f64;
        let eh = self.encoded_height.max(1) as f64;
        let dw = self.display_width.max(1) as f64;
        let dh = self.display_height.max(1) as f64;

        let clamped_x = (ex.max(0) as f64).min(ew - 1.0);
        let clamped_y = (ey.max(0) as f64).min(eh - 1.0);

        let dx = ((clamped_x / ew) * dw).round() as i32;
        let dy = ((clamped_y / eh) * dh).round() as i32;
        (
            dx.clamp(0, self.display_width.saturating_sub(1) as i32),
            dy.clamp(0, self.display_height.saturating_sub(1) as i32),
        )
    }

    pub fn display_rect_to_encoded(&self, rect: &UiRect) -> Option<(u32, u32, u32, u32)> {
        if !rect.is_valid_area() || self.display_width == 0 || self.display_height == 0 {
            return None;
        }
        let scale_x = self.encoded_width as f64 / self.display_width as f64;
        let scale_y = self.encoded_height as f64 / self.display_height as f64;

        // Add 4px padding on each side so rounded edges/anti-aliased password glyphs are fully covered.
        let l = ((rect.left as f64 * scale_x).floor() as i32 - 4)
            .clamp(0, self.encoded_width as i32) as u32;
        let t = ((rect.top as f64 * scale_y).floor() as i32 - 4)
            .clamp(0, self.encoded_height as i32) as u32;
        let r = ((rect.right as f64 * scale_x).ceil() as i32 + 4)
            .clamp(0, self.encoded_width as i32) as u32;
        let b = ((rect.bottom as f64 * scale_y).ceil() as i32 + 4)
            .clamp(0, self.encoded_height as i32) as u32;

        if r <= l || b <= t {
            None
        } else {
            Some((l, t, r, b))
        }
    }
}

#[derive(Debug, Clone)]
pub struct SessionFrame {
    pub frame_id: u64,
    pub geometry: FrameGeometry,
    pub rgb_pixels: Vec<u8>,
    pub frame_hash: u64,
    pub is_black_or_secure: bool,
    pub black_reason: Option<String>,
}

/// Strict checked RGBA layout validation for padded direct byte buffers.
pub fn validate_rgba_layout(
    width: u32,
    height: u32,
    row_stride: u32,
    pixel_stride: u32,
    buf_len: usize,
) -> Result<usize, FrameError> {
    if width == 0
        || height == 0
        || width > MAX_INPUT_DIMENSION_PX
        || height > MAX_INPUT_DIMENSION_PX
    {
        return Err(FrameError::InvalidDimensions { width, height });
    }
    if pixel_stride < 4 {
        return Err(FrameError::InvalidPixelStride { pixel_stride });
    }
    let w = width as usize;
    let h = height as usize;
    let ps = pixel_stride as usize;
    let rs = row_stride as usize;

    let min_row_bytes = w.checked_mul(ps).ok_or(FrameError::Overflow)?;
    if rs < min_row_bytes {
        return Err(FrameError::RowStrideTooSmall {
            row_stride,
            min_row_bytes,
        });
    }
    let rows_before_last = h.checked_sub(1).ok_or(FrameError::Overflow)?;
    let prefix_bytes = rows_before_last
        .checked_mul(rs)
        .ok_or(FrameError::Overflow)?;
    let required = prefix_bytes
        .checked_add(min_row_bytes)
        .ok_or(FrameError::Overflow)?;
    if required > buf_len {
        return Err(FrameError::BufferTooSmall {
            required,
            actual: buf_len,
        });
    }
    Ok(required)
}

pub fn compute_downscaled_dims(width: u32, height: u32, max_edge: u32) -> (u32, u32) {
    let longest = width.max(height);
    if longest <= max_edge {
        return (width, height);
    }
    let scale = max_edge as f64 / longest as f64;
    let new_w = ((width as f64 * scale).round() as u32).max(1).min(max_edge);
    let new_h = ((height as f64 * scale).round() as u32).max(1).min(max_edge);
    (new_w, new_h)
}

fn detect_single_app_crop(width: u32, height: u32, meta: &FrameMetadata) -> bool {
    if meta.display_width == 0 || meta.display_height == 0 {
        return false;
    }
    // Explicit Android 14 MediaProjection.Callback onCapturedContentResize mismatch:
    if meta.content_left != 0 || meta.content_top != 0 {
        return true;
    }
    if meta.content_width > 0 && meta.content_height > 0 {
        let dw = meta.display_width;
        let dh = meta.display_height;
        let same_orient = (meta.content_width == dw && meta.content_height == dh)
            || (meta.content_width == dh && meta.content_height == dw);
        if !same_orient {
            let w_diff = (meta.content_width as i64 - dw as i64).abs();
            let h_diff = (meta.content_height as i64 - dh as i64).abs();
            // Allow minor system-bar inset delta (<8%), reject single-app partial window share.
            if w_diff * 100 > (dw as i64) * 8 || h_diff * 100 > (dh as i64) * 8 {
                return true;
            }
        }
    }
    // Also detect severe aspect-ratio divergence between capture and display.
    let cap_ratio = width as f64 / height.max(1) as f64;
    let disp_ratio = meta.display_width as f64 / meta.display_height.max(1) as f64;
    let inv_disp_ratio = meta.display_height as f64 / meta.display_width.max(1) as f64;
    let ratio_err = ((cap_ratio - disp_ratio).abs() / disp_ratio)
        .min((cap_ratio - inv_disp_ratio).abs() / inv_disp_ratio);
    ratio_err > 0.15
}

/// Processes a borrowed RGBA slice directly into a compact downscaled RGB8 frame.
/// Never clones the full input buffer.
pub fn ingest_rgba_slice(
    frame_id: u64,
    rgba: &[u8],
    width: u32,
    height: u32,
    row_stride: u32,
    pixel_stride: u32,
    meta: FrameMetadata,
) -> Result<SessionFrame, FrameError> {
    validate_rgba_layout(width, height, row_stride, pixel_stride, rgba.len())?;

    let (enc_w, enc_h) = compute_downscaled_dims(width, height, MAX_LONGEST_EDGE_PX);
    let total_pixels = (enc_w as usize)
        .checked_mul(enc_h as usize)
        .ok_or(FrameError::Overflow)?;
    let rgb_len = total_pixels.checked_mul(3).ok_or(FrameError::Overflow)?;
    let mut rgb = vec![0u8; rgb_len];

    let rs = row_stride as usize;
    let ps = pixel_stride as usize;
    let src_w = width as usize;
    let src_h = height as usize;
    let dst_w = enc_w as usize;
    let dst_h = enc_h as usize;

    let mut non_black_pixels: usize = 0;
    let mut non_zero_alpha: usize = 0;
    let mut max_channel: u8 = 0;
    let mut hash: u64 = 0xcbf29ce484222325;
    const FNV_PRIME: u64 = 0x100000001b3;

    for dy in 0..dst_h {
        let sy = (dy * src_h) / dst_h;
        let row_base = sy * rs;
        let dst_row_base = dy * dst_w * 3;
        for dx in 0..dst_w {
            let sx = (dx * src_w) / dst_w;
            let off = row_base + sx * ps;
            let r = rgba[off];
            let g = rgba[off + 1];
            let b = rgba[off + 2];
            let a = rgba[off + 3];

            let out_off = dst_row_base + dx * 3;
            rgb[out_off] = r;
            rgb[out_off + 1] = g;
            rgb[out_off + 2] = b;

            let mx = r.max(g).max(b);
            if mx > max_channel {
                max_channel = mx;
            }
            if mx > 4 {
                non_black_pixels += 1;
            }
            if a > 0 {
                non_zero_alpha += 1;
            }

            // Sample every 4th pixel on every 4th row for fast perceptual diff hash.
            if (dx & 3) == 0 && (dy & 3) == 0 {
                // Quantize slightly (top 6 bits) to ignore harmless 1-bit dithering jitter.
                for c in [r >> 2, g >> 2, b >> 2] {
                    hash ^= c as u64;
                    hash = hash.wrapping_mul(FNV_PRIME);
                }
            }
        }
    }

    let is_empty_alpha = non_zero_alpha == 0;
    let non_black_ratio_thousandths = non_black_pixels.saturating_mul(1000) / total_pixels.max(1);
    let is_black = max_channel <= 4 || non_black_ratio_thousandths < 2;
    let is_black_or_secure = is_empty_alpha || is_black;
    let black_reason = if is_empty_alpha {
        Some("Empty/transparent frame received (capture unavailable or protected)".to_string())
    } else if is_black {
        Some("Black or FLAG_SECURE protected screen detected".to_string())
    } else {
        None
    };

    let display_width = if meta.display_width > 0 {
        meta.display_width
    } else {
        width
    };
    let display_height = if meta.display_height > 0 {
        meta.display_height
    } else {
        height
    };
    let single_app_cropped = detect_single_app_crop(width, height, &meta);

    Ok(SessionFrame {
        frame_id,
        geometry: FrameGeometry {
            capture_width: width,
            capture_height: height,
            encoded_width: enc_w,
            encoded_height: enc_h,
            display_width,
            display_height,
            rotation_degrees: meta.rotation_degrees,
            content_left: meta.content_left,
            content_top: meta.content_top,
            content_width: if meta.content_width > 0 {
                meta.content_width
            } else {
                display_width
            },
            content_height: if meta.content_height > 0 {
                meta.content_height
            } else {
                display_height
            },
            single_app_cropped,
        },
        rgb_pixels: rgb,
        frame_hash: hash,
        is_black_or_secure,
        black_reason,
    })
}

impl SessionFrame {
    /// Masks sensitive node rects and HUD bounds to solid black BEFORE JPEG encoding.
    pub fn encode_masked_jpeg(
        &self,
        sensitive_display_rects: &[UiRect],
        hud_bounds: Option<UiRect>,
        quality: u8,
    ) -> Result<Vec<u8>, FrameError> {
        let mut work = self.rgb_pixels.clone();
        let w = self.geometry.encoded_width as usize;

        let mut rects_to_mask: Vec<UiRect> = sensitive_display_rects.to_vec();
        if let Some(hud) = hud_bounds {
            if hud.is_valid_area() {
                rects_to_mask.push(hud);
            }
        }

        for rect in &rects_to_mask {
            if let Some((l, t, r, b)) = self.geometry.display_rect_to_encoded(rect) {
                for y in t..b {
                    let row_start = (y as usize) * w * 3;
                    let start = row_start + (l as usize) * 3;
                    let end = row_start + (r as usize) * 3;
                    if end <= work.len() {
                        work[start..end].fill(0);
                    }
                }
            }
        }

        let mut jpeg_bytes = Vec::with_capacity(32 * 1024);
        let encoder = Encoder::new(&mut jpeg_bytes, quality.clamp(30, 95));
        encoder
            .encode(
                &work,
                self.geometry.encoded_width as u16,
                self.geometry.encoded_height as u16,
                ColorType::Rgb,
            )
            .map_err(|e| FrameError::EncodeFailed(e.to_string()))?;

        Ok(jpeg_bytes)
    }

    /// Helper used in tests to inspect masked pixel values before JPEG compression.
    pub fn apply_masks_to_rgb(
        &self,
        sensitive_display_rects: &[UiRect],
        hud_bounds: Option<UiRect>,
    ) -> Vec<u8> {
        let mut work = self.rgb_pixels.clone();
        let w = self.geometry.encoded_width as usize;
        for rect in sensitive_display_rects.iter().chain(hud_bounds.iter()) {
            if let Some((l, t, r, b)) = self.geometry.display_rect_to_encoded(rect) {
                for y in t..b {
                    let row_start = (y as usize) * w * 3;
                    let start = row_start + (l as usize) * 3;
                    let end = row_start + (r as usize) * 3;
                    if end <= work.len() {
                        work[start..end].fill(0);
                    }
                }
            }
        }
        work
    }
}

struct FrameStore {
    /// Single-slot per session: inserting a new frame overwrites & drops the previous frame.
    slots: HashMap<u64, SessionFrame>,
}

static FRAME_STORE: OnceLock<Mutex<FrameStore>> = OnceLock::new();
static NEXT_FRAME_ID: AtomicU64 = AtomicU64::new(1);
static ACTIVE_SESSION_ID: AtomicU64 = AtomicU64::new(0);

fn store() -> &'static Mutex<FrameStore> {
    FRAME_STORE.get_or_init(|| {
        Mutex::new(FrameStore {
            slots: HashMap::new(),
        })
    })
}

pub fn set_active_session_id(session_id: u64) {
    ACTIVE_SESSION_ID.store(session_id, Ordering::SeqCst);
}

pub fn active_session_id() -> u64 {
    ACTIVE_SESSION_ID.load(Ordering::SeqCst)
}

pub fn clear_active_session_if_matches(session_id: u64) {
    let _ = ACTIVE_SESSION_ID.compare_exchange(session_id, 0, Ordering::SeqCst, Ordering::SeqCst);
}

pub fn ingest_rgba_for_session(
    session_id: u64,
    rgba: &[u8],
    width: u32,
    height: u32,
    row_stride: u32,
    pixel_stride: u32,
    meta: FrameMetadata,
) -> Result<u64, FrameError> {
    if session_id == 0 {
        return Err(FrameError::NoActiveSession);
    }
    let frame_id = NEXT_FRAME_ID.fetch_add(1, Ordering::SeqCst);
    let processed = ingest_rgba_slice(frame_id, rgba, width, height, row_stride, pixel_stride, meta)?;
    let mut guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    guard.slots.insert(session_id, processed);
    Ok(frame_id)
}

pub fn get_session_frame(session_id: u64, expected_frame_id: u64) -> Option<SessionFrame> {
    let guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    guard
        .slots
        .get(&session_id)
        .filter(|f| f.frame_id == expected_frame_id)
        .cloned()
}

pub fn clear_session_frame(session_id: u64) {
    let mut guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(mut frame) = guard.slots.remove(&session_id) {
        frame.rgb_pixels.fill(0);
        frame.rgb_pixels.clear();
    }
    clear_active_session_if_matches(session_id);
}

pub fn has_session_frame(session_id: u64) -> bool {
    let guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    guard.slots.contains_key(&session_id)
}
