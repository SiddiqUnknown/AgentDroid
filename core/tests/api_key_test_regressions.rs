use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::sync::mpsc;
use std::thread;
use std::time::{Duration, Instant};

use agentdroid_core::brain::gemini_http::{
    build_key_test_payload, classify_key_test_brain_error, key_test_code, GeminiHttpBrain,
    DEFAULT_GEMINI_MODEL,
};
use agentdroid_core::brain::{
    BrainError, BrainProvider, BrainRequest, CancelSignal,
};
use serde_json::{json, Value};

const CANARY_KEY: &str = "CANARY_SECRET_API_KEY_9988";
const CANARY_ERR_MSG: &str = "CANARY_SERVER_ERROR_MESSAGE_7766";
const CANARY_META: &str = "CANARY_DETAIL_METADATA_5544";
const CANARY_MODEL_VER: &str = "CANARY_MODEL_VERSION_3322";
const CANARY_REPLY: &str = "CANARY_REPLY_TEXT_1100";
const CANARY_HEADER: &str = "CANARY_HEADER_VALUE_4455";

fn serve_once(status_line: &str, body: String) -> (String, Arc<AtomicUsize>, thread::JoinHandle<Option<Value>>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let count = Arc::new(AtomicUsize::new(0));
    let count_srv = count.clone();
    let status = status_line.to_string();

    let handle = thread::spawn(move || {
        let Ok((mut stream, _)) = listener.accept() else {
            return None;
        };
        count_srv.fetch_add(1, Ordering::SeqCst);
        let req_json = read_http_json(&mut stream);
        let resp = format!(
            "HTTP/1.1 {status}\r\n\
             Content-Type: application/json\r\n\
             X-Canary: {CANARY_HEADER}\r\n\
             Content-Length: {}\r\n\
             Connection: close\r\n\r\n{body}",
            body.len()
        );
        let _ = stream.write_all(resp.as_bytes());
        let _ = stream.flush();
        req_json
    });

    (format!("http://{addr}"), count, handle)
}

fn read_http_json(stream: &mut TcpStream) -> Option<Value> {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
    let mut buf = Vec::new();
    let mut tmp = [0u8; 4096];
    let mut header_end = None;
    let mut content_len = 0usize;
    loop {
        match stream.read(&mut tmp) {
            Ok(0) => break,
            Ok(n) => {
                buf.extend_from_slice(&tmp[..n]);
                if header_end.is_none() {
                    if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                        header_end = Some(pos);
                        let hdr = String::from_utf8_lossy(&buf[..pos]);
                        for line in hdr.lines().skip(1) {
                            if let Some((k, v)) = line.split_once(':') {
                                if k.trim().eq_ignore_ascii_case("content-length") {
                                    content_len = v.trim().parse().unwrap_or(0);
                                }
                            }
                        }
                    }
                }
                if let Some(pos) = header_end {
                    if buf.len() >= pos + 4 + content_len {
                        break;
                    }
                }
            }
            Err(_) => break,
        }
    }
    let pos = header_end?;
    let body = &buf[pos + 4..(pos + 4 + content_len).min(buf.len())];
    serde_json::from_slice(body).ok()
}

fn assert_no_canaries(res_model: &str, res_msg: &str) {
    for canary in [
        CANARY_KEY,
        CANARY_ERR_MSG,
        CANARY_META,
        CANARY_MODEL_VER,
        CANARY_REPLY,
        CANARY_HEADER,
    ] {
        assert!(!res_msg.contains(canary), "leaked canary {canary} in message={res_msg}");
        assert!(!res_model.contains(canary), "leaked canary {canary} in model={res_model}");
    }
}

#[test]
fn payload_sets_thinking_low_only_for_default_gemini_3_8_flash() {
    let default_payload = build_key_test_payload(DEFAULT_GEMINI_MODEL);
    assert_eq!(default_payload.pointer("/generationConfig/maxOutputTokens"), Some(&json!(256)));
    assert_eq!(
        default_payload.pointer("/generationConfig/thinkingConfig/thinkingLevel"),
        Some(&json!("LOW"))
    );
    assert!(default_payload.pointer("/generationConfig/temperature").is_none());
    assert!(default_payload.pointer("/generationConfig/topP").is_none());
    assert!(default_payload.pointer("/generationConfig/topK").is_none());
    assert!(default_payload.pointer("/generationConfig/candidateCount").is_none());
    assert_eq!(
        default_payload.pointer("/contents/0/parts/0/text"),
        Some(&json!("Reply with OK."))
    );

    let custom_payload = build_key_test_payload("gemini-2.5-flash");
    assert_eq!(custom_payload.pointer("/generationConfig/maxOutputTokens"), Some(&json!(256)));
    assert!(custom_payload.pointer("/generationConfig/thinkingConfig").is_none());
    assert!(custom_payload.pointer("/generationConfig/thinkingConfig/thinkingLevel").is_none());
    assert!(custom_payload.pointer("/generationConfig/temperature").is_none());
}

