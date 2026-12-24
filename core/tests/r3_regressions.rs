use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

use agentdroid_core::brain::{
    BrainDecision, BrainError, BrainProvider, BrainRequest, CancelSignal, RawToolCall,
};
use agentdroid_core::frame::{self, FrameError, FrameMetadata};
use agentdroid_core::session::{
    ActionExecutionResult, AgentError, AgentState, ResolveOutcome, SessionConfig, SessionCore,
    StepOutcome,
};
use agentdroid_core::tree::{RawUiNode, UiRect, UiTreeMeta, UiWindowKind, DEFAULT_SELF_PACKAGE};
use serde_json::json;

fn make_non_black_rgba(
    width: u32,
    height: u32,
    row_stride: u32,
    pixel_stride: u32,
    seed: u8,
) -> Vec<u8> {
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

fn rect(l: i32, t: i32, r: i32, b: i32) -> UiRect {
    UiRect {
        left: l,
        top: t,
        right: r,
        bottom: b,
    }
}

fn make_node(
    index: u32,
    parent: Option<u32>,
    window_id: i32,
    display_id: i32,
    window_active: bool,
    pkg: &str,
    text: &str,
    bounds: UiRect,
    clickable: bool,
) -> RawUiNode {
    RawUiNode {
        index,
        parent_index: parent,
        window_id,
        display_id,
        window_kind: UiWindowKind::Application,
        window_active,
        window_focused: window_active,
        window_layer: 1,
        window_title: String::new(),
        package_name: pkg.to_string(),
        class_name: "android.widget.Button".to_string(),
        view_id: format!("fixture:id/node_{index}"),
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

fn meta_for(wid: i32, disp: i32, pkg: &str, gen: u64, ts: i64) -> UiTreeMeta {
    let mut m = UiTreeMeta::verified_for(wid, disp, pkg);
    m.frame_generation = gen;
    m.frame_timestamp_ns = ts;
    m
}

fn decision(call: RawToolCall) -> Result<BrainDecision, BrainError> {
    Ok(BrainDecision {
        tool_call: call,
        call_id: None,
        model_parts: vec![json!({"functionCall": {"name": "fixture", "args": {}}})],
        thought_signature: None,
    })
}

struct ScriptedBrain {
    calls: AtomicUsize,
    responses: Mutex<Vec<Result<BrainDecision, BrainError>>>,
}

impl ScriptedBrain {
    fn new(responses: Vec<Result<BrainDecision, BrainError>>) -> Arc<Self> {
        Arc::new(Self {
            calls: AtomicUsize::new(0),
            responses: Mutex::new(responses),
        })
    }

    fn call_count(&self) -> usize {
        self.calls.load(Ordering::SeqCst)
    }
}

impl BrainProvider for ScriptedBrain {
    fn decide(
        &self,
        _req: &BrainRequest,
        cancel: &CancelSignal,
        expected_epoch: u64,
    ) -> Result<BrainDecision, BrainError> {
        if cancel.is_cancelled_for(expected_epoch) {
            return Err(BrainError::Cancelled);
        }
        self.calls.fetch_add(1, Ordering::SeqCst);
        let mut guard = self.responses.lock().unwrap();
        if guard.is_empty() {
            Ok(BrainDecision {
                tool_call: RawToolCall::Done {
                    summary: "done".into(),
                },
                call_id: None,
                model_parts: vec![json!({"functionCall": {"name": "done", "args": {"summary": "done"}}})],
                thought_signature: None,
            })
        } else {
            guard.remove(0)
        }
    }
}

fn ingest_with_provenance(
    s: &SessionCore,
    seed: u8,
    display_id: i32,
    gen: u64,
    ts_ns: i64,
) -> Result<u64, FrameError> {
    let rgba = make_non_black_rgba(320, 640, 1280, 4, seed);
    let mut meta = FrameMetadata::fullscreen(320, 640);
    meta.display_id = display_id;
    meta.frame_generation = gen;
    meta.frame_timestamp_ns = ts_ns;
    frame::ingest_rgba_for_session_epoch(
        s.session_id(),
        Some(s.current_epoch()),
        &rgba,
        320,
        640,
        1280,
        4,
        meta,
    )
}

// ============================================================================
// P0-2: Single verified active application window & metadata provenance
// ============================================================================

/// Regression converted from R2 independent probe:
/// `independent_missing_active_window_with_other_window_can_send`
/// Even when `window_enumeration_complete == true` AND `provenance_verified == true`,
/// invalid active-window metadata (`active_window_id < 0`, empty `active_package`,
/// or `active_app_window_count != 1`, or only inactive window nodes) MUST fail closed
/// with ZERO provider calls.
#[test]
fn r3_p0_missing_active_window_with_other_window_fails_closed_zero_provider_calls() {
    let brain = ScriptedBrain::new(vec![decision(RawToolCall::Done {
        summary: "must-not-run".into(),
    })]);
    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "test-key".into(),
        brain.clone(),
    )
    .unwrap();
    session.start("Read screen".into()).unwrap();

    let fid = ingest_with_provenance(&session, 11, 0, 1, 100_000_000).unwrap();

    // Probe payload: inactive app window node + invalid active metadata with BOTH booleans true.
    let inactive_node = make_node(
        0,
        None,
        5,
        0,
        false,
        "other.app",
        "Private preview",
        rect(0, 60, 320, 600),
        true,
    );
    let bad_meta = UiTreeMeta {
        active_window_id: -1,
        active_display_id: 0,
        active_package: String::new(),
        active_app_window_count: 1, // Even if caller forged count=1, active_window_id=-1 & empty pkg fail closed!
        tree_truncated: false,
        windows_inspected: 1,
        window_enumeration_complete: true,
        provenance_verified: true,
        protected_window_detected: false,
        protected_window_reason: String::new(),
        sensitive_overlay_rects: vec![],
        active_window_bounds: None,
        foreign_window_rects: vec![],
        window_changed_during_capture: false,
        frame_generation: 1,
        frame_timestamp_ns: 100_000_000,
    };

    let outcome = session
        .step_with_meta(fid, vec![inactive_node], bad_meta)
        .unwrap();
    assert!(
        matches!(outcome, StepOutcome::Paused { .. }),
        "expected fail-closed Paused, got {outcome:?}"
    );
    assert_eq!(brain.call_count(), 0, "provider MUST NOT be called");
    assert_eq!(session.state(), AgentState::Paused);
}

#[test]
fn r3_p0_rejects_multiple_active_windows_self_package_display_and_provenance_mismatch() {
    let brain = ScriptedBrain::new(vec![decision(RawToolCall::Done {
        summary: "must-not-run".into(),
    })]);
    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "test-key".into(),
        brain.clone(),
    )
    .unwrap();
    session.start("Check provenance".into()).unwrap();

    let valid_node = make_node(
        0,
        None,
        10,
        0,
        true,
        "fixture.app",
        "Continue",
        rect(10, 80, 310, 560),
        true,
    );

    // 1. Multiple active application windows (active_app_window_count = 2) -> fail closed
    let fid1 = ingest_with_provenance(&session, 1, 0, 1, 10_000).unwrap();
    let mut meta_two = meta_for(10, 0, "fixture.app", 1, 10_000);
    meta_two.active_app_window_count = 2;
    assert!(matches!(
        session
            .step_with_meta(fid1, vec![valid_node.clone()], meta_two)
            .unwrap(),
        StepOutcome::Paused { .. }
    ));
    session.resume().unwrap();

    // 2. Active package is self-package -> fail closed
    let fid2 = ingest_with_provenance(&session, 2, 0, 2, 20_000).unwrap();
    let meta_self = meta_for(10, 0, DEFAULT_SELF_PACKAGE, 2, 20_000);
    assert!(matches!(
        session
            .step_with_meta(fid2, vec![valid_node.clone()], meta_self)
            .unwrap(),
        StepOutcome::Paused { .. }
    ));
    session.resume().unwrap();

    // 3. Display ID mismatch between captured frame (display 0) and tree meta (display 2) -> fail closed
    let fid3 = ingest_with_provenance(&session, 3, 0, 3, 30_000).unwrap();
    let meta_disp = meta_for(10, 2, "fixture.app", 3, 30_000);
    assert!(matches!(
        session
            .step_with_meta(fid3, vec![valid_node.clone()], meta_disp)
            .unwrap(),
        StepOutcome::Paused { .. }
    ));
    session.resume().unwrap();

    // 4. Frame provenance mismatch (frame_timestamp_ns differs) -> fail closed
    let fid4 = ingest_with_provenance(&session, 4, 0, 4, 40_000).unwrap();
    let meta_stale_ts = meta_for(10, 0, "fixture.app", 4, 39_999);
    assert!(matches!(
        session
            .step_with_meta(fid4, vec![valid_node.clone()], meta_stale_ts)
            .unwrap(),
        StepOutcome::Paused { .. }
    ));
    session.resume().unwrap();

    // 5. Pre/post window switch during capture -> fail closed
    let fid5 = ingest_with_provenance(&session, 5, 0, 5, 50_000).unwrap();
    let mut meta_switched = meta_for(10, 0, "fixture.app", 5, 50_000);
    meta_switched.window_changed_during_capture = true;
    assert!(matches!(
        session
            .step_with_meta(fid5, vec![valid_node], meta_switched)
            .unwrap(),
        StepOutcome::Paused { .. }
    ));

    assert_eq!(
        brain.call_count(),
        0,
        "none of the invalid provenance/active-window cases may call provider"
    );
}

#[test]
fn r3_p0_frame_store_rejects_duplicate_and_regressing_producer_timestamps() {
    let brain = ScriptedBrain::new(vec![]);
    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "test-key".into(),
        brain,
    )
    .unwrap();
    session.start("Freshness check".into()).unwrap();

    // First frame with gen=1, ts=5000 succeeds.
    assert!(ingest_with_provenance(&session, 10, 0, 1, 5_000).is_ok());

    // Duplicate timestamp with higher gen MUST be rejected as StaleOrDuplicateFrame.
    assert_eq!(
        ingest_with_provenance(&session, 11, 0, 2, 5_000),
        Err(FrameError::StaleOrDuplicateFrame)
    );

    // Regressing timestamp MUST be rejected.
    assert_eq!(
        ingest_with_provenance(&session, 12, 0, 3, 4_999),
        Err(FrameError::StaleOrDuplicateFrame)
    );

    // Same generation with higher timestamp MUST be rejected.
    assert_eq!(
        ingest_with_provenance(&session, 13, 0, 1, 6_000),
        Err(FrameError::StaleOrDuplicateFrame)
    );

    // Strictly newer generation AND timestamp succeeds.
    assert!(ingest_with_provenance(&session, 14, 0, 2, 6_000).is_ok());
}

