use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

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
    #[error("session stopped or frame epoch stale")]
    SessionStoppedOrStale,
    #[error("frame provenance missing or stale/duplicate timestamp")]
    StaleOrDuplicateFrame,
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
    pub content_visible: bool,
    pub geometry_verified: bool,
    pub display_id: i32,
    pub frame_generation: u64,
    pub frame_timestamp_ns: i64,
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
            content_visible: true,
            geometry_verified: true,
            display_id: 0,
            frame_generation: 0,
            frame_timestamp_ns: 0,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FrameGeometry {
    pub capture_width: u32,
    pub capture_height: u32,
    pub encoded_width: u32,
    pub encoded_height: u32,
    pub display_width: u32,
    pub display_height: u32,
    pub display_id: i32,
    pub rotation_degrees: i32,
    pub content_left: i32,
    pub content_top: i32,
    pub content_width: u32,
    pub content_height: u32,
    pub content_visible: bool,
    pub geometry_verified: bool,
    pub single_app_cropped: bool,
    pub geometry_reject_reason: Option<String>,
}

impl FrameGeometry {
    pub fn display_rect(&self) -> UiRect {
        UiRect {
            left: 0,
            top: 0,
            right: self.display_width as i32,
            bottom: self.display_height as i32,
        }
    }

    pub fn is_in_display_bounds(&self, x: i32, y: i32) -> bool {
        self.display_width > 0
            && self.display_height > 0
            && x >= 0
            && y >= 0
            && (x as u32) < self.display_width
            && (y as u32) < self.display_height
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

/// Categorizes why a frame triggered the dark/blank fail-closed pixel guard.
/// Note: pixel luminance is a fail-closed safeguard and cannot by itself definitively
/// identify Android `FLAG_SECURE` across all OEM compositors.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FrameDarkKind {
    None,
    EmptyAlpha,
    WholeDark,
    InteriorDark,
}

#[derive(Debug, Clone)]
pub struct SessionFrame {
    pub frame_id: u64,
    pub frame_generation: u64,
    pub frame_timestamp_ns: i64,
    pub geometry: FrameGeometry,
    pub rgb_pixels: Vec<u8>,
    pub frame_hash: u64,
    pub is_black_or_secure: bool,
    pub dark_kind: FrameDarkKind,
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

/// Strictly validates capture/display geometry without loose swapped-dimension heuristics.
/// Returns `Some(reason)` when the frame represents single-app cropped, invisible, rotated-mismatched,
/// or otherwise unverified capture geometry.
pub fn validate_capture_geometry(width: u32, height: u32, meta: &FrameMetadata) -> Option<String> {
    if !meta.content_visible {
        return Some(
            "Captured content is not visible (single-app/occluded MediaProjection). Pausing fail-closed."
                .to_string(),
        );
    }
    if !meta.geometry_verified {
        return Some(
            "Capture geometry is unverified; refusing to map coordinates until full default display is verified."
                .to_string(),
        );
    }
    if !matches!(meta.rotation_degrees, 0 | 90 | 180 | 270) {
        return Some(format!(
            "Unsupported display rotation {} degrees",
            meta.rotation_degrees
        ));
    }
    if meta.display_width == 0 || meta.display_height == 0 {
        return Some("Display dimensions missing or zero".to_string());
    }
    if meta.content_left != 0 || meta.content_top != 0 {
        return Some(format!(
            "Non-zero capture content offset ({}, {}) indicates cropped/partial window share",
            meta.content_left, meta.content_top
        ));
    }
    if meta.content_width == 0 || meta.content_height == 0 {
        return Some("Captured content dimensions missing or unverified".to_string());
    }

    let dw = meta.display_width;
    let dh = meta.display_height;

    // Strictly reject orientation mismatches (swapped width/height must NOT pass!).
    if dw != dh {
        let disp_landscape = dw > dh;
        if width != height && (width > height) != disp_landscape {
            return Some(format!(
                "Capture orientation ({width}x{height}) does not match display ({dw}x{dh})"
            ));
        }
        if meta.content_width != meta.content_height
            && (meta.content_width > meta.content_height) != disp_landscape
        {
            return Some(format!(
                "Captured content orientation ({}x{}) does not match display ({dw}x{dh})",
                meta.content_width, meta.content_height
            ));
        }
    }

    // Require content size to match full display within tight 2% tolerance (no partial/single-app share).
    let cw_diff = (meta.content_width as i64 - dw as i64).abs();
    let ch_diff = (meta.content_height as i64 - dh as i64).abs();
    if cw_diff * 100 > (dw as i64) * 2 || ch_diff * 100 > (dh as i64) * 2 {
        return Some(format!(
            "Captured content ({}x{}) differs from full display ({dw}x{dh}); single-app/partial share rejected",
            meta.content_width, meta.content_height
        ));
    }

    // Require captured surface aspect ratio to match display aspect ratio within 3%.
    let cap_ratio = width as f64 / height.max(1) as f64;
    let disp_ratio = dw as f64 / dh.max(1) as f64;
    let ratio_err = (cap_ratio - disp_ratio).abs() / disp_ratio;
    if ratio_err > 0.03 {
        return Some(format!(
            "Capture aspect ratio ({width}x{height}) diverges from display ({dw}x{dh})"
        ));
    }

    None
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

    // Exclude top/bottom system chrome bands (status bar + nav bar) and narrow side edges
    // when checking whether the application content surface is pure black (FLAG_SECURE).
    let content_y_start = (dst_h * 12) / 100;
    let content_y_end = (dst_h * 88) / 100;
    let content_x_start = (dst_w * 4) / 100;
    let content_x_end = (dst_w * 96) / 100;
    let check_interior = content_y_end > content_y_start && content_x_end > content_x_start;

    let mut non_black_pixels: usize = 0;
    let mut non_zero_alpha: usize = 0;
    let mut max_channel: u8 = 0;

    let mut interior_total: usize = 0;
    let mut interior_non_black: usize = 0;
    let mut interior_max_channel: u8 = 0;

    let mut hash: u64 = 0xcbf29ce484222325;
    const FNV_PRIME: u64 = 0x100000001b3;

    for dy in 0..dst_h {
        let sy = (dy * src_h) / dst_h;
        let row_base = sy * rs;
        let dst_row_base = dy * dst_w * 3;
        let in_y = check_interior && dy >= content_y_start && dy < content_y_end;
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

            if in_y && dx >= content_x_start && dx < content_x_end {
                interior_total += 1;
                if mx > interior_max_channel {
                    interior_max_channel = mx;
                }
                if mx > 4 {
                    interior_non_black += 1;
                }
            }

            // Sample every 4th pixel on every 4th row for fast perceptual diff hash.
            if (dx & 3) == 0 && (dy & 3) == 0 {
                for c in [r >> 2, g >> 2, b >> 2] {
                    hash ^= c as u64;
                    hash = hash.wrapping_mul(FNV_PRIME);
                }
            }
        }
    }

