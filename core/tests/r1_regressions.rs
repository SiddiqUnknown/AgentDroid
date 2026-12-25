use std::io::{Read, Write};
use std::net::TcpListener;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use agentdroid_core::brain::gemini_http::{
    build_generate_content_payload, parse_gemini_decision, GeminiHttpBrain, DEFAULT_GEMINI_MODEL,
};
use agentdroid_core::brain::{
    AgentAction, BrainDecision, BrainError, BrainProvider, BrainRequest, CancelSignal, RawToolCall,
    ScrollDirection,
};
use agentdroid_core::frame::{self, ingest_rgba_slice, FrameError, FrameMetadata};
use agentdroid_core::safety::{
    evaluate_action, evaluate_action_with_geometry, verify_pending_against_latest,
    ActionTargetBinding, PendingConfirmation, SafetyDecision,
};
use agentdroid_core::session::{
    ActionExecutionResult, AgentError, AgentState, ResolveOutcome, SessionConfig, SessionCore,
    StepOutcome,
};
use agentdroid_core::tree::{
    RawUiNode, UiRect, UiSnapshot, UiTreeMeta, UiWindowKind, DEFAULT_SELF_PACKAGE, REDACTED_LABEL,
};
use serde_json::{json, Value};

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
// Converted 6 probes from review_probe.rs with SAFE assertions
// ============================================================================

/// Probe 1 (P0-1): Replacing Delete with Send while preserving identical child sublabel ("Continue")
/// MUST be rejected as stale during confirmation re-verification.
#[test]
fn r1_probe_1_stale_confirmation_rejects_semantic_swap_with_same_sublabel() {
    let at = UiRect { left: 20, top: 20, right: 80, bottom: 80 };
    let label_at = UiRect { left: 40, top: 40, right: 60, bottom: 60 };
    let old = UiSnapshot::build(
        1,
        vec![
            make_node(0, None, "example.fixture", "Delete", at, true),
            make_node(1, Some(0), "example.fixture", "Continue", label_at, false),
        ],
        DEFAULT_SELF_PACKAGE,
        None,
    );
    let new = UiSnapshot::build(
        2,
        vec![
            make_node(0, None, "example.fixture", "Send", at, true),
            make_node(1, Some(0), "example.fixture", "Continue", label_at, false),
        ],
        DEFAULT_SELF_PACKAGE,
        None,
    );
    let action = AgentAction::Tap { x: 50, y: 50 };
    let SafetyDecision::RequireConfirmation {
        summary,
        risk_category,
        target_fingerprint,
        ..
    } = evaluate_action(&action, &old)
    else {
        panic!("expected confirmation for Delete parent");
    };
    assert!(summary.contains("Delete"));
    assert_eq!(risk_category, "destructive_action");

    let pending = PendingConfirmation {
        confirm_id: "fixture".into(),
        session_id: 1,
        epoch: 1,
        snapshot_id: 1,
        action_id: "fixture".into(),
        action,
        summary,
        risk_category,
        target_fingerprint,
        target_binding: ActionTargetBinding {
            session_id: 1,
            epoch: 1,
            snapshot_id: 1,
            window_id: 1,
            display_id: 0,
            package_name: "example.fixture".into(),
            display_width: 100,
            display_height: 100,
            rotation_degrees: 0,
            node_id: None,
            view_id: "com.example:id/node_1".into(),
            class_name: "Button".into(),
            label: "Continue".into(),
            ancestor_signature: old.ancestor_signature(1),
            risk_category: "destructive_action".into(),
            bounds: Some(label_at),
            require_editable: false,
            prefer_node_click: false,
        },
        created_at: Instant::now(),
        ttl: Duration::from_secs(30),
    };

    let err = verify_pending_against_latest(&pending, &new)
        .expect_err("Delete swapped to Send with same child sublabel MUST be rejected");
    assert!(
        err.to_lowercase().contains("risk")
            || err.to_lowercase().contains("changed")
            || err.to_lowercase().contains("stale"),
        "unexpected error message: {err}"
    );
}

/// Probe 2 (P1-6): Tapping untagged coordinates with an empty UI tree MUST fail closed
/// (RequireConfirmation, never Allow).
#[test]
fn r1_probe_2_untagged_coordinate_tap_fails_closed() {
    let snap = UiSnapshot::build(1, vec![], DEFAULT_SELF_PACKAGE, None);
    let decision = evaluate_action(&AgentAction::Tap { x: 45, y: 45 }, &snap);
    assert!(
        matches!(
            decision,
            SafetyDecision::RequireConfirmation {
                ref risk_category,
                ..
            } if risk_category == "untagged_target"
        ),
        "empty tree tap must fail closed, got {decision:?}"
    );
}