#[test]
fn default_and_custom_models_send_single_request_with_expected_payload() {
    let ok_body = json!({
        "modelVersion": CANARY_MODEL_VER,
        "candidates": [{
            "finishReason": "STOP",
            "content": { "role": "model", "parts": [{ "text": CANARY_REPLY }] }
        }]
    })
    .to_string();

    // Default model
    let (url, count, handle) = serve_once("200 OK", ok_body.clone());
    let brain = GeminiHttpBrain::for_local_test_server(url).unwrap();
    let res = brain
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_secs(5))
        .unwrap();
    let req = handle.join().unwrap().unwrap();
    assert_eq!(count.load(Ordering::SeqCst), 1);
    assert!(res.ok);
    assert_eq!(res.http_status, 200);
    assert_eq!(res.model, DEFAULT_GEMINI_MODEL);
    assert_eq!(res.message, key_test_code::OK);
    assert_no_canaries(&res.model, &res.message);
    assert_eq!(req.pointer("/generationConfig/maxOutputTokens"), Some(&json!(256)));
    assert_eq!(
        req.pointer("/generationConfig/thinkingConfig/thinkingLevel"),
        Some(&json!("LOW"))
    );

    // Custom model
    let (url2, count2, handle2) = serve_once("200 OK", ok_body);
    let brain2 = GeminiHttpBrain::for_local_test_server(url2).unwrap();
    let res2 = brain2
        .test_api_key(CANARY_KEY, "gemini-2.5-pro", Duration::from_secs(5))
        .unwrap();
    let req2 = handle2.join().unwrap().unwrap();
    assert_eq!(count2.load(Ordering::SeqCst), 1);
    assert!(res2.ok);
    assert_eq!(res2.http_status, 200);
    assert_eq!(res2.model, "gemini-2.5-pro");
    assert_eq!(res2.message, key_test_code::OK);
    assert_no_canaries(&res2.model, &res2.message);
    assert_eq!(req2.pointer("/generationConfig/maxOutputTokens"), Some(&json!(256)));
    assert!(req2.pointer("/generationConfig/thinkingConfig").is_none());
}

