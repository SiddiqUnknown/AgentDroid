use std::sync::atomic::{AtomicU64, Ordering};

use crate::brain::AgentAction;
use crate::tree::{
    contains_sensitive_keyword, contains_token_or_phrase, is_node_inside_hud, is_raw_node_sensitive,
    is_self_package, RawUiNode, UiRect, UiSnapshot,
};

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ConfirmationRequest {
    pub confirm_id: String,
    pub action_id: String,
    pub summary: String,
    pub reason: String,
    pub risk_category: String,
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

/// Captures the exact identity of the target at the time confirmation was requested
/// so we can re-verify against the latest snapshot on `resolve()`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TargetFingerprint {
    pub node_id: Option<String>,
    pub coords: Option<(i32, i32)>,
    pub expected_bounds: Option<UiRect>,
    pub expected_label: Option<String>,
    pub expected_package: Option<String>,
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
    pub target_fingerprint: TargetFingerprint,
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

fn collect_context_for_point<'a>(snapshot: &'a UiSnapshot, x: i32, y: i32) -> Vec<&'a RawUiNode> {
    let hits = snapshot.hit_test_raw(x, y);
    let mut ctx = Vec::new();
    let mut seen = std::collections::HashSet::new();
    // Inspect the top 3 innermost hits plus their parent/ancestor & child/descendant containers.
    for hit in hits.into_iter().take(3) {
        for related in snapshot.related_context_nodes(hit.index, 4, 16) {
            if seen.insert(related.index) {
                ctx.push(related);
            }
        }
    }
    ctx
}

fn inspect_nodes_for_sensitivity_or_risk(
    nodes: &[&RawUiNode],
) -> (Option<String>, Option<(&'static str, &'static str, String)>) {
    for node in nodes {
        if is_raw_node_sensitive(node) {
            return (
                Some("Target involves a password, OTP, PIN, or sensitive credential field. Please enter it manually.".to_string()),
                None,
            );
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
            return (None, Some((cat, kw, display)));
        }
    }
    (None, None)
}

fn snapshot_has_risky_controls(snapshot: &UiSnapshot) -> bool {
    snapshot
        .raw_nodes
        .iter()
        .filter(|n| n.visible && n.bounds.is_valid_area())
        .any(|n| match_risk_keyword(&node_combined_label(n)).is_some())
}

fn build_fingerprint(
    node_id: Option<String>,
    coords: Option<(i32, i32)>,
    primary: Option<&RawUiNode>,
) -> TargetFingerprint {
    TargetFingerprint {
        node_id,
        coords,
        expected_bounds: primary.map(|n| n.bounds),
        expected_label: primary.map(|n| {
            let t = n.text.trim();
            if !t.is_empty() {
                t.to_string()
            } else {
                n.content_desc.trim().to_string()
            }
        }),
        expected_package: primary.map(|n| n.package_name.clone()),
    }
}

