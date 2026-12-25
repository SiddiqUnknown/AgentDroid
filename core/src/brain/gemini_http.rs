use std::io::{self, Read, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::{mpsc, Arc, OnceLock};
use std::thread;
use std::time::{Duration, Instant};

use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use base64::Engine;
use rustls::pki_types::ServerName;
use rustls::{ClientConfig, ClientConnection, RootCertStore, StreamOwned};
use serde_json::{json, Value};
use zeroize::Zeroizing;

use crate::brain::{
    ApiTestResult, BrainDecision, BrainError, BrainProvider, BrainRequest, CancelSignal,
    GlobalNavAction, RawToolCall, ScrollDirection,
};

pub const DEFAULT_GEMINI_MODEL: &str = "gemini-3.8-flash";
pub const OFFICIAL_GEMINI_ORIGIN: &str = "https://generativelanguage.googleapis.com";
pub const OFFICIAL_GEMINI_HOST: &str = "generativelanguage.googleapis.com";

pub mod key_test_code {
    pub const OK: &str = "OK";
    pub const LOCAL_KEY_MISSING: &str = "LOCAL_KEY_MISSING";
    pub const INVALID_MODEL_ID: &str = "INVALID_MODEL_ID";
    pub const DNS_ERROR: &str = "DNS_ERROR";
    pub const TCP_CONNECT_ERROR: &str = "TCP_CONNECT_ERROR";
    pub const TLS_ERROR: &str = "TLS_ERROR";
    pub const TIMEOUT: &str = "TIMEOUT";
    pub const NETWORK_ERROR: &str = "NETWORK_ERROR";
    pub const HTTP_400_API_KEY_INVALID: &str = "HTTP_400_API_KEY_INVALID";
    pub const HTTP_400_INVALID_ARGUMENT: &str = "HTTP_400_INVALID_ARGUMENT";
    pub const HTTP_401_UNAUTHENTICATED: &str = "HTTP_401_UNAUTHENTICATED";
    pub const HTTP_403_PERMISSION_DENIED: &str = "HTTP_403_PERMISSION_DENIED";
    pub const HTTP_404_NOT_FOUND: &str = "HTTP_404_NOT_FOUND";
    pub const HTTP_429_RESOURCE_EXHAUSTED: &str = "HTTP_429_RESOURCE_EXHAUSTED";
    pub const HTTP_503_UNAVAILABLE: &str = "HTTP_503_UNAVAILABLE";
    pub const HTTP_5XX_SERVER_ERROR: &str = "HTTP_5XX_SERVER_ERROR";
    pub const HTTP_ERROR: &str = "HTTP_ERROR";
    pub const HTTP_200_MAX_TOKENS: &str = "HTTP_200_MAX_TOKENS";
    pub const HTTP_200_THOUGHT_ONLY: &str = "HTTP_200_THOUGHT_ONLY";
    pub const HTTP_200_BLOCKED: &str = "HTTP_200_BLOCKED";
    pub const HTTP_200_NO_CANDIDATE: &str = "HTTP_200_NO_CANDIDATE";
    pub const HTTP_200_NO_FINAL_TEXT: &str = "HTTP_200_NO_FINAL_TEXT";
    pub const HTTP_200_NON_STOP: &str = "HTTP_200_NON_STOP";
    pub const HTTP_200_INVALID_RESPONSE: &str = "HTTP_200_INVALID_RESPONSE";
}

const KEY_TEST_MAX_OUTPUT_TOKENS: u32 = 256;

const POLL_SLICE: Duration = Duration::from_millis(100);
const MAX_RESPONSE_BYTES: usize = 4 * 1024 * 1024;
const MAX_MODEL_PARTS_BYTES: usize = 32 * 1024;
const MAX_TYPE_TEXT_BYTES: usize = 1024;
const MAX_SUMMARY_BYTES: usize = 512;
const MAX_CALL_ID_BYTES: usize = 128;

#[derive(Debug, Clone)]
struct ParsedEndpoint {
    use_tls: bool,
    host: String,
    port: u16,
    base_path: String,
}

#[derive(Debug, Clone)]
pub struct GeminiHttpBrain {
    base_url: String,
    allow_local_test_host: bool,
}

impl Default for GeminiHttpBrain {
    fn default() -> Self {
        Self::new()
    }
}

impl GeminiHttpBrain {
    pub fn new() -> Self {
        Self {
            base_url: OFFICIAL_GEMINI_ORIGIN.to_string(),
            allow_local_test_host: false,
        }
    }

    /// Production constructor that rejects any endpoint other than Google's official Gemini API host
    /// before sending any credential.
    pub fn with_endpoint(base_url: String) -> Result<Self, BrainError> {
        let brain = Self {
            base_url,
            allow_local_test_host: false,
        };
        brain.parse_and_validate_endpoint()?;
        Ok(brain)
    }

    /// Explicit fixture constructor for local loopback HTTP mock servers in automated tests.
    /// Rejects any non-loopback host so API keys can never be sent to third-party servers.
    pub fn for_local_test_server(base_url: String) -> Result<Self, BrainError> {
        let brain = Self {
            base_url,
            allow_local_test_host: true,
        };
        let parsed = brain.parse_and_validate_endpoint()?;
        if parsed.host != "127.0.0.1" && parsed.host != "localhost" {
            return Err(BrainError::InvalidConfig(
                "local test endpoint must target 127.0.0.1 or localhost".to_string(),
            ));
        }
        Ok(brain)
    }

    fn parse_and_validate_endpoint(&self) -> Result<ParsedEndpoint, BrainError> {
        let raw = self.base_url.trim().trim_end_matches('/');
        let (use_tls, rest) = if let Some(r) = raw.strip_prefix("https://") {
            (true, r)
        } else if let Some(r) = raw.strip_prefix("http://") {
            (false, r)
        } else {
            return Err(BrainError::InvalidConfig(
                "Gemini endpoint must use https://".to_string(),
            ));
        };

        if rest.contains('?') || rest.contains('#') || rest.contains('@') {
            return Err(BrainError::InvalidConfig(
                "Gemini endpoint must not include query, fragment, or userinfo".to_string(),
            ));
        }

        let (authority, base_path) = match rest.find('/') {
            Some(idx) => (&rest[..idx], rest[idx..].trim_end_matches('/').to_string()),
            None => (rest, String::new()),
        };

        let (host, port) = match authority.rsplit_once(':') {
            Some((h, p)) => {
                let parsed_port: u16 = p.parse().map_err(|_| {
                    BrainError::InvalidConfig("invalid port in Gemini endpoint".to_string())
                })?;
                (h.to_ascii_lowercase(), parsed_port)
            }
            None => (authority.to_ascii_lowercase(), if use_tls { 443 } else { 80 }),
        };

        if host.is_empty() {
            return Err(BrainError::InvalidConfig(
                "empty host in Gemini endpoint".to_string(),
            ));
        }

        if self.allow_local_test_host {
            let is_loopback = host == "127.0.0.1" || host == "localhost";
            if !is_loopback && !(use_tls && host == OFFICIAL_GEMINI_HOST) {
                return Err(BrainError::InvalidConfig(
                    "refusing to send x-goog-api-key to non-official host".to_string(),
                ));
            }
        } else if !use_tls || host != OFFICIAL_GEMINI_HOST {
            return Err(BrainError::InvalidConfig(format!(
                "refusing to send x-goog-api-key outside {OFFICIAL_GEMINI_ORIGIN}"
            )));
        }

        Ok(ParsedEndpoint {
            use_tls,
            host,
            port,
            base_path,
        })
    }

    pub fn test_api_key(
        &self,
        api_key: &str,
        model: &str,
        timeout: Duration,
    ) -> Result<ApiTestResult, BrainError> {
        let key = Zeroizing::new(api_key.trim().to_string());
        if key.is_empty() {
            return Ok(ApiTestResult {
                ok: false,
                http_status: 0,
                model: String::new(),
                message: key_test_code::LOCAL_KEY_MISSING.to_string(),
            });
        }
        let Ok(clean_model) = validate_model_name(model) else {
            return Ok(ApiTestResult {
                ok: false,
                http_status: 0,
                model: String::new(),
                message: key_test_code::INVALID_MODEL_ID.to_string(),
            });
        };
        let endpoint = self.parse_and_validate_endpoint()?;
        let body = build_key_test_payload(clean_model);
        let path = format!("{}/v1beta/models/{clean_model}:generateContent", endpoint.base_path);
        let cancel = CancelSignal::new();
        let epoch = cancel.current_epoch();
        let resp = match self.post_json(&endpoint, &path, &key, &body, timeout, &cancel, epoch) {
            Ok(resp) => resp,
            Err(err) => {
                return Ok(ApiTestResult {
                    ok: false,
                    http_status: 0,
                    model: clean_model.to_string(),
                    message: classify_key_test_brain_error(&err).to_string(),
                });
            }
        };

        let (ok, code) = if (200..300).contains(&resp.status) {
            classify_key_test_2xx(&resp.body)
        } else {
            (false, classify_key_test_http_error(resp.status, &resp.body))
        };

        Ok(ApiTestResult {
            ok,
            http_status: resp.status,
            model: clean_model.to_string(),
            message: code.to_string(),
        })
    }

    fn post_json(
        &self,
        endpoint: &ParsedEndpoint,
        path: &str,
        api_key: &str,
        payload: &Value,
        timeout: Duration,
        cancel: &CancelSignal,
        expected_epoch: u64,
    ) -> Result<HttpResponse, BrainError> {
        // Double-check host guard right before sending x-goog-api-key header.
        if !self.allow_local_test_host && (!endpoint.use_tls || endpoint.host != OFFICIAL_GEMINI_HOST)
        {
            return Err(BrainError::InvalidConfig(
                "blocked API key transmission to untrusted host".to_string(),
            ));
        }

        let deadline = Instant::now() + timeout;
        check_cancel_or_timeout(cancel, expected_epoch, deadline)?;

        let json_bytes = serde_json::to_vec(payload)
            .map_err(|e| BrainError::InvalidConfig(format!("failed to serialize request: {e}")))?;

        let host_header = if (endpoint.use_tls && endpoint.port == 443)
            || (!endpoint.use_tls && endpoint.port == 80)
        {
            endpoint.host.clone()
        } else {
            format!("{}:{}", endpoint.host, endpoint.port)
        };

        let mut raw_req = Vec::with_capacity(json_bytes.len() + 256);
        write!(
            &mut raw_req,
            "POST {path} HTTP/1.1\r\n\
             Host: {host_header}\r\n\
             Content-Type: application/json\r\n\
             x-goog-api-key: {api_key}\r\n\
             User-Agent: AgentDroid/0.1\r\n\
             Accept: application/json\r\n\
             Connection: close\r\n\
             Content-Length: {}\r\n\r\n",
            json_bytes.len()
        )
        .map_err(|e| BrainError::Network(e.to_string()))?;
        raw_req.extend_from_slice(&json_bytes);
        let raw_req = Zeroizing::new(raw_req);

        let stream =
            connect_with_deadline(&endpoint.host, endpoint.port, deadline, cancel, expected_epoch)?;
        let _ = stream.set_read_timeout(Some(POLL_SLICE));
        let _ = stream.set_write_timeout(Some(POLL_SLICE));
        cancel.register_socket(&stream);
        if cancel.is_cancelled_for(expected_epoch) {
            cancel.clear_socket();
            let _ = stream.shutdown(std::net::Shutdown::Both);
            return Err(BrainError::Cancelled);
        }

        let result = if endpoint.use_tls {
            let tls_cfg = shared_tls_config();
            let server_name = ServerName::try_from(endpoint.host.clone()).map_err(|_| {
                BrainError::InvalidConfig("invalid TLS server hostname".to_string())
            })?;
            let conn = ClientConnection::new(tls_cfg, server_name)
                .map_err(|e| BrainError::Network(format!("TLS init failed: {e}")))?;
            let mut tls_stream = StreamOwned::new(conn, stream);
            exchange_http(&mut tls_stream, &raw_req, deadline, cancel, expected_epoch).map_err(
                |err| match err {
                    BrainError::Network(msg)
                        if tls_stream.conn.is_handshaking() && !msg.starts_with("TLS ") =>
                    {
                        BrainError::Network(format!("TLS handshake error: {msg}"))
                    }
                    other => other,
                },
            )
        } else {
            let mut plain = stream;
            exchange_http(&mut plain, &raw_req, deadline, cancel, expected_epoch)
        };

        cancel.clear_socket();
        result
    }
}

impl BrainProvider for GeminiHttpBrain {
    fn decide(
        &self,
        req: &BrainRequest,
        cancel: &CancelSignal,
        expected_epoch: u64,
    ) -> Result<BrainDecision, BrainError> {
        let key = Zeroizing::new(req.api_key.trim().to_string());
        if key.is_empty() {
            return Err(BrainError::InvalidConfig("API key is empty".to_string()));
        }
        let clean_model = validate_model_name(&req.model)?;
        let endpoint = self.parse_and_validate_endpoint()?;
        let payload = build_generate_content_payload(req);
        let path = format!("{}/v1beta/models/{clean_model}:generateContent", endpoint.base_path);

        let resp = self.post_json(
            &endpoint,
            &path,
            &key,
            &payload,
            req.timeout,
            cancel,
            expected_epoch,
        )?;

        if !(200..300).contains(&resp.status) {
            return Err(BrainError::Api {
                status: resp.status,
                message: sanitize_error_body(&resp.body, &key, resp.status),
            });
        }

        let parsed_json: Value = serde_json::from_slice(&resp.body).map_err(|e| {
            BrainError::InvalidToolResponse(format!("invalid JSON from Gemini: {e}"))
        })?;
        parse_gemini_decision(&parsed_json)
    }
}

/// Builds the standalone key-test `generateContent` request payload.
/// Uses `thinkingConfig.thinkingLevel = "LOW"` only for `gemini-3.8-flash` so custom models
/// are never forced to accept unsupported thinking parameters.
pub fn build_key_test_payload(clean_model: &str) -> Value {
    let generation_config = if clean_model == DEFAULT_GEMINI_MODEL {
        json!({
            "maxOutputTokens": KEY_TEST_MAX_OUTPUT_TOKENS,
            "thinkingConfig": {
                "thinkingLevel": "LOW"
            }
        })
    } else {
        json!({
            "maxOutputTokens": KEY_TEST_MAX_OUTPUT_TOKENS
        })
    };
    json!({
        "contents": [{
            "role": "user",
            "parts": [{ "text": "Reply with OK." }]
        }],
        "generationConfig": generation_config
    })
}

/// Maps transport/config errors from `test_api_key` strictly to allowlisted codes.
pub fn classify_key_test_brain_error(err: &BrainError) -> &'static str {
    match err {
        BrainError::Timeout => key_test_code::TIMEOUT,
        BrainError::Network(msg) => {
            if msg.starts_with("DNS ")
                || msg.starts_with("no addresses resolved")
                || msg.starts_with("failed to spawn DNS")
            {
                key_test_code::DNS_ERROR
            } else if msg.starts_with("TCP ") || msg.starts_with("failed to spawn TCP") {
                key_test_code::TCP_CONNECT_ERROR
            } else if msg.starts_with("TLS ") {
                key_test_code::TLS_ERROR
            } else {
                key_test_code::NETWORK_ERROR
            }
        }
        BrainError::InvalidConfig(msg) if msg.contains("TLS") => key_test_code::TLS_ERROR,
        _ => key_test_code::NETWORK_ERROR,
    }
}

