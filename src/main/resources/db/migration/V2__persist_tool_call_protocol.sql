-- Iteration 2: persist the complete user-controlled tool-calling protocol.
ALTER TABLE agent_step
    ADD COLUMN tool_call_id VARCHAR(128) NULL AFTER name,
    ADD KEY idx_agent_step_tool_call (run_id, tool_call_id);

ALTER TABLE agent_message
    ADD COLUMN tool_call_id VARCHAR(128) NULL AFTER content,
    ADD COLUMN tool_name VARCHAR(128) NULL AFTER tool_call_id,
    ADD COLUMN tool_calls_json JSON NULL AFTER tool_name,
    ADD COLUMN metadata_json JSON NULL AFTER tool_calls_json,
    ADD COLUMN provider VARCHAR(64) NULL AFTER metadata_json,
    ADD COLUMN model VARCHAR(128) NULL AFTER provider,
    ADD COLUMN finish_reason VARCHAR(64) NULL AFTER model,
    ADD COLUMN prompt_tokens INT NULL AFTER finish_reason,
    ADD COLUMN completion_tokens INT NULL AFTER prompt_tokens,
    ADD KEY idx_agent_message_tool_call (run_id, tool_call_id);
