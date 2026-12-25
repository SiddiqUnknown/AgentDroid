#[cfg(feature = "offline-test-provider")]
pub mod offline_fixture;
pub mod gemini_http;

use std::net::{Shutdown, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::Duration;

use serde_json::Value;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum ScrollDirection {
    Up,
    Down,
    Left,
    Right,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum GlobalNavAction {
    Back,
    Home,
    Recents,
    Notifications,
}

/// Resolved, validated single action returned to Android for execution.
/// Gesture trajectories (including Scroll) are computed and validated in Rust so Kotlin executes
/// the exact validated path without recomputing coordinates.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum AgentAction {
    Tap {
        x: i32,
        y: i32,
    },
    TapNode {
        node_id: String,
        x: i32,
        y: i32,
    },
    LongPress {
        x: i32,
        y: i32,
        duration_ms: u32,
    },
    Swipe {
        start_x: i32,
        start_y: i32,
        end_x: i32,
        end_y: i32,
        duration_ms: u32,
    },
    Scroll {
        direction: ScrollDirection,
        start_x: i32,
        start_y: i32,
        end_x: i32,
        end_y: i32,
        duration_ms: u32,
    },
    TypeText {
        text: String,
        node_id: Option<String>,
        target_x: Option<i32>,
        target_y: Option<i32>,
        sensitive_target: bool,
        submit: bool,
    },
    GlobalAction {
        action: GlobalNavAction,
    },
    OpenApp {
        package_name: String,
    },
    Wait {
        duration_ms: u32,
    },
    Done {
        summary: String,
    },
}

/// Raw typed tool call emitted by a BrainProvider before coordinate resolution & safety gating.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RawToolCall {
    Tap {
        x: i32,
        y: i32,
    },
    TapNode {
        node_id: String,
    },
    LongPress {
        x: i32,
        y: i32,
        duration_ms: u32,
    },
    Swipe {
        start_x: i32,
        start_y: i32,
        end_x: i32,
        end_y: i32,
        duration_ms: u32,
    },
    Scroll {
        direction: ScrollDirection,
        x: Option<i32>,
        y: Option<i32>,
        distance_px: Option<i32>,
    },
    TypeText {
        text: String,
        node_id: Option<String>,
        submit: bool,
    },
    GlobalAction {
        action: GlobalNavAction,
    },
    OpenApp {
        package_name: String,
    },
    Wait {
        duration_ms: u32,
    },
    Done {
        summary: String,
    },
}

impl RawToolCall {
    pub fn tool_name(&self) -> &'static str {
        match self {
            RawToolCall::Tap { .. } => "tap",
            RawToolCall::TapNode { .. } => "tap_node",
            RawToolCall::LongPress { .. } => "long_press",
            RawToolCall::Swipe { .. } => "swipe",
            RawToolCall::Scroll { .. } => "scroll",
            RawToolCall::TypeText { .. } => "type_text",
            RawToolCall::GlobalAction { .. } => "global_action",
            RawToolCall::OpenApp { .. } => "open_app",
            RawToolCall::Wait { .. } => "wait",
            RawToolCall::Done { .. } => "done",
        }
    }
}

/// Multi-turn conversation record preserving the exact model parts (including `thoughtSignature`
/// and wire `functionCall.id`) and the corresponding `functionResponse` payload.
#[derive(Debug, Clone)]
pub struct HistoryTurn {
    pub step_index: u32,
    pub call_id: Option<String>,
    pub tool_name: String,
    pub model_parts: Vec<Value>,
    pub thought_signature: Option<String>,
    pub function_response: Option<Value>,
}

#[derive(Debug, Clone)]
pub struct BrainRequest {
    pub model: String,
    pub api_key: String,
    pub command: String,
    pub step_index: u32,
    pub max_steps: u32,
    pub snapshot_id: u64,
    pub active_package: String,
    pub display_width: u32,
    pub display_height: u32,
    pub encoded_width: u32,
    pub encoded_height: u32,
    pub rotation_degrees: i32,
    pub pruned_tree_text: String,
    pub jpeg_bytes: Vec<u8>,
    pub history: Vec<HistoryTurn>,
    pub timeout: Duration,
}

