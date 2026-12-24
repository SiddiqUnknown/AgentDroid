use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

use agentdroid_core::brain::{
    BrainDecision, BrainError, BrainProvider, BrainRequest, CancelSignal, RawToolCall,
    ScrollDirection,
};
use agentdroid_core::frame::{self, FrameMetadata};
use agentdroid_core::session::{
    ActionExecutionResult, AgentError, AgentState, ResolveOutcome, SessionConfig, SessionCore,
    StepOutcome,
};
use agentdroid_core::tree::{
    RawUiNode, UiRect, UiTreeMeta, UiWindowKind, DEFAULT_SELF_PACKAGE,
};
use serde_json::json;

fn make_non_black_rgba(width: u32, height: u32, row_stride: u32, pixel_stride: u32, seed: u8) -> Vec<u8> {
    let total = (height as usize) * (row_stride as usize);
    let mut buf = vec![0u8; total];
    for y in 0..height as usize {
        for x in 0..width as usize {
            let off = y * (row_stride as usize) + x * (pixel_stride as usize);
            buf[off] = ((x as u8).wrapping_add(seed)).max(40);
            buf[off + 1] = ((y as u8).wrapping_add(seed.wrapping_mul(3))).max(50);
            buf[off + 2] = 180;
            buf[off + 3] = 255;
        }
    }
    buf
}

fn make_node(
    index: u32,
    parent: Option<u32>,
    pkg: &str,
    text: &str,
    bounds: UiRect,
    clickable: bool,
) -> RawUiNode {
    RawUiNode {
        index,
        parent_index: parent,
        window_id: 1,
        display_id: 0,
        window_kind: UiWindowKind::Application,
        window_active: true,
        window_focused: true,
        window_layer: 1,
        window_title: String::new(),
        package_name: pkg.to_string(),
        class_name: "android.widget.Button".to_string(),
        view_id: format!("com.example:id/node_{index}"),
        text: text.to_string(),
        content_desc: String::new(),
        bounds,
        clickable,
        editable: false,
        scrollable: false,
        visible: true,
        focused: false,
        password: false,
        sensitive: false,
    }
}

fn rect(l: i32, t: i32, r: i32, b: i32) -> UiRect {
    UiRect {
        left: l,
        top: t,
        right: r,
        bottom: b,
    }
}

fn fixture_meta() -> UiTreeMeta {
    UiTreeMeta {
        active_window_id: 1,
        active_display_id: 0,
        active_package: "fixture.app".into(),
        windows_inspected: 2,
        ..UiTreeMeta::default()
    }
}

fn decision(call: RawToolCall) -> Result<BrainDecision, BrainError> {
    Ok(BrainDecision {
        tool_call: call,
        call_id: None,
        model_parts: vec![json!({"functionCall": {"name": "fixture", "args": {}}})],
        thought_signature: None,
    })
}

fn ingest_frame(s: &SessionCore, seed: u8) -> u64 {
    let rgba = make_non_black_rgba(320, 640, 1280, 4, seed);
    frame::ingest_rgba_for_session(
        s.session_id(),
        &rgba,
        320,
        640,
        1280,
        4,
        FrameMetadata::fullscreen(320, 640),
    )
    .unwrap()
}

struct ScriptedBrain {
    calls: AtomicUsize,
    responses: Mutex<Vec<Result<BrainDecision, BrainError>>>,
    captured_requests: Mutex<Vec<BrainRequest>>,
}

impl ScriptedBrain {
    fn new(responses: Vec<Result<BrainDecision, BrainError>>) -> Arc<Self> {
        Arc::new(Self {
            calls: AtomicUsize::new(0),
            responses: Mutex::new(responses),
            captured_requests: Mutex::new(Vec::new()),
        })
    }

    fn call_count(&self) -> usize {
        self.calls.load(Ordering::SeqCst)
    }
}

impl BrainProvider for ScriptedBrain {
    fn decide(
        &self,
        req: &BrainRequest,
        cancel: &CancelSignal,
        expected_epoch: u64,
    ) -> Result<BrainDecision, BrainError> {
        if cancel.is_cancelled_for(expected_epoch) {
            return Err(BrainError::Cancelled);
        }
        self.calls.fetch_add(1, Ordering::SeqCst);
        self.captured_requests.lock().unwrap().push(req.clone());
        let mut guard = self.responses.lock().unwrap();
        if guard.is_empty() {
            Ok(BrainDecision {
                tool_call: RawToolCall::Done {
                    summary: "completed".to_string(),
                },
                call_id: None,
                model_parts: vec![json!({
                    "functionCall": { "name": "done", "args": { "summary": "completed" } }
                })],
                thought_signature: None,
            })
        } else {
            guard.remove(0)
        }
    }
}

