use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde_json::json;
use thiserror::Error;
use zeroize::{Zeroize, Zeroizing};

use crate::brain::gemini_http::{validate_model_name, GeminiHttpBrain, DEFAULT_GEMINI_MODEL};
use crate::brain::{
    AgentAction, BrainError, BrainProvider, BrainRequest, CancelSignal, HistoryTurn, RawToolCall,
    ScrollDirection,
};
use crate::frame::{self, FrameGeometry, DEFAULT_JPEG_QUALITY};
use crate::safety::{
    evaluate_action, generate_confirm_id, verify_pending_against_latest, ConfirmationRequest,
    PendingConfirmation, SafetyDecision,
};
use crate::tree::{
    is_raw_node_sensitive, RawUiNode, UiRect, UiSnapshot, DEFAULT_SELF_PACKAGE,
};

pub const DEFAULT_MAX_STEPS: u32 = 20;
pub const DEFAULT_STEP_TIMEOUT_MS: u64 = 25_000;
const MAX_HISTORY_TURNS: usize = 16;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SessionConfig {
    pub model: String,
    pub max_steps: u32,
    pub step_timeout_ms: u64,
    pub app_package: String,
    pub consent_granted: bool,
}

impl Default for SessionConfig {
    fn default() -> Self {
        Self {
            model: DEFAULT_GEMINI_MODEL.to_string(),
            max_steps: DEFAULT_MAX_STEPS,
            step_timeout_ms: DEFAULT_STEP_TIMEOUT_MS,
            app_package: DEFAULT_SELF_PACKAGE.to_string(),
            consent_granted: true,
        }
    }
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
    },
    Denied,
    RejectedStale {
        reason: String,
    },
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
    tool_name: String,
    step_index: u32,
    model_parts: Vec<serde_json::Value>,
    thought_signature: Option<String>,
}

struct SessionInner {
    config: SessionConfig,
    api_key: Zeroizing<String>,
    state: AgentState,
    epoch: u64,
    command: String,
    step_count: u32,
    next_snapshot_id: u64,
    next_action_seq: u64,
    hud_bounds: Option<UiRect>,
    last_frame_hash: Option<u64>,
    last_tree_hash: Option<u64>,
    latest_snapshot: Option<UiSnapshot>,
    pending_confirm: Option<PendingConfirmation>,
    pending_confirm_turn: Option<PendingAction>,
    pending_action: Option<PendingAction>,
    history: Vec<HistoryTurn>,
    recent_action_keys: Vec<String>,
}