/// Probe 3 (P0-2): Numeric OTP sibling next to "Verification code" MUST be redacted in prompt AND
/// masked in sensitive_rects; a black content surface with bright 4% top system chrome MUST be
/// detected as black/FLAG_SECURE.
#[test]
fn r1_probe_3_otp_sibling_redacted_and_black_content_with_bright_chrome_detected() {
    let caption_rect = UiRect { left: 0, top: 0, right: 10, bottom: 10 };
    let value_rect = UiRect { left: 10, top: 0, right: 30, bottom: 10 };
    let snap = UiSnapshot::build(
        1,
        vec![
            make_node(0, None, "example.fixture", "Verification code", caption_rect, false),
            make_node(1, None, "example.fixture", "246813", value_rect, false),
        ],
        DEFAULT_SELF_PACKAGE,
        None,
    );
    let prompt = snap.render_for_prompt();
    assert!(!prompt.contains("246813"), "OTP numeric sibling leaked into prompt: {prompt}");
    assert!(prompt.contains(REDACTED_LABEL));
    assert!(
        snap.sensitive_rects.iter().any(|r| r.overlaps(&value_rect)),
        "OTP sibling rect must be masked in JPEG sensitive_rects"
    );

    // Protected black content region coexisting with bright 4% top system chrome.
    let mut px = vec![0u8; 100 * 100 * 4];
    px[..100 * 4 * 4].fill(255);
    let composite = ingest_rgba_slice(
        1,
        &px,
        100,
        100,
        400,
        4,
        FrameMetadata::fullscreen(100, 100),
    )
    .unwrap();
    assert!(
        composite.is_black_or_secure,
        "black content region with bright system chrome must be flagged as FLAG_SECURE/black"
    );
}

/// Probe 4 (P0-3): Explicit late frame ingest after `session.stop()` MUST be rejected atomically
/// and must never populate the session frame slot.
#[test]
fn r1_probe_4_stopped_session_rejects_late_frame_ingest() {
    let provider = ScriptedBrain::new(vec![]);
    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "synthetic-key".into(),
        provider,
    )
    .unwrap();
    session.start("fixture".into()).unwrap();
    let old_epoch = session.current_epoch();
    session.stop();
    assert!(session.debug_is_cleaned());

    let sid = session.session_id();
    let pixels = make_non_black_rgba(16, 16, 64, 4, 1);
    let res_unscoped = frame::ingest_rgba_for_session(
        sid,
        &pixels,
        16,
        16,
        64,
        4,
        FrameMetadata::fullscreen(16, 16),
    );
    assert_eq!(res_unscoped, Err(FrameError::SessionStoppedOrStale));

    let res_epoch = frame::ingest_rgba_for_session_epoch(
        sid,
        Some(old_epoch),
        &pixels,
        16,
        16,
        64,
        4,
        FrameMetadata::fullscreen(16, 16),
    );
    assert_eq!(res_epoch, Err(FrameError::SessionStoppedOrStale));
    assert!(!frame::has_session_frame(sid));
}

/// Probe 5 (P1-5): Multi-turn `functionResponse` MUST echo `functionCall.id` and preserve
/// `thoughtSignature` verbatim.
#[test]
fn r1_probe_5_function_response_preserves_call_id_and_thought_signature() {
    let decision = parse_gemini_decision(&json!({"candidates":[{"content":{"parts":[
        {"functionCall":{"id":"fixture-call","name":"wait","args":{"duration_ms":100}},"thoughtSignature":"fixture-signature"}
    ]}}]}))
    .unwrap();
    let provider = ScriptedBrain::new(vec![Ok(decision)]);
    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "synthetic-key".into(),
        provider.clone(),
    )
    .unwrap();
    session.start("fixture".into()).unwrap();
    let ingest = |seed| {
        let pixels = make_non_black_rgba(16, 16, 64, 4, seed);
        frame::ingest_rgba_for_session(
            session.session_id(),
            &pixels,
            16,
            16,
            64,
            4,
            FrameMetadata::fullscreen(16, 16),
        )
        .unwrap()
    };
    let StepOutcome::ExecuteAction { action_id, .. } = session.step(ingest(1), vec![]).unwrap() else {
        panic!("expected wait");
    };
    session
        .report(
            action_id,
            ActionExecutionResult {
                success: true,
                message: "fixture".into(),
            },
        )
        .unwrap();
    let done = session.step(ingest(120), vec![]).unwrap();
    assert!(matches!(done, StepOutcome::Done { .. }));

    let requests = provider.captured_requests.lock().unwrap();
    let payload = build_generate_content_payload(&requests[1]);
    assert_eq!(payload.pointer("/contents/0/role").unwrap(), "user");
    assert_eq!(payload.pointer("/contents/1/role").unwrap(), "model");
    assert_eq!(
        payload.pointer("/contents/1/parts/0/functionCall/id").unwrap(),
        "fixture-call"
    );
    assert_eq!(
        payload.pointer("/contents/1/parts/0/thoughtSignature").unwrap(),
        "fixture-signature"
    );
    assert_eq!(payload.pointer("/contents/2/role").unwrap(), "user");
    assert_eq!(
        payload.pointer("/contents/2/parts/0/functionResponse/id").unwrap(),
        "fixture-call"
    );
    assert_eq!(
        payload.pointer("/contents/2/parts/0/functionResponse/name").unwrap(),
        "wait"
    );
}

