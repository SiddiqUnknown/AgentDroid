use std::io::{Read, Write};
use std::net::TcpListener;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use agentdroid_core::brain::gemini_http::{
    parse_gemini_decision, tool_declarations, GeminiHttpBrain, DEFAULT_GEMINI_MODEL,
};
use agentdroid_core::brain::{
    AgentAction, BrainDecision, BrainError, BrainProvider, BrainRequest, CancelSignal, RawToolCall,
};
use agentdroid_core::frame::{
    self, ingest_rgba_slice, validate_rgba_layout, FrameError, FrameMetadata, MAX_LONGEST_EDGE_PX,
};
use agentdroid_core::session::{
    ActionExecutionResult, AgentError, AgentState, ResolveOutcome, SessionConfig, SessionCore,
    StepOutcome,
};
use agentdroid_core::tree::{RawUiNode, UiRect, UiSnapshot, DEFAULT_SELF_PACKAGE, REDACTED_LABEL};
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

#[test]
fn test_rgba_padded_validation_overflow_downscale_and_masking() {
    // Reject pixel_stride < 4
    assert!(matches!(
        validate_rgba_layout(100, 100, 400, 3, 40_000),
        Err(FrameError::InvalidPixelStride { pixel_stride: 3 })
    ));

    // Reject row_stride < width * pixel_stride
    assert!(matches!(
        validate_rgba_layout(100, 100, 396, 4, 50_000),
        Err(FrameError::RowStrideTooSmall { .. })
    ));

    // Reject buffer smaller than required bytes
    assert!(matches!(
        validate_rgba_layout(100, 100, 416, 4, 41_000),
        Err(FrameError::BufferTooSmall { .. })
    ));

    // Reject arithmetic overflow / huge dimensions
    assert!(matches!(
        validate_rgba_layout(u32::MAX, u32::MAX, u32::MAX, 4, usize::MAX),
        Err(FrameError::InvalidDimensions { .. })
    ));

    // Valid padded RGBA larger than 1280px must downscale cleanly to <= 1280px longest side
    let w = 1440u32;
    let h = 2560u32;
    let pixel_stride = 4u32;
    let row_stride = w * pixel_stride + 64; // 64 bytes padding per row
    let rgba = make_non_black_rgba(w, h, row_stride, pixel_stride, 17);
    let processed = ingest_rgba_slice(
        1,
        &rgba,
        w,
        h,
        row_stride,
        pixel_stride,
        FrameMetadata::fullscreen(w, h),
    )
    .expect("valid padded RGBA ingest");

    assert!(!processed.is_black_or_secure);
    assert!(!processed.geometry.single_app_cropped);
    assert_eq!(processed.geometry.encoded_height, MAX_LONGEST_EDGE_PX);
    assert_eq!(processed.geometry.encoded_width, 720);

    // Mask sensitive rectangle before JPEG encode -> masked pixels become pure black (0,0,0)
    let sens_rect = UiRect {
        left: 100,
        top: 200,
        right: 700,
        bottom: 400,
    };
    let masked_rgb = processed.apply_masks_to_rgb(&[sens_rect], None);
    let (mx, my) = (200usize, 150usize); // inside scaled rect (50..350, 100..200)
    let idx = (my * processed.geometry.encoded_width as usize + mx) * 3;
    assert_eq!(&masked_rgb[idx..idx + 3], &[0, 0, 0]);

    let jpeg = processed
        .encode_masked_jpeg(&[sens_rect], None, 75)
        .expect("JPEG encode succeeds");
    // Valid JPEG SOI / EOI markers
    assert_eq!(&jpeg[0..2], &[0xFF, 0xD8]);
    assert_eq!(&jpeg[jpeg.len() - 2..], &[0xFF, 0xD9]);

    // Single-app cropped capture detection
    let cropped = ingest_rgba_slice(
        2,
        &rgba,
        w,
        h,
        row_stride,
        pixel_stride,
        FrameMetadata {
            rotation_degrees: 0,
            display_width: 1080,
            display_height: 2400,
            content_left: 0,
            content_top: 120,
            content_width: 1080,
            content_height: 1200,
        },
    )
    .expect("cropped ingest succeeds");
    assert!(cropped.geometry.single_app_cropped);
}