#[test]
fn r3_p0_positive_single_active_window_with_hud_executes_cleanly() {
    let brain = ScriptedBrain::new(vec![decision(RawToolCall::TapNode {
        node_id: "#1".into(),
    })]);
    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "test-key".into(),
        brain.clone(),
    )
    .unwrap();
    session.start("Tap continue".into()).unwrap();
    session.set_hud_bounds(Some(rect(240, 24, 312, 110)));

    let fid = ingest_with_provenance(&session, 20, 0, 1, 100_000).unwrap();
    let active_btn = make_node(
        0,
        None,
        42,
        0,
        true,
        "fixture.app",
        "Continue",
        rect(20, 120, 300, 560),
        true,
    );
    // An unrelated inactive background window node MUST NOT pollute active bounds or block step.
    let bg_node = make_node(
        1,
        None,
        99,
        0,
        false,
        "other.background",
        "Background",
        rect(0, 0, 320, 640),
        false,
    );
    let meta = meta_for(42, 0, "fixture.app", 1, 100_000);

    let outcome = session
        .step_with_meta(fid, vec![active_btn, bg_node], meta)
        .unwrap();
    assert!(matches!(outcome, StepOutcome::ExecuteAction { .. }));
    assert_eq!(brain.call_count(), 1);
}

// ============================================================================
// P2-4: Hard cap on provider send attempts (`max_steps`) including malformed
// ============================================================================

