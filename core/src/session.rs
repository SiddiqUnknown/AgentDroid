use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::json;
use thiserror::Error;
use zeroize::{Zeroize, Zeroizing};

use crate::brain::gemini_http::{
    session_diag_code, validate_model_name, GeminiHttpBrain, DEFAULT_GEMINI_MODEL,
};
use crate::brain::{
    AgentAction, BrainError, BrainProvider, BrainRequest, CancelSignal, HistoryTurn, RawToolCall,
    ScrollDirection,
};
use crate::frame::{
    self, ContentLuminanceAssessment, FrameDarkKind, FrameGeometry, DEFAULT_JPEG_QUALITY,
};
use crate::safety::{
    build_action_target_binding, capture_trajectory_anchors, enforce_allowed_target_package,
    evaluate_action_with_geometry, generate_confirm_id, verify_action_binding_against_live,
    verify_pending_against_latest_with_geometry, ActionTargetBinding, ConfirmationRequest,
    PendingConfirmation, SafetyDecision, TargetFingerprint, TrajectoryAnchor,
    DEFAULT_CONFIRM_TTL_MS,
};
use crate::tree::{
    infer_verified_meta_for_test_nodes, truncate_utf8_bytes, RawUiNode, UiRect, UiSnapshot,
    UiTreeMeta, DEFAULT_SELF_PACKAGE,
};

pub const DEFAULT_MAX_STEPS: u32 = 20;
pub const MIN_MAX_STEPS: u32 = 1;
pub const MAX_MAX_STEPS: u32 = 100;
pub const DEFAULT_STEP_TIMEOUT_MS: u64 = 40_000;
pub const DEFAULT_MAX_SESSION_DURATION_MS: u64 = 300_000;
const MAX_HISTORY_TURNS: usize = 16;
const MAX_HISTORY_BYTES: usize = 64 * 1024;
const MAX_REPORT_MSG_BYTES: usize = 512;
const MAX_CONSECUTIVE_UNREPORTED_SKIPS: u32 = 2;
const MAX_TOTAL_IDLE_SKIPS: u32 = 24;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SessionConfig {
    pub model: String,
    pub max_steps: u32,
    pub step_timeout_ms: u64,
    pub app_package: String,
    pub consent_granted: bool,
    pub confirm_ttl_ms: u64,
    pub max_session_duration_ms: u64,
}

impl Default for SessionConfig {
    fn default() -> Self {
        Self {
            model: DEFAULT_GEMINI_MODEL.to_string(),
            max_steps: DEFAULT_MAX_STEPS,
            step_timeout_ms: DEFAULT_STEP_TIMEOUT_MS,
            app_package: DEFAULT_SELF_PACKAGE.to_string(),
            consent_granted: true,
            confirm_ttl_ms: DEFAULT_CONFIRM_TTL_MS,
            max_session_duration_ms: DEFAULT_MAX_SESSION_DURATION_MS,
        }
    }
}

