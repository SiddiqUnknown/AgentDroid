pub mod brain;
pub mod frame;
pub mod frame_jni;
pub mod safety;
pub mod session;
pub mod tree;

use std::sync::Arc;
use std::time::Duration;

use brain::gemini_http::{GeminiHttpBrain, DEFAULT_GEMINI_MODEL};
pub use brain::{AgentAction, ApiTestResult, GlobalNavAction, ScrollDirection};
pub use safety::{ActionTargetBinding, ConfirmationRequest};
pub use session::{
    ActionExecutionResult, AgentError, AgentState, LiveFrameSnapshot, ResolveOutcome,
    SessionConfig, SessionCore, SessionDiagnosticsSnapshot, StepFrameStatus, StepOutcome,
};
pub use tree::{RawUiNode, UiRect, UiTreeMeta, UiWindowKind};

uniffi::setup_scaffolding!();

/// UniFFI-exported session facade wrapping `SessionCore`.
#[derive(uniffi::Object)]
pub struct Session {
    core: SessionCore,
}

#[uniffi::export]
impl Session {
    #[uniffi::constructor]
    pub fn new(config: SessionConfig, api_key: String) -> Result<Arc<Self>, AgentError> {
        let core = SessionCore::new(config, api_key)?;
        Ok(Arc::new(Self { core }))
    }

    pub fn session_id(&self) -> u64 {
        self.core.session_id()
    }

    pub fn current_epoch(&self) -> u64 {
        self.core.current_epoch()
    }

    pub fn state(&self) -> AgentState {
        self.core.state()
    }

    pub fn last_stop_code(&self) -> String {
        self.core.last_stop_code()
    }

    pub fn last_frame_status(&self) -> StepFrameStatus {
        self.core.last_frame_status()
    }

    pub fn last_pruned_node_count(&self) -> u32 {
        self.core.last_pruned_node_count()
    }

    pub fn diagnostics_snapshot(&self) -> SessionDiagnosticsSnapshot {
        self.core.diagnostics_snapshot()
    }

    pub fn set_hud_bounds(&self, bounds: Option<UiRect>) {
        self.core.set_hud_bounds(bounds);
    }

    pub fn start(&self, command: String) -> Result<AgentState, AgentError> {
        self.core.start(command)
    }

    pub fn resume(&self) -> Result<AgentState, AgentError> {
        self.core.resume()
    }

    pub fn refresh_snapshot(&self, nodes: Vec<RawUiNode>, meta: UiTreeMeta) {
        self.core.refresh_snapshot_with_meta(nodes, meta);
    }

    pub fn notify_geometry_changed(&self, reason: String) -> AgentState {
        self.core.notify_geometry_changed(reason)
    }

    pub fn step(
        &self,
        frame_id: u64,
        nodes: Vec<RawUiNode>,
        meta: UiTreeMeta,
    ) -> Result<StepOutcome, AgentError> {
        self.core.step_with_meta(frame_id, nodes, meta)
    }

    pub fn resolve(&self, confirm_id: String, approved: bool) -> Result<ResolveOutcome, AgentError> {
        self.core.resolve(confirm_id, approved)
    }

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
        self.core.verify_before_execute(
            action_id,
            live_nodes,
            live_meta,
            live_display_width,
            live_display_height,
            live_rotation_degrees,
            live_display_id,
        )
    }

    pub fn report(
        &self,
        action_id: String,
        result: ActionExecutionResult,
    ) -> Result<AgentState, AgentError> {
        self.core.report(action_id, result)
    }

    pub fn prepare_live_frame(
        &self,
        frame_id: u64,
        nodes: Vec<RawUiNode>,
        meta: UiTreeMeta,
    ) -> Result<LiveFrameSnapshot, AgentError> {
        self.core.prepare_live_frame(frame_id, nodes, meta)
    }

    pub fn evaluate_live_tool_call(
        &self,
        call_id: String,
        tool_name: String,
        args_json: String,
    ) -> Result<StepOutcome, AgentError> {
        self.core
            .evaluate_live_tool_call(call_id, tool_name, args_json)
    }

    pub fn stop(&self) -> AgentState {
        self.core.stop()
    }
}

/// Explicit standalone Gemini API key + model connectivity test against the official Gemini
/// REST endpoint without starting an agent session and without leaking the key.
#[uniffi::export]
pub fn test_gemini_api_key(
    api_key: String,
    model: String,
    timeout_ms: u64,
) -> Result<ApiTestResult, AgentError> {
    let clean_model = if model.trim().is_empty() {
        DEFAULT_GEMINI_MODEL.to_string()
    } else {
        model
    };
    let timeout = Duration::from_millis(timeout_ms.clamp(1_000, 30_000));
    let brain = GeminiHttpBrain::new();
    brain
        .test_api_key(&api_key, &clean_model, timeout)
        .or_else(|e| {
            Ok(ApiTestResult {
                ok: false,
                http_status: 0,
                model: String::new(),
                message: brain::gemini_http::classify_key_test_brain_error(&e).to_string(),
            })
        })
}

#[uniffi::export]
pub fn default_gemini_model() -> String {
    DEFAULT_GEMINI_MODEL.to_string()
}

/// Offline test-only session constructor using the deterministic `OfflineFixtureBrain` restricted
/// strictly to `dev.agentdroid.fixturetarget`. Compiled ONLY when the non-default Cargo feature
/// `offline-test-provider` is enabled (absent from normal production/debug APK).
#[cfg(feature = "offline-test-provider")]
#[uniffi::export]
pub fn new_offline_fixture_session(config: SessionConfig) -> Result<Arc<Session>, AgentError> {
    let core = SessionCore::with_provider(
        config,
        "offline-fixture-no-key".to_string(),
        Arc::new(brain::offline_fixture::OfflineFixtureBrain::new()),
    )?;
    Ok(Arc::new(Session { core }))
}