fn classify_key_test_2xx(body: &[u8]) -> (bool, &'static str) {
    let Ok(parsed) = serde_json::from_slice::<Value>(body) else {
        return (false, key_test_code::HTTP_200_INVALID_RESPONSE);
    };
    if !parsed.is_object() {
        return (false, key_test_code::HTTP_200_INVALID_RESPONSE);
    }

    let prompt_blocked = parsed
        .get("promptFeedback")
        .and_then(|pf| pf.get("blockReason"))
        .and_then(Value::as_str)
        .map(|r| !r.is_empty() && r != "BLOCK_REASON_UNSPECIFIED")
        .unwrap_or(false);

    let Some(cand) = parsed
        .get("candidates")
        .and_then(Value::as_array)
        .and_then(|c| c.first())
    else {
        return (
            false,
            if prompt_blocked {
                key_test_code::HTTP_200_BLOCKED
            } else {
                key_test_code::HTTP_200_NO_CANDIDATE
            },
        );
    };

    let finish_reason = cand.get("finishReason").and_then(Value::as_str);
    match finish_reason {
        Some("MAX_TOKENS") => return (false, key_test_code::HTTP_200_MAX_TOKENS),
        Some(
            "SAFETY"
            | "RECITATION"
            | "BLOCKLIST"
            | "PROHIBITED_CONTENT"
            | "SPII"
            | "IMAGE_SAFETY"
            | "IMAGE_PROHIBITED_CONTENT"
            | "IMAGE_RECITATION",
        ) => return (false, key_test_code::HTTP_200_BLOCKED),
        Some("STOP") => {}
        _ => {
            return (
                false,
                if prompt_blocked {
                    key_test_code::HTTP_200_BLOCKED
                } else {
                    key_test_code::HTTP_200_NON_STOP
                },
            );
        }
    }

    let Some(parts) = cand
        .get("content")
        .and_then(|c| c.get("parts"))
        .and_then(Value::as_array)
    else {
        return (false, key_test_code::HTTP_200_NO_FINAL_TEXT);
    };

    let mut has_final_text = false;
    let mut has_thought_part = false;
    for part in parts {
        let is_thought = part.get("thought") == Some(&Value::Bool(true));
        let is_explicitly_non_thought = matches!(
            part.get("thought"),
            None | Some(Value::Null) | Some(Value::Bool(false))
        );
        let has_non_empty_text = part
            .get("text")
            .and_then(Value::as_str)
            .map(|s| !s.trim().is_empty())
            .unwrap_or(false);
        if is_explicitly_non_thought && has_non_empty_text {
            has_final_text = true;
        }
        if is_thought {
            has_thought_part = true;
        }
    }

    if has_final_text {
        (true, key_test_code::OK)
    } else if has_thought_part {
        (false, key_test_code::HTTP_200_THOUGHT_ONLY)
    } else {
        (false, key_test_code::HTTP_200_NO_FINAL_TEXT)
    }
}