// ============================================================================
// R2-1 (P0): Composite dark app + bright overlay, enumeration/provenance, HUD positive flow
// ============================================================================

/// Converted probe from independent.rs: dark app surface with bright interior overlay
/// (whose rect is in `sensitive_overlay_rects`) MUST fail-closed (Paused) with ZERO provider calls.
#[test]
fn r2_p0_dark_app_with_bright_interior_overlay_pauses_zero_provider_calls() {
    let brain = ScriptedBrain::new(vec![]);
    let s = SessionCore::with_provider(SessionConfig::default(), "fixture".into(), brain.clone()).unwrap();
    s.start("privacy fixture".into()).unwrap();

    // All-black app surface EXCEPT a bright interior overlay at (20,250,300,290).
    let mut rgba = vec![0u8; 320 * 640 * 4];
    for y in 250..290 {
        for x in 20..300 {
            let i = (y * 320 + x) * 4;
            rgba[i..i + 4].fill(255);
        }
    }
    let fid = frame::ingest_rgba_for_session(
        s.session_id(),
        &rgba,
        320,
        640,
        1280,
        4,
        FrameMetadata::fullscreen(320, 640),
    )
    .unwrap();
    let nodes = vec![
        make_node(1, None, "fixture.app", "", rect(0, 0, 320, 640), false),
        make_node(2, Some(1), "fixture.app", "PRIVATE_FIXTURE_VALUE", rect(20, 100, 190, 160), false),
    ];
    let mut meta = fixture_meta();
    meta.sensitive_overlay_rects.push(rect(20, 250, 300, 290));

    let outcome = s.step_with_meta(fid, nodes, meta).unwrap();
    assert!(
        matches!(outcome, StepOutcome::Paused { .. }),
        "dark composite app + bright overlay must pause fail-closed, got {outcome:?}"
    );
    assert_eq!(s.state(), AgentState::Paused);
    assert_eq!(
        brain.call_count(),
        0,
        "must make ZERO provider calls when unmasked app area is dark"
    );
}

/// P0: Failed/partial window enumeration, unverified HUD/frame provenance, insufficient unmasked
/// app area, and visibility == false MUST all pause fail-closed with ZERO provider calls.
#[test]
fn r2_p0_incomplete_enumeration_unverified_provenance_and_insufficient_area_fail_closed() {
    let brain = ScriptedBrain::new(vec![]);
    let s = SessionCore::with_provider(SessionConfig::default(), "fixture".into(), brain.clone()).unwrap();
    s.start("privacy provenance checks".into()).unwrap();

    let normal_nodes = vec![make_node(1, None, "fixture.app", "Regular", rect(20, 100, 200, 180), true)];
    let fid = ingest_frame(&s, 22);

    // 1. Failed / partial window enumeration (`window_enumeration_complete = false`)
    let out_enum = s
        .step_with_meta(
            fid,
            normal_nodes.clone(),
            UiTreeMeta {
                window_enumeration_complete: false,
                ..fixture_meta()
            },
        )
        .unwrap();
    assert!(matches!(out_enum, StepOutcome::Paused { .. }));
    assert_eq!(brain.call_count(), 0);
    s.resume().unwrap();

    // 2. Unverified provenance / HUD handoff (`provenance_verified = false`)
    let out_prov = s
        .step_with_meta(
            fid,
            normal_nodes.clone(),
            UiTreeMeta {
                provenance_verified: false,
                ..fixture_meta()
            },
        )
        .unwrap();
    assert!(matches!(out_prov, StepOutcome::Paused { .. }));
    assert_eq!(brain.call_count(), 0);
    s.resume().unwrap();

    // 3. Overlay masks covering almost entire app area (insufficient unmasked area < 15%)
    let out_area = s
        .step_with_meta(
            fid,
            normal_nodes.clone(),
            UiTreeMeta {
                sensitive_overlay_rects: vec![rect(0, 0, 320, 620)],
                ..fixture_meta()
            },
        )
        .unwrap();
    assert!(matches!(out_area, StepOutcome::Paused { .. }));
    assert_eq!(brain.call_count(), 0);
    s.resume().unwrap();

    // 4. visibility == false frame
    let rgba = make_non_black_rgba(320, 640, 1280, 4, 44);
    let fid_invis = frame::ingest_rgba_for_session(
        s.session_id(),
        &rgba,
        320,
        640,
        1280,
        4,
        FrameMetadata {
            content_visible: false,
            ..FrameMetadata::fullscreen(320, 640)
        },
    )
    .unwrap();
    let out_invis = s.step_with_meta(fid_invis, normal_nodes, fixture_meta()).unwrap();
    assert!(matches!(out_invis, StepOutcome::Paused { .. }));
    assert_eq!(brain.call_count(), 0);
}