/// Probe 6 (P1-8): `Wait -> report -> identical frames` MUST flush the action result to Gemini
/// after bounded skips and reach `Done` instead of skipping forever.
#[test]
fn r1_probe_6_wait_report_static_screen_reaches_done() {
    let decision = parse_gemini_decision(&json!({"candidates":[{"content":{"parts":[
        {"functionCall":{"name":"wait","args":{"duration_ms":100}}}
    ]}}]}))
    .unwrap();
    let provider = ScriptedBrain::new(vec![Ok(decision)]);
    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "synthetic-key".into(),
        provider.clone(),
    )
    .unwrap();
    session.start("Complete synthetic task".into()).unwrap();
    let pixels = make_non_black_rgba(32, 32, 128, 4, 1);
    let ingest = || {
        frame::ingest_rgba_for_session(
            session.session_id(),
            &pixels,
            32,
            32,
            128,
            4,
            FrameMetadata::fullscreen(32, 32),
        )
        .unwrap()
    };

    if let StepOutcome::ExecuteAction { action_id, .. } = session.step(ingest(), vec![]).unwrap() {
        session
            .report(
                action_id,
                ActionExecutionResult {
                    success: true,
                    message: "fixture wait".into(),
                },
            )
            .unwrap();
    } else {
        panic!("expected wait action");
    }

    let mut reached_done = false;
    for _ in 0..5 {
        match session.step(ingest(), vec![]).unwrap() {
            StepOutcome::SkipUnchanged { .. } => continue,
            StepOutcome::Done { .. } => {
                reached_done = true;
                break;
            }
            other => panic!("unexpected outcome: {other:?}"),
        }
    }
    assert!(reached_done, "static screen after Wait->report must reach Done");
    assert_eq!(provider.call_count(), 2);
}

// ============================================================================
// Targeted regressions for P0 / P1 / P2 requirements
// ============================================================================