    let is_empty_alpha = non_zero_alpha == 0;
    let non_black_ratio_thousandths = non_black_pixels.saturating_mul(1000) / total_pixels.max(1);
    let is_whole_black = max_channel <= 4 || non_black_ratio_thousandths < 2;
    let is_interior_black = interior_total > 0
        && (interior_max_channel <= 4
            || (interior_non_black.saturating_mul(1000) / interior_total) < 3);

    let is_black_or_secure = is_empty_alpha || is_whole_black || is_interior_black;
    let dark_kind = if is_empty_alpha {
        FrameDarkKind::EmptyAlpha
    } else if is_whole_black {
        FrameDarkKind::WholeDark
    } else if is_interior_black {
        FrameDarkKind::InteriorDark
    } else {
        FrameDarkKind::None
    };
    // Note: pixel luminance is a fail-closed dark/blank screen heuristic and does not by itself
    // definitively prove or disprove Android compositor FLAG_SECURE state.
    let black_reason = match dark_kind {
        FrameDarkKind::EmptyAlpha => {
            Some("Empty/transparent frame received (capture unavailable or protected)".to_string())
        }
        FrameDarkKind::WholeDark => {
            Some("Dark or blank frame detected; pausing fail-closed".to_string())
        }
        FrameDarkKind::InteriorDark => Some(
            "Dark/blank application content region detected alongside visible system chrome; pausing fail-closed"
                .to_string(),
        ),
        FrameDarkKind::None => None,
    };

    let geometry_reject_reason = validate_capture_geometry(width, height, &meta);
    let single_app_cropped = geometry_reject_reason.is_some();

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