/// Regression converted from R2 independent probe:
/// `independent_rejected_provider_turns_are_outside_cap`
#[test]
fn r3_p2_max_steps_1_caps_malformed_provider_turns_terminally() {
    let brain = ScriptedBrain::new(vec![
        Err(BrainError::InvalidToolResponse("malformed-1".into())),
        Err(BrainError::InvalidToolResponse("malformed-2".into())),
        Err(BrainError::InvalidToolResponse("malformed-3".into())),
    ]);
    let cfg = SessionConfig {
        max_steps: 1,
        ..SessionConfig::default()
    };
    let session = SessionCore::with_provider(cfg, "test-key".into(), brain.clone()).unwrap();
    session.start("Test cap 1".into()).unwrap();

    let node = make_node(
        0,
        None,
        1,
        0,
        true,
        "fixture.app",
        "Next",
        rect(20, 100, 300, 540),
        true,
    );

    let fid1 = ingest_with_provenance(&session, 1, 0, 1, 10_000).unwrap();
    let err1 = session
        .step_with_meta(
            fid1,
            vec![node.clone()],
            meta_for(1, 0, "fixture.app", 1, 10_000),
        )
        .unwrap_err();
    assert!(matches!(err1, AgentError::InvalidToolResponse { .. }));
    assert_eq!(brain.call_count(), 1);
    assert_eq!(
        session.state(),
        AgentState::Stopped,
        "exhausting max_steps on malformed turn must transition terminally to Stopped"
    );

    // Calling step again MUST NOT invoke the provider a second time.
    let fid2 = ingest_with_provenance(&session, 2, 0, 2, 20_000);
    assert!(
        fid2.is_err(),
        "frame ingest must also be rejected once session is terminally stopped"
    );
    let res2 = session.step_with_meta(
        fid1,
        vec![node],
        meta_for(1, 0, "fixture.app", 1, 10_000),
    );
    assert!(
        matches!(res2, Ok(StepOutcome::Stopped) | Err(AgentError::InvalidState { .. })),
        "stopped session must not call provider again, got {res2:?}"
    );
    assert_eq!(brain.call_count(), 1, "ZERO extra provider calls beyond max_steps=1");
}

