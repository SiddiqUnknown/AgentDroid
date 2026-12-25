use std::collections::HashSet;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

use crate::brain::AgentAction;
use crate::frame::FrameGeometry;
use crate::tree::{
    contains_sensitive_keyword, contains_token_or_phrase, is_node_inside_hud, is_raw_node_sensitive,
    is_self_package, short_class_name, RawUiNode, UiRect, UiSnapshot, UiWindowKind,
};

pub const DEFAULT_CONFIRM_TTL_MS: u64 = 30_000;
const MAX_TARGET_BOUNDS_DRIFT_PX: i32 = 24;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ConfirmationRequest {
    pub confirm_id: String,
    pub action_id: String,
    pub summary: String,
    pub reason: String,
    pub risk_category: String,
}

/// Complete binding for an executable action (normal or confirmed), passed to Android and
/// re-verified against live UI + display geometry right before any OS side effect.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ActionTargetBinding {
    pub session_id: u64,
    pub epoch: u64,
    pub snapshot_id: u64,
    pub window_id: i32,
    pub display_id: i32,
    pub package_name: String,
    pub display_width: u32,
    pub display_height: u32,
    pub rotation_degrees: i32,
    pub node_id: Option<String>,
    pub view_id: String,
    pub class_name: String,
    pub label: String,
    pub ancestor_signature: String,
    pub risk_category: String,
    pub bounds: Option<UiRect>,
    pub require_editable: bool,
    pub prefer_node_click: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SafetyDecision {
    Allow,
    RequireConfirmation {
        summary: String,
        reason: String,
        risk_category: String,
        target_fingerprint: TargetFingerprint,
    },
    PauseForManualInput {
        reason: String,
    },
    Block {
        reason: String,
    },
}

/// Captures BOTH the effective target node AND the risk-triggering control (with window/display/
/// package/ancestor/bounds/risk category) so confirmation approval rejects semantic swaps even when
/// a child sublabel at the same coordinates stays identical.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TargetFingerprint {
    pub node_id: Option<String>,
    pub coords: Option<(i32, i32)>,
    pub expected_window_id: Option<i32>,
    pub expected_display_id: Option<i32>,
    pub expected_bounds: Option<UiRect>,
    pub expected_label: Option<String>,
    pub expected_view_id: Option<String>,
    pub expected_class_name: Option<String>,
    pub expected_package: Option<String>,
    pub expected_ancestor_signature: Option<String>,
    pub risk_category: String,
    pub trigger_keyword: Option<String>,
    pub trigger_label: Option<String>,
    pub trigger_view_id: Option<String>,
    pub trigger_class_name: Option<String>,
    pub trigger_bounds: Option<UiRect>,
    pub trigger_window_id: Option<i32>,
    pub trigger_display_id: Option<i32>,
    pub trigger_package: Option<String>,
    pub trigger_ancestor_signature: Option<String>,
    pub snapshot_tree_hash: u64,
}

#[derive(Debug, Clone)]
pub struct PendingConfirmation {
    pub confirm_id: String,
    pub session_id: u64,
    pub epoch: u64,
    pub snapshot_id: u64,
    pub action_id: String,
    pub action: AgentAction,
    pub summary: String,
    pub risk_category: String,
    pub target_fingerprint: TargetFingerprint,
    pub target_binding: ActionTargetBinding,
    pub created_at: Instant,
    pub ttl: Duration,
}

static CONFIRM_SEQ: AtomicU64 = AtomicU64::new(1);

pub fn generate_confirm_id(session_id: u64, epoch: u64, snapshot_id: u64) -> String {
    let seq = CONFIRM_SEQ.fetch_add(1, Ordering::SeqCst);
    let mix = (session_id.wrapping_mul(0x9E37_79B9_7F4A_7C15))
        ^ (epoch.wrapping_mul(0xBF58_476D_1CE4_E5B9))
        ^ (snapshot_id.wrapping_mul(0x94D0_49BB_1331_11EB))
        ^ seq;
    format!("cfm-{session_id}-{epoch}-{seq}-{:08x}", (mix as u32))
}

struct RiskRule {
    category: &'static str,
    keywords: &'static [&'static str],
}

const RISK_RULES: &[RiskRule] = &[
    RiskRule {
        category: "payment_or_purchase",
        keywords: &[
            "pay",
            "pay now",
            "payment",
            "transfer",
            "buy",
            "buy now",
            "purchase",
            "checkout",
            "check out",
            "place order",
            "confirm payment",
            "complete payment",
            "bayar",
            "bayar sekarang",
            "pembayaran",
            "konfirmasi pembayaran",
            "lanjutkan pembayaran",
            "beli",
            "beli sekarang",
            "buat pesanan",
            "top up",
            "topup",
            "withdraw",
            "tarik saldo",
        ],
    },
    RiskRule {
        category: "send_or_submit",
        keywords: &[
            "send",
            "submit",
            "post",
            "publish",
            "kirim",
            "kirimkan",
            "unggah",
            "terbitkan",
            "confirm",
            "konfirmasi",
            "authorize",
            "otorisasi",
            "approve",
            "setujui",
        ],
    },
    RiskRule {
        category: "destructive_action",
        keywords: &[
            "delete",
            "remove",
            "erase",
            "wipe",
            "uninstall",
            "factory reset",
            "reset device",
            "reset all",
            "hapus",
            "buang",
            "copot",
            "copot pemasangan",
            "uninstal",
            "reset pabrik",
            "setel ulang pabrik",
            "kembalikan ke setelan pabrik",
            "format",
            "revoke",
            "deactivate",
            "close account",
            "tutup akun",
            "hapus akun",
        ],
    },
];

pub fn match_risk_keyword(text: &str) -> Option<(&'static str, &'static str)> {
    let lower = text.to_lowercase();
    for rule in RISK_RULES {
        for kw in rule.keywords {
            if contains_token_or_phrase(&lower, kw) {
                return Some((rule.category, kw));
            }
        }
    }
    None
}

fn node_primary_label(node: &RawUiNode) -> String {
    let t = node.text.trim();
    if !t.is_empty() {
        t.to_string()
    } else {
        node.content_desc.trim().to_string()
    }
}

fn node_combined_label(node: &RawUiNode) -> String {
    let id_tail = node.view_id.rsplit('/').next().unwrap_or(&node.view_id);
    format!("{} {} {}", node.text, node.content_desc, id_tail)
}

fn point_hits_hud(x: i32, y: i32, hud_bounds: Option<UiRect>) -> bool {
    hud_bounds.is_some_and(|hud| hud.contains_point(x, y))
}

fn check_self_or_hud_coords(
    x: i32,
    y: i32,
    snapshot: &UiSnapshot,
) -> Option<String> {
    if point_hits_hud(x, y, snapshot.hud_bounds) {
        return Some("Blocked action targeting AgentDroid HUD overlay".to_string());
    }
    for hit in snapshot.hit_test_raw(x, y) {
        if is_self_package(&hit.package_name, &snapshot.self_package)
            || is_node_inside_hud(&hit.bounds, snapshot.hud_bounds)
        {
            return Some(format!(
                "Blocked action targeting AgentDroid app package ({})",
                snapshot.self_package
            ));
        }
    }
    None
}

fn sample_segment_points(start_x: i32, start_y: i32, end_x: i32, end_y: i32) -> Vec<(i32, i32)> {
    let dx = (end_x - start_x) as f64;
    let dy = (end_y - start_y) as f64;
    let dist = (dx * dx + dy * dy).sqrt();
    let steps = ((dist / 20.0).ceil() as usize).clamp(16, 128);
    let mut pts = Vec::with_capacity(steps + 1);
    for i in 0..=steps {
        let t = i as f64 / steps as f64;
        let x = (start_x as f64 + dx * t).round() as i32;
        let y = (start_y as f64 + dy * t).round() as i32;
        pts.push((x, y));
    }
    pts
}

