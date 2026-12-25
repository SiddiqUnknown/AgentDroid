use std::io::{Read, Write};
use std::net::TcpListener;
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use agentdroid_core::brain::gemini_http::{GeminiHttpBrain, DEFAULT_GEMINI_MODEL};
use agentdroid_core::brain::{
    AgentAction, BrainAttemptMetrics, BrainDecision, BrainError, BrainProvider, BrainRequest,
    CancelSignal,
};
use agentdroid_core::frame::{self, FrameMetadata};
use agentdroid_core::session::{
    ActionExecutionResult, AgentError, SessionConfig, SessionCore, StepOutcome,
};
use agentdroid_core::tree::{RawUiNode, UiRect, UiWindowKind};
use serde_json::{json, Value};

fn make_non_black_rgba(width: u32, height: u32, seed: u8) -> Vec<u8> {
    let row_stride = width * 4;
    let mut buf = vec![0u8; (height as usize) * (row_stride as usize)];
    for y in 0..height as usize {
        for x in 0..width as usize {
            let off = y * (row_stride as usize) + x * 4;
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
        class_name: if clickable {
            "android.widget.Button".to_string()
        } else {
            "android.widget.TextView".to_string()
        },
        view_id: format!("{pkg}:id/node_{index}"),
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

fn read_http_request_json(stream: &mut std::net::TcpStream) -> Value {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let mut buf = Vec::new();
    let mut tmp = [0u8; 4096];
    let header_end = loop {
        let n = stream.read(&mut tmp).unwrap();
        assert!(n > 0, "unexpected EOF reading HTTP request");
        buf.extend_from_slice(&tmp[..n]);
        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break pos;
        }
    };
    let headers = String::from_utf8_lossy(&buf[..header_end]);
    let content_len: usize = headers
        .lines()
        .find_map(|line| {
            let (k, v) = line.split_once(':')?;
            if k.eq_ignore_ascii_case("content-length") {
                v.trim().parse().ok()
            } else {
                None
            }
        })
        .unwrap_or(0);
    let body_start = header_end + 4;
    while buf.len() < body_start + content_len {
        let n = stream.read(&mut tmp).unwrap();
        assert!(n > 0, "unexpected EOF reading HTTP request body");
        buf.extend_from_slice(&tmp[..n]);
    }
    serde_json::from_slice(&buf[body_start..body_start + content_len]).unwrap()
}

fn write_http_response(stream: &mut std::net::TcpStream, status_line: &str, body: &str) {
    let resp = format!(
        "HTTP/1.1 {status_line}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(resp.as_bytes()).unwrap();
    let _ = stream.flush();
}

fn assert_valid_gemini_contents(body: &Value, expected_len: usize, expected_command: &str) {
    let contents = body["contents"].as_array().expect("contents must be array");
    assert_eq!(contents.len(), expected_len);
    for (i, turn) in contents.iter().enumerate() {
        let expected_role = if i % 2 == 0 { "user" } else { "model" };
        let actual_role = turn["role"].as_str().expect("role must be string");
        assert_eq!(
            actual_role, expected_role,
            "contents[{i}] must alternate user/model (got {actual_role})"
        );
        assert_ne!(actual_role, "function", "role 'function' violates Gemini v1beta schema");
    }
    let first_text = contents[0]["parts"][0]["text"].as_str().unwrap();
    assert!(first_text.contains(expected_command));
    let last_parts = contents.last().unwrap()["parts"].as_array().unwrap();
    assert!(
        last_parts
            .iter()
            .any(|p| p.get("text").and_then(Value::as_str).is_some_and(|t| t.contains(expected_command))),
        "latest user turn must preserve full user command"
    );
    assert!(
        last_parts
            .iter()
            .any(|p| p.pointer("/inlineData/mimeType") == Some(&json!("image/jpeg"))),
        "latest user turn must carry masked JPEG inlineData"
    );
}

#[test]
fn settings_multistep_open_app_to_about_phone_done_preserves_gemini_v1beta_schema() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let captured = Arc::new(Mutex::new(Vec::<Value>::new()));
    let cap_srv = captured.clone();

    let server = thread::spawn(move || {
        let responses = [
            json!({
                "candidates": [{
                    "finishReason": "STOP",
                    "content": {
                        "role": "model",
                        "parts": [{
                            "thoughtSignature": "SIG_TURN_1==",
                            "functionCall": {
                                "id": "call-open-1",
                                "name": "open_app",
                                "args": { "package_name": "com.android.settings" }
                            }
                        }]
                    }
                }]
            }),
            json!({
                "candidates": [{
                    "finishReason": "STOP",
                    "content": {
                        "role": "model",
                        "parts": [{
                            "thoughtSignature": "SIG_TURN_2==",
                            "functionCall": {
                                "id": "call-about-2",
                                "name": "tap_node",
                                "args": { "node_id": "#2" }
                            }
                        }]
                    }
                }]
            }),
            json!({
                "candidates": [{
                    "finishReason": "STOP",
                    "content": {
                        "role": "model",
                        "parts": [{
                            "thoughtSignature": "SIG_TURN_3==",
                            "functionCall": {
                                "id": "call-done-3",
                                "name": "done",
                                "args": { "summary": "Versi Android ditemukan pada halaman info." }
                            }
                        }]
                    }
                }]
            }),
        ];

        for resp in responses {
            let (mut stream, _) = listener.accept().unwrap();
            let req = read_http_request_json(&mut stream);
            cap_srv.lock().unwrap().push(req);
            write_http_response(&mut stream, "200 OK", &resp.to_string());
        }
    });

    let brain = Arc::new(GeminiHttpBrain::for_local_test_server(format!("http://{addr}")).unwrap());
    let cmd = "Buka Setelan lalu cek versi Android";
    let session = SessionCore::with_provider(
        SessionConfig {
            model: DEFAULT_GEMINI_MODEL.to_string(),
            max_steps: 10,
            ..SessionConfig::default()
        },
        "FAKE_LOOPBACK_KEY".to_string(),
        brain,
    )
    .unwrap();
    session.start(cmd.to_string()).unwrap();

    // Turn 1: Launcher -> MUST emit OpenApp (never Done).
    let f1 = frame::ingest_rgba_for_session(
        session.session_id(),
        &make_non_black_rgba(320, 480, 10),
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    let launcher_nodes = vec![make_node(
        1,
        None,
        "com.transsion.hilauncher",
        "Setelan",
        UiRect { left: 10, top: 80, right: 140, bottom: 160 },
        true,
    )];
    let StepOutcome::ExecuteAction { action_id: act1, action: a1, .. } =
        session.step(f1, launcher_nodes).unwrap()
    else {
        panic!("expected OpenApp action on turn 1");
    };
    assert!(matches!(a1, AgentAction::OpenApp { ref package_name } if package_name == "com.android.settings"));
    session
        .report(
            act1,
            ActionExecutionResult {
                success: true,
                message: "Opened app".to_string(),
            },
        )
        .unwrap();

    // Turn 2: Settings page -> tap_node("#2" Tentang ponsel).
    let f2 = frame::ingest_rgba_for_session(
        session.session_id(),
        &make_non_black_rgba(320, 480, 42),
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    let settings_nodes = vec![
        make_node(1, None, "com.android.settings", "Wi-Fi", UiRect { left: 10, top: 60, right: 300, bottom: 120 }, true),
        make_node(2, None, "com.android.settings", "Tentang ponsel", UiRect { left: 10, top: 140, right: 300, bottom: 200 }, true),
    ];
    let StepOutcome::ExecuteAction { action_id: act2, action: a2, .. } =
        session.step(f2, settings_nodes).unwrap()
    else {
        panic!("expected TapNode action on turn 2");
    };
    assert!(matches!(a2, AgentAction::TapNode { ref node_id, .. } if node_id == "#2"));
    session
        .report(
            act2,
            ActionExecutionResult {
                success: true,
                message: "Tapped info item".to_string(),
            },
        )
        .unwrap();

    // Turn 3: About phone page -> Done.
    let f3 = frame::ingest_rgba_for_session(
        session.session_id(),
        &make_non_black_rgba(320, 480, 88),
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    let about_nodes = vec![make_node(
        1,
        None,
        "com.android.settings",
        "Info versi sistem",
        UiRect { left: 10, top: 100, right: 300, bottom: 160 },
        false,
    )];
    let done = session.step(f3, about_nodes).unwrap();
    assert!(matches!(done, StepOutcome::Done { .. }));

    server.join().unwrap();

    let diag = session.diagnostics_snapshot();
    assert_eq!(diag.session_id, session.session_id());
    assert_eq!(diag.step_attempts, 3);
    assert_eq!(diag.posts_sent, 3);
    assert_eq!(diag.http_replies_received, 3);
    assert_eq!(diag.last_http_status, 200);
    assert_eq!(diag.last_error_code, "");

    let reqs = captured.lock().unwrap();
    assert_eq!(reqs.len(), 3);
    assert_valid_gemini_contents(&reqs[0], 1, cmd);
    assert_valid_gemini_contents(&reqs[1], 3, cmd);
    assert_eq!(reqs[1].pointer("/contents/1/parts/0/thoughtSignature"), Some(&json!("SIG_TURN_1==")));
    assert_eq!(reqs[1].pointer("/contents/1/parts/0/functionCall/id"), Some(&json!("call-open-1")));
    assert_eq!(reqs[1].pointer("/contents/2/parts/0/functionResponse/id"), Some(&json!("call-open-1")));
    assert_eq!(reqs[1].pointer("/contents/2/parts/0/functionResponse/name"), Some(&json!("open_app")));

    assert_valid_gemini_contents(&reqs[2], 5, cmd);
    assert_eq!(reqs[2].pointer("/contents/1/parts/0/thoughtSignature"), Some(&json!("SIG_TURN_1==")));
    assert_eq!(reqs[2].pointer("/contents/2/parts/0/functionResponse/id"), Some(&json!("call-open-1")));
    assert_eq!(reqs[2].pointer("/contents/3/parts/0/thoughtSignature"), Some(&json!("SIG_TURN_2==")));
    assert_eq!(reqs[2].pointer("/contents/4/parts/0/functionResponse/id"), Some(&json!("call-about-2")));
    assert_eq!(reqs[2].pointer("/contents/4/parts/0/functionResponse/name"), Some(&json!("tap_node")));
}

fn run_turn2_error_case(
    status_line: &str,
    turn2_body: &str,
    expected_code: &str,
    expected_http: u16,
    expect_api_error: bool,
) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let turn2_body_owned = turn2_body.to_string();
    let status_owned = status_line.to_string();
    let request_count = Arc::new(Mutex::new(0usize));
    let count_srv = request_count.clone();

    let server = thread::spawn(move || {
        for idx in 0..2 {
            let (mut stream, _) = listener.accept().unwrap();
            let _ = read_http_request_json(&mut stream);
            *count_srv.lock().unwrap() += 1;
            if idx == 0 {
                let body = json!({
                    "candidates": [{
                        "finishReason": "STOP",
                        "content": {
                            "role": "model",
                            "parts": [{
                                "functionCall": {
                                    "id": "call-open-1",
                                    "name": "open_app",
                                    "args": { "package_name": "com.android.settings" }
                                }
                            }]
                        }
                    }]
                });
                write_http_response(&mut stream, "200 OK", &body.to_string());
            } else {
                write_http_response(&mut stream, &status_owned, &turn2_body_owned);
            }
        }
    });

    let brain = Arc::new(GeminiHttpBrain::for_local_test_server(format!("http://{addr}")).unwrap());
    let session = SessionCore::with_provider(
        SessionConfig {
            max_steps: 10,
            ..SessionConfig::default()
        },
        "AIzaCANARY_KEY_999".to_string(),
        brain,
    )
    .unwrap();
    session.start("Buka Setelan lalu cek versi Android CANARY_PROMPT".to_string()).unwrap();

    let f1 = frame::ingest_rgba_for_session(
        session.session_id(),
        &make_non_black_rgba(320, 480, 12),
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    let StepOutcome::ExecuteAction { action_id, .. } = session
        .step(f1, vec![make_node(1, None, "com.launcher", "Setelan", UiRect { left: 10, top: 80, right: 140, bottom: 160 }, true)])
        .unwrap()
    else {
        panic!("expected OpenApp");
    };
    session
        .report(action_id, ActionExecutionResult { success: true, message: "ok".to_string() })
        .unwrap();

    let f2 = frame::ingest_rgba_for_session(
        session.session_id(),
        &make_non_black_rgba(320, 480, 77),
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    let err = session
        .step(f2, vec![make_node(1, None, "com.android.settings", "Info", UiRect { left: 10, top: 80, right: 200, bottom: 140 }, false)])
        .unwrap_err();
    if expect_api_error {
        assert!(matches!(err, AgentError::ApiError { status, .. } if status == expected_http));
    } else {
        assert!(matches!(err, AgentError::InvalidToolResponse { .. }));
    }

    server.join().unwrap();
    assert_eq!(*request_count.lock().unwrap(), 2, "must not blind-retry turn 2");

    let snap = session.diagnostics_snapshot();
    assert_eq!(snap.step_attempts, 2);
    assert_eq!(snap.posts_sent, 2);
    assert_eq!(snap.http_replies_received, 2);
    assert_eq!(snap.last_http_status, expected_http);
    assert_eq!(snap.last_error_code, expected_code);

    let serialized = format!("{snap:?}");
    for canary in [
        "AIzaCANARY_KEY_999",
        "CANARY_PROMPT",
        "CANARY_SERVER_BODY",
        "http://127.0.0.1",
        "com.android.settings",
    ] {
        assert!(!serialized.contains(canary), "diagnostics leaked canary: {canary}");
    }
}

#[test]
fn turn2_http_and_parse_errors_record_exact_allowlisted_codes_and_no_canaries() {
    run_turn2_error_case(
        "429 Too Many Requests",
        r#"{"error":{"message":"CANARY_SERVER_BODY AIzaCANARY_KEY_999 http://127.0.0.1 com.android.settings"}}"#,
        "HTTP_429_RESOURCE_EXHAUSTED",
        429,
        true,
    );
    run_turn2_error_case(
        "403 Forbidden",
        r#"{"error":{"message":"CANARY_SERVER_BODY AIzaCANARY_KEY_999"}}"#,
        "HTTP_403_PERMISSION_DENIED",
        403,
        true,
    );
    run_turn2_error_case(
        "400 Bad Request",
        r#"{"error":{"details":[{"reason":"API_KEY_INVALID"}],"message":"CANARY_SERVER_BODY"}}"#,
        "HTTP_400_API_KEY_INVALID",
        400,
        true,
    );
    run_turn2_error_case(
        "400 Bad Request",
        r#"{"error":{"message":"CANARY_SERVER_BODY bad contents"}}"#,
        "HTTP_400_INVALID_ARGUMENT",
        400,
        true,
    );
    run_turn2_error_case(
        "200 OK",
        r#"{not valid json CANARY_SERVER_BODY"#,
        "TOOL_PARSE_ERR",
        200,
        false,
    );
}

#[test]
fn turn2_timeout_records_stage_elapsed_status_without_blind_retry() {
    // Case A: FIRST_BYTE timeout (no HTTP status received yet).
    let listener_a = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr_a = listener_a.local_addr().unwrap();
    let srv_a = thread::spawn(move || {
        let (mut s1, _) = listener_a.accept().unwrap();
        let _ = read_http_request_json(&mut s1);
        let ok_body = json!({
            "candidates": [{
                "finishReason": "STOP",
                "content": { "role": "model", "parts": [{ "functionCall": { "name": "open_app", "args": { "package_name": "com.android.settings" } } }] }
            }]
        });
        write_http_response(&mut s1, "200 OK", &ok_body.to_string());

        let (mut s2, _) = listener_a.accept().unwrap();
        let _ = read_http_request_json(&mut s2);
        thread::sleep(Duration::from_millis(650));
    });

    let brain_a = Arc::new(GeminiHttpBrain::for_local_test_server(format!("http://{addr_a}")).unwrap());
    let sess_a = SessionCore::with_provider(
        SessionConfig {
            step_timeout_ms: 350,
            max_steps: 10,
            ..SessionConfig::default()
        },
        "FAKE_TIMEOUT_KEY".to_string(),
        brain_a,
    )
    .unwrap();
    sess_a.start("Buka Setelan lalu cek versi Android".to_string()).unwrap();

    let f1 = frame::ingest_rgba_for_session(
        sess_a.session_id(), &make_non_black_rgba(320, 480, 15), 320, 480, 320 * 4, 4, FrameMetadata::fullscreen(320, 480),
    ).unwrap();
    let StepOutcome::ExecuteAction { action_id, .. } = sess_a
        .step(f1, vec![make_node(1, None, "com.launcher", "Setelan", UiRect { left: 10, top: 80, right: 140, bottom: 160 }, true)])
        .unwrap()
    else { panic!("expected open_app"); };
    sess_a.report(action_id, ActionExecutionResult { success: true, message: "ok".to_string() }).unwrap();

    let f2 = frame::ingest_rgba_for_session(
        sess_a.session_id(), &make_non_black_rgba(320, 480, 99), 320, 480, 320 * 4, 4, FrameMetadata::fullscreen(320, 480),
    ).unwrap();
    assert!(matches!(
        sess_a.step(f2, vec![make_node(1, None, "com.android.settings", "Info", UiRect { left: 10, top: 80, right: 200, bottom: 140 }, false)]),
        Err(AgentError::Timeout)
    ));
    let snap_a = sess_a.diagnostics_snapshot();
    assert_eq!(snap_a.step_attempts, 2);
    assert_eq!(snap_a.posts_sent, 2);
    assert_eq!(snap_a.http_replies_received, 0 + 1);
    assert_eq!(snap_a.last_http_status, 0);
    assert_eq!(snap_a.last_error_code, "TIMEOUT");
    assert_eq!(snap_a.last_timeout_stage, "FIRST_BYTE");
    assert!(snap_a.last_elapsed_ms > 0);
    srv_a.join().unwrap();

    // Case B: CHUNK_TERMINATOR timeout after HTTP 403 reply.
    let listener_b = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr_b = listener_b.local_addr().unwrap();
    let srv_b = thread::spawn(move || {
        let (mut s1, _) = listener_b.accept().unwrap();
        let _ = read_http_request_json(&mut s1);
        let ok_body = json!({
            "candidates": [{
                "finishReason": "STOP",
                "content": { "role": "model", "parts": [{ "functionCall": { "name": "open_app", "args": { "package_name": "com.android.settings" } } }] }
            }]
        });
        write_http_response(&mut s1, "200 OK", &ok_body.to_string());

        let (mut s2, _) = listener_b.accept().unwrap();
        let _ = read_http_request_json(&mut s2);
        let partial = "HTTP/1.1 403 Forbidden\r\nTransfer-Encoding: chunked\r\nContent-Type: application/json\r\n\r\n2\r\n{}\r\n";
        s2.write_all(partial.as_bytes()).unwrap();
        let _ = s2.flush();
        thread::sleep(Duration::from_millis(650));
    });

    let brain_b = Arc::new(GeminiHttpBrain::for_local_test_server(format!("http://{addr_b}")).unwrap());
    let sess_b = SessionCore::with_provider(
        SessionConfig {
            step_timeout_ms: 350,
            max_steps: 10,
            ..SessionConfig::default()
        },
        "FAKE_TIMEOUT_KEY".to_string(),
        brain_b,
    )
    .unwrap();
    sess_b.start("Buka Setelan lalu cek versi Android".to_string()).unwrap();

    let f3 = frame::ingest_rgba_for_session(
        sess_b.session_id(), &make_non_black_rgba(320, 480, 21), 320, 480, 320 * 4, 4, FrameMetadata::fullscreen(320, 480),
    ).unwrap();
    let StepOutcome::ExecuteAction { action_id: act_b, .. } = sess_b
        .step(f3, vec![make_node(1, None, "com.launcher", "Setelan", UiRect { left: 10, top: 80, right: 140, bottom: 160 }, true)])
        .unwrap()
    else { panic!("expected open_app"); };
    sess_b.report(act_b, ActionExecutionResult { success: true, message: "ok".to_string() }).unwrap();

    let f4 = frame::ingest_rgba_for_session(
        sess_b.session_id(), &make_non_black_rgba(320, 480, 111), 320, 480, 320 * 4, 4, FrameMetadata::fullscreen(320, 480),
    ).unwrap();
    assert!(matches!(
        sess_b.step(f4, vec![make_node(1, None, "com.android.settings", "Info", UiRect { left: 10, top: 80, right: 200, bottom: 140 }, false)]),
        Err(AgentError::Timeout)
    ));
    let snap_b = sess_b.diagnostics_snapshot();
    assert_eq!(snap_b.step_attempts, 2);
    assert_eq!(snap_b.posts_sent, 2);
    assert_eq!(snap_b.http_replies_received, 2);
    assert_eq!(snap_b.last_http_status, 403);
    assert_eq!(snap_b.last_error_code, "TIMEOUT");
    assert_eq!(snap_b.last_timeout_stage, "CHUNK_TERMINATOR");
    assert!(snap_b.last_elapsed_ms > 0);
    srv_b.join().unwrap();
}

struct SwitchingBrain {
    first: Arc<GeminiHttpBrain>,
    second: Arc<GeminiHttpBrain>,
    calls: Mutex<usize>,
}

impl BrainProvider for SwitchingBrain {
    fn decide(
        &self,
        req: &BrainRequest,
        cancel: &CancelSignal,
        expected_epoch: u64,
    ) -> Result<BrainDecision, BrainError> {
        self.decide_with_metrics(req, cancel, expected_epoch).0
    }

    fn decide_with_metrics(
        &self,
        req: &BrainRequest,
        cancel: &CancelSignal,
        expected_epoch: u64,
    ) -> (Result<BrainDecision, BrainError>, BrainAttemptMetrics) {
        let mut c = self.calls.lock().unwrap();
        let idx = *c;
        *c += 1;
        drop(c);
        if idx == 0 {
            self.first.decide_with_metrics(req, cancel, expected_epoch)
        } else {
            self.second.decide_with_metrics(req, cancel, expected_epoch)
        }
    }
}

#[test]
fn early_tls_handshake_failure_clears_socket_and_tcp_refused_does_not_increment_tx() {
    // 1) Plain TCP server replies with non-TLS bytes to an https:// loopback client -> TLS_ERROR + socket cleared.
    let tls_listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let tls_addr = tls_listener.local_addr().unwrap();
    let tls_srv = thread::spawn(move || {
        let (mut s, _) = tls_listener.accept().unwrap();
        let _ = s.write_all(b"HTTP/1.1 400 Bad Request\r\n\r\n");
        let _ = s.flush();
    });

    let tls_brain = GeminiHttpBrain::for_local_test_server(format!("https://{tls_addr}")).unwrap();
    let cancel = CancelSignal::new();
    let req = BrainRequest {
        model: DEFAULT_GEMINI_MODEL.to_string(),
        api_key: "FAKE_TLS_KEY".to_string(),
        command: "Test".to_string(),
        step_index: 1,
        max_steps: 5,
        snapshot_id: 1,
        active_package: "com.android.settings".to_string(),
        display_width: 320,
        display_height: 480,
        encoded_width: 320,
        encoded_height: 480,
        rotation_degrees: 0,
        pruned_tree_text: "#1 Text".to_string(),
        jpeg_bytes: vec![0xFF, 0xD8, 0xFF, 0xD9],
        history: Vec::new(),
        timeout: Duration::from_secs(3),
    };
    let (res, metrics) = tls_brain.decide_with_metrics(&req, &cancel, cancel.current_epoch());
    assert!(matches!(res, Err(BrainError::Network(_))));
    assert_eq!(metrics.safe_error_code, Some("TLS_ERROR"));
    assert!(!metrics.post_sent);
    assert!(!metrics.http_reply_received);
    assert!(!cancel.has_active_socket(), "RAII guard must clear active socket on early TLS failure");
    tls_srv.join().unwrap();

    // 2) Turn 1 succeeds, Turn 2 targets closed TCP port -> TCP_CONNECT_ERROR, st=2, tx=1, rx=1.
    let ok_listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let ok_addr = ok_listener.local_addr().unwrap();
    let ok_srv = thread::spawn(move || {
        let (mut s, _) = ok_listener.accept().unwrap();
        let _ = read_http_request_json(&mut s);
        let body = json!({
            "candidates": [{
                "finishReason": "STOP",
                "content": { "role": "model", "parts": [{ "functionCall": { "name": "open_app", "args": { "package_name": "com.android.settings" } } }] }
            }]
        });
        write_http_response(&mut s, "200 OK", &body.to_string());
    });

    let closed_listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let closed_addr = closed_listener.local_addr().unwrap();
    drop(closed_listener);

    let switching = Arc::new(SwitchingBrain {
        first: Arc::new(GeminiHttpBrain::for_local_test_server(format!("http://{ok_addr}")).unwrap()),
        second: Arc::new(GeminiHttpBrain::for_local_test_server(format!("http://{closed_addr}")).unwrap()),
        calls: Mutex::new(0),
    });
    let session = SessionCore::with_provider(
        SessionConfig {
            step_timeout_ms: 5_000,
            max_steps: 10,
            ..SessionConfig::default()
        },
        "FAKE_SWITCH_KEY".to_string(),
        switching,
    )
    .unwrap();
    session.start("Buka Setelan lalu cek versi Android".to_string()).unwrap();

    let f1 = frame::ingest_rgba_for_session(
        session.session_id(), &make_non_black_rgba(320, 480, 31), 320, 480, 320 * 4, 4, FrameMetadata::fullscreen(320, 480),
    ).unwrap();
    let StepOutcome::ExecuteAction { action_id, .. } = session
        .step(f1, vec![make_node(1, None, "com.launcher", "Setelan", UiRect { left: 10, top: 80, right: 140, bottom: 160 }, true)])
        .unwrap()
    else { panic!("expected open_app"); };
    session.report(action_id, ActionExecutionResult { success: true, message: "ok".to_string() }).unwrap();

    let f2 = frame::ingest_rgba_for_session(
        session.session_id(), &make_non_black_rgba(320, 480, 61), 320, 480, 320 * 4, 4, FrameMetadata::fullscreen(320, 480),
    ).unwrap();
    let turn2_res = session.step(
        f2,
        vec![make_node(1, None, "com.android.settings", "Info", UiRect { left: 10, top: 80, right: 200, bottom: 140 }, false)],
    );
    assert!(
        matches!(turn2_res, Err(AgentError::NetworkError { .. })),
        "expected NetworkError on refused TCP port, got {turn2_res:?}"
    );
    ok_srv.join().unwrap();

    let snap = session.diagnostics_snapshot();
    assert_eq!(snap.step_attempts, 2);
    assert_eq!(snap.posts_sent, 1, "POST #2 must NOT be counted when TCP connect failed");
    assert_eq!(snap.http_replies_received, 1);
    assert_eq!(snap.last_error_code, "TCP_CONNECT_ERROR");
}

#[test]
fn generate_content_payload_sets_low_thinking_only_for_default_model() {
    use agentdroid_core::brain::gemini_http::build_generate_content_payload;
    let base_req = |model: &str| BrainRequest {
        model: model.to_string(),
        api_key: "TEST_KEY".to_string(),
        command: "Cari cuaca Jakarta".to_string(),
        step_index: 1,
        max_steps: 20,
        snapshot_id: 1,
        active_package: "com.android.launcher".to_string(),
        display_width: 1080,
        display_height: 2400,
        encoded_width: 576,
        encoded_height: 1280,
        rotation_degrees: 0,
        pruned_tree_text: "#1 Button text=\"Cari\"".to_string(),
        jpeg_bytes: vec![0xFF, 0xD8, 0xFF, 0xD9],
        history: Vec::new(),
        timeout: Duration::from_secs(10),
    };

    let default_payload = build_generate_content_payload(&base_req(DEFAULT_GEMINI_MODEL));
    assert_eq!(
        default_payload.pointer("/generationConfig/thinkingConfig/thinkingLevel"),
        Some(&json!("LOW")),
        "default gemini-3.8-flash payload must request LOW thinking"
    );

    let custom_payload = build_generate_content_payload(&base_req("gemini-2.5-flash"));
    assert!(
        custom_payload.pointer("/generationConfig/thinkingConfig").is_none(),
        "custom model payload must omit thinkingConfig"
    );
}

#[test]
fn parse_type_text_submit_flag_strict() {
    use agentdroid_core::brain::gemini_http::parse_strict_tool_call;
    use agentdroid_core::brain::RawToolCall;

    let args_default = json!({ "text": "halo" }).as_object().unwrap().clone();
    assert_eq!(
        parse_strict_tool_call("type_text", &args_default).unwrap(),
        RawToolCall::TypeText {
            text: "halo".to_string(),
            node_id: None,
            submit: false,
        }
    );

    let args_true = json!({ "text": "jakarta", "node_id": "#3", "submit": true })
        .as_object()
        .unwrap()
        .clone();
    assert_eq!(
        parse_strict_tool_call("type_text", &args_true).unwrap(),
        RawToolCall::TypeText {
            text: "jakarta".to_string(),
            node_id: Some("#3".to_string()),
            submit: true,
        }
    );

    let args_bad = json!({ "text": "jakarta", "submit": "yes" })
        .as_object()
        .unwrap()
        .clone();
    assert!(matches!(
        parse_strict_tool_call("type_text", &args_bad),
        Err(BrainError::InvalidToolResponse(_))
    ));
}

#[test]
fn failed_action_report_flushes_immediately_without_skip_unchanged_stall() {
    struct SeqBrain {
        calls: Mutex<u32>,
    }
    impl BrainProvider for SeqBrain {
        fn decide(
            &self,
            _req: &BrainRequest,
            _cancel: &CancelSignal,
            _epoch: u64,
        ) -> Result<BrainDecision, BrainError> {
            let mut c = self.calls.lock().unwrap();
            *c += 1;
            if *c == 1 {
                Ok(BrainDecision {
                    tool_call: agentdroid_core::brain::RawToolCall::OpenApp {
                        package_name: "com.wrong.pkg".to_string(),
                    },
                    call_id: Some("call-1".to_string()),
                    model_parts: vec![json!({
                        "functionCall": { "id": "call-1", "name": "open_app", "args": { "package_name": "com.wrong.pkg" } }
                    })],
                    thought_signature: None,
                })
            } else {
                Ok(BrainDecision {
                    tool_call: agentdroid_core::brain::RawToolCall::Done {
                        summary: "recovered".to_string(),
                    },
                    call_id: Some("call-2".to_string()),
                    model_parts: vec![json!({
                        "functionCall": { "id": "call-2", "name": "done", "args": { "summary": "recovered" } }
                    })],
                    thought_signature: None,
                })
            }
        }
    }

    let brain = Arc::new(SeqBrain { calls: Mutex::new(0) });
    let session = SessionCore::with_provider(
        SessionConfig::default(),
        "FAKE_FLUSH_KEY".to_string(),
        brain.clone(),
    )
    .unwrap();
    session.start("Buka aplikasi".to_string()).unwrap();

    let rgba = make_non_black_rgba(320, 480, 42);
    let nodes = vec![make_node(
        1,
        None,
        "com.launcher",
        "Home",
        UiRect { left: 10, top: 80, right: 140, bottom: 160 },
        true,
    )];
    let f1 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();

    let StepOutcome::ExecuteAction { action_id, .. } = session.step(f1, nodes.clone()).unwrap() else {
        panic!("expected ExecuteAction");
    };
    session
        .report(
            action_id,
            ActionExecutionResult {
                success: false,
                message: "package not found".to_string(),
            },
        )
        .unwrap();

    // Identical pixels and UI tree MUST flush immediately (zero SkipUnchanged stalls).
    let f2 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    let outcome2 = session.step(f2, nodes).unwrap();
    assert!(
        matches!(outcome2, StepOutcome::Done { .. }),
        "expected immediate flush to Done after failed report, got {outcome2:?}"
    );
    assert_eq!(*brain.calls.lock().unwrap(), 2);
}

#[test]
fn live_prepare_frame_masks_sensitive_and_blocks_dark_screen() {
    let session = SessionCore::new(SessionConfig::default(), "FAKE_LIVE_KEY".to_string()).unwrap();
    session.start("Gemini Live session".to_string()).unwrap();

    // 1. Dark/blank frame -> protected_reason set, zero JPEG bytes, zero tree text.
    let black = vec![0u8; 320 * 480 * 4];
    let f_dark = frame::ingest_rgba_for_session(
        session.session_id(),
        &black,
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    let dark_snap = session
        .prepare_live_frame(f_dark, vec![], agentdroid_core::tree::UiTreeMeta::default())
        .unwrap();
    assert!(dark_snap.protected_reason.is_some());
    assert!(dark_snap.jpeg_bytes.is_empty());
    assert!(dark_snap.pruned_tree_text.is_empty());

    // 2. Visible frame with safe button -> encodes JPEG; repeated identical frame -> unchanged=true.
    let rgba = make_non_black_rgba(320, 480, 64);
    let nodes = vec![make_node(
        1,
        None,
        "com.android.settings",
        "Wi-Fi",
        UiRect { left: 20, top: 100, right: 300, bottom: 180 },
        true,
    )];
    let meta = agentdroid_core::tree::infer_verified_meta_for_test_nodes(&nodes, "dev.agentdroid");
    let f1 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    let snap1 = session.prepare_live_frame(f1, nodes.clone(), meta.clone()).unwrap();
    assert!(snap1.protected_reason.is_none());
    assert!(!snap1.unchanged);
    assert!(!snap1.jpeg_bytes.is_empty());
    assert!(snap1.pruned_tree_text.contains("Wi-Fi"));

    let f2 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    let snap2 = session.prepare_live_frame(f2, nodes, meta).unwrap();
    assert!(snap2.protected_reason.is_none());
    assert!(snap2.unchanged);
    assert!(snap2.jpeg_bytes.is_empty());
}

#[test]
fn live_evaluate_tool_call_enforces_confirmation_and_safety_blocks() {
    let session = SessionCore::new(SessionConfig::default(), "FAKE_LIVE_KEY".to_string()).unwrap();
    session.start("Gemini Live session".to_string()).unwrap();

    let rgba = make_non_black_rgba(320, 480, 77);
    let nodes = vec![
        make_node(
            1,
            None,
            "com.example.shop",
            "Bayar Sekarang",
            UiRect { left: 20, top: 120, right: 300, bottom: 200 },
            true,
        ),
        make_node(
            2,
            None,
            "com.example.shop",
            "Lihat Detail",
            UiRect { left: 20, top: 240, right: 300, bottom: 320 },
            true,
        ),
    ];
    let meta = agentdroid_core::tree::infer_verified_meta_for_test_nodes(&nodes, "dev.agentdroid");
    let f1 = frame::ingest_rgba_for_session(
        session.session_id(),
        &rgba,
        320,
        480,
        320 * 4,
        4,
        FrameMetadata::fullscreen(320, 480),
    )
    .unwrap();
    let snap = session.prepare_live_frame(f1, nodes, meta).unwrap();
    assert!(snap.protected_reason.is_none());

    // Self-package open_app must be blocked fail-closed.
    let blocked = session.evaluate_live_tool_call(
        "c-block".to_string(),
        "open_app".to_string(),
        json!({ "package_name": "dev.agentdroid" }).to_string(),
    );
    assert!(matches!(blocked, Err(AgentError::SafetyBlocked { .. })));

    // Risky payment button ("Bayar Sekarang") MUST require explicit user confirmation.
    let pay_out = session
        .evaluate_live_tool_call(
            "c-pay".to_string(),
            "tap_node".to_string(),
            json!({ "node_id": "#1" }).to_string(),
        )
        .unwrap();
    let StepOutcome::NeedsConfirmation { confirmation } = pay_out else {
        panic!("expected NeedsConfirmation for Bayar Sekarang, got {pay_out:?}");
    };
    assert!(matches!(
        session.resolve(confirmation.confirm_id, false).unwrap(),
        agentdroid_core::ResolveOutcome::Denied
    ));

    // Safe button ("Lihat Detail") is allowed -> ExecuteAction, and report returns to Listening.
    let safe_out = session
        .evaluate_live_tool_call(
            "c-safe".to_string(),
            "tap_node".to_string(),
            json!({ "node_id": "#2" }).to_string(),
        )
        .unwrap();
    let StepOutcome::ExecuteAction { action_id, .. } = safe_out else {
        panic!("expected ExecuteAction for Lihat Detail, got {safe_out:?}");
    };
    session
        .report(
            action_id,
            ActionExecutionResult {
                success: true,
                message: "ok".to_string(),
            },
        )
        .unwrap();
    assert_eq!(session.state(), agentdroid_core::AgentState::Listening);
}