/// Converted positive probe from independent.rs: normal control flow with HUD overlay, OTP
/// masking in prompt & JPEG, normal TapNode, and positive Confirmation still work seamlessly.
#[test]
fn r2_p0_positive_hud_steady_tap_confirm_and_jpeg_masking() {
    let brain = ScriptedBrain::new(vec![
        decision(RawToolCall::TapNode { node_id: "#1".into() }),
        decision(RawToolCall::TapNode { node_id: "#1".into() }),
    ]);
    let s = SessionCore::with_provider(SessionConfig::default(), "fixture".into(), brain.clone()).unwrap();
    s.start("synthetic flow".into()).unwrap();

    let hud = rect(220, 20, 318, 100);
    s.set_hud_bounds(Some(hud));
    let overlay = make_node(10, None, DEFAULT_SELF_PACKAGE, "HUD_FIXTURE", hud, true);
    let mut nodes = vec![
        make_node(1, None, "fixture.app", "Open profile", rect(20, 100, 190, 160), true),
        overlay,
        make_node(12, None, "fixture.app", "Verification code", rect(20, 250, 200, 290), false),
        make_node(13, None, "fixture.app", "246813", rect(20, 310, 200, 370), false),
    ];

    let StepOutcome::ExecuteAction { action_id, .. } =
        s.step_with_meta(ingest_frame(&s, 12), nodes.clone(), fixture_meta()).unwrap()
    else {
        panic!("expected ExecuteAction for Open profile");
    };
    s.verify_before_execute(action_id.clone(), nodes.clone(), fixture_meta(), 320, 640, 0, 0).unwrap();
    s.report(action_id, ActionExecutionResult { success: true, message: "fixture clicked".into() }).unwrap();

    let req = brain.captured_requests.lock().unwrap()[0].clone();
    assert!(!req.pruned_tree_text.contains("246813"));
    assert!(!req.pruned_tree_text.contains("HUD_FIXTURE"));
    assert_eq!(&req.jpeg_bytes[0..2], &[0xFF, 0xD8]);

    // Positive confirmation flow
    nodes[0].text = "Delete fixture".into();
    let StepOutcome::NeedsConfirmation { confirmation } =
        s.step_with_meta(ingest_frame(&s, 80), nodes.clone(), fixture_meta()).unwrap()
    else {
        panic!("expected NeedsConfirmation for Delete fixture");
    };
    s.refresh_snapshot_with_meta(nodes.clone(), fixture_meta());
    let ResolveOutcome::Approved { action_id, .. } = s.resolve(confirmation.confirm_id, true).unwrap() else {
        panic!("expected Approved");
    };
    s.verify_before_execute(action_id, nodes, fixture_meta(), 320, 640, 0, 0).unwrap();
}

// ============================================================================
// R2-2 (P1): TapNode with decorative child label + Swipe/Scroll target replacement
// ============================================================================