#[test]
fn r3_p2_max_steps_20_caps_mixed_valid_and_malformed_and_does_not_count_skips_or_double_count() {
    // 10 valid Wait turns + 10 malformed turns = 20 total provider attempts (hard cap).
    // Plus 5 extra responses that MUST NEVER be reached.
    let mut responses = Vec::new();
    for i in 0..20 {
        if i % 2 == 0 {
            responses.push(decision(RawToolCall::Wait { duration_ms: 100 }));
        } else {
            responses.push(Err(BrainError::InvalidToolResponse(format!("bad-{i}"))));
        }
    }
    for _ in 0..5 {
        responses.push(decision(RawToolCall::Done {
            summary: "must-not-be-called".into(),
        }));
    }
    let brain = ScriptedBrain::new(responses);
    let cfg = SessionConfig {
        max_steps: 20,
        ..SessionConfig::default()
    };
    let session = SessionCore::with_provider(cfg, "test-key".into(), brain.clone()).unwrap();
    session.start("Test cap 20".into()).unwrap();

    let node = make_node(
        0,
        None,
        1,
        0,
        true,
        "fixture.app",
        "Item",
        rect(20, 100, 300, 540),
        true,
    );

    let mut gen = 0u64;
    let mut ts = 0i64;

    for turn in 0..20u8 {
        // On turn 2, inject an identical frame & tree with NO pending action result -> SkipUnchanged!
        // SkipUnchanged MUST NOT consume provider step budget.
        // Turn 0 (seed=1) updated last_frame_hash; turn 1 was malformed (error before hash update),
        // so seed=1 matches last_frame_hash cleanly.
        if turn == 2 {
            gen += 1;
            ts += 10_000;
            let fid_skip = ingest_with_provenance(&session, 1, 0, gen, ts).unwrap();
            let skip_out = session
                .step_with_meta(
                    fid_skip,
                    vec![node.clone()],
                    meta_for(1, 0, "fixture.app", gen, ts),
                )
                .unwrap();
            assert!(
                matches!(skip_out, StepOutcome::SkipUnchanged { .. }),
                "expected SkipUnchanged, got {skip_out:?}"
            );
            assert_eq!(brain.call_count(), 2, "local skip must not call provider");
        }

        gen += 1;
        ts += 10_000;
        let fid = ingest_with_provenance(&session, turn + 1, 0, gen, ts).unwrap();
        let meta = meta_for(1, 0, "fixture.app", gen, ts);

        if turn % 2 == 0 {
            let out = session.step_with_meta(fid, vec![node.clone()], meta).unwrap();
            match out {
                StepOutcome::ExecuteAction { action_id, .. } => {
                    session
                        .report(
                            action_id,
                            ActionExecutionResult {
                                success: true,
                                message: "waited".into(),
                            },
                        )
                        .unwrap();
                }
                other => panic!("expected ExecuteAction on even turn {turn}, got {other:?}"),
            }
        } else {
            let err = session
                .step_with_meta(fid, vec![node.clone()], meta)
                .unwrap_err();
            assert!(matches!(err, AgentError::InvalidToolResponse { .. }));
        }
    }

    // Exactly 20 provider calls (zero double-count, skip not counted, malformed counted once).
    assert_eq!(brain.call_count(), 20);
    assert_eq!(
        session.state(),
        AgentState::Stopped,
        "session must be terminally Stopped right after 20th provider attempt"
    );
    // Resume must also fail once max_steps is exhausted.
    assert!(session.resume().is_err());
    assert_eq!(brain.call_count(), 20);
}

// ============================================================================
// Offline fixture provider feature isolation & safety checks
// ============================================================================