/// Privacy-safe frame status enum recorded on each `step()` outcome for local diagnostics.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum StepFrameStatus {
    None,
    Ok,
    EmptyAlpha,
    WholeDark,
    InteriorDark,
    Cropped,
    InsuffArea,
    DarkContent,
    DisplayMismatch,
    StaleProvenance,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum AgentState {
    Idle,
    Listening,
    Thinking,
    Acting,
    WaitingConfirm { summary: String },
    Paused,
    Stopped,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum StepOutcome {
    ExecuteAction {
        action_id: String,
        action: AgentAction,
        target: ActionTargetBinding,
    },
    NeedsConfirmation {
        confirmation: ConfirmationRequest,
    },
    SkipUnchanged {
        reason: String,
    },
    Paused {
        reason: String,
    },
    Done {
        summary: String,
    },
    Stopped,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum ResolveOutcome {
    Approved {
        action_id: String,
        action: AgentAction,
        target: ActionTargetBinding,
    },
    Denied,
    RejectedStale {
        reason: String,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SessionDiagnosticsSnapshot {
    pub session_id: u64,
    pub step_attempts: u32,
    pub posts_sent: u32,
    pub http_replies_received: u32,
    pub last_http_status: u16,
    pub last_timeout_stage: String,
    pub last_elapsed_ms: u64,
    pub last_error_code: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct LiveFrameSnapshot {
    pub jpeg_bytes: Vec<u8>,
    pub pruned_tree_text: String,
    pub active_package: String,
    pub display_width: u32,
    pub display_height: u32,
    pub rotation_degrees: i32,
    pub unchanged: bool,
    pub protected_reason: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ActionExecutionResult {
    pub success: bool,
    pub message: String,
}

#[derive(Debug, Error, Clone, PartialEq, Eq, uniffi::Error)]
pub enum AgentError {
    #[error("invalid configuration: {msg}")]
    InvalidConfig { msg: String },
    #[error("explicit privacy consent is required before starting a session")]
    ConsentRequired,
    #[error("invalid session state: {msg}")]
    InvalidState { msg: String },
    #[error("frame {frame_id} not found for session")]
    FrameNotFound { frame_id: u64 },
    #[error("frame error: {msg}")]
    FrameInvalid { msg: String },
    #[error("network error: {msg}")]
    NetworkError { msg: String },
    #[error("Gemini API error ({status}): {msg}")]
    ApiError { status: u16, msg: String },
    #[error("operation cancelled")]
    Cancelled,
    #[error("step timed out")]
    Timeout,
    #[error("loop detected: {msg}")]
    LoopDetected { msg: String },
    #[error("safety policy blocked action: {msg}")]
    SafetyBlocked { msg: String },
    #[error("stale or invalid confirmation: {msg}")]
    StaleConfirmation { msg: String },
    #[error("invalid model tool response: {msg}")]
    InvalidToolResponse { msg: String },
}

#[derive(Debug, Clone)]
struct PendingAction {
    action_id: String,
    call_id: Option<String>,
    tool_name: String,
    step_index: u32,
    model_parts: Vec<serde_json::Value>,
    thought_signature: Option<String>,
    action: AgentAction,
    target_binding: ActionTargetBinding,
    trajectory_anchors: Vec<TrajectoryAnchor>,
    confirmed_risk_category: Option<String>,
    confirmed_fingerprint: Option<TargetFingerprint>,
}

struct SessionInner {
    config: SessionConfig,
    api_key: Zeroizing<String>,
    state: AgentState,
    epoch: u64,
    command: String,
    step_count: u32,
    session_started_at: Option<Instant>,
    consecutive_skips: u32,
    total_idle_skips: u32,
    pending_result_for_model: bool,
    next_snapshot_id: u64,
    next_action_seq: u64,
    hud_bounds: Option<UiRect>,
    last_frame_hash: Option<u64>,
    last_tree_hash: Option<u64>,
    latest_geometry: Option<FrameGeometry>,
    latest_snapshot: Option<UiSnapshot>,
    pending_confirm: Option<PendingConfirmation>,
    pending_confirm_turn: Option<PendingAction>,
    pending_action: Option<PendingAction>,
    history: Vec<HistoryTurn>,
    recent_action_keys: Vec<String>,
    last_stop_code: String,
    last_frame_status: StepFrameStatus,
    last_pruned_node_count: u32,
    posts_sent: u32,
    http_replies_received: u32,
    last_http_status: u16,
    last_timeout_stage: &'static str,
    last_elapsed_ms: u64,
    last_error_code: &'static str,
}

impl SessionInner {
    fn purge_sensitive_state(&mut self, session_id: u64, new_epoch: u64) {
        self.api_key.zeroize();
        self.command.zeroize();
        self.command.clear();
        self.pending_confirm = None;
        self.pending_confirm_turn = None;
        self.pending_action = None;
        self.latest_snapshot = None;
        self.latest_geometry = None;
        self.history.clear();
        self.recent_action_keys.clear();
        self.last_frame_hash = None;
        self.last_tree_hash = None;
        self.pending_result_for_model = false;
        self.consecutive_skips = 0;
        frame::mark_session_stopped(session_id, new_epoch);
    }

    fn is_session_budget_expired(&self) -> bool {
        self.session_started_at.is_some_and(|start| {
            start.elapsed() >= Duration::from_millis(self.config.max_session_duration_ms)
        })
    }
}

static NEXT_SESSION_ID: AtomicU64 = AtomicU64::new(1);

pub struct SessionCore {
    session_id: u64,
    brain: Arc<dyn BrainProvider>,
    cancel: Arc<CancelSignal>,
    inner: Mutex<SessionInner>,
}

impl Drop for SessionCore {
    fn drop(&mut self) {
        let new_epoch = self.cancel.cancel_and_interrupt();
        frame::mark_session_stopped(self.session_id, new_epoch);
        if let Ok(mut guard) = self.inner.lock() {
            guard.purge_sensitive_state(self.session_id, new_epoch);
        }
        frame::unregister_session(self.session_id);
    }
}

impl SessionCore {
    pub fn new(config: SessionConfig, api_key: String) -> Result<Self, AgentError> {
        Self::with_provider(config, api_key, Arc::new(GeminiHttpBrain::new()))
    }

    pub fn with_provider(
        mut config: SessionConfig,
        api_key: String,
        brain: Arc<dyn BrainProvider>,
    ) -> Result<Self, AgentError> {
        if !config.consent_granted {
            return Err(AgentError::ConsentRequired);
        }
        let trimmed_key = api_key.trim().to_string();
        if trimmed_key.is_empty() {
            return Err(AgentError::InvalidConfig {
                msg: "API key must not be empty".to_string(),
            });
        }
        if config.model.trim().is_empty() {
            config.model = DEFAULT_GEMINI_MODEL.to_string();
        }
        validate_model_name(&config.model).map_err(|e| AgentError::InvalidConfig {
            msg: format!("{e:?}"),
        })?;
        if config.max_steps < MIN_MAX_STEPS || config.max_steps > MAX_MAX_STEPS {
            return Err(AgentError::InvalidConfig {
                msg: format!(
                    "max_steps must be between {MIN_MAX_STEPS} and {MAX_MAX_STEPS}, got {}",
                    config.max_steps
                ),
            });
        }
        if config.step_timeout_ms == 0 {
            config.step_timeout_ms = DEFAULT_STEP_TIMEOUT_MS;
        }
        config.step_timeout_ms = config.step_timeout_ms.clamp(200, 120_000);
        if config.confirm_ttl_ms == 0 {
            config.confirm_ttl_ms = DEFAULT_CONFIRM_TTL_MS;
        }
        config.confirm_ttl_ms = config.confirm_ttl_ms.clamp(20, 120_000);
        if config.max_session_duration_ms == 0 {
            config.max_session_duration_ms = DEFAULT_MAX_SESSION_DURATION_MS;
        }
        config.max_session_duration_ms = config.max_session_duration_ms.clamp(50, 1_800_000);
        if config.app_package.trim().is_empty() {
            config.app_package = DEFAULT_SELF_PACKAGE.to_string();
        }

        let session_id = NEXT_SESSION_ID.fetch_add(1, Ordering::SeqCst);
        let cancel = Arc::new(CancelSignal::new());
        let epoch = cancel.current_epoch();

        Ok(Self {
            session_id,
            brain,
            cancel,
            inner: Mutex::new(SessionInner {
                config,
                api_key: Zeroizing::new(trimmed_key),
                state: AgentState::Idle,
                epoch,
                command: String::new(),
                step_count: 0,
                session_started_at: None,
                consecutive_skips: 0,
                total_idle_skips: 0,
                pending_result_for_model: false,
                next_snapshot_id: 1,
                next_action_seq: 1,
                hud_bounds: None,
                last_frame_hash: None,
                last_tree_hash: None,
                latest_geometry: None,
                latest_snapshot: None,
                pending_confirm: None,
                pending_confirm_turn: None,
                pending_action: None,
                history: Vec::new(),
                recent_action_keys: Vec::new(),
                last_stop_code: String::new(),
                last_frame_status: StepFrameStatus::None,
                last_pruned_node_count: 0,
                posts_sent: 0,
                http_replies_received: 0,
                last_http_status: 0,
                last_timeout_stage: "",
                last_elapsed_ms: 0,
                last_error_code: "",
            }),
        })
    }

    pub fn session_id(&self) -> u64 {
        self.session_id
    }

    pub fn current_epoch(&self) -> u64 {
        self.cancel.current_epoch()
    }

    pub fn state(&self) -> AgentState {
        self.inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .state
            .clone()
    }

    pub fn last_stop_code(&self) -> String {
        self.inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .last_stop_code
            .clone()
    }

    pub fn last_frame_status(&self) -> StepFrameStatus {
        self.inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .last_frame_status
    }

    pub fn last_pruned_node_count(&self) -> u32 {
        self.inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .last_pruned_node_count
    }

    pub fn diagnostics_snapshot(&self) -> SessionDiagnosticsSnapshot {
        let inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        SessionDiagnosticsSnapshot {
            session_id: self.session_id,
            step_attempts: inner.step_count,
            posts_sent: inner.posts_sent,
            http_replies_received: inner.http_replies_received,
            last_http_status: inner.last_http_status,
            last_timeout_stage: inner.last_timeout_stage.to_string(),
            last_elapsed_ms: inner.last_elapsed_ms,
            last_error_code: inner.last_error_code.to_string(),
        }
    }

    pub fn set_hud_bounds(&self, bounds: Option<UiRect>) {
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        inner.hud_bounds = bounds;
    }

    pub fn start(&self, command: String) -> Result<AgentState, AgentError> {
        let trimmed = truncate_utf8_bytes(command.trim(), 512);
        if trimmed.is_empty() {
            return Err(AgentError::InvalidConfig {
                msg: "command must not be empty".to_string(),
            });
        }
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if inner.state != AgentState::Idle {
            return Err(AgentError::InvalidState {
                msg: format!("start() requires Idle state, found {:?}", inner.state),
            });
        }
        if inner.api_key.is_empty() {
            return Err(AgentError::InvalidState {
                msg: "session secret already cleared; construct a new Session".to_string(),
            });
        }
        let new_epoch = self.cancel.reset_for_new_run();
        inner.epoch = new_epoch;
        inner.command = trimmed;
        inner.step_count = 0;
        inner.session_started_at = Some(Instant::now());
        inner.consecutive_skips = 0;
        inner.total_idle_skips = 0;
        inner.pending_result_for_model = false;
        inner.last_frame_hash = None;
        inner.last_tree_hash = None;
        inner.latest_geometry = None;
        inner.pending_confirm = None;
        inner.pending_confirm_turn = None;
        inner.pending_action = None;
        inner.history.clear();
        inner.recent_action_keys.clear();
        inner.last_stop_code.clear();
        inner.last_frame_status = StepFrameStatus::None;
        inner.last_pruned_node_count = 0;
        inner.posts_sent = 0;
        inner.http_replies_received = 0;
        inner.last_http_status = 0;
        inner.last_timeout_stage = "";
        inner.last_elapsed_ms = 0;
        inner.last_error_code = "";
        inner.state = AgentState::Listening;
        frame::register_session_epoch(self.session_id, new_epoch);
        Ok(inner.state.clone())
    }

    pub fn resume(&self) -> Result<AgentState, AgentError> {
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if inner.state != AgentState::Paused {
            return Err(AgentError::InvalidState {
                msg: format!("resume() requires Paused state, found {:?}", inner.state),
            });
        }
        if self.cancel.is_cancelled() || inner.api_key.is_empty() {
            return Err(AgentError::InvalidState {
                msg: "cannot resume a stopped session".to_string(),
            });
        }
        if inner.is_session_budget_expired() {
            let new_epoch = self.cancel.cancel_and_interrupt();
            inner.epoch = new_epoch;
            inner.last_stop_code = "BUDGET_DURATION".to_string();
            inner.state = AgentState::Stopped;
            inner.purge_sensitive_state(self.session_id, new_epoch);
            return Err(AgentError::InvalidState {
                msg: "Session maximum duration exceeded; cannot resume".to_string(),
            });
        }
        if inner.step_count >= inner.config.max_steps {
            let new_epoch = self.cancel.cancel_and_interrupt();
            inner.epoch = new_epoch;
            inner.last_stop_code = "BUDGET_STEPS".to_string();
            inner.state = AgentState::Stopped;
            inner.purge_sensitive_state(self.session_id, new_epoch);
            return Err(AgentError::InvalidState {
                msg: format!(
                    "Hard max_steps limit ({}) reached; cannot resume session.",
                    inner.config.max_steps
                ),
            });
        }
        inner.last_frame_hash = None;
        inner.last_tree_hash = None;
        inner.consecutive_skips = 0;
        inner.state = AgentState::Listening;
        Ok(inner.state.clone())
    }

    /// Updates the latest UI snapshot (e.g., right before `resolve()` on user confirmation tap)
    /// without starting an HTTP call.
    pub fn refresh_snapshot(&self, nodes: Vec<RawUiNode>) {
        let self_pkg = self
            .inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .config
            .app_package
            .clone();
        let meta = infer_verified_meta_for_test_nodes(&nodes, &self_pkg);
        self.refresh_snapshot_with_meta(nodes, meta);
    }

    pub fn refresh_snapshot_with_meta(&self, nodes: Vec<RawUiNode>, meta: UiTreeMeta) {
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if inner.state == AgentState::Stopped {
            return;
        }
        let snap_id = inner.next_snapshot_id;
        inner.next_snapshot_id += 1;
        let snapshot = UiSnapshot::build_with_meta(
            snap_id,
            nodes,
            &inner.config.app_package,
            inner.hud_bounds,
            meta,
        );
        inner.latest_snapshot = Some(snapshot);
    }

    /// Cancels any pending confirmation when display rotation/resize/visibility changes geometry,
    /// clears stale frame/geometry caches, and returns the resulting state so the Android worker
    /// can deterministically schedule exactly one next step (or stop cleanly).
    pub fn notify_geometry_changed(&self, reason: String) -> AgentState {
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if inner.state == AgentState::Stopped || self.cancel.is_cancelled() {
            return AgentState::Stopped;
        }
        if let Some(_pending) = inner.pending_confirm.take() {
            if let Some(turn) = inner.pending_confirm_turn.take() {
                push_history_turn(
                    &mut inner.history,
                    turn,
                    json!({
                        "status": "cancelled_geometry_changed",
                        "message": truncate_utf8_bytes(&reason, MAX_REPORT_MSG_BYTES)
                    }),
                );
                inner.pending_result_for_model = true;
            }
            if matches!(inner.state, AgentState::WaitingConfirm { .. }) {
                inner.state = AgentState::Listening;
            }
        }
        if let Some(pending_act) = inner.pending_action.take() {
            push_history_turn(
                &mut inner.history,
                pending_act,
                json!({
                    "status": "cancelled_geometry_changed",
                    "message": truncate_utf8_bytes(&reason, MAX_REPORT_MSG_BYTES)
                }),
            );
            inner.pending_result_for_model = true;
            if inner.state == AgentState::Acting {
                inner.state = AgentState::Listening;
            }
        }
        inner.latest_geometry = None;
        inner.last_frame_hash = None;
        inner.last_tree_hash = None;
        frame::clear_session_frame(self.session_id);
        inner.state.clone()
    }

    /// Runs a single agent turn with inferred test `UiTreeMeta` (Rust host test convenience).
    /// Android UniFFI callers ALWAYS use `step_with_meta` with explicit verified metadata.
    pub fn step(&self, frame_id: u64, nodes: Vec<RawUiNode>) -> Result<StepOutcome, AgentError> {
        let self_pkg = self
            .inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .config
            .app_package
            .clone();
        let meta = infer_verified_meta_for_test_nodes(&nodes, &self_pkg);
        self.step_with_meta(frame_id, nodes, meta)
    }

    /// Runs a single agent turn. NEVER holds the main session mutex across luminance evaluation,
    /// JPEG encoding, or HTTP I/O so `stop()` always returns immediately and cancels pending work.
    pub fn step_with_meta(
        &self,
        frame_id: u64,
        nodes: Vec<RawUiNode>,
        meta: UiTreeMeta,
    ) -> Result<StepOutcome, AgentError> {
        // Phase 1: lock briefly, validate state/budgets/provenance, build snapshot, extract inputs.
        struct PreparedStep {
            epoch: u64,
            frame: Arc<frame::SessionFrame>,
            snapshot: UiSnapshot,
            hud_bounds: Option<UiRect>,
            model: String,
            api_key: String,
            command: String,
            max_steps: u32,
            history: Vec<HistoryTurn>,
            timeout: Duration,
        }

        let prepared = {
            let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
            if inner.state == AgentState::Stopped || self.cancel.is_cancelled() {
                return Ok(StepOutcome::Stopped);
            }
            if inner.state != AgentState::Listening {
                return Err(AgentError::InvalidState {
                    msg: format!("step() requires Listening state, found {:?}", inner.state),
                });
            }

            // Monotonic total session duration budget.
            if inner.is_session_budget_expired() {
                let new_epoch = self.cancel.cancel_and_interrupt();
                inner.epoch = new_epoch;
                inner.last_stop_code = "BUDGET_DURATION".to_string();
                inner.state = AgentState::Stopped;
                inner.purge_sensitive_state(self.session_id, new_epoch);
                return Ok(StepOutcome::Stopped);
            }

            // Hard cap on provider attempts & steps per session (no bonus steps on Resume).
            if inner.step_count >= inner.config.max_steps {
                let new_epoch = self.cancel.cancel_and_interrupt();
                inner.epoch = new_epoch;
                inner.last_stop_code = "BUDGET_STEPS".to_string();
                inner.state = AgentState::Stopped;
                inner.purge_sensitive_state(self.session_id, new_epoch);
                return Ok(StepOutcome::Stopped);
            }

            inner.last_frame_status = StepFrameStatus::None;
            inner.last_pruned_node_count = 0;
            inner.last_http_status = 0;
            inner.last_timeout_stage = "";
            inner.last_elapsed_ms = 0;
            inner.last_error_code = "";

            let Some(frame) = frame::get_session_frame(self.session_id, frame_id) else {
                inner.last_error_code = session_diag_code::FRAME_INVALID;
                return Err(AgentError::FrameNotFound { frame_id });
            };

            // Priority 1: PROTECTED checks ALWAYS take precedence over geometry/display/provenance errors.
            if frame.is_black_or_secure {
                inner.state = AgentState::Paused;
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                let (status, reason) = match frame.dark_kind {
                    FrameDarkKind::EmptyAlpha => (
                        StepFrameStatus::EmptyAlpha,
                        "STEP:PROT_EMPTY_FRAME Empty or transparent frame received; pausing fail-closed."
                            .to_string(),
                    ),
                    FrameDarkKind::WholeDark => (
                        StepFrameStatus::WholeDark,
                        "STEP:PROT_SECURE_DARK Dark or blank frame detected; pausing fail-closed."
                            .to_string(),
                    ),
                    FrameDarkKind::InteriorDark | FrameDarkKind::None => (
                        StepFrameStatus::InteriorDark,
                        "STEP:PROT_SECURE_DARK Dark or blank application content region detected; pausing fail-closed."
                            .to_string(),
                    ),
                };
                inner.last_frame_status = status;
                return Ok(StepOutcome::Paused { reason });
            }

            let snapshot_id = inner.next_snapshot_id;
            inner.next_snapshot_id += 1;
            let meta_display_id = meta.active_display_id;
            let meta_frame_gen = meta.frame_generation;
            let meta_frame_ts = meta.frame_timestamp_ns;
            let snapshot = UiSnapshot::build_with_meta(
                snapshot_id,
                nodes,
                &inner.config.app_package,
                inner.hud_bounds,
                meta,
            );
            inner.last_pruned_node_count = snapshot.pruned.len().min(u32::MAX as usize) as u32;
            inner.last_frame_status = if frame.geometry.single_app_cropped {
                StepFrameStatus::Cropped
            } else {
                StepFrameStatus::Ok
            };

            if let Some(ref reason) = snapshot.protected_reason {
                if reason.starts_with("STEP:PROT_") {
                    inner.state = AgentState::Paused;
                    inner.last_frame_hash = None;
                    inner.last_tree_hash = None;
                    return Ok(StepOutcome::Paused {
                        reason: reason.clone(),
                    });
                }
            }

            if frame.geometry.single_app_cropped {
                inner.state = AgentState::Paused;
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                inner.last_frame_status = StepFrameStatus::Cropped;
                return Ok(StepOutcome::Paused {
                    reason: "STEP:GEOM_UNVERIFIED Partial or unverified capture geometry; pausing fail-closed."
                        .to_string(),
                });
            }

            // Strict frame <-> tree display & producer provenance binding.
            if meta_display_id != frame.geometry.display_id {
                inner.state = AgentState::Paused;
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                inner.last_frame_status = StepFrameStatus::DisplayMismatch;
                return Ok(StepOutcome::Paused {
                    reason: "STEP:DISP_MISMATCH Active window display does not match captured display; pausing fail-closed."
                        .to_string(),
                });
            }
            if frame.frame_generation > 0 || meta_frame_gen > 0 {
                if frame.frame_generation != meta_frame_gen
                    || frame.frame_timestamp_ns != meta_frame_ts
                    || frame.frame_timestamp_ns <= 0
                {
                    inner.state = AgentState::Paused;
                    inner.last_frame_hash = None;
                    inner.last_tree_hash = None;
                    inner.last_frame_status = StepFrameStatus::StaleProvenance;
                    return Ok(StepOutcome::Paused {
                        reason: "STEP:FRAME_STALE Frame generation or timestamp provenance mismatch; pausing fail-closed."
                            .to_string(),
                    });
                }
            }

            // Fail-closed pause on remaining enumeration/invalid-window/truncation reasons.
            if let Some(ref reason) = snapshot.protected_reason {
                inner.state = AgentState::Paused;
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                return Ok(StepOutcome::Paused {
                    reason: ensure_step_code_prefix(reason.clone()),
                });
            }

            inner.latest_snapshot = Some(snapshot.clone());
            inner.latest_geometry = Some(frame.geometry.clone());

            // Fast diff skip ONLY when BOTH frame pixels AND pruned UI tree are unchanged,
            // bounded so pending action results (e.g. Wait -> Done) are forwarded to Gemini
            // instead of skipping indefinitely. Local skips do NOT consume max_steps.
            let unchanged = inner.last_frame_hash == Some(frame.frame_hash)
                && inner.last_tree_hash == Some(snapshot.tree_hash);
            if unchanged {
                let must_flush_result = inner.pending_result_for_model
                    && inner.consecutive_skips >= MAX_CONSECUTIVE_UNREPORTED_SKIPS;
                if !must_flush_result {
                    inner.consecutive_skips = inner.consecutive_skips.saturating_add(1);
                    inner.total_idle_skips = inner.total_idle_skips.saturating_add(1);
                    if inner.total_idle_skips > MAX_TOTAL_IDLE_SKIPS {
                        let new_epoch = self.cancel.cancel_and_interrupt();
                        inner.epoch = new_epoch;
                        inner.last_stop_code = "BUDGET_IDLE".to_string();
                        inner.state = AgentState::Stopped;
                        inner.purge_sensitive_state(self.session_id, new_epoch);
                        return Ok(StepOutcome::Stopped);
                    }
                    return Ok(StepOutcome::SkipUnchanged {
                        reason: "Frame and UI tree unchanged since previous step".to_string(),
                    });
                }
            }

            inner.consecutive_skips = 0;
            inner.pending_result_for_model = false;

            let epoch = inner.epoch;
            inner.state = AgentState::Thinking;
            PreparedStep {
                epoch,
                frame,
                snapshot,
                hud_bounds: inner.hud_bounds,
                model: inner.config.model.clone(),
                api_key: (*inner.api_key).clone(),
                command: inner.command.clone(),
                max_steps: inner.config.max_steps,
                history: inner.history.clone(),
                timeout: Duration::from_millis(inner.config.step_timeout_ms),
            }
        };

        // Phase 2a: Assess unmasked app luminance/area, encode masked JPEG, and pack prompt
        // OUTSIDE the main session mutex so `stop()` is never blocked!
        if self.cancel.is_cancelled_for(prepared.epoch) {
            return Ok(StepOutcome::Stopped);
        }

        let lum_assessment = prepared.frame.assess_app_content_excluding_overlays(
            prepared.snapshot.active_window_bounds,
            &prepared.snapshot.sensitive_rects,
            prepared.hud_bounds,
        );
        if !matches!(lum_assessment, ContentLuminanceAssessment::VisibleContent) {
            let (frame_status, reason) = match lum_assessment {
                ContentLuminanceAssessment::InsufficientUnmaskedArea { .. } => (
                    StepFrameStatus::InsuffArea,
                    "STEP:PROT_INSUFF_AREA Insufficient unmasked application area after excluding overlays/chrome; pausing fail-closed."
                        .to_string(),
                ),
                ContentLuminanceAssessment::DarkOrProtectedContent { .. } => (
                    StepFrameStatus::DarkContent,
                    "STEP:PROT_SECURE_DARK Application content is dark/blank after excluding overlays/chrome; pausing fail-closed."
                        .to_string(),
                ),
                ContentLuminanceAssessment::VisibleContent => unreachable!(),
            };
            let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
            if inner.epoch != prepared.epoch
                || self.cancel.is_cancelled_for(prepared.epoch)
                || inner.state != AgentState::Thinking
            {
                return Ok(StepOutcome::Stopped);
            }
            inner.state = AgentState::Paused;
            inner.last_frame_status = frame_status;
            inner.last_frame_hash = None;
            inner.last_tree_hash = None;
            return Ok(StepOutcome::Paused { reason });
        }

        if self.cancel.is_cancelled_for(prepared.epoch) {
            return Ok(StepOutcome::Stopped);
        }

        let jpeg_res = prepared.frame.encode_masked_jpeg(
            &prepared.snapshot.sensitive_rects,
            prepared.hud_bounds,
            DEFAULT_JPEG_QUALITY,
        );
        let jpeg_bytes = match jpeg_res {
            Ok(bytes) => bytes,
            Err(e) => {
                let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
                inner.last_error_code = session_diag_code::FRAME_INVALID;
                if inner.epoch == prepared.epoch && inner.state == AgentState::Thinking {
                    inner.state = AgentState::Listening;
                }
                return Err(AgentError::FrameInvalid { msg: e.to_string() });
            }
        };

        let pruned_tree_text = prepared.snapshot.render_for_prompt();

        // Atomically re-validate `(epoch, !stopped, state == Thinking, step_count < max_steps)`
        // and charge EXACTLY ONE provider attempt before invoking the provider (no double-count).
        let current_step = {
            let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
            if inner.epoch != prepared.epoch
                || self.cancel.is_cancelled_for(prepared.epoch)
                || inner.state != AgentState::Thinking
            {
                return Ok(StepOutcome::Stopped);
            }
            if inner.step_count >= inner.config.max_steps {
                let new_epoch = self.cancel.cancel_and_interrupt();
                inner.epoch = new_epoch;
                inner.last_stop_code = "BUDGET_STEPS".to_string();
                inner.state = AgentState::Stopped;
                inner.purge_sensitive_state(self.session_id, new_epoch);
                return Ok(StepOutcome::Stopped);
            }
            inner.step_count += 1;
            inner.step_count
        };

        let req = BrainRequest {
            model: prepared.model,
            api_key: prepared.api_key,
            command: prepared.command,
            step_index: current_step,
            max_steps: prepared.max_steps,
            snapshot_id: prepared.snapshot.snapshot_id,
            active_package: prepared.snapshot.meta.active_package.clone(),
            display_width: prepared.frame.geometry.display_width,
            display_height: prepared.frame.geometry.display_height,
            encoded_width: prepared.frame.geometry.encoded_width,
            encoded_height: prepared.frame.geometry.encoded_height,
            rotation_degrees: prepared.frame.geometry.rotation_degrees,
            pruned_tree_text,
            jpeg_bytes,
            history: prepared.history,
            timeout: prepared.timeout,
        };

        // Phase 2b: Execute provider HTTP request with NO mutex held.
        let (decision_res, attempt_metrics) =
            self.brain
                .decide_with_metrics(&req, &self.cancel, prepared.epoch);
        drop(req);

        // Phase 3: re-acquire mutex, record numeric attempt telemetry, and check epoch/cancel.
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if inner.state == AgentState::Thinking || inner.state == AgentState::Stopped {
            inner.posts_sent = inner
                .posts_sent
                .saturating_add(u32::from(attempt_metrics.post_sent));
            inner.http_replies_received = inner
                .http_replies_received
                .saturating_add(u32::from(attempt_metrics.http_reply_received));
        }
        if inner.epoch != prepared.epoch
            || self.cancel.is_cancelled_for(prepared.epoch)
            || inner.state != AgentState::Thinking
        {
            return Ok(StepOutcome::Stopped);
        }
        inner.last_http_status = attempt_metrics.http_status;
        inner.last_timeout_stage = attempt_metrics.timeout_stage.unwrap_or("");
        inner.last_elapsed_ms = attempt_metrics.elapsed_ms;
        inner.last_error_code = attempt_metrics.safe_error_code.unwrap_or("");

        let cap_exhausted = inner.step_count >= inner.config.max_steps;
        let finish_error_state = |inner: &mut SessionInner, cancel: &CancelSignal, sid: u64, pause_if_remaining: bool| {
            if inner.step_count >= inner.config.max_steps {
                let new_epoch = cancel.cancel_and_interrupt();
                inner.epoch = new_epoch;
                inner.last_stop_code = "BUDGET_STEPS".to_string();
                inner.state = AgentState::Stopped;
                inner.purge_sensitive_state(sid, new_epoch);
            } else if pause_if_remaining {
                inner.state = AgentState::Paused;
            } else {
                inner.state = AgentState::Listening;
            }
        };

        let decision = match decision_res {
            Ok(d) => d,
            Err(BrainError::Cancelled) => {
                let new_epoch = self.cancel.cancel_and_interrupt();
                inner.epoch = new_epoch;
                inner.state = AgentState::Stopped;
                inner.purge_sensitive_state(self.session_id, new_epoch);
                return Ok(StepOutcome::Stopped);
            }
            Err(BrainError::Timeout) => {
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                finish_error_state(&mut inner, &self.cancel, self.session_id, true);
                return Err(AgentError::Timeout);
            }
            Err(BrainError::InvalidConfig(msg)) => {
                finish_error_state(&mut inner, &self.cancel, self.session_id, false);
                return Err(AgentError::InvalidConfig { msg });
            }
            Err(BrainError::Network(msg)) => {
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                finish_error_state(&mut inner, &self.cancel, self.session_id, false);
                return Err(AgentError::NetworkError { msg });
            }
            Err(BrainError::Api { status, message }) => {
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                finish_error_state(&mut inner, &self.cancel, self.session_id, false);
                return Err(AgentError::ApiError {
                    status,
                    msg: message,
                });
            }
            Err(BrainError::InvalidToolResponse(msg)) => {
                finish_error_state(&mut inner, &self.cancel, self.session_id, false);
                return Err(AgentError::InvalidToolResponse { msg });
            }
        };

        let resolved_action = match resolve_raw_tool_call(
            &decision.tool_call,
            &prepared.snapshot,
            &prepared.frame.geometry,
        ) {
            Ok(act) => act,
            Err(err) => {
                if matches!(err, AgentError::InvalidToolResponse { .. }) {
                    inner.last_error_code = session_diag_code::TOOL_PARSE_ERR;
                }
                let err_msg = err.to_string();
                let dummy_binding = build_action_target_binding(
                    self.session_id,
                    inner.epoch,
                    &AgentAction::Wait { duration_ms: 100 },
                    &prepared.snapshot,
                    &prepared.frame.geometry,
                    "invalid_target",
                );
                push_history_turn(
                    &mut inner.history,
                    PendingAction {
                        action_id: String::new(),
                        call_id: decision.call_id,
                        tool_name: decision.tool_call.tool_name().to_string(),
                        step_index: current_step,
                        model_parts: decision.model_parts,
                        thought_signature: decision.thought_signature,
                        action: AgentAction::Wait { duration_ms: 100 },
                        target_binding: dummy_binding,
                        trajectory_anchors: Vec::new(),
                        confirmed_risk_category: None,
                        confirmed_fingerprint: None,
                    },
                    json!({
                        "status": "invalid_target",
                        "message": truncate_utf8_bytes(&err_msg, MAX_REPORT_MSG_BYTES)
                    }),
                );
                inner.pending_result_for_model = true;
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                finish_error_state(&mut inner, &self.cancel, self.session_id, false);
                return Err(err);
            }
        };

        let frame_hash = prepared.frame.frame_hash;
        let tree_hash = prepared.snapshot.tree_hash;
        inner.last_frame_hash = Some(frame_hash);
        inner.last_tree_hash = Some(tree_hash);

        // Loop detection: detect repeating the exact same action 3 times consecutively on unchanged screen.
        let action_key = format!(
            "{}:{:x}",
            action_loop_signature(&resolved_action),
            frame_hash ^ tree_hash
        );
        inner.recent_action_keys.push(action_key.clone());
        if inner.recent_action_keys.len() > 6 {
            inner.recent_action_keys.remove(0);
        }
        let repeat_count = inner
            .recent_action_keys
            .iter()
            .rev()
            .take(3)
            .filter(|k| *k == &action_key)
            .count();
        if repeat_count >= 3 && !matches!(resolved_action, AgentAction::Done { .. }) {
            finish_error_state(&mut inner, &self.cancel, self.session_id, true);
            return Err(AgentError::LoopDetected {
                msg: "Repeated identical action on unchanged screen 3 times".to_string(),
            });
        }

        // `step_count` was already incremented atomically before calling the provider.
        let _ = cap_exhausted;

        if let Some(allowed_pkg) = self.brain.allowed_target_package() {
            if let Err(reason) = enforce_allowed_target_package(
                &resolved_action,
                &prepared.snapshot,
                None,
                None,
                allowed_pkg,
            ) {
                let target_binding = build_action_target_binding(
                    self.session_id,
                    inner.epoch,
                    &resolved_action,
                    &prepared.snapshot,
                    &prepared.frame.geometry,
                    "blocked",
                );
                push_history_turn(
                    &mut inner.history,
                    PendingAction {
                        action_id: String::new(),
                        call_id: decision.call_id,
                        tool_name: decision.tool_call.tool_name().to_string(),
                        step_index: current_step,
                        model_parts: decision.model_parts,
                        thought_signature: decision.thought_signature,
                        action: resolved_action,
                        target_binding,
                        trajectory_anchors: Vec::new(),
                        confirmed_risk_category: None,
                        confirmed_fingerprint: None,
                    },
                    json!({
                        "status": "blocked_by_safety",
                        "message": truncate_utf8_bytes(&reason, MAX_REPORT_MSG_BYTES)
                    }),
                );
                inner.pending_result_for_model = true;
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                finish_error_state(&mut inner, &self.cancel, self.session_id, false);
                return Err(AgentError::SafetyBlocked { msg: reason });
            }
        }

        match evaluate_action_with_geometry(
            &resolved_action,
            &prepared.snapshot,
            Some(&prepared.frame.geometry),
        ) {
            SafetyDecision::Block { reason } => {
                let target_binding = build_action_target_binding(
                    self.session_id,
                    inner.epoch,
                    &resolved_action,
                    &prepared.snapshot,
                    &prepared.frame.geometry,
                    "blocked",
                );
                push_history_turn(
                    &mut inner.history,
                    PendingAction {
                        action_id: String::new(),
                        call_id: decision.call_id,
                        tool_name: decision.tool_call.tool_name().to_string(),
                        step_index: current_step,
                        model_parts: decision.model_parts,
                        thought_signature: decision.thought_signature,
                        action: resolved_action,
                        target_binding,
                        trajectory_anchors: Vec::new(),
                        confirmed_risk_category: None,
                        confirmed_fingerprint: None,
                    },
                    json!({
                        "status": "blocked_by_safety",
                        "message": truncate_utf8_bytes(&reason, MAX_REPORT_MSG_BYTES)
                    }),
                );
                inner.pending_result_for_model = true;
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                finish_error_state(&mut inner, &self.cancel, self.session_id, false);
                Err(AgentError::SafetyBlocked { msg: reason })
            }
            SafetyDecision::PauseForManualInput { reason } => {
                let target_binding = build_action_target_binding(
                    self.session_id,
                    inner.epoch,
                    &resolved_action,
                    &prepared.snapshot,
                    &prepared.frame.geometry,
                    "sensitive_pause",
                );
                push_history_turn(
                    &mut inner.history,
                    PendingAction {
                        action_id: String::new(),
                        call_id: decision.call_id,
                        tool_name: decision.tool_call.tool_name().to_string(),
                        step_index: current_step,
                        model_parts: decision.model_parts,
                        thought_signature: decision.thought_signature,
                        action: resolved_action,
                        target_binding,
                        trajectory_anchors: Vec::new(),
                        confirmed_risk_category: None,
                        confirmed_fingerprint: None,
                    },
                    json!({
                        "status": "paused_for_manual_input",
                        "message": truncate_utf8_bytes(&reason, MAX_REPORT_MSG_BYTES)
                    }),
                );
                inner.pending_result_for_model = true;
                if inner.step_count >= inner.config.max_steps {
                    let new_epoch = self.cancel.cancel_and_interrupt();
                    inner.epoch = new_epoch;
                    inner.last_stop_code = "BUDGET_STEPS".to_string();
                    inner.state = AgentState::Stopped;
                    inner.purge_sensitive_state(self.session_id, new_epoch);
                    Ok(StepOutcome::Stopped)
                } else {
                    inner.state = AgentState::Paused;
                    Ok(StepOutcome::Paused {
                        reason: ensure_step_code_prefix(reason),
                    })
                }
            }
            SafetyDecision::RequireConfirmation {
                summary,
                reason,
                risk_category,
                target_fingerprint,
            } => {
                let action_id = format!("act-{}-{}", self.session_id, inner.next_action_seq);
                inner.next_action_seq += 1;
                let confirm_id =
                    generate_confirm_id(self.session_id, inner.epoch, prepared.snapshot.snapshot_id);
                let target_binding = build_action_target_binding(
                    self.session_id,
                    inner.epoch,
                    &resolved_action,
                    &prepared.snapshot,
                    &prepared.frame.geometry,
                    &risk_category,
                );
                let trajectory_anchors =
                    capture_trajectory_anchors(&resolved_action, &prepared.snapshot);
                let ttl = Duration::from_millis(inner.config.confirm_ttl_ms);
                let pending = PendingConfirmation {
                    confirm_id: confirm_id.clone(),
                    session_id: self.session_id,
                    epoch: inner.epoch,
                    snapshot_id: prepared.snapshot.snapshot_id,
                    action_id: action_id.clone(),
                    action: resolved_action.clone(),
                    summary: summary.clone(),
                    risk_category: risk_category.clone(),
                    target_fingerprint: target_fingerprint.clone(),
                    target_binding: target_binding.clone(),
                    created_at: Instant::now(),
                    ttl,
                };
                inner.pending_confirm = Some(pending);
                inner.pending_confirm_turn = Some(PendingAction {
                    action_id: action_id.clone(),
                    call_id: decision.call_id,
                    tool_name: decision.tool_call.tool_name().to_string(),
                    step_index: current_step,
                    model_parts: decision.model_parts,
                    thought_signature: decision.thought_signature,
                    action: resolved_action,
                    target_binding,
                    trajectory_anchors,
                    confirmed_risk_category: Some(risk_category.clone()),
                    confirmed_fingerprint: Some(target_fingerprint),
                });
                inner.state = AgentState::WaitingConfirm {
                    summary: summary.clone(),
                };
                Ok(StepOutcome::NeedsConfirmation {
                    confirmation: ConfirmationRequest {
                        confirm_id,
                        action_id,
                        summary,
                        reason,
                        risk_category,
                    },
                })
            }
            SafetyDecision::Allow => {
                if let AgentAction::Done { summary } = resolved_action {
                    let new_epoch = self.cancel.cancel_and_interrupt();
                    inner.epoch = new_epoch;
                    inner.last_stop_code = "DONE".to_string();
                    inner.state = AgentState::Stopped;
                    inner.purge_sensitive_state(self.session_id, new_epoch);
                    return Ok(StepOutcome::Done { summary });
                }
                let action_id = format!("act-{}-{}", self.session_id, inner.next_action_seq);
                inner.next_action_seq += 1;
                let target_binding = build_action_target_binding(
                    self.session_id,
                    inner.epoch,
                    &resolved_action,
                    &prepared.snapshot,
                    &prepared.frame.geometry,
                    "allow",
                );
                let trajectory_anchors =
                    capture_trajectory_anchors(&resolved_action, &prepared.snapshot);
                inner.pending_action = Some(PendingAction {
                    action_id: action_id.clone(),
                    call_id: decision.call_id,
                    tool_name: decision.tool_call.tool_name().to_string(),
                    step_index: current_step,
                    model_parts: decision.model_parts,
                    thought_signature: decision.thought_signature,
                    action: resolved_action.clone(),
                    target_binding: target_binding.clone(),
                    trajectory_anchors,
                    confirmed_risk_category: None,
                    confirmed_fingerprint: None,
                });
                inner.state = AgentState::Acting;
                Ok(StepOutcome::ExecuteAction {
                    action_id,
                    action: resolved_action,
                    target: target_binding,
                })
            }
        }
    }

    /// Resolves a single-use local HUD confirmation. Rejects stale, expired (TTL), replayed,
    /// geometry-changed, or semantically swapped confirmations.
    pub fn resolve(&self, confirm_id: String, approved: bool) -> Result<ResolveOutcome, AgentError> {
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if inner.state == AgentState::Stopped || self.cancel.is_cancelled() {
            return Ok(ResolveOutcome::RejectedStale {
                reason: "Session is stopped".to_string(),
            });
        }
        let Some(pending) = inner.pending_confirm.take() else {
            return Ok(ResolveOutcome::RejectedStale {
                reason: "No pending confirmation (already consumed or expired)".to_string(),
            });
        };
        let pending_turn = inner.pending_confirm_turn.take();

        if pending.confirm_id != confirm_id
            || pending.session_id != self.session_id
            || pending.epoch != inner.epoch
        {
            inner.state = AgentState::Listening;
            return Ok(ResolveOutcome::RejectedStale {
                reason: "Confirmation token mismatch or expired epoch".to_string(),
            });
        }

        if !approved {
            if let Some(turn) = pending_turn {
                push_history_turn(
                    &mut inner.history,
                    turn,
                    json!({
                        "status": "denied_by_user",
                        "message": "User explicitly cancelled this high-risk action on the HUD."
                    }),
                );
                inner.pending_result_for_model = true;
            }
            inner.last_frame_hash = None;
            inner.last_tree_hash = None;
            inner.state = AgentState::Listening;
            return Ok(ResolveOutcome::Denied);
        }

        let Some(latest) = inner.latest_snapshot.as_ref() else {
            inner.state = AgentState::Listening;
            return Ok(ResolveOutcome::RejectedStale {
                reason: "No current UI snapshot available for target re-verification".to_string(),
            });
        };

        if let Some(allowed_pkg) = self.brain.allowed_target_package() {
            if let Err(reason) = enforce_allowed_target_package(
                &pending.action,
                latest,
                Some(&pending.target_binding),
                None,
                allowed_pkg,
            ) {
                if let Some(turn) = pending_turn {
                    push_history_turn(
                        &mut inner.history,
                        turn,
                        json!({
                            "status": "rejected_stale",
                            "message": truncate_utf8_bytes(&reason, MAX_REPORT_MSG_BYTES)
                        }),
                    );
                    inner.pending_result_for_model = true;
                }
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                inner.state = AgentState::Listening;
                return Ok(ResolveOutcome::RejectedStale { reason });
            }
        }

        if let Err(reason) = verify_pending_against_latest_with_geometry(
            &pending,
            latest,
            inner.latest_geometry.as_ref(),
        ) {
            if let Some(turn) = pending_turn {
                push_history_turn(
                    &mut inner.history,
                    turn,
                    json!({
                        "status": "rejected_stale",
                        "message": truncate_utf8_bytes(&reason, MAX_REPORT_MSG_BYTES)
                    }),
                );
                inner.pending_result_for_model = true;
            }
            inner.last_frame_hash = None;
            inner.last_tree_hash = None;
            inner.state = AgentState::Listening;
            return Ok(ResolveOutcome::RejectedStale { reason });
        }

        let target = pending.target_binding.clone();
        inner.pending_action = pending_turn;
        inner.state = AgentState::Acting;
        Ok(ResolveOutcome::Approved {
            action_id: pending.action_id,
            action: pending.action,
            target,
        })
    }

    /// Re-validates the pending action against the live UI tree and live display geometry right
    /// before Android dispatches ANY OS side effect (post-HTTP and post-Confirm).
    pub fn verify_before_execute(
        &self,
        action_id: String,
        live_nodes: Vec<RawUiNode>,
        live_meta: UiTreeMeta,
        live_display_width: u32,
        live_display_height: u32,
        live_rotation_degrees: i32,
        live_display_id: i32,
    ) -> Result<(), AgentError> {
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if inner.state == AgentState::Stopped || self.cancel.is_cancelled() {
            return Err(AgentError::Cancelled);
        }
        if inner.state != AgentState::Acting {
            return Err(AgentError::InvalidState {
                msg: format!(
                    "verify_before_execute() requires Acting state, found {:?}",
                    inner.state
                ),
            });
        }
        let pending = match inner.pending_action.as_ref() {
            Some(p) if p.action_id == action_id => p.clone(),
            Some(_) => {
                return Err(AgentError::InvalidState {
                    msg: format!("Action ID mismatch in verify_before_execute: `{action_id}`"),
                });
            }
            None => {
                return Err(AgentError::InvalidState {
                    msg: "No pending action to verify".to_string(),
                });
            }
        };

        let snap_id = inner.next_snapshot_id;
        inner.next_snapshot_id += 1;
        let live_snapshot = UiSnapshot::build_with_meta(
            snap_id,
            live_nodes,
            &inner.config.app_package,
            inner.hud_bounds,
            live_meta,
        );
        let live_geom = FrameGeometry {
            capture_width: live_display_width,
            capture_height: live_display_height,
            encoded_width: live_display_width,
            encoded_height: live_display_height,
            display_width: live_display_width,
            display_height: live_display_height,
            display_id: live_display_id,
            rotation_degrees: live_rotation_degrees,
            content_left: 0,
            content_top: 0,
            content_width: live_display_width,
            content_height: live_display_height,
            content_visible: true,
            geometry_verified: true,
            single_app_cropped: false,
            geometry_reject_reason: None,
        };

        let verify_res = verify_action_binding_against_live(
            &pending.action,
            &pending.target_binding,
            &pending.trajectory_anchors,
            pending.confirmed_risk_category.as_deref(),
            pending.confirmed_fingerprint.as_ref(),
            &live_snapshot,
            &live_geom,
        )
        .and_then(|()| {
            if let Some(allowed_pkg) = self.brain.allowed_target_package() {
                enforce_allowed_target_package(
                    &pending.action,
                    &live_snapshot,
                    Some(&pending.target_binding),
                    Some(&pending.trajectory_anchors),
                    allowed_pkg,
                )
            } else {
                Ok(())
            }
        });
        inner.latest_snapshot = Some(live_snapshot);

        verify_res.map_err(|msg| AgentError::SafetyBlocked { msg })
    }

    pub fn report(
        &self,
        action_id: String,
        result: ActionExecutionResult,
    ) -> Result<AgentState, AgentError> {
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if inner.state == AgentState::Stopped || self.cancel.is_cancelled() {
            return Ok(AgentState::Stopped);
        }
        if inner.state != AgentState::Acting {
            return Err(AgentError::InvalidState {
                msg: format!("report() requires Acting state, found {:?}", inner.state),
            });
        }
        let Some(pending) = inner.pending_action.take() else {
            return Err(AgentError::InvalidState {
                msg: "No pending action awaiting report".to_string(),
            });
        };
        if pending.action_id != action_id {
            inner.pending_action = Some(pending);
            return Err(AgentError::InvalidState {
                msg: format!("Action ID mismatch: unexpected `{action_id}`"),
            });
        }

        let should_flush_immediately = !result.success;
        let safe_msg = truncate_utf8_bytes(&result.message, MAX_REPORT_MSG_BYTES);
        push_history_turn(
            &mut inner.history,
            pending,
            json!({
                "success": result.success,
                "message": safe_msg
            }),
        );
        if should_flush_immediately {
            inner.last_frame_hash = None;
            inner.last_tree_hash = None;
        }
        inner.pending_result_for_model = true;
        inner.state = AgentState::Listening;
        Ok(inner.state.clone())
    }

    /// Privacy-gates and masks a live screen frame + UI tree for Gemini Live WebSocket streaming.
    /// Never returns JPEG pixels or UI text when the screen is dark/secure, protected, or mismatched.
    pub fn prepare_live_frame(
        &self,
        frame_id: u64,
        nodes: Vec<RawUiNode>,
        meta: UiTreeMeta,
    ) -> Result<LiveFrameSnapshot, AgentError> {
        let (frame, snapshot, hud_bounds, unchanged) = {
            let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
            if inner.state == AgentState::Stopped || self.cancel.is_cancelled() {
                return Err(AgentError::Cancelled);
            }
            if !inner.config.consent_granted {
                return Err(AgentError::ConsentRequired);
            }
            if inner.state == AgentState::Idle {
                inner.state = AgentState::Listening;
            } else if inner.state != AgentState::Listening {
                return Err(AgentError::InvalidState {
                    msg: format!(
                        "prepare_live_frame() requires Listening state, found {:?}",
                        inner.state
                    ),
                });
            }

            let Some(frame) = frame::get_session_frame(self.session_id, frame_id) else {
                inner.last_error_code = session_diag_code::FRAME_INVALID;
                return Err(AgentError::FrameNotFound { frame_id });
            };

            let empty_protected = |reason: String, geom: &FrameGeometry| LiveFrameSnapshot {
                jpeg_bytes: Vec::new(),
                pruned_tree_text: String::new(),
                active_package: String::new(),
                display_width: geom.display_width,
                display_height: geom.display_height,
                rotation_degrees: geom.rotation_degrees,
                unchanged: false,
                protected_reason: Some(reason),
            };

            if frame.is_black_or_secure {
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                let (status, reason) = match frame.dark_kind {
                    FrameDarkKind::EmptyAlpha => (
                        StepFrameStatus::EmptyAlpha,
                        "STEP:PROT_EMPTY_FRAME Empty or transparent frame received.".to_string(),
                    ),
                    FrameDarkKind::WholeDark => (
                        StepFrameStatus::WholeDark,
                        "STEP:PROT_SECURE_DARK Dark or blank frame detected.".to_string(),
                    ),
                    FrameDarkKind::InteriorDark | FrameDarkKind::None => (
                        StepFrameStatus::InteriorDark,
                        "STEP:PROT_SECURE_DARK Dark or blank application content detected.".to_string(),
                    ),
                };
                inner.last_frame_status = status;
                return Ok(empty_protected(reason, &frame.geometry));
            }

            let snapshot_id = inner.next_snapshot_id;
            inner.next_snapshot_id += 1;
            let meta_display_id = meta.active_display_id;
            let meta_frame_gen = meta.frame_generation;
            let meta_frame_ts = meta.frame_timestamp_ns;
            let snapshot = UiSnapshot::build_with_meta(
                snapshot_id,
                nodes,
                &inner.config.app_package,
                inner.hud_bounds,
                meta,
            );
            inner.last_pruned_node_count = snapshot.pruned.len().min(u32::MAX as usize) as u32;
            inner.last_frame_status = if frame.geometry.single_app_cropped {
                StepFrameStatus::Cropped
            } else {
                StepFrameStatus::Ok
            };

            if let Some(ref reason) = snapshot.protected_reason {
                if reason.starts_with("STEP:PROT_") {
                    inner.last_frame_hash = None;
                    inner.last_tree_hash = None;
                    return Ok(empty_protected(reason.clone(), &frame.geometry));
                }
            }
            if frame.geometry.single_app_cropped {
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                inner.last_frame_status = StepFrameStatus::Cropped;
                return Ok(empty_protected(
                    "STEP:GEOM_UNVERIFIED Partial or unverified capture geometry.".to_string(),
                    &frame.geometry,
                ));
            }
            if meta_display_id != frame.geometry.display_id {
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                inner.last_frame_status = StepFrameStatus::DisplayMismatch;
                return Ok(empty_protected(
                    "STEP:DISP_MISMATCH Active window display does not match captured display.".to_string(),
                    &frame.geometry,
                ));
            }
            if (frame.frame_generation > 0 || meta_frame_gen > 0)
                && (frame.frame_generation != meta_frame_gen
                    || frame.frame_timestamp_ns != meta_frame_ts
                    || frame.frame_timestamp_ns <= 0)
            {
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                inner.last_frame_status = StepFrameStatus::StaleProvenance;
                return Ok(empty_protected(
                    "STEP:FRAME_STALE Frame generation or timestamp provenance mismatch.".to_string(),
                    &frame.geometry,
                ));
            }
            if let Some(ref reason) = snapshot.protected_reason {
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                return Ok(empty_protected(ensure_step_code_prefix(reason.clone()), &frame.geometry));
            }

            let unchanged = inner.last_frame_hash == Some(frame.frame_hash)
                && inner.last_tree_hash == Some(snapshot.tree_hash);
            inner.latest_snapshot = Some(snapshot.clone());
            inner.latest_geometry = Some(frame.geometry.clone());
            (frame, snapshot, inner.hud_bounds, unchanged)
        };

        let lum_assessment = frame.assess_app_content_excluding_overlays(
            snapshot.active_window_bounds,
            &snapshot.sensitive_rects,
            hud_bounds,
        );
        if !matches!(lum_assessment, ContentLuminanceAssessment::VisibleContent) {
            let (frame_status, reason) = match lum_assessment {
                ContentLuminanceAssessment::InsufficientUnmaskedArea { .. } => (
                    StepFrameStatus::InsuffArea,
                    "STEP:PROT_INSUFF_AREA Insufficient unmasked application area.".to_string(),
                ),
                ContentLuminanceAssessment::DarkOrProtectedContent { .. } => (
                    StepFrameStatus::DarkContent,
                    "STEP:PROT_SECURE_DARK Dark or blank application content detected.".to_string(),
                ),
                ContentLuminanceAssessment::VisibleContent => unreachable!(),
            };
            let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
            inner.last_frame_status = frame_status;
            inner.last_frame_hash = None;
            inner.last_tree_hash = None;
            return Ok(LiveFrameSnapshot {
                jpeg_bytes: Vec::new(),
                pruned_tree_text: String::new(),
                active_package: String::new(),
                display_width: frame.geometry.display_width,
                display_height: frame.geometry.display_height,
                rotation_degrees: frame.geometry.rotation_degrees,
                unchanged: false,
                protected_reason: Some(reason),
            });
        }

        let pruned_tree_text = snapshot.render_for_prompt();
        let jpeg_bytes = if unchanged {
            Vec::new()
        } else {
            let bytes = frame
                .encode_masked_jpeg(&snapshot.sensitive_rects, hud_bounds, DEFAULT_JPEG_QUALITY)
                .map_err(|e| AgentError::FrameInvalid { msg: e.to_string() })?;
            let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
            if inner.state != AgentState::Stopped && !self.cancel.is_cancelled() {
                inner.last_frame_hash = Some(frame.frame_hash);
                inner.last_tree_hash = Some(snapshot.tree_hash);
            }
            bytes
        };

        Ok(LiveFrameSnapshot {
            jpeg_bytes,
            pruned_tree_text,
            active_package: snapshot.meta.active_package.clone(),
            display_width: frame.geometry.display_width,
            display_height: frame.geometry.display_height,
            rotation_degrees: frame.geometry.rotation_degrees,
            unchanged,
            protected_reason: None,
        })
    }

    /// Strictly parses and safety-gates an incoming Gemini Live WebSocket tool call against
    /// the latest verified privacy-masked snapshot (without enforcing REST `max_steps`).
    pub fn evaluate_live_tool_call(
        &self,
        call_id: String,
        tool_name: String,
        args_json: String,
    ) -> Result<StepOutcome, AgentError> {
        let parsed: serde_json::Value = serde_json::from_str(&args_json).map_err(|e| {
            AgentError::InvalidToolResponse {
                msg: format!("invalid tool args JSON: {e}"),
            }
        })?;
        let Some(args_map) = parsed.as_object() else {
            return Err(AgentError::InvalidToolResponse {
                msg: "tool args JSON must be an object".to_string(),
            });
        };
        let raw_call = crate::brain::gemini_http::parse_strict_tool_call(&tool_name, args_map)
            .map_err(|e| AgentError::InvalidToolResponse {
                msg: match e {
                    BrainError::InvalidToolResponse(m) => m,
                    other => format!("{other:?}"),
                },
            })?;

        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if inner.state == AgentState::Stopped || self.cancel.is_cancelled() {
            return Err(AgentError::Cancelled);
        }
        if !inner.config.consent_granted {
            return Err(AgentError::ConsentRequired);
        }
        if inner.state != AgentState::Listening {
            return Err(AgentError::InvalidState {
                msg: format!(
                    "evaluate_live_tool_call() requires Listening state, found {:?}",
                    inner.state
                ),
            });
        }
        let Some(snapshot) = inner.latest_snapshot.clone() else {
            return Err(AgentError::InvalidState {
                msg: "No live snapshot available yet".to_string(),
            });
        };
        let Some(geometry) = inner.latest_geometry.clone() else {
            return Err(AgentError::InvalidState {
                msg: "No live geometry available yet".to_string(),
            });
        };

        let resolved_action = resolve_raw_tool_call(&raw_call, &snapshot, &geometry)?;

        if let Some(allowed_pkg) = self.brain.allowed_target_package() {
            enforce_allowed_target_package(&resolved_action, &snapshot, None, None, allowed_pkg)
                .map_err(|reason| AgentError::SafetyBlocked { msg: reason })?;
        }

        let current_step = inner.step_count.saturating_add(1);
        match evaluate_action_with_geometry(&resolved_action, &snapshot, Some(&geometry)) {
            SafetyDecision::Block { reason } => Err(AgentError::SafetyBlocked { msg: reason }),
            SafetyDecision::PauseForManualInput { reason } => Ok(StepOutcome::Paused {
                reason: ensure_step_code_prefix(reason),
            }),
            SafetyDecision::RequireConfirmation {
                summary,
                reason,
                risk_category,
                target_fingerprint,
            } => {
                let action_id = format!("act-{}-{}", self.session_id, inner.next_action_seq);
                inner.next_action_seq += 1;
                let confirm_id =
                    generate_confirm_id(self.session_id, inner.epoch, snapshot.snapshot_id);
                let target_binding = build_action_target_binding(
                    self.session_id,
                    inner.epoch,
                    &resolved_action,
                    &snapshot,
                    &geometry,
                    &risk_category,
                );
                let trajectory_anchors = capture_trajectory_anchors(&resolved_action, &snapshot);
                let ttl = Duration::from_millis(inner.config.confirm_ttl_ms);
                inner.pending_confirm = Some(PendingConfirmation {
                    confirm_id: confirm_id.clone(),
                    session_id: self.session_id,
                    epoch: inner.epoch,
                    snapshot_id: snapshot.snapshot_id,
                    action_id: action_id.clone(),
                    action: resolved_action.clone(),
                    summary: summary.clone(),
                    risk_category: risk_category.clone(),
                    target_fingerprint: target_fingerprint.clone(),
                    target_binding: target_binding.clone(),
                    created_at: Instant::now(),
                    ttl,
                });
                inner.pending_confirm_turn = Some(PendingAction {
                    action_id: action_id.clone(),
                    call_id: Some(call_id),
                    tool_name,
                    step_index: current_step,
                    model_parts: Vec::new(),
                    thought_signature: None,
                    action: resolved_action,
                    target_binding,
                    trajectory_anchors,
                    confirmed_risk_category: Some(risk_category.clone()),
                    confirmed_fingerprint: Some(target_fingerprint),
                });
                inner.state = AgentState::WaitingConfirm {
                    summary: summary.clone(),
                };
                Ok(StepOutcome::NeedsConfirmation {
                    confirmation: ConfirmationRequest {
                        confirm_id,
                        action_id,
                        summary,
                        reason,
                        risk_category,
                    },
                })
            }
            SafetyDecision::Allow => {
                if let AgentAction::Done { summary } = resolved_action {
                    // Live session stays connected in Listening state for subsequent voice commands.
                    return Ok(StepOutcome::Done { summary });
                }
                let action_id = format!("act-{}-{}", self.session_id, inner.next_action_seq);
                inner.next_action_seq += 1;
                let target_binding = build_action_target_binding(
                    self.session_id,
                    inner.epoch,
                    &resolved_action,
                    &snapshot,
                    &geometry,
                    "allow",
                );
                let trajectory_anchors = capture_trajectory_anchors(&resolved_action, &snapshot);
                inner.pending_action = Some(PendingAction {
                    action_id: action_id.clone(),
                    call_id: Some(call_id),
                    tool_name,
                    step_index: current_step,
                    model_parts: Vec::new(),
                    thought_signature: None,
                    action: resolved_action.clone(),
                    target_binding: target_binding.clone(),
                    trajectory_anchors,
                    confirmed_risk_category: None,
                    confirmed_fingerprint: None,
                });
                inner.step_count = current_step;
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                inner.state = AgentState::Acting;
                Ok(StepOutcome::ExecuteAction {
                    action_id,
                    action: resolved_action,
                    target: target_binding,
                })
            }
        }
    }

    /// Immediately stops the session, interrupts any in-flight HTTP request without blocking,
    /// atomically marks the frame store stopped so late frames are rejected, and clears/zeroizes
    /// in-memory Rust session state.
    pub fn stop(&self) -> AgentState {
        let new_epoch = self.cancel.cancel_and_interrupt();
        frame::mark_session_stopped(self.session_id, new_epoch);
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        inner.epoch = new_epoch;
        if inner.last_stop_code.is_empty() {
            inner.last_stop_code = "USER_STOP".to_string();
        }
        inner.state = AgentState::Stopped;
        inner.purge_sensitive_state(self.session_id, new_epoch);
        AgentState::Stopped
    }

    /// Test-only helper to inspect whether sensitive state and frame buffers were cleared.
    pub fn debug_is_cleaned(&self) -> bool {
        let inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        inner.api_key.is_empty()
            && inner.command.is_empty()
            && inner.history.is_empty()
            && inner.pending_confirm.is_none()
            && inner.pending_action.is_none()
            && !frame::has_session_frame(self.session_id)
    }

    /// Test-only helper to inspect stored history turns (including thoughtSignature & call_id).
    pub fn debug_history_len(&self) -> usize {
        let inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        inner.history.len()
    }
}

fn ensure_step_code_prefix(reason: String) -> String {
    if reason.trim_start().starts_with("STEP:") {
        reason
    } else {
        "STEP:SENSITIVE_TARGET Target requires manual input.".to_string()
    }
}

fn estimate_turn_bytes(turn: &HistoryTurn) -> usize {
    let parts_bytes = serde_json::to_vec(&turn.model_parts)
        .map(|v| v.len())
        .unwrap_or(0);
    let resp_bytes = turn
        .function_response
        .as_ref()
        .and_then(|v| serde_json::to_vec(v).ok())
        .map(|v| v.len())
        .unwrap_or(0);
    parts_bytes
        + resp_bytes
        + turn.tool_name.len()
        + turn.call_id.as_ref().map_or(0, String::len)
        + turn.thought_signature.as_ref().map_or(0, String::len)
}

fn push_history_turn(
    history: &mut Vec<HistoryTurn>,
    pending: PendingAction,
    response: serde_json::Value,
) {
    history.push(HistoryTurn {
        step_index: pending.step_index,
        call_id: pending.call_id,
        tool_name: pending.tool_name,
        model_parts: pending.model_parts,
        thought_signature: pending.thought_signature,
        function_response: Some(response),
    });

    while history.len() > MAX_HISTORY_TURNS {
        history.remove(0);
    }

    // Enforce total history byte budget while always retaining at least the latest turn.
    let mut total_bytes: usize = history.iter().map(estimate_turn_bytes).sum();
    while history.len() > 1 && total_bytes > MAX_HISTORY_BYTES {
        let removed = history.remove(0);
        total_bytes = total_bytes.saturating_sub(estimate_turn_bytes(&removed));
    }
}

/// Strictly validates that (x, y) lies inside the verified display pixel domain [0, W) x [0, H).
/// NEVER silently clamps out-of-domain coordinates to the display edge.
fn validate_display_coord(x: i32, y: i32, geom: &FrameGeometry, label: &str) -> Result<(i32, i32), AgentError> {
    if !geom.is_in_display_bounds(x, y) {
        return Err(AgentError::InvalidToolResponse {
            msg: format!(
                "{label} coordinate ({x}, {y}) is outside display bounds {}x{}",
                geom.display_width, geom.display_height
            ),
        });
    }
    Ok((x, y))
}

fn resolve_raw_tool_call(
    raw: &RawToolCall,
    snapshot: &UiSnapshot,
    geom: &FrameGeometry,
) -> Result<AgentAction, AgentError> {
    let display_rect = geom.display_rect();
    match raw {
        RawToolCall::Tap { x, y } => {
            let (vx, vy) = validate_display_coord(*x, *y, geom, "tap")?;
            Ok(AgentAction::Tap { x: vx, y: vy })
        }
        RawToolCall::TapNode { node_id } => {
            let Some(node) = snapshot.find_by_id(node_id) else {
                return Err(AgentError::InvalidToolResponse {
                    msg: format!(
                        "tap_node referenced unknown node `{node_id}` in snapshot {}",
                        snapshot.snapshot_id
                    ),
                });
            };
            let Some(visible_bounds) = node.bounds.intersect(&display_rect) else {
                return Err(AgentError::InvalidToolResponse {
                    msg: format!("tap_node `{node_id}` bounds lie outside display"),
                });
            };
            let (cx, cy) = visible_bounds.center();
            let (vx, vy) = validate_display_coord(cx, cy, geom, "tap_node")?;
            Ok(AgentAction::TapNode {
                node_id: node.id.clone(),
                x: vx,
                y: vy,
            })
        }
        RawToolCall::LongPress { x, y, duration_ms } => {
            let (vx, vy) = validate_display_coord(*x, *y, geom, "long_press")?;
            Ok(AgentAction::LongPress {
                x: vx,
                y: vy,
                duration_ms: *duration_ms,
            })
        }
        RawToolCall::Swipe {
            start_x,
            start_y,
            end_x,
            end_y,
            duration_ms,
        } => {
            let (sx, sy) = validate_display_coord(*start_x, *start_y, geom, "swipe.start")?;
            let (ex, ey) = validate_display_coord(*end_x, *end_y, geom, "swipe.end")?;
            Ok(AgentAction::Swipe {
                start_x: sx,
                start_y: sy,
                end_x: ex,
                end_y: ey,
                duration_ms: *duration_ms,
            })
        }
        RawToolCall::Scroll {
            direction,
            x,
            y,
            distance_px,
        } => {
            let default_x = (geom.display_width / 2) as i32;
            let default_y = (geom.display_height / 2) as i32;
            let (cx, cy) = validate_display_coord(
                x.unwrap_or(default_x),
                y.unwrap_or(default_y),
                geom,
                "scroll.anchor",
            )?;

            let default_dist = match direction {
                ScrollDirection::Up | ScrollDirection::Down => {
                    ((geom.display_height / 3) as i32).clamp(80, (geom.display_height.saturating_sub(2) / 2).max(80) as i32)
                }
                ScrollDirection::Left | ScrollDirection::Right => {
                    ((geom.display_width / 2) as i32).clamp(80, (geom.display_width.saturating_sub(2) / 2).max(80) as i32)
                }
            };
            let dist = distance_px.unwrap_or(default_dist);
            if !(80..=2000).contains(&dist) {
                return Err(AgentError::InvalidToolResponse {
                    msg: format!("scroll distance_px {dist} out of valid range 80..=2000"),
                });
            }
            let half = dist / 2;
            // Single source of truth for scroll trajectory (natural touch scroll):
            let (sx, sy, ex, ey) = match direction {
                ScrollDirection::Down => (cx, cy.saturating_add(half), cx, cy.saturating_sub(half)),
                ScrollDirection::Up => (cx, cy.saturating_sub(half), cx, cy.saturating_add(half)),
                ScrollDirection::Right => (cx.saturating_add(half), cy, cx.saturating_sub(half), cy),
                ScrollDirection::Left => (cx.saturating_sub(half), cy, cx.saturating_add(half), cy),
            };
            let (sx, sy) = validate_display_coord(sx, sy, geom, "scroll.start")?;
            let (ex, ey) = validate_display_coord(ex, ey, geom, "scroll.end")?;
            Ok(AgentAction::Scroll {
                direction: *direction,
                start_x: sx,
                start_y: sy,
                end_x: ex,
                end_y: ey,
                duration_ms: 350,
            })
        }
        RawToolCall::TypeText { text, node_id, submit } => {
            if let Some(nid) = node_id {
                let Some(p) = snapshot.find_by_id(nid) else {
                    return Err(AgentError::InvalidToolResponse {
                        msg: format!("type_text referenced unknown node `{nid}`"),
                    });
                };
                let Some(visible_bounds) = p.bounds.intersect(&display_rect) else {
                    return Err(AgentError::InvalidToolResponse {
                        msg: format!("type_text `{nid}` bounds lie outside display"),
                    });
                };
                let (cx, cy) = visible_bounds.center();
                let (vx, vy) = validate_display_coord(cx, cy, geom, "type_text")?;
                Ok(AgentAction::TypeText {
                    text: text.clone(),
                    node_id: Some(p.id.clone()),
                    target_x: Some(vx),
                    target_y: Some(vy),
                    sensitive_target: p.sensitive || snapshot.is_node_effectively_sensitive(p.raw_index),
                    submit: *submit,
                })
            } else {
                let focused_sensitive = snapshot.raw_nodes.iter().any(|n| {
                    n.visible
                        && (n.focused || n.editable)
                        && snapshot.is_node_effectively_sensitive(n.index)
                });
                Ok(AgentAction::TypeText {
                    text: text.clone(),
                    node_id: None,
                    target_x: None,
                    target_y: None,
                    sensitive_target: focused_sensitive,
                    submit: *submit,
                })
            }
        }
        RawToolCall::GlobalAction { action } => Ok(AgentAction::GlobalAction { action: *action }),
        RawToolCall::OpenApp { package_name } => Ok(AgentAction::OpenApp {
            package_name: package_name.clone(),
        }),
        RawToolCall::Wait { duration_ms } => Ok(AgentAction::Wait {
            duration_ms: *duration_ms,
        }),
        RawToolCall::Done { summary } => Ok(AgentAction::Done {
            summary: summary.clone(),
        }),
    }
}

fn action_loop_signature(action: &AgentAction) -> String {
    match action {
        AgentAction::Tap { x, y } => format!("tap:{x},{y}"),
        AgentAction::TapNode { node_id, x, y } => format!("tap_node:{node_id}:{x},{y}"),
        AgentAction::LongPress { x, y, .. } => format!("long_press:{x},{y}"),
        AgentAction::Swipe {
            start_x,
            start_y,
            end_x,
            end_y,
            ..
        } => format!("swipe:{start_x},{start_y}->{end_x},{end_y}"),
        AgentAction::Scroll {
            direction,
            start_x,
            start_y,
            end_x,
            end_y,
            ..
        } => format!("scroll:{direction:?}:{start_x},{start_y}->{end_x},{end_y}"),
        AgentAction::TypeText { text, node_id, .. } => format!("type:{node_id:?}:{text}"),
        AgentAction::GlobalAction { action } => format!("global:{action:?}"),
        AgentAction::OpenApp { package_name } => format!("open_app:{package_name}"),
        AgentAction::Wait { duration_ms } => format!("wait:{duration_ms}"),
        AgentAction::Done { .. } => "done".to_string(),
    }
}
