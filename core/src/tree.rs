use std::collections::{HashMap, HashSet};

pub const REDACTED_LABEL: &str = "[REDACTED_SENSITIVE]";
pub const DEFAULT_SELF_PACKAGE: &str = "dev.agentdroid";

pub const MAX_NODE_TEXT_BYTES: usize = 256;
pub const MAX_NODE_ID_BYTES: usize = 160;
pub const MAX_PROMPT_TREE_BYTES: usize = 24 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum UiWindowKind {
    Application,
    System,
    InputMethod,
    AccessibilityOverlay,
    SplitScreenDivider,
    Unknown,
}

impl Default for UiWindowKind {
    fn default() -> Self {
        Self::Application
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Record)]
pub struct UiRect {
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

impl UiRect {
    pub fn width(&self) -> i32 {
        self.right.saturating_sub(self.left)
    }

    pub fn height(&self) -> i32 {
        self.bottom.saturating_sub(self.top)
    }

    pub fn is_valid_area(&self) -> bool {
        self.right > self.left && self.bottom > self.top
    }

    pub fn area(&self) -> i64 {
        if !self.is_valid_area() {
            return 0;
        }
        (self.width() as i64).saturating_mul(self.height() as i64)
    }

    pub fn center(&self) -> (i32, i32) {
        let cx = self.left.saturating_add(self.width() / 2);
        let cy = self.top.saturating_add(self.height() / 2);
        (cx, cy)
    }

    pub fn contains_point(&self, x: i32, y: i32) -> bool {
        self.is_valid_area() && x >= self.left && x <= self.right && y >= self.top && y <= self.bottom
    }

    pub fn intersection_area(&self, other: &UiRect) -> i64 {
        let l = self.left.max(other.left);
        let t = self.top.max(other.top);
        let r = self.right.min(other.right);
        let b = self.bottom.min(other.bottom);
        if r <= l || b <= t {
            return 0;
        }
        ((r - l) as i64).saturating_mul((b - t) as i64)
    }

    pub fn overlaps(&self, other: &UiRect) -> bool {
        self.intersection_area(other) > 0
    }

    pub fn intersect(&self, other: &UiRect) -> Option<UiRect> {
        let l = self.left.max(other.left);
        let t = self.top.max(other.top);
        let r = self.right.min(other.right);
        let b = self.bottom.min(other.bottom);
        if r > l && b > t {
            Some(UiRect {
                left: l,
                top: t,
                right: r,
                bottom: b,
            })
        } else {
            None
        }
    }

    pub fn approx_eq(&self, other: &UiRect, max_delta: i32) -> bool {
        (self.left - other.left).abs() <= max_delta
            && (self.top - other.top).abs() <= max_delta
            && (self.right - other.right).abs() <= max_delta
            && (self.bottom - other.bottom).abs() <= max_delta
    }

