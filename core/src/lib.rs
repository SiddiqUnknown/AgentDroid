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
pub use safety::ConfirmationRequest;
pub use session::{
    ActionExecutionResult, AgentError, AgentState, ResolveOutcome, SessionConfig, SessionCore,
    StepOutcome,
};
pub use tree::{RawUiNode, UiRect};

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

    pub fn state(&self) -> AgentState {
        self.core.state()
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

    pub fn refresh_snapshot(&self, nodes: Vec<RawUiNode>) {
        self.core.refresh_snapshot(nodes);
    }

    pub fn step(&self, frame_id: u64, nodes: Vec<RawUiNode>) -> Result<StepOutcome, AgentError> {
        self.core.step(frame_id, nodes)
    }

    pub fn resolve(&self, confirm_id: String, approved: bool) -> Result<ResolveOutcome, AgentError> {
        self.core.resolve(confirm_id, approved)
    }

    pub fn report(
        &self,
        action_id: String,
        result: ActionExecutionResult,
    ) -> Result<AgentState, AgentError> {
        self.core.report(action_id, result)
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
        .map_err(|e| match e {
            brain::BrainError::InvalidConfig(msg) => AgentError::InvalidConfig { msg },
            brain::BrainError::Network(msg) => AgentError::NetworkError { msg },
            brain::BrainError::Api { status, message } => AgentError::ApiError {
                status,
                msg: message,
            },
            brain::BrainError::Timeout => AgentError::Timeout,
            brain::BrainError::Cancelled => AgentError::Cancelled,
            brain::BrainError::InvalidToolResponse(msg) => AgentError::InvalidToolResponse { msg },
        })
}

#[uniffi::export]
pub fn default_gemini_model() -> String {
    DEFAULT_GEMINI_MODEL.to_string()
}