#[cfg(feature = "offline-test-provider")]
#[test]
fn r3_offline_fixture_provider_is_strictly_scoped_and_preserves_safety_confirm() {
    use agentdroid_core::brain::offline_fixture::{
        OfflineFixtureBrain, OFFLINE_FIXTURE_TARGET_PACKAGE,
    };

    let brain = Arc::new(OfflineFixtureBrain::new());
    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "offline-no-key".into(),
        brain,
    )
    .unwrap();
    session.start("Run offline fixture".into()).unwrap();

    // 1. On another package (e.g. launcher), first step opens the fixture target package ONLY.
    let fid1 = ingest_with_provenance(&session, 1, 0, 1, 10_000).unwrap();
    let launcher_node = make_node(
        0,
        None,
        5,
        0,
        true,
        "com.android.launcher3",
        "Home",
        rect(0, 60, 320, 600),
        true,
    );
    let out1 = session
        .step_with_meta(
            fid1,
            vec![launcher_node],
            meta_for(5, 0, "com.android.launcher3", 1, 10_000),
        )
        .unwrap();
    match out1 {
        StepOutcome::ExecuteAction { action_id, action, .. } => {
            assert_eq!(
                action,
                agentdroid_core::brain::AgentAction::OpenApp {
                    package_name: OFFLINE_FIXTURE_TARGET_PACKAGE.to_string(),
                }
            );
            session
                .report(
                    action_id,
                    ActionExecutionResult {
                        success: true,
                        message: "opened".into(),
                    },
                )
                .unwrap();
        }
        other => panic!("expected OpenApp to fixture target, got {other:?}"),
    }

    // 2. If still on a non-fixture package on turn 2, provider refuses and finishes Done without touching it!
    let fid2 = ingest_with_provenance(&session, 2, 0, 2, 20_000).unwrap();
    let bank_node = make_node(
        0,
        None,
        6,
        0,
        true,
        "com.real.bank",
        "Transfer",
        rect(0, 60, 320, 600),
        true,
    );
    let out2 = session
        .step_with_meta(
            fid2,
            vec![bank_node],
            meta_for(6, 0, "com.real.bank", 2, 20_000),
        )
        .unwrap();
    assert!(matches!(out2, StepOutcome::Done { .. }));

    // 3. Inside `dev.agentdroid.fixturetarget`, clicking simulated risky `Delete Fixture Item`
    // MUST still pass through real Rust safety gate and return `NeedsConfirmation`!
    let brain2 = Arc::new(OfflineFixtureBrain::new());
    let session2 = SessionCore::with_provider(
        SessionConfig::default(),
        "offline-no-key".into(),
        brain2,
    )
    .unwrap();
    session2.start("Run fixture confirm".into()).unwrap();

    let fid3 = ingest_with_provenance(&session2, 3, 0, 1, 30_000).unwrap();
    let delete_btn = make_node(
        0,
        None,
        7,
        0,
        true,
        OFFLINE_FIXTURE_TARGET_PACKAGE,
        "Delete Fixture Item",
        rect(20, 150, 300, 450),
        true,
    );
    let out3 = session2
        .step_with_meta(
            fid3,
            vec![delete_btn],
            meta_for(7, 0, OFFLINE_FIXTURE_TARGET_PACKAGE, 1, 30_000),
        )
        .unwrap();
    assert!(
        matches!(out3, StepOutcome::NeedsConfirmation { .. }),
        "offline fixture risky button MUST require real Confirm, got {out3:?}"
    );
}

// ============================================================================
// R3 follow-up: Full-segment trajectory containment & strict offline scope
// ============================================================================

#[cfg(feature = "offline-test-provider")]
#[test]
fn r3_scope_probe_offline_scroll_foreign_endpoint_blocked_before_dispatch() {
    use agentdroid_core::brain::offline_fixture::{
        OfflineFixtureBrain, OFFLINE_FIXTURE_TARGET_PACKAGE as P,
    };

    // Sub-case A: exact scope_probe.rs geometry -> rejected immediately at step_with_meta.
    let s = SessionCore::with_provider(
        SessionConfig::default(),
        "synthetic-placeholder".into(),
        Arc::new(OfflineFixtureBrain::new()),
    )
    .unwrap();
    s.start("scroll".into()).unwrap();

    let mut main = make_node(1, None, 1, 0, true, P, "Synthetic list", rect(0, 0, 320, 640), false);
    main.scrollable = true;
    let mut foreign = make_node(
        2,
        None,
        2,
        0,
        false,
        "fixture.other",
        "Synthetic secondary pane",
        rect(120, 290, 200, 325),
        false,
    );
    foreign.window_layer = 2;

    let meta = meta_for(1, 0, P, 1, 10_000);
    let fid = ingest_with_provenance(&s, 1, 0, 1, 10_000).unwrap();
    let res = s.step_with_meta(fid, vec![main.clone(), foreign.clone()], meta.clone());
    assert!(
        matches!(res, Err(AgentError::SafetyBlocked { .. })),
        "offline scroll crossing foreign pane must be blocked before dispatch, got {res:?}"
    );

    // Sub-case B: clean step plans Scroll, then foreign window appears before verify_before_execute.
    let s2 = SessionCore::with_provider(
        SessionConfig::default(),
        "synthetic-placeholder".into(),
        Arc::new(OfflineFixtureBrain::new()),
    )
    .unwrap();
    s2.start("scroll".into()).unwrap();
    let fid2 = ingest_with_provenance(&s2, 2, 0, 1, 20_000).unwrap();
    let meta2 = meta_for(1, 0, P, 1, 20_000);
    let StepOutcome::ExecuteAction { action_id, .. } =
        s2.step_with_meta(fid2, vec![main.clone()], meta2.clone()).unwrap()
    else {
        panic!("expected clean ExecuteAction(Scroll) without foreign window");
    };
    let verify = s2.verify_before_execute(
        action_id,
        vec![main, foreign],
        meta2,
        320,
        640,
        0,
        0,
    );
    assert!(
        matches!(verify, Err(AgentError::SafetyBlocked { .. })),
        "verify_before_execute must block scroll when foreign window appears at endpoint, got {verify:?}"
    );
}