#[test]
fn classifies_2xx_outcomes_strictly_without_leaking_text() {
    let cases = vec![
        (
            "STOP with thought + final non-thought text",
            json!({
                "modelVersion": CANARY_MODEL_VER,
                "candidates": [{
                    "finishReason": "STOP",
                    "content": { "parts": [
                        { "thought": true, "text": CANARY_REPLY },
                        { "text": "OK" }
                    ]}
                }]
            })
            .to_string(),
            true,
            key_test_code::OK,
        ),
        (
            "STOP thought-only must fail",
            json!({
                "modelVersion": CANARY_MODEL_VER,
                "candidates": [{
                    "finishReason": "STOP",
                    "content": { "parts": [
                        { "thought": true, "text": CANARY_REPLY }
                    ]}
                }]
            })
            .to_string(),
            false,
            key_test_code::HTTP_200_THOUGHT_ONLY,
        ),
        (
            "MAX_TOKENS with empty parts",
            json!({
                "modelVersion": CANARY_MODEL_VER,
                "candidates": [{
                    "finishReason": "MAX_TOKENS",
                    "content": { "parts": [] }
                }]
            })
            .to_string(),
            false,
            key_test_code::HTTP_200_MAX_TOKENS,
        ),
        (
            "MAX_TOKENS with partial non-thought text must still fail",
            json!({
                "modelVersion": CANARY_MODEL_VER,
                "candidates": [{
                    "finishReason": "MAX_TOKENS",
                    "content": { "parts": [{ "text": CANARY_REPLY }] }
                }]
            })
            .to_string(),
            false,
            key_test_code::HTTP_200_MAX_TOKENS,
        ),
        (
            "MAX_TOKENS with thought-only text",
            json!({
                "modelVersion": CANARY_MODEL_VER,
                "candidates": [{
                    "finishReason": "MAX_TOKENS",
                    "content": { "parts": [{ "thought": true, "text": CANARY_REPLY }] }
                }]
            })
            .to_string(),
            false,
            key_test_code::HTTP_200_MAX_TOKENS,
        ),
        (
            "empty candidates",
            json!({ "candidates": [] }).to_string(),
            false,
            key_test_code::HTTP_200_NO_CANDIDATE,
        ),
        (
            "STOP with empty/whitespace parts",
            json!({
                "candidates": [{
                    "finishReason": "STOP",
                    "content": { "parts": [{ "text": "   \n " }] }
                }]
            })
            .to_string(),
            false,
            key_test_code::HTTP_200_NO_FINAL_TEXT,
        ),
        (
            "promptFeedback blocked without candidates",
            json!({
                "promptFeedback": { "blockReason": "SAFETY" },
                "candidates": []
            })
            .to_string(),
            false,
            key_test_code::HTTP_200_BLOCKED,
        ),
        (
            "candidate SAFETY blocked",
            json!({
                "candidates": [{
                    "finishReason": "SAFETY",
                    "content": { "parts": [{ "text": CANARY_REPLY }] }
                }]
            })
            .to_string(),
            false,
            key_test_code::HTTP_200_BLOCKED,
        ),
        (
            "candidate PROHIBITED_CONTENT blocked",
            json!({
                "candidates": [{
                    "finishReason": "PROHIBITED_CONTENT",
                    "content": { "parts": [] }
                }]
            })
            .to_string(),
            false,
            key_test_code::HTTP_200_BLOCKED,
        ),
        (
            "non-STOP OTHER finishReason",
            json!({
                "candidates": [{
                    "finishReason": "OTHER",
                    "content": { "parts": [{ "text": CANARY_REPLY }] }
                }]
            })
            .to_string(),
            false,
            key_test_code::HTTP_200_NON_STOP,
        ),
        (
            "missing finishReason",
            json!({
                "candidates": [{
                    "content": { "parts": [{ "text": CANARY_REPLY }] }
                }]
            })
            .to_string(),
            false,
            key_test_code::HTTP_200_NON_STOP,
        ),
        (
            "malformed non-JSON 200 body",
            format!("not-json {CANARY_ERR_MSG} {CANARY_KEY}"),
            false,
            key_test_code::HTTP_200_INVALID_RESPONSE,
        ),
    ];

    for (label, body, expected_ok, expected_code) in cases {
        let (url, count, handle) = serve_once("200 OK", body);
        let brain = GeminiHttpBrain::for_local_test_server(url).unwrap();
        let res = brain
            .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_secs(5))
            .unwrap();
        handle.join().unwrap();
        assert_eq!(count.load(Ordering::SeqCst), 1, "{label}");
        assert_eq!(res.ok, expected_ok, "{label}");
        assert_eq!(res.http_status, 200, "{label}");
        assert_eq!(res.model, DEFAULT_GEMINI_MODEL, "{label}");
        assert_eq!(res.message, expected_code, "{label}");
        assert_no_canaries(&res.model, &res.message);
    }
}