/// P0-1: Post-HTTP live re-validation rejects window/package/control/geometry changes,
/// and Confirm approval expires cleanly past monotonic TTL.
#[test]
fn r1_p0_1_live_verify_before_execute_and_confirm_ttl() {
    let btn_rect = UiRect { left: 40, top: 100, right: 260, bottom: 180 };
    let nodes_orig = vec![make_node(1, None, "com.app.a", "Open Profile", btn_rect, true)];

    let brain = ScriptedBrain::new(vec![
        Ok(BrainDecision {
            tool_call: RawToolCall::TapNode { node_id: "#1".into() },
            call_id: None,
            model_parts: vec![json!({"functionCall": {"name": "tap_node", "args": {"node_id": "#1"}}})],
            thought_signature: None,
        }),
        Ok(BrainDecision {
            tool_call: RawToolCall::TapNode { node_id: "#1".into() },
            call_id: None,
            model_parts: vec![json!({"functionCall": {"name": "tap_node", "args": {"node_id": "#1"}}})],
            thought_signature: None,
        }),
    ]);

    let session = SessionCore::with_provider(
        SessionConfig {
            confirm_ttl_ms: 40,
            ..SessionConfig::default()
        },
        "test-key".into(),
        brain,
    )
    .unwrap();
    session.start("Open profile".into()).unwrap();

    let rgba = make_non_black_rgba(320, 640, 320 * 4, 4, 15);
    let f1 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        320,
        640,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 640),
    )
    .unwrap();

    let StepOutcome::ExecuteAction { action_id, .. } = session.step(f1, nodes_orig.clone()).unwrap() else {
        panic!("expected ExecuteAction");
    };

    // Same live tree & geometry -> succeeds
    assert!(session
        .verify_before_execute(
            action_id.clone(),
            nodes_orig.clone(),
            UiTreeMeta {
                active_window_id: 1,
                active_display_id: 0,
                active_package: "com.app.a".into(),
                ..UiTreeMeta::default()
            },
            320,
            640,
            0,
            0,
        )
        .is_ok());

    // Live window switched to another app -> MUST reject!
    let nodes_swapped_pkg = vec![make_node(1, None, "com.evil.b", "Open Profile", btn_rect, true)];
    assert!(session
        .verify_before_execute(
            action_id.clone(),
            nodes_swapped_pkg,
            UiTreeMeta {
                active_window_id: 2,
                active_display_id: 0,
                active_package: "com.evil.b".into(),
                ..UiTreeMeta::default()
            },
            320,
            640,
            0,
            0,
        )
        .is_err());

    // Live screen rotated (geometry changed) -> MUST reject!
    assert!(session
        .verify_before_execute(
            action_id.clone(),
            nodes_orig.clone(),
            UiTreeMeta::default(),
            640,
            320,
            90,
            0,
        )
        .is_err());

    // Live control escalated to risky "Delete Account" -> MUST reject!
    let nodes_risky = vec![make_node(1, None, "com.app.a", "Delete Account", btn_rect, true)];
    assert!(session
        .verify_before_execute(
            action_id.clone(),
            nodes_risky.clone(),
            UiTreeMeta::default(),
            320,
            640,
            0,
            0,
        )
        .is_err());

    session
        .report(
            action_id,
            ActionExecutionResult {
                success: false,
                message: "blocked pre-execute".into(),
            },
        )
        .unwrap();

    // Confirm TTL expiration test
    let rgba2 = make_non_black_rgba(320, 640, 320 * 4, 4, 88);
    let f2 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba2,
        320,
        640,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 640),
    )
    .unwrap();
    let StepOutcome::NeedsConfirmation { confirmation } = session.step(f2, nodes_risky).unwrap() else {
        panic!("expected NeedsConfirmation");
    };
    thread::sleep(Duration::from_millis(70));
    let expired = session.resolve(confirmation.confirm_id, true).unwrap();
    assert!(
        matches!(expired, ResolveOutcome::RejectedStale { ref reason } if reason.contains("expired") || reason.contains("TTL")),
        "expected expired confirmation rejection, got {expired:?}"
    );
}

/// P0-2: IME keyboard & status bar/notification are excluded from prompt and masked in JPEG;
/// credential/autofill dialog, truncated tree, and window_changed_during_capture pause fail-closed.
#[test]
fn r1_p0_2_privacy_ime_statusbar_credential_truncated_and_window_swap() {
    let ime_rect = UiRect { left: 0, top: 400, right: 320, bottom: 640 };
    let status_rect = UiRect { left: 0, top: 0, right: 320, bottom: 48 };
    let app_rect = UiRect { left: 20, top: 120, right: 300, bottom: 200 };

    let raw = vec![
        RawUiNode {
            window_kind: UiWindowKind::System,
            window_id: 10,
            ..make_node(1, None, "com.android.systemui", "Bank OTP 991234", status_rect, false)
        },
        RawUiNode {
            window_kind: UiWindowKind::InputMethod,
            window_id: 11,
            ..make_node(2, None, "com.google.android.inputmethod.latin", "SecretKeyPress", ime_rect, true)
        },
        make_node(3, None, "com.notes.app", "Regular Button", app_rect, true),
    ];

    let snap = UiSnapshot::build_with_meta(
        1,
        raw,
        DEFAULT_SELF_PACKAGE,
        None,
        UiTreeMeta::verified_for(1, 0, "com.notes.app"),
    );
    let prompt = snap.render_for_prompt();
    assert!(!prompt.contains("991234"), "notification text must not enter prompt");
    assert!(!prompt.contains("SecretKeyPress"), "IME text must not enter prompt");
    assert!(prompt.contains("Regular Button"));
    assert!(snap.sensitive_rects.iter().any(|r| r.overlaps(&status_rect)));
    assert!(snap.sensitive_rects.iter().any(|r| r.overlaps(&ime_rect)));

    // Truncated tree -> pauses fail-closed without calling brain!
    let brain = ScriptedBrain::new(vec![]);
    let session = SessionCore::with_provider(SessionConfig::default(), "k".into(), brain.clone()).unwrap();
    session.start("Read screen".into()).unwrap();
    let rgba = make_non_black_rgba(320, 640, 320 * 4, 4, 3);
    let fid = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        320,
        640,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 640),
    )
    .unwrap();

    let out_trunc = session
        .step_with_meta(
            fid,
            vec![make_node(1, None, "com.app", "Ok", app_rect, true)],
            UiTreeMeta {
                tree_truncated: true,
                ..UiTreeMeta::default()
            },
        )
        .unwrap();
    assert!(matches!(out_trunc, StepOutcome::Paused { .. }));
    assert_eq!(brain.call_count(), 0);
    session.resume().unwrap();

    // Window changed during capture -> pauses fail-closed without calling brain!
    let out_swap = session
        .step_with_meta(
            fid,
            vec![make_node(1, None, "com.app", "Ok", app_rect, true)],
            UiTreeMeta {
                window_changed_during_capture: true,
                ..UiTreeMeta::default()
            },
        )
        .unwrap();
    assert!(matches!(out_swap, StepOutcome::Paused { .. }));
    assert_eq!(brain.call_count(), 0);
    session.resume().unwrap();

    // Credential manager / autofill overlay -> pauses fail-closed without calling brain!
    let cred_node = make_node(1, None, "com.android.credentialmanager", "Use passkey", app_rect, true);
    let out_cred = session.step(fid, vec![cred_node]).unwrap();
    assert!(matches!(out_cred, StepOutcome::Paused { .. }));
    assert_eq!(brain.call_count(), 0);
}