impl SessionInner {
    fn purge_sensitive_state(&mut self, session_id: u64) {
        self.api_key.zeroize();
        self.command.zeroize();
        self.command.clear();
        self.pending_confirm = None;
        self.pending_confirm_turn = None;
        self.pending_action = None;
        self.latest_snapshot = None;
        self.history.clear();
        self.recent_action_keys.clear();
        self.last_frame_hash = None;
        self.last_tree_hash = None;
        frame::clear_session_frame(session_id);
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
        self.cancel.cancel_and_interrupt();
        if let Ok(mut guard) = self.inner.lock() {
            guard.purge_sensitive_state(self.session_id);
        } else {
            frame::clear_session_frame(self.session_id);
        }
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
        if config.max_steps == 0 {
            config.max_steps = DEFAULT_MAX_STEPS;
        }
        config.max_steps = config.max_steps.clamp(1, 100);
        if config.step_timeout_ms == 0 {
            config.step_timeout_ms = DEFAULT_STEP_TIMEOUT_MS;
        }
        config.step_timeout_ms = config.step_timeout_ms.clamp(200, 120_000);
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
                next_snapshot_id: 1,
                next_action_seq: 1,
                hud_bounds: None,
                last_frame_hash: None,
                last_tree_hash: None,
                latest_snapshot: None,
                pending_confirm: None,
                pending_confirm_turn: None,
                pending_action: None,
                history: Vec::new(),
                recent_action_keys: Vec::new(),
            }),
        })
    }

    pub fn session_id(&self) -> u64 {
        self.session_id
    }

    pub fn state(&self) -> AgentState {
        self.inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .state
            .clone()
    }

    pub fn set_hud_bounds(&self, bounds: Option<UiRect>) {
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        inner.hud_bounds = bounds;
    }

    pub fn start(&self, command: String) -> Result<AgentState, AgentError> {
        let trimmed = command.trim().to_string();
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
        inner.last_frame_hash = None;
        inner.last_tree_hash = None;
        inner.pending_confirm = None;
        inner.pending_confirm_turn = None;
        inner.pending_action = None;
        inner.history.clear();
        inner.recent_action_keys.clear();
        inner.state = AgentState::Listening;
        frame::set_active_session_id(self.session_id);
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
        inner.last_frame_hash = None;
        inner.last_tree_hash = None;
        inner.state = AgentState::Listening;
        Ok(inner.state.clone())
    }

    /// Updates the latest UI snapshot (e.g., right before `resolve()` on user confirmation tap)
    /// without starting an HTTP call.
    pub fn refresh_snapshot(&self, nodes: Vec<RawUiNode>) {
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if inner.state == AgentState::Stopped {
            return;
        }
        let snap_id = inner.next_snapshot_id;
        inner.next_snapshot_id += 1;
        let snapshot = UiSnapshot::build(
            snap_id,
            nodes,
            &inner.config.app_package,
            inner.hud_bounds,
        );
        inner.latest_snapshot = Some(snapshot);
    }

    /// Runs a single agent turn. NEVER holds the main session mutex across HTTP I/O so `stop()`
    /// always returns immediately and cancels any pending request.
    pub fn step(&self, frame_id: u64, nodes: Vec<RawUiNode>) -> Result<StepOutcome, AgentError> {
        // Phase 1: lock briefly, validate state, build snapshot & masked JPEG, prepare request.
        let (epoch, frame_hash, tree_hash, snapshot, geometry, req) = {
            let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
            if inner.state == AgentState::Stopped || self.cancel.is_cancelled() {
                return Ok(StepOutcome::Stopped);
            }
            if inner.state != AgentState::Listening {
                return Err(AgentError::InvalidState {
                    msg: format!("step() requires Listening state, found {:?}", inner.state),
                });
            }
            if inner.step_count >= inner.config.max_steps {
                inner.state = AgentState::Paused;
                return Ok(StepOutcome::Paused {
                    reason: format!(
                        "Reached configured step limit ({} steps).",
                        inner.config.max_steps
                    ),
                });
            }

            let Some(frame) = frame::get_session_frame(self.session_id, frame_id) else {
                return Err(AgentError::FrameNotFound { frame_id });
            };

            if frame.is_black_or_secure {
                inner.state = AgentState::Paused;
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                return Ok(StepOutcome::Paused {
                    reason: frame.black_reason.unwrap_or_else(|| {
                        "Protected or blank screen detected (FLAG_SECURE).".to_string()
                    }),
                });
            }

            if frame.geometry.single_app_cropped {
                inner.state = AgentState::Paused;
                inner.last_frame_hash = None;
                inner.last_tree_hash = None;
                return Ok(StepOutcome::Paused {
                    reason: "Partial single-app screen share detected. Restart capture with full screen for accurate coordinates.".to_string(),
                });
            }

            let snapshot_id = inner.next_snapshot_id;
            inner.next_snapshot_id += 1;
            let snapshot = UiSnapshot::build(
                snapshot_id,
                nodes,
                &inner.config.app_package,
                inner.hud_bounds,
            );
            inner.latest_snapshot = Some(snapshot.clone());

            // Fast diff skip ONLY when BOTH frame pixels AND pruned UI tree are unchanged.
            if inner.last_frame_hash == Some(frame.frame_hash)
                && inner.last_tree_hash == Some(snapshot.tree_hash)
            {
                return Ok(StepOutcome::SkipUnchanged {
                    reason: "Frame and UI tree unchanged since previous step".to_string(),
                });
            }

            let jpeg_bytes = frame
                .encode_masked_jpeg(
                    &snapshot.sensitive_rects,
                    inner.hud_bounds,
                    DEFAULT_JPEG_QUALITY,
                )
                .map_err(|e| AgentError::FrameInvalid { msg: e.to_string() })?;

            let req = BrainRequest {
                model: inner.config.model.clone(),
                api_key: (*inner.api_key).clone(),
                command: inner.command.clone(),
                step_index: inner.step_count + 1,
                max_steps: inner.config.max_steps,
                snapshot_id,
                display_width: frame.geometry.display_width,
                display_height: frame.geometry.display_height,
                encoded_width: frame.geometry.encoded_width,
                encoded_height: frame.geometry.encoded_height,
                rotation_degrees: frame.geometry.rotation_degrees,
                pruned_tree_text: snapshot.render_for_prompt(),
                jpeg_bytes,
                history: inner.history.clone(),
                timeout: Duration::from_millis(inner.config.step_timeout_ms),
            };

            let epoch = inner.epoch;
            inner.state = AgentState::Thinking;
            (
                epoch,
                frame.frame_hash,
                snapshot.tree_hash,
                snapshot,
                frame.geometry,
                req,
            )
        };

        // Phase 2: execute HTTP request with NO mutex held.
        let decision_res = self.brain.decide(&req, &self.cancel, epoch);
        drop(req);

        // Phase 3: re-acquire mutex and check epoch/cancel before applying any result.
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if inner.epoch != epoch
            || self.cancel.is_cancelled_for(epoch)
            || inner.state != AgentState::Thinking
        {
            // Late response arrived after stop() or cancellation — discard completely.
            return Ok(StepOutcome::Stopped);
        }

        let decision = match decision_res {
            Ok(d) => d,
            Err(BrainError::Cancelled) => {
                inner.state = AgentState::Stopped;
                inner.purge_sensitive_state(self.session_id);
                return Ok(StepOutcome::Stopped);
            }
            Err(BrainError::Timeout) => {
                inner.state = AgentState::Paused;
                return Err(AgentError::Timeout);
            }
            Err(BrainError::InvalidConfig(msg)) => {
                inner.state = AgentState::Listening;
                return Err(AgentError::InvalidConfig { msg });
            }
            Err(BrainError::Network(msg)) => {
                inner.state = AgentState::Listening;
                return Err(AgentError::NetworkError { msg });
            }
            Err(BrainError::Api { status, message }) => {
                inner.state = AgentState::Listening;
                return Err(AgentError::ApiError {
                    status,
                    msg: message,
                });
            }
            Err(BrainError::InvalidToolResponse(msg)) => {
                inner.state = AgentState::Listening;
                return Err(AgentError::InvalidToolResponse { msg });
            }
        };

        let resolved_action = resolve_raw_tool_call(&decision.tool_call, &snapshot, &geometry)?;

        // Record observed hashes so subsequent identical frames without UI changes skip cleanly.
        inner.last_frame_hash = Some(frame_hash);
        inner.last_tree_hash = Some(tree_hash);

        // Loop detection: detect repeating the exact same action 3 times consecutively.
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
            inner.state = AgentState::Paused;
            return Err(AgentError::LoopDetected {
                msg: "Repeated identical action on unchanged screen 3 times".to_string(),
            });
        }

        inner.step_count += 1;
        let current_step = inner.step_count;

        match evaluate_action(&resolved_action, &snapshot) {
            SafetyDecision::Block { reason } => {
                inner.state = AgentState::Listening;
                Err(AgentError::SafetyBlocked { msg: reason })
            }
            SafetyDecision::PauseForManualInput { reason } => {
                inner.state = AgentState::Paused;
                Ok(StepOutcome::Paused { reason })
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
                    generate_confirm_id(self.session_id, inner.epoch, snapshot.snapshot_id);
                let pending = PendingConfirmation {
                    confirm_id: confirm_id.clone(),
                    session_id: self.session_id,
                    epoch: inner.epoch,
                    snapshot_id: snapshot.snapshot_id,
                    action_id: action_id.clone(),
                    action: resolved_action,
                    summary: summary.clone(),
                    target_fingerprint,
                };
                inner.pending_confirm = Some(pending);
                inner.pending_confirm_turn = Some(PendingAction {
                    action_id: action_id.clone(),
                    tool_name: decision.tool_call.tool_name().to_string(),
                    step_index: current_step,
                    model_parts: decision.model_parts,
                    thought_signature: decision.thought_signature,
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
                    inner.state = AgentState::Stopped;
                    inner.purge_sensitive_state(self.session_id);
                    return Ok(StepOutcome::Done { summary });
                }
                let action_id = format!("act-{}-{}", self.session_id, inner.next_action_seq);
                inner.next_action_seq += 1;
                inner.pending_action = Some(PendingAction {
                    action_id: action_id.clone(),
                    tool_name: decision.tool_call.tool_name().to_string(),
                    step_index: current_step,
                    model_parts: decision.model_parts,
                    thought_signature: decision.thought_signature,
                });
                inner.state = AgentState::Acting;
                Ok(StepOutcome::ExecuteAction {
                    action_id,
                    action: resolved_action,
                })
            }
        }
    }

    /// Resolves a single-use local HUD confirmation. Rejects stale, replayed, or mismatched
    /// confirmations and re-verifies the target against the latest UI snapshot.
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

        if let Err(reason) = verify_pending_against_latest(&pending, latest) {
            if let Some(turn) = pending_turn {
                push_history_turn(
                    &mut inner.history,
                    turn,
                    json!({
                        "status": "rejected_stale",
                        "message": reason
                    }),
                );
            }
            inner.last_frame_hash = None;
            inner.last_tree_hash = None;
            inner.state = AgentState::Listening;
            return Ok(ResolveOutcome::RejectedStale { reason });
        }

        inner.pending_action = pending_turn;
        inner.state = AgentState::Acting;
        Ok(ResolveOutcome::Approved {
            action_id: pending.action_id,
            action: pending.action,
        })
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

        push_history_turn(
            &mut inner.history,
            pending,
            json!({
                "success": result.success,
                "message": result.message
            }),
        );

        // Allow next step to proceed even if an action failed and screen didn't move yet,
        // wait: if the screen truly didn't change, fast diff skip still prevents burning calls
        // on duplicate idle frames; when action succeeded, Android captures the updated screen.
        inner.state = AgentState::Listening;
        Ok(inner.state.clone())
    }

    /// Immediately stops the session, interrupts any in-flight HTTP request without blocking,
    /// prevents late responses from being applied, and clears/zeroizes all in-memory session data.
    pub fn stop(&self) -> AgentState {
        let new_epoch = self.cancel.cancel_and_interrupt();
        let mut inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        inner.epoch = new_epoch;
        inner.state = AgentState::Stopped;
        inner.purge_sensitive_state(self.session_id);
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

    /// Test-only helper to inspect stored history turns (including thoughtSignature).
    pub fn debug_history_len(&self) -> usize {
        let inner = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        inner.history.len()
    }
}