#[test]
fn classifies_non_2xx_allowlisted_errors_and_redacts_server_messages() {
    let err_with_reason = |reason: &str| {
        json!({
            "error": {
                "message": format!("{CANARY_ERR_MSG} key={CANARY_KEY}"),
                "details": [{
                    "reason": reason,
                    "metadata": { "secret": CANARY_META }
                }]
            }
        })
        .to_string()
    };
    let err_plain = json!({
        "error": {
            "message": format!("{CANARY_ERR_MSG} key={CANARY_KEY}")
        }
    })
    .to_string();

    let cases = vec![
        ("400 Bad Request", 400, err_with_reason("API_KEY_INVALID"), key_test_code::HTTP_400_API_KEY_INVALID),
        ("400 Bad Request", 400, err_with_reason("API_KEY_EXPIRED"), key_test_code::HTTP_400_API_KEY_INVALID),
        ("400 Bad Request", 400, err_plain.clone(), key_test_code::HTTP_400_INVALID_ARGUMENT),
        ("400 Bad Request", 400, err_with_reason("SOME_OTHER_REASON"), key_test_code::HTTP_400_INVALID_ARGUMENT),
        ("401 Unauthorized", 401, err_plain.clone(), key_test_code::HTTP_401_UNAUTHENTICATED),
        ("403 Forbidden", 403, err_with_reason("API_KEY_SERVICE_BLOCKED"), key_test_code::HTTP_403_PERMISSION_DENIED),
        ("404 Not Found", 404, err_plain.clone(), key_test_code::HTTP_404_NOT_FOUND),
        ("429 Too Many Requests", 429, err_plain.clone(), key_test_code::HTTP_429_RESOURCE_EXHAUSTED),
        ("503 Service Unavailable", 503, err_plain.clone(), key_test_code::HTTP_503_UNAVAILABLE),
        ("500 Internal Server Error", 500, err_plain.clone(), key_test_code::HTTP_5XX_SERVER_ERROR),
        ("418 I'm a teapot", 418, err_plain, key_test_code::HTTP_ERROR),
    ];

    for (status_line, status_code, body, expected_code) in cases {
        let (url, count, handle) = serve_once(status_line, body);
        let brain = GeminiHttpBrain::for_local_test_server(url).unwrap();
        let res = brain
            .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_secs(5))
            .unwrap();
        handle.join().unwrap();
        assert_eq!(count.load(Ordering::SeqCst), 1, "{status_line}");
        assert!(!res.ok, "{status_line}");
        assert_eq!(res.http_status, status_code, "{status_line}");
        assert_eq!(res.model, DEFAULT_GEMINI_MODEL, "{status_line}");
        assert_eq!(res.message, expected_code, "{status_line}");
        assert_no_canaries(&res.model, &res.message);
    }
}

#[test]
fn handles_local_validation_timeout_tcp_refused_and_tls_failures() {
    let unused_listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let unused_port = unused_listener.local_addr().unwrap().port();
    drop(unused_listener);

    // Empty key -> LOCAL_KEY_MISSING, zero network calls
    let brain = GeminiHttpBrain::for_local_test_server(format!("http://127.0.0.1:{unused_port}")).unwrap();
    let empty_key = brain
        .test_api_key("   ", DEFAULT_GEMINI_MODEL, Duration::from_secs(2))
        .unwrap();
    assert!(!empty_key.ok);
    assert_eq!(empty_key.http_status, 0);
    assert_eq!(empty_key.model, "");
    assert_eq!(empty_key.message, key_test_code::LOCAL_KEY_MISSING);

    // Invalid model -> INVALID_MODEL_ID, raw input not echoed
    let bad_model_input = format!("bad/model?key={CANARY_KEY}");
    let bad_model = brain
        .test_api_key(CANARY_KEY, &bad_model_input, Duration::from_secs(2))
        .unwrap();
    assert!(!bad_model.ok);
    assert_eq!(bad_model.http_status, 0);
    assert_eq!(bad_model.model, "");
    assert_eq!(bad_model.message, key_test_code::INVALID_MODEL_ID);
    assert_no_canaries(&bad_model.model, &bad_model.message);

    // Timeout on slow loopback server (exact 1 attempt, no retry)
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let slow_addr = listener.local_addr().unwrap();
    let attempts = Arc::new(AtomicUsize::new(0));
    let attempts_srv = attempts.clone();
    let slow_handle = thread::spawn(move || {
        if let Ok((_stream, _)) = listener.accept() {
            attempts_srv.fetch_add(1, Ordering::SeqCst);
            thread::sleep(Duration::from_millis(800));
        }
    });
    let slow_brain = GeminiHttpBrain::for_local_test_server(format!("http://{slow_addr}")).unwrap();
    let timeout_res = slow_brain
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_millis(250))
        .unwrap();
    slow_handle.join().unwrap();
    assert_eq!(attempts.load(Ordering::SeqCst), 1);
    assert!(!timeout_res.ok);
    assert_eq!(timeout_res.http_status, 0);
    let parts: Vec<&str> = timeout_res.message.split(':').collect();
    assert_eq!(parts.len(), 3, "expected TIMEOUT:FIRST_BYTE:<ms>, got {}", timeout_res.message);
    assert_eq!(parts[0], "TIMEOUT");
    assert_eq!(parts[1], "FIRST_BYTE");
    let elapsed_ms: u64 = parts[2].parse().expect("elapsed_ms must be numeric");
    assert!(elapsed_ms >= 150, "unexpectedly small elapsed_ms={elapsed_ms}");
    assert_no_canaries(&timeout_res.model, &timeout_res.message);

    // Refused TCP port -> TCP_CONNECT_ERROR (Windows loopback RST can take ~2s)
    let tcp_res = brain
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_secs(5))
        .unwrap();
    assert!(!tcp_res.ok);
    assert_eq!(tcp_res.http_status, 0);
    assert_eq!(tcp_res.message, key_test_code::TCP_CONNECT_ERROR);

    // TLS handshake failure against plain-HTTP loopback server -> TLS_ERROR
    let tls_listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let tls_addr = tls_listener.local_addr().unwrap();
    let tls_srv = thread::spawn(move || {
        if let Ok((mut s, _)) = tls_listener.accept() {
            let mut tmp = [0u8; 256];
            let _ = s.read(&mut tmp);
            let _ = s.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
        }
    });
    let tls_brain = GeminiHttpBrain::for_local_test_server(format!("https://{tls_addr}")).unwrap();
    let tls_res = tls_brain
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_secs(3))
        .unwrap();
    tls_srv.join().unwrap();
    assert!(!tls_res.ok);
    assert_eq!(tls_res.http_status, 0);
    assert_eq!(tls_res.message, key_test_code::TLS_ERROR);

    // Pure classifier checks (avoid real DNS lookup in offline tests)
    assert_eq!(
        classify_key_test_brain_error(&BrainError::Network("DNS resolution failed: host".into())),
        key_test_code::DNS_ERROR
    );
    assert_eq!(
        classify_key_test_brain_error(&BrainError::Network("no addresses resolved for host".into())),
        key_test_code::DNS_ERROR
    );
    assert_eq!(
        classify_key_test_brain_error(&BrainError::Network("TCP connect failed: refused".into())),
        key_test_code::TCP_CONNECT_ERROR
    );
    assert_eq!(
        classify_key_test_brain_error(&BrainError::Network("TLS transport error: bad cert".into())),
        key_test_code::TLS_ERROR
    );
    assert_eq!(
        classify_key_test_brain_error(&BrainError::Network("TLS handshake error: eof".into())),
        key_test_code::TLS_ERROR
    );
    assert_eq!(
        classify_key_test_brain_error(&BrainError::Timeout),
        key_test_code::TIMEOUT
    );
    assert_eq!(
        classify_key_test_brain_error(&BrainError::Network("read failed: reset".into())),
        key_test_code::NETWORK_ERROR
    );
}