#[test]
fn r3_trajectory_foreign_window_or_overlay_between_anchors_and_window_exit_rejected() {
    use agentdroid_core::brain::ScrollDirection;

    // 1. Scroll start=(160,464), mid=(160,384), end=(160,304) with thin foreign window
    //    at y=340..360 strictly BETWEEN mid and end (none of the 3 anchors hit it!).
    let make_scroll_brain = || {
        ScriptedBrain::new(vec![decision(RawToolCall::Scroll {
            direction: ScrollDirection::Down,
            x: Some(160),
            y: Some(384),
            distance_px: Some(160),
        })])
    };
    let mut main = make_node(1, None, 1, 0, true, "fixture.app", "List", rect(0, 0, 320, 640), false);
    main.scrollable = true;
    let mut between_foreign = make_node(
        2,
        None,
        2,
        0,
        false,
        "floating.other",
        "Thin strip",
        rect(120, 340, 200, 360),
        false,
    );
    between_foreign.window_layer = 2;
    assert!(!between_foreign.bounds.contains_point(160, 464));
    assert!(!between_foreign.bounds.contains_point(160, 384));
    assert!(!between_foreign.bounds.contains_point(160, 304));

    let s = SessionCore::with_provider(SessionConfig::default(), "k".into(), make_scroll_brain()).unwrap();
    s.start("scroll".into()).unwrap();
    let fid = ingest_with_provenance(&s, 1, 0, 1, 10_000).unwrap();
    let res = s.step_with_meta(
        fid,
        vec![main.clone(), between_foreign.clone()],
        meta_for(1, 0, "fixture.app", 1, 10_000),
    );
    assert!(
        matches!(res, Err(AgentError::SafetyBlocked { .. })),
        "Scroll crossing thin foreign window between anchors must be blocked, got {res:?}"
    );

    // Same thin foreign window appearing only at verify_before_execute for Swipe -> blocked!
    let swipe_brain = ScriptedBrain::new(vec![decision(RawToolCall::Swipe {
        start_x: 160,
        start_y: 464,
        end_x: 160,
        end_y: 304,
        duration_ms: 300,
    })]);
    let s2 = SessionCore::with_provider(SessionConfig::default(), "k".into(), swipe_brain).unwrap();
    s2.start("swipe".into()).unwrap();
    let fid2 = ingest_with_provenance(&s2, 2, 0, 1, 20_000).unwrap();
    let m2 = meta_for(1, 0, "fixture.app", 1, 20_000);
    let StepOutcome::ExecuteAction { action_id: sw_id, .. } =
        s2.step_with_meta(fid2, vec![main.clone()], m2.clone()).unwrap()
    else {
        panic!("expected clean Swipe ExecuteAction");
    };
    let verify_sw = s2.verify_before_execute(
        sw_id,
        vec![main.clone(), between_foreign],
        m2,
        320,
        640,
        0,
        0,
    );
    assert!(
        matches!(verify_sw, Err(AgentError::SafetyBlocked { .. })),
        "Swipe crossing thin foreign window between anchors at verify_before_execute must be blocked, got {verify_sw:?}"
    );

    // 2. Overlay in meta.sensitive_overlay_rects AND meta.foreign_window_rects between anchors -> blocked!
    for use_foreign_rect in [false, true] {
        let s3 = SessionCore::with_provider(SessionConfig::default(), "k".into(), make_scroll_brain()).unwrap();
        s3.start("scroll".into()).unwrap();
        let fid3 = ingest_with_provenance(&s3, 3, 0, 1, 30_000).unwrap();
        let mut m3 = meta_for(1, 0, "fixture.app", 1, 30_000);
        if use_foreign_rect {
            m3.foreign_window_rects = vec![rect(120, 340, 200, 360)];
        } else {
            m3.sensitive_overlay_rects = vec![rect(120, 340, 200, 360)];
        }
        assert!(matches!(
            s3.step_with_meta(fid3, vec![main.clone()], m3),
            Err(AgentError::SafetyBlocked { .. })
        ));
    }

    // 3. Split-screen window exit: active window covers y=320..640, scroll tries y=480->y=200 -> blocked!
    let split_brain = ScriptedBrain::new(vec![decision(RawToolCall::Scroll {
        direction: ScrollDirection::Down,
        x: Some(160),
        y: Some(340),
        distance_px: Some(280),
    })]);
    let s4 = SessionCore::with_provider(SessionConfig::default(), "k".into(), split_brain).unwrap();
    s4.start("scroll".into()).unwrap();
    let fid4 = ingest_with_provenance(&s4, 4, 0, 1, 40_000).unwrap();
    let mut split_main = main;
    split_main.bounds = rect(0, 320, 320, 640);
    let mut m4 = meta_for(1, 0, "fixture.app", 1, 40_000);
    m4.active_window_bounds = Some(rect(0, 320, 320, 640));
    assert!(
        matches!(
            s4.step_with_meta(fid4, vec![split_main], m4),
            Err(AgentError::SafetyBlocked { .. })
        ),
        "Gesture exiting split-screen active window bounds must be blocked"
    );
}