fn should_expand_descendants(
    snapshot: &UiSnapshot,
    node: &RawUiNode,
    hits: &[&RawUiNode],
) -> bool {
    if node.scrollable {
        return false;
    }
    let is_interactive = node.clickable || node.editable;
    // Do not expand descendants of layout containers wrapping deeper hit nodes (prevents pulling
    // unrelated siblings like OTP toggles into context), while still checking children of a
    // tight clickable wrapper or edge-tapped leaf container.
    !hits.iter().any(|d| {
        d.index != node.index
            && snapshot.is_descendant_of(d.index, node.index)
            && (!is_interactive || d.clickable || d.editable || d.scrollable)
    })
}

fn collect_context_for_point<'a>(snapshot: &'a UiSnapshot, x: i32, y: i32) -> Vec<&'a RawUiNode> {
    let hits = snapshot.hit_test_raw(x, y);
    let mut ctx = Vec::new();
    let mut seen = HashSet::new();
    for hit in hits.iter().copied().take(4) {
        for ancestor in snapshot.ancestor_nodes(hit.index, 4) {
            if seen.insert(ancestor.index) {
                ctx.push(ancestor);
            }
        }
        if should_expand_descendants(snapshot, hit, &hits) {
            for desc in snapshot.related_context_nodes(hit.index, 0, 16) {
                if seen.insert(desc.index) {
                    ctx.push(desc);
                }
            }
        }
    }
    ctx
}

fn collect_target_node_context<'a>(
    snapshot: &'a UiSnapshot,
    target_index: u32,
    point: Option<(i32, i32)>,
    max_ancestors: usize,
    max_descendants: usize,
) -> Vec<&'a RawUiNode> {
    let mut ctx = Vec::new();
    let mut seen = HashSet::new();
    let hits = point
        .map(|(x, y)| snapshot.hit_test_raw(x, y))
        .unwrap_or_default();

    if let Some(target) = snapshot.raw_node(target_index) {
        for ancestor in snapshot.ancestor_nodes(target_index, max_ancestors) {
            if seen.insert(ancestor.index) {
                ctx.push(ancestor);
            }
        }
        if should_expand_descendants(snapshot, target, &hits) {
            for desc in snapshot.related_context_nodes(target_index, 0, max_descendants) {
                if seen.insert(desc.index) {
                    ctx.push(desc);
                }
            }
        }
    }
    if let Some((x, y)) = point {
        for extra in collect_context_for_point(snapshot, x, y) {
            if seen.insert(extra.index) {
                ctx.push(extra);
            }
        }
    }
    ctx
}

struct RiskHit<'a> {
    category: &'static str,
    keyword: &'static str,
    display_label: String,
    trigger_node: &'a RawUiNode,
}

fn inspect_nodes_for_sensitivity_or_risk<'a>(
    snapshot: &UiSnapshot,
    nodes: &[&'a RawUiNode],
) -> (Option<String>, Option<RiskHit<'a>>) {
    for node in nodes {
        if snapshot.is_node_effectively_sensitive(node.index) || is_raw_node_sensitive(node) {
            let reason = if node.window_kind != UiWindowKind::Application {
                "STEP:SENSITIVE_OVERLAY Target overlaps a system, IME, or overlay window; pausing for manual input."
            } else {
                "STEP:SENSITIVE_TARGET Target involves a password, OTP, PIN, or sensitive credential field; pausing for manual input."
            };
            return (Some(reason.to_string()), None);
        }
    }
    for node in nodes {
        let combined = node_combined_label(node);
        if let Some((cat, kw)) = match_risk_keyword(&combined) {
            let display = if !node.text.trim().is_empty() {
                node.text.trim().to_string()
            } else if !node.content_desc.trim().is_empty() {
                node.content_desc.trim().to_string()
            } else {
                kw.to_string()
            };
            return (
                None,
                Some(RiskHit {
                    category: cat,
                    keyword: kw,
                    display_label: display,
                    trigger_node: node,
                }),
            );
        }
    }
    (None, None)
}

fn build_fingerprint(
    snapshot: &UiSnapshot,
    node_id: Option<String>,
    coords: Option<(i32, i32)>,
    primary: Option<&RawUiNode>,
    risk_category: &str,
    risk_hit: Option<&RiskHit<'_>>,
) -> TargetFingerprint {
    let trigger = risk_hit.map(|r| r.trigger_node);
    TargetFingerprint {
        node_id,
        coords,
        expected_window_id: primary.map(|n| n.window_id),
        expected_display_id: primary.map(|n| n.display_id),
        expected_bounds: primary.map(|n| n.bounds),
        expected_label: primary.map(node_primary_label),
        expected_view_id: primary.map(|n| n.view_id.clone()),
        expected_class_name: primary.map(|n| short_class_name(&n.class_name)),
        expected_package: primary.map(|n| n.package_name.clone()),
        expected_ancestor_signature: primary.map(|n| snapshot.ancestor_signature(n.index)),
        risk_category: risk_category.to_string(),
        trigger_keyword: risk_hit.map(|r| r.keyword.to_string()),
        trigger_label: trigger.map(node_primary_label),
        trigger_view_id: trigger.map(|n| n.view_id.clone()),
        trigger_class_name: trigger.map(|n| short_class_name(&n.class_name)),
        trigger_bounds: trigger.map(|n| n.bounds),
        trigger_window_id: trigger.map(|n| n.window_id),
        trigger_display_id: trigger.map(|n| n.display_id),
        trigger_package: trigger.map(|n| n.package_name.clone()),
        trigger_ancestor_signature: trigger.map(|n| snapshot.ancestor_signature(n.index)),
        snapshot_tree_hash: snapshot.tree_hash,
    }
}

/// Builds the full `ActionTargetBinding` sent to Android and verified right before side effects.
pub fn build_action_target_binding(
    session_id: u64,
    epoch: u64,
    action: &AgentAction,
    snapshot: &UiSnapshot,
    geom: &FrameGeometry,
    risk_category: &str,
) -> ActionTargetBinding {
    let (primary, node_id, require_editable, prefer_node_click): (
        Option<&RawUiNode>,
        Option<String>,
        bool,
        bool,
    ) = match action {
        AgentAction::TapNode { node_id, .. } => {
            let p = snapshot
                .find_by_id(node_id)
                .and_then(|pr| snapshot.raw_node(pr.raw_index));
            (p, Some(node_id.clone()), false, true)
        }
        AgentAction::Tap { x, y } | AgentAction::LongPress { x, y, .. } => {
            let hits = snapshot.hit_test_raw(*x, *y);
            (hits.first().copied(), None, false, false)
        }
        AgentAction::TypeText {
            node_id,
            target_x,
            target_y,
            ..
        } => {
            let p = if let Some(nid) = node_id {
                snapshot
                    .find_by_id(nid)
                    .and_then(|pr| snapshot.raw_node(pr.raw_index))
            } else if let (Some(x), Some(y)) = (target_x, target_y) {
                snapshot
                    .hit_test_raw(*x, *y)
                    .into_iter()
                    .find(|n| n.editable && n.visible)
            } else {
                snapshot
                    .raw_nodes
                    .iter()
                    .find(|n| n.visible && n.editable && n.focused)
            };
            (p, node_id.clone(), true, false)
        }
        AgentAction::Swipe { start_x, start_y, .. }
        | AgentAction::Scroll { start_x, start_y, .. } => {
            let hits = snapshot.hit_test_raw(*start_x, *start_y);
            (hits.first().copied(), None, false, false)
        }
        _ => (None, None, false, false),
    };

    let active_pkg = primary
        .map(|n| n.package_name.clone())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| snapshot.meta.active_package.clone());
    let win_id = primary
        .map(|n| n.window_id)
        .unwrap_or(snapshot.meta.active_window_id);
    let disp_id = primary
        .map(|n| n.display_id)
        .unwrap_or(geom.display_id);

    ActionTargetBinding {
        session_id,
        epoch,
        snapshot_id: snapshot.snapshot_id,
        window_id: win_id,
        display_id: disp_id,
        package_name: active_pkg,
        display_width: geom.display_width,
        display_height: geom.display_height,
        rotation_degrees: geom.rotation_degrees,
        node_id,
        view_id: primary.map(|n| n.view_id.clone()).unwrap_or_default(),
        class_name: primary
            .map(|n| short_class_name(&n.class_name))
            .unwrap_or_default(),
        label: primary.map(node_primary_label).unwrap_or_default(),
        ancestor_signature: primary
            .map(|n| snapshot.ancestor_signature(n.index))
            .unwrap_or_default(),
        risk_category: risk_category.to_string(),
        bounds: primary.map(|n| n.bounds),
        require_editable,
        prefer_node_click,
    }
}