fn serve_raw_wire(
    scheme: &str,
    chunks: Vec<(u64, Vec<u8>)>,
    hold_open: bool,
) -> (String, Arc<AtomicUsize>, mpsc::Sender<()>, thread::JoinHandle<()>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let post_count = Arc::new(AtomicUsize::new(0));
    let count_srv = post_count.clone();
    let (release_tx, release_rx) = mpsc::channel();
    let is_http = scheme == "http";
    let handle = thread::spawn(move || {
        let Ok((mut s, _)) = listener.accept() else {
            return;
        };
        if is_http {
            let _ = read_http_json(&mut s);
            count_srv.fetch_add(1, Ordering::SeqCst);
        }
        for (delay_ms, bytes) in chunks {
            if delay_ms > 0 {
                thread::sleep(Duration::from_millis(delay_ms));
            }
            if !bytes.is_empty() {
                if s.write_all(&bytes).is_err() {
                    break;
                }
                let _ = s.flush();
            }
        }
        if hold_open {
            let _ = release_rx.recv_timeout(Duration::from_secs(3));
        }
    });
    (format!("{scheme}://{addr}"), post_count, release_tx, handle)
}

fn parse_timeout_msg(msg: &str) -> (&str, u64, Option<u16>) {
    let parts: Vec<&str> = msg.split(':').collect();
    assert!(parts.len() == 3 || parts.len() == 4, "bad timeout format: {msg}");
    assert_eq!(parts[0], "TIMEOUT", "bad timeout prefix: {msg}");
    let elapsed_ms: u64 = parts[2].parse().expect("elapsed_ms must be numeric");
    let http_status = if parts.len() == 4 {
        let raw = parts[3].strip_prefix("HTTP_").expect("expected HTTP_<status>");
        let code: u16 = raw.parse().expect("status must be numeric");
        assert!((100..=599).contains(&code));
        Some(code)
    } else {
        None
    };
    (parts[1], elapsed_ms, http_status)
}

