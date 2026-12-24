use std::collections::{HashMap, HashSet};

pub const REDACTED_LABEL: &str = "[REDACTED_SENSITIVE]";
pub const DEFAULT_SELF_PACKAGE: &str = "dev.agentdroid";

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
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RawUiNode {
    pub index: u32,
    pub parent_index: Option<u32>,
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

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PrunedNode {
    pub id: String,
    pub snapshot_id: u64,
    pub raw_index: u32,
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
    pub pruned: Vec<PrunedNode>,
    pub raw_nodes: Vec<RawUiNode>,
    pub sensitive_rects: Vec<UiRect>,
    pub tree_hash: u64,
    raw_by_index: HashMap<u32, usize>,
    children_by_parent: HashMap<u32, Vec<usize>>,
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
];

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

pub fn is_raw_node_sensitive(node: &RawUiNode) -> bool {
    if node.password || node.sensitive {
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

fn short_class_name(class_name: &str) -> String {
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

impl UiSnapshot {
    pub fn build(
        snapshot_id: u64,
        raw_nodes: Vec<RawUiNode>,
        self_package: &str,
        hud_bounds: Option<UiRect>,
    ) -> Self {
        let mut raw_by_index = HashMap::with_capacity(raw_nodes.len());
        let mut children_by_parent: HashMap<u32, Vec<usize>> = HashMap::new();
        for (pos, node) in raw_nodes.iter().enumerate() {
            raw_by_index.insert(node.index, pos);
            if let Some(pid) = node.parent_index {
                children_by_parent.entry(pid).or_default().push(pos);
            }
        }

        let mut pruned = Vec::new();
        let mut sensitive_rects = Vec::new();
        let mut seen_dedup: HashSet<(i32, i32, i32, i32, String, String, bool, bool)> =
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

            let sensitive = is_raw_node_sensitive(node);
            if sensitive {
                sensitive_rects.push(node.bounds);
            }

            if is_redundant_container(node) {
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

            // Deduplicate identical stacked wrappers with exact same bounds & semantics.
            let dedup_key = (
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
        for p in &pruned {
            tree_hash = fnv1a_update(tree_hash, p.id.as_bytes());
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

        Self {
            snapshot_id,
            self_package: self_package.to_string(),
            hud_bounds,
            pruned,
            raw_nodes,
            sensitive_rects,
            tree_hash,
            raw_by_index,
            children_by_parent,
        }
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

    /// Returns all visible raw nodes whose bounds contain (x, y), ordered smallest-area first.
    pub fn hit_test_raw(&self, x: i32, y: i32) -> Vec<&RawUiNode> {
        let mut hits: Vec<&RawUiNode> = self
            .raw_nodes
            .iter()
            .filter(|n| n.visible && n.bounds.contains_point(x, y))
            .collect();
        hits.sort_by_key(|n| n.bounds.area());
        hits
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

    /// Compact, secret-redacted representation of the pruned tree for Gemini prompts.
    pub fn render_for_prompt(&self) -> String {
        let mut out = String::new();
        out.push_str(&format!("snapshot_id={}\n", self.snapshot_id));
        if self.pruned.is_empty() {
            out.push_str("(no interactive or visible nodes)\n");
            return out;
        }
        for n in &self.pruned {
            out.push_str(&n.id);
            out.push(' ');
            out.push_str(&n.class_short);
            if !n.view_id.is_empty() {
                out.push_str(" id=");
                out.push_str(&n.view_id);
            }
            if !n.text.is_empty() {
                out.push_str(" text=\"");
                out.push_str(&n.text.replace('"', "'"));
                out.push('"');
            }
            if !n.content_desc.is_empty() && n.content_desc != n.text {
                out.push_str(" desc=\"");
                out.push_str(&n.content_desc.replace('"', "'"));
                out.push('"');
            }
            out.push_str(&format!(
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
                out.push_str(" [");
                out.push_str(&flags.join(","));
                out.push(']');
            }
            out.push('\n');
        }
        out
    }
}