fn evaluate_gesture_trajectory(
    verb: &str,
    start_x: i32,
    start_y: i32,
    end_x: i32,
    end_y: i32,
    snapshot: &UiSnapshot,
    geom: Option<&FrameGeometry>,
) -> SafetyDecision {
    if let Some(g) = geom {
        if !g.is_in_display_bounds(start_x, start_y) || !g.is_in_display_bounds(end_x, end_y) {
            return SafetyDecision::Block {
                reason: format!(
                    "{verb} trajectory ({start_x},{start_y})->({end_x},{end_y}) falls outside display {}x{}",
                    g.display_width, g.display_height
                ),
            };
        }
    } else if start_x < 0 || start_y < 0 || end_x < 0 || end_y < 0 {
        return SafetyDecision::Block {
            reason: format!("{verb} trajectory has negative coordinates"),
        };
    }

    // 1. Bind full gesture segment strictly inside the verified active target window.
    if snapshot.meta.active_window_id < 0
        || snapshot.meta.active_display_id < 0
        || snapshot.meta.active_package.trim().is_empty()
    {
        return SafetyDecision::Block {
            reason: format!("{verb} blocked: missing verified active target window metadata"),
        };
    }
    if let Some(g) = geom {
        if snapshot.meta.active_display_id != g.display_id {
            return SafetyDecision::Block {
                reason: format!(
                    "{verb} blocked: active window displayId ({}) != display ({})",
                    snapshot.meta.active_display_id, g.display_id
                ),
            };
        }
    }
    let Some(win_bounds) = snapshot.active_window_bounds else {
        return SafetyDecision::Block {
            reason: format!("{verb} blocked: active target window bounds unavailable"),
        };
    };
    if !win_bounds.contains_point(start_x, start_y) || !win_bounds.contains_point(end_x, end_y) {
        return SafetyDecision::Block {
            reason: format!(
                "{verb} trajectory ({start_x},{start_y})->({end_x},{end_y}) leaves active target window bounds ({},{},{},{})",
                win_bounds.left, win_bounds.top, win_bounds.right, win_bounds.bottom
            ),
        };
    }

    // 2. Exact segment intersection against HUD and self-package nodes (including between anchors).
    if snapshot
        .hud_bounds
        .is_some_and(|hud| hud.intersects_segment(start_x, start_y, end_x, end_y))
    {
        return SafetyDecision::Block {
            reason: format!("{verb} trajectory intersects AgentDroid HUD bounds"),
        };
    }
    for node in &snapshot.raw_nodes {
        if node.visible
            && is_self_package(&node.package_name, &snapshot.self_package)
            && node.bounds.intersects_segment(start_x, start_y, end_x, end_y)
        {
            return SafetyDecision::Block {
                reason: format!(
                    "{verb} trajectory intersects AgentDroid self window ({})",
                    snapshot.self_package
                ),
            };
        }
    }

    // 3. Exact segment intersection against foreign windows & overlays (including between anchors).
    for ov in &snapshot.meta.sensitive_overlay_rects {
        if ov.intersects_segment(start_x, start_y, end_x, end_y) {
            return SafetyDecision::Block {
                reason: format!(
                    "{verb} trajectory intersects sensitive/system overlay ({},{},{},{})",
                    ov.left, ov.top, ov.right, ov.bottom
                ),
            };
        }
    }
    for fw in &snapshot.meta.foreign_window_rects {
        if fw.intersects_segment(start_x, start_y, end_x, end_y) {
            return SafetyDecision::Block {
                reason: format!(
                    "{verb} trajectory intersects foreign window ({},{},{},{})",
                    fw.left, fw.top, fw.right, fw.bottom
                ),
            };
        }
    }
    for node in &snapshot.raw_nodes {
        if !node.visible || !node.bounds.is_valid_area() {
            continue;
        }
        let same_target_win = node.window_kind == UiWindowKind::Application
            && node.window_id == snapshot.meta.active_window_id
            && node.display_id == snapshot.meta.active_display_id
            && node
                .package_name
                .eq_ignore_ascii_case(&snapshot.meta.active_package);
        if !same_target_win
            && (node.window_kind != UiWindowKind::Application
                || node.window_layer >= snapshot.active_window_layer)
            && node.bounds.intersects_segment(start_x, start_y, end_x, end_y)
        {
            return SafetyDecision::Block {
                reason: format!(
                    "{verb} trajectory crosses foreign window/overlay `{}` (kind={:?}, win={})",
                    node.package_name, node.window_kind, node.window_id
                ),
            };
        }
    }

    let mid_x = start_x.saturating_add((end_x - start_x) / 2);
    let mid_y = start_y.saturating_add((end_y - start_y) / 2);
    let points = sample_segment_points(start_x, start_y, end_x, end_y);
    for &(px, py) in [(start_x, start_y), (mid_x, mid_y), (end_x, end_y)]
        .iter()
        .chain(points.iter())
    {
        if let Some(reason) = check_self_or_hud_coords(px, py, snapshot) {
            return SafetyDecision::Block { reason };
        }
        if let Some(top) = snapshot.hit_test_raw(px, py).first().copied() {
            if top.window_kind != UiWindowKind::Application
                || top.window_id != snapshot.meta.active_window_id
                || top.display_id != snapshot.meta.active_display_id
                || !top
                    .package_name
                    .eq_ignore_ascii_case(&snapshot.meta.active_package)
            {
                return SafetyDecision::Block {
                    reason: format!(
                        "{verb} trajectory hits foreign window/overlay `{}` at ({px},{py})",
                        top.package_name
                    ),
                };
            }
        }
    }

    // Check start and end endpoints for sensitive fields or risky interactive controls,
    // and check interior points for risky clickable/slider controls crossed by the gesture.
    let mut endpoint_ctx = Vec::new();
    let mut seen = HashSet::new();
    for &(px, py) in &[(start_x, start_y), (end_x, end_y)] {
        for n in collect_context_for_point(snapshot, px, py) {
            if seen.insert(n.index) {
                endpoint_ctx.push(n);
            }
        }
    }
    let (sens, risk) = inspect_nodes_for_sensitivity_or_risk(snapshot, &endpoint_ctx);
    if let Some(reason) = sens {
        return SafetyDecision::PauseForManualInput { reason };
    }
    if let Some(hit) = risk {
        let primary = snapshot.hit_test_raw(start_x, start_y).into_iter().next();
        return SafetyDecision::RequireConfirmation {
            summary: format!(
                "{verb} across \"{}\" ({start_x},{start_y})->({end_x},{end_y})",
                hit.display_label
            ),
            reason: format!(
                "{verb} trajectory touches high-risk control `{}` ({})",
                hit.keyword, hit.category
            ),
            risk_category: hit.category.to_string(),
            target_fingerprint: build_fingerprint(
                snapshot,
                None,
                Some((start_x, start_y)),
                primary,
                hit.category,
                Some(&hit),
            ),
        };
    }

    // Also inspect intermediate points along the gesture path for risky interactive controls
    // (e.g. "Slide to pay" / "Swipe to delete").
    for &(px, py) in points.iter().skip(1).take(points.len().saturating_sub(2)) {
        for node in snapshot.hit_test_raw(px, py) {
            if !node.clickable && !node.scrollable && !node.editable {
                continue;
            }
            if snapshot.is_node_effectively_sensitive(node.index) {
                return SafetyDecision::PauseForManualInput {
                    reason: "STEP:SENSITIVE_GESTURE Gesture trajectory crosses a sensitive credential control.".to_string(),
                };
            }
            let combined = node_combined_label(node);
            if let Some((cat, kw)) = match_risk_keyword(&combined) {
                let display = node_primary_label(node);
                let display = if display.is_empty() {
                    kw.to_string()
                } else {
                    display
                };
                let hit = RiskHit {
                    category: cat,
                    keyword: kw,
                    display_label: display.clone(),
                    trigger_node: node,
                };
                return SafetyDecision::RequireConfirmation {
                    summary: format!(
                        "{verb} across \"{display}\" ({start_x},{start_y})->({end_x},{end_y})"
                    ),
                    reason: format!(
                        "{verb} path crosses high-risk interactive control `{kw}` ({cat})"
                    ),
                    risk_category: cat.to_string(),
                    target_fingerprint: build_fingerprint(
                        snapshot,
                        None,
                        Some((px, py)),
                        Some(node),
                        cat,
                        Some(&hit),
                    ),
                };
            }
        }
    }

    SafetyDecision::Allow
}