#[test]
fn chunked_keep_alive_responses_return_immediately_without_waiting_for_eof() {
    // 1) probe.rs repro: complete chunked 403 held open -> HTTP_403_PERMISSION_DENIED (NOT TIMEOUT).
    let chunked_403 = b"HTTP/1.1 403 Forbidden\r\nTransfer-Encoding: chunked\r\nConnection: keep-alive\r\n\r\n2\r\n{}\r\n0\r\n\r\n".to_vec();
    let (url, count, release, srv) = serve_raw_wire("http", vec![(0, chunked_403)], true);
    let brain = GeminiHttpBrain::for_local_test_server(url).unwrap();
    let start = Instant::now();
    let res = brain
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_millis(800))
        .unwrap();
    let took = start.elapsed();
    let _ = release.send(());
    srv.join().unwrap();
    assert_eq!(count.load(Ordering::SeqCst), 1);
    assert!(!res.ok);
    assert_eq!(res.http_status, 403);
    assert_eq!(res.message, key_test_code::HTTP_403_PERMISSION_DENIED);
    assert!(took < Duration::from_millis(400), "waited too long on open chunked socket: {took:?}");

    // 2) Complete chunked 200 STOP held open -> OK immediately.
    let ok_json = json!({
        "modelVersion": CANARY_MODEL_VER,
        "candidates": [{
            "finishReason": "STOP",
            "content": { "parts": [{ "text": "OK" }] }
        }]
    })
    .to_string();
    let chunked_200 = format!(
        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: keep-alive\r\n\r\n{:x}\r\n{}\r\n0\r\n\r\n",
        ok_json.len(),
        ok_json
    )
    .into_bytes();
    let (url2, count2, release2, srv2) = serve_raw_wire("http", vec![(0, chunked_200)], true);
    let brain2 = GeminiHttpBrain::for_local_test_server(url2).unwrap();
    let start2 = Instant::now();
    let res2 = brain2
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_millis(800))
        .unwrap();
    let took2 = start2.elapsed();
    let _ = release2.send(());
    srv2.join().unwrap();
    assert_eq!(count2.load(Ordering::SeqCst), 1);
    assert!(res2.ok);
    assert_eq!(res2.http_status, 200);
    assert_eq!(res2.message, key_test_code::OK);
    assert_no_canaries(&res2.model, &res2.message);
    assert!(took2 < Duration::from_millis(400), "waited too long on open chunked 200: {took2:?}");

    // 3) Complete Content-Length 403 held open -> HTTP_403_PERMISSION_DENIED immediately.
    let cl_403 = b"HTTP/1.1 403 Forbidden\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\n{}".to_vec();
    let (url3, count3, release3, srv3) = serve_raw_wire("http", vec![(0, cl_403)], true);
    let brain3 = GeminiHttpBrain::for_local_test_server(url3).unwrap();
    let start3 = Instant::now();
    let res3 = brain3
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_millis(800))
        .unwrap();
    let _ = release3.send(());
    srv3.join().unwrap();
    assert_eq!(count3.load(Ordering::SeqCst), 1);
    assert_eq!(res3.http_status, 403);
    assert_eq!(res3.message, key_test_code::HTTP_403_PERMISSION_DENIED);
    assert!(start3.elapsed() < Duration::from_millis(400));
}