#[cfg(feature = "offline-test-provider")]
#[test]
fn r3_offline_scope_allows_initial_open_app_and_rejects_foreign_actions_through_verify() {
    use agentdroid_core::brain::offline_fixture::OFFLINE_FIXTURE_TARGET_PACKAGE as P;

    struct ScopedScriptedBrain {
        responses: Mutex<Vec<Result<BrainDecision, BrainError>>>,
    }
    impl BrainProvider for ScopedScriptedBrain {
        fn decide(
            &self,
            _req: &BrainRequest,
            _cancel: &CancelSignal,
            _expected_epoch: u64,
        ) -> Result<BrainDecision, BrainError> {
            self.responses.lock().unwrap().remove(0)
        }
        fn allowed_target_package(&self) -> Option<&'static str> {
            Some(P)
        }
    }

    // 1. Explicit open_app(dev.agentdroid.fixturetarget) allowed from launcher through verify_before_execute.
    let s = SessionCore::with_provider(
        SessionConfig::default(),
        "offline".into(),
        Arc::new(ScopedScriptedBrain {
            responses: Mutex::new(vec![decision(RawToolCall::OpenApp {
                package_name: P.to_string(),
            })]),
        }),
    )
    .unwrap();
    s.start("launch".into()).unwrap();
    let launcher = make_node(1, None, 5, 0, true, "com.android.launcher3", "Home", rect(0, 0, 320, 640), true);
    let m1 = meta_for(5, 0, "com.android.launcher3", 1, 10_000);
    let fid1 = ingest_with_provenance(&s, 1, 0, 1, 10_000).unwrap();
    let StepOutcome::ExecuteAction { action_id, .. } =
        s.step_with_meta(fid1, vec![launcher.clone()], m1.clone()).unwrap()
    else {
        panic!("expected OpenApp ExecuteAction");
    };
    assert!(s.verify_before_execute(action_id, vec![launcher], m1, 320, 640, 0, 0).is_ok());

    // 2. open_app("com.other.app") rejected.
    let s2 = SessionCore::with_provider(
        SessionConfig::default(),
        "offline".into(),
        Arc::new(ScopedScriptedBrain {
            responses: Mutex::new(vec![decision(RawToolCall::OpenApp {
                package_name: "com.other.app".to_string(),
            })]),
        }),
    )
    .unwrap();
    s2.start("launch other".into()).unwrap();
    let fid2 = ingest_with_provenance(&s2, 2, 0, 1, 20_000).unwrap();
    let fix = make_node(1, None, 1, 0, true, P, "Ok", rect(0, 0, 320, 640), true);
    assert!(matches!(
        s2.step_with_meta(fid2, vec![fix.clone()], meta_for(1, 0, P, 1, 20_000)),
        Err(AgentError::SafetyBlocked { .. })
    ));

    // 3. TapNode planned in fixture target, switched to foreign package before verify_before_execute -> rejected!
    let s3 = SessionCore::with_provider(
        SessionConfig::default(),
        "offline".into(),
        Arc::new(ScopedScriptedBrain {
            responses: Mutex::new(vec![decision(RawToolCall::TapNode {
                node_id: "#1".to_string(),
            })]),
        }),
    )
    .unwrap();
    s3.start("tap fixture".into()).unwrap();
    let fid3 = ingest_with_provenance(&s3, 3, 0, 1, 30_000).unwrap();
    let m3 = meta_for(1, 0, P, 1, 30_000);
    let StepOutcome::ExecuteAction { action_id: tap_id, .. } =
        s3.step_with_meta(fid3, vec![fix], m3).unwrap()
    else {
        panic!("expected TapNode ExecuteAction");
    };
    let foreign_btn = make_node(1, None, 9, 0, true, "com.other.app", "Ok", rect(0, 0, 320, 640), true);
    assert!(matches!(
        s3.verify_before_execute(tap_id, vec![foreign_btn], meta_for(9, 0, "com.other.app", 1, 30_000), 320, 640, 0, 0),
        Err(AgentError::SafetyBlocked { .. })
    ));
}