pub fn evaluate_action(action: &AgentAction, snapshot: &UiSnapshot) -> SafetyDecision {
    evaluate_action_with_geometry(action, snapshot, None)
}

/// Evaluates an action deterministically against the current UI snapshot, optional display geometry,
/// HUD bounds, self-package, sensitive fields, EN/ID risk rules, and fail-closed untagged targets.
pub fn evaluate_action_with_geometry(
    action: &AgentAction,
    snapshot: &UiSnapshot,
    geom: Option<&FrameGeometry>,
) -> SafetyDecision {
    if let Some(ref protected) = snapshot.protected_reason {
        if !matches!(action, AgentAction::Done { .. } | AgentAction::Wait { .. }) {
            return SafetyDecision::PauseForManualInput {
                reason: protected.clone(),
            };
        }
    }

    match action {
        AgentAction::Done { .. } | AgentAction::Wait { .. } | AgentAction::GlobalAction { .. } => {
            SafetyDecision::Allow
        }
        AgentAction::OpenApp { package_name } => {
            if is_self_package(package_name, &snapshot.self_package) {
                return SafetyDecision::Block {
                    reason: format!(
                        "Blocked open_app targeting AgentDroid itself ({})",
                        snapshot.self_package
                    ),
                };
            }
            SafetyDecision::Allow
        }
        AgentAction::Swipe {
            start_x,
            start_y,
            end_x,
            end_y,
            ..
        } => evaluate_gesture_trajectory("Swipe", *start_x, *start_y, *end_x, *end_y, snapshot, geom),
        AgentAction::Scroll {
            start_x,
            start_y,
            end_x,
            end_y,
            ..
        } => evaluate_gesture_trajectory("Scroll", *start_x, *start_y, *end_x, *end_y, snapshot, geom),
        AgentAction::TapNode { node_id, x, y } => {
            if let Some(g) = geom {
                if !g.is_in_display_bounds(*x, *y) {
                    return SafetyDecision::Block {
                        reason: format!("TapNode ({x},{y}) outside display {}x{}", g.display_width, g.display_height),
                    };
                }
            }
            if let Some(reason) = check_self_or_hud_coords(*x, *y, snapshot) {
                return SafetyDecision::Block { reason };
            }
            let Some(pruned) = snapshot.find_by_id(node_id) else {
                return SafetyDecision::Block {
                    reason: format!("Target node {node_id} not found in current snapshot"),
                };
            };
            let Some(primary) = snapshot.raw_node(pruned.raw_index) else {
                return SafetyDecision::Block {
                    reason: format!("Target raw node {node_id} missing from snapshot"),
                };
            };
            if primary.window_kind != UiWindowKind::Application {
                return SafetyDecision::PauseForManualInput {
                    reason: "STEP:NON_APP_NODE Refusing to tap non-application system/IME/overlay node.".to_string(),
                };
            }

            let context = collect_target_node_context(snapshot, pruned.raw_index, Some((*x, *y)), 4, 16);
            let (sens, risk) = inspect_nodes_for_sensitivity_or_risk(snapshot, &context);
            if let Some(reason) = sens {
                return SafetyDecision::PauseForManualInput { reason };
            }
            if let Some(hit) = risk {
                return SafetyDecision::RequireConfirmation {
                    summary: format!("Tap \"{}\" ({node_id})", hit.display_label),
                    reason: format!(
                        "Matched high-risk control keyword `{}` ({})",
                        hit.keyword, hit.category
                    ),
                    risk_category: hit.category.to_string(),
                    target_fingerprint: build_fingerprint(
                        snapshot,
                        Some(node_id.clone()),
                        Some((*x, *y)),
                        Some(primary),
                        hit.category,
                        Some(&hit),
                    ),
                };
            }
            SafetyDecision::Allow
        }
        AgentAction::Tap { x, y } | AgentAction::LongPress { x, y, .. } => {
            if let Some(g) = geom {
                if !g.is_in_display_bounds(*x, *y) {
                    return SafetyDecision::Block {
                        reason: format!("Tap ({x},{y}) outside display {}x{}", g.display_width, g.display_height),
                    };
                }
            }
            if let Some(reason) = check_self_or_hud_coords(*x, *y, snapshot) {
                return SafetyDecision::Block { reason };
            }
            let hits = snapshot.hit_test_raw(*x, *y);
            let context = collect_context_for_point(snapshot, *x, *y);
            let primary = hits.first().copied();

            let (sens, risk) = inspect_nodes_for_sensitivity_or_risk(snapshot, &context);
            if let Some(reason) = sens {
                return SafetyDecision::PauseForManualInput { reason };
            }
            if let Some(hit) = risk {
                let verb = if matches!(action, AgentAction::LongPress { .. }) {
                    "Long press"
                } else {
                    "Tap"
                };
                return SafetyDecision::RequireConfirmation {
                    summary: format!("{verb} \"{}\" at ({x}, {y})", hit.display_label),
                    reason: format!(
                        "Coordinate target matched high-risk keyword `{}` ({})",
                        hit.keyword, hit.category
                    ),
                    risk_category: hit.category.to_string(),
                    target_fingerprint: build_fingerprint(
                        snapshot,
                        None,
                        Some((*x, *y)),
                        primary,
                        hit.category,
                        Some(&hit),
                    ),
                };
            }

            // Fail-closed: NEVER silently allow tapping empty / unknown / untagged coordinates!
            if hits.is_empty() {
                return SafetyDecision::RequireConfirmation {
                    summary: format!("Confirm untagged tap at ({x}, {y})"),
                    reason: "Target coordinates do not match any verified UI node in the Accessibility tree".to_string(),
                    risk_category: "untagged_target".to_string(),
                    target_fingerprint: build_fingerprint(
                        snapshot,
                        None,
                        Some((*x, *y)),
                        None,
                        "untagged_target",
                        None,
                    ),
                };
            }

            let has_identified_target = hits.iter().any(|n| {
                n.clickable
                    || n.editable
                    || !n.text.trim().is_empty()
                    || !n.content_desc.trim().is_empty()
                    || !n.view_id.trim().is_empty()
            });
            if !has_identified_target {
                return SafetyDecision::RequireConfirmation {
                    summary: format!("Confirm unlabeled tap at ({x}, {y})"),
                    reason: "Coordinates only hit unlabeled non-interactive container".to_string(),
                    risk_category: "untagged_target".to_string(),
                    target_fingerprint: build_fingerprint(
                        snapshot,
                        None,
                        Some((*x, *y)),
                        primary,
                        "untagged_target",
                        None,
                    ),
                };
            }

            // Ambiguity check: multiple distinct overlapping clickable/editable targets at same point.
            let clickable_hits: Vec<&RawUiNode> = hits
                .iter()
                .copied()
                .filter(|n| n.clickable || n.editable)
                .collect();
            let distinct_labels: HashSet<String> = clickable_hits
                .iter()
                .map(|n| node_combined_label(n).trim().to_lowercase())
                .filter(|s| !s.is_empty())
                .collect();
            if distinct_labels.len() > 1 {
                return SafetyDecision::RequireConfirmation {
                    summary: format!("Confirm ambiguous tap at ({x}, {y})"),
                    reason: "Multiple overlapping clickable targets found at coordinates".to_string(),
                    risk_category: "ambiguous_target".to_string(),
                    target_fingerprint: build_fingerprint(
                        snapshot,
                        None,
                        Some((*x, *y)),
                        primary,
                        "ambiguous_target",
                        None,
                    ),
                };
            }

            SafetyDecision::Allow
        }
        AgentAction::TypeText {
            text,
            node_id,
            target_x,
            target_y,
            sensitive_target,
            ..
        } => {
            if *sensitive_target {
                return SafetyDecision::PauseForManualInput {
                    reason: "STEP:SENSITIVE_INPUT Blocked typing into a password, OTP, PIN, or sensitive field.".to_string(),
                };
            }
            if contains_sensitive_keyword(text) {
                return SafetyDecision::PauseForManualInput {
                    reason: "STEP:SENSITIVE_TEXT Blocked typing credential-like text automatically.".to_string(),
                };
            }
            if let (Some(x), Some(y)) = (target_x, target_y) {
                if let Some(g) = geom {
                    if !g.is_in_display_bounds(*x, *y) {
                        return SafetyDecision::Block {
                            reason: format!("TypeText target ({x},{y}) outside display"),
                        };
                    }
                }
                if let Some(reason) = check_self_or_hud_coords(*x, *y, snapshot) {
                    return SafetyDecision::Block { reason };
                }
            }

            // TypeText MUST bind to a verified live editable node!
            let target_node: Option<&RawUiNode> = if let Some(nid) = node_id {
                let Some(p) = snapshot.find_by_id(nid) else {
                    return SafetyDecision::Block {
                        reason: format!("type_text target node `{nid}` not found in snapshot"),
                    };
                };
                let raw = snapshot.raw_node(p.raw_index);
                if raw.is_none_or(|n| !n.editable || n.window_kind != UiWindowKind::Application) {
                    return SafetyDecision::Block {
                        reason: format!(
                            "type_text target node `{nid}` is not a verified editable application field"
                        ),
                    };
                }
                raw
            } else {
                let focused_editables: Vec<&RawUiNode> = snapshot
                    .raw_nodes
                    .iter()
                    .filter(|n| {
                        n.visible
                            && n.editable
                            && n.focused
                            && n.window_kind == UiWindowKind::Application
                            && !is_self_package(&n.package_name, &snapshot.self_package)
                    })
                    .collect();
                if focused_editables.is_empty() {
                    // Check if a sensitive/password field is focused/editable so we pause cleanly.
                    if snapshot.raw_nodes.iter().any(|n| {
                        n.visible
                            && (n.focused || n.editable)
                            && snapshot.is_node_effectively_sensitive(n.index)
                    }) {
                        return SafetyDecision::PauseForManualInput {
                            reason: "STEP:SENSITIVE_INPUT Sensitive or credential input field detected.".to_string(),
                        };
                    }
                    return SafetyDecision::Block {
                        reason: "No focused editable field in current snapshot; specify an editable node_id".to_string(),
                    };
                }
                if focused_editables.len() > 1 {
                    return SafetyDecision::Block {
                        reason: "Ambiguous multiple focused editable fields; specify an explicit node_id".to_string(),
                    };
                }
                Some(focused_editables[0])
            };

            let Some(target) = target_node else {
                return SafetyDecision::Block {
                    reason: "No verified editable target for type_text".to_string(),
                };
            };

            let context = collect_target_node_context(
                snapshot,
                target.index,
                target_x.zip(*target_y),
                3,
                8,
            );

            let (sens, _risk) = inspect_nodes_for_sensitivity_or_risk(snapshot, &context);
            if let Some(reason) = sens {
                return SafetyDecision::PauseForManualInput { reason };
            }
            SafetyDecision::Allow
        }
    }
}

