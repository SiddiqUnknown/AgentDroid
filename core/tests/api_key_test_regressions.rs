use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use agentdroid_core::brain::gemini_http::{
    build_key_test_payload, classify_key_test_brain_error, key_test_code, GeminiHttpBrain,
    DEFAULT_GEMINI_MODEL,
};
use agentdroid_core::brain::BrainError;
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
    assert_eq!(timeout_res.message, key_test_code::TIMEOUT);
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