#[derive(Debug, Clone)]
pub struct BrainDecision {
    pub tool_call: RawToolCall,
    pub call_id: Option<String>,
    pub model_parts: Vec<Value>,
    pub thought_signature: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ApiTestResult {
    pub ok: bool,
    pub http_status: u16,
    pub model: String,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BrainError {
    InvalidConfig(String),
    Network(String),
    Api { status: u16, message: String },
    InvalidToolResponse(String),
    Cancelled,
    Timeout,
}

/// Lock-free cancellation signal + active socket interruptor so `stop()` returns immediately
/// and aborts in-flight HTTP I/O without acquiring the main session mutex.
pub struct CancelSignal {
    epoch: AtomicU64,
    cancelled: AtomicBool,
    active_socket: Mutex<Option<TcpStream>>,
}

impl CancelSignal {
    pub fn new() -> Self {
        Self {
            epoch: AtomicU64::new(1),
            cancelled: AtomicBool::new(false),
            active_socket: Mutex::new(None),
        }
    }

    pub fn current_epoch(&self) -> u64 {
        self.epoch.load(Ordering::SeqCst)
    }

    pub fn is_cancelled_for(&self, expected_epoch: u64) -> bool {
        self.cancelled.load(Ordering::SeqCst) || self.epoch.load(Ordering::SeqCst) != expected_epoch
    }

    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Ordering::SeqCst)
    }

    pub fn reset_for_new_run(&self) -> u64 {
        self.cancelled.store(false, Ordering::SeqCst);
        self.clear_socket();
        self.epoch.fetch_add(1, Ordering::SeqCst) + 1
    }

    pub fn cancel_and_interrupt(&self) -> u64 {
        self.cancelled.store(true, Ordering::SeqCst);
        let next = self.epoch.fetch_add(1, Ordering::SeqCst) + 1;
        let sock = self
            .active_socket
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .take();
        if let Some(stream) = sock {
            let _ = stream.shutdown(Shutdown::Both);
        }
        next
    }

    pub fn register_socket(&self, stream: &TcpStream) {
        if let Ok(cloned) = stream.try_clone() {
            let mut guard = self
                .active_socket
                .lock()
                .unwrap_or_else(|p| p.into_inner());
            if self.cancelled.load(Ordering::SeqCst) {
                let _ = cloned.shutdown(Shutdown::Both);
                *guard = None;
            } else {
                *guard = Some(cloned);
            }
        }
    }

    pub fn clear_socket(&self) {
        let mut guard = self
            .active_socket
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        *guard = None;
    }

    pub fn has_active_socket(&self) -> bool {
        self.active_socket
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .is_some()
    }
}

impl Default for CancelSignal {
    fn default() -> Self {
        Self::new()
    }
}

/// Bounded, privacy-safe attempt metrics captured per provider call (no free text, URLs, or bodies).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct BrainAttemptMetrics {
    pub post_sent: bool,
    pub http_reply_received: bool,
    pub http_status: u16,
    pub timeout_stage: Option<&'static str>,
    pub elapsed_ms: u64,
    pub safe_error_code: Option<&'static str>,
}

pub trait BrainProvider: Send + Sync {
    fn decide(
        &self,
        req: &BrainRequest,
        cancel: &CancelSignal,
        expected_epoch: u64,
    ) -> Result<BrainDecision, BrainError>;

    /// Executes `decide` while returning bounded allowlisted transport/HTTP telemetry.
    fn decide_with_metrics(
        &self,
        req: &BrainRequest,
        cancel: &CancelSignal,
        expected_epoch: u64,
    ) -> (Result<BrainDecision, BrainError>, BrainAttemptMetrics) {
        let res = self.decide(req, cancel, expected_epoch);
        let mut metrics = BrainAttemptMetrics::default();
        if let Err(ref err) = res {
            metrics.safe_error_code = Some(match err {
                BrainError::InvalidConfig(_) => "INVALID_CONFIG",
                BrainError::Network(_) => "NETWORK_ERROR",
                BrainError::Api { status, .. } => {
                    metrics.http_status = *status;
                    match *status {
                        400 => "HTTP_400_INVALID_ARGUMENT",
                        401 => "HTTP_401_UNAUTHENTICATED",
                        403 => "HTTP_403_PERMISSION_DENIED",
                        404 => "HTTP_404_NOT_FOUND",
                        429 => "HTTP_429_RESOURCE_EXHAUSTED",
                        503 => "HTTP_503_UNAVAILABLE",
                        500..=599 => "HTTP_5XX_SERVER_ERROR",
                        _ => "HTTP_ERROR",
                    }
                }
                BrainError::InvalidToolResponse(_) => "TOOL_PARSE_ERR",
                BrainError::Timeout => "TIMEOUT",
                BrainError::Cancelled => "CANCELLED",
            });
        }
        (res, metrics)
    }

    /// Optional hard target-package restriction enforced across planning, confirmation, and
    /// live pre-execution verification (used by the isolated offline test provider).
    fn allowed_target_package(&self) -> Option<&'static str> {
        None
    }
}