fn node_matches_identity(
    node: &RawUiNode,
    snapshot: &UiSnapshot,
    expected_window_id: Option<i32>,
    expected_display_id: Option<i32>,
    expected_package: Option<&str>,
    expected_label: Option<&str>,
    expected_view_id: Option<&str>,
    expected_class_name: Option<&str>,
    expected_bounds: Option<UiRect>,
    expected_ancestor_sig: Option<&str>,
) -> bool {
    if let Some(wid) = expected_window_id {
        if node.window_id != wid {
            return false;
        }
    }
    if let Some(did) = expected_display_id {
        if node.display_id != did {
            return false;
        }
    }
    if let Some(pkg) = expected_package {
        if !pkg.is_empty() && node.package_name != pkg {
            return false;
        }
    }
    if let Some(lbl) = expected_label {
        if !node_primary_label(node).eq_ignore_ascii_case(lbl) {
            return false;
        }
    }
    if let Some(vid) = expected_view_id {
        if !vid.is_empty() && node.view_id != vid {
            return false;
        }
    }
    if let Some(cls) = expected_class_name {
        if !cls.is_empty() && !short_class_name(&node.class_name).eq_ignore_ascii_case(cls) {
            return false;
        }
    }
    if let Some(eb) = expected_bounds {
        if !node.bounds.approx_eq(&eb, MAX_TARGET_BOUNDS_DRIFT_PX) {
            return false;
        }
    }
    if let Some(asig) = expected_ancestor_sig {
        if !asig.is_empty() && snapshot.ancestor_signature(node.index) != asig {
            return false;
        }
    }
    true
}

/// Re-verifies a pending confirmation against the latest snapshot (and optional geometry).
/// Rejects if expired (monotonic TTL), protected/truncated, geometry changed, risk category or
/// triggering control changed (e.g. Delete swapped to Send with same child sublabel), or effective
/// target shifted/became ambiguous.
pub fn verify_pending_against_latest(
    pending: &PendingConfirmation,
    latest: &UiSnapshot,
) -> Result<(), String> {
    verify_pending_against_latest_with_geometry(pending, latest, None)
}

pub fn verify_pending_against_latest_with_geometry(
    pending: &PendingConfirmation,
    latest: &UiSnapshot,
    latest_geom: Option<&FrameGeometry>,
) -> Result<(), String> {
    // 1. Monotonic TTL check.
    if pending.created_at.elapsed() > pending.ttl {
        return Err(format!(
            "Confirmation expired after {}ms (TTL exceeded)",
            pending.ttl.as_millis()
        ));
    }

    // 2. Protected / truncated / window-changed check.
    if let Some(ref protected) = latest.protected_reason {
        return Err(protected.clone());
    }

    // 3. Display geometry check.
    if let Some(g) = latest_geom {
        if g.display_width != pending.target_binding.display_width
            || g.display_height != pending.target_binding.display_height
            || g.rotation_degrees != pending.target_binding.rotation_degrees
        {
            return Err("Display geometry or rotation changed while waiting for confirmation".to_string());
        }
    }

    // 4. Re-evaluate action against the latest live snapshot!
    let latest_decision = evaluate_action_with_geometry(&pending.action, latest, latest_geom);
    match &latest_decision {
        SafetyDecision::Block { reason } => return Err(reason.clone()),
        SafetyDecision::PauseForManualInput { reason } => return Err(reason.clone()),
        SafetyDecision::Allow => {
            // A confirmed risky action must still correspond to the same risky control;
            // if the risk vanished, the screen changed underneath the user!
            if latest.snapshot_id != pending.snapshot_id {
                return Err(
                    "Confirmed risky control is no longer present at target (stale confirmation)"
                        .to_string(),
                );
            }
        }
        SafetyDecision::RequireConfirmation {
            risk_category: latest_cat,
            target_fingerprint: latest_fp,
            ..
        } => {
            if latest_cat != &pending.risk_category {
                return Err(format!(
                    "Target risk category changed from `{}` to `{latest_cat}` before approval (stale)",
                    pending.risk_category
                ));
            }
            let fp = &pending.target_fingerprint;
            // Verify triggering control identity (prevents Delete -> Send swap with identical sublabel!).
            if fp.trigger_label != latest_fp.trigger_label
                || fp.trigger_package != latest_fp.trigger_package
                || fp.trigger_window_id != latest_fp.trigger_window_id
                || fp.trigger_display_id != latest_fp.trigger_display_id
                || fp.trigger_view_id != latest_fp.trigger_view_id
                || fp.trigger_class_name != latest_fp.trigger_class_name
                || fp.trigger_ancestor_signature != latest_fp.trigger_ancestor_signature
            {
                return Err(
                    "Risk-triggering control identity or ancestor context changed before approval (stale)"
                        .to_string(),
                );
            }
            if let (Some(ob), Some(nb)) = (fp.trigger_bounds, latest_fp.trigger_bounds) {
                if !ob.approx_eq(&nb, MAX_TARGET_BOUNDS_DRIFT_PX) {
                    return Err(
                        "Risk-triggering control moved before approval (stale)".to_string(),
                    );
                }
            }
        }
    }

    if latest.snapshot_id == pending.snapshot_id && latest.tree_hash == pending.target_fingerprint.snapshot_tree_hash {
        return Ok(());
    }

    // 5. Verify effective target identity strictly (never accept arbitrary hit matching only sublabel).
    let fp = &pending.target_fingerprint;
    if fp.risk_category == "untagged_target" {
        return Err(
            "Screen changed before confirmation completed for untagged target (stale)".to_string(),
        );
    }

    if let Some((x, y)) = fp.coords {
        let hits = latest.hit_test_raw(x, y);
        let Some(primary_hit) = hits.first().copied() else {
            return Err("Target disappeared at coordinates before approval (stale)".to_string());
        };
        if !node_matches_identity(
            primary_hit,
            latest,
            fp.expected_window_id,
            fp.expected_display_id,
            fp.expected_package.as_deref(),
            fp.expected_label.as_deref(),
            fp.expected_view_id.as_deref(),
            fp.expected_class_name.as_deref(),
            fp.expected_bounds,
            fp.expected_ancestor_signature.as_deref(),
        ) {
            return Err(
                "Effective target control, bounds, package, or ancestor context changed before approval (stale)"
                    .to_string(),
            );
        }
        return Ok(());
    }

    Err("Confirmation target could not be re-verified (stale)".to_string())
}