/// Converted probe from independent.rs: TapNode on clickable button "Open profile" with decorative
/// child TextView "Profile" at center MUST pass live verification on identical tree, while an
/// occluding/replacing sibling or popup control MUST be rejected!
#[test]
fn r2_p1_tap_node_parent_with_child_label_positive_and_occluded_negative() {
    let nodes = vec![
        make_node(1, None, "fixture.app", "Open profile", rect(20, 100, 190, 160), true),
        make_node(2, Some(1), "fixture.app", "Profile", rect(50, 110, 160, 150), false),
    ];
    let brain = ScriptedBrain::new(vec![decision(RawToolCall::TapNode { node_id: "#1".into() })]);
    let s = SessionCore::with_provider(SessionConfig::default(), "fixture".into(), brain).unwrap();
    s.start("Open profile".into()).unwrap();

    let StepOutcome::ExecuteAction { action_id, .. } =
        s.step_with_meta(ingest_frame(&s, 12), nodes.clone(), fixture_meta()).unwrap()
    else {
        panic!("expected ExecuteAction");
    };

    // Positive: identical tree with decorative child label MUST PASS!
    assert!(
        s.verify_before_execute(action_id.clone(), nodes.clone(), fixture_meta(), 320, 640, 0, 0).is_ok(),
        "TapNode on parent button with decorative child label must pass live verification"
    );

    // Negative 1: unrelated covering sibling/popup button appears over center of Open profile -> MUST REJECT!
    let mut occluded = nodes.clone();
    occluded.push(make_node(99, None, "fixture.app", "Dismiss Banner", rect(40, 105, 170, 155), true));
    assert!(
        s.verify_before_execute(action_id.clone(), occluded, fixture_meta(), 320, 640, 0, 0).is_err(),
        "covering control over TapNode must be rejected"
    );

    // Negative 2: parent button replaced by different label -> MUST REJECT!
    let mut replaced = nodes.clone();
    replaced[0].text = "Close profile".into();
    assert!(
        s.verify_before_execute(action_id, replaced, fixture_meta(), 320, 640, 0, 0).is_err(),
        "replaced TapNode button must be rejected"
    );
}

/// Converted probe from independent.rs: Swipe AND Scroll must pass on unchanged target list,
/// and MUST reject when target list is replaced (different label/viewId) even inside the same
/// window and identical bounds!
#[test]
fn r2_p1_swipe_and_scroll_reject_same_window_replacement_and_allow_unchanged() {
    let bounds = rect(20, 100, 190, 280);
    let mut list_node = make_node(1, None, "fixture.app", "First list", bounds, true);
    list_node.scrollable = true;

    let brain = ScriptedBrain::new(vec![
        decision(RawToolCall::Swipe {
            start_x: 100,
            start_y: 140,
            end_x: 100,
            end_y: 240,
            duration_ms: 350,
        }),
        decision(RawToolCall::Scroll {
            direction: ScrollDirection::Down,
            x: Some(100),
            y: Some(190),
            distance_px: Some(100),
        }),
    ]);
    let s = SessionCore::with_provider(SessionConfig::default(), "fixture".into(), brain).unwrap();
    s.start("scroll synthetic list".into()).unwrap();

    // 1. Swipe test
    let StepOutcome::ExecuteAction { action_id: swipe_id, .. } =
        s.step_with_meta(ingest_frame(&s, 12), vec![list_node.clone()], fixture_meta()).unwrap()
    else {
        panic!("expected swipe ExecuteAction");
    };
    // Positive: unchanged list passes
    assert!(s
        .verify_before_execute(swipe_id.clone(), vec![list_node.clone()], fixture_meta(), 320, 640, 0, 0)
        .is_ok());
    // Negative: replacement list in same window & same bounds MUST be rejected!
    let mut replacement = list_node.clone();
    replacement.text = "Replacement list".into();
    replacement.view_id = "fixture.app:id/replacement".into();
    assert!(
        s.verify_before_execute(swipe_id.clone(), vec![replacement.clone()], fixture_meta(), 320, 640, 0, 0)
            .is_err(),
        "Swipe must reject replacement list in same window and bounds"
    );
    s.report(swipe_id, ActionExecutionResult { success: false, message: "replaced".into() }).unwrap();

    // 2. Scroll test
    let StepOutcome::ExecuteAction { action_id: scroll_id, .. } =
        s.step_with_meta(ingest_frame(&s, 44), vec![list_node.clone()], fixture_meta()).unwrap()
    else {
        panic!("expected scroll ExecuteAction");
    };
    // Positive: unchanged list passes
    assert!(s
        .verify_before_execute(scroll_id.clone(), vec![list_node.clone()], fixture_meta(), 320, 640, 0, 0)
        .is_ok());
    // Negative: replacement list in same window & same bounds MUST be rejected!
    assert!(
        s.verify_before_execute(scroll_id, vec![replacement], fixture_meta(), 320, 640, 0, 0).is_err(),
        "Scroll must reject replacement list in same window and bounds"
    );
}

// ============================================================================
// R2-3 (P1): Confirm invalidation on geometry/visibility change + recovery + Stop
// ============================================================================