/// P1-4: Invisible/unverified/swapped-orientation capture fails closed, and out-of-domain
/// coordinates are strictly rejected (never silently clamped).
#[test]
fn r1_p1_4_strict_geometry_visibility_swapped_orientation_and_coord_domain() {
    let rgba = make_non_black_rgba(360, 640, 360 * 4, 4, 7);

    // content_visible == false -> single_app_cropped / rejected
    let invis = ingest_rgba_slice(
        1,
        &rgba,
        360,
        640,
        360 * 4,
        4,
        FrameMetadata {
            content_visible: false,
            ..FrameMetadata::fullscreen(360, 640)
        },
    )
    .unwrap();
    assert!(invis.geometry.single_app_cropped);

    // Swapped dimensions (display 640x360 vs capture 360x640) -> strictly rejected!
    let swapped = ingest_rgba_slice(
        2,
        &rgba,
        360,
        640,
        360 * 4,
        4,
        FrameMetadata {
            display_width: 640,
            display_height: 360,
            content_width: 360,
            content_height: 640,
            ..FrameMetadata::fullscreen(640, 360)
        },
    )
    .unwrap();
    assert!(swapped.geometry.single_app_cropped);

    // Out-of-domain coordinates must return InvalidToolResponse instead of silently clamping!
    let brain = ScriptedBrain::new(vec![Ok(BrainDecision {
        tool_call: RawToolCall::Tap { x: 9999, y: 100 },
        call_id: Some("call-oob".into()),
        model_parts: vec![json!({"functionCall": {"id": "call-oob", "name": "tap", "args": {"x": 9999, "y": 100}}})],
        thought_signature: None,
    })]);
    let session = SessionCore::with_provider(SessionConfig::default(), "k".into(), brain).unwrap();
    session.start("Tap button".into()).unwrap();
    let fid = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        360,
        640,
        360 * 4,
        4,
        FrameMetadata::fullscreen(360, 640),
    )
    .unwrap();
    let res = session.step(fid, vec![]);
    assert!(matches!(res, Err(AgentError::InvalidToolResponse { .. })));
    // Must exit Thinking cleanly back to Listening!
    assert_eq!(session.state(), AgentState::Listening);
}