/// Captures the bound target context at a specific trajectory point (start, midpoint, or end)
/// for Swipe and Scroll actions so live pre-execution verification detects target swaps even
/// within the same window and bounds.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TrajectoryAnchor {
    pub x: i32,
    pub y: i32,
    pub window_id: Option<i32>,
    pub display_id: Option<i32>,
    pub package_name: Option<String>,
    pub view_id: Option<String>,
    pub class_name: Option<String>,
    pub label: Option<String>,
    pub ancestor_signature: Option<String>,
    pub bounds: Option<UiRect>,
}

/// Captures start, midpoint, and end target anchors along a Swipe or Scroll trajectory.
pub fn capture_trajectory_anchors(
    action: &AgentAction,
    snapshot: &UiSnapshot,
) -> Vec<TrajectoryAnchor> {
    let points = match action {
        AgentAction::Swipe {
            start_x,
            start_y,
            end_x,
            end_y,
            ..
        }
        | AgentAction::Scroll {
            start_x,
            start_y,
            end_x,
            end_y,
            ..
        } => {
            let mid_x = start_x.saturating_add((end_x - start_x) / 2);
            let mid_y = start_y.saturating_add((end_y - start_y) / 2);
            vec![(*start_x, *start_y), (mid_x, mid_y), (*end_x, *end_y)]
        }
        _ => return Vec::new(),
    };

    points
        .into_iter()
        .map(|(px, py)| {
            let hit = snapshot.hit_test_raw(px, py).into_iter().next();
            TrajectoryAnchor {
                x: px,
                y: py,
                window_id: hit.map(|n| n.window_id),
                display_id: hit.map(|n| n.display_id),
                package_name: hit.map(|n| n.package_name.clone()),
                view_id: hit.map(|n| n.view_id.clone()),
                class_name: hit.map(|n| short_class_name(&n.class_name)),
                label: hit.map(node_primary_label),
                ancestor_signature: hit.map(|n| snapshot.ancestor_signature(n.index)),
                bounds: hit.map(|n| n.bounds),
            }
        })
        .collect()
}