/// P1: Geometry or visibility change during WaitingConfirm invalidates the pending token,
/// rejects late approval as stale, transitions cleanly to Listening for recovery, and handles
/// Stop during transition cleanly.
#[test]
fn r2_p1_confirm_cancelled_on_geometry_change_stale_approve_rejected_and_stop_transition() {
    let risky_node = make_node(1, None, "fixture.app", "Delete All", rect(40, 120, 260, 200), true);
    let brain = ScriptedBrain::new(vec![
        decision(RawToolCall::TapNode { node_id: "#1".into() }),
        decision(RawToolCall::Done { summary: "recovered after rotation".into() }),
    ]);
    let s = SessionCore::with_provider(SessionConfig::default(), "fixture".into(), brain.clone()).unwrap();
    s.start("delete item".into()).unwrap();

    let old_fid = ingest_frame(&s, 11);
    let StepOutcome::NeedsConfirmation { confirmation } =
        s.step_with_meta(old_fid, vec![risky_node.clone()], fixture_meta()).unwrap()
    else {
        panic!("expected NeedsConfirmation");
    };
    assert!(matches!(s.state(), AgentState::WaitingConfirm { .. }));

    // Geometry/visibility change notifies Rust -> returns Listening and clears stale frame & token!
    let new_state = s.notify_geometry_changed("Display rotated 90deg".into());
    assert_eq!(new_state, AgentState::Listening);
    assert_eq!(s.state(), AgentState::Listening);
    assert!(!frame::has_session_frame(s.session_id()));

    // Late approve with old confirm_id MUST be rejected as stale!
    let stale = s.resolve(confirmation.confirm_id, true).unwrap();
    assert!(
        matches!(stale, ResolveOutcome::RejectedStale { .. }),
        "stale approve after geometry change must be rejected, got {stale:?}"
    );

    // Visibility/geometry recovered -> fresh frame executes next step cleanly to Done!
    let fresh_fid = ingest_frame(&s, 77);
    let recovered = s.step_with_meta(fresh_fid, vec![risky_node.clone()], fixture_meta()).unwrap();
    assert!(matches!(recovered, StepOutcome::Done { .. }));
    assert_eq!(brain.call_count(), 2);

    // Stop during transition (WaitingConfirm -> Stop -> notify_geometry_changed returns Stopped)
    let brain2 = ScriptedBrain::new(vec![decision(RawToolCall::TapNode { node_id: "#1".into() })]);
    let s2 = SessionCore::with_provider(SessionConfig::default(), "fixture".into(), brain2).unwrap();
    s2.start("stop during confirm".into()).unwrap();
    let fid2 = ingest_frame(&s2, 33);
    let StepOutcome::NeedsConfirmation { confirmation: c2 } =
        s2.step_with_meta(fid2, vec![risky_node], fixture_meta()).unwrap()
    else {
        panic!("expected NeedsConfirmation");
    };
    assert_eq!(s2.stop(), AgentState::Stopped);
    assert_eq!(s2.notify_geometry_changed("late callback".into()), AgentState::Stopped);
    assert!(matches!(s2.resolve(c2.confirm_id, true).unwrap(), ResolveOutcome::RejectedStale { .. }));
}

// ============================================================================
// R2-4 (P1): Hard `max_steps` cap (default 20, no Resume bonus) & strict validation
// ============================================================================