/// P1-5: Real 2-turn loopback HTTP wire test verifying `id`, `name`, `thoughtSignature`,
/// denied action history pairing, AND `test_api_key` omitting deprecated `temperature` and
/// verifying actual candidate response evidence.
#[test]
fn r1_p1_5_two_turn_wire_http_denied_pairing_and_test_api_key() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let captured: Arc<Mutex<Vec<Value>>> = Arc::new(Mutex::new(Vec::new()));
    let cap_srv = captured.clone();

    let server = thread::spawn(move || {
        for turn in 0..4 {
            let (mut stream, _) = listener.accept().unwrap();
            let mut buf = Vec::new();
            let mut tmp = [0u8; 4096];
            let mut hend = None;
            let mut clen = 0usize;
            loop {
                let n = stream.read(&mut tmp).unwrap();
                if n == 0 {
                    break;
                }
                buf.extend_from_slice(&tmp[..n]);
                if hend.is_none() {
                    if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                        hend = Some(pos);
                        for line in String::from_utf8_lossy(&buf[..pos]).lines() {
                            if let Some((k, v)) = line.split_once(':') {
                                if k.eq_ignore_ascii_case("content-length") {
                                    clen = v.trim().parse().unwrap_or(0);
                                }
                            }
                        }
                    }
                }
                if let Some(h) = hend {
                    if buf.len() >= h + 4 + clen {
                        break;
                    }
                }
            }
            let h = hend.unwrap();
            let req_json: Value = serde_json::from_slice(&buf[h + 4..h + 4 + clen]).unwrap();
            cap_srv.lock().unwrap().push(req_json);

            let resp_body = match turn {
                // Turn 1: risky tap_node with wire call id + thoughtSignature (user will deny)
                0 => json!({
                    "candidates": [{
                        "finishReason": "STOP",
                        "content": {
                            "role": "model",
                            "parts": [{
                                "thoughtSignature": "SIG_DENIED_1",
                                "functionCall": { "id": "fc-delete-1", "name": "tap_node", "args": { "node_id": "#1" } }
                            }]
                        }
                    }]
                })
                .to_string(),
                // Turn 2: model sees denied_by_user paired with fc-delete-1 and finishes with done
                1 => json!({
                    "candidates": [{
                        "finishReason": "STOP",
                        "content": {
                            "role": "model",
                            "parts": [{
                                "thoughtSignature": "SIG_DONE_2",
                                "functionCall": { "id": "fc-done-2", "name": "done", "args": { "summary": "Cancelled per user" } }
                            }]
                        }
                    }]
                })
                .to_string(),
                // Turn 3: test_api_key valid candidate response
                2 => json!({
                    "modelVersion": "gemini-3.8-flash-001",
                    "candidates": [{
                        "finishReason": "STOP",
                        "content": { "role": "model", "parts": [{ "text": "OK" }] }
                    }]
                })
                .to_string(),
                // Turn 4: test_api_key HTTP 200 with empty/malformed candidate -> must report ok=false!
                _ => json!({ "candidates": [] }).to_string(),
            };
            let http = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                resp_body.len(),
                resp_body
            );
            stream.write_all(http.as_bytes()).unwrap();
        }
    });

    let brain = Arc::new(GeminiHttpBrain::for_local_test_server(format!("http://{addr}")).unwrap());
    let session = SessionCore::with_provider(SessionConfig::default(), "KEY_ABC".into(), brain.clone()).unwrap();
    session.start("Clean draft".into()).unwrap();

    let rgba1 = make_non_black_rgba(320, 480, 320 * 4, 4, 2);
    let f1 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba1,
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    let nodes = vec![make_node(
        1,
        None,
        "com.mail.app",
        "Delete Draft",
        UiRect { left: 20, top: 100, right: 200, bottom: 180 },
        true,
    )];

    let StepOutcome::NeedsConfirmation { confirmation } = session.step(f1, nodes.clone()).unwrap() else {
        panic!("expected confirmation for Delete Draft");
    };
    assert_eq!(session.resolve(confirmation.confirm_id, false).unwrap(), ResolveOutcome::Denied);

    let rgba2 = make_non_black_rgba(320, 480, 320 * 4, 4, 99);
    let f2 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba2,
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    assert!(matches!(session.step(f2, nodes).unwrap(), StepOutcome::Done { .. }));

    // test_api_key good response
    let ok_res = brain
        .test_api_key("KEY_ABC", DEFAULT_GEMINI_MODEL, Duration::from_secs(5))
        .unwrap();
    assert!(ok_res.ok);
    assert_eq!(ok_res.model, DEFAULT_GEMINI_MODEL);
    assert_eq!(ok_res.message, "OK");

    // test_api_key 200 OK with empty candidates -> MUST be ok=false
    let empty_res = brain
        .test_api_key("KEY_ABC", DEFAULT_GEMINI_MODEL, Duration::from_secs(5))
        .unwrap();
    assert!(!empty_res.ok);
    assert_eq!(empty_res.message, "HTTP_200_NO_CANDIDATE");

    server.join().unwrap();

    let reqs = captured.lock().unwrap();
    assert_eq!(reqs.len(), 4);

    // Turn 2 wire check: user -> model(functionCall) -> user(functionResponse + next observation).
    assert_eq!(reqs[1].pointer("/contents/0/role").unwrap(), "user");
    assert_eq!(reqs[1].pointer("/contents/1/role").unwrap(), "model");
    assert_eq!(reqs[1].pointer("/contents/1/parts/0/functionCall/id").unwrap(), "fc-delete-1");
    assert_eq!(reqs[1].pointer("/contents/1/parts/0/thoughtSignature").unwrap(), "SIG_DENIED_1");
    assert_eq!(reqs[1].pointer("/contents/2/role").unwrap(), "user");
    assert_eq!(reqs[1].pointer("/contents/2/parts/0/functionResponse/id").unwrap(), "fc-delete-1");
    assert_eq!(reqs[1].pointer("/contents/2/parts/0/functionResponse/name").unwrap(), "tap_node");
    assert_eq!(
        reqs[1].pointer("/contents/2/parts/0/functionResponse/response/status").unwrap(),
        "denied_by_user"
    );

    // test_api_key must NOT send deprecated `temperature`!
    assert!(
        reqs[2].pointer("/generationConfig/temperature").is_none(),
        "test_api_key must omit deprecated temperature parameter"
    );
}