fn classify_key_test_http_error(status: u16, body: &[u8]) -> &'static str {
    if status == 400 {
        let has_invalid_key_reason = serde_json::from_slice::<Value>(body)
            .ok()
            .and_then(|parsed| {
                parsed
                    .get("error")
                    .and_then(|e| e.get("details"))
                    .and_then(Value::as_array)
                    .map(|details| {
                        details.iter().any(|d| {
                            matches!(
                                d.get("reason").and_then(Value::as_str),
                                Some("API_KEY_INVALID" | "API_KEY_EXPIRED")
                            )
                        })
                    })
            })
            .unwrap_or(false);
        return if has_invalid_key_reason {
            key_test_code::HTTP_400_API_KEY_INVALID
        } else {
            key_test_code::HTTP_400_INVALID_ARGUMENT
        };
    }

    match status {
        401 => key_test_code::HTTP_401_UNAUTHENTICATED,
        403 => key_test_code::HTTP_403_PERMISSION_DENIED,
        404 => key_test_code::HTTP_404_NOT_FOUND,
        429 => key_test_code::HTTP_429_RESOURCE_EXHAUSTED,
        503 => key_test_code::HTTP_503_UNAVAILABLE,
        500..=599 => key_test_code::HTTP_5XX_SERVER_ERROR,
        _ => key_test_code::HTTP_ERROR,
    }
}

pub fn validate_model_name(model: &str) -> Result<&str, BrainError> {
    let trimmed = model.trim();
    if trimmed.is_empty() || trimmed.len() > 96 {
        return Err(BrainError::InvalidConfig("invalid Gemini model name".to_string()));
    }
    if !trimmed
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
    {
        return Err(BrainError::InvalidConfig(
            "Gemini model name contains disallowed characters".to_string(),
        ));
    }
    Ok(trimmed)
}

pub fn build_generate_content_payload(req: &BrainRequest) -> Value {
    let mut contents: Vec<Value> = Vec::with_capacity(req.history.len() * 2 + 1);

    for turn in &req.history {
        // Echo back exact model parts, preserving `thoughtSignature` and `functionCall.id` verbatim.
        contents.push(json!({
            "role": "model",
            "parts": turn.model_parts
        }));
        if let Some(resp_obj) = &turn.function_response {
            let mut fr = serde_json::Map::new();
            if let Some(ref call_id) = turn.call_id {
                fr.insert("id".to_string(), json!(call_id));
            }
            fr.insert("name".to_string(), json!(turn.tool_name));
            fr.insert("response".to_string(), resp_obj.clone());

            contents.push(json!({
                "role": "function",
                "parts": [{
                    "functionResponse": Value::Object(fr)
                }]
            }));
        }
    }

    let b64_jpeg = BASE64_STANDARD.encode(&req.jpeg_bytes);
    let user_prompt = format!(
        "User command: {}\n\
         Step: {}/{}\n\
         Display: {}x{} (rotation={}deg), Image: {}x{}\n\
         Coordinates for tap/long_press/swipe/scroll MUST use display pixel space (0..{}, 0..{}).\n\
         Prefer tap_node with compact #id from the UI tree when a target node exists.\n\
         UI Tree:\n{}",
        req.command,
        req.step_index,
        req.max_steps,
        req.display_width,
        req.display_height,
        req.rotation_degrees,
        req.encoded_width,
        req.encoded_height,
        req.display_width.saturating_sub(1),
        req.display_height.saturating_sub(1),
        req.pruned_tree_text
    );

    contents.push(json!({
        "role": "user",
        "parts": [
            { "text": user_prompt },
            {
                "inlineData": {
                    "mimeType": "image/jpeg",
                    "data": b64_jpeg
                }
            }
        ]
    }));

    json!({
        "systemInstruction": {
            "parts": [{
                "text": "You are AgentDroid, a careful Android UI automation assistant. \
                         Always return EXACTLY ONE function call from the declared tools. \
                         Never invent undeclared tools, never emit multiple tool calls in one turn, \
                         never attempt to interact with AgentDroid's own overlay/HUD, and never ask for or type passwords, PINs, or OTPs. \
                         Call `done` as soon as the user's goal is achieved or clearly blocked."
            }]
        },
        "contents": contents,
        "tools": [{
            "functionDeclarations": tool_declarations()
        }],
        "toolConfig": {
            "functionCallingConfig": {
                "mode": "ANY"
            }
        }
    })
}

/// Exact 10 typed Phase 1 tools. `resolve` is intentionally NEVER declared.
pub fn tool_declarations() -> Vec<Value> {
    vec![
        json!({
            "name": "tap",
            "description": "Tap display coordinates (x, y).",
            "parameters": {
                "type": "OBJECT",
                "properties": {
                    "x": { "type": "INTEGER", "description": "Display X coordinate in pixels." },
                    "y": { "type": "INTEGER", "description": "Display Y coordinate in pixels." }
                },
                "required": ["x", "y"]
            }
        }),
        json!({
            "name": "tap_node",
            "description": "Tap an element by compact UI tree ID (e.g. #1) from the current snapshot.",
            "parameters": {
                "type": "OBJECT",
                "properties": {
                    "node_id": { "type": "STRING", "description": "Compact node ID such as #1." }
                },
                "required": ["node_id"]
            }
        }),
        json!({
            "name": "long_press",
            "description": "Long press display coordinates (x, y).",
            "parameters": {
                "type": "OBJECT",
                "properties": {
                    "x": { "type": "INTEGER" },
                    "y": { "type": "INTEGER" },
                    "duration_ms": { "type": "INTEGER", "description": "Press duration in ms (400..3000)." }
                },
                "required": ["x", "y"]
            }
        }),
        json!({
            "name": "swipe",
            "description": "Swipe from (start_x, start_y) to (end_x, end_y).",
            "parameters": {
                "type": "OBJECT",
                "properties": {
                    "start_x": { "type": "INTEGER" },
                    "start_y": { "type": "INTEGER" },
                    "end_x": { "type": "INTEGER" },
                    "end_y": { "type": "INTEGER" },
                    "duration_ms": { "type": "INTEGER" }
                },
                "required": ["start_x", "start_y", "end_x", "end_y"]
            }
        }),
        json!({
            "name": "scroll",
            "description": "Scroll the screen in a direction.",
            "parameters": {
                "type": "OBJECT",
                "properties": {
                    "direction": { "type": "STRING", "enum": ["up", "down", "left", "right"] },
                    "x": { "type": "INTEGER" },
                    "y": { "type": "INTEGER" },
                    "distance_px": { "type": "INTEGER" }
                },
                "required": ["direction"]
            }
        }),
        json!({
            "name": "type_text",
            "description": "Enter non-sensitive text into the focused or specified editable node.",
            "parameters": {
                "type": "OBJECT",
                "properties": {
                    "text": { "type": "STRING" },
                    "node_id": { "type": "STRING" }
                },
                "required": ["text"]
            }
        }),
        json!({
            "name": "global_action",
            "description": "Trigger an Android global navigation action.",
            "parameters": {
                "type": "OBJECT",
                "properties": {
                    "action": { "type": "STRING", "enum": ["back", "home", "recents", "notifications"] }
                },
                "required": ["action"]
            }
        }),
        json!({
            "name": "open_app",
            "description": "Launch an Android app by its package name.",
            "parameters": {
                "type": "OBJECT",
                "properties": {
                    "package_name": { "type": "STRING" }
                },
                "required": ["package_name"]
            }
        }),
        json!({
            "name": "wait",
            "description": "Wait briefly for the UI to finish loading.",
            "parameters": {
                "type": "OBJECT",
                "properties": {
                    "duration_ms": { "type": "INTEGER", "description": "Wait duration in ms (100..5000)." }
                },
                "required": ["duration_ms"]
            }
        }),
        json!({
            "name": "done",
            "description": "Finish the session with a concise summary for the user.",
            "parameters": {
                "type": "OBJECT",
                "properties": {
                    "summary": { "type": "STRING" }
                },
                "required": ["summary"]
            }
        }),
    ]
}