/// Evaluates an action deterministically against the current UI snapshot, HUD bounds,
/// self-package, sensitive fields, EN/ID risk rules, and ambiguous targets.
pub fn evaluate_action(action: &AgentAction, snapshot: &UiSnapshot) -> SafetyDecision {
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
        } => {
            if let Some(reason) = check_self_or_hud_coords(*start_x, *start_y, snapshot)
                .or_else(|| check_self_or_hud_coords(*end_x, *end_y, snapshot))
            {
                return SafetyDecision::Block { reason };
            }
            SafetyDecision::Allow
        }
        AgentAction::Scroll { x, y, .. } => {
            if let Some(reason) = check_self_or_hud_coords(*x, *y, snapshot) {
                return SafetyDecision::Block { reason };
            }
            SafetyDecision::Allow
        }
        AgentAction::TapNode { node_id, x, y } => {
            if let Some(reason) = check_self_or_hud_coords(*x, *y, snapshot) {
                return SafetyDecision::Block { reason };
            }
            let Some(pruned) = snapshot.find_by_id(node_id) else {
                return SafetyDecision::Block {
                    reason: format!("Target node {node_id} not found in current snapshot"),
                };
            };
            let mut context = snapshot.related_context_nodes(pruned.raw_index, 4, 16);
            // Also check coordinate hit-test to prevent overlaid risky elements.
            for extra in collect_context_for_point(snapshot, *x, *y) {
                if !context.iter().any(|n| n.index == extra.index) {
                    context.push(extra);
                }
            }
            let primary = snapshot.raw_node(pruned.raw_index);
            let (sens, risk) = inspect_nodes_for_sensitivity_or_risk(&context);
            if let Some(reason) = sens {
                return SafetyDecision::PauseForManualInput { reason };
            }
            if let Some((cat, kw, label)) = risk {
                return SafetyDecision::RequireConfirmation {
                    summary: format!("Tap \"{label}\" ({node_id})"),
                    reason: format!("Matched high-risk control keyword `{kw}` ({cat})"),
                    risk_category: cat.to_string(),
                    target_fingerprint: build_fingerprint(
                        Some(node_id.clone()),
                        Some((*x, *y)),
                        primary,
                    ),
                };
            }
            SafetyDecision::Allow
        }
        AgentAction::Tap { x, y } | AgentAction::LongPress { x, y, .. } => {
            if let Some(reason) = check_self_or_hud_coords(*x, *y, snapshot) {
                return SafetyDecision::Block { reason };
            }
            let hits = snapshot.hit_test_raw(*x, *y);
            let context = collect_context_for_point(snapshot, *x, *y);
            let primary = hits.first().copied();

            let (sens, risk) = inspect_nodes_for_sensitivity_or_risk(&context);
            if let Some(reason) = sens {
                return SafetyDecision::PauseForManualInput { reason };
            }
            if let Some((cat, kw, label)) = risk {
                let verb = if matches!(action, AgentAction::LongPress { .. }) {
                    "Long press"
                } else {
                    "Tap"
                };
                return SafetyDecision::RequireConfirmation {
                    summary: format!("{verb} \"{label}\" at ({x}, {y})"),
                    reason: format!("Coordinate target matched high-risk keyword `{kw}` ({cat})"),
                    risk_category: cat.to_string(),
                    target_fingerprint: build_fingerprint(None, Some((*x, *y)), primary),
                };
            }

            // Ambiguity check:
            // 1) Multiple distinct overlapping clickable targets at the same point.
            let clickable_hits: Vec<&RawUiNode> = hits
                .iter()
                .copied()
                .filter(|n| n.clickable || n.editable)
                .collect();
            let distinct_labels: std::collections::HashSet<String> = clickable_hits
                .iter()
                .map(|n| node_combined_label(n).trim().to_lowercase())
                .filter(|s| !s.is_empty())
                .collect();
            if distinct_labels.len() > 1 {
                return SafetyDecision::RequireConfirmation {
                    summary: format!("Confirm ambiguous tap at ({x}, {y})"),
                    reason: "Multiple overlapping clickable targets found at coordinates".to_string(),
                    risk_category: "ambiguous_target".to_string(),
                    target_fingerprint: build_fingerprint(None, Some((*x, *y)), primary),
                };
            }

            // 2) Tapping blind/unidentified coordinates when the screen has risky controls or zero node hits.
            if hits.is_empty() && snapshot_has_risky_controls(snapshot) {
                return SafetyDecision::RequireConfirmation {
                    summary: format!("Confirm untagged tap at ({x}, {y})"),
                    reason: "Target coordinates do not match a labeled UI node on a screen with risky actions".to_string(),
                    risk_category: "ambiguous_target".to_string(),
                    target_fingerprint: build_fingerprint(None, Some((*x, *y)), None),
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
        } => {
            if *sensitive_target {
                return SafetyDecision::PauseForManualInput {
                    reason: "Blocked typing into a password, OTP, PIN, or sensitive field. Enter manually.".to_string(),
                };
            }
            if contains_sensitive_keyword(text) {
                return SafetyDecision::PauseForManualInput {
                    reason: "Blocked typing credential-like text automatically. Enter manually.".to_string(),
                };
            }
            if let (Some(x), Some(y)) = (target_x, target_y) {
                if let Some(reason) = check_self_or_hud_coords(*x, *y, snapshot) {
                    return SafetyDecision::Block { reason };
                }
            }

            // Inspect explicit node_id, focused editable node, or coordinates for sensitivity.
            let mut context: Vec<&RawUiNode> = Vec::new();
            if let Some(nid) = node_id {
                if let Some(p) = snapshot.find_by_id(nid) {
                    context.extend(snapshot.related_context_nodes(p.raw_index, 3, 8));
                }
            } else {
                for n in &snapshot.raw_nodes {
                    if n.visible && (n.focused || n.editable) && is_raw_node_sensitive(n) {
                        context.push(n);
                    }
                }
            }
            if let (Some(x), Some(y)) = (target_x, target_y) {
                context.extend(collect_context_for_point(snapshot, *x, *y));
            }

            let (sens, _risk) = inspect_nodes_for_sensitivity_or_risk(&context);
            if let Some(reason) = sens {
                return SafetyDecision::PauseForManualInput { reason };
            }
            SafetyDecision::Allow
        }
    }
}

/// Re-verifies a pending confirmation against the latest snapshot before execution.
/// Rejects if the target disappeared, shifted meaningfully, changed label/package, or became self/HUD/sensitive.
pub fn verify_pending_against_latest(
    pending: &PendingConfirmation,
    latest: &UiSnapshot,
) -> Result<(), String> {
    // Re-check self/HUD/sensitive on latest snapshot first.
    match evaluate_action(&pending.action, latest) {
        SafetyDecision::Block { reason } => return Err(reason),
        SafetyDecision::PauseForManualInput { reason } => return Err(reason),
        SafetyDecision::Allow | SafetyDecision::RequireConfirmation { .. } => {}
    }

    if latest.snapshot_id == pending.snapshot_id {
        return Ok(());
    }

    // Snapshot changed since confirmation was requested: re-verify the exact target!
    let fp = &pending.target_fingerprint;
    if let Some((x, y)) = fp.coords {
        let hits = latest.hit_test_raw(x, y);
        let Some(expected_label) = &fp.expected_label else {
            return Err("Screen changed before confirmation completed (stale untagged target)".to_string());
        };
        let matching_hit = hits.iter().find(|n| {
            let cur_label = if !n.text.trim().is_empty() {
                n.text.trim()
            } else {
                n.content_desc.trim()
            };
            let label_ok = cur_label.eq_ignore_ascii_case(expected_label);
            let pkg_ok = fp
                .expected_package
                .as_deref()
                .is_none_or(|p| n.package_name == p);
            let bounds_ok = fp.expected_bounds.is_none_or(|eb| {
                (n.bounds.left - eb.left).abs() <= 24
                    && (n.bounds.top - eb.top).abs() <= 24
                    && (n.bounds.right - eb.right).abs() <= 24
                    && (n.bounds.bottom - eb.bottom).abs() <= 24
            });
            label_ok && pkg_ok && bounds_ok
        });
        if matching_hit.is_none() {
            return Err(
                "Target UI element changed or moved before confirmation was approved (stale)"
                    .to_string(),
            );
        }
        return Ok(());
    }

    Err("Confirmation snapshot is stale".to_string())
}