    Ok(SessionFrame {
        frame_id,
        frame_generation: meta.frame_generation,
        frame_timestamp_ns: meta.frame_timestamp_ns,
        geometry: FrameGeometry {
            capture_width: width,
            capture_height: height,
            encoded_width: enc_w,
            encoded_height: enc_h,
            display_width,
            display_height,
            display_id: meta.display_id,
            rotation_degrees: meta.rotation_degrees,
            content_left: meta.content_left,
            content_top: meta.content_top,
            content_width: meta.content_width,
            content_height: meta.content_height,
            content_visible: meta.content_visible,
            geometry_verified: meta.geometry_verified,
            single_app_cropped,
            geometry_reject_reason,
        },
        rgb_pixels: rgb,
        frame_hash: hash,
        is_black_or_secure,
        dark_kind,
        black_reason,
    })
}

/// Result of evaluating unmasked application content area and luminance after excluding
/// known overlays (HUD, IME, system bars, sensitive overlay rects) and system chrome bands.
/// Note: luminance checks are a fail-closed dark/blank content safeguard and cannot by themselves
/// definitively identify Android `FLAG_SECURE` across all OEM compositors.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ContentLuminanceAssessment {
    VisibleContent,
    InsufficientUnmaskedArea {
        unmasked_pixels: usize,
        total_content_pixels: usize,
    },
    DarkOrProtectedContent {
        max_channel: u8,
        non_black_thousandths: usize,
    },
}

impl SessionFrame {
    /// Evaluates the application content region AFTER excluding known overlays (HUD, IME, system
    /// bars, overlay mask rects) and typical top/bottom system chrome bands.
    /// Fails closed if too little unmasked app area remains or if the unmasked app pixels are dark.
    pub fn assess_app_content_excluding_overlays(
        &self,
        app_region: Option<UiRect>,
        excluded_display_rects: &[UiRect],
        hud_bounds: Option<UiRect>,
    ) -> ContentLuminanceAssessment {
        let ew = self.geometry.encoded_width;
        let eh = self.geometry.encoded_height;
        if ew == 0 || eh == 0 {
            return ContentLuminanceAssessment::InsufficientUnmaskedArea {
                unmasked_pixels: 0,
                total_content_pixels: 0,
            };
        }

        // System chrome exclusion band (top/bottom 12% for status/nav bars, side 4% edges).
        let chrome_l = (ew * 4) / 100;
        let chrome_r = (ew * 96) / 100;
        let chrome_t = (eh * 12) / 100;
        let chrome_b = (eh * 88) / 100;

        let display_area = (self.geometry.display_width as i64)
            .saturating_mul(self.geometry.display_height as i64);
        let use_app_region = app_region.filter(|r| {
            r.is_valid_area() && display_area > 0 && r.area().saturating_mul(100) / display_area >= 20
        });

        let (x0, y0, x1, y1) = if let Some(ref region) = use_app_region {
            if let Some((rl, rt, rr, rb)) = self.geometry.display_rect_to_encoded(region) {
                let il = rl.max(chrome_l);
                let ir = rr.min(chrome_r);
                let it = rt.max(chrome_t);
                let ib = rb.min(chrome_b);
                if ir > il && ib > it {
                    (il, it, ir, ib)
                } else {
                    (rl, rt, rr, rb)
                }
            } else {
                (chrome_l, chrome_t, chrome_r, chrome_b)
            }
        } else {
            (chrome_l, chrome_t, chrome_r, chrome_b)
        };

        if x1 <= x0 || y1 <= y0 {
            return ContentLuminanceAssessment::InsufficientUnmaskedArea {
                unmasked_pixels: 0,
                total_content_pixels: 0,
            };
        }

        // Convert all known overlays/masks + HUD into encoded pixel rects to exclude from scoring.
        let mut excluded: Vec<(u32, u32, u32, u32)> = Vec::new();
        for rect in excluded_display_rects {
            if let Some(m) = self.geometry.display_rect_to_encoded(rect) {
                excluded.push(m);
            }
        }
        if let Some(hud) = hud_bounds {
            if let Some(m) = self.geometry.display_rect_to_encoded(&hud) {
                excluded.push(m);
            }
        }

        let w = ew as usize;
        let mut total_content_pixels: usize = 0;
        let mut unmasked_pixels: usize = 0;
        let mut non_black_unmasked: usize = 0;
        let mut max_channel: u8 = 0;

        for y in y0..y1 {
            let row = (y as usize) * w * 3;
            for x in x0..x1 {
                total_content_pixels += 1;
                if excluded
                    .iter()
                    .any(|&(el, et, er, eb)| x >= el && x < er && y >= et && y < eb)
                {
                    continue;
                }
                let idx = row + (x as usize) * 3;
                if idx + 2 < self.rgb_pixels.len() {
                    unmasked_pixels += 1;
                    let mx = self.rgb_pixels[idx]
                        .max(self.rgb_pixels[idx + 1])
                        .max(self.rgb_pixels[idx + 2]);
                    if mx > max_channel {
                        max_channel = mx;
                    }
                    if mx > 4 {
                        non_black_unmasked += 1;
                    }
                }
            }
        }

        if total_content_pixels == 0
            || unmasked_pixels == 0
            || unmasked_pixels.saturating_mul(100) / total_content_pixels < 15
        {
            return ContentLuminanceAssessment::InsufficientUnmaskedArea {
                unmasked_pixels,
                total_content_pixels,
            };
        }

        let non_black_thousandths = non_black_unmasked.saturating_mul(1000) / unmasked_pixels;
        if max_channel <= 4 || non_black_thousandths < 3 {
            return ContentLuminanceAssessment::DarkOrProtectedContent {
                max_channel,
                non_black_thousandths,
            };
        }

        ContentLuminanceAssessment::VisibleContent
    }