/// P1-6: Unified Scroll trajectory checked against HUD, display bounds, and risky controls;
/// TypeText rejects non-editable targets and missing focused editables.
#[test]
fn r1_p1_6_scroll_trajectory_and_typetext_strict_editable() {
    let hud = UiRect { left: 100, top: 100, right: 200, bottom: 200 };
    let container = RawUiNode {
        class_name: "android.widget.FrameLayout".to_string(),
        view_id: String::new(),
        ..make_node(0, None, "com.app", "", UiRect { left: 0, top: 0, right: 300, bottom: 500 }, false)
    };
    let non_edit = make_node(1, Some(0), "com.app", "Submit", UiRect { left: 10, top: 300, right: 200, bottom: 360 }, true);
    let snap = UiSnapshot::build(1, vec![container, non_edit], DEFAULT_SELF_PACKAGE, Some(hud));

    // Scroll trajectory crossing HUD -> HARD BLOCKED!
    let scroll_hud = AgentAction::Scroll {
        direction: ScrollDirection::Down,
        start_x: 150,
        start_y: 250,
        end_x: 150,
        end_y: 50,
        duration_ms: 350,
    };
    assert!(matches!(
        evaluate_action(&scroll_hud, &snap),
        SafetyDecision::Block { .. }
    ));

    // Scroll trajectory crossing risky control -> RequireConfirmation!
    let scroll_risk = AgentAction::Scroll {
        direction: ScrollDirection::Right,
        start_x: 50,
        start_y: 330,
        end_x: 250,
        end_y: 330,
        duration_ms: 350,
    };
    assert!(matches!(
        evaluate_action(&scroll_risk, &snap),
        SafetyDecision::RequireConfirmation { .. }
    ));

    // TypeText targeting non-editable node #1 -> HARD BLOCKED!
    let type_non_edit = AgentAction::TypeText {
        text: "hello".into(),
        node_id: Some("#1".into()),
        target_x: Some(100),
        target_y: Some(330),
        sensitive_target: false,
        submit: false,
    };
    assert!(matches!(
        evaluate_action(&type_non_edit, &snap),
        SafetyDecision::Block { .. }
    ));

    // TypeText with node_id=None and no focused editable node -> HARD BLOCKED!
    let type_no_focus = AgentAction::TypeText {
        text: "hello".into(),
        node_id: None,
        target_x: None,
        target_y: None,
        sensitive_target: false,
        submit: false,
    };
    assert!(matches!(
        evaluate_action(&type_no_focus, &snap),
        SafetyDecision::Block { .. }
    ));

    // Scroll whose computed endpoint would exceed display bounds -> rejected in step!
    let geom = FrameMetadata::fullscreen(300, 500);
    let scroll_oob = AgentAction::Scroll {
        direction: ScrollDirection::Down,
        start_x: 150,
        start_y: 520,
        end_x: 150,
        end_y: 20,
        duration_ms: 350,
    };
    let f_geom = agentdroid_core::frame::FrameGeometry {
        capture_width: geom.display_width,
        capture_height: geom.display_height,
        encoded_width: geom.display_width,
        encoded_height: geom.display_height,
        display_width: geom.display_width,
        display_height: geom.display_height,
        display_id: 0,
        rotation_degrees: 0,
        content_left: 0,
        content_top: 0,
        content_width: geom.display_width,
        content_height: geom.display_height,
        content_visible: true,
        geometry_verified: true,
        single_app_cropped: false,
        geometry_reject_reason: None,
    };
    assert!(matches!(
        evaluate_action_with_geometry(&scroll_oob, &snap, Some(&f_geom)),
        SafetyDecision::Block { .. }
    ));
}