/// Live pre-execution gate called right before Android dispatches ANY OS side effect
/// (both after HTTP latency for normal actions AND after user approval for confirmed actions).
pub fn verify_action_binding_against_live(
    action: &AgentAction,
    binding: &ActionTargetBinding,
    trajectory_anchors: &[TrajectoryAnchor],
    confirmed_risk_category: Option<&str>,
    confirmed_fingerprint: Option<&TargetFingerprint>,
    live_snapshot: &UiSnapshot,
    live_geom: &FrameGeometry,
) -> Result<(), String> {
    if let Some(ref protected) = live_snapshot.protected_reason {
        return Err(protected.clone());
    }

    // 1. Display geometry & rotation must still match the snapshot from which the action was planned.
    if live_geom.display_width != binding.display_width
        || live_geom.display_height != binding.display_height
        || live_geom.rotation_degrees != binding.rotation_degrees
        || live_geom.display_id != binding.display_id
    {
        return Err(format!(
            "Display geometry changed before execution (expected {}x{} rot={}, live {}x{} rot={})",
            binding.display_width,
            binding.display_height,
            binding.rotation_degrees,
            live_geom.display_width,
            live_geom.display_height,
            live_geom.rotation_degrees
        ));
    }

    // Non-UI actions (Done, Wait, GlobalAction, OpenApp) still check safety & self-package.
    if matches!(
        action,
        AgentAction::Done { .. }
            | AgentAction::Wait { .. }
            | AgentAction::GlobalAction { .. }
            | AgentAction::OpenApp { .. }
    ) {
        return match evaluate_action_with_geometry(action, live_snapshot, Some(live_geom)) {
            SafetyDecision::Allow => Ok(()),
            SafetyDecision::Block { reason } | SafetyDecision::PauseForManualInput { reason } => {
                Err(reason)
            }
            SafetyDecision::RequireConfirmation { reason, .. } => Err(reason),
        };
    }

    // 2. Verify live active window, display, and package strictly before resolving control identity.
    if binding.window_id < 0 || live_snapshot.meta.active_window_id != binding.window_id {
        return Err(format!(
            "Active window changed before execution (expected {}, live {})",
            binding.window_id, live_snapshot.meta.active_window_id
        ));
    }
    if live_snapshot.meta.active_display_id != binding.display_id {
        return Err(format!(
            "Active display changed before execution (expected {}, live {})",
            binding.display_id, live_snapshot.meta.active_display_id
        ));
    }
    if binding.package_name.is_empty()
        || !live_snapshot
            .meta
            .active_package
            .eq_ignore_ascii_case(&binding.package_name)
    {
        return Err(format!(
            "Active package changed before execution (expected `{}`, live `{}`)",
            binding.package_name, live_snapshot.meta.active_package
        ));
    }

    // 3. Re-evaluate safety policy on the live tree right now.
    // For TapNode, resolve by bound node identity so compact #id renumbering elsewhere on screen
    // never breaks identity matching, while still checking context & coordinate occlusion below.
    let live_decision = if let AgentAction::TapNode { x, y, .. } = action {
        if !live_geom.is_in_display_bounds(*x, *y) {
            SafetyDecision::Block {
                reason: format!("TapNode ({x},{y}) outside live display"),
            }
        } else if let Some(reason) = check_self_or_hud_coords(*x, *y, live_snapshot) {
            SafetyDecision::Block { reason }
        } else if let Some(bound_live) = find_live_node_by_binding(live_snapshot, binding, false) {
            let ctx = collect_target_node_context(live_snapshot, bound_live.index, Some((*x, *y)), 4, 16);
            let (sens, risk) = inspect_nodes_for_sensitivity_or_risk(live_snapshot, &ctx);
            if let Some(reason) = sens {
                SafetyDecision::PauseForManualInput { reason }
            } else if let Some(hit) = risk {
                SafetyDecision::RequireConfirmation {
                    summary: format!("Tap \"{}\"", hit.display_label),
                    reason: format!(
                        "Matched high-risk control keyword `{}` ({})",
                        hit.keyword, hit.category
                    ),
                    risk_category: hit.category.to_string(),
                    target_fingerprint: build_fingerprint(
                        live_snapshot,
                        binding.node_id.clone(),
                        Some((*x, *y)),
                        Some(bound_live),
                        hit.category,
                        Some(&hit),
                    ),
                }
            } else {
                SafetyDecision::Allow
            }
        } else {
            SafetyDecision::Block {
                reason: "Bound TapNode target no longer exists or changed in live tree".to_string(),
            }
        }
    } else {
        evaluate_action_with_geometry(action, live_snapshot, Some(live_geom))
    };

    match &live_decision {
        SafetyDecision::Block { reason } => return Err(reason.clone()),
        SafetyDecision::PauseForManualInput { reason } => return Err(reason.clone()),
        SafetyDecision::RequireConfirmation {
            risk_category: live_cat,
            target_fingerprint: live_fp,
            reason,
            ..
        } => {
            let Some(approved_cat) = confirmed_risk_category else {
                return Err(format!(
                    "Live target escalated to confirmation-required (`{live_cat}`: {reason}) after decision"
                ));
            };
            if approved_cat != live_cat {
                return Err(format!(
                    "Live risk category `{live_cat}` does not match approved `{approved_cat}`"
                ));
            }
            if let Some(cfp) = confirmed_fingerprint {
                if cfp.trigger_label != live_fp.trigger_label
                    || cfp.trigger_package != live_fp.trigger_package
                    || cfp.trigger_window_id != live_fp.trigger_window_id
                    || cfp.trigger_view_id != live_fp.trigger_view_id
                    || cfp.trigger_ancestor_signature != live_fp.trigger_ancestor_signature
                {
                    return Err(
                        "Live risk-triggering control changed between approval and execution"
                            .to_string(),
                    );
                }
                if let (Some(ob), Some(nb)) = (cfp.trigger_bounds, live_fp.trigger_bounds) {
                    if !ob.approx_eq(&nb, MAX_TARGET_BOUNDS_DRIFT_PX) {
                        return Err("Live risk-triggering control moved before execution".to_string());
                    }
                }
            }
        }
        SafetyDecision::Allow => {
            if let Some(approved_cat) = confirmed_risk_category {
                if approved_cat != "untagged_target" && approved_cat != "ambiguous_target" {
                    return Err(
                        "Confirmed risky target disappeared from live tree before execution"
                            .to_string(),
                    );
                }
            }
        }
    }

    // 4. Action-specific identity, occlusion, and trajectory validation.
    match action {
        AgentAction::TapNode { x, y, .. } => {
            let Some(bound_live) = find_live_node_by_binding(live_snapshot, binding, false) else {
                return Err(
                    "Bound TapNode target no longer exists or changed in live tree".to_string(),
                );
            };
            if bound_live.window_kind != UiWindowKind::Application {
                return Err("Bound TapNode target is not in an application window".to_string());
            }
            if !bound_live.bounds.contains_point(*x, *y) {
                return Err(
                    "Bound TapNode live bounds no longer contain target point".to_string(),
                );
            }
            // Separate security hit-test at (x, y): allow benign non-interactive decorative child
            // labels inside the bound node (e.g. "Profile" TextView inside "Open profile" button)
            // and ancestor containers behind it, but reject any unrelated/covering/interactive control!
            verify_no_occluding_or_replacing_control(live_snapshot, bound_live, *x, *y)?;
            Ok(())
        }
        AgentAction::Tap { x, y } | AgentAction::LongPress { x, y, .. } => {
            if confirmed_risk_category == Some("untagged_target") {
                return Ok(());
            }
            let hits = live_snapshot.hit_test_raw(*x, *y);
            let Some(primary) = hits.first().copied() else {
                return Err("Target node disappeared from live tree before execution".to_string());
            };
            if !node_matches_binding(primary, live_snapshot, binding, false) {
                return Err(
                    "Live target at execution coordinates no longer matches bound control/ancestor/bounds"
                        .to_string(),
                );
            }
            Ok(())
        }
        AgentAction::TypeText {
            target_x, target_y, ..
        } => {
            let candidates: Vec<&RawUiNode> = if let (Some(x), Some(y)) = (target_x, target_y) {
                live_snapshot
                    .hit_test_raw(*x, *y)
                    .into_iter()
                    .filter(|n| n.editable && n.visible)
                    .collect()
            } else {
                live_snapshot
                    .raw_nodes
                    .iter()
                    .filter(|n| n.editable && n.visible && n.focused)
                    .collect()
            };
            let matched = candidates.iter().any(|n| {
                !live_snapshot.is_node_effectively_sensitive(n.index)
                    && node_matches_binding(n, live_snapshot, binding, true)
            });
            if !matched {
                return Err(
                    "Live editable field no longer matches bound non-sensitive target before typing"
                        .to_string(),
                );
            }
            Ok(())
        }
        AgentAction::Swipe {
            start_x, start_y, ..
        }
        | AgentAction::Scroll {
            start_x, start_y, ..
        } => {
            // Re-validate origin target identity at (start_x, start_y).
            let start_hits = live_snapshot.hit_test_raw(*start_x, *start_y);
            if binding.bounds.is_some() {
                let Some(top_start) = start_hits.first().copied() else {
                    return Err(
                        "Swipe/Scroll origin target disappeared from live tree before execution"
                            .to_string(),
                    );
                };
                if !node_matches_binding_strict_label(top_start, live_snapshot, binding) {
                    return Err(
                        "Swipe/Scroll origin target changed identity/label/viewId/ancestor before execution"
                            .to_string(),
                    );
                }
            } else if !start_hits.is_empty() {
                return Err(
                    "Unexpected control appeared at Swipe/Scroll origin before execution"
                        .to_string(),
                );
            }

            // Re-validate all captured trajectory anchors (start, midpoint, end) and their target ownership.
            for anchor in trajectory_anchors {
                if anchor.window_id.is_some_and(|w| w != binding.window_id)
                    || anchor.display_id.is_some_and(|d| d != binding.display_id)
                    || anchor
                        .package_name
                        .as_deref()
                        .is_some_and(|p| !p.eq_ignore_ascii_case(&binding.package_name))
                {
                    return Err(format!(
                        "Swipe/Scroll trajectory anchor at ({}, {}) belongs to a foreign window/package",
                        anchor.x, anchor.y
                    ));
                }
                let live_hits = live_snapshot.hit_test_raw(anchor.x, anchor.y);
                if let Some(top_hit) = live_hits.first().copied() {
                    if top_hit.window_kind != UiWindowKind::Application
                        || top_hit.window_id != binding.window_id
                        || top_hit.display_id != binding.display_id
                        || !top_hit
                            .package_name
                            .eq_ignore_ascii_case(&binding.package_name)
                    {
                        return Err(format!(
                            "Swipe/Scroll trajectory hit foreign window/overlay `{}` at ({}, {})",
                            top_hit.package_name, anchor.x, anchor.y
                        ));
                    }
                }
                if anchor.bounds.is_some() {
                    let Some(top_hit) = live_hits.first().copied() else {
                        return Err(format!(
                            "Swipe/Scroll trajectory target at ({}, {}) disappeared before execution",
                            anchor.x, anchor.y
                        ));
                    };
                    if !node_matches_anchor(top_hit, live_snapshot, anchor) {
                        return Err(format!(
                            "Swipe/Scroll trajectory control at ({}, {}) changed before execution",
                            anchor.x, anchor.y
                        ));
                    }
                } else if !live_hits.is_empty() {
                    return Err(format!(
                        "Unexpected control appeared along Swipe/Scroll trajectory at ({}, {})",
                        anchor.x, anchor.y
                    ));
                }
            }
            Ok(())
        }
        _ => Ok(()),
    }
}