    /// Exact integer intersection test between a closed line segment `(x0, y0) -> (x1, y1)`
    /// and this closed rectangle (zero floating-point rounding error).
    pub fn intersects_segment(&self, x0: i32, y0: i32, x1: i32, y1: i32) -> bool {
        if !self.is_valid_area() {
            return false;
        }
        if x0.max(x1) < self.left
            || x0.min(x1) > self.right
            || y0.max(y1) < self.top
            || y0.min(y1) > self.bottom
        {
            return false;
        }
        if self.contains_point(x0, y0) || self.contains_point(x1, y1) {
            return true;
        }
        let ax = x0 as i64;
        let ay = y0 as i64;
        let bx = x1 as i64;
        let by = y1 as i64;
        let l = self.left as i64;
        let t = self.top as i64;
        let r = self.right as i64;
        let b = self.bottom as i64;
        segments_intersect(ax, ay, bx, by, l, t, r, t)
            || segments_intersect(ax, ay, bx, by, r, t, r, b)
            || segments_intersect(ax, ay, bx, by, r, b, l, b)
            || segments_intersect(ax, ay, bx, by, l, b, l, t)
    }
}

fn orient_i64(ax: i64, ay: i64, bx: i64, by: i64, cx: i64, cy: i64) -> i128 {
    ((bx - ax) as i128) * ((cy - ay) as i128) - ((by - ay) as i128) * ((cx - ax) as i128)
}

fn point_on_segment_i64(px: i64, py: i64, ax: i64, ay: i64, bx: i64, by: i64) -> bool {
    px >= ax.min(bx) && px <= ax.max(bx) && py >= ay.min(by) && py <= ay.max(by)
}

fn segments_intersect(
    ax: i64,
    ay: i64,
    bx: i64,
    by: i64,
    cx: i64,
    cy: i64,
    dx: i64,
    dy: i64,
) -> bool {
    let o1 = orient_i64(ax, ay, bx, by, cx, cy);
    let o2 = orient_i64(ax, ay, bx, by, dx, dy);
    let o3 = orient_i64(cx, cy, dx, dy, ax, ay);
    let o4 = orient_i64(cx, cy, dx, dy, bx, by);

    if ((o1 > 0 && o2 < 0) || (o1 < 0 && o2 > 0)) && ((o3 > 0 && o4 < 0) || (o3 < 0 && o4 > 0)) {
        return true;
    }
    if o1 == 0 && point_on_segment_i64(cx, cy, ax, ay, bx, by) {
        return true;
    }
    if o2 == 0 && point_on_segment_i64(dx, dy, ax, ay, bx, by) {
        return true;
    }
    if o3 == 0 && point_on_segment_i64(ax, ay, cx, cy, dx, dy) {
        return true;
    }
    if o4 == 0 && point_on_segment_i64(bx, by, cx, cy, dx, dy) {
        return true;
    }
    false
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RawUiNode {
    pub index: u32,
    pub parent_index: Option<u32>,
    pub window_id: i32,
    pub display_id: i32,
    pub window_kind: UiWindowKind,
    pub window_active: bool,
    pub window_focused: bool,
    pub window_layer: i32,
    pub window_title: String,
    pub package_name: String,
    pub class_name: String,
    pub view_id: String,
    pub text: String,
    pub content_desc: String,
    pub bounds: UiRect,
    pub clickable: bool,
    pub editable: bool,
    pub scrollable: bool,
    pub visible: bool,
    pub focused: bool,
    pub password: bool,
    pub sensitive: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct UiTreeMeta {
    pub active_window_id: i32,
    pub active_display_id: i32,
    pub active_package: String,
    pub active_app_window_count: u32,
    pub tree_truncated: bool,
    pub windows_inspected: u32,
    pub window_enumeration_complete: bool,
    pub provenance_verified: bool,
    pub frame_generation: u64,
    pub frame_timestamp_ns: i64,
    pub protected_window_detected: bool,
    pub protected_window_reason: String,
    pub sensitive_overlay_rects: Vec<UiRect>,
    pub active_window_bounds: Option<UiRect>,
    pub foreign_window_rects: Vec<UiRect>,
    pub window_changed_during_capture: bool,
}

impl Default for UiTreeMeta {
    fn default() -> Self {
        Self {
            active_window_id: -1,
            active_display_id: 0,
            active_package: String::new(),
            active_app_window_count: 1,
            tree_truncated: false,
            windows_inspected: 1,
            window_enumeration_complete: true,
            provenance_verified: true,
            frame_generation: 0,
            frame_timestamp_ns: 0,
            protected_window_detected: false,
            protected_window_reason: String::new(),
            sensitive_overlay_rects: Vec::new(),
            active_window_bounds: None,
            foreign_window_rects: Vec::new(),
            window_changed_during_capture: false,
        }
    }
}

impl UiTreeMeta {
    /// Helper for Rust unit tests constructing valid verified metadata bound to a single
    /// active application window.
    pub fn verified_for(window_id: i32, display_id: i32, package_name: &str) -> Self {
        Self {
            active_window_id: window_id,
            active_display_id: display_id,
            active_package: package_name.to_string(),
            active_app_window_count: 1,
            windows_inspected: 1,
            window_enumeration_complete: true,
            provenance_verified: true,
            ..Self::default()
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PrunedNode {
    pub id: String,
    pub snapshot_id: u64,
    pub raw_index: u32,
    pub window_id: i32,
    pub display_id: i32,
    pub package_name: String,
    pub class_short: String,
    pub view_id: String,
    pub text: String,
    pub content_desc: String,
    pub bounds: UiRect,
    pub clickable: bool,
    pub editable: bool,
    pub scrollable: bool,
    pub focused: bool,
    pub sensitive: bool,
}

#[derive(Debug, Clone)]
pub struct UiSnapshot {
    pub snapshot_id: u64,
    pub self_package: String,
    pub hud_bounds: Option<UiRect>,
    pub meta: UiTreeMeta,
    pub protected_reason: Option<String>,
    pub active_window_bounds: Option<UiRect>,
    pub active_window_layer: i32,
    pub pruned: Vec<PrunedNode>,
    pub raw_nodes: Vec<RawUiNode>,
    pub sensitive_rects: Vec<UiRect>,
    pub tree_hash: u64,
    raw_by_index: HashMap<u32, usize>,
    children_by_parent: HashMap<u32, Vec<usize>>,
    effective_sensitive: HashSet<u32>,
}

const SENSITIVE_FIELD_KEYWORDS: &[&str] = &[
    "password",
    "passwd",
    "pwd",
    "kata sandi",
    "sandi",
    "passcode",
    "passphrase",
    "otp",
    "kode otp",
    "one-time",
    "one time",
    "kode verifikasi",
    "verification code",
    "security code",
    "kode keamanan",
    "auth code",
    "login code",
    "kode masuk",
    "kode rahasia",
    "kode akses",
    "2fa",
    "mfa",
    "authenticator",
    "pin",
    "kode pin",
    "cvv",
    "cvc",
    "secret",
    "api_key",
    "api key",
    "apikey",
    "access_token",
    "auth_token",
    "private key",
    "seed phrase",
    "recovery phrase",
    "biometric",
    "passkey",
    "autofill",
];

const PROTECTED_PACKAGES_ALWAYS: &[&str] = &[
    "com.android.credentialmanager",
    "com.android.keychain",
    "com.android.biometric",
];

const PROTECTED_WINDOW_MARKERS: &[&str] = &[
    "keyguard",
    "bouncer",
    "biometric",
    "credential",
    "passkey",
    "autofill",
    "notification_shade",
    "lockscreen",
    "lock screen",
    "password manager",
    "verify your identity",
    "verifikasi identitas",
];

/// Truncates a string to at most `max_bytes` on a valid UTF-8 char boundary.
pub fn truncate_utf8_bytes(s: &str, max_bytes: usize) -> String {
    if s.len() <= max_bytes {
        return s.to_string();
    }
    let mut end = max_bytes;
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    s[..end].to_string()
}

/// Returns true if the string contains a word/phrase indicating credentials or sensitive input.
pub fn contains_sensitive_keyword(s: &str) -> bool {
    let lower = s.to_lowercase();
    for kw in SENSITIVE_FIELD_KEYWORDS {
        if contains_token_or_phrase(&lower, kw) {
            return true;
        }
    }
    false
}

/// Matches multi-word phrases via substring or single words via ASCII alphanumeric boundaries
/// so short words like "pin" do not false-positive on "shipping" or "spinning".
pub fn contains_token_or_phrase(haystack_lower: &str, needle: &str) -> bool {
    if needle.contains(' ') || needle.contains('-') || needle.contains('_') {
        return haystack_lower.contains(needle);
    }
    let bytes = haystack_lower.as_bytes();
    let nbytes = needle.as_bytes();
    if nbytes.is_empty() || nbytes.len() > bytes.len() {
        return false;
    }
    let mut start = 0;
    while let Some(pos) = haystack_lower[start..].find(needle) {
        let abs = start + pos;
        let before_ok = abs == 0 || !bytes[abs - 1].is_ascii_alphanumeric();
        let end = abs + nbytes.len();
        let after_ok = end == bytes.len() || !bytes[end].is_ascii_alphanumeric();
        if before_ok && after_ok {
            return true;
        }
        start = abs + 1;
    }
    false
}

/// Returns true if a string looks like an OTP / PIN / verification code value (including grouped
/// digits, split-box single digits, masked bullets, or short alphanumeric codes with digits).
pub fn looks_like_otp_or_code_value(s: &str) -> bool {
    let trimmed = s.trim();
    if trimmed.is_empty() || trimmed.len() > 24 {
        return false;
    }

    // Masked secret bullets/asterisks (e.g. "••••••" or "******")
    let bullet_count = trimmed
        .chars()
        .filter(|c| matches!(c, '•' | '●' | '◦' | '·' | '*'))
        .count();
    if bullet_count >= 3
        && trimmed
            .chars()
            .all(|c| matches!(c, '•' | '●' | '◦' | '·' | '*' | ' ' | '-'))
    {
        return true;
    }

    // Pure digits with optional spaces/hyphens/dots (4..=10 digits, e.g. "246813", "246 813", "246-813")
    let digit_count = trimmed.chars().filter(|c| c.is_ascii_digit()).count();
    let only_digit_sep = trimmed
        .chars()
        .all(|c| c.is_ascii_digit() || matches!(c, ' ' | '-' | '.' | '\u{00A0}'));
    if only_digit_sep && (4..=10).contains(&digit_count) {
        return true;
    }

    // Single-digit OTP cell (common in split 4-6 box OTP inputs)
    if trimmed.len() == 1 && trimmed.as_bytes()[0].is_ascii_digit() {
        return true;
    }

    // Compact alphanumeric verification token (4..=10 chars, >=2 digits, no spaces)
    if (4..=10).contains(&trimmed.len())
        && digit_count >= 2
        && trimmed
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-')
    {
        return true;
    }

    false
}

pub fn is_raw_node_sensitive(node: &RawUiNode) -> bool {
    if node.password || node.sensitive {
        return true;
    }
    if matches!(
        node.window_kind,
        UiWindowKind::InputMethod | UiWindowKind::System | UiWindowKind::AccessibilityOverlay
    ) {
        return true;
    }
    let id_part = node
        .view_id
        .rsplit('/')
        .next()
        .unwrap_or(&node.view_id);
    contains_sensitive_keyword(id_part)
        || contains_sensitive_keyword(&node.text)
        || contains_sensitive_keyword(&node.content_desc)
        || contains_sensitive_keyword(&node.window_title)
}

fn detect_protected_node_reason(node: &RawUiNode, self_package: &str) -> Option<String> {
    if !node.visible || is_self_package(&node.package_name, self_package) {
        return None;
    }
    let pkg_lower = node.package_name.to_ascii_lowercase();
    for protected_pkg in PROTECTED_PACKAGES_ALWAYS {
        if pkg_lower == *protected_pkg {
            return Some(
                "STEP:PROT_CRED Protected credential or biometric window detected.".to_string(),
            );
        }
    }

    let title_lower = node.window_title.to_lowercase();
    let id_lower = node.view_id.to_lowercase();
    let class_lower = node.class_name.to_lowercase();

    let is_sys_or_gms = pkg_lower == "com.android.systemui"
        || pkg_lower == "com.google.android.gms"
        || pkg_lower.contains("autofill")
        || pkg_lower.contains("credential")
        || pkg_lower.contains("biometric")
        || pkg_lower.contains("keyguard");

    if is_sys_or_gms {
        for marker in PROTECTED_WINDOW_MARKERS {
            if title_lower.contains(marker)
                || id_lower.contains(marker)
                || class_lower.contains(marker)
            {
                return Some(
                    "STEP:PROT_CRED Protected credential, biometric, or keyguard overlay detected."
                        .to_string(),
                );
            }
        }
    }

    if title_lower.contains("biometric")
        || title_lower.contains("passkey")
        || title_lower.contains("autofill")
        || title_lower.contains("credential manager")
    {
        return Some(
            "STEP:PROT_CRED Protected credential or autofill dialog detected.".to_string(),
        );
    }

    None
}

fn sanitize_meta_protected_reason(raw: &str) -> String {
    let trimmed = raw.trim();
    const ALLOWED_PREFIXES: &[(&str, &str)] = &[
        (
            "STEP:PROT_CRED",
            "STEP:PROT_CRED Protected credential, biometric, or keyguard overlay detected.",
        ),
        (
            "STEP:PROT_SYS_SHADE",
            "STEP:PROT_SYS_SHADE System notification shade or lockscreen active.",
        ),
        (
            "STEP:PROT_OTP",
            "STEP:PROT_OTP Protected verification code detected.",
        ),
        (
            "STEP:PROT_SECURE_DARK",
            "STEP:PROT_SECURE_DARK Dark or blank application content detected.",
        ),
        (
            "STEP:PROT_EMPTY_FRAME",
            "STEP:PROT_EMPTY_FRAME Empty or transparent frame received.",
        ),
        (
            "STEP:PROT_INSUFF_AREA",
            "STEP:PROT_INSUFF_AREA Insufficient unmasked application content area.",
        ),
    ];
    for (prefix, msg) in ALLOWED_PREFIXES {
        if trimmed.starts_with(prefix) {
            return (*msg).to_string();
        }
    }
    "STEP:PROT_CRED Protected or sensitive window active.".to_string()
}

pub fn is_self_package(package_name: &str, self_package: &str) -> bool {
    !package_name.is_empty() && package_name.eq_ignore_ascii_case(self_package)
}

pub fn is_node_inside_hud(bounds: &UiRect, hud_bounds: Option<UiRect>) -> bool {
    let Some(hud) = hud_bounds else {
        return false;
    };
    if !hud.is_valid_area() || !bounds.is_valid_area() {
        return false;
    }
    let inter = bounds.intersection_area(&hud);
    let area = bounds.area();
    area > 0 && inter * 2 >= area
}

pub fn short_class_name(class_name: &str) -> String {
    class_name
        .rsplit('.')
        .next()
        .unwrap_or("View")
        .to_string()
}

fn truncate_clean(s: &str, max_chars: usize) -> String {
    let collapsed: String = s.split_whitespace().collect::<Vec<_>>().join(" ");
    let mut out = String::new();
    for (i, ch) in collapsed.chars().enumerate() {
        if i >= max_chars {
            out.push_str("...");
            break;
        }
        out.push(ch);
    }
    out
}

fn is_redundant_container(node: &RawUiNode) -> bool {
    !node.clickable
        && !node.editable
        && !node.scrollable
        && !node.focused
        && !node.password
        && !node.sensitive
        && node.text.trim().is_empty()
        && node.content_desc.trim().is_empty()
}

fn fnv1a_update(mut hash: u64, bytes: &[u8]) -> u64 {
    const FNV_PRIME: u64 = 0x100000001b3;
    for &b in bytes {
        hash ^= b as u64;
        hash = hash.wrapping_mul(FNV_PRIME);
    }
    hash
}

fn sanitize_raw_node(mut node: RawUiNode) -> RawUiNode {
    node.package_name = truncate_utf8_bytes(&node.package_name, MAX_NODE_ID_BYTES);
    node.class_name = truncate_utf8_bytes(&node.class_name, MAX_NODE_ID_BYTES);
    node.view_id = truncate_utf8_bytes(&node.view_id, MAX_NODE_ID_BYTES);
    node.window_title = truncate_utf8_bytes(&node.window_title, MAX_NODE_ID_BYTES);
    node.text = truncate_utf8_bytes(&node.text, MAX_NODE_TEXT_BYTES);
    node.content_desc = truncate_utf8_bytes(&node.content_desc, MAX_NODE_TEXT_BYTES);
    node
}

/// Convenience metadata inference for Rust unit tests calling `UiSnapshot::build(...)` or
/// `SessionCore::step(...)` without explicit `UiTreeMeta`. Production paths ALWAYS pass explicit
/// `UiTreeMeta` via `build_with_meta` / `step_with_meta`.
pub fn infer_verified_meta_for_test_nodes(nodes: &[RawUiNode], self_package: &str) -> UiTreeMeta {
    if let Some(first_active) = nodes.iter().find(|n| {
        n.window_kind == UiWindowKind::Application
            && n.window_active
            && n.window_id >= 0
            && !n.package_name.trim().is_empty()
            && !is_self_package(&n.package_name, self_package)
    }) {
        UiTreeMeta::verified_for(
            first_active.window_id,
            first_active.display_id,
            &first_active.package_name,
        )
    } else {
        UiTreeMeta::verified_for(1, 0, "com.test.fixture")
    }
}

impl UiSnapshot {
    pub fn build(
        snapshot_id: u64,
        raw_nodes: Vec<RawUiNode>,
        self_package: &str,
        hud_bounds: Option<UiRect>,
    ) -> Self {
        let inferred_meta = infer_verified_meta_for_test_nodes(&raw_nodes, self_package);
        Self::build_with_meta(
            snapshot_id,
            raw_nodes,
            self_package,
            hud_bounds,
            inferred_meta,
        )
    }

    pub fn build_with_meta(
        snapshot_id: u64,
        raw_nodes: Vec<RawUiNode>,
        self_package: &str,
        hud_bounds: Option<UiRect>,
        mut meta: UiTreeMeta,
    ) -> Self {
        meta.active_package = truncate_utf8_bytes(&meta.active_package, MAX_NODE_ID_BYTES);
        meta.protected_window_reason =
            truncate_utf8_bytes(&meta.protected_window_reason, MAX_NODE_TEXT_BYTES);

        let raw_nodes: Vec<RawUiNode> = raw_nodes.into_iter().map(sanitize_raw_node).collect();

        let mut raw_by_index = HashMap::with_capacity(raw_nodes.len());
        let mut children_by_parent: HashMap<u32, Vec<usize>> = HashMap::new();
        for (pos, node) in raw_nodes.iter().enumerate() {
            raw_by_index.insert(node.index, pos);
            if let Some(pid) = node.parent_index {
                children_by_parent.entry(pid).or_default().push(pos);
            }
        }

        // Strict provenance & single verified active application window validation.
        // Priority 1: PROTECTED checks ALWAYS take priority over capability/enumeration/window errors.
        let mut protected_reason = if meta.protected_window_detected {
            Some(sanitize_meta_protected_reason(&meta.protected_window_reason))
        } else {
            raw_nodes
                .iter()
                .find_map(|node| detect_protected_node_reason(node, self_package))
        };

        // Priority 2: Specific enumeration & active-window failure branches (checked even when
        // `window_enumeration_complete == true` AND `provenance_verified == true`).
        if protected_reason.is_none() {
            protected_reason = if meta.windows_inspected == 0 {
                Some(
                    "STEP:WIN_EMPTY Accessibility interactive window list was empty; pausing fail-closed."
                        .to_string(),
                )
            } else if meta.active_app_window_count == 0 {
                Some(
                    "STEP:WIN_ZERO_APP No active application window found; pausing fail-closed."
                        .to_string(),
                )
            } else if meta.active_app_window_count > 1 {
                Some(
                    "STEP:WIN_MULTI_APP Multiple active application windows detected; pausing fail-closed."
                        .to_string(),
                )
            } else if meta.active_window_id < 0 {
                Some(
                    "STEP:WIN_NEG_ID Active application window ID is missing or negative; pausing fail-closed."
                        .to_string(),
                )
            } else if meta.active_display_id < 0 {
                Some(
                    "STEP:DISP_MISMATCH Active application display ID is invalid; pausing fail-closed."
                        .to_string(),
                )
            } else if meta.active_package.trim().is_empty() {
                Some(
                    "STEP:PKG_EMPTY Active application package is empty; pausing fail-closed."
                        .to_string(),
                )
            } else if is_self_package(&meta.active_package, self_package) {
                Some(
                    "STEP:PKG_SELF Active application window targets self package; pausing fail-closed."
                        .to_string(),
                )
            } else if !meta.window_enumeration_complete {
                Some(
                    "STEP:ROOT_NULL Active window root missing or interactive enumeration partial; pausing fail-closed."
                        .to_string(),
                )
            } else if meta.window_changed_during_capture {
                Some(
                    "STEP:PRE_POST_MISMATCH Active window changed during frame/tree capture; pausing fail-closed."
                        .to_string(),
                )
            } else if !meta.provenance_verified {
                Some(
                    "STEP:PROV_UNVERIFIED Frame/window provenance or HUD handoff unverified; pausing fail-closed."
                        .to_string(),
                )
            } else if meta.tree_truncated {
                Some(
                    "STEP:TREE_TRUNCATED Accessibility tree was truncated; pausing fail-closed."
                        .to_string(),
                )
            } else {
                None
            };
        }

        // Pass 1: identify directly sensitive nodes, verify active-window consistency, and compute
        // active application window bounds strictly from the verified active window.
        let mut direct_sensitive: HashSet<u32> = HashSet::new();
        let mut sensitive_windows: HashSet<i32> = HashSet::new();
        let mut sensitive_parent_groups: HashSet<(i32, Option<u32>)> = HashSet::new();
        let mut active_window_bounds: Option<UiRect> = None;
        let mut active_window_layer: i32 = 0;
        let mut visible_non_self_app_nodes = 0usize;
        let mut matched_active_app_nodes = 0usize;

        for node in &raw_nodes {
            if !node.visible || !node.bounds.is_valid_area() {
                continue;
            }
            if is_self_package(&node.package_name, self_package)
                || is_node_inside_hud(&node.bounds, hud_bounds)
            {
                continue;
            }

            if node.window_kind == UiWindowKind::Application {
                visible_non_self_app_nodes += 1;
                if node.window_active
                    && node.window_id == meta.active_window_id
                    && node.display_id == meta.active_display_id
                    && !node.package_name.trim().is_empty()
                {
                    if matched_active_app_nodes == 0 {
                        active_window_layer = node.window_layer;
                    } else {
                        active_window_layer = active_window_layer.max(node.window_layer);
                    }
                    matched_active_app_nodes += 1;
                    active_window_bounds = Some(match active_window_bounds {
                        None => node.bounds,
                        Some(prev) => UiRect {
                            left: prev.left.min(node.bounds.left),
                            top: prev.top.min(node.bounds.top),
                            right: prev.right.max(node.bounds.right),
                            bottom: prev.bottom.max(node.bounds.bottom),
                        },
                    });
                }
            }

            if is_raw_node_sensitive(node) {
                direct_sensitive.insert(node.index);
                if node.window_kind == UiWindowKind::Application {
                    sensitive_windows.insert(node.window_id);
                    sensitive_parent_groups.insert((node.window_id, node.parent_index));
                    sensitive_parent_groups.insert((node.window_id, Some(node.index)));
                }
            }
        }

        // If visible application nodes exist yet NONE belong to the verified active application
        // window (e.g. only inactive/other-window nodes were supplied), fail closed — NEVER leak
        // another window's nodes or fall back to an alternative region!
        if protected_reason.is_none()
            && visible_non_self_app_nodes > 0
            && matched_active_app_nodes == 0
        {
            protected_reason = Some(
                "STEP:NO_ACTIVE_NODES No visible nodes matched verified active application window; pausing fail-closed."
                    .to_string(),
            );
        }

        // Pass 2: propagate cross-node sensitivity (siblings, parent/child, and window-wide OTP/code values).
        let mut effective_sensitive: HashSet<u32> = direct_sensitive.clone();
        for node in &raw_nodes {
            if !node.visible || !node.bounds.is_valid_area() {
                continue;
            }
            if is_self_package(&node.package_name, self_package)
                || is_node_inside_hud(&node.bounds, hud_bounds)
            {
                continue;
            }
            if effective_sensitive.contains(&node.index) {
                continue;
            }

            let in_sensitive_window = sensitive_windows.contains(&node.window_id);
            let shares_sensitive_group =
                sensitive_parent_groups.contains(&(node.window_id, node.parent_index));
            let has_sensitive_child = children_by_parent
                .get(&node.index)
                .is_some_and(|cs| cs.iter().any(|&p| direct_sensitive.contains(&raw_nodes[p].index)));

            let text_is_code = looks_like_otp_or_code_value(&node.text)
                || looks_like_otp_or_code_value(&node.content_desc);

            if (in_sensitive_window && (text_is_code || node.editable))
                || (shares_sensitive_group && (text_is_code || node.editable))
                || (has_sensitive_child && (node.editable || text_is_code))
            {
                effective_sensitive.insert(node.index);
            }
        }

        let mut pruned = Vec::new();
        let mut sensitive_rects: Vec<UiRect> = meta
            .sensitive_overlay_rects
            .iter()
            .copied()
            .filter(UiRect::is_valid_area)
            .collect();
        let mut seen_dedup: HashSet<(i32, i32, i32, i32, i32, String, String, bool, bool)> =
            HashSet::new();
        let mut next_id = 1usize;

        for node in &raw_nodes {
            if !node.visible || !node.bounds.is_valid_area() {
                continue;
            }
            if is_self_package(&node.package_name, self_package)
                || is_node_inside_hud(&node.bounds, hud_bounds)
            {
                continue;
            }

            let sensitive = effective_sensitive.contains(&node.index);
            if sensitive {
                sensitive_rects.push(node.bounds);
            }

            // Never expose System (status bar / notifications / heads-up), IME (keyboard),
            // overlay windows, or non-active application windows in the pruned UI tree sent to Gemini.
            if node.window_kind != UiWindowKind::Application
                || node.window_id != meta.active_window_id
                || node.display_id != meta.active_display_id
            {
                if !sensitive && node.window_kind != UiWindowKind::Application {
                    sensitive_rects.push(node.bounds);
                }
                continue;
            }

            if is_redundant_container(node) && !sensitive {
                continue;
            }

            let masked_text = if sensitive {
                REDACTED_LABEL.to_string()
            } else {
                truncate_clean(&node.text, 80)
            };
            let masked_desc = if sensitive {
                REDACTED_LABEL.to_string()
            } else {
                truncate_clean(&node.content_desc, 80)
            };
            let short_id = node
                .view_id
                .rsplit('/')
                .next()
                .unwrap_or("")
                .to_string();

            let dedup_key = (
                node.window_id,
                node.bounds.left,
                node.bounds.top,
                node.bounds.right,
                node.bounds.bottom,
                masked_text.clone(),
                masked_desc.clone(),
                node.clickable,
                node.editable,
            );
            if !seen_dedup.insert(dedup_key) {
                continue;
            }

            pruned.push(PrunedNode {
                id: format!("#{next_id}"),
                snapshot_id,
                raw_index: node.index,
                window_id: node.window_id,
                display_id: node.display_id,
                package_name: node.package_name.clone(),
                class_short: short_class_name(&node.class_name),
                view_id: short_id,
                text: masked_text,
                content_desc: masked_desc,
                bounds: node.bounds,
                clickable: node.clickable,
                editable: node.editable,
                scrollable: node.scrollable,
                focused: node.focused,
                sensitive,
            });
            next_id += 1;
        }

        let mut tree_hash: u64 = 0xcbf29ce484222325;
        tree_hash = fnv1a_update(tree_hash, &meta.active_window_id.to_le_bytes());
        tree_hash = fnv1a_update(tree_hash, &meta.active_display_id.to_le_bytes());
        tree_hash = fnv1a_update(tree_hash, meta.active_package.as_bytes());
        for p in &pruned {
            tree_hash = fnv1a_update(tree_hash, p.id.as_bytes());
            tree_hash = fnv1a_update(tree_hash, &p.window_id.to_le_bytes());
            tree_hash = fnv1a_update(tree_hash, p.package_name.as_bytes());
            tree_hash = fnv1a_update(tree_hash, p.class_short.as_bytes());
            tree_hash = fnv1a_update(tree_hash, p.view_id.as_bytes());
            tree_hash = fnv1a_update(tree_hash, p.text.as_bytes());
            tree_hash = fnv1a_update(tree_hash, p.content_desc.as_bytes());
            tree_hash = fnv1a_update(tree_hash, &p.bounds.left.to_le_bytes());
            tree_hash = fnv1a_update(tree_hash, &p.bounds.top.to_le_bytes());
            tree_hash = fnv1a_update(tree_hash, &p.bounds.right.to_le_bytes());
            tree_hash = fnv1a_update(tree_hash, &p.bounds.bottom.to_le_bytes());
            let flags = (p.clickable as u8)
                | ((p.editable as u8) << 1)
                | ((p.scrollable as u8) << 2)
                | ((p.focused as u8) << 3)
                | ((p.sensitive as u8) << 4);
            tree_hash = fnv1a_update(tree_hash, &[flags]);
        }

        // Prefer explicit verified active window bounds when provided by AccessibilityWindowInfo.
        let resolved_active_bounds = meta
            .active_window_bounds
            .filter(UiRect::is_valid_area)
            .or(active_window_bounds);

        Self {
            snapshot_id,
            self_package: self_package.to_string(),
            hud_bounds,
            meta,
            protected_reason,
            active_window_bounds: resolved_active_bounds,
            active_window_layer,
            pruned,
            raw_nodes,
            sensitive_rects,
            tree_hash,
            raw_by_index,
            children_by_parent,
            effective_sensitive,
        }
    }

    pub fn is_node_effectively_sensitive(&self, raw_index: u32) -> bool {
        self.effective_sensitive.contains(&raw_index)
            || self.raw_node(raw_index).is_some_and(is_raw_node_sensitive)
    }

    pub fn find_by_id(&self, id: &str) -> Option<&PrunedNode> {
        let normalized = id.trim();
        self.pruned.iter().find(|n| n.id == normalized)
    }

    pub fn raw_node(&self, raw_index: u32) -> Option<&RawUiNode> {
        self.raw_by_index
            .get(&raw_index)
            .and_then(|&pos| self.raw_nodes.get(pos))
    }

    /// Returns true if `candidate_index` is a strict descendant of `ancestor_index` in the
    /// same window hierarchy.
    pub fn is_descendant_of(&self, candidate_index: u32, ancestor_index: u32) -> bool {
        if candidate_index == ancestor_index {
            return false;
        }
        let mut cur = self.raw_node(candidate_index).and_then(|n| n.parent_index);
        let mut hops = 0usize;
        while let Some(pid) = cur {
            if pid == ancestor_index {
                return true;
            }
            hops += 1;
            if hops >= 32 {
                break;
            }
            cur = self.raw_node(pid).and_then(|n| n.parent_index);
        }
        false
    }

    /// Returns all visible raw nodes whose bounds contain (x, y), ordered highest window layer first,
    /// then smallest-area first.
    pub fn hit_test_raw(&self, x: i32, y: i32) -> Vec<&RawUiNode> {
        let mut hits: Vec<&RawUiNode> = self
            .raw_nodes
            .iter()
            .filter(|n| n.visible && n.bounds.contains_point(x, y))
            .collect();
        hits.sort_by(|a, b| {
            b.window_layer
                .cmp(&a.window_layer)
                .then_with(|| a.bounds.area().cmp(&b.bounds.area()))
        });
        hits
    }

    /// Collects the node itself and up to `max_ancestors` parent nodes (never siblings or descendants).
    pub fn ancestor_nodes(&self, raw_index: u32, max_ancestors: usize) -> Vec<&RawUiNode> {
        let mut out = Vec::new();
        let mut visited = HashSet::new();
        if let Some(node) = self.raw_node(raw_index) {
            visited.insert(node.index);
            out.push(node);

            let mut cur_parent = node.parent_index;
            let mut depth = 0;
            while let Some(pid) = cur_parent {
                if depth >= max_ancestors {
                    break;
                }
                if let Some(pnode) = self.raw_node(pid) {
                    if visited.insert(pnode.index) {
                        out.push(pnode);
                    }
                    cur_parent = pnode.parent_index;
                } else {
                    break;
                }
                depth += 1;
            }
        }
        out
    }

    /// Collects the node itself, up to `max_ancestors` parents, and up to `max_descendants` children/subtree nodes.
    pub fn related_context_nodes(
        &self,
        raw_index: u32,
        max_ancestors: usize,
        max_descendants: usize,
    ) -> Vec<&RawUiNode> {
        let mut out = Vec::new();
        let mut visited = HashSet::new();

        if let Some(node) = self.raw_node(raw_index) {
            visited.insert(node.index);
            out.push(node);

            let mut cur_parent = node.parent_index;
            let mut depth = 0;
            while let Some(pid) = cur_parent {
                if depth >= max_ancestors {
                    break;
                }
                if let Some(pnode) = self.raw_node(pid) {
                    if visited.insert(pnode.index) {
                        out.push(pnode);
                    }
                    cur_parent = pnode.parent_index;
                } else {
                    break;
                }
                depth += 1;
            }

            let mut queue = std::collections::VecDeque::new();
            queue.push_back(node.index);
            let mut desc_count = 0;
            while let Some(curr) = queue.pop_front() {
                if let Some(children) = self.children_by_parent.get(&curr) {
                    for &cpos in children {
                        if desc_count >= max_descendants {
                            break;
                        }
                        let cnode = &self.raw_nodes[cpos];
                        if visited.insert(cnode.index) {
                            out.push(cnode);
                            desc_count += 1;
                            queue.push_back(cnode.index);
                        }
                    }
                }
                if desc_count >= max_descendants {
                    break;
                }
            }
        }
        out
    }

    /// Canonical signature of the node's ancestor chain (up to 4 ancestors) to detect semantic
    /// container changes even when a child sublabel stays identical.
    pub fn ancestor_signature(&self, raw_index: u32) -> String {
        let mut parts = Vec::new();
        let mut cur = self.raw_node(raw_index);
        let mut depth = 0;
        while let Some(n) = cur {
            let lbl = if !n.text.trim().is_empty() {
                n.text.trim().to_lowercase()
            } else {
                n.content_desc.trim().to_lowercase()
            };
            let id_tail = n.view_id.rsplit('/').next().unwrap_or("").to_lowercase();
            let cls = short_class_name(&n.class_name).to_lowercase();
            parts.push(format!("{}|{}|{}|{}", n.window_id, cls, id_tail, lbl));
            depth += 1;
            if depth >= 5 {
                break;
            }
            cur = n.parent_index.and_then(|pid| self.raw_node(pid));
        }
        parts.join("<-")
    }

    /// Compact, secret-redacted representation of the pruned tree for Gemini prompts,
    /// strictly bounded by `MAX_PROMPT_TREE_BYTES`.
    pub fn render_for_prompt(&self) -> String {
        let mut out = String::new();
        out.push_str(&format!("snapshot_id={}\n", self.snapshot_id));
        if self.pruned.is_empty() {
            out.push_str("(no interactive or visible nodes)\n");
            return out;
        }
        for n in &self.pruned {
            let mut line = String::new();
            line.push_str(&n.id);
            line.push(' ');
            line.push_str(&n.class_short);
            if !n.view_id.is_empty() {
                line.push_str(" id=");
                line.push_str(&n.view_id);
            }
            if !n.text.is_empty() {
                line.push_str(" text=\"");
                line.push_str(&n.text.replace('"', "'"));
                line.push('"');
            }
            if !n.content_desc.is_empty() && n.content_desc != n.text {
                line.push_str(" desc=\"");
                line.push_str(&n.content_desc.replace('"', "'"));
                line.push('"');
            }
            line.push_str(&format!(
                " bounds=({},{},{},{})",
                n.bounds.left, n.bounds.top, n.bounds.right, n.bounds.bottom
            ));
            let mut flags = Vec::new();
            if n.clickable {
                flags.push("click");
            }
            if n.editable {
                flags.push("edit");
            }
            if n.scrollable {
                flags.push("scroll");
            }
            if n.focused {
                flags.push("focus");
            }
            if n.sensitive {
                flags.push("SENSITIVE");
            }
            if !flags.is_empty() {
                line.push_str(" [");
                line.push_str(&flags.join(","));
                line.push(']');
            }
            line.push('\n');

            if out.len() + line.len() > MAX_PROMPT_TREE_BYTES {
                out.push_str("...(prompt tree byte budget reached)\n");
                break;
            }
            out.push_str(&line);
        }
        out
    }
}
