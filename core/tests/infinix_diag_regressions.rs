use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

use agentdroid_core::brain::{
    BrainDecision, BrainError, BrainProvider, BrainRequest, CancelSignal, RawToolCall,
};
use agentdroid_core::frame::{self, FrameMetadata};
use agentdroid_core::session::{AgentState, SessionConfig, SessionCore, StepOutcome};
use agentdroid_core::tree::{RawUiNode, UiRect, UiTreeMeta, UiWindowKind};
use serde_json::json;

fn make_rgba(width: u32, height: u32, bright: bool, seed: u8) -> Vec<u8> {
    let row_stride = width * 4;
    let mut buf = vec![0u8; (height as usize) * (row_stride as usize)];
    for y in 0..height as usize {
        for x in 0..width as usize {
            let off = y * (row_stride as usize) + x * 4;
            if bright {
                buf[off] = ((x as u8).wrapping_add(seed)).max(48);
                buf[off + 1] = ((y as u8).wrapping_add(seed.wrapping_mul(3))).max(64);
                buf[off + 2] = 190;
                buf[off + 3] = 255;
            } else {
                buf[off] = 2;
                buf[off + 1] = 2;
                buf[off + 2] = 2;
                buf[off + 3] = 255;
            }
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

fn node(
    index: u32,
    parent: Option<u32>,
    window_id: i32,
    display_id: i32,
    kind: UiWindowKind,
    active: bool,
    pkg: &str,
    title: &str,
    text: &str,
    view_id: &str,
    bounds: UiRect,
    clickable: bool,
) -> RawUiNode {
    RawUiNode {
        index,
        parent_index: parent,
        window_id,
        display_id,
        window_kind: kind,
        window_active: active,
        window_focused: active,
        window_layer: 1,
        window_title: title.to_string(),
        package_name: pkg.to_string(),
        class_name: "android.widget.Button".to_string(),
        view_id: view_id.to_string(),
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

struct CountingBrain {
    calls: AtomicUsize,
    next: Mutex<Vec<BrainDecision>>,
}

impl CountingBrain {
    fn new(decisions: Vec<BrainDecision>) -> Arc<Self> {
        Arc::new(Self {
            calls: AtomicUsize::new(0),
            next: Mutex::new(decisions),
        })
    }

    fn calls(&self) -> usize {
        self.calls.load(Ordering::SeqCst)
    }
}

impl BrainProvider for CountingBrain {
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
        let mut g = self.next.lock().unwrap();
        if g.is_empty() {
            Ok(BrainDecision {
                tool_call: RawToolCall::Done {
                    summary: "done".into(),
                },
                call_id: None,
                model_parts: vec![json!({"functionCall": {"name": "done", "args": {"summary": "done"}}})],
                thought_signature: None,
            })
        } else {
            Ok(g.remove(0))
        }
    }
}

fn ingest_frame(
    s: &SessionCore,
    seed: u8,
    bright: bool,
    display_id: i32,
    single_app_cropped: bool,
    gen: u64,
    ts_ns: i64,
) -> u64 {
    let rgba = make_rgba(320, 640, bright, seed);
    let mut meta = FrameMetadata::fullscreen(320, 640);
    meta.display_id = display_id;
    meta.geometry_verified = !single_app_cropped;
    meta.content_visible = !single_app_cropped;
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
    .unwrap()
}

fn base_meta(wid: i32, disp: i32, pkg: &str, gen: u64, ts: i64) -> UiTreeMeta {
    let mut m = UiTreeMeta::verified_for(wid, disp, pkg);
    m.frame_generation = gen;
    m.frame_timestamp_ns = ts;
    m
}

fn assert_no_canary_leak(reason: &str) {
    for canary in [
        "com.secret.bank",
        "Private Transfer",
        "OTP 998877",
        "secret_pin_field",
        "send 500 dollars",
        "AIzaFAKEKEY1234567890",
    ] {
        assert!(
            !reason.contains(canary),
            "privacy leak: found canary `{canary}` in `{reason}`"
        );
    }
}

#[test]
fn infinix_diag_reason_code_table_zero_provider_and_zero_privacy_leak() {
    let self_diag = "dev.agentdroid.offlinediag";
    let cfg = SessionConfig {
        app_package: self_diag.to_string(),
        ..SessionConfig::default()
    };
    let brain = CountingBrain::new(vec![]);
    let session = SessionCore::with_provider(cfg, "AIzaFAKEKEY1234567890".into(), brain.clone()).unwrap();
    session.start("send 500 dollars".into()).unwrap();

    let safe_node = node(
        0,
        None,
        10,
        0,
        UiWindowKind::Application,
        true,
        "com.secret.bank",
        "Private Transfer",
        "OTP 998877",
        "com.secret.bank:id/secret_pin_field",
        rect(0, 60, 320, 600),
        true,
    );

    let cases: Vec<(&str, &str, Vec<RawUiNode>, UiTreeMeta, bool, i32, bool, u64, i64)> = vec![
        (
            "PROT_CRED_META",
            "STEP:PROT_CRED",
            vec![safe_node.clone()],
            {
                let mut m = base_meta(10, 0, "com.secret.bank", 1, 10_000);
                m.protected_window_detected = true;
                m.protected_window_reason = "Private Transfer com.secret.bank secret_pin_field".into();
                m
            },
            true, 0, false, 1, 10_000,
        ),
        (
            "PROT_SYS_SHADE_META",
            "STEP:PROT_SYS_SHADE",
            vec![safe_node.clone()],
            {
                let mut m = base_meta(10, 0, "com.secret.bank", 2, 20_000);
                m.protected_window_detected = true;
                m.protected_window_reason = "STEP:PROT_SYS_SHADE Private Transfer".into();
                m
            },
            true, 0, false, 2, 20_000,
        ),
        (
            "PROT_CRED_NODE",
            "STEP:PROT_CRED",
            vec![node(
                0, None, 10, 0, UiWindowKind::System, true,
                "com.android.systemui", "Biometric Prompt Private Transfer",
                "OTP 998877", "secret_pin_field", rect(0, 0, 320, 640), false,
            )],
            base_meta(10, 0, "com.secret.bank", 3, 30_000),
            true, 0, false, 3, 30_000,
        ),
        (
            "PROT_SECURE_DARK",
            "STEP:PROT_SECURE_DARK",
            vec![safe_node.clone()],
            base_meta(10, 0, "com.secret.bank", 4, 40_000),
            false, 0, false, 4, 40_000,
        ),
        (
            "PROT_INSUFF_AREA",
            "STEP:PROT_INSUFF_AREA",
            vec![safe_node.clone()],
            {
                let mut m = base_meta(10, 0, "com.secret.bank", 5, 50_000);
                m.sensitive_overlay_rects = vec![rect(0, 0, 320, 640)];
                m
            },
            true, 0, false, 5, 50_000,
        ),
        (
            "WIN_EMPTY",
            "STEP:WIN_EMPTY",
            vec![],
            {
                let mut m = base_meta(10, 0, "com.secret.bank", 6, 60_000);
                m.windows_inspected = 0;
                m.window_enumeration_complete = false;
                m
            },
            true, 0, false, 6, 60_000,
        ),
        (
            "WIN_ZERO_APP",
            "STEP:WIN_ZERO_APP",
            vec![],
            {
                let mut m = base_meta(-1, 0, "", 7, 70_000);
                m.active_app_window_count = 0;
                m
            },
            true, 0, false, 7, 70_000,
        ),
        (
            "WIN_MULTI_APP",
            "STEP:WIN_MULTI_APP",
            vec![safe_node.clone()],
            {
                let mut m = base_meta(10, 0, "com.secret.bank", 8, 80_000);
                m.active_app_window_count = 2;
                m
            },
            true, 0, false, 8, 80_000,
        ),
        (
            "WIN_NEG_ID",
            "STEP:WIN_NEG_ID",
            vec![safe_node.clone()],
            base_meta(-1, 0, "com.secret.bank", 9, 90_000),
            true, 0, false, 9, 90_000,
        ),
        (
            "DISP_MISMATCH_NEG",
            "STEP:DISP_MISMATCH",
            vec![safe_node.clone()],
            base_meta(10, -1, "com.secret.bank", 10, 100_000),
            true, 0, false, 10, 100_000,
        ),
        (
            "DISP_MISMATCH_FRAME",
            "STEP:DISP_MISMATCH",
            vec![safe_node.clone()],
            base_meta(10, 1, "com.secret.bank", 11, 110_000),
            true, 0, false, 11, 110_000,
        ),
        (
            "PKG_EMPTY",
            "STEP:PKG_EMPTY",
            vec![safe_node.clone()],
            base_meta(10, 0, "", 12, 120_000),
            true, 0, false, 12, 120_000,
        ),
        (
            "PKG_SELF_OFFLINEDIAG",
            "STEP:PKG_SELF",
            vec![safe_node.clone()],
            base_meta(10, 0, self_diag, 13, 130_000),
            true, 0, false, 13, 130_000,
        ),
        (
            "ROOT_NULL",
            "STEP:ROOT_NULL",
            vec![safe_node.clone()],
            {
                let mut m = base_meta(10, 0, "com.secret.bank", 14, 140_000);
                m.window_enumeration_complete = false;
                m
            },
            true, 0, false, 14, 140_000,
        ),
        (
            "PRE_POST_MISMATCH_CHANGED",
            "STEP:PRE_POST_MISMATCH",
            vec![safe_node.clone()],
            {
                let mut m = base_meta(10, 0, "com.secret.bank", 15, 150_000);
                m.window_changed_during_capture = true;
                m
            },
            true, 0, false, 15, 150_000,
        ),
        (
            "PROV_UNVERIFIED",
            "STEP:PROV_UNVERIFIED",
            vec![safe_node.clone()],
            {
                let mut m = base_meta(10, 0, "com.secret.bank", 16, 160_000);
                m.provenance_verified = false;
                m
            },
            true, 0, false, 16, 160_000,
        ),
        (
            "TREE_TRUNCATED",
            "STEP:TREE_TRUNCATED",
            vec![safe_node.clone()],
            {
                let mut m = base_meta(10, 0, "com.secret.bank", 17, 170_000);
                m.tree_truncated = true;
                m
            },
            true, 0, false, 17, 170_000,
        ),
        (
            "NO_ACTIVE_NODES",
            "STEP:NO_ACTIVE_NODES",
            vec![node(
                0, None, 99, 0, UiWindowKind::Application, false,
                "com.secret.bank", "Private Transfer", "OTP 998877",
                "secret_pin_field", rect(0, 60, 320, 600), true,
            )],
            base_meta(10, 0, "com.secret.bank", 18, 180_000),
            true, 0, false, 18, 180_000,
        ),
        (
            "FRAME_STALE",
            "STEP:FRAME_STALE",
            vec![safe_node.clone()],
            base_meta(10, 0, "com.secret.bank", 19, 999_999),
            true, 0, false, 19, 190_000,
        ),
        (
            "GEOM_UNVERIFIED",
            "STEP:GEOM_UNVERIFIED",
            vec![safe_node.clone()],
            base_meta(10, 0, "com.secret.bank", 20, 200_000),
            true, 0, true, 20, 200_000,
        ),
    ];

    for (label, expected_prefix, nodes, meta, bright, disp, cropped, gen, ts) in cases {
        let fid = ingest_frame(&session, gen as u8, bright, disp, cropped, gen, ts);
        let outcome = session.step_with_meta(fid, nodes, meta).unwrap();
        match outcome {
            StepOutcome::Paused { reason } => {
                assert!(
                    reason.starts_with(expected_prefix),
                    "case {label}: expected prefix `{expected_prefix}`, got `{reason}`"
                );
                assert_no_canary_leak(&reason);
            }
            other => panic!("case {label}: expected Paused, got {other:?}"),
        }
        assert_eq!(session.state(), AgentState::Paused, "case {label}");
        session.resume().unwrap();
    }

    assert_eq!(brain.calls(), 0, "ZERO provider calls allowed across all failing cases");
}

#[test]
fn infinix_diag_protected_always_beats_enumeration_and_geometry_errors() {
    let brain = CountingBrain::new(vec![]);
    let session = SessionCore::with_provider(SessionConfig::default(), "test-key".into(), brain.clone()).unwrap();
    session.start("Check priority".into()).unwrap();

    // 1. Credential node overrides zero active app window & incomplete enumeration.
    let fid1 = ingest_frame(&session, 1, true, 0, false, 1, 10_000);
    let mut m1 = base_meta(-1, 0, "", 1, 10_000);
    m1.active_app_window_count = 0;
    m1.windows_inspected = 0;
    m1.window_enumeration_complete = false;
    let cred_node = node(
        0, None, 2, 0, UiWindowKind::System, false,
        "com.android.systemui", "Autofill Credential Manager",
        "", "com.android.systemui:id/credential_sheet", rect(0, 0, 320, 640), false,
    );
    match session.step_with_meta(fid1, vec![cred_node], m1).unwrap() {
        StepOutcome::Paused { reason } => assert!(reason.starts_with("STEP:PROT_CRED"), "{reason}"),
        other => panic!("expected STEP:PROT_CRED, got {other:?}"),
    }
    session.resume().unwrap();

    // 2. Dark/secure frame overrides display mismatch.
    let fid2 = ingest_frame(&session, 2, false, 0, false, 2, 20_000);
    let m2 = base_meta(10, 5, "fixture.app", 2, 20_000);
    match session.step_with_meta(fid2, vec![], m2).unwrap() {
        StepOutcome::Paused { reason } => assert!(reason.starts_with("STEP:PROT_SECURE_DARK"), "{reason}"),
        other => panic!("expected STEP:PROT_SECURE_DARK, got {other:?}"),
    }
    session.resume().unwrap();

    // 3. Protected window meta overrides cropped geometry.
    let fid3 = ingest_frame(&session, 3, true, 0, true, 3, 30_000);
    let mut m3 = base_meta(10, 0, "fixture.app", 3, 30_000);
    m3.protected_window_detected = true;
    m3.protected_window_reason = "STEP:PROT_SYS_SHADE".into();
    match session.step_with_meta(fid3, vec![], m3).unwrap() {
        StepOutcome::Paused { reason } => assert!(reason.starts_with("STEP:PROT_SYS_SHADE"), "{reason}"),
        other => panic!("expected STEP:PROT_SYS_SHADE, got {other:?}"),
    }

    assert_eq!(brain.calls(), 0);
}

#[test]
fn infinix_diag_all_safety_pause_branches_and_frame_status_emit_allowlisted_step_codes() {
    use agentdroid_core::brain::AgentAction;
    use agentdroid_core::safety::{evaluate_action, SafetyDecision};
    use agentdroid_core::session::StepFrameStatus;
    use agentdroid_core::tree::UiSnapshot;

    // 1. PROTECTED_PACKAGES_ALWAYS must emit STEP:PROT_CRED and never leak package name.
    let cred_pkg_node = node(
        0, None, 10, 0, UiWindowKind::Application, true,
        "com.android.credentialmanager", "Private Transfer", "", "",
        rect(0, 0, 320, 640), true,
    );
    let snap_cred = UiSnapshot::build(1, vec![cred_pkg_node], "dev.agentdroid.offlinediag", None);
    let cred_reason = snap_cred.protected_reason.expect("credentialmanager must be protected");
    assert!(cred_reason.starts_with("STEP:PROT_CRED"), "{cred_reason}");
    assert!(!cred_reason.contains("com.android.credentialmanager"), "{cred_reason}");

    // 2. Direct SafetyDecision::PauseForManualInput branches emit allowlisted STEP: codes.
    let safe_app = node(
        0, None, 10, 0, UiWindowKind::Application, true,
        "example.app", "App", "Hello", "example.app:id/ok",
        rect(20, 100, 300, 180), true,
    );
    let sensitive_app = RawUiNode {
        password: true,
        editable: true,
        ..node(
            1, None, 10, 0, UiWindowKind::Application, true,
            "example.app", "App", "OTP 998877", "example.app:id/secret_pin_field",
            rect(20, 220, 300, 300), true,
        )
    };
    let bottom_app = node(
        3, None, 10, 0, UiWindowKind::Application, true,
        "example.app", "App", "Footer", "example.app:id/footer",
        rect(20, 340, 300, 390), true,
    );
    let ime_overlay = node(
        2, None, 11, 0, UiWindowKind::InputMethod, false,
        "com.secret.bank", "IME", "Key", "ime_key",
        rect(20, 400, 300, 560), true,
    );
    let mut ime_overlay = ime_overlay;
    ime_overlay.window_layer = 10;

    let snap_mix = UiSnapshot::build(
        2,
        vec![safe_app.clone(), sensitive_app.clone(), bottom_app, ime_overlay],
        "dev.agentdroid.offlinediag",
        None,
    );

    let check_pause = |action: AgentAction, expected_prefix: &str| {
        match evaluate_action(&action, &snap_mix) {
            SafetyDecision::PauseForManualInput { reason } => {
                assert!(
                    reason.starts_with(expected_prefix),
                    "expected `{expected_prefix}`, got `{reason}`"
                );
                assert_no_canary_leak(&reason);
            }
            other => panic!("expected PauseForManualInput({expected_prefix}), got {other:?}"),
        }
    };

    check_pause(AgentAction::Tap { x: 100, y: 260 }, "STEP:SENSITIVE_TARGET");
    check_pause(AgentAction::Tap { x: 100, y: 450 }, "STEP:SENSITIVE_OVERLAY");
    check_pause(
        AgentAction::Swipe {
            start_x: 100,
            start_y: 140,
            end_x: 100,
            end_y: 360,
            duration_ms: 250,
        },
        "STEP:SENSITIVE_GESTURE",
    );
    check_pause(
        AgentAction::TypeText {
            text: "hello".into(),
            node_id: None,
            target_x: None,
            target_y: None,
            sensitive_target: true,
            submit: false,
        },
        "STEP:SENSITIVE_INPUT",
    );
    check_pause(
        AgentAction::TypeText {
            text: "my password".into(),
            node_id: None,
            target_x: None,
            target_y: None,
            sensitive_target: false,
            submit: false,
        },
        "STEP:SENSITIVE_TEXT",
    );
    check_pause(
        AgentAction::TypeText {
            text: "ordinary".into(),
            node_id: None,
            target_x: None,
            target_y: None,
            sensitive_target: false,
            submit: false,
        },
        "STEP:SENSITIVE_INPUT",
    );

    // 3. Empty/transparent frame emits STEP:PROT_EMPTY_FRAME and StepFrameStatus::EmptyAlpha.
    let brain = CountingBrain::new(vec![BrainDecision {
        tool_call: RawToolCall::Tap { x: 100, y: 260 },
        call_id: None,
        model_parts: vec![json!({"functionCall": {"name": "tap", "args": {"x": 100, "y": 260}}})],
        thought_signature: None,
    }]);
    let session = SessionCore::with_provider(
        SessionConfig {
            max_steps: 2,
            ..SessionConfig::default()
        },
        "AIzaFAKEKEY1234567890".into(),
        brain.clone(),
    )
    .unwrap();
    session.start("send 500 dollars".into()).unwrap();

    let transparent_rgba = vec![0u8; 320 * 640 * 4];
    let mut empty_meta = FrameMetadata::fullscreen(320, 640);
    empty_meta.frame_generation = 1;
    empty_meta.frame_timestamp_ns = 10_000;
    let fid_empty = frame::ingest_rgba_for_session_epoch(
        session.session_id(),
        Some(session.current_epoch()),
        &transparent_rgba,
        320,
        640,
        1280,
        4,
        empty_meta,
    )
    .unwrap();
    match session
        .step_with_meta(
            fid_empty,
            vec![safe_app.clone()],
            base_meta(10, 0, "example.app", 1, 10_000),
        )
        .unwrap()
    {
        StepOutcome::Paused { reason } => {
            assert!(reason.starts_with("STEP:PROT_EMPTY_FRAME"), "{reason}");
            assert_no_canary_leak(&reason);
        }
        other => panic!("expected STEP:PROT_EMPTY_FRAME, got {other:?}"),
    }
    assert_eq!(session.last_frame_status(), StepFrameStatus::EmptyAlpha);
    assert_eq!(session.last_pruned_node_count(), 0);
    session.resume().unwrap();

    // 4. PauseForManualInput via SessionCore emits STEP:SENSITIVE_TARGET and sets pruned node count.
    let fid_sens = ingest_frame(&session, 2, true, 0, false, 2, 20_000);
    match session
        .step_with_meta(
            fid_sens,
            vec![safe_app.clone(), sensitive_app.clone()],
            base_meta(10, 0, "example.app", 2, 20_000),
        )
        .unwrap()
    {
        StepOutcome::Paused { reason } => {
            assert!(reason.starts_with("STEP:SENSITIVE_TARGET"), "{reason}");
            assert_no_canary_leak(&reason);
        }
        other => panic!("expected STEP:SENSITIVE_TARGET, got {other:?}"),
    }
    assert_eq!(session.last_frame_status(), StepFrameStatus::Ok);
    assert!(session.last_pruned_node_count() >= 1);
    session.resume().unwrap();

    // 5. PauseForManualInput reaching max_steps stops terminally with BUDGET_STEPS.
    let brain_cap = CountingBrain::new(vec![BrainDecision {
        tool_call: RawToolCall::Tap { x: 100, y: 260 },
        call_id: None,
        model_parts: vec![json!({"functionCall": {"name": "tap", "args": {"x": 100, "y": 260}}})],
        thought_signature: None,
    }]);
    let session_cap = SessionCore::with_provider(
        SessionConfig {
            max_steps: 1,
            ..SessionConfig::default()
        },
        "AIzaFAKEKEY1234567890".into(),
        brain_cap,
    )
    .unwrap();
    session_cap.start("cmd".into()).unwrap();
    let fid_cap = ingest_frame(&session_cap, 3, true, 0, false, 1, 10_000);
    assert!(matches!(
        session_cap
            .step_with_meta(
                fid_cap,
                vec![safe_app.clone(), sensitive_app],
                base_meta(10, 0, "example.app", 1, 10_000),
            )
            .unwrap(),
        StepOutcome::Stopped
    ));
    assert_eq!(session_cap.last_stop_code(), "BUDGET_STEPS");

    // 6. AgentAction::Done records last_stop_code() == "DONE".
    let brain_done = CountingBrain::new(vec![]);
    let session_done = SessionCore::with_provider(
        SessionConfig::default(),
        "test-key".into(),
        brain_done,
    )
    .unwrap();
    session_done.start("cmd".into()).unwrap();
    let fid_done = ingest_frame(&session_done, 4, true, 0, false, 1, 10_000);
    assert!(matches!(
        session_done
            .step_with_meta(
                fid_done,
                vec![safe_app],
                base_meta(10, 0, "example.app", 1, 10_000),
            )
            .unwrap(),
        StepOutcome::Done { .. }
    ));
    assert_eq!(session_done.last_stop_code(), "DONE");
}

#[cfg(feature = "offline-test-provider")]
#[test]
fn infinix_diag_offline_diag_reaches_open_profile_after_self_pause_without_leaking_command() {
    use agentdroid_core::brain::offline_fixture::{
        OfflineFixtureBrain, OFFLINE_FIXTURE_TARGET_PACKAGE as P,
    };
    use agentdroid_core::session::ActionExecutionResult;

    let cfg = SessionConfig {
        app_package: "dev.agentdroid.offlinediag".to_string(),
        ..SessionConfig::default()
    };
    let session = SessionCore::with_provider(
        cfg,
        "offline-no-key".into(),
        Arc::new(OfflineFixtureBrain::new()),
    )
    .unwrap();
    session.start("SECRET_CANARY_CMD_42".into()).unwrap();

    // Step 1: self package still active -> pauses with STEP:PKG_SELF (0 actions).
    let fid1 = ingest_frame(&session, 1, true, 0, false, 1, 10_000);
    let self_meta = base_meta(1, 0, "dev.agentdroid.offlinediag", 1, 10_000);
    match session.step_with_meta(fid1, vec![], self_meta).unwrap() {
        StepOutcome::Paused { reason } => assert!(reason.starts_with("STEP:PKG_SELF"), "{reason}"),
        other => panic!("expected STEP:PKG_SELF, got {other:?}"),
    }
    session.resume().unwrap();

    // Step 2: FixtureTarget stabilizes with parent "Open profile" + decorative child "Profile".
    let fid2 = ingest_frame(&session, 2, true, 0, false, 2, 20_000);
    let nodes = vec![
        node(
            0, None, 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "Open profile", "dev.agentdroid.fixturetarget:id/btn_open_profile",
            rect(20, 120, 300, 220), true,
        ),
        node(
            1, Some(0), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "Profile", "dev.agentdroid.fixturetarget:id/txt_profile",
            rect(60, 140, 260, 200), false,
        ),
    ];
    let ok_meta = base_meta(7, 0, P, 2, 20_000);
    let action_id = match session.step_with_meta(fid2, nodes.clone(), ok_meta.clone()).unwrap() {
        StepOutcome::ExecuteAction { action_id, action, .. } => {
            assert!(matches!(action, agentdroid_core::brain::AgentAction::TapNode { .. }));
            action_id
        }
        other => panic!("expected ExecuteAction TapNode on Open profile, got {other:?}"),
    };
    session
        .verify_before_execute(action_id.clone(), nodes.clone(), ok_meta.clone(), 320, 640, 0, 0)
        .unwrap();
    session
        .report(
            action_id,
            ActionExecutionResult {
                success: true,
                message: "ok".into(),
            },
        )
        .unwrap();

    // Step 3: Done summary MUST NOT leak user command or package name.
    let fid3 = ingest_frame(&session, 3, true, 0, false, 3, 30_000);
    let ok_meta3 = base_meta(7, 0, P, 3, 30_000);
    match session.step_with_meta(fid3, nodes, ok_meta3).unwrap() {
        StepOutcome::Done { summary } => {
            assert!(!summary.contains("SECRET_CANARY_CMD_42"), "{summary}");
            assert!(!summary.contains(P), "{summary}");
        }
        other => panic!("expected Done, got {other:?}"),
    }
}

#[cfg(feature = "offline-test-provider")]
#[test]
fn infinix_diag_full_fixture_target_layout_with_toggle_otp_and_delete_siblings_does_not_false_pause() {
    use agentdroid_core::brain::offline_fixture::{
        OfflineFixtureBrain, OFFLINE_FIXTURE_TARGET_PACKAGE as P,
    };
    use agentdroid_core::brain::AgentAction;
    use agentdroid_core::safety::{evaluate_action, SafetyDecision};
    use agentdroid_core::tree::UiSnapshot;

    let full_fixture_tree = || -> Vec<RawUiNode> {
        let mut scroll = node(
            0, None, 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "", "dev.agentdroid.fixturetarget:id/fixtureScrollView",
            rect(0, 60, 320, 620), false,
        );
        scroll.class_name = "android.widget.ScrollView".into();
        scroll.scrollable = true;

        let mut root_ll = node(
            1, Some(0), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "", "",
            rect(0, 60, 320, 620), false,
        );
        root_ll.class_name = "android.widget.LinearLayout".into();

        let mut banner = node(
            2, Some(1), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "SYNTHETIC FRAME BEACON · TICK 0",
            "dev.agentdroid.fixturetarget:id/freshnessIndicatorText",
            rect(16, 66, 304, 100), false,
        );
        banner.class_name = "android.widget.TextView".into();

        let mut open_profile = node(
            3, Some(1), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "", "dev.agentdroid.fixturetarget:id/btnOpenProfileContainer",
            rect(16, 106, 304, 162), true,
        );
        open_profile.class_name = "android.widget.LinearLayout".into();
        open_profile.content_desc = "Open profile".into();

        let mut open_profile_child = node(
            4, Some(3), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "Profile", "dev.agentdroid.fixturetarget:id/txtOpenProfileChild",
            rect(90, 120, 230, 148), false,
        );
        open_profile_child.class_name = "android.widget.TextView".into();

        let delete_btn = node(
            5, Some(1), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "Delete Fixture Item", "dev.agentdroid.fixturetarget:id/btnDeleteFixture",
            rect(16, 170, 304, 222), true,
        );

        let mut toggle_row = node(
            6, Some(1), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "", "",
            rect(16, 230, 304, 280), false,
        );
        toggle_row.class_name = "android.widget.LinearLayout".into();

        // Sibling button matching SENSITIVE_FIELD_KEYWORDS ("otp") in the exact real XML layout!
        let toggle_otp = node(
            7, Some(6), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "Toggle Synthetic OTP", "dev.agentdroid.fixturetarget:id/btnToggleOtp",
            rect(16, 230, 156, 280), true,
        );
        let toggle_secure = node(
            8, Some(6), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "Toggle FLAG_SECURE", "dev.agentdroid.fixturetarget:id/btnToggleFlagSecure",
            rect(164, 230, 304, 280), true,
        );

        let mut list_box = node(
            9, Some(1), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "", "dev.agentdroid.fixturetarget:id/fixtureListContainer",
            rect(16, 290, 304, 600), false,
        );
        list_box.class_name = "android.widget.LinearLayout".into();

        let mut item1 = node(
            10, Some(9), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "Fixture item alpha", "",
            rect(16, 296, 304, 360), false,
        );
        item1.class_name = "android.widget.TextView".into();

        let mut item2 = node(
            11, Some(9), 7, 0, UiWindowKind::Application, true, P, "Fixture Target",
            "Fixture item beta", "",
            rect(16, 368, 304, 480), false,
        );
        item2.class_name = "android.widget.TextView".into();

        vec![
            scroll,
            root_ll,
            banner,
            open_profile,
            open_profile_child,
            delete_btn,
            toggle_row,
            toggle_otp,
            toggle_secure,
            list_box,
            item1,
            item2,
        ]
    };

    let make_session = || {
        SessionCore::with_provider(
            SessionConfig {
                app_package: "dev.agentdroid.offlinediag".to_string(),
                ..SessionConfig::default()
            },
            "offline-no-key".into(),
            Arc::new(OfflineFixtureBrain::new()),
        )
        .unwrap()
    };

    // A. Default "Open profile" MUST execute TapNode without false-pausing on sibling Toggle Synthetic OTP.
    let s_open = make_session();
    s_open.start("Open profile".into()).unwrap();
    let f1 = ingest_frame(&s_open, 10, true, 0, false, 1, 10_000);
    let nodes = full_fixture_tree();
    let meta = base_meta(7, 0, P, 1, 10_000);
    let action_id = match s_open.step_with_meta(f1, nodes.clone(), meta.clone()).unwrap() {
        StepOutcome::ExecuteAction { action_id, action, .. } => {
            assert!(matches!(action, AgentAction::TapNode { .. }));
            action_id
        }
        other => panic!("expected ExecuteAction TapNode on Open profile, got {other:?}"),
    };
    s_open
        .verify_before_execute(action_id, nodes.clone(), meta.clone(), 320, 640, 0, 0)
        .unwrap();

    // B. "confirm" MUST require confirmation on Delete Fixture Item.
    let s_conf = make_session();
    s_conf.start("confirm".into()).unwrap();
    let f2 = ingest_frame(&s_conf, 20, true, 0, false, 1, 10_000);
    match s_conf.step_with_meta(f2, nodes.clone(), meta.clone()).unwrap() {
        StepOutcome::NeedsConfirmation { confirmation } => {
            assert_eq!(confirmation.risk_category, "destructive_action");
        }
        other => panic!("expected NeedsConfirmation for Delete Fixture Item, got {other:?}"),
    }

    // C. "scroll" MUST execute Scroll cleanly without false-pausing on sibling Toggle Synthetic OTP.
    let s_scroll = make_session();
    s_scroll.start("scroll".into()).unwrap();
    let f3 = ingest_frame(&s_scroll, 30, true, 0, false, 1, 10_000);
    let scroll_id = match s_scroll.step_with_meta(f3, nodes.clone(), meta.clone()).unwrap() {
        StepOutcome::ExecuteAction { action_id, action, .. } => {
            assert!(matches!(action, AgentAction::Scroll { .. }));
            action_id
        }
        other => panic!("expected ExecuteAction Scroll on fixture list, got {other:?}"),
    };
    s_scroll
        .verify_before_execute(scroll_id, nodes.clone(), meta.clone(), 320, 640, 0, 0)
        .unwrap();

    // D. Direct Tap on Toggle Synthetic OTP MUST still pause with STEP:SENSITIVE_TARGET.
    let snap = UiSnapshot::build_with_meta(1, nodes, "dev.agentdroid.offlinediag", None, meta);
    match evaluate_action(&AgentAction::Tap { x: 80, y: 255 }, &snap) {
        SafetyDecision::PauseForManualInput { reason } => {
            assert!(reason.starts_with("STEP:SENSITIVE_TARGET"), "{reason}");
        }
        other => panic!("expected STEP:SENSITIVE_TARGET on direct OTP toggle tap, got {other:?}"),
    }
}