#[test]
fn fragmented_chunked_with_embedded_terminator_extension_trailers_and_100_continue_succeeds() {
    let payload_with_marker = json!({
        "modelVersion": CANARY_MODEL_VER,
        "candidates": [{
            "finishReason": "STOP",
            "content": { "parts": [{ "text": "0\r\n\r\nOK\r\n" }] }
        }]
    })
    .to_string();
    let bytes = payload_with_marker.as_bytes();
    let mid = bytes.len() / 2;
    let first_part = &bytes[..mid];
    let second_part = &bytes[mid..];
    let marker_pos = payload_with_marker.find("0\r\n\r\n").unwrap_or(mid);
    let _ = marker_pos;

    let chunks = vec![
        (0, b"HTTP/1.1 100 Continue\r\n\r\n".to_vec()),
        (5, b"HTTP/1.1 200 OK\r\nTransfer-Encod".to_vec()),
        (5, b"ing: chunked\r\nConnection: keep-alive\r\n\r\n".to_vec()),
        (5, format!("{:x};ext=\"val\";foo=1\r\n", first_part.len()).into_bytes()),
        (5, first_part.to_vec()),
        (5, b"\r\n".to_vec()),
        (5, format!("{:X};bar=2\r", second_part.len()).into_bytes()),
        (5, b"\n".to_vec()),
        (5, second_part.to_vec()),
        (5, b"\r\n0;fin=1\r\nX-Digest: abc".to_vec()),
        (5, b"\r\nX-Note: ok\r\n\r\n".to_vec()),
    ];

    let (url, count, release, srv) = serve_raw_wire("http", chunks, true);
    let brain = GeminiHttpBrain::for_local_test_server(url).unwrap();
    let start = Instant::now();
    let res = brain
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_millis(1200))
        .unwrap();
    let took = start.elapsed();
    let _ = release.send(());
    srv.join().unwrap();
    assert_eq!(count.load(Ordering::SeqCst), 1);
    assert!(res.ok);
    assert_eq!(res.http_status, 200);
    assert_eq!(res.message, key_test_code::OK);
    assert_no_canaries(&res.model, &res.message);
    assert!(took < Duration::from_millis(700), "fragmented chunked took {took:?}");
}

#[test]
fn ambiguous_overflow_and_truncated_http_responses_fail_closed() {
    let bad_wires: &[(&str, &[u8])] = &[
        ("TE+CL", b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 2\r\n\r\n2\r\n{}\r\n0\r\n\r\n"),
        ("conflicting CL", b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 5\r\n\r\n{}"),
        ("chunked not last", b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked, gzip\r\n\r\n2\r\n{}\r\n0\r\n\r\n"),
        ("hex overflow", b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nfffffffffffffffff\r\n"),
        ("truncated chunked EOF", b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\r\n"),
        ("truncated CL EOF", b"HTTP/1.1 200 OK\r\nContent-Length: 20\r\n\r\nabcd"),
    ];
    for (label, wire) in bad_wires {
        let (url, count, _release, srv) = serve_raw_wire("http", vec![(0, wire.to_vec())], false);
        let brain = GeminiHttpBrain::for_local_test_server(url).unwrap();
        let res = brain
            .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_secs(2))
            .unwrap();
        srv.join().unwrap();
        assert_eq!(count.load(Ordering::SeqCst), 1, "{label}");
        assert!(!res.ok, "{label}");
        assert_eq!(res.http_status, 0, "{label}");
        assert_eq!(res.message, key_test_code::NETWORK_ERROR, "{label}");
        assert_no_canaries(&res.model, &res.message);
    }
}

#[test]
fn timeout_reports_exact_stage_elapsed_ms_and_validated_http_status() {
    // 1) TLS_HANDSHAKE stall
    let (tls_url, _c1, rel1, srv1) = serve_raw_wire("https", vec![], true);
    let tls_brain = GeminiHttpBrain::for_local_test_server(tls_url).unwrap();
    let tls_res = tls_brain
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_millis(280))
        .unwrap();
    let _ = rel1.send(());
    srv1.join().unwrap();
    assert!(!tls_res.ok);
    assert_eq!(tls_res.http_status, 0);
    let (stage1, ms1, st1) = parse_timeout_msg(&tls_res.message);
    assert_eq!(stage1, "TLS_HANDSHAKE");
    assert!(ms1 >= 200);
    assert_eq!(st1, None);
    assert_no_canaries(&tls_res.model, &tls_res.message);

    // 2) FIRST_BYTE stall
    let (fb_url, c2, rel2, srv2) = serve_raw_wire("http", vec![], true);
    let fb_brain = GeminiHttpBrain::for_local_test_server(fb_url).unwrap();
    let fb_res = fb_brain
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_millis(280))
        .unwrap();
    let _ = rel2.send(());
    srv2.join().unwrap();
    assert_eq!(c2.load(Ordering::SeqCst), 1);
    assert_eq!(fb_res.http_status, 0);
    let (stage2, ms2, st2) = parse_timeout_msg(&fb_res.message);
    assert_eq!(stage2, "FIRST_BYTE");
    assert!(ms2 >= 200);
    assert_eq!(st2, None);

    // 3) RESPONSE_HEADERS stall
    let partial_hdr = b"HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\n".to_vec();
    let (hdr_url, c3, rel3, srv3) = serve_raw_wire("http", vec![(0, partial_hdr)], true);
    let hdr_brain = GeminiHttpBrain::for_local_test_server(hdr_url).unwrap();
    let hdr_res = hdr_brain
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_millis(280))
        .unwrap();
    let _ = rel3.send(());
    srv3.join().unwrap();
    assert_eq!(c3.load(Ordering::SeqCst), 1);
    assert_eq!(hdr_res.http_status, 0);
    let (stage3, ms3, st3) = parse_timeout_msg(&hdr_res.message);
    assert_eq!(stage3, "RESPONSE_HEADERS");
    assert!(ms3 >= 200);
    assert_eq!(st3, None);

    // 4) RESPONSE_BODY stall (incomplete Content-Length with HTTP 403)
    let partial_cl = b"HTTP/1.1 403 Forbidden\r\nContent-Length: 10\r\n\r\n{".to_vec();
    let (body_url, c4, rel4, srv4) = serve_raw_wire("http", vec![(0, partial_cl)], true);
    let body_brain = GeminiHttpBrain::for_local_test_server(body_url).unwrap();
    let body_res = body_brain
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_millis(280))
        .unwrap();
    let _ = rel4.send(());
    srv4.join().unwrap();
    assert_eq!(c4.load(Ordering::SeqCst), 1);
    assert_eq!(body_res.http_status, 403);
    let (stage4, ms4, st4) = parse_timeout_msg(&body_res.message);
    assert_eq!(stage4, "RESPONSE_BODY");
    assert!(ms4 >= 200);
    assert_eq!(st4, Some(403));

    // 5) CHUNK_TERMINATOR stall (missing final CRLF after zero chunk with HTTP 403)
    let partial_chunk = b"HTTP/1.1 403 Forbidden\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\r\n0\r\n".to_vec();
    let (ch_url, c5, rel5, srv5) = serve_raw_wire("http", vec![(0, partial_chunk)], true);
    let ch_brain = GeminiHttpBrain::for_local_test_server(ch_url).unwrap();
    let ch_res = ch_brain
        .test_api_key(CANARY_KEY, DEFAULT_GEMINI_MODEL, Duration::from_millis(280))
        .unwrap();
    let _ = rel5.send(());
    srv5.join().unwrap();
    assert_eq!(c5.load(Ordering::SeqCst), 1);
    assert_eq!(ch_res.http_status, 403);
    let (stage5, ms5, st5) = parse_timeout_msg(&ch_res.message);
    assert_eq!(stage5, "CHUNK_TERMINATOR");
    assert!(ms5 >= 200);
    assert_eq!(st5, Some(403));
}