pub fn parse_gemini_decision(root: &Value) -> Result<BrainDecision, BrainError> {
    let candidate = root
        .get("candidates")
        .and_then(Value::as_array)
        .and_then(|c| c.first())
        .ok_or_else(|| {
            BrainError::InvalidToolResponse("Gemini response missing candidates[0]".to_string())
        })?;

    // Reject failed / abnormal finishReason even when `parts` are present.
    if let Some(fr_val) = candidate.get("finishReason") {
        if !fr_val.is_null() {
            let fr = fr_val.as_str().ok_or_else(|| {
                BrainError::InvalidToolResponse("candidate finishReason must be a string".to_string())
            })?;
            if fr != "STOP" {
                return Err(BrainError::InvalidToolResponse(format!(
                    "Gemini candidate rejected due to non-STOP finishReason `{fr}`"
                )));
            }
        }
    }

    let parts = candidate
        .get("content")
        .and_then(|c| c.get("parts"))
        .and_then(Value::as_array)
        .ok_or_else(|| {
            BrainError::InvalidToolResponse(
                "Gemini response missing candidates[0].content.parts".to_string(),
            )
        })?;

    let parts_serialized_len = serde_json::to_vec(parts).map(|v| v.len()).unwrap_or(usize::MAX);
    if parts_serialized_len > MAX_MODEL_PARTS_BYTES {
        return Err(BrainError::InvalidToolResponse(format!(
            "Gemini model parts exceeded byte budget ({parts_serialized_len} > {MAX_MODEL_PARTS_BYTES})"
        )));
    }

    let mut function_calls: Vec<(&Value, Option<String>)> = Vec::new();
    let mut fallback_sig: Option<String> = None;

    for part in parts {
        let part_sig = extract_thought_signature(part);
        if part_sig.is_some() && fallback_sig.is_none() {
            fallback_sig = part_sig.clone();
        }
        if let Some(fc) = part.get("functionCall") {
            function_calls.push((fc, part_sig));
        }
    }

    if function_calls.is_empty() {
        return Err(BrainError::InvalidToolResponse(
            "Gemini response did not contain a functionCall".to_string(),
        ));
    }
    if function_calls.len() > 1 {
        return Err(BrainError::InvalidToolResponse(format!(
            "Gemini emitted {} tool calls in one turn; exactly 1 is required",
            function_calls.len()
        )));
    }

    let (fc, direct_sig) = function_calls.remove(0);
    let thought_signature = direct_sig.or(fallback_sig);

    let call_id = match fc.get("id") {
        None | Some(Value::Null) => None,
        Some(Value::String(s)) => {
            let trimmed = s.trim();
            if trimmed.is_empty() || trimmed.len() > MAX_CALL_ID_BYTES {
                return Err(BrainError::InvalidToolResponse(
                    "functionCall `id` is empty or exceeds max length".to_string(),
                ));
            }
            Some(trimmed.to_string())
        }
        Some(_) => {
            return Err(BrainError::InvalidToolResponse(
                "functionCall `id` must be a string".to_string(),
            ));
        }
    };

    let name = fc
        .get("name")
        .and_then(Value::as_str)
        .ok_or_else(|| BrainError::InvalidToolResponse("functionCall missing name".to_string()))?;
    let args = fc
        .get("args")
        .and_then(Value::as_object)
        .ok_or_else(|| {
            BrainError::InvalidToolResponse("functionCall missing args object".to_string())
        })?;

    let tool_call = parse_strict_tool_call(name, args)?;

    Ok(BrainDecision {
        tool_call,
        call_id,
        model_parts: parts.clone(),
        thought_signature,
    })
}

fn extract_thought_signature(part: &Value) -> Option<String> {
    part.get("thoughtSignature")
        .or_else(|| part.get("thought_signature"))
        .and_then(Value::as_str)
        .map(ToString::to_string)
}

fn reject_unknown_args(
    tool_name: &str,
    args: &serde_json::Map<String, Value>,
    allowed: &[&str],
) -> Result<(), BrainError> {
    for key in args.keys() {
        if !allowed.contains(&key.as_str()) {
            return Err(BrainError::InvalidToolResponse(format!(
                "tool `{tool_name}` received unexpected argument `{key}`"
            )));
        }
    }
    Ok(())
}

/// Strictly parses an integer JSON field, rejecting fractional numbers (e.g. `12.5`), strings,
/// booleans, and out-of-range values instead of silently rounding.
fn parse_i32_field(args: &serde_json::Map<String, Value>, key: &str) -> Result<i32, BrainError> {
    let val = args
        .get(key)
        .ok_or_else(|| BrainError::InvalidToolResponse(format!("missing integer arg `{key}`")))?;
    if let Some(n) = val.as_i64() {
        i32::try_from(n)
            .map_err(|_| BrainError::InvalidToolResponse(format!("arg `{key}` out of i32 range")))
    } else if let Some(n) = val.as_u64() {
        i32::try_from(n)
            .map_err(|_| BrainError::InvalidToolResponse(format!("arg `{key}` out of i32 range")))
    } else if let Some(f) = val.as_f64() {
        if !f.is_finite() || f.fract() != 0.0 {
            return Err(BrainError::InvalidToolResponse(format!(
                "arg `{key}` must be an exact integer (fractional value {f} rejected)"
            )));
        }
        if f < i32::MIN as f64 || f > i32::MAX as f64 {
            return Err(BrainError::InvalidToolResponse(format!(
                "arg `{key}` out of i32 range"
            )));
        }
        Ok(f as i32)
    } else {
        Err(BrainError::InvalidToolResponse(format!(
            "arg `{key}` must be an integer"
        )))
    }
}

fn parse_opt_i32_field(
    args: &serde_json::Map<String, Value>,
    key: &str,
) -> Result<Option<i32>, BrainError> {
    if !args.contains_key(key) || args.get(key).is_some_and(Value::is_null) {
        return Ok(None);
    }
    parse_i32_field(args, key).map(Some)
}

fn parse_string_field(
    args: &serde_json::Map<String, Value>,
    key: &str,
    max_bytes: usize,
) -> Result<String, BrainError> {
    let s = args
        .get(key)
        .and_then(Value::as_str)
        .ok_or_else(|| BrainError::InvalidToolResponse(format!("missing string arg `{key}`")))?;
    if s.len() > max_bytes {
        return Err(BrainError::InvalidToolResponse(format!(
            "arg `{key}` exceeds max length ({} > {max_bytes} bytes)",
            s.len()
        )));
    }
    Ok(s.to_string())
}

fn validate_compact_node_id(raw: &str, tool_name: &str) -> Result<String, BrainError> {
    let trimmed = raw.trim();
    if !trimmed.starts_with('#')
        || trimmed.len() < 2
        || trimmed.len() > 16
        || !trimmed[1..].bytes().all(|b| b.is_ascii_digit())
    {
        return Err(BrainError::InvalidToolResponse(format!(
            "{tool_name} `node_id` must be compact #N numeric format"
        )));
    }
    Ok(trimmed.to_string())
}

fn parse_opt_node_id(
    args: &serde_json::Map<String, Value>,
    tool_name: &str,
) -> Result<Option<String>, BrainError> {
    match args.get("node_id") {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(s)) => {
            if s.trim().is_empty() {
                return Err(BrainError::InvalidToolResponse(format!(
                    "{tool_name} `node_id` must not be empty when provided"
                )));
            }
            validate_compact_node_id(s, tool_name).map(Some)
        }
        Some(_) => Err(BrainError::InvalidToolResponse(format!(
            "{tool_name} `node_id` must be a string when provided"
        ))),
    }
}

