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
            "PRE_POST_MISMATCH_UNVERIFIED",
            "STEP:PRE_POST_MISMATCH",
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