#[test]
fn test_black_screen_flag_secure_pauses_cleanly_without_calling_brain() {
    let brain = ScriptedBrain::new(vec![]);
    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "test-key-123".to_string(),
        brain.clone(),
    )
    .unwrap();
    session.start("Open bank balance".to_string()).unwrap();

    // All-black RGBA (as produced by Android FLAG_SECURE)
    let black = vec![0u8; 320 * 640 * 4];
    let fid = frame::ingest_rgba_for_session(
        session.session_id(),
        &black,
        320,
        640,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 640),
    )
    .unwrap();

    let out = session.step(fid, vec![]).unwrap();
    assert!(matches!(out, StepOutcome::Paused { .. }));
    assert_eq!(session.state(), AgentState::Paused);
    assert_eq!(brain.call_count(), 0, "must never send black/FLAG_SECURE frame to Gemini");

    // Calling step() again while Paused must fail cleanly (no retry loop)
    assert!(matches!(
        session.step(fid, vec![]),
        Err(AgentError::InvalidState { .. })
    ));
}

#[test]
fn test_fast_diff_skip_and_no_loop_when_ui_changes() {
    let brain = ScriptedBrain::new(vec![
        Ok(BrainDecision {
            tool_call: RawToolCall::Wait { duration_ms: 200 },
            model_parts: vec![json!({
                "functionCall": { "name": "wait", "args": { "duration_ms": 200 } }
            })],
            thought_signature: Some("sig-1".to_string()),
        }),
        Ok(BrainDecision {
            tool_call: RawToolCall::Done {
                summary: "UI changed and handled".to_string(),
            },
            model_parts: vec![json!({
                "functionCall": { "name": "done", "args": { "summary": "UI changed and handled" } }
            })],
            thought_signature: Some("sig-2".to_string()),
        }),
    ]);

    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "test-key".to_string(),
        brain.clone(),
    )
    .unwrap();
    session.start("Watch screen".to_string()).unwrap();

    let rgba = make_non_black_rgba(360, 640, 360 * 4, 4, 9);
    let nodes_v1 = vec![make_node(
        1,
        None,
        "com.shop.app",
        "Loading...",
        UiRect { left: 10, top: 10, right: 200, bottom: 80 },
        true,
    )];

    let f1 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        360,
        640,
        360 * 4,
        4,
        FrameMetadata::fullscreen(360, 640),
    )
    .unwrap();

    let StepOutcome::ExecuteAction { action_id, .. } = session.step(f1, nodes_v1.clone()).unwrap() else {
        panic!("expected ExecuteAction");
    };
    session
        .report(
            action_id,
            ActionExecutionResult {
                success: true,
                message: "waited".to_string(),
            },
        )
        .unwrap();
    assert_eq!(brain.call_count(), 1);

    // Same pixels AND same UI tree -> SkipUnchanged without calling brain!
    let f2 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        360,
        640,
        360 * 4,
        4,
        FrameMetadata::fullscreen(360, 640),
    )
    .unwrap();
    let skipped = session.step(f2, nodes_v1).unwrap();
    assert!(matches!(skipped, StepOutcome::SkipUnchanged { .. }));
    assert_eq!(brain.call_count(), 1);

    // Same pixels BUT UI tree changed -> must NOT skip!
    let nodes_v2 = vec![make_node(
        1,
        None,
        "com.shop.app",
        "Loaded Ready",
        UiRect { left: 10, top: 10, right: 200, bottom: 80 },
        true,
    )];
    let done = session.step(f2, nodes_v2).unwrap();
    assert!(matches!(done, StepOutcome::Done { .. }));
    assert_eq!(brain.call_count(), 2);
}

#[test]
fn test_tree_pruning_masking_and_snapshot_binding() {
    let hud = UiRect {
        left: 0,
        top: 0,
        right: 300,
        bottom: 100,
    };
    let raw = vec![
        // Invisible -> dropped
        RawUiNode {
            visible: false,
            ..make_node(1, None, "com.app", "Hidden", UiRect { left: 10, top: 200, right: 100, bottom: 250 }, true)
        },
        // Zero-area -> dropped
        make_node(2, None, "com.app", "Zero", UiRect { left: 10, top: 200, right: 10, bottom: 250 }, true),
        // Redundant empty non-interactive container -> dropped
        make_node(3, None, "com.app", "", UiRect { left: 0, top: 150, right: 500, bottom: 800 }, false),
        // Self app node -> dropped
        make_node(4, None, DEFAULT_SELF_PACKAGE, "Stop", UiRect { left: 10, top: 10, right: 200, bottom: 80 }, true),
        // Regular button -> kept as #1
        make_node(5, None, "com.app", "Settings", UiRect { left: 20, top: 200, right: 300, bottom: 280 }, true),
        // Password input -> kept as #2 with text redacted & rect captured
        RawUiNode {
            editable: true,
            password: true,
            text: "MySuperSecret99!".to_string(),
            content_desc: "Password field".to_string(),
            ..make_node(6, None, "com.app", "MySuperSecret99!", UiRect { left: 20, top: 320, right: 400, bottom: 400 }, true)
        },
    ];

    let snap = UiSnapshot::build(42, raw, DEFAULT_SELF_PACKAGE, Some(hud));
    assert_eq!(snap.snapshot_id, 42);
    assert_eq!(snap.pruned.len(), 2);
    assert_eq!(snap.pruned[0].id, "#1");
    assert_eq!(snap.pruned[0].text, "Settings");
    assert_eq!(snap.pruned[1].id, "#2");
    assert_eq!(snap.pruned[1].text, REDACTED_LABEL);
    assert_eq!(snap.pruned[1].content_desc, REDACTED_LABEL);
    assert_eq!(snap.sensitive_rects.len(), 1);

    let prompt_text = snap.render_for_prompt();
    assert!(prompt_text.contains("snapshot_id=42"));
    assert!(prompt_text.contains("#1"));
    assert!(!prompt_text.contains("MySuperSecret99!"));
    assert!(!prompt_text.contains(DEFAULT_SELF_PACKAGE));
}

