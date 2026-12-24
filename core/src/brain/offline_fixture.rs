use serde_json::json;

use crate::brain::{
    BrainDecision, BrainError, BrainProvider, BrainRequest, CancelSignal, RawToolCall,
    ScrollDirection,
};

/// Exclusive synthetic target package that the offline scripted provider is permitted to drive.
pub const OFFLINE_FIXTURE_TARGET_PACKAGE: &str = "dev.agentdroid.fixturetarget";

/// Deterministic offline scripted provider compiled ONLY when the non-default Cargo feature
/// `offline-test-provider` is enabled. Never performs network I/O, never requires an API key,
/// never weakens safety/privacy guards, and refuses to operate outside `dev.agentdroid.fixturetarget`.
#[derive(Debug, Default)]
pub struct OfflineFixtureBrain;

impl OfflineFixtureBrain {
    pub fn new() -> Self {
        Self
    }
}

fn find_node_id_containing(pruned_tree_text: &str, needle_lower: &str) -> Option<String> {
    for line in pruned_tree_text.lines() {
        let trimmed = line.trim();
        if !trimmed.starts_with('#') {
            continue;
        }
        if trimmed.to_lowercase().contains(needle_lower) {
            if let Some(id) = trimmed.split_whitespace().next() {
                if id.starts_with('#') && id.len() >= 2 && id[1..].bytes().all(|b| b.is_ascii_digit()) {
                    return Some(id.to_string());
                }
            }
        }
    }
    None
}

fn make_decision(call: RawToolCall, step_index: u32) -> BrainDecision {
    let name = call.tool_name().to_string();
    let call_id = format!("offline-call-{step_index}");
    BrainDecision {
        tool_call: call,
        call_id: Some(call_id.clone()),
        model_parts: vec![json!({
            "functionCall": {
                "id": call_id,
                "name": name,
                "args": {}
            }
        })],
        thought_signature: Some(format!("offline-sig-{step_index}")),
    }
}

impl BrainProvider for OfflineFixtureBrain {
    fn decide(
        &self,
        req: &BrainRequest,
        cancel: &CancelSignal,
        expected_epoch: u64,
    ) -> Result<BrainDecision, BrainError> {
        if cancel.is_cancelled_for(expected_epoch) {
            return Err(BrainError::Cancelled);
        }

        // Strict target package restriction: ONLY interact with dev.agentdroid.fixturetarget!
        if !req
            .active_package
            .eq_ignore_ascii_case(OFFLINE_FIXTURE_TARGET_PACKAGE)
        {
            if req.history.is_empty() {
                return Ok(make_decision(
                    RawToolCall::OpenApp {
                        package_name: OFFLINE_FIXTURE_TARGET_PACKAGE.to_string(),
                    },
                    req.step_index,
                ));
            }
            return Ok(make_decision(
                RawToolCall::Done {
                    summary: format!(
                        "Offline test provider refused non-fixture package `{}` (restricted to `{}`).",
                        req.active_package, OFFLINE_FIXTURE_TARGET_PACKAGE
                    ),
                },
                req.step_index,
            ));
        }

        let cmd = req.command.to_lowercase();
        let acted_in_fixture = req
            .history
            .iter()
            .any(|h| h.tool_name != "open_app");

        if acted_in_fixture {
            return Ok(make_decision(
                RawToolCall::Done {
                    summary: format!(
                        "Offline fixture scenario `{}` completed safely (step {}).",
                        req.command, req.step_index
                    ),
                },
                req.step_index,
            ));
        }

        if cmd.contains("risk") || cmd.contains("confirm") || cmd.contains("delete") {
            if let Some(nid) = find_node_id_containing(&req.pruned_tree_text, "delete fixture") {
                return Ok(make_decision(RawToolCall::TapNode { node_id: nid }, req.step_index));
            }
        }

        if cmd.contains("scroll") || cmd.contains("swipe") {
            let cx = (req.display_width / 2) as i32;
            let cy = (req.display_height * 60 / 100) as i32;
            let dist = ((req.display_height / 4) as i32).clamp(80, 400);
            return Ok(make_decision(
                RawToolCall::Scroll {
                    direction: ScrollDirection::Down,
                    x: Some(cx),
                    y: Some(cy),
                    distance_px: Some(dist),
                },
                req.step_index,
            ));
        }

        if cmd.contains("wait") {
            return Ok(make_decision(
                RawToolCall::Wait { duration_ms: 400 },
                req.step_index,
            ));
        }

        // Default smoke: tap parent button with decorative child ("Open profile") via TapNode.
        if let Some(nid) = find_node_id_containing(&req.pruned_tree_text, "open profile") {
            return Ok(make_decision(RawToolCall::TapNode { node_id: nid }, req.step_index));
        }

        Ok(make_decision(
            RawToolCall::Done {
                summary: "Offline fixture screen observed; no matching synthetic button found."
                    .to_string(),
            },
            req.step_index,
        ))
    }

    fn allowed_target_package(&self) -> Option<&'static str> {
        Some(OFFLINE_FIXTURE_TARGET_PACKAGE)
    }
}