fn push_history_turn(
    history: &mut Vec<HistoryTurn>,
    pending: PendingAction,
    response: serde_json::Value,
) {
    history.push(HistoryTurn {
        step_index: pending.step_index,
        tool_name: pending.tool_name,
        model_parts: pending.model_parts,
        thought_signature: pending.thought_signature,
        function_response: Some(response),
    });
    if history.len() > MAX_HISTORY_TURNS {
        let excess = history.len() - MAX_HISTORY_TURNS;
        history.drain(0..excess);
    }
}

fn clamp_display_coord(x: i32, y: i32, geom: &FrameGeometry) -> (i32, i32) {
    let max_x = geom.display_width.saturating_sub(1) as i32;
    let max_y = geom.display_height.saturating_sub(1) as i32;
    (x.clamp(0, max_x), y.clamp(0, max_y))
}

fn resolve_raw_tool_call(
    raw: &RawToolCall,
    snapshot: &UiSnapshot,
    geom: &FrameGeometry,
) -> Result<AgentAction, AgentError> {
    match raw {
        RawToolCall::Tap { x, y } => {
            let (cx, cy) = clamp_display_coord(*x, *y, geom);
            Ok(AgentAction::Tap { x: cx, y: cy })
        }
        RawToolCall::TapNode { node_id } => {
            let Some(node) = snapshot.find_by_id(node_id) else {
                return Err(AgentError::InvalidToolResponse {
                    msg: format!("tap_node referenced unknown node `{node_id}` in snapshot {}", snapshot.snapshot_id),
                });
            };
            let (cx, cy) = node.bounds.center();
            let (cx, cy) = clamp_display_coord(cx, cy, geom);
            Ok(AgentAction::TapNode {
                node_id: node.id.clone(),
                x: cx,
                y: cy,
            })
        }
        RawToolCall::LongPress { x, y, duration_ms } => {
            let (cx, cy) = clamp_display_coord(*x, *y, geom);
            Ok(AgentAction::LongPress {
                x: cx,
                y: cy,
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
            let (sx, sy) = clamp_display_coord(*start_x, *start_y, geom);
            let (ex, ey) = clamp_display_coord(*end_x, *end_y, geom);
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
            let (cx, cy) = clamp_display_coord(x.unwrap_or(default_x), y.unwrap_or(default_y), geom);
            let default_dist = match direction {
                ScrollDirection::Up | ScrollDirection::Down => (geom.display_height / 3).max(200) as i32,
                ScrollDirection::Left | ScrollDirection::Right => (geom.display_width / 2).max(160) as i32,
            };
            let dist = distance_px.unwrap_or(default_dist).clamp(80, 2000);
            Ok(AgentAction::Scroll {
                direction: *direction,
                x: cx,
                y: cy,
                distance_px: dist,
            })
        }
        RawToolCall::TypeText { text, node_id } => {
            if let Some(nid) = node_id {
                let Some(p) = snapshot.find_by_id(nid) else {
                    return Err(AgentError::InvalidToolResponse {
                        msg: format!("type_text referenced unknown node `{nid}`"),
                    });
                };
                let (cx, cy) = p.bounds.center();
                let (cx, cy) = clamp_display_coord(cx, cy, geom);
                Ok(AgentAction::TypeText {
                    text: text.clone(),
                    node_id: Some(p.id.clone()),
                    target_x: Some(cx),
                    target_y: Some(cy),
                    sensitive_target: p.sensitive,
                })
            } else {
                let focused_sensitive = snapshot
                    .raw_nodes
                    .iter()
                    .any(|n| n.visible && (n.focused || n.editable) && is_raw_node_sensitive(n));
                Ok(AgentAction::TypeText {
                    text: text.clone(),
                    node_id: None,
                    target_x: None,
                    target_y: None,
                    sensitive_target: focused_sensitive,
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
            direction, x, y, ..
        } => format!("scroll:{direction:?}:{x},{y}"),
        AgentAction::TypeText { text, node_id, .. } => format!("type:{node_id:?}:{text}"),
        AgentAction::GlobalAction { action } => format!("global:{action:?}"),
        AgentAction::OpenApp { package_name } => format!("open_app:{package_name}"),
        AgentAction::Wait { duration_ms } => format!("wait:{duration_ms}"),
        AgentAction::Done { .. } => "done".to_string(),
    }
}