pub fn parse_strict_tool_call(
    name: &str,
    args: &serde_json::Map<String, Value>,
) -> Result<RawToolCall, BrainError> {
    match name {
        "tap" => {
            reject_unknown_args(name, args, &["x", "y"])?;
            Ok(RawToolCall::Tap {
                x: parse_i32_field(args, "x")?,
                y: parse_i32_field(args, "y")?,
            })
        }
        "tap_node" => {
            reject_unknown_args(name, args, &["node_id"])?;
            let raw_id = parse_string_field(args, "node_id", 32)?;
            let node_id = validate_compact_node_id(&raw_id, "tap_node")?;
            Ok(RawToolCall::TapNode { node_id })
        }
        "long_press" => {
            reject_unknown_args(name, args, &["x", "y", "duration_ms"])?;
            let dur = parse_opt_i32_field(args, "duration_ms")?.unwrap_or(800);
            if !(400..=3000).contains(&dur) {
                return Err(BrainError::InvalidToolResponse(format!(
                    "long_press `duration_ms` must be in 400..=3000, got {dur}"
                )));
            }
            Ok(RawToolCall::LongPress {
                x: parse_i32_field(args, "x")?,
                y: parse_i32_field(args, "y")?,
                duration_ms: dur as u32,
            })
        }
        "swipe" => {
            reject_unknown_args(
                name,
                args,
                &["start_x", "start_y", "end_x", "end_y", "duration_ms"],
            )?;
            let dur = parse_opt_i32_field(args, "duration_ms")?.unwrap_or(350);
            if !(100..=2000).contains(&dur) {
                return Err(BrainError::InvalidToolResponse(format!(
                    "swipe `duration_ms` must be in 100..=2000, got {dur}"
                )));
            }
            Ok(RawToolCall::Swipe {
                start_x: parse_i32_field(args, "start_x")?,
                start_y: parse_i32_field(args, "start_y")?,
                end_x: parse_i32_field(args, "end_x")?,
                end_y: parse_i32_field(args, "end_y")?,
                duration_ms: dur as u32,
            })
        }
        "scroll" => {
            reject_unknown_args(name, args, &["direction", "x", "y", "distance_px"])?;
            let dir_str = parse_string_field(args, "direction", 16)?.to_ascii_lowercase();
            let direction = match dir_str.as_str() {
                "up" => ScrollDirection::Up,
                "down" => ScrollDirection::Down,
                "left" => ScrollDirection::Left,
                "right" => ScrollDirection::Right,
                other => {
                    return Err(BrainError::InvalidToolResponse(format!(
                        "invalid scroll direction `{other}`"
                    )))
                }
            };
            let distance_px = parse_opt_i32_field(args, "distance_px")?;
            if let Some(d) = distance_px {
                if !(80..=2000).contains(&d) {
                    return Err(BrainError::InvalidToolResponse(format!(
                        "scroll `distance_px` must be in 80..=2000, got {d}"
                    )));
                }
            }
            Ok(RawToolCall::Scroll {
                direction,
                x: parse_opt_i32_field(args, "x")?,
                y: parse_opt_i32_field(args, "y")?,
                distance_px,
            })
        }
        "type_text" => {
            reject_unknown_args(name, args, &["text", "node_id"])?;
            let text = parse_string_field(args, "text", MAX_TYPE_TEXT_BYTES)?;
            if text.is_empty() {
                return Err(BrainError::InvalidToolResponse(
                    "type_text `text` must not be empty".to_string(),
                ));
            }
            let node_id = parse_opt_node_id(args, "type_text")?;
            Ok(RawToolCall::TypeText { text, node_id })
        }
        "global_action" => {
            reject_unknown_args(name, args, &["action"])?;
            let act_str = parse_string_field(args, "action", 32)?.to_ascii_lowercase();
            let action = match act_str.as_str() {
                "back" => GlobalNavAction::Back,
                "home" => GlobalNavAction::Home,
                "recents" => GlobalNavAction::Recents,
                "notifications" => GlobalNavAction::Notifications,
                other => {
                    return Err(BrainError::InvalidToolResponse(format!(
                        "invalid global_action `{other}`"
                    )))
                }
            };
            Ok(RawToolCall::GlobalAction { action })
        }
        "open_app" => {
            reject_unknown_args(name, args, &["package_name"])?;
            let package_name = parse_string_field(args, "package_name", 160)?.trim().to_string();
            if package_name.is_empty()
                || !package_name
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_'))
            {
                return Err(BrainError::InvalidToolResponse(
                    "invalid Android package_name".to_string(),
                ));
            }
            Ok(RawToolCall::OpenApp { package_name })
        }
        "wait" => {
            reject_unknown_args(name, args, &["duration_ms"])?;
            let dur = parse_i32_field(args, "duration_ms")?;
            if !(100..=5000).contains(&dur) {
                return Err(BrainError::InvalidToolResponse(format!(
                    "wait `duration_ms` must be in 100..=5000, got {dur}"
                )));
            }
            Ok(RawToolCall::Wait {
                duration_ms: dur as u32,
            })
        }
        "done" => {
            reject_unknown_args(name, args, &["summary"])?;
            let summary = parse_string_field(args, "summary", MAX_SUMMARY_BYTES)?;
            if summary.trim().is_empty() {
                return Err(BrainError::InvalidToolResponse(
                    "done `summary` must not be empty".to_string(),
                ));
            }
            Ok(RawToolCall::Done { summary })
        }
        unknown => Err(BrainError::InvalidToolResponse(format!(
            "unknown or forbidden tool `{unknown}`"
        ))),
    }
}

struct HttpResponse {
    status: u16,
    body: Vec<u8>,
}

fn shared_tls_config() -> Arc<ClientConfig> {
    static TLS_CFG: OnceLock<Arc<ClientConfig>> = OnceLock::new();
    TLS_CFG
        .get_or_init(|| {
            let mut roots = RootCertStore::empty();
            roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
            #[allow(deprecated)]
            let provider = Arc::new(rustls::crypto::ring::default_provider());
            let cfg = ClientConfig::builder_with_provider(provider)
                .with_safe_default_protocol_versions()
                .expect("rustls safe TLS versions")
                .with_root_certificates(roots)
                .with_no_client_auth();
            Arc::new(cfg)
        })
        .clone()
}

fn check_cancel_or_timeout(
    cancel: &CancelSignal,
    expected_epoch: u64,
    deadline: Instant,
) -> Result<(), BrainError> {
    if cancel.is_cancelled_for(expected_epoch) {
        return Err(BrainError::Cancelled);
    }
    if Instant::now() >= deadline {
        return Err(BrainError::Timeout);
    }
    Ok(())
}

/// Resolves DNS on a short-lived worker thread so `stop()` or step timeout can abort
/// promptly within `POLL_SLICE` even if the OS resolver stalls.
fn resolve_host_cancellable(
    host: &str,
    port: u16,
    deadline: Instant,
    cancel: &CancelSignal,
    expected_epoch: u64,
) -> Result<Vec<SocketAddr>, BrainError> {
    check_cancel_or_timeout(cancel, expected_epoch, deadline)?;

    // Fast path for literal IP addresses (avoids spawning a thread in loopback tests).
    if let Ok(ip) = host.parse::<std::net::IpAddr>() {
        return Ok(vec![SocketAddr::new(ip, port)]);
    }

    let (tx, rx) = mpsc::channel();
    let host_owned = host.to_string();
    thread::Builder::new()
        .name("agentdroid-dns".to_string())
        .spawn(move || {
            let res = (host_owned.as_str(), port)
                .to_socket_addrs()
                .map(|iter| iter.collect::<Vec<_>>());
            let _ = tx.send(res);
        })
        .map_err(|e| BrainError::Network(format!("failed to spawn DNS worker: {e}")))?;

    loop {
        check_cancel_or_timeout(cancel, expected_epoch, deadline)?;
        let slice = deadline
            .saturating_duration_since(Instant::now())
            .min(POLL_SLICE);
        match rx.recv_timeout(slice) {
            Ok(Ok(addrs)) => {
                if addrs.is_empty() {
                    return Err(BrainError::Network(
                        "no addresses resolved for host".to_string(),
                    ));
                }
                return Ok(addrs);
            }
            Ok(Err(e)) => {
                return Err(BrainError::Network(format!("DNS resolution failed: {e}")));
            }
            Err(mpsc::RecvTimeoutError::Timeout) => continue,
            Err(mpsc::RecvTimeoutError::Disconnected) => {
                return Err(BrainError::Network("DNS worker disconnected".to_string()));
            }
        }
    }
}

const PER_ADDR_CONNECT_TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Debug)]
enum AddrConnectError {
    Cancelled,
    DeadlineExceeded,
    AddrTimedOut,
    Failed(BrainError),
}