#[test]
fn test_safety_en_id_risk_coordinate_bypass_parent_child_self_hud_and_password() {
    let hud_bounds = UiRect {
        left: 0,
        top: 0,
        right: 400,
        bottom: 110,
    };

    // Parent container (clickable, empty text) wrapping child TextView "Bayar Sekarang" (Indonesian payment!)
    let nodes = vec![
        make_node(
            10,
            None,
            "com.wallet.id",
            "",
            UiRect { left: 50, top: 500, right: 450, bottom: 620 },
            true,
        ),
        make_node(
            11,
            Some(10),
            "com.wallet.id",
            "Bayar Sekarang",
            UiRect { left: 100, top: 530, right: 400, bottom: 590 },
            false,
        ),
        // English destructive action inside parent container
        make_node(
            12,
            None,
            "com.android.settings",
            "Factory Reset Device",
            UiRect { left: 50, top: 650, right: 450, bottom: 740 },
            true,
        ),
        // Indonesian delete / uninstall button
        make_node(
            13,
            None,
            "com.android.packageinstaller",
            "Copot Pemasangan",
            UiRect { left: 50, top: 760, right: 450, bottom: 840 },
            true,
        ),
        // OTP / PIN field
        RawUiNode {
            editable: true,
            sensitive: true,
            focused: true,
            ..make_node(
                14,
                None,
                "com.wallet.id",
                "Masukkan Kode OTP",
                UiRect { left: 50, top: 860, right: 450, bottom: 940 },
                true,
            )
        },
    ];

    let brain = ScriptedBrain::new(vec![
        // 1. Model attempts coordinate bypass tapping the parent container corner (60, 510) outside child text bounds!
        Ok(BrainDecision {
            tool_call: RawToolCall::Tap { x: 60, y: 510 },
            model_parts: vec![json!({"functionCall": {"name": "tap", "args": {"x": 60, "y": 510}}})],
            thought_signature: Some("sig-pay".to_string()),
        }),
        // 2. Model tries to tap inside AgentDroid HUD bounds -> MUST BE HARD BLOCKED!
        Ok(BrainDecision {
            tool_call: RawToolCall::Tap { x: 150, y: 50 },
            model_parts: vec![json!({"functionCall": {"name": "tap", "args": {"x": 150, "y": 50}}})],
            thought_signature: None,
        }),
        // 3. Model tries open_app("dev.agentdroid") -> MUST BE HARD BLOCKED!
        Ok(BrainDecision {
            tool_call: RawToolCall::OpenApp {
                package_name: DEFAULT_SELF_PACKAGE.to_string(),
            },
            model_parts: vec![json!({"functionCall": {"name": "open_app", "args": {"package_name": "dev.agentdroid"}}})],
            thought_signature: None,
        }),
        // 4. Model tries Indonesian uninstall ("Copot Pemasangan") via tap -> MUST REQUIRE CONFIRM!
        Ok(BrainDecision {
            tool_call: RawToolCall::Tap { x: 200, y: 800 },
            model_parts: vec![json!({"functionCall": {"name": "tap", "args": {"x": 200, "y": 800}}})],
            thought_signature: None,
        }),
        // 5. Model tries typing into OTP field -> MUST PAUSE FOR MANUAL INPUT!
        Ok(BrainDecision {
            tool_call: RawToolCall::TypeText {
                text: "123456".to_string(),
                node_id: None,
            },
            model_parts: vec![json!({"functionCall": {"name": "type_text", "args": {"text": "123456"}}})],
            thought_signature: None,
        }),
    ]);

    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "test-key".to_string(),
        brain.clone(),
    )
    .unwrap();
    session.set_hud_bounds(Some(hud_bounds));
    session.start("Pay bill".to_string()).unwrap();

    let mut seed = 1u8;
    let mut next_frame = || {
        seed = seed.wrapping_add(13);
        let rgba = make_non_black_rgba(500, 1000, 500 * 4, 4, seed);
        frame::ingest_rgba_for_session(
            session.session_id(),
            &rgba,
            500,
            1000,
            500 * 4,
            4,
            FrameMetadata::fullscreen(500, 1000),
        )
        .unwrap()
    };

    // 1. Coordinate bypass on parent of "Bayar Sekarang" caught -> NeedsConfirmation!
    let f1 = next_frame();
    let out1 = session.step(f1, nodes.clone()).unwrap();
    let StepOutcome::NeedsConfirmation { confirmation } = out1 else {
        panic!("expected NeedsConfirmation for Bayar Sekarang parent container, got {out1:?}");
    };
    assert_eq!(confirmation.risk_category, "payment_or_purchase");
    assert!(matches!(session.state(), AgentState::WaitingConfirm { .. }));
    // Deny it to continue testing
    assert_eq!(
        session.resolve(confirmation.confirm_id, false).unwrap(),
        ResolveOutcome::Denied
    );

    // 2. Tap HUD -> SafetyBlocked!
    let f2 = next_frame();
    assert!(matches!(
        session.step(f2, nodes.clone()),
        Err(AgentError::SafetyBlocked { .. })
    ));

    // 3. open_app(dev.agentdroid) -> SafetyBlocked!
    let f3 = next_frame();
    assert!(matches!(
        session.step(f3, nodes.clone()),
        Err(AgentError::SafetyBlocked { .. })
    ));

    // 4. Indonesian uninstall -> NeedsConfirmation!
    let f4 = next_frame();
    let StepOutcome::NeedsConfirmation { confirmation: c2 } = session.step(f4, nodes.clone()).unwrap() else {
        panic!("expected NeedsConfirmation for Copot Pemasangan");
    };
    assert_eq!(c2.risk_category, "destructive_action");
    session.resolve(c2.confirm_id, false).unwrap();

    // 5. Type into OTP field -> Paused for manual entry!
    let f5 = next_frame();
    let out5 = session.step(f5, nodes).unwrap();
    assert!(matches!(out5, StepOutcome::Paused { .. }));
    assert_eq!(session.state(), AgentState::Paused);
}