/// Converted probe from independent.rs + validation:
/// - `max_steps == 0` and `max_steps > 100` rejected with `InvalidConfig`
/// - `max_steps = 1` runs exactly 1 step then stops terminally (repeated Resume -> Err, 0 extra calls)
/// - `max_steps = 20` (default) runs exactly 20 steps then stops terminally (repeated Resume -> Err, 0 extra calls)
/// - Legitimate mid-session pause while `steps_taken < max_steps` still allows Resume up to the exact cap.
#[test]
fn r2_p1_hard_max_steps_validation_cap_and_no_resume_bonus() {
    // 1. Invalid config validation
    let err_zero = SessionCore::with_provider(
        SessionConfig {
            max_steps: 0,
            ..SessionConfig::default()
        },
        "k".into(),
        ScriptedBrain::new(vec![]),
    );
    assert!(matches!(err_zero, Err(AgentError::InvalidConfig { .. })));

    let err_huge = SessionCore::with_provider(
        SessionConfig {
            max_steps: 101,
            ..SessionConfig::default()
        },
        "k".into(),
        ScriptedBrain::new(vec![]),
    );
    assert!(matches!(err_huge, Err(AgentError::InvalidConfig { .. })));

    // 2. max_steps = 1 hard cap
    let b1 = ScriptedBrain::new((0..5).map(|_| decision(RawToolCall::Wait { duration_ms: 100 })).collect());
    let s1 = SessionCore::with_provider(
        SessionConfig {
            max_steps: 1,
            ..SessionConfig::default()
        },
        "k".into(),
        b1.clone(),
    )
    .unwrap();
    s1.start("one step".into()).unwrap();
    let StepOutcome::ExecuteAction { action_id, .. } = s1.step(ingest_frame(&s1, 1), vec![]).unwrap() else {
        panic!("expected step 1");
    };
    s1.report(action_id, ActionExecutionResult { success: true, message: "ok".into() }).unwrap();
    assert_eq!(s1.step(ingest_frame(&s1, 2), vec![]).unwrap(), StepOutcome::Stopped);
    assert_eq!(s1.state(), AgentState::Stopped);
    // Repeated Resume attempts fail cleanly with ZERO extra provider calls!
    assert!(s1.resume().is_err());
    assert!(s1.resume().is_err());
    assert_eq!(b1.call_count(), 1);

    // 3. Default max_steps = 20 hard cap (no +5 Resume bonus!)
    let b20 = ScriptedBrain::new((0..25).map(|_| decision(RawToolCall::Wait { duration_ms: 100 })).collect());
    let s20 = SessionCore::with_provider(SessionConfig::default(), "k".into(), b20.clone()).unwrap();
    s20.start("twenty steps".into()).unwrap();
    for i in 0..20 {
        let StepOutcome::ExecuteAction { action_id, .. } =
            s20.step(ingest_frame(&s20, (i * 11 + 3) as u8), vec![]).unwrap()
        else {
            panic!("expected ExecuteAction on step {i}");
        };
        s20.report(action_id, ActionExecutionResult { success: true, message: "ok".into() }).unwrap();
    }
    assert_eq!(b20.call_count(), 20);
    assert_eq!(s20.step(ingest_frame(&s20, 250), vec![]).unwrap(), StepOutcome::Stopped);
    assert_eq!(s20.state(), AgentState::Stopped);
    assert!(s20.resume().is_err());
    assert!(s20.resume().is_err());
    assert_eq!(b20.call_count(), 20);

    // 4. Legitimate mid-session pause while steps_taken < max_steps CAN resume up to exact cap (3)
    let b3 = ScriptedBrain::new((0..5).map(|_| decision(RawToolCall::Wait { duration_ms: 100 })).collect());
    let s3 = SessionCore::with_provider(
        SessionConfig {
            max_steps: 3,
            ..SessionConfig::default()
        },
        "k".into(),
        b3.clone(),
    )
    .unwrap();
    s3.start("three steps with mid pause".into()).unwrap();
    let StepOutcome::ExecuteAction { action_id, .. } = s3.step(ingest_frame(&s3, 1), vec![]).unwrap() else {
        panic!("expected step 1");
    };
    s3.report(action_id, ActionExecutionResult { success: true, message: "ok".into() }).unwrap();

    // Dark screen pause at step 1/3 -> legitimate resume works!
    let black = vec![0u8; 320 * 640 * 4];
    let fb = frame::ingest_rgba_for_session(
        s3.session_id(),
        &black,
        320,
        640,
        1280,
        4,
        FrameMetadata::fullscreen(320, 640),
    )
    .unwrap();
    assert!(matches!(s3.step(fb, vec![]).unwrap(), StepOutcome::Paused { .. }));
    assert_eq!(s3.resume().unwrap(), AgentState::Listening);

    for i in 2..=3 {
        let StepOutcome::ExecuteAction { action_id, .. } =
            s3.step(ingest_frame(&s3, (i * 19) as u8), vec![]).unwrap()
        else {
            panic!("expected step {i}");
        };
        s3.report(action_id, ActionExecutionResult { success: true, message: "ok".into() }).unwrap();
    }
    assert_eq!(b3.call_count(), 3);
    assert_eq!(s3.step(ingest_frame(&s3, 99), vec![]).unwrap(), StepOutcome::Stopped);
    assert!(s3.resume().is_err());
    assert_eq!(b3.call_count(), 3);
}