/// Connects TCP on a helper thread while polling `cancel` / `deadline` every `POLL_SLICE` so
/// `stop()` aborts promptly even during a hanging TCP SYN handshake.
fn connect_addr_cancellable(
    addr: SocketAddr,
    timeout: Duration,
    deadline: Instant,
    cancel: &CancelSignal,
    expected_epoch: u64,
) -> Result<TcpStream, AddrConnectError> {
    if cancel.is_cancelled_for(expected_epoch) {
        return Err(AddrConnectError::Cancelled);
    }
    if Instant::now() >= deadline {
        return Err(AddrConnectError::DeadlineExceeded);
    }

    let (tx, rx) = mpsc::channel();
    thread::Builder::new()
        .name("agentdroid-tcp".to_string())
        .spawn(move || {
            let res = TcpStream::connect_timeout(&addr, timeout);
            if let Err(mpsc::SendError(Ok(stream))) = tx.send(res) {
                let _ = stream.shutdown(std::net::Shutdown::Both);
            }
        })
        .map_err(|e| {
            AddrConnectError::Failed(BrainError::Network(format!(
                "failed to spawn TCP connect worker: {e}"
            )))
        })?;

    let attempt_deadline = Instant::now()
        .checked_add(timeout)
        .map(|d| d.min(deadline))
        .unwrap_or(deadline);

    loop {
        if cancel.is_cancelled_for(expected_epoch) {
            return Err(AddrConnectError::Cancelled);
        }
        let now = Instant::now();
        if now >= deadline {
            return Err(AddrConnectError::DeadlineExceeded);
        }
        if now >= attempt_deadline {
            return Err(AddrConnectError::AddrTimedOut);
        }
        let slice = attempt_deadline
            .saturating_duration_since(now)
            .min(POLL_SLICE);
        match rx.recv_timeout(slice) {
            Ok(Ok(stream)) => {
                if cancel.is_cancelled_for(expected_epoch) {
                    let _ = stream.shutdown(std::net::Shutdown::Both);
                    return Err(AddrConnectError::Cancelled);
                }
                return Ok(stream);
            }
            Ok(Err(e)) => {
                if e.kind() == io::ErrorKind::TimedOut {
                    if Instant::now() >= deadline {
                        return Err(AddrConnectError::DeadlineExceeded);
                    }
                    return Err(AddrConnectError::AddrTimedOut);
                }
                return Err(AddrConnectError::Failed(BrainError::Network(format!(
                    "TCP connect failed: {e}"
                ))));
            }
            Err(mpsc::RecvTimeoutError::Timeout) => continue,
            Err(mpsc::RecvTimeoutError::Disconnected) => {
                return Err(AddrConnectError::Failed(BrainError::Network(
                    "TCP connect worker disconnected".to_string(),
                )));
            }
        }
    }
}

fn connect_addrs_with_deadline<T, FNow, FConnect>(
    addrs: &[SocketAddr],
    deadline: Instant,
    per_addr_timeout: Duration,
    cancel: &CancelSignal,
    expected_epoch: u64,
    mut now_fn: FNow,
    mut connect_one: FConnect,
) -> Result<T, BrainError>
where
    FNow: FnMut() -> Instant,
    FConnect: FnMut(SocketAddr, Duration, Instant, &CancelSignal, u64) -> Result<T, AddrConnectError>,
{
    let mut last_err: Option<BrainError> = None;
    for &addr in addrs {
        if cancel.is_cancelled_for(expected_epoch) {
            return Err(BrainError::Cancelled);
        }
        let now = now_fn();
        if now >= deadline {
            return Err(BrainError::Timeout);
        }
        let remaining = deadline.saturating_duration_since(now);
        let attempt_timeout = remaining.min(per_addr_timeout);
        match connect_one(addr, attempt_timeout, deadline, cancel, expected_epoch) {
            Ok(stream) => return Ok(stream),
            Err(AddrConnectError::Cancelled) => return Err(BrainError::Cancelled),
            Err(AddrConnectError::DeadlineExceeded) => return Err(BrainError::Timeout),
            Err(AddrConnectError::AddrTimedOut) => {
                if cancel.is_cancelled_for(expected_epoch) {
                    return Err(BrainError::Cancelled);
                }
                if now_fn() >= deadline {
                    return Err(BrainError::Timeout);
                }
                last_err = Some(BrainError::Timeout);
            }
            Err(AddrConnectError::Failed(e)) => {
                if cancel.is_cancelled_for(expected_epoch) {
                    return Err(BrainError::Cancelled);
                }
                last_err = Some(e);
            }
        }
    }
    Err(last_err.unwrap_or_else(|| BrainError::Network("TCP connect failed".to_string())))
}

fn connect_with_deadline(
    host: &str,
    port: u16,
    deadline: Instant,
    cancel: &CancelSignal,
    expected_epoch: u64,
) -> Result<TcpStream, BrainError> {
    let addrs = resolve_host_cancellable(host, port, deadline, cancel, expected_epoch)?;
    connect_addrs_with_deadline(
        &addrs,
        deadline,
        PER_ADDR_CONNECT_TIMEOUT,
        cancel,
        expected_epoch,
        Instant::now,
        connect_addr_cancellable,
    )
}

fn exchange_http<S: Read + Write>(
    stream: &mut S,
    req_bytes: &[u8],
    deadline: Instant,
    cancel: &CancelSignal,
    expected_epoch: u64,
) -> Result<HttpResponse, BrainError> {
    let mut written = 0;
    while written < req_bytes.len() {
        check_cancel_or_timeout(cancel, expected_epoch, deadline)?;
        match stream.write(&req_bytes[written..]) {
            Ok(0) => {
                return Err(BrainError::Network(
                    "socket closed while writing request".to_string(),
                ))
            }
            Ok(n) => written += n,
            Err(e) if is_timeout_or_wouldblock(&e) => continue,
            Err(e) => {
                if cancel.is_cancelled_for(expected_epoch) {
                    return Err(BrainError::Cancelled);
                }
                if is_tls_io_error(&e) {
                    return Err(BrainError::Network(format!("TLS transport error: {e}")));
                }
                return Err(BrainError::Network(format!("write failed: {e}")));
            }
        }
    }
    loop {
        check_cancel_or_timeout(cancel, expected_epoch, deadline)?;
        match stream.flush() {
            Ok(()) => break,
            Err(e) if is_timeout_or_wouldblock(&e) => continue,
            Err(e) => {
                if cancel.is_cancelled_for(expected_epoch) {
                    return Err(BrainError::Cancelled);
                }
                if is_tls_io_error(&e) {
                    return Err(BrainError::Network(format!("TLS transport error: {e}")));
                }
                return Err(BrainError::Network(format!("flush failed: {e}")));
            }
        }
    }

    let mut raw_resp = Vec::with_capacity(8192);
    let mut buf = [0u8; 4096];
    let mut header_end: Option<usize> = None;
    let mut content_length: Option<usize> = None;
    let mut is_chunked = false;

    loop {
        check_cancel_or_timeout(cancel, expected_epoch, deadline)?;
        match stream.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if raw_resp.len() + n > MAX_RESPONSE_BYTES {
                    return Err(BrainError::Network(
                        "HTTP response exceeded 4 MiB limit".to_string(),
                    ));
                }
                raw_resp.extend_from_slice(&buf[..n]);
                if header_end.is_none() {
                    if let Some(pos) = find_header_end(&raw_resp) {
                        header_end = Some(pos);
                        let headers_str = String::from_utf8_lossy(&raw_resp[..pos]);
                        for line in headers_str.lines().skip(1) {
                            if let Some((k, v)) = line.split_once(':') {
                                let kl = k.trim().to_ascii_lowercase();
                                let vl = v.trim().to_ascii_lowercase();
                                if kl == "content-length" {
                                    content_length = vl.parse::<usize>().ok();
                                } else if kl == "transfer-encoding" && vl.contains("chunked") {
                                    is_chunked = true;
                                }
                            }
                        }
                    }
                }
                if let (Some(hend), Some(clen)) = (header_end, content_length) {
                    if raw_resp.len() >= hend + 4 + clen {
                        break;
                    }
                }
            }
            Err(e) if is_timeout_or_wouldblock(&e) => continue,
            Err(e) => {
                if cancel.is_cancelled_for(expected_epoch) {
                    return Err(BrainError::Cancelled);
                }
                // Some TLS servers close TCP abruptly right after sending the full body.
                if let Some(hend) = header_end {
                    if raw_resp.len() > hend + 4 {
                        break;
                    }
                }
                if is_tls_io_error(&e) {
                    return Err(BrainError::Network(format!("TLS transport error: {e}")));
                }
                return Err(BrainError::Network(format!("read failed: {e}")));
            }
        }
    }

    if cancel.is_cancelled_for(expected_epoch) {
        return Err(BrainError::Cancelled);
    }

    let hend = header_end.ok_or_else(|| {
        BrainError::Network("incomplete HTTP response (missing header terminator)".to_string())
    })?;
    let header_text = String::from_utf8_lossy(&raw_resp[..hend]);
    let status_line = header_text.lines().next().unwrap_or("");
    let status = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u16>().ok())
        .ok_or_else(|| BrainError::Network("invalid HTTP status line".to_string()))?;

    let body_slice = &raw_resp[hend + 4..];
    let body = if is_chunked {
        decode_chunked_body(body_slice)?
    } else if let Some(clen) = content_length {
        body_slice[..body_slice.len().min(clen)].to_vec()
    } else {
        body_slice.to_vec()
    };

    Ok(HttpResponse { status, body })
}