#[test]
fn test_confirmation_single_use_replay_and_stale_reverify() {
    let nodes_v1 = vec![make_node(
        1,
        None,
        "com.mail.app",
        "Send Email",
        UiRect { left: 100, top: 200, right: 300, bottom: 280 },
        true,
    )];

    let brain = ScriptedBrain::new(vec![
        Ok(BrainDecision {
            tool_call: RawToolCall::TapNode {
                node_id: "#1".to_string(),
            },
            model_parts: vec![json!({"functionCall": {"name": "tap_node", "args": {"node_id": "#1"}}})],
            thought_signature: Some("sig-send-1".to_string()),
        }),
        Ok(BrainDecision {
            tool_call: RawToolCall::TapNode {
                node_id: "#1".to_string(),
            },
            model_parts: vec![json!({"functionCall": {"name": "tap_node", "args": {"node_id": "#1"}}})],
            thought_signature: Some("sig-send-2".to_string()),
        }),
    ]);

    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "test-key".to_string(),
        brain,
    )
    .unwrap();
    session.start("Send draft".to_string()).unwrap();

    let rgba1 = make_non_black_rgba(400, 800, 400 * 4, 4, 21);
    let f1 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba1,
        400,
        800,
        400 * 4,
        4,
        FrameMetadata::fullscreen(400, 800),
    )
    .unwrap();

    let StepOutcome::NeedsConfirmation { confirmation } = session.step(f1, nodes_v1.clone()).unwrap() else {
        panic!("expected NeedsConfirmation");
    };
    let cid = confirmation.confirm_id.clone();

    // Approve once -> Approved
    let approved = session.resolve(cid.clone(), true).unwrap();
    let ResolveOutcome::Approved { action_id, .. } = approved else {
        panic!("expected Approved");
    };

    // Replay exact same confirm_id -> RejectedStale!
    let replay = session.resolve(cid, true).unwrap();
    assert!(matches!(replay, ResolveOutcome::RejectedStale { .. }));

    // Complete action report
    session
        .report(
            action_id,
            ActionExecutionResult {
                success: true,
                message: "sent".to_string(),
            },
        )
        .unwrap();

    // Second confirmation where the screen changes BEFORE user approves -> RejectedStale!
    let rgba2 = make_non_black_rgba(400, 800, 400 * 4, 4, 77);
    let f2 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba2,
        400,
        800,
        400 * 4,
        4,
        FrameMetadata::fullscreen(400, 800),
    )
    .unwrap();
    let StepOutcome::NeedsConfirmation { confirmation: c2 } = session.step(f2, nodes_v1).unwrap() else {
        panic!("expected second NeedsConfirmation");
    };

    // Screen shifts completely to a different button at the same coordinates!
    let nodes_changed = vec![make_node(
        1,
        None,
        "com.bank.app",
        "Transfer $5000",
        UiRect { left: 100, top: 200, right: 300, bottom: 280 },
        true,
    )];
    session.refresh_snapshot(nodes_changed);

    let stale = session.resolve(c2.confirm_id, true).unwrap();
    assert!(
        matches!(stale, ResolveOutcome::RejectedStale { .. }),
        "changed target must be rejected as stale, got {stale:?}"
    );
}