#[test]
fn cancel_aborts_open_chunked_socket_promptly_with_single_post() {
    let partial = b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\r\n".to_vec();
    let (url, count, release, srv) = serve_raw_wire("http", vec![(0, partial)], true);
    let brain = GeminiHttpBrain::for_local_test_server(url).unwrap();
    let cancel = Arc::new(CancelSignal::new());
    let epoch = cancel.current_epoch();
    let cancel_trigger = cancel.clone();
    thread::spawn(move || {
        thread::sleep(Duration::from_millis(120));
        cancel_trigger.cancel_and_interrupt();
    });

    let req = BrainRequest {
        model: DEFAULT_GEMINI_MODEL.to_string(),
        api_key: CANARY_KEY.to_string(),
        command: "ping".to_string(),
        step_index: 1,
        max_steps: 5,
        snapshot_id: 1,
        active_package: "com.example.app".to_string(),
        display_width: 100,
        display_height: 100,
        encoded_width: 100,
        encoded_height: 100,
        rotation_degrees: 0,
        pruned_tree_text: String::new(),
        jpeg_bytes: vec![0xFF, 0xD8, 0xFF, 0xD9],
        history: Vec::new(),
        timeout: Duration::from_secs(5),
    };

    let start = Instant::now();
    let err = brain.decide(&req, &cancel, epoch).unwrap_err();
    let took = start.elapsed();
    let _ = release.send(());
    srv.join().unwrap();
    assert_eq!(err, BrainError::Cancelled);
    assert_eq!(count.load(Ordering::SeqCst), 1);
    assert!(took < Duration::from_secs(1), "cancel took too long: {took:?}");
}
