use std::io::{self, Read, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::{Arc, OnceLock};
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

const POLL_SLICE: Duration = Duration::from_millis(120);
const MAX_RESPONSE_BYTES: usize = 4 * 1024 * 1024;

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
            return Err(BrainError::InvalidConfig("API key is empty".to_string()));
        }
        let clean_model = validate_model_name(model)?;
        let endpoint = self.parse_and_validate_endpoint()?;

        let body = json!({
            "contents": [{
                "role": "user",
                "parts": [{ "text": "Reply with OK." }]
            }],
            "generationConfig": {
                "maxOutputTokens": 8,
                "temperature": 0.0
            }
        });
        let path = format!("{}/v1beta/models/{clean_model}:generateContent", endpoint.base_path);
        let cancel = CancelSignal::new();
        let epoch = cancel.current_epoch();
        let resp = self.post_json(&endpoint, &path, &key, &body, timeout, &cancel, epoch)?;

        if (200..300).contains(&resp.status) {
            Ok(ApiTestResult {
                ok: true,
                http_status: resp.status,
                model: clean_model.to_string(),
                message: "Gemini API key and model verified.".to_string(),
            })
        } else {
            Ok(ApiTestResult {
                ok: false,
                http_status: resp.status,
                model: clean_model.to_string(),
                message: sanitize_error_body(&resp.body, &key, resp.status),
            })
        }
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

        let stream = connect_with_deadline(&endpoint.host, endpoint.port, deadline, cancel, expected_epoch)?;
        let _ = stream.set_read_timeout(Some(POLL_SLICE));
        let _ = stream.set_write_timeout(Some(POLL_SLICE));
        cancel.register_socket(&stream);

        let result = if endpoint.use_tls {
            let tls_cfg = shared_tls_config();
            let server_name = ServerName::try_from(endpoint.host.clone()).map_err(|_| {
                BrainError::InvalidConfig("invalid TLS server hostname".to_string())
            })?;
            let conn = ClientConnection::new(tls_cfg, server_name)
                .map_err(|e| BrainError::Network(format!("TLS init failed: {e}")))?;
            let mut tls_stream = StreamOwned::new(conn, stream);
            exchange_http(&mut tls_stream, &raw_req, deadline, cancel, expected_epoch)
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
        // Echo back exact model parts, preserving `thoughtSignature` verbatim on the functionCall part.
        contents.push(json!({
            "role": "model",
            "parts": turn.model_parts
        }));
        if let Some(resp_obj) = &turn.function_response {
            contents.push(json!({
                "role": "function",
                "parts": [{
                    "functionResponse": {
                        "name": turn.tool_name,
                        "response": resp_obj
                    }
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
            "description": "Enter non-sensitive text into the focused or specified node.",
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
    let parts = root
        .get("candidates")
        .and_then(Value::as_array)
        .and_then(|c| c.first())
        .and_then(|c| c.get("content"))
        .and_then(|c| c.get("parts"))
        .and_then(Value::as_array)
        .ok_or_else(|| {
            BrainError::InvalidToolResponse("Gemini response missing candidates[0].content.parts".to_string())
        })?;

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

    let name = fc
        .get("name")
        .and_then(Value::as_str)
        .ok_or_else(|| BrainError::InvalidToolResponse("functionCall missing name".to_string()))?;
    let args = fc
        .get("args")
        .and_then(Value::as_object)
        .ok_or_else(|| BrainError::InvalidToolResponse("functionCall missing args object".to_string()))?;

    let tool_call = parse_strict_tool_call(name, args)?;

    Ok(BrainDecision {
        tool_call,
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

fn parse_i32_field(args: &serde_json::Map<String, Value>, key: &str) -> Result<i32, BrainError> {
    let val = args
        .get(key)
        .ok_or_else(|| BrainError::InvalidToolResponse(format!("missing integer arg `{key}`")))?;
    if let Some(n) = val.as_i64() {
        i32::try_from(n).map_err(|_| BrainError::InvalidToolResponse(format!("arg `{key}` out of range")))
    } else if let Some(f) = val.as_f64() {
        if f.is_finite() && f >= i32::MIN as f64 && f <= i32::MAX as f64 {
            Ok(f.round() as i32)
        } else {
            Err(BrainError::InvalidToolResponse(format!("arg `{key}` non-finite")))
        }
    } else {
        Err(BrainError::InvalidToolResponse(format!("arg `{key}` must be numeric")))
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
) -> Result<String, BrainError> {
    args.get(key)
        .and_then(Value::as_str)
        .map(ToString::to_string)
        .ok_or_else(|| BrainError::InvalidToolResponse(format!("missing string arg `{key}`")))
}

pub fn parse_strict_tool_call(
    name: &str,
    args: &serde_json::Map<String, Value>,
) -> Result<RawToolCall, BrainError> {
    match name {
        "tap" => Ok(RawToolCall::Tap {
            x: parse_i32_field(args, "x")?,
            y: parse_i32_field(args, "y")?,
        }),
        "tap_node" => {
            let node_id = parse_string_field(args, "node_id")?.trim().to_string();
            if !node_id.starts_with('#') || node_id.len() < 2 {
                return Err(BrainError::InvalidToolResponse(
                    "tap_node `node_id` must be compact #N format".to_string(),
                ));
            }
            Ok(RawToolCall::TapNode { node_id })
        }
        "long_press" => {
            let duration_ms = parse_opt_i32_field(args, "duration_ms")?
                .unwrap_or(800)
                .clamp(400, 3000) as u32;
            Ok(RawToolCall::LongPress {
                x: parse_i32_field(args, "x")?,
                y: parse_i32_field(args, "y")?,
                duration_ms,
            })
        }
        "swipe" => {
            let duration_ms = parse_opt_i32_field(args, "duration_ms")?
                .unwrap_or(350)
                .clamp(100, 2000) as u32;
            Ok(RawToolCall::Swipe {
                start_x: parse_i32_field(args, "start_x")?,
                start_y: parse_i32_field(args, "start_y")?,
                end_x: parse_i32_field(args, "end_x")?,
                end_y: parse_i32_field(args, "end_y")?,
                duration_ms,
            })
        }
        "scroll" => {
            let dir_str = parse_string_field(args, "direction")?.to_ascii_lowercase();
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
            Ok(RawToolCall::Scroll {
                direction,
                x: parse_opt_i32_field(args, "x")?,
                y: parse_opt_i32_field(args, "y")?,
                distance_px: parse_opt_i32_field(args, "distance_px")?,
            })
        }
        "type_text" => {
            let text = parse_string_field(args, "text")?;
            let node_id = args
                .get("node_id")
                .and_then(Value::as_str)
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());
            Ok(RawToolCall::TypeText { text, node_id })
        }
        "global_action" => {
            let act_str = parse_string_field(args, "action")?.to_ascii_lowercase();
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
            let package_name = parse_string_field(args, "package_name")?.trim().to_string();
            if package_name.is_empty()
                || package_name.len() > 160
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
            let duration_ms = parse_i32_field(args, "duration_ms")?.clamp(100, 5000) as u32;
            Ok(RawToolCall::Wait { duration_ms })
        }
        "done" => Ok(RawToolCall::Done {
            summary: parse_string_field(args, "summary")?,
        }),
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

fn connect_with_deadline(
    host: &str,
    port: u16,
    deadline: Instant,
    cancel: &CancelSignal,
    expected_epoch: u64,
) -> Result<TcpStream, BrainError> {
    check_cancel_or_timeout(cancel, expected_epoch, deadline)?;
    let addrs: Vec<SocketAddr> = (host, port)
        .to_socket_addrs()
        .map_err(|e| BrainError::Network(format!("DNS resolution failed: {e}")))?
        .collect();
    if addrs.is_empty() {
        return Err(BrainError::Network("no addresses resolved for host".to_string()));
    }

    let mut last_err = None;
    for addr in addrs {
        check_cancel_or_timeout(cancel, expected_epoch, deadline)?;
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err(BrainError::Timeout);
        }
        match TcpStream::connect_timeout(&addr, remaining.min(Duration::from_secs(5))) {
            Ok(stream) => return Ok(stream),
            Err(e) => last_err = Some(e),
        }
    }
    Err(BrainError::Network(format!(
        "TCP connect failed: {}",
        last_err.map(|e| e.to_string()).unwrap_or_else(|| "unknown".to_string())
    )))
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
            Ok(0) => return Err(BrainError::Network("socket closed while writing request".to_string())),
            Ok(n) => written += n,
            Err(e) if is_timeout_or_wouldblock(&e) => continue,
            Err(e) => {
                if cancel.is_cancelled_for(expected_epoch) {
                    return Err(BrainError::Cancelled);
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
                    return Err(BrainError::Network("HTTP response exceeded 4 MiB limit".to_string()));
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
            return Err(BrainError::Network("truncated chunked HTTP body".to_string()));
        }
        out.extend_from_slice(&input[..chunk_len]);
        input = &input[chunk_len..];
        if input.starts_with(b"\r\n") {
            input = &input[2..];
        }
    }
    Ok(out)
}

fn sanitize_error_body(body: &[u8], api_key: &str, status: u16) -> String {
    let mut msg = if let Ok(v) = serde_json::from_slice::<Value>(body) {
        v.get("error")
            .and_then(|e| e.get("message"))
            .and_then(Value::as_str)
            .map(ToString::to_string)
            .unwrap_or_else(|| format!("HTTP {status} from Gemini API"))
    } else {
        format!("HTTP {status} from Gemini API")
    };
    if !api_key.is_empty() {
        msg = msg.replace(api_key, "[REDACTED_KEY]");
    }
    if msg.len() > 240 {
        msg.truncate(240);
    }
    msg
}