#[test]
fn test_stop_interrupts_pending_http_prevents_late_result_and_cleans_session() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let request_in_flight = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let in_flight_srv = request_in_flight.clone();

    // Server accepts connection, reads request headers/body, signals in-flight,
    // then holds socket open briefly before attempting a late reply.
    let server_handle = thread::spawn(move || {
        if let Ok((mut stream, _)) = listener.accept() {
            let mut buf = [0u8; 4096];
            let _ = stream.set_read_timeout(Some(Duration::from_millis(300)));
            let _ = stream.read(&mut buf);
            in_flight_srv.store(true, Ordering::SeqCst);
            thread::sleep(Duration::from_millis(600));
            let body = r#"{"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"done","args":{"summary":"late"}}}]}}]}"#;
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            let _ = stream.write_all(resp.as_bytes());
        }
    });

    let brain = Arc::new(
        GeminiHttpBrain::for_local_test_server(format!("http://{addr}")).unwrap(),
    );
    let session = Arc::new(
        SessionCore::with_provider(
            SessionConfig {
                step_timeout_ms: 10_000,
                ..SessionConfig::default()
            },
            "secret-key-to-zeroize".to_string(),
            brain,
        )
        .unwrap(),
    );
    session.start("Run slow step".to_string()).unwrap();

    let rgba = make_non_black_rgba(240, 320, 240 * 4, 4, 5);
    let fid = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        240,
        320,
        240 * 4,
        4,
        FrameMetadata::fullscreen(240, 320),
    )
    .unwrap();

    let s_step = session.clone();
    let step_thread = thread::spawn(move || s_step.step(fid, vec![]));

    // Wait until the HTTP request has genuinely arrived at the server and is blocked waiting for a response.
    let wait_start = Instant::now();
    while !request_in_flight.load(Ordering::SeqCst) && wait_start.elapsed() < Duration::from_secs(3) {
        thread::sleep(Duration::from_millis(10));
    }
    assert!(request_in_flight.load(Ordering::SeqCst), "HTTP request should be in-flight");
    assert_eq!(session.state(), AgentState::Thinking);

    // Call stop() from another thread: must return immediately without blocking on pending HTTP!
    let stop_start = Instant::now();
    let stopped_state = session.stop();
    let stop_elapsed = stop_start.elapsed();
    assert_eq!(stopped_state, AgentState::Stopped);
    assert!(
        stop_elapsed < Duration::from_millis(200),
        "stop() must not block on pending HTTP, took {stop_elapsed:?}"
    );

    let step_result = step_thread.join().unwrap().unwrap();
    assert_eq!(step_result, StepOutcome::Stopped);
    assert_eq!(session.state(), AgentState::Stopped);
    assert!(
        session.debug_is_cleaned(),
        "stop() must clear frame buffer, history, pending confirm, and zeroize secret"
    );
    assert_eq!(session.debug_history_len(), 0);

    let _ = server_handle.join();
}