fn is_timeout_or_wouldblock(e: &io::Error) -> bool {
    matches!(
        e.kind(),
        io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut | io::ErrorKind::Interrupted
    )
}

fn is_tls_io_error(e: &io::Error) -> bool {
    e.get_ref()
        .and_then(|r| r.downcast_ref::<rustls::Error>())
        .is_some()
}

fn find_header_end(buf: &[u8]) -> Option<usize> {
    buf.windows(4).position(|w| w == b"\r\n\r\n")
}

fn decode_chunked_body(mut input: &[u8]) -> Result<Vec<u8>, BrainError> {
    let mut out = Vec::new();
    loop {
        let Some(crlf) = input.windows(2).position(|w| w == b"\r\n") else {
            break;
        };
        let size_line = String::from_utf8_lossy(&input[..crlf]);
        let size_hex = size_line.split(';').next().unwrap_or("").trim();
        let chunk_len = usize::from_str_radix(size_hex, 16)
            .map_err(|_| BrainError::Network("invalid chunked transfer encoding".to_string()))?;
        input = &input[crlf + 2..];
        if chunk_len == 0 {
            break;
        }
        if input.len() < chunk_len {
            return Err(BrainError::Network(
                "truncated chunked HTTP body".to_string(),
            ));
        }
        out.extend_from_slice(&input[..chunk_len]);
        input = &input[chunk_len..];
        if input.starts_with(b"\r\n") {
            input = &input[2..];
        }
    }
    Ok(out)
}

fn redact_key(msg: &str, api_key: &str) -> String {
    let mut out = if !api_key.is_empty() {
        msg.replace(api_key, "[REDACTED_KEY]")
    } else {
        msg.to_string()
    };
    if out.len() > 240 {
        let mut end = 240;
        while end > 0 && !out.is_char_boundary(end) {
            end -= 1;
        }
        out.truncate(end);
    }
    out
}

fn sanitize_error_body(body: &[u8], api_key: &str, status: u16) -> String {
    let msg = if let Ok(v) = serde_json::from_slice::<Value>(body) {
        v.get("error")
            .and_then(|e| e.get("message"))
            .and_then(Value::as_str)
            .map(ToString::to_string)
            .unwrap_or_else(|| format!("HTTP {status} from Gemini API"))
    } else {
        format!("HTTP {status} from Gemini API")
    };
    redact_key(&msg, api_key)
}

#[cfg(test)]
mod connect_fallback_tests {
    use super::*;
    use std::cell::Cell;
    use std::net::{IpAddr, Ipv4Addr, TcpListener};

    fn test_addr(last_octet: u8, port: u16) -> SocketAddr {
        SocketAddr::new(IpAddr::V4(Ipv4Addr::new(203, 0, 113, last_octet)), port)
    }

    #[test]
    fn first_addr_times_out_second_addr_succeeds_within_original_deadline() {
        let a1 = test_addr(1, 443);
        let a2 = test_addr(2, 443);
        let a3 = test_addr(3, 443);

        // 2-address fallback: addr1 consumes 5s, addr2 gets remaining 5s (capped at 5s) with unchanged deadline.
        let base = Instant::now();
        let deadline = base + Duration::from_secs(12);
        let clock = Cell::new(base);
        let cancel = CancelSignal::new();
        let epoch = cancel.current_epoch();
        let mut seen = Vec::new();
        let res = connect_addrs_with_deadline(
            &[a1, a2],
            deadline,
            PER_ADDR_CONNECT_TIMEOUT,
            &cancel,
            epoch,
            || clock.get(),
            |addr, timeout, dl, _c, _ep| {
                seen.push((addr, timeout, dl));
                if addr == a1 {
                    clock.set(clock.get() + Duration::from_secs(5));
                    Err(AddrConnectError::AddrTimedOut)
                } else {
                    Ok("connected")
                }
            },
        );
        assert_eq!(res.unwrap(), "connected");
        assert_eq!(
            seen,
            vec![
                (a1, Duration::from_secs(5), deadline),
                (a2, Duration::from_secs(5), deadline),
            ]
        );

        // 3-address shrinking budget: total=7s, addr1 uses 5s -> addr2 receives exactly 2s (never reset to 5s).
        let base2 = Instant::now();
        let deadline2 = base2 + Duration::from_secs(7);
        let clock2 = Cell::new(base2);
        let mut seen2 = Vec::new();
        let res2 = connect_addrs_with_deadline(
            &[a1, a2, a3],
            deadline2,
            PER_ADDR_CONNECT_TIMEOUT,
            &cancel,
            epoch,
            || clock2.get(),
            |addr, timeout, dl, _c, _ep| {
                seen2.push((addr, timeout, dl));
                if addr == a1 {
                    clock2.set(clock2.get() + Duration::from_secs(5));
                    Err(AddrConnectError::AddrTimedOut)
                } else if addr == a2 {
                    Ok("connected-second")
                } else {
                    panic!("should not attempt a3 after a2 succeeded");
                }
            },
        );
        assert_eq!(res2.unwrap(), "connected-second");
        assert_eq!(
            seen2,
            vec![
                (a1, Duration::from_secs(5), deadline2),
                (a2, Duration::from_secs(2), deadline2),
            ]
        );

        // Real loopback TcpListener success on addr2 after injected AddrTimedOut on addr1.
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let loopback_addr = listener.local_addr().unwrap();
        let srv = thread::spawn(move || listener.accept().unwrap().0);
        let base3 = Instant::now();
        let deadline3 = base3 + Duration::from_secs(8);
        let mut seen_addrs = Vec::new();
        let stream = connect_addrs_with_deadline(
            &[a1, loopback_addr],
            deadline3,
            PER_ADDR_CONNECT_TIMEOUT,
            &cancel,
            epoch,
            Instant::now,
            |addr, timeout, dl, c, ep| {
                seen_addrs.push(addr);
                if addr == a1 {
                    Err(AddrConnectError::AddrTimedOut)
                } else {
                    connect_addr_cancellable(addr, timeout, dl, c, ep)
                }
            },
        )
        .unwrap();
        let _peer = srv.join().unwrap();
        assert_eq!(seen_addrs, vec![a1, loopback_addr]);
        assert_eq!(stream.peer_addr().unwrap(), loopback_addr);
    }

    #[test]
    fn overall_deadline_exhausted_stops_without_trying_remaining_addrs() {
        let a1 = test_addr(10, 443);
        let a2 = test_addr(11, 443);
        let a3 = test_addr(12, 443);
        let cancel = CancelSignal::new();
        let epoch = cancel.current_epoch();

        // AddrTimedOut right when clock reaches overall deadline -> stop immediately.
        let base = Instant::now();
        let deadline = base + Duration::from_secs(5);
        let clock = Cell::new(base);
        let mut tried = Vec::new();
        let err = connect_addrs_with_deadline::<(), _, _>(
            &[a1, a2, a3],
            deadline,
            PER_ADDR_CONNECT_TIMEOUT,
            &cancel,
            epoch,
            || clock.get(),
            |addr, _t, _dl, _c, _ep| {
                tried.push(addr);
                clock.set(deadline);
                Err(AddrConnectError::AddrTimedOut)
            },
        )
        .unwrap_err();
        assert_eq!(tried, vec![a1]);
        assert_eq!(err, BrainError::Timeout);
        assert_eq!(classify_key_test_brain_error(&err), key_test_code::TIMEOUT);

        // Explicit DeadlineExceeded -> stop immediately.
        let clock2 = Cell::new(base);
        let mut tried2 = Vec::new();
        let err2 = connect_addrs_with_deadline::<(), _, _>(
            &[a1, a2],
            deadline,
            PER_ADDR_CONNECT_TIMEOUT,
            &cancel,
            epoch,
            || clock2.get(),
            |addr, _t, _dl, _c, _ep| {
                tried2.push(addr);
                Err(AddrConnectError::DeadlineExceeded)
            },
        )
        .unwrap_err();
        assert_eq!(tried2, vec![a1]);
        assert_eq!(err2, BrainError::Timeout);
        assert_eq!(classify_key_test_brain_error(&err2), key_test_code::TIMEOUT);

        // Failed error after clock hits deadline -> next iteration sees expired deadline and stops with Timeout.
        let clock3 = Cell::new(base);
        let mut tried3 = Vec::new();
        let err3 = connect_addrs_with_deadline::<(), _, _>(
            &[a1, a2, a3],
            deadline,
            PER_ADDR_CONNECT_TIMEOUT,
            &cancel,
            epoch,
            || clock3.get(),
            |addr, _t, _dl, _c, _ep| {
                tried3.push(addr);
                clock3.set(deadline);
                Err(AddrConnectError::Failed(BrainError::Network(
                    "TCP connect failed: refused".to_string(),
                )))
            },
        )
        .unwrap_err();
        assert_eq!(tried3, vec![a1]);
        assert_eq!(err3, BrainError::Timeout);
        assert_eq!(classify_key_test_brain_error(&err3), key_test_code::TIMEOUT);
    }