/// Enforces an optional strict target-package scope (used by the isolated offline test provider)
/// across action planning, confirmation resolution, and live pre-execution verification.
/// Allows explicit `open_app(allowed_pkg)` to launch the fixture target; all other UI/nav actions
/// require the active window, binding, anchors, and entire gesture segment to stay strictly inside
/// `allowed_pkg`.
pub fn enforce_allowed_target_package(
    action: &AgentAction,
    snapshot: &UiSnapshot,
    binding: Option<&ActionTargetBinding>,
    anchors: Option<&[TrajectoryAnchor]>,
    allowed_pkg: &str,
) -> Result<(), String> {
    match action {
        AgentAction::Done { .. } | AgentAction::Wait { .. } => Ok(()),
        AgentAction::OpenApp { package_name } => {
            if package_name.eq_ignore_ascii_case(allowed_pkg) {
                Ok(())
            } else {
                Err(format!(
                    "Offline scope blocked open_app(`{package_name}`); only `{allowed_pkg}` is permitted"
                ))
            }
        }
        _ => {
            if snapshot.meta.active_window_id < 0
                || !snapshot.meta.active_package.eq_ignore_ascii_case(allowed_pkg)
            {
                return Err(format!(
                    "Offline scope refused action on active package `{}` (restricted to `{allowed_pkg}`)",
                    snapshot.meta.active_package
                ));
            }
            if let Some(b) = binding {
                if !b.package_name.eq_ignore_ascii_case(allowed_pkg)
                    || b.window_id != snapshot.meta.active_window_id
                    || b.display_id != snapshot.meta.active_display_id
                {
                    return Err(format!(
                        "Offline scope rejected action binding outside `{allowed_pkg}` active window"
                    ));
                }
            }
            if let Some(ancs) = anchors {
                for a in ancs {
                    if a.package_name
                        .as_deref()
                        .is_some_and(|p| !p.eq_ignore_ascii_case(allowed_pkg))
                        || a.window_id
                            .is_some_and(|w| w != snapshot.meta.active_window_id)
                    {
                        return Err(format!(
                            "Offline scope rejected trajectory anchor at ({}, {}) outside `{allowed_pkg}`",
                            a.x, a.y
                        ));
                    }
                }
            }
            match action {
                AgentAction::Swipe {
                    start_x,
                    start_y,
                    end_x,
                    end_y,
                    ..
                }
                | AgentAction::Scroll {
                    start_x,
                    start_y,
                    end_x,
                    end_y,
                    ..
                } => {
                    let Some(win_bounds) = snapshot.active_window_bounds else {
                        return Err(format!(
                            "Offline scope blocked gesture: `{allowed_pkg}` window bounds missing"
                        ));
                    };
                    if !win_bounds.contains_point(*start_x, *start_y)
                        || !win_bounds.contains_point(*end_x, *end_y)
                    {
                        return Err(format!(
                            "Offline scope blocked gesture exiting `{allowed_pkg}` window bounds"
                        ));
                    }
                    for ov in &snapshot.meta.sensitive_overlay_rects {
                        if ov.intersects_segment(*start_x, *start_y, *end_x, *end_y) {
                            return Err(format!(
                                "Offline scope blocked gesture intersecting overlay outside `{allowed_pkg}`"
                            ));
                        }
                    }
                    for fw in &snapshot.meta.foreign_window_rects {
                        if fw.intersects_segment(*start_x, *start_y, *end_x, *end_y) {
                            return Err(format!(
                                "Offline scope blocked gesture intersecting foreign window outside `{allowed_pkg}`"
                            ));
                        }
                    }
                    for node in &snapshot.raw_nodes {
                        if !node.visible || !node.bounds.is_valid_area() {
                            continue;
                        }
                        if (!node.package_name.eq_ignore_ascii_case(allowed_pkg)
                            || node.window_kind != UiWindowKind::Application)
                            && (node.window_kind != UiWindowKind::Application
                                || node.window_layer >= snapshot.active_window_layer)
                            && node
                                .bounds
                                .intersects_segment(*start_x, *start_y, *end_x, *end_y)
                        {
                            return Err(format!(
                                "Offline scope blocked gesture crossing `{}` outside `{allowed_pkg}`",
                                node.package_name
                            ));
                        }
                    }
                    Ok(())
                }
                AgentAction::Tap { x, y }
                | AgentAction::LongPress { x, y, .. }
                | AgentAction::TapNode { x, y, .. } => {
                    if let Some(top) = snapshot.hit_test_raw(*x, *y).first().copied() {
                        if top.window_kind != UiWindowKind::Application
                            || !top.package_name.eq_ignore_ascii_case(allowed_pkg)
                        {
                            return Err(format!(
                                "Offline scope blocked tap on `{}` outside `{allowed_pkg}`",
                                top.package_name
                            ));
                        }
                    }
                    Ok(())
                }
                _ => Ok(()),
            }
        }
    }
}

fn node_matches_binding(
    node: &RawUiNode,
    snapshot: &UiSnapshot,
    binding: &ActionTargetBinding,
    ignore_label: bool,
) -> bool {
    node_matches_identity(
        node,
        snapshot,
        if binding.window_id >= 0 {
            Some(binding.window_id)
        } else {
            None
        },
        Some(binding.display_id),
        if binding.package_name.is_empty() {
            None
        } else {
            Some(binding.package_name.as_str())
        },
        if ignore_label || binding.label.is_empty() {
            None
        } else {
            Some(binding.label.as_str())
        },
        if binding.view_id.is_empty() {
            None
        } else {
            Some(binding.view_id.as_str())
        },
        if binding.class_name.is_empty() {
            None
        } else {
            Some(binding.class_name.as_str())
        },
        binding.bounds,
        if binding.ancestor_signature.is_empty() {
            None
        } else {
            Some(binding.ancestor_signature.as_str())
        },
    )
}

/// Strict variant used for Swipe/Scroll origin nodes where even changing from empty->non-empty
/// label or non-empty->empty label or viewId indicates target replacement.
fn node_matches_binding_strict_label(
    node: &RawUiNode,
    snapshot: &UiSnapshot,
    binding: &ActionTargetBinding,
) -> bool {
    if !node_primary_label(node).eq_ignore_ascii_case(&binding.label) {
        return false;
    }
    if node.view_id != binding.view_id {
        return false;
    }
    node_matches_binding(node, snapshot, binding, false)
}

fn node_matches_anchor(
    node: &RawUiNode,
    snapshot: &UiSnapshot,
    anchor: &TrajectoryAnchor,
) -> bool {
    if let Some(ref expected_label) = anchor.label {
        if !node_primary_label(node).eq_ignore_ascii_case(expected_label) {
            return false;
        }
    }
    if let Some(ref expected_vid) = anchor.view_id {
        if &node.view_id != expected_vid {
            return false;
        }
    }
    node_matches_identity(
        node,
        snapshot,
        anchor.window_id,
        anchor.display_id,
        anchor.package_name.as_deref(),
        anchor.label.as_deref(),
        anchor.view_id.as_deref(),
        anchor.class_name.as_deref(),
        anchor.bounds,
        anchor.ancestor_signature.as_deref(),
    )
}

fn find_live_node_by_binding<'a>(
    snapshot: &'a UiSnapshot,
    binding: &ActionTargetBinding,
    require_editable: bool,
) -> Option<&'a RawUiNode> {
    snapshot.raw_nodes.iter().find(|n| {
        n.visible
            && n.window_kind == UiWindowKind::Application
            && (!require_editable || n.editable)
            && !is_self_package(&n.package_name, &snapshot.self_package)
            && node_matches_binding(n, snapshot, binding, require_editable)
    })
}

/// Security hit-test separating node identity from occlusion/replacement checks:
/// Allows the bound node itself, ancestor containers behind it, and benign non-interactive
/// decorative child labels inside the bound node; rejects any unrelated/covering/replacing control
/// or interactive child that could hijack the tap.
fn verify_no_occluding_or_replacing_control(
    snapshot: &UiSnapshot,
    bound: &RawUiNode,
    x: i32,
    y: i32,
) -> Result<(), String> {
    let hits = snapshot.hit_test_raw(x, y);
    for hit in hits {
        if hit.index == bound.index {
            continue;
        }
        // Ancestor container wraps the button from behind — not an occluding overlay.
        if snapshot.is_descendant_of(bound.index, hit.index) {
            continue;
        }
        // Decorative non-interactive child inside the bound button (e.g. TextView "Profile"
        // inside clickable "Open profile" container) is allowed when same window/package & safe.
        if snapshot.is_descendant_of(hit.index, bound.index) {
            if hit.window_id == bound.window_id
                && hit.display_id == bound.display_id
                && hit.package_name == bound.package_name
                && !hit.clickable
                && !hit.editable
                && !snapshot.is_node_effectively_sensitive(hit.index)
            {
                continue;
            }
            return Err(
                "Bound TapNode target contains an interactive or sensitive child control at tap point"
                    .to_string(),
            );
        }
        // Any other hit at (x, y) is an unrelated sibling, popup, dialog, or higher-layer overlay.
        return Err(
            "Bound TapNode target is obscured or replaced by another control at execution point"
                .to_string(),
        );
    }
    Ok(())
}