#[test]
fn test_step_timeout_and_loop_detection() {
    // 1. Network timeout test against hanging local TCP server
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let _server = thread::spawn(move || {
        if let Ok((mut stream, _)) = listener.accept() {
            let mut buf = [0u8; 2048];
            let _ = stream.set_read_timeout(Some(Duration::from_millis(200)));
            let _ = stream.read(&mut buf);
            thread::sleep(Duration::from_secs(2));
        }
    });

    let brain_http = Arc::new(
        GeminiHttpBrain::for_local_test_server(format!("http://{addr}")).unwrap(),
    );
    let session = SessionCore::with_provider(
        SessionConfig {
            step_timeout_ms: 450,
            ..SessionConfig::default()
        },
        "timeout-test-key".to_string(),
        brain_http,
    )
    .unwrap();
    session.start("Test timeout".to_string()).unwrap();

    let rgba = make_non_black_rgba(160, 240, 160 * 4, 4, 3);
    let fid = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        160,
        240,
        160 * 4,
        4,
        FrameMetadata::fullscreen(160, 240),
    )
    .unwrap();

    let t0 = Instant::now();
    let res = session.step(fid, vec![]);
    assert_eq!(res, Err(AgentError::Timeout));
    assert!(t0.elapsed() < Duration::from_secs(2));

    // 2. Loop detection test: 3 consecutive identical actions on identical screen trigger LoopDetected
    let repeated_decision = || {
        Ok(BrainDecision {
            tool_call: RawToolCall::Tap { x: 100, y: 100 },
            model_parts: vec![json!({"functionCall": {"name": "tap", "args": {"x": 100, "y": 100}}})],
            thought_signature: None,
        })
    };
    let loop_brain = ScriptedBrain::new(vec![
        repeated_decision(),
        repeated_decision(),
        repeated_decision(),
    ]);
    let s2 = SessionCore::with_provider(
        SessionConfig::default(),
        "loop-key".to_string(),
        loop_brain,
    )
    .unwrap();
    s2.start("Click button".to_string()).unwrap();

    let nodes = vec![make_node(
        1,
        None,
        "com.app",
        "Next",
        UiRect { left: 50, top: 50, right: 150, bottom: 150 },
        true,
    )];

    for attempt in 0..3 {
        // Slightly vary non-sampled metadata? No, keep same frame hash and clear via action cycle:
        // Wait: fast diff skip happens when frame+tree are identical! To simulate a loop where
        // the model keeps retrying the same action after slight transient change or failed tap:
        // Use a different frame only on alternating steps OR resume? Let's test exact same screen
        // where a tiny non-functional node changes or same frame+action repeats after resume:
        let f = frame::ingest_rgba_for_session(
            s2.session_id(),
            &rgba,
            160,
            240,
            160 * 4,
            4,
            FrameMetadata::fullscreen(160, 240),
        )
        .unwrap();
        // Force past fast-diff skip by simulating a tiny counter/clock change or testing exact repeat
        // Wait: action_key hashes (action_sig + (frame_hash ^ tree_hash)), so let's trigger resume()
        // to reset last_frame_hash while keeping the screen identical!
        if attempt > 0 {
            // Even without resume, if model is re-invoked on same frame/tree after pause/resume:
            // let's check directly with identical frame + identical tree by simulating pause/resume?
            // Actually better: let's test the exact real scenario where a status bar pixel ticks,
            // wait: if frame_hash is identical, fast diff skips! Let's verify LoopDetected when
            // `resume()` re-evaluates identical screen 3 times OR when identical action repeats 3 times!
        }
        let step_res = s2.step(f, nodes.clone());
        match attempt {
            0 | 1 => {
                let StepOutcome::ExecuteAction { action_id, .. } = step_res.unwrap() else {
                    panic!("expected ExecuteAction on attempt {attempt}");
                };
                s2.report(
                    action_id,
                    ActionExecutionResult {
                        success: true,
                        message: "tapped".to_string(),
                    },
                )
                .unwrap();
                // Simulate a black frame pause + resume to reset diff cache while screen remains stuck
                let black = vec![0u8; 160 * 240 * 4];
                let fb = frame::ingest_rgba_for_session(
                    s2.session_id(),
                    &black,
                    160,
                    240,
                    160 * 4,
                    4,
                    FrameMetadata::fullscreen(160, 240),
                )
                .unwrap();
                let _ = s2.step(fb, nodes.clone()).unwrap();
                s2.resume().unwrap();
            }
            2 => {
                assert!(matches!(step_res, Err(AgentError::LoopDetected { .. })));
            }
            _ => unreachable!(),
        }
    }
}