    /// Checks whether a specific display rectangle is virtually dark in the captured RGB pixels.
    pub fn is_display_region_black(&self, display_rect: &UiRect) -> bool {
        !matches!(
            self.assess_app_content_excluding_overlays(Some(*display_rect), &[], None),
            ContentLuminanceAssessment::VisibleContent
        )
    }

    /// Masks sensitive node rects and HUD bounds to solid black BEFORE JPEG encoding.
    /// Avoids cloning `rgb_pixels` when no masks apply.
    pub fn encode_masked_jpeg(
        &self,
        sensitive_display_rects: &[UiRect],
        hud_bounds: Option<UiRect>,
        quality: u8,
    ) -> Result<Vec<u8>, FrameError> {
        let mut encoded_masks: Vec<(u32, u32, u32, u32)> = Vec::new();
        for rect in sensitive_display_rects {
            if let Some(m) = self.geometry.display_rect_to_encoded(rect) {
                encoded_masks.push(m);
            }
        }
        if let Some(hud) = hud_bounds {
            if let Some(m) = self.geometry.display_rect_to_encoded(&hud) {
                encoded_masks.push(m);
            }
        }

        let mut jpeg_bytes = Vec::with_capacity(32 * 1024);
        let encoder = Encoder::new(&mut jpeg_bytes, quality.clamp(30, 95));

        if encoded_masks.is_empty() {
            encoder
                .encode(
                    &self.rgb_pixels,
                    self.geometry.encoded_width as u16,
                    self.geometry.encoded_height as u16,
                    ColorType::Rgb,
                )
                .map_err(|e| FrameError::EncodeFailed(e.to_string()))?;
            return Ok(jpeg_bytes);
        }

        let mut work = self.rgb_pixels.clone();
        let w = self.geometry.encoded_width as usize;
        for (l, t, r, b) in encoded_masks {
            for y in t..b {
                let row_start = (y as usize) * w * 3;
                let start = row_start + (l as usize) * 3;
                let end = row_start + (r as usize) * 3;
                if end <= work.len() {
                    work[start..end].fill(0);
                }
            }
        }

        let res = encoder
            .encode(
                &work,
                self.geometry.encoded_width as u16,
                self.geometry.encoded_height as u16,
                ColorType::Rgb,
            )
            .map_err(|e| FrameError::EncodeFailed(e.to_string()));
        work.fill(0);
        res?;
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

struct SessionSlot {
    epoch: u64,
    stopped: bool,
    last_ingested_timestamp_ns: i64,
    last_ingested_generation: u64,
    frame: Option<Arc<SessionFrame>>,
}

struct FrameStore {
    /// Per-session lifecycle & single-slot frame storage.
    sessions: HashMap<u64, SessionSlot>,
}

static FRAME_STORE: OnceLock<Mutex<FrameStore>> = OnceLock::new();
static NEXT_FRAME_ID: AtomicU64 = AtomicU64::new(1);
static ACTIVE_SESSION_ID: AtomicU64 = AtomicU64::new(0);

fn store() -> &'static Mutex<FrameStore> {
    FRAME_STORE.get_or_init(|| {
        Mutex::new(FrameStore {
            sessions: HashMap::new(),
        })
    })
}

pub fn register_session_epoch(session_id: u64, epoch: u64) {
    let mut guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    guard.sessions.insert(
        session_id,
        SessionSlot {
            epoch,
            stopped: false,
            last_ingested_timestamp_ns: 0,
            last_ingested_generation: 0,
            frame: None,
        },
    );
    ACTIVE_SESSION_ID.store(session_id, Ordering::SeqCst);
}

pub fn mark_session_stopped(session_id: u64, new_epoch: u64) {
    let mut guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(slot) = guard.sessions.get_mut(&session_id) {
        slot.stopped = true;
        slot.epoch = new_epoch;
        if let Some(frame_arc) = slot.frame.take() {
            if let Ok(mut owned) = Arc::try_unwrap(frame_arc) {
                owned.rgb_pixels.fill(0);
                owned.rgb_pixels.clear();
            }
        }
    } else {
        guard.sessions.insert(
            session_id,
            SessionSlot {
                epoch: new_epoch,
                stopped: true,
                last_ingested_timestamp_ns: 0,
                last_ingested_generation: 0,
                frame: None,
            },
        );
    }
    let _ = ACTIVE_SESSION_ID.compare_exchange(session_id, 0, Ordering::SeqCst, Ordering::SeqCst);
}

pub fn unregister_session(session_id: u64) {
    let mut guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(mut slot) = guard.sessions.remove(&session_id) {
        if let Some(frame_arc) = slot.frame.take() {
            if let Ok(mut owned) = Arc::try_unwrap(frame_arc) {
                owned.rgb_pixels.fill(0);
                owned.rgb_pixels.clear();
            }
        }
    }
    let _ = ACTIVE_SESSION_ID.compare_exchange(session_id, 0, Ordering::SeqCst, Ordering::SeqCst);
}

pub fn active_session_id() -> u64 {
    ACTIVE_SESSION_ID.load(Ordering::SeqCst)
}

pub fn active_session_epoch(session_id: u64) -> Option<u64> {
    let guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    guard
        .sessions
        .get(&session_id)
        .filter(|s| !s.stopped)
        .map(|s| s.epoch)
}

/// Atomically validates `(session_id, expected_epoch, !stopped)` before downscaling and again
/// under the frame store lock before publishing so late frames after `stop()` are always rejected.
pub fn ingest_rgba_for_session_epoch(
    session_id: u64,
    expected_epoch: Option<u64>,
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

    // Fast pre-check under lock to avoid wasting CPU downscaling for a stopped/stale session.
    {
        let guard = store()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let Some(slot) = guard.sessions.get(&session_id) else {
            return Err(FrameError::NoActiveSession);
        };
        if slot.stopped || expected_epoch.is_some_and(|e| slot.epoch != e) {
            return Err(FrameError::SessionStoppedOrStale);
        }
        if meta.frame_timestamp_ns > 0 {
            if meta.frame_generation == 0
                || meta.frame_timestamp_ns <= slot.last_ingested_timestamp_ns
                || meta.frame_generation <= slot.last_ingested_generation
            {
                return Err(FrameError::StaleOrDuplicateFrame);
            }
        }
    }

    let frame_id = NEXT_FRAME_ID.fetch_add(1, Ordering::SeqCst);
    let mut processed =
        ingest_rgba_slice(frame_id, rgba, width, height, row_stride, pixel_stride, meta)?;

    // Atomic publish check under the frame store mutex.
    let mut guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let Some(slot) = guard.sessions.get_mut(&session_id) else {
        processed.rgb_pixels.fill(0);
        return Err(FrameError::NoActiveSession);
    };
    if slot.stopped || expected_epoch.is_some_and(|e| slot.epoch != e) {
        processed.rgb_pixels.fill(0);
        return Err(FrameError::SessionStoppedOrStale);
    }
    if meta.frame_timestamp_ns > 0 {
        if meta.frame_generation == 0
            || meta.frame_timestamp_ns <= slot.last_ingested_timestamp_ns
            || meta.frame_generation <= slot.last_ingested_generation
        {
            processed.rgb_pixels.fill(0);
            return Err(FrameError::StaleOrDuplicateFrame);
        }
        slot.last_ingested_timestamp_ns = meta.frame_timestamp_ns;
        slot.last_ingested_generation = meta.frame_generation;
    }
    slot.frame = Some(Arc::new(processed));
    Ok(frame_id)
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
    ingest_rgba_for_session_epoch(
        session_id,
        None,
        rgba,
        width,
        height,
        row_stride,
        pixel_stride,
        meta,
    )
}

pub fn get_session_frame(session_id: u64, expected_frame_id: u64) -> Option<Arc<SessionFrame>> {
    let guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    guard
        .sessions
        .get(&session_id)
        .filter(|slot| !slot.stopped)
        .and_then(|slot| slot.frame.as_ref())
        .filter(|f| f.frame_id == expected_frame_id)
        .cloned()
}

pub fn clear_session_frame(session_id: u64) {
    let mut guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(slot) = guard.sessions.get_mut(&session_id) {
        if let Some(frame_arc) = slot.frame.take() {
            if let Ok(mut owned) = Arc::try_unwrap(frame_arc) {
                owned.rgb_pixels.fill(0);
                owned.rgb_pixels.clear();
            }
        }
    }
}

pub fn has_session_frame(session_id: u64) -> bool {
    let guard = store()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    guard
        .sessions
        .get(&session_id)
        .is_some_and(|slot| !slot.stopped && slot.frame.is_some())
}