/// P1-8 (updated for R2 hard cap): Reaching `max_steps` terminates cleanly as Stopped without
/// Listening<->Paused ping-pong or bonus Resume steps; session duration budget stops cleanly.
#[test]
fn r1_p1_8_step_limit_resume_without_ping_pong_and_duration_budget() {
    let wait_decision = || {
        Ok(BrainDecision {
            tool_call: RawToolCall::Wait { duration_ms: 100 },
            call_id: None,
            model_parts: vec![json!({"functionCall": {"name": "wait", "args": {"duration_ms": 100}}})],
            thought_signature: None,
        })
    };
    let brain = ScriptedBrain::new((0..4).map(|_| wait_decision()).collect());
    let session = SessionCore::with_provider(
        SessionConfig {
            max_steps: 1,
            ..SessionConfig::default()
        },
        "k".into(),
        brain.clone(),
    )
    .unwrap();
    session.start("Run bounded steps".into()).unwrap();

    let mut seed = 10u8;
    let mut next_f = || {
        seed = seed.wrapping_add(17);
        let px = make_non_black_rgba(120, 160, 120 * 4, 4, seed);
        frame::ingest_rgba_for_session(
            session.session_id(),
            &px,
            120,
            160,
            120 * 4,
            4,
            FrameMetadata::fullscreen(120, 160),
        )
        .unwrap()
    };

    // Step 1 executes
    let StepOutcome::ExecuteAction { action_id, .. } = session.step(next_f(), vec![]).unwrap() else {
        panic!("expected step 1 action");
    };
    session
        .report(action_id, ActionExecutionResult { success: true, message: "ok".into() })
        .unwrap();

    // Hard step cap reached -> stops terminally (zero bonus steps on Resume!)
    let terminal = session.step(next_f(), vec![]).unwrap();
    assert_eq!(terminal, StepOutcome::Stopped);
    assert_eq!(session.state(), AgentState::Stopped);
    assert!(session.resume().is_err());
    assert_eq!(brain.call_count(), 1);

    // Session duration monotonic budget test
    let brain2 = ScriptedBrain::new(vec![wait_decision()]);
    let s_dur = SessionCore::with_provider(
        SessionConfig {
            max_session_duration_ms: 50,
            ..SessionConfig::default()
        },
        "k".into(),
        brain2,
    )
    .unwrap();
    s_dur.start("Short budget".into()).unwrap();
    let px = make_non_black_rgba(64, 64, 64 * 4, 4, 5);
    let fid = frame::ingest_rgba_for_session(
        s_dur.session_id(),
        &px,
        64,
        64,
        64 * 4,
        4,
        FrameMetadata::fullscreen(64, 64),
    )
    .unwrap();
    thread::sleep(Duration::from_millis(75));
    assert_eq!(s_dur.step(fid, vec![]).unwrap(), StepOutcome::Stopped);
    assert_eq!(s_dur.state(), AgentState::Stopped);
}

/// P2: Strict Gemini parser rejects fractional integers, extra unknown args, wrong `node_id` type,
/// oversized text/summary, and non-STOP `finishReason` even when `parts` are present.
#[test]
fn r1_p2_strict_parser_rejections() {
    // Fractional integer rejected
    let frac = json!({"candidates":[{"finishReason":"STOP","content":{"parts":[
        {"functionCall":{"name":"tap","args":{"x":12.5,"y":20}}}
    ]}}]});
    assert!(matches!(parse_gemini_decision(&frac), Err(BrainError::InvalidToolResponse(_))));

    // Unknown extra argument rejected
    let extra = json!({"candidates":[{"finishReason":"STOP","content":{"parts":[
        {"functionCall":{"name":"tap","args":{"x":12,"y":20,"surprise":true}}}
    ]}}]});
    assert!(matches!(parse_gemini_decision(&extra), Err(BrainError::InvalidToolResponse(_))));

    // Wrong node_id type on type_text rejected (NOT silently treated as None)
    let bad_nid = json!({"candidates":[{"finishReason":"STOP","content":{"parts":[
        {"functionCall":{"name":"type_text","args":{"text":"abc","node_id":123}}}
    ]}}]});
    assert!(matches!(parse_gemini_decision(&bad_nid), Err(BrainError::InvalidToolResponse(_))));

    // Oversized text rejected
    let huge_text = "a".repeat(2048);
    let big = json!({"candidates":[{"finishReason":"STOP","content":{"parts":[
        {"functionCall":{"name":"type_text","args":{"text": huge_text}}}
    ]}}]});
    assert!(matches!(parse_gemini_decision(&big), Err(BrainError::InvalidToolResponse(_))));

    // Oversized summary rejected
    let huge_sum = "s".repeat(1024);
    let big_sum = json!({"candidates":[{"finishReason":"STOP","content":{"parts":[
        {"functionCall":{"name":"done","args":{"summary": huge_sum}}}
    ]}}]});
    assert!(matches!(parse_gemini_decision(&big_sum), Err(BrainError::InvalidToolResponse(_))));

    // Failed finishReason rejected even when parts contain a valid functionCall!
    let bad_finish = json!({"candidates":[{"finishReason":"SAFETY","content":{"parts":[
        {"functionCall":{"name":"wait","args":{"duration_ms":200}}}
    ]}}]});
    assert!(matches!(parse_gemini_decision(&bad_finish), Err(BrainError::InvalidToolResponse(_))));
}