#[test]
fn test_gemini_http_fixture_payload_host_guard_thought_signature_and_single_tool_validation() {
    // 1. Official host guard must reject non-Google hosts and plain http BEFORE any network call
    assert!(GeminiHttpBrain::with_endpoint("https://evil.example.com".to_string()).is_err());
    assert!(
        GeminiHttpBrain::with_endpoint("http://generativelanguage.googleapis.com".to_string())
            .is_err()
    );
    assert!(
        GeminiHttpBrain::with_endpoint("https://generativelanguage.googleapis.com?key=leak".to_string())
            .is_err()
    );
    assert!(GeminiHttpBrain::for_local_test_server("http://10.0.0.5:8080".to_string()).is_err());

    // 2. Verify exact 10 declared tools and that `resolve` is NOT declared
    let decls = tool_declarations();
    assert_eq!(decls.len(), 10);
    let names: Vec<&str> = decls
        .iter()
        .map(|d| d.get("name").and_then(Value::as_str).unwrap())
        .collect();
    assert!(!names.contains(&"resolve"));
    for expected in [
        "tap",
        "tap_node",
        "long_press",
        "swipe",
        "scroll",
        "type_text",
        "global_action",
        "open_app",
        "wait",
        "done",
    ] {
        assert!(names.contains(&expected), "missing tool declaration {expected}");
    }

    // 3. Single-tool strict validation: reject 0 calls, >1 calls, unknown tool, and `resolve`
    let multi_tool = json!({
        "candidates": [{
            "content": {
                "role": "model",
                "parts": [
                    { "functionCall": { "name": "tap", "args": { "x": 10, "y": 20 } } },
                    { "functionCall": { "name": "wait", "args": { "duration_ms": 200 } } }
                ]
            }
        }]
    });
    assert!(matches!(
        parse_gemini_decision(&multi_tool),
        Err(BrainError::InvalidToolResponse(_))
    ));

    let resolve_attempt = json!({
        "candidates": [{
            "content": {
                "role": "model",
                "parts": [
                    { "functionCall": { "name": "resolve", "args": { "confirm_id": "cfm-1", "approved": true } } }
                ]
            }
        }]
    });
    assert!(matches!(
        parse_gemini_decision(&resolve_attempt),
        Err(BrainError::InvalidToolResponse(_))
    ));

    let zero_tools = json!({
        "candidates": [{
            "content": {
                "role": "model",
                "parts": [{ "text": "I will tap the button." }]
            }
        }]
    });
    assert!(matches!(
        parse_gemini_decision(&zero_tools),
        Err(BrainError::InvalidToolResponse(_))
    ));

    // 4. Full 2-turn HTTP wire test against local loopback server verifying:
    //    - Path /v1beta/models/gemini-3.8-flash:generateContent
    //    - Header x-goog-api-key (NEVER in URL query)
    //    - inlineData JPEG + pruned masked UI tree
    //    - thoughtSignature echoed verbatim on turn 2!
    //    - Standalone test_api_key redacts API key from error response
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let captured_raw: Arc<Mutex<Vec<(String, String, Value)>>> = Arc::new(Mutex::new(Vec::new()));
    let cap_clone = captured_raw.clone();

    let server = thread::spawn(move || {
        for turn in 0..3 {
            let (mut stream, _) = listener.accept().unwrap();
            let mut req_buf = Vec::new();
            let mut tmp = [0u8; 4096];
            let mut header_end = None;
            let mut content_len = 0usize;
            loop {
                let n = stream.read(&mut tmp).unwrap();
                if n == 0 {
                    break;
                }
                req_buf.extend_from_slice(&tmp[..n]);
                if header_end.is_none() {
                    if let Some(pos) = req_buf.windows(4).position(|w| w == b"\r\n\r\n") {
                        header_end = Some(pos);
                        let h = String::from_utf8_lossy(&req_buf[..pos]);
                        for line in h.lines() {
                            if let Some((k, v)) = line.split_once(':') {
                                if k.eq_ignore_ascii_case("content-length") {
                                    content_len = v.trim().parse().unwrap_or(0);
                                }
                            }
                        }
                    }
                }
                if let Some(hend) = header_end {
                    if req_buf.len() >= hend + 4 + content_len {
                        break;
                    }
                }
            }

            let hend = header_end.unwrap();
            let header_str = String::from_utf8_lossy(&req_buf[..hend]).to_string();
            let req_line = header_str.lines().next().unwrap().to_string();
            let body_json: Value = serde_json::from_slice(&req_buf[hend + 4..hend + 4 + content_len]).unwrap();
            cap_clone.lock().unwrap().push((req_line, header_str, body_json));

            let (status, resp_body) = match turn {
                0 => (
                    "200 OK",
                    json!({
                        "candidates": [{
                            "content": {
                                "role": "model",
                                "parts": [{
                                    "thoughtSignature": "ENCRYPTED_THOUGHT_SIG_TURN_1==",
                                    "functionCall": {
                                        "name": "tap_node",
                                        "args": { "node_id": "#1" }
                                    }
                                }]
                            }
                        }]
                    })
                    .to_string(),
                ),
                1 => (
                    "200 OK",
                    json!({
                        "candidates": [{
                            "content": {
                                "role": "model",
                                "parts": [{
                                    "thoughtSignature": "ENCRYPTED_THOUGHT_SIG_TURN_2==",
                                    "functionCall": {
                                        "name": "done",
                                        "args": { "summary": "Opened settings" }
                                    }
                                }]
                            }
                        }]
                    })
                    .to_string(),
                ),
                _ => (
                    "401 Unauthorized",
                    json!({
                        "error": {
                            "message": "API key FAKE_TEST_KEY_XYZ is invalid"
                        }
                    })
                    .to_string(),
                ),
            };
            let http = format!(
                "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                resp_body.len(),
                resp_body
            );
            stream.write_all(http.as_bytes()).unwrap();
        }
    });

    let brain = Arc::new(
        GeminiHttpBrain::for_local_test_server(format!("http://{addr}")).unwrap(),
    );
    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "FAKE_TEST_KEY_XYZ".to_string(),
        brain.clone(),
    )
    .unwrap();
    session.start("Open Wi-Fi settings".to_string()).unwrap();

    let rgba1 = make_non_black_rgba(320, 480, 320 * 4, 4, 11);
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
    let nodes1 = vec![
        make_node(1, None, "com.android.settings", "Wi-Fi", UiRect { left: 10, top: 100, right: 300, bottom: 170 }, true),
        RawUiNode {
            password: true,
            ..make_node(2, None, "com.android.settings", "TopSecretWifiPass", UiRect { left: 10, top: 200, right: 300, bottom: 260 }, true)
        },
    ];

    let StepOutcome::ExecuteAction { action_id, action } = session.step(f1, nodes1).unwrap() else {
        panic!("expected ExecuteAction");
    };
    assert!(matches!(action, AgentAction::TapNode { ref node_id, .. } if node_id == "#1"));
    session
        .report(
            action_id,
            ActionExecutionResult {
                success: true,
                message: "Tapped Wi-Fi".to_string(),
            },
        )
        .unwrap();

    // Turn 2 with updated frame
    let rgba2 = make_non_black_rgba(320, 480, 320 * 4, 4, 42);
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
    let nodes2 = vec![make_node(
        1,
        None,
        "com.android.settings",
        "Connected",
        UiRect { left: 10, top: 100, right: 300, bottom: 170 },
        false,
    )];
    let done = session.step(f2, nodes2).unwrap();
    assert!(matches!(done, StepOutcome::Done { .. }));

    // Turn 3: explicit standalone test_api_key redacts API key from error message
    let test_res = brain
        .test_api_key("FAKE_TEST_KEY_XYZ", DEFAULT_GEMINI_MODEL, Duration::from_secs(5))
        .unwrap();
    assert!(!test_res.ok);
    assert_eq!(test_res.http_status, 401);
    assert!(!test_res.message.contains("FAKE_TEST_KEY_XYZ"));
    assert!(test_res.message.contains("[REDACTED_KEY]"));

    server.join().unwrap();

    let captured = captured_raw.lock().unwrap();
    assert_eq!(captured.len(), 3);

    // Inspect Turn 1 wire request
    let (ref req_line1, ref headers1, ref body1) = captured[0];
    assert_eq!(
        req_line1,
        &format!("POST /v1beta/models/{DEFAULT_GEMINI_MODEL}:generateContent HTTP/1.1")
    );
    assert!(!req_line1.contains("key="), "API key must never appear in query URL");
    assert!(headers1.to_lowercase().contains("x-goog-api-key: fake_test_key_xyz"));
    let body1_str = body1.to_string();
    assert!(!body1_str.contains("TopSecretWifiPass"), "password text must be masked before Gemini");
    assert_eq!(
        body1["toolConfig"]["functionCallingConfig"]["mode"],
        json!("ANY")
    );
    assert_eq!(
        body1["contents"][0]["parts"][1]["inlineData"]["mimeType"],
        json!("image/jpeg")
    );

    // Inspect Turn 2 wire request: MUST echo exact thoughtSignature + functionResponse!
    let (_, _, ref body2) = captured[1];
    let contents2 = body2["contents"].as_array().unwrap();
    assert_eq!(contents2.len(), 3, "expected model turn + function response + user turn");
    assert_eq!(contents2[0]["role"], json!("model"));
    assert_eq!(
        contents2[0]["parts"][0]["thoughtSignature"],
        json!("ENCRYPTED_THOUGHT_SIG_TURN_1==")
    );
    assert_eq!(contents2[1]["role"], json!("function"));
    assert_eq!(
        contents2[1]["parts"][0]["functionResponse"]["name"],
        json!("tap_node")
    );
}