    #[test]
    fn cancel_stops_loop_immediately_without_trying_remaining_addrs() {
        let a1 = test_addr(20, 443);
        let a2 = test_addr(21, 443);
        let base = Instant::now();
        let deadline = base + Duration::from_secs(12);

        // Pre-cancelled signal attempts zero addresses.
        let pre = CancelSignal::new();
        let pre_epoch = pre.current_epoch();
        pre.cancel_and_interrupt();
        let mut pre_tried = Vec::new();
        let pre_err = connect_addrs_with_deadline::<(), _, _>(
            &[a1, a2],
            deadline,
            PER_ADDR_CONNECT_TIMEOUT,
            &pre,
            pre_epoch,
            || base,
            |addr, _t, _dl, _c, _ep| {
                pre_tried.push(addr);
                Ok(())
            },
        )
        .unwrap_err();
        assert!(pre_tried.is_empty());
        assert_eq!(pre_err, BrainError::Cancelled);

        // Mid-attempt cancel on addr1 stops regardless of Cancelled / AddrTimedOut / Failed return.
        for kind in ["cancelled", "addr_timeout", "failed"] {
            let cancel = CancelSignal::new();
            let epoch = cancel.current_epoch();
            let mut tried = Vec::new();
            let err = connect_addrs_with_deadline::<(), _, _>(
                &[a1, a2],
                deadline,
                PER_ADDR_CONNECT_TIMEOUT,
                &cancel,
                epoch,
                || base,
                |addr, _t, _dl, c, _ep| {
                    tried.push(addr);
                    c.cancel_and_interrupt();
                    match kind {
                        "cancelled" => Err(AddrConnectError::Cancelled),
                        "addr_timeout" => Err(AddrConnectError::AddrTimedOut),
                        _ => Err(AddrConnectError::Failed(BrainError::Network(
                            "TCP connect failed: reset".to_string(),
                        ))),
                    }
                },
            )
            .unwrap_err();
            assert_eq!(tried, vec![a1], "case={kind}");
            assert_eq!(err, BrainError::Cancelled, "case={kind}");
        }
    }

    #[test]
    fn all_addrs_fail_produces_accurate_safe_classification() {
        let a1 = test_addr(30, 443);
        let a2 = test_addr(31, 443);
        let base = Instant::now();
        let deadline = base + Duration::from_secs(15);
        let cancel = CancelSignal::new();
        let epoch = cancel.current_epoch();
        let canary = "TCP connect failed: 203.0.113.9:443 refused CANARY_SECRET";

        // All AddrTimedOut within deadline -> TIMEOUT.
        let mut tried_to = Vec::new();
        let err_to = connect_addrs_with_deadline::<(), _, _>(
            &[a1, a2],
            deadline,
            PER_ADDR_CONNECT_TIMEOUT,
            &cancel,
            epoch,
            || base,
            |addr, _t, _dl, _c, _ep| {
                tried_to.push(addr);
                Err(AddrConnectError::AddrTimedOut)
            },
        )
        .unwrap_err();
        assert_eq!(tried_to, vec![a1, a2]);
        assert_eq!(err_to, BrainError::Timeout);
        assert_eq!(classify_key_test_brain_error(&err_to), key_test_code::TIMEOUT);

        // All Failed(TCP) -> TCP_CONNECT_ERROR with zero IP/canary leakage.
        let mut tried_net = Vec::new();
        let err_net = connect_addrs_with_deadline::<(), _, _>(
            &[a1, a2],
            deadline,
            PER_ADDR_CONNECT_TIMEOUT,
            &cancel,
            epoch,
            || base,
            |addr, _t, _dl, _c, _ep| {
                tried_net.push(addr);
                Err(AddrConnectError::Failed(BrainError::Network(
                    canary.to_string(),
                )))
            },
        )
        .unwrap_err();
        let code_net = classify_key_test_brain_error(&err_net);
        assert_eq!(tried_net, vec![a1, a2]);
        assert_eq!(code_net, key_test_code::TCP_CONNECT_ERROR);
        assert!(!code_net.contains("203.0.113.9"));
        assert!(!code_net.contains("CANARY_SECRET"));

        // Mixed [AddrTimedOut, Failed(TCP)] -> tries both, returns TCP_CONNECT_ERROR safely.
        let mut tried_mix1 = Vec::new();
        let err_mix1 = connect_addrs_with_deadline::<(), _, _>(
            &[a1, a2],
            deadline,
            PER_ADDR_CONNECT_TIMEOUT,
            &cancel,
            epoch,
            || base,
            |addr, _t, _dl, _c, _ep| {
                tried_mix1.push(addr);
                if addr == a1 {
                    Err(AddrConnectError::AddrTimedOut)
                } else {
                    Err(AddrConnectError::Failed(BrainError::Network(
                        canary.to_string(),
                    )))
                }
            },
        )
        .unwrap_err();
        let code_mix1 = classify_key_test_brain_error(&err_mix1);
        assert_eq!(tried_mix1, vec![a1, a2]);
        assert_eq!(code_mix1, key_test_code::TCP_CONNECT_ERROR);
        assert!(!code_mix1.contains("203.0.113.9"));
        assert!(!code_mix1.contains("CANARY_SECRET"));

        // Mixed [Failed(TCP), AddrTimedOut] -> tries both, returns TIMEOUT.
        let mut tried_mix2 = Vec::new();
        let err_mix2 = connect_addrs_with_deadline::<(), _, _>(
            &[a1, a2],
            deadline,
            PER_ADDR_CONNECT_TIMEOUT,
            &cancel,
            epoch,
            || base,
            |addr, _t, _dl, _c, _ep| {
                tried_mix2.push(addr);
                if addr == a1 {
                    Err(AddrConnectError::Failed(BrainError::Network(
                        canary.to_string(),
                    )))
                } else {
                    Err(AddrConnectError::AddrTimedOut)
                }
            },
        )
        .unwrap_err();
        assert_eq!(tried_mix2, vec![a1, a2]);
        assert_eq!(err_mix2, BrainError::Timeout);
        assert_eq!(classify_key_test_brain_error(&err_mix2), key_test_code::TIMEOUT);
    }

    #[test]
    fn connect_addr_cancellable_loopback_and_guards() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let srv = thread::spawn(move || listener.accept().unwrap().0);

        let cancel = CancelSignal::new();
        let epoch = cancel.current_epoch();
        let stream = connect_addr_cancellable(
            addr,
            Duration::from_secs(2),
            Instant::now() + Duration::from_secs(5),
            &cancel,
            epoch,
        )
        .unwrap();
        let _peer = srv.join().unwrap();
        assert_eq!(stream.peer_addr().unwrap(), addr);

        // Expired deadline guard.
        let expired = Instant::now();
        thread::sleep(Duration::from_millis(5));
        let exp_res = connect_addr_cancellable(
            addr,
            Duration::from_secs(2),
            expired,
            &cancel,
            epoch,
        );
        assert!(matches!(exp_res, Err(AddrConnectError::DeadlineExceeded)));

        // Pre-cancelled guard.
        cancel.cancel_and_interrupt();
        let cancel_res = connect_addr_cancellable(
            addr,
            Duration::from_secs(2),
            Instant::now() + Duration::from_secs(5),
            &cancel,
            epoch,
        );
        assert!(matches!(cancel_res, Err(AddrConnectError::Cancelled)));
    }
}