#[cfg(feature = "offline-test-provider")]
#[test]
fn r3_positive_offline_scroll_swipe_tap_and_confirm_inside_fixture_target() {
    use agentdroid_core::brain::offline_fixture::{
        OfflineFixtureBrain, OFFLINE_FIXTURE_TARGET_PACKAGE as P,
    };

    // 1. Clean fullscreen Scroll via OfflineFixtureBrain passes step AND verify_before_execute.
    let s1 = SessionCore::with_provider(
        SessionConfig::default(),
        "offline".into(),
        Arc::new(OfflineFixtureBrain::new()),
    )
    .unwrap();
    s1.start("scroll".into()).unwrap();
    let mut list = make_node(1, None, 1, 0, true, P, "Fixture list", rect(0, 0, 320, 640), false);
    list.scrollable = true;
    let m1 = meta_for(1, 0, P, 1, 10_000);
    let f1 = ingest_with_provenance(&s1, 1, 0, 1, 10_000).unwrap();
    let StepOutcome::ExecuteAction { action_id: scroll_id, .. } =
        s1.step_with_meta(f1, vec![list.clone()], m1.clone()).unwrap()
    else {
        panic!("expected Scroll ExecuteAction");
    };
    assert!(s1.verify_before_execute(scroll_id, vec![list.clone()], m1.clone(), 320, 640, 0, 0).is_ok());

    // HUD overlapping the same scroll trajectory STILL blocks!
    let s_hud = SessionCore::with_provider(
        SessionConfig::default(),
        "offline".into(),
        Arc::new(OfflineFixtureBrain::new()),
    )
    .unwrap();
    s_hud.set_hud_bounds(Some(rect(140, 340, 180, 370)));
    s_hud.start("scroll".into()).unwrap();
    let f_hud = ingest_with_provenance(&s_hud, 2, 0, 1, 20_000).unwrap();
    assert!(matches!(
        s_hud.step_with_meta(f_hud, vec![list], meta_for(1, 0, P, 1, 20_000)),
        Err(AgentError::SafetyBlocked { .. })
    ));

    // 2. Default Open profile TapNode passes cleanly.
    let s2 = SessionCore::with_provider(
        SessionConfig::default(),
        "offline".into(),
        Arc::new(OfflineFixtureBrain::new()),
    )
    .unwrap();
    s2.start("Run offline fixture verification".into()).unwrap();
    let profile = make_node(1, None, 1, 0, true, P, "Open profile", rect(20, 120, 300, 220), true);
    let m2 = meta_for(1, 0, P, 1, 30_000);
    let f2 = ingest_with_provenance(&s2, 3, 0, 1, 30_000).unwrap();
    let StepOutcome::ExecuteAction { action_id: tap_id, .. } =
        s2.step_with_meta(f2, vec![profile.clone()], m2.clone()).unwrap()
    else {
        panic!("expected TapNode ExecuteAction");
    };
    assert!(s2.verify_before_execute(tap_id, vec![profile], m2, 320, 640, 0, 0).is_ok());

    // 3. Risky Delete Fixture Item triggers Confirm -> Approve -> verify_before_execute Ok.
    let s3 = SessionCore::with_provider(
        SessionConfig::default(),
        "offline".into(),
        Arc::new(OfflineFixtureBrain::new()),
    )
    .unwrap();
    s3.start("confirm".into()).unwrap();
    let del = make_node(1, None, 1, 0, true, P, "Delete Fixture Item", rect(20, 240, 300, 340), true);
    let m3 = meta_for(1, 0, P, 1, 40_000);
    let f3 = ingest_with_provenance(&s3, 4, 0, 1, 40_000).unwrap();
    let StepOutcome::NeedsConfirmation { confirmation } =
        s3.step_with_meta(f3, vec![del.clone()], m3.clone()).unwrap()
    else {
        panic!("expected NeedsConfirmation");
    };
    s3.refresh_snapshot_with_meta(vec![del.clone()], m3.clone());
    let ResolveOutcome::Approved { action_id: del_id, .. } =
        s3.resolve(confirmation.confirm_id, true).unwrap()
    else {
        panic!("expected Approved");
    };
    assert!(s3.verify_before_execute(del_id, vec![del], m3, 320, 640, 0, 0).is_ok());
}
